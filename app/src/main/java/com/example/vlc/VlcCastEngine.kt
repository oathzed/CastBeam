package com.example.vlc

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.browser.LocalStreamProxy
import com.example.cast.ExternalCastController
import com.example.cast.GoogleCastV2Controller
import com.example.cast.SsdpDeviceDiscovery
import com.example.cast.SsdpDiscoveredDevice
import com.example.cast.VideoCompatibilityInspector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.RendererDiscoverer
import org.videolan.libvlc.RendererItem
import org.videolan.libvlc.interfaces.IMedia
import org.videolan.libvlc.util.VLCVideoLayout
import java.io.FileDescriptor
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

private const val TAG = "VlcCastEngine"

/**
 * Wraps the native LibVLC engine for:
 * - mDNS / Chromecast renderer discovery via [RendererDiscoverer]
 * - On-the-fly transcoding options (`sout-chromecast-*`)
 * - Remote TV casting via [MediaPlayer.setRenderer]
 * - Optional local VLC video preview playback
 */
class VlcCastEngine(context: Context) {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private val connectivityManager =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val wifiManager =
        appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val powerManager =
        appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager

    @Volatile
    private var libVLC: LibVLC? = null
    @Volatile
    private var mediaPlayer: MediaPlayer? = null
    @Volatile
    private var isInitializingEngine = false
    private var hasScheduledStartup = false
    private var lastDiscoveryStartAtMs = 0L
    private val discoverers = mutableListOf<RendererDiscoverer>()
    private val rendererItems = linkedMapOf<String, RendererItem>()
    private val nsdDevices = linkedMapOf<String, NsdCastDevice>()
    private val ssdpDevices = linkedMapOf<String, SsdpDiscoveredDevice>()
    private var activeRendererItem: RendererItem? = null
    private var activeNsdDevice: DiscoveredRenderer? = null
    private var activeExternalDevice: DiscoveredRenderer? = null
    private var nsdActive = false
    private var nsdError: String? = null
    private var ssdpActive = false
    private var pendingRescanRunnable: Runnable? = null

    private var probeMedia: Media? = null
    private var probeGeneration = 0
    private var parsedDurationMs = 0L
    private var parsedAudioTracks: List<TrackOption> = emptyList()
    private var parsedSubtitleTracks: List<TrackOption> = emptyList()
    private var hasStartedPlaying = false
    private var isPollingPlayback = false
    private var lastPlaybackUrl: String? = null
    private var lastPlaybackTitle: String = "Video Stream"
    private var lastPlaybackExtension: String = ""
    private var preferredAudioTrackId: Int? = null
    private var preferredAudioTrackIndex: Int? = null
    private var preferredSubtitleTrackId: Int = -1
    private var userSelectedAudioTrack = false
    private var userSelectedSubtitleTrack = false
    private var didAutoSelectEnglishAudio = false
    private var didApplyDefaultSubtitle = false
    private var lastHttpReferer: String? = null
    private var lastHttpUserAgent: String? = null
    private var lastHttpCookies: String? = null
    private var lastObservedTimeMs = 0L
    private var openingStartedAtMs = 0L
    private var lastUserPauseAtMs = 0L
    private var lastUserResumeAtMs = 0L
    private var didNudgeTvOverlay = false
    private var pendingTvOverlayNudgeRunnable: Runnable? = null
    private var isNudgingTvOverlay = false
    private var pendingStartSeekMs: Long = 0L
    private var appliedStartTimeOnPlay = false
    private var pendingSeekTargetMs: Long = -1L
    private var pendingSeekOriginMs: Long = -1L
    private var seekHoldUntilMs: Long = 0L
    private var pendingSeekWatchdogRunnable: Runnable? = null

    private var multicastLock: WifiManager.MulticastLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var currentSettings = CastEngineSettings()
    private var attachedVideoLayout: VLCVideoLayout? = null
    private var isReleased = false
    private var hasNetworkCallback = false
    @Volatile
    private var isAppInForeground = true
    @Volatile
    private var isRestartingPlayback = false
    @Volatile
    private var isInternalReconnect = false
    @Volatile
    private var isCastV2FallbackAttempt = false
    @Volatile
    private var castV2ActiveForCurrentStream = false
    @Volatile
    private var userRequestedStop = false
    private val playbackGeneration = AtomicLong(0L)
    @Volatile
    private var activeMediaGeneration = 0L
    private var liveReconnectAttempts = 0
    private var lastHealthyPlayAtMs = 0L
    private var pendingLiveReconnectRunnable: Runnable? = null
    private var recentCastDevices: List<RecentCastDevice> = emptyList()
    private var manualKodiDevices: List<SavedKodiDevice> = emptyList()
    private var lastVideoInfo: VideoStreamInfo? = null
    private var lastForcedH264Transcode = false
    private var lastAutoRetryWithH264Url: String? = null

    /**
     * Optional hook supplied by the ViewModel so live reconnects can swap in a freshly
     * detected tokenized stream URL from the active Browser page if the old one expired.
     */
    var onRequestFreshStreamUrl: ((currentUrl: String, extension: String) -> String?)? = null

    private val nsdDiscovery = CastNsdDiscovery(
        context = appContext,
        onDevicesChanged = { devices ->
            nsdDevices.clear()
            devices.forEach { nsdDevices[it.id] = it }
            publishRenderers()
        },
        onStatusChanged = { active, error ->
            nsdActive = active
            nsdError = error
            _snapshot.update { state ->
                state.copy(
                    nsdActive = active,
                    nsdError = error,
                    isScanning = active || ssdpActive || discoverers.isNotEmpty()
                )
            }
        }
    )

    private val ssdpDiscovery = SsdpDeviceDiscovery(
        context = appContext,
        onDevicesChanged = { devices ->
            ssdpDevices.clear()
            devices.forEach { ssdpDevices[it.id] = it }
            publishRenderers()
        },
        onStatusChanged = { active ->
            ssdpActive = active
            _snapshot.update { state ->
                state.copy(
                    ssdpActive = active,
                    isScanning = active || nsdActive || discoverers.isNotEmpty()
                )
            }
        }
    )

    private val externalController = ExternalCastController(
        onStateUpdate = { phase, posMs, durMs, seekable, isLive, volume, errorMsg ->
            _snapshot.update { state ->
                state.copy(
                    phase = phase ?: state.phase,
                    bufferingPercent = if (phase == PlaybackPhase.PLAYING) 100f else state.bufferingPercent,
                    positionMs = posMs ?: state.positionMs,
                    durationMs = durMs ?: state.durationMs,
                    isSeekable = seekable ?: state.isSeekable,
                    isLiveStream = isLive ?: state.isLiveStream,
                    isMetadataLoading = false,
                    isMetadataParsed = true,
                    volume = volume ?: state.volume,
                    lastErrorMessage = errorMsg ?: if (phase == PlaybackPhase.PLAYING || phase == PlaybackPhase.OPENING) null else state.lastErrorMessage
                )
            }
        },
        onSessionEnded = {
            releasePlaybackLocks()
            CastPlaybackService.stop(appContext)
        },
        isAppInForeground = { isAppInForeground }
    )

    private val castV2Controller = GoogleCastV2Controller(
        onStateUpdate = { phase, posMs, durMs, seekable, isLive, volume, errorMsg ->
            if (phase == PlaybackPhase.PLAYING) {
                val nowMs = System.currentTimeMillis()
                if (lastHealthyPlayAtMs == 0L) {
                    lastHealthyPlayAtMs = nowMs
                } else if (nowMs - lastHealthyPlayAtMs >= 30_000L && liveReconnectAttempts > 0) {
                    liveReconnectAttempts = 0
                }
            }
            _snapshot.update { state ->
                state.copy(
                    phase = phase ?: state.phase,
                    bufferingPercent = if (phase == PlaybackPhase.PLAYING) 100f else state.bufferingPercent,
                    positionMs = posMs ?: state.positionMs,
                    durationMs = durMs ?: state.durationMs,
                    isSeekable = seekable ?: state.isSeekable,
                    isLiveStream = isLive ?: state.isLiveStream,
                    isMetadataLoading = false,
                    isMetadataParsed = true,
                    volume = volume ?: state.volume,
                    lastErrorMessage = errorMsg ?: if (phase == PlaybackPhase.PLAYING || phase == PlaybackPhase.OPENING) null else state.lastErrorMessage
                )
            }
        },
        onLoadFailed = { reason ->
            if (isReleased || userRequestedStop) return@GoogleCastV2Controller
            val originalUrl = lastPlaybackUrl ?: return@GoogleCastV2Controller
            val fallbackUrl = LocalStreamProxy.toLoopbackUrl(originalUrl)
            Log.w(TAG, "Direct Cast v2 failed ($reason); falling back to LibVLC for $fallbackUrl")
            castV2ActiveForCurrentStream = false
            isCastV2FallbackAttempt = true
            isInternalReconnect = true
            playUrl(
                url = fallbackUrl,
                title = lastPlaybackTitle,
                extension = lastPlaybackExtension,
                forceLocal = false,
                startTimeMs = 0L,
                audioTrackId = preferredAudioTrackId,
                audioTrackIndex = preferredAudioTrackIndex,
                preserveMetadata = true,
                httpReferer = lastHttpReferer,
                httpUserAgent = lastHttpUserAgent,
                httpCookies = lastHttpCookies,
                videoInfo = lastVideoInfo
            )
        },
        onPlaybackDropped = { reason ->
            if (isReleased || userRequestedStop) return@GoogleCastV2Controller
            castV2ActiveForCurrentStream = false
            if (!tryScheduleLiveReconnect("CastV2:$reason")) {
                releasePlaybackLocks()
                LocalStreamProxy.pinActiveUrl(null)
                _snapshot.update {
                    it.copy(
                        phase = PlaybackPhase.ERROR,
                        lastErrorMessage = "Cast stream disconnected ($reason)."
                    )
                }
                CastPlaybackService.stop(appContext)
            }
        },
        onSessionEnded = {
            castV2ActiveForCurrentStream = false
            LocalStreamProxy.pinActiveUrl(null)
            releasePlaybackLocks()
            CastPlaybackService.stop(appContext)
        },
        isAppInForeground = { isAppInForeground }
    )

    private val _snapshot = MutableStateFlow(
        CastEngineSnapshot(
            isWifiConnected = checkWifiConnected(),
            hasActiveVpn = checkVpnActive(),
            localNetworkPermissionRequired = isLocalNetworkPermissionRequired(),
            localNetworkPermissionGranted = hasLocalNetworkPermission()
        )
    )
    val snapshot: StateFlow<CastEngineSnapshot> = _snapshot.asStateFlow()

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            mainHandler.post {
                updateWifiState()
                // If Wi-Fi just recovered from a blip while a live stream was waiting to reconnect, retry immediately.
                if (!isReleased && !userRequestedStop &&
                    (pendingLiveReconnectRunnable != null ||
                        (_snapshot.value.isLiveStream && _snapshot.value.phase == PlaybackPhase.ERROR))
                ) {
                    val isCasting = activeRendererItem != null || activeNsdDevice != null || castV2ActiveForCurrentStream
                    if (isCasting && !lastPlaybackUrl.isNullOrBlank()) {
                        liveReconnectAttempts = liveReconnectAttempts.coerceAtMost(MAX_LIVE_RECONNECT_ATTEMPTS - 1)
                        cancelLiveReconnect()
                        tryScheduleLiveReconnect("WiFiRecovered")
                    }
                }
            }
        }

        override fun onLost(network: Network) {
            mainHandler.post { updateWifiState() }
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            mainHandler.post { updateWifiState() }
        }
    }

    init {
        // Defer native LibVLC initialization, network callbacks, and device discovery
        // past the first Compose frame so the splash screen dismisses immediately.
        mainHandler.post {
            if (isReleased || hasScheduledStartup) return@post
            hasScheduledStartup = true
            registerNetworkCallback()
            refreshNetworkAndPermissionState(restartIfNeeded = false)
            initializeEngine()
            if (isAppInForeground && hasLocalNetworkPermission()) {
                startDiscovery()
            }
        }
    }

    private fun registerNetworkCallback() {
        try {
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                .build()
            connectivityManager.registerNetworkCallback(request, networkCallback)
            hasNetworkCallback = true
        } catch (e: Exception) {
            Log.w(TAG, "Unable to register network callback", e)
        }
    }

    private fun updateWifiState() {
        val connected = checkWifiConnected()
        val vpnActive = checkVpnActive()
        val permRequired = isLocalNetworkPermissionRequired()
        val permGranted = hasLocalNetworkPermission()
        _snapshot.update {
            it.copy(
                isWifiConnected = connected,
                hasActiveVpn = vpnActive,
                localNetworkPermissionRequired = permRequired,
                localNetworkPermissionGranted = permGranted
            )
        }
        if (connected && permGranted && isAppInForeground && !isActivelyStreaming() &&
            discoverers.isEmpty() && !nsdActive && !ssdpActive && libVLC != null && !isReleased
        ) {
            startDiscovery()
        }
    }

    fun setAppInForeground(inForeground: Boolean) {
        if (isReleased) return
        isAppInForeground = inForeground
        mainHandler.post {
            if (isReleased) return@post
            if (!inForeground) {
                // Save CPU, battery, and multicast Wi-Fi airtime while minimized.
                // Any active Chromecast connection stays completely untouched.
                pendingRescanRunnable?.let { mainHandler.removeCallbacks(it) }
                pendingRescanRunnable = null
                stopDiscoveryInternal(clearRenderers = false)
                if (isActivelyStreaming()) {
                    acquirePlaybackLocks()
                }
                _snapshot.update { it.copy(isScanning = false) }
            } else {
                refreshNetworkAndPermissionState(restartIfNeeded = !isActivelyStreaming())
            }
        }
    }

    private fun isActivelyStreaming(): Boolean =
        _snapshot.value.phase in setOf(
            PlaybackPhase.OPENING,
            PlaybackPhase.BUFFERING,
            PlaybackPhase.PLAYING,
            PlaybackPhase.PAUSED
        )

    fun refreshNetworkAndPermissionState(restartIfNeeded: Boolean = true) {
        if (isReleased) return
        val connected = checkWifiConnected()
        val vpnActive = checkVpnActive()
        val permRequired = isLocalNetworkPermissionRequired()
        val permGranted = hasLocalNetworkPermission()
        _snapshot.update {
            it.copy(
                isWifiConnected = connected,
                hasActiveVpn = vpnActive,
                localNetworkPermissionRequired = permRequired,
                localNetworkPermissionGranted = permGranted
            )
        }
        val recentlyStarted = (System.currentTimeMillis() - lastDiscoveryStartAtMs) < 1_500L
        if (restartIfNeeded && isAppInForeground && permGranted && !recentlyStarted &&
            (discoverers.isEmpty() && !nsdActive && !ssdpActive)
        ) {
            startDiscovery()
        }
    }

    private fun isLocalNetworkPermissionRequired(): Boolean =
        Build.VERSION.SDK_INT >= ANDROID_17_API_LEVEL

    private fun hasLocalNetworkPermission(): Boolean {
        if (!isLocalNetworkPermissionRequired()) return true
        return try {
            ContextCompat.checkSelfPermission(
                appContext,
                LOCAL_NETWORK_PERMISSION
            ) == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    private fun checkWifiConnected(): Boolean {
        return try {
            @Suppress("DEPRECATION")
            val networks = connectivityManager.allNetworks
            if (networks.isNotEmpty()) {
                val hasLan = networks.any { net ->
                    val caps = connectivityManager.getNetworkCapabilities(net) ?: return@any false
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                }
                if (hasLan) return true
            }
            val network = connectivityManager.activeNetwork ?: return false
            val caps = connectivityManager.getNetworkCapabilities(network) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        } catch (_: Exception) {
            false
        }
    }

    private fun checkVpnActive(): Boolean {
        return try {
            @Suppress("DEPRECATION")
            val networks = connectivityManager.allNetworks
            networks.any { net ->
                connectivityManager.getNetworkCapabilities(net)
                    ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }
        } catch (_: Exception) {
            false
        }
    }

    fun initializeEngine() {
        if (isReleased || libVLC != null || isInitializingEngine) return
        isInitializingEngine = true
        Thread({
            try {
                acquireMulticastLock()
                val options = ArrayList<String>().apply {
                    add("--quiet")
                    add("--no-drop-late-frames")
                    add("--no-skip-frames")
                    add("--rtsp-tcp")
                    add("--network-caching=${currentSettings.networkCachingMs}")
                    add("--http-reconnect")
                    add("--no-video-title-show")
                    add("--no-osd")
                    add("--sout-chromecast-show-perf-warning=0")
                    add("--audio-language=en,eng,english")
                }
                val instance = try {
                    LibVLC(appContext, options)
                } finally {
                    silenceNativeStdioRedirect()
                }
                val player = MediaPlayer(instance)
                val versionText = try {
                    LibVLC.version().ifBlank { "LibVLC ${LibVLC.majorVersion()}.x" }
                } catch (_: Throwable) {
                    "LibVLC 3.6.5"
                }

                mainHandler.post {
                    isInitializingEngine = false
                    if (isReleased) {
                        runCatching { player.release() }
                        runCatching { instance.release() }
                        return@post
                    }
                    player.volume = _snapshot.value.volume
                    player.setEventListener(playerEventListener)
                    libVLC = instance
                    mediaPlayer = player
                    _snapshot.update {
                        it.copy(
                            engineReady = true,
                            engineError = null,
                            vlcVersion = versionText,
                            isWifiConnected = checkWifiConnected()
                        )
                    }
                    if (isAppInForeground && hasLocalNetworkPermission() && discoverers.isEmpty()) {
                        startVlcDiscoverers(instance)
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "LibVLC failed to initialize", t)
                mainHandler.post {
                    isInitializingEngine = false
                    _snapshot.update {
                        it.copy(
                            engineReady = false,
                            engineError = t.localizedMessage ?: "LibVLC native engine could not start."
                        )
                    }
                }
            }
        }, "CastBeam-VlcInit").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * `libvlcjni`'s `JNI_OnLoad` redirects process `stdout`/`stderr` into Logcat under `E/VLC-std`,
     * promoting emulator GLES shader debug output (`s_glBindAttribLocation`) to Logcat errors.
     * Restoring `stdout`/`stderr` to `/dev/null` returns native stdio to Android's default behavior.
     */
    private fun silenceNativeStdioRedirect() {
        var devNull: FileDescriptor? = null
        try {
            devNull = Os.open("/dev/null", OsConstants.O_WRONLY, 0)
            Os.dup2(devNull, OsConstants.STDOUT_FILENO)
            Os.dup2(devNull, OsConstants.STDERR_FILENO)
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to restore /dev/null for native stdio", t)
        } finally {
            if (devNull != null) {
                try {
                    Os.close(devNull)
                } catch (_: Throwable) {
                }
            }
        }
    }

    fun updateSettings(settings: CastEngineSettings) {
        val previous = currentSettings
        currentSettings = settings

        val restartNeeded = previous.quality != settings.quality ||
            previous.audioPassthrough != settings.audioPassthrough ||
            previous.hwDecodeMode != settings.hwDecodeMode ||
            previous.autoTranscodeContainers != settings.autoTranscodeContainers ||
            previous.chromecastVideoMode != settings.chromecastVideoMode

        val url = lastPlaybackUrl
        val isCasting = activeRendererItem != null || activeNsdDevice != null || castV2ActiveForCurrentStream
        val isActive = _snapshot.value.phase in setOf(
            PlaybackPhase.OPENING,
            PlaybackPhase.BUFFERING,
            PlaybackPhase.PLAYING,
            PlaybackPhase.PAUSED
        )

        if (restartNeeded && isCasting && isActive && !url.isNullOrBlank()) {
            val resumeMs = _snapshot.value.positionMs.coerceAtLeast(lastObservedTimeMs)
            mainHandler.post {
                if (isReleased) return@post
                playUrl(
                    url = url,
                    title = lastPlaybackTitle,
                    extension = lastPlaybackExtension,
                    forceLocal = false,
                    startTimeMs = resumeMs,
                    audioTrackId = preferredAudioTrackId,
                    audioTrackIndex = preferredAudioTrackIndex,
                    preserveMetadata = true,
                    httpReferer = lastHttpReferer,
                    httpUserAgent = lastHttpUserAgent,
                    httpCookies = lastHttpCookies,
                    videoInfo = lastVideoInfo
                )
            }
        }
    }

    fun startDiscovery() {
        if (isReleased) return
        val permRequired = isLocalNetworkPermissionRequired()
        val permGranted = hasLocalNetworkPermission()

        if (!permGranted) {
            stopDiscoveryInternal(clearRenderers = false)
            _snapshot.update {
                it.copy(
                    isScanning = false,
                    activeDiscoverers = emptyList(),
                    nsdActive = false,
                    nsdError = null,
                    ssdpActive = false,
                    isWifiConnected = checkWifiConnected(),
                    hasActiveVpn = checkVpnActive(),
                    localNetworkPermissionRequired = permRequired,
                    localNetworkPermissionGranted = false
                )
            }
            return
        }

        lastDiscoveryStartAtMs = System.currentTimeMillis()
        stopDiscoveryInternal(clearRenderers = false)
        acquireMulticastLock()

        val vlc = libVLC
        val startedNames = if (vlc != null) {
            startVlcDiscoverers(vlc)
        } else {
            initializeEngine()
            emptyList()
        }

        // Always run Android's native NsdManager (_googlecast._tcp., _amzn-wplay._tcp., _airplay._tcp.,
        // _xbmc-jsonrpc-h._tcp.) and SSDP (DLNA/UPnP, Roku ECP, DIAL) in parallel so every major TV brand
        // is discovered immediately without waiting for native LibVLC initialization.
        nsdDiscovery.start(clearExisting = false)
        ssdpDiscovery.start(clearExisting = false)

        _snapshot.update {
            it.copy(
                isScanning = true,
                activeDiscoverers = startedNames,
                ssdpActive = ssdpActive,
                isWifiConnected = checkWifiConnected(),
                hasActiveVpn = checkVpnActive(),
                localNetworkPermissionRequired = permRequired,
                localNetworkPermissionGranted = permGranted
            )
        }
    }

    private fun startVlcDiscoverers(vlc: LibVLC): List<String> {
        if (isReleased) return emptyList()
        val descriptions = try {
            RendererDiscoverer.list(vlc)
        } catch (t: Throwable) {
            Log.w(TAG, "RendererDiscoverer.list failed", t)
            null
        }

        val startedNames = mutableListOf<String>()
        if (!descriptions.isNullOrEmpty()) {
            Log.d(TAG, "LibVLC renderer discoverers: ${descriptions.joinToString { it.name.orEmpty() }}")
            for (desc in descriptions) {
                val descName = desc.name.orEmpty()
                if (descName.isBlank()) continue
                startSingleVlcDiscoverer(vlc, descName)?.let { startedNames.add(it) }
            }
        }

        // Fallback attempt for standard microdns_renderer module if list was empty or failed
        if (discoverers.isEmpty()) {
            for (fallback in listOf("microdns_renderer", "microdns")) {
                val started = startSingleVlcDiscoverer(vlc, fallback)
                if (started != null) {
                    startedNames.add(started)
                    break
                }
            }
        }

        _snapshot.update {
            it.copy(
                isScanning = discoverers.isNotEmpty() || nsdActive || ssdpActive,
                activeDiscoverers = startedNames
            )
        }
        return startedNames
    }

    private fun startSingleVlcDiscoverer(vlc: LibVLC, name: String): String? {
        return try {
            val discoverer = RendererDiscoverer(vlc, name)
            discoverer.setEventListener { event ->
                val item = event.item ?: return@setEventListener
                val eventType = event.type
                // Retain synchronously inside the native callback so LibVLC does not
                // release the native pointer before mainHandler processes the event.
                try {
                    item.retain()
                } catch (_: Throwable) {
                    return@setEventListener
                }
                mainHandler.post { handleRendererEvent(eventType, item) }
            }
            if (discoverer.start()) {
                discoverers.add(discoverer)
                Log.d(TAG, "Started renderer discoverer: $name")
                name
            } else {
                discoverer.setEventListener(null)
                discoverer.release()
                null
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed starting discoverer $name", t)
            null
        }
    }

    fun rescanDevices() {
        mainHandler.post {
            pendingRescanRunnable?.let { mainHandler.removeCallbacks(it) }
            stopDiscoveryInternal(clearRenderers = true)
            // Brief pause lets microdns cleanly unbind UDP/5353 before restarting.
            val runnable = Runnable {
                pendingRescanRunnable = null
                if (!isReleased) startDiscovery()
            }
            pendingRescanRunnable = runnable
            mainHandler.postDelayed(runnable, 250L)
        }
    }

    private fun handleRendererEvent(eventType: Int, item: RendererItem) {
        if (isReleased || isNativeReleased(item)) {
            safeRelease(item)
            return
        }
        val key = buildRendererKey(item)

        when (eventType) {
            RendererDiscoverer.Event.ItemAdded -> {
                val previous = rendererItems.put(key, item)
                if (previous != null && previous !== item) {
                    safeRelease(previous)
                }
                publishRenderers()
            }

            RendererDiscoverer.Event.ItemDeleted -> {
                val removed = rendererItems.remove(key)
                val activeKey = activeRendererItem?.takeIf { !isNativeReleased(it) }?.let { buildRendererKey(it) }
                if (removed != null) {
                    if (activeKey == key) {
                        selectRendererById(null)
                    }
                    safeRelease(removed)
                }
                safeRelease(item)
                publishRenderers()
            }

            else -> safeRelease(item)
        }
    }

    private fun isNativeReleased(item: RendererItem): Boolean {
        return try {
            item.isReleased
        } catch (_: Throwable) {
            false
        }
    }

    private fun setActiveRendererItem(newItem: RendererItem?) {
        val prev = activeRendererItem
        if (prev === newItem) return
        if (newItem != null) {
            if (isNativeReleased(newItem)) {
                return
            }
            try {
                newItem.retain()
            } catch (_: Throwable) {
                return
            }
        }
        activeRendererItem = newItem
        if (prev != null) {
            safeRelease(prev)
        }
    }

    private fun safeRelease(item: RendererItem) {
        try {
            if (!isNativeReleased(item)) {
                item.release()
            }
        } catch (_: Throwable) {
        }
    }

    private fun normalizeDeviceName(raw: String): String =
        raw.lowercase(Locale.US).replace(Regex("[^a-z0-9]"), "")

    fun updateRecentCastDevices(devices: List<RecentCastDevice>) {
        mainHandler.post {
            if (isReleased) return@post
            if (recentCastDevices != devices) {
                recentCastDevices = devices
                publishRenderers()
            }
        }
    }

    fun updateManualKodiDevices(devices: List<SavedKodiDevice>) {
        mainHandler.post {
            if (isReleased) return@post
            if (manualKodiDevices != devices) {
                manualKodiDevices = devices
                publishRenderers()
            }
        }
    }

    private fun recentUsageRank(renderer: DiscoveredRenderer): Int {
        val idx = RecentCastDeviceStore.findMatchIndex(recentCastDevices, renderer)
        return if (idx >= 0) idx else Int.MAX_VALUE
    }

    private fun protocolPriority(protocol: CastProtocol): Int = when (protocol) {
        CastProtocol.CHROMECAST -> 7
        CastProtocol.CASTBEAM_TV -> 6
        CastProtocol.KODI -> 5
        CastProtocol.DLNA -> 4
        CastProtocol.AIRPLAY -> 3
        CastProtocol.ROKU -> 2
        CastProtocol.DIAL -> 1
    }

    private fun publishRenderers() {
        val unmatchedNsd = nsdDevices.values.toMutableList()
        val combined = mutableListOf<DiscoveredRenderer>()

        for ((id, item) in rendererItems.entries) {
            val flags = readRendererFlags(item)
            val canVideo = if (flags != null) {
                (flags and RendererItem.LIBVLC_RENDERER_CAN_VIDEO) != 0
            } else {
                true
            }
            val canAudio = if (flags != null) {
                (flags and RendererItem.LIBVLC_RENDERER_CAN_AUDIO) != 0
            } else {
                true
            }
            val display = item.displayName.orEmpty().ifBlank { item.name.orEmpty() }
            val normDisplay = normalizeDeviceName(display)
            val normName = normalizeDeviceName(item.name.orEmpty())

            val matchedNsdIndex = unmatchedNsd.indexOfFirst { nsd ->
                nsd.protocol == CastProtocol.CHROMECAST && run {
                    val normNsd = normalizeDeviceName(nsd.displayName)
                    normNsd.isNotEmpty() && (normNsd == normDisplay || normNsd == normName)
                }
            }
            val matchedNsd = if (matchedNsdIndex >= 0) unmatchedNsd.removeAt(matchedNsdIndex) else null

            combined.add(
                DiscoveredRenderer(
                    id = id,
                    name = item.name.orEmpty(),
                    displayName = display,
                    type = item.type.orEmpty().ifBlank { "chromecast" },
                    canVideo = canVideo || (matchedNsd?.canVideo == true),
                    canAudio = canAudio || (matchedNsd?.canAudio == true),
                    source = if (matchedNsd != null) DiscoverySource.BOTH else DiscoverySource.LIBVLC,
                    protocol = CastProtocol.CHROMECAST,
                    ipAddress = matchedNsd?.ipAddress,
                    port = matchedNsd?.port ?: 8009,
                    modelName = matchedNsd?.modelName
                )
            )
        }

        // Include Google Cast devices discovered by Android NsdManager even if LibVLC missed them,
        // and separate out AirPlay, Kodi, and Fire TV Whisperplay endpoints.
        val nsdFireTvList = mutableListOf<NsdCastDevice>()
        val nsdAirPlayList = mutableListOf<NsdCastDevice>()
        val nsdKodiList = mutableListOf<NsdCastDevice>()
        val nsdCastBeamTvList = mutableListOf<NsdCastDevice>()
        for (nsd in unmatchedNsd) {
            when (nsd.protocol) {
                CastProtocol.CHROMECAST -> {
                    combined.add(
                        DiscoveredRenderer(
                            id = nsd.id,
                            name = nsd.serviceName,
                            displayName = nsd.displayName,
                            type = "chromecast",
                            canVideo = nsd.canVideo,
                            canAudio = nsd.canAudio,
                            source = DiscoverySource.NSD,
                            protocol = CastProtocol.CHROMECAST,
                            ipAddress = nsd.ipAddress,
                            port = nsd.port,
                            modelName = nsd.modelName
                        )
                    )
                }
                CastProtocol.AIRPLAY -> nsdAirPlayList.add(nsd)
                CastProtocol.KODI -> nsdKodiList.add(nsd)
                CastProtocol.CASTBEAM_TV -> nsdCastBeamTvList.add(nsd)
                else -> nsdFireTvList.add(nsd)
            }
        }

        // Merge SSDP smart TVs (DLNA/UPnP, Roku ECP, DIAL), NSD AirPlay receivers, and NSD Fire TVs.
        for (ssdp in ssdpDevices.values) {
            val existingIdx = combined.indexOfFirst {
                !it.ipAddress.isNullOrBlank() && it.ipAddress == ssdp.ipAddress
            }
            val candidate = DiscoveredRenderer(
                id = ssdp.id,
                name = ssdp.udn,
                displayName = ssdp.displayName,
                type = ssdp.protocol.name.lowercase(Locale.US),
                canVideo = ssdp.canVideo,
                canAudio = ssdp.canAudio,
                source = DiscoverySource.SSDP,
                protocol = ssdp.protocol,
                ipAddress = ssdp.ipAddress,
                port = ssdp.port,
                modelName = ssdp.modelName,
                manufacturer = ssdp.manufacturer,
                avTransportUrl = ssdp.avTransportUrl,
                renderingControlUrl = ssdp.renderingControlUrl,
                dialApplicationUrl = ssdp.dialApplicationUrl
            )
            if (existingIdx < 0) {
                combined.add(candidate)
            } else {
                val existing = combined[existingIdx]
                if (protocolPriority(candidate.protocol) > protocolPriority(existing.protocol)) {
                    combined[existingIdx] = candidate
                }
            }
        }

        for (airplay in nsdAirPlayList) {
            val candidate = DiscoveredRenderer(
                id = airplay.id,
                name = airplay.serviceName,
                displayName = airplay.displayName,
                type = "airplay",
                canVideo = airplay.canVideo,
                canAudio = airplay.canAudio,
                source = DiscoverySource.NSD,
                protocol = CastProtocol.AIRPLAY,
                ipAddress = airplay.ipAddress,
                port = airplay.port,
                modelName = airplay.modelName,
                manufacturer = "AirPlay"
            )
            // Keep AirPlay visible even when a smart TV also exposes DLNA/Roku, upgrading any DIAL-only entry.
            val dialIdx = combined.indexOfFirst {
                it.protocol == CastProtocol.DIAL &&
                    !it.ipAddress.isNullOrBlank() &&
                    it.ipAddress == airplay.ipAddress
            }
            val dupAirPlay = combined.any {
                it.protocol == CastProtocol.AIRPLAY &&
                    !it.ipAddress.isNullOrBlank() &&
                    it.ipAddress == airplay.ipAddress
            }
            if (dialIdx >= 0) {
                combined[dialIdx] = candidate
            } else if (!dupAirPlay) {
                combined.add(candidate)
            }
        }

        // Add manually configured Kodi devices (always visible even if mDNS isn't broadcast on the LAN).
        for (manual in manualKodiDevices) {
            val candidate = DiscoveredRenderer(
                id = manual.id,
                name = manual.id,
                displayName = manual.displayName,
                type = "kodi",
                canVideo = true,
                canAudio = true,
                source = DiscoverySource.NSD,
                protocol = CastProtocol.KODI,
                ipAddress = manual.ipAddress,
                port = manual.port,
                modelName = listOfNotNull("Kodi", manual.versionLabel).joinToString(" "),
                manufacturer = "Kodi",
                kodiUsername = manual.username,
                kodiPassword = manual.password,
                isManual = true
            )
            val dialIdx = combined.indexOfFirst {
                it.protocol == CastProtocol.DIAL &&
                    !it.ipAddress.isNullOrBlank() &&
                    it.ipAddress == manual.ipAddress
            }
            if (dialIdx >= 0) {
                combined[dialIdx] = candidate
            } else {
                combined.add(candidate)
            }
        }

        // Merge NSD-discovered Kodi devices, preserving saved credentials if the same IP was added manually.
        for (kodi in nsdKodiList) {
            val dupKodi = combined.any {
                it.protocol == CastProtocol.KODI &&
                    !it.ipAddress.isNullOrBlank() &&
                    it.ipAddress == kodi.ipAddress
            }
            if (dupKodi) continue
            val candidate = DiscoveredRenderer(
                id = kodi.id,
                name = kodi.serviceName,
                displayName = kodi.displayName,
                type = "kodi",
                canVideo = kodi.canVideo,
                canAudio = kodi.canAudio,
                source = DiscoverySource.NSD,
                protocol = CastProtocol.KODI,
                ipAddress = kodi.ipAddress,
                port = kodi.port,
                modelName = kodi.modelName,
                manufacturer = "Kodi"
            )
            val dialIdx = combined.indexOfFirst {
                it.protocol == CastProtocol.DIAL &&
                    !it.ipAddress.isNullOrBlank() &&
                    it.ipAddress == kodi.ipAddress
            }
            if (dialIdx >= 0) {
                combined[dialIdx] = candidate
            } else {
                combined.add(candidate)
            }
        }

        // Add discovered CastBeam TV Companion built-in players (kept alongside Kodi/Chromecast on the same TV).
        for (tv in nsdCastBeamTvList) {
            val dupTv = combined.any {
                it.protocol == CastProtocol.CASTBEAM_TV &&
                    !it.ipAddress.isNullOrBlank() &&
                    it.ipAddress == tv.ipAddress
            }
            if (dupTv) continue
            combined.add(
                DiscoveredRenderer(
                    id = tv.id,
                    name = tv.serviceName,
                    displayName = tv.displayName,
                    type = "castbeam_tv",
                    canVideo = true,
                    canAudio = true,
                    source = DiscoverySource.NSD,
                    protocol = CastProtocol.CASTBEAM_TV,
                    ipAddress = tv.ipAddress,
                    port = tv.port,
                    modelName = tv.modelName ?: "Built-in TV Player",
                    manufacturer = "CastBeam"
                )
            )
        }

        for (fireTv in nsdFireTvList) {
            val alreadyPresent = combined.any {
                !it.ipAddress.isNullOrBlank() && it.ipAddress == fireTv.ipAddress
            }
            if (!alreadyPresent) {
                combined.add(
                    DiscoveredRenderer(
                        id = fireTv.id,
                        name = fireTv.serviceName,
                        displayName = fireTv.displayName,
                        type = "firetv",
                        canVideo = fireTv.canVideo,
                        canAudio = fireTv.canAudio,
                        source = DiscoverySource.NSD,
                        protocol = CastProtocol.DIAL,
                        ipAddress = fireTv.ipAddress,
                        port = fireTv.port,
                        modelName = fireTv.modelName,
                        manufacturer = "Amazon"
                    )
                )
            }
        }

        val sortedCombined = combined.sortedWith(
            compareBy<DiscoveredRenderer> { recentUsageRank(it) }
                .thenByDescending { protocolPriority(it.protocol) }
                .thenBy { it.displayName.lowercase(Locale.US) }
        )

        var updatedSelectionSnapshot: DiscoveredRenderer? = null
        _snapshot.update { state ->
            val currentSel = state.selectedRenderer
            val updatedSelection = currentSel?.let { sel ->
                sortedCombined.firstOrNull { it.id == sel.id }
                    ?: sortedCombined.firstOrNull { cand ->
                        cand.protocol == sel.protocol &&
                            !sel.ipAddress.isNullOrBlank() &&
                            cand.ipAddress == sel.ipAddress
                    }
                    ?: sortedCombined.firstOrNull { cand ->
                        !sel.ipAddress.isNullOrBlank() && cand.ipAddress == sel.ipAddress
                    }
                    ?: sortedCombined.firstOrNull { cand ->
                        normalizeDeviceName(cand.displayName) == normalizeDeviceName(sel.displayName)
                    }
            }
            updatedSelectionSnapshot = updatedSelection
            state.copy(
                renderers = sortedCombined,
                selectedRenderer = updatedSelection
            )
        }

        // Keep native/active renderer pointers in sync OUTSIDE _snapshot.update,
        // and never call mediaPlayer.setRenderer() mid-stream (that breaks or crashes active playback).
        val sel = updatedSelectionSnapshot
        if (sel != null) {
            if (sel.protocol != CastProtocol.CHROMECAST) {
                activeExternalDevice = sel
                activeNsdDevice = null
            } else if (activeRendererItem == null) {
                val nativeItem = rendererItems[sel.id]?.takeUnless { isNativeReleased(it) }
                val playerIdle = !isActivelyStreaming() && (try { mediaPlayer?.isPlaying != true } catch (_: Throwable) { true })
                if (nativeItem != null && playerIdle) {
                    val rc = try {
                        mediaPlayer?.setRenderer(nativeItem) ?: -1
                    } catch (_: Throwable) {
                        -1
                    }
                    if (rc == 0) {
                        setActiveRendererItem(nativeItem)
                        activeNsdDevice = null
                        activeExternalDevice = null
                    }
                } else if (sel.source == DiscoverySource.NSD) {
                    activeNsdDevice = sel
                    activeExternalDevice = null
                }
            }
        }
    }

    private fun readRendererFlags(item: RendererItem): Int? {
        return try {
            val field = RendererItem::class.java.getDeclaredField("flags")
            field.isAccessible = true
            field.getInt(item)
        } catch (_: Throwable) {
            null
        }
    }

    private fun buildRendererKey(item: RendererItem): String =
        "${item.name.orEmpty()}|${item.type.orEmpty()}|${item.displayName.orEmpty()}"

    private fun stopPlayerSafelyForRendererSwitch(player: MediaPlayer?) {
        if (player == null) return
        val wasStreaming = isActivelyStreaming()
        isRestartingPlayback = wasStreaming
        try {
            if (player.isPlaying || wasStreaming) {
                player.stop()
            }
        } catch (_: Throwable) {
        } finally {
            isRestartingPlayback = false
        }
    }

    fun selectRendererById(rendererId: String?): Boolean {
        val player = mediaPlayer
        if (rendererId == null) {
            if (activeExternalDevice != null) {
                externalController.stop(emitState = false)
            }
            if (castV2Controller.hasActiveSession()) {
                castV2Controller.stop(emitState = false)
            }
            castV2ActiveForCurrentStream = false
            LocalStreamProxy.pinActiveUrl(null)
            detachLocalVideoLayout()
            userRequestedStop = true
            cancelLiveReconnect()
            stopPlayerSafelyForRendererSwitch(player)
            setActiveRendererItem(null)
            activeNsdDevice = null
            activeExternalDevice = null
            try {
                player?.setRenderer(null)
            } catch (_: Throwable) {
            }
            _snapshot.update { it.copy(selectedRenderer = null) }
            return true
        }

        val target = rendererItems[rendererId]?.takeUnless { isNativeReleased(it) }
        val model = _snapshot.value.renderers.firstOrNull { it.id == rendererId }

        if (target != null) {
            if (player == null) return false
            if (activeExternalDevice != null) {
                externalController.stop(emitState = false)
            }
            if (castV2Controller.hasActiveSession()) {
                castV2Controller.stop(emitState = false)
            }
            castV2ActiveForCurrentStream = false
            cancelLiveReconnect()
            // Detach local AWindow / TextureView and stop local stream BEFORE switching native renderer
            // to prevent LibVLC AWindow / sout teardown crashes.
            detachLocalVideoLayout()
            stopPlayerSafelyForRendererSwitch(player)
            val rc = try {
                player.setRenderer(target)
            } catch (t: Throwable) {
                Log.w(TAG, "player.setRenderer threw for ${model?.displayName ?: rendererId}", t)
                -1
            }
            if (rc == 0) {
                setActiveRendererItem(target)
                activeNsdDevice = null
                activeExternalDevice = null
                _snapshot.update { it.copy(selectedRenderer = model, lastErrorMessage = null) }
                return true
            } else {
                // Fall back to NSD sout=#chromecast{ip,port} if model has an IP address
                if (model != null && !model.ipAddress.isNullOrBlank()) {
                    setActiveRendererItem(null)
                    activeNsdDevice = model
                    activeExternalDevice = null
                    try {
                        player.setRenderer(null)
                    } catch (_: Throwable) {
                    }
                    _snapshot.update { it.copy(selectedRenderer = model, lastErrorMessage = null) }
                    return true
                }
                _snapshot.update {
                    it.copy(lastErrorMessage = "Failed to bind renderer ${target.displayName}")
                }
                return false
            }
        }

        if (model == null) return false
        if (model.protocol != CastProtocol.CHROMECAST) {
            // DLNA, Roku ECP, or DIAL (Fire TV) device
            if (castV2Controller.hasActiveSession()) {
                castV2Controller.stop(emitState = false)
            }
            castV2ActiveForCurrentStream = false
            cancelLiveReconnect()
            detachLocalVideoLayout()
            stopPlayerSafelyForRendererSwitch(player)
            setActiveRendererItem(null)
            activeNsdDevice = null
            activeExternalDevice = model
            try {
                player?.setRenderer(null)
            } catch (_: Throwable) {
            }
            _snapshot.update { it.copy(selectedRenderer = model, lastErrorMessage = null) }
            return true
        }

        // NSD-discovered Chromecast / Shield TV (uses sout=#chromecast{ip,port})
        if (model.ipAddress.isNullOrBlank()) return false
        if (activeExternalDevice != null) {
            externalController.stop(emitState = false)
        }
        if (castV2Controller.hasActiveSession()) {
            castV2Controller.stop(emitState = false)
        }
        castV2ActiveForCurrentStream = false
        cancelLiveReconnect()
        detachLocalVideoLayout()
        stopPlayerSafelyForRendererSwitch(player)
        setActiveRendererItem(null)
        activeNsdDevice = model
        activeExternalDevice = null
        try {
            player?.setRenderer(null)
        } catch (_: Throwable) {
        }
        _snapshot.update { it.copy(selectedRenderer = model, lastErrorMessage = null) }
        return true
    }

    fun attachLocalVideoLayout(layout: VLCVideoLayout) {
        val player = mediaPlayer ?: return
        if (activeRendererItem != null || activeNsdDevice != null || activeExternalDevice != null) return
        if (attachedVideoLayout === layout) return
        try {
            detachLocalVideoLayout()
            // Use TextureView so local video blends cleanly with Compose transforms/rounded corners
            // and recovers cleanly when returning from background.
            player.attachViews(layout, null, false, true)
            attachedVideoLayout = layout
            if (player.isPlaying || hasStartedPlaying) {
                player.updateVideoSurfaces()
            }
            _snapshot.update { it.copy(isLocalVideoAttached = true) }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed attaching VLCVideoLayout", t)
        }
    }

    fun detachLocalVideoLayout() {
        val player = mediaPlayer ?: return
        if (attachedVideoLayout != null) {
            try {
                player.detachViews()
            } catch (_: Throwable) {
            }
            attachedVideoLayout = null
            _snapshot.update { it.copy(isLocalVideoAttached = false) }
        }
    }

    fun playUrl(
        url: String,
        title: String,
        extension: String,
        forceLocal: Boolean = false,
        startTimeMs: Long = 0L,
        audioTrackId: Int? = null,
        audioTrackIndex: Int? = null,
        preserveMetadata: Boolean = false,
        httpReferer: String? = null,
        httpUserAgent: String? = null,
        httpCookies: String? = null,
        videoInfo: VideoStreamInfo? = null
    ) {
        if (forceLocal && (activeRendererItem != null || activeNsdDevice != null || activeExternalDevice != null)) {
            selectRendererById(null)
        }
        // Pin active stream proxy session so browsing never evicts it mid-cast
        LocalStreamProxy.pinActiveUrl(url)

        val externalTarget = if (!forceLocal) activeExternalDevice else null
        if (externalTarget != null) {
            val normalizedExt = extension.lowercase(Locale.US)
            playbackGeneration.incrementAndGet()
            activeMediaGeneration = playbackGeneration.get()
            userRequestedStop = false
            lastPlaybackUrl = url
            lastPlaybackTitle = title
            lastPlaybackExtension = normalizedExt
            cancelTvOverlayNudge()
            stopPlaybackPoll()
            cancelMetadataProbe()
            // Ensure LibVLC isn't still playing locally or casting elsewhere
            isRestartingPlayback = true
            try {
                mediaPlayer?.stop()
            } catch (_: Throwable) {
            }
            isRestartingPlayback = false
            detachLocalVideoLayout()

            _snapshot.update {
                it.copy(
                    currentUrl = url,
                    currentTitle = title,
                    currentExtension = normalizedExt.uppercase(Locale.US),
                    isTranscodingActive = false,
                    phase = PlaybackPhase.OPENING,
                    bufferingPercent = 0f,
                    positionMs = startTimeMs.coerceAtLeast(0L),
                    durationMs = 0L,
                    isSeekable = false,
                    isMetadataLoading = false,
                    isMetadataParsed = true,
                    isLiveStream = normalizedExt == "m3u8" || normalizedExt == "mpd",
                    audioTracks = emptyList(),
                    selectedAudioTrackId = -1,
                    subtitleTracks = emptyList(),
                    selectedSubtitleTrackId = -1,
                    lastErrorMessage = null
                )
            }
            acquirePlaybackLocks()
            CastPlaybackService.startOrUpdate(appContext)
            externalController.play(
                renderer = externalTarget,
                streamUrl = url,
                title = title,
                extension = normalizedExt,
                startTimeMs = startTimeMs,
                httpReferer = httpReferer,
                httpUserAgent = httpUserAgent,
                httpCookies = httpCookies
            )
            return
        }

        if (externalController.hasActiveSession()) {
            externalController.stop(emitState = false)
        }

        val normalizedExtEarly = extension.lowercase(Locale.US)
        val isAdaptiveEarly = normalizedExtEarly == "m3u8" || normalizedExtEarly == "mpd"
        val isSameRestartEarly = preserveMetadata && url == lastPlaybackUrl
        val wasInternalReconnectEarly = isInternalReconnect
        val wasCastV2Fallback = isCastV2FallbackAttempt
        val selectedRenderer = _snapshot.value.selectedRenderer
        val effectiveReferer = if (!isSameRestartEarly) httpReferer else httpReferer ?: lastHttpReferer
        val effectiveUserAgent = if (!isSameRestartEarly) httpUserAgent else httpUserAgent ?: lastHttpUserAgent
        val effectiveCookies = if (!isSameRestartEarly) httpCookies else httpCookies ?: lastHttpCookies
        val effectiveVideoInfo = when {
            videoInfo != null -> videoInfo
            isSameRestartEarly && lastVideoInfo != null -> lastVideoInfo
            else -> VideoCompatibilityInspector.inferFromHints(title = title, url = url)
        }
        lastVideoInfo = effectiveVideoInfo

        val canUseDirectCastV2 = !forceLocal &&
            !wasCastV2Fallback &&
            selectedRenderer != null &&
            selectedRenderer.protocol == CastProtocol.CHROMECAST &&
            !selectedRenderer.ipAddress.isNullOrBlank() &&
            VideoCompatibilityInspector.canUseDirectCastV2(
                renderer = selectedRenderer,
                extension = normalizedExtEarly,
                settings = currentSettings,
                videoInfo = effectiveVideoInfo
            ) &&
            effectiveReferer.isNullOrBlank() &&
            effectiveUserAgent.isNullOrBlank() &&
            effectiveCookies.isNullOrBlank() &&
            !url.contains("127.0.0.1") &&
            !url.contains("localhost")

        if (canUseDirectCastV2 && selectedRenderer != null) {
            playbackGeneration.incrementAndGet()
            activeMediaGeneration = playbackGeneration.get()
            isInternalReconnect = false
            isCastV2FallbackAttempt = false
            lastForcedH264Transcode = false
            lastAutoRetryWithH264Url = null
            userRequestedStop = false
            cancelLiveReconnect()
            cancelTvOverlayNudge()
            stopPlaybackPoll()
            cancelMetadataProbe()
            if (!wasInternalReconnectEarly && !isSameRestartEarly) {
                liveReconnectAttempts = 0
                lastHealthyPlayAtMs = 0L
            }
            lastPlaybackUrl = url
            lastPlaybackTitle = title
            lastPlaybackExtension = normalizedExtEarly
            lastHttpReferer = null
            lastHttpUserAgent = null
            lastHttpCookies = null
            castV2ActiveForCurrentStream = true

            // Stop any prior LibVLC stream cleanly before handing playback to direct Cast v2
            isRestartingPlayback = true
            try {
                if (mediaPlayer?.isPlaying == true) mediaPlayer?.stop()
            } catch (_: Throwable) {
            }
            isRestartingPlayback = false
            detachLocalVideoLayout()

            _snapshot.update {
                it.copy(
                    currentUrl = url,
                    currentTitle = title,
                    currentExtension = normalizedExtEarly.uppercase(Locale.US),
                    isTranscodingActive = false,
                    phase = PlaybackPhase.OPENING,
                    bufferingPercent = 0f,
                    positionMs = startTimeMs.coerceAtLeast(0L),
                    durationMs = 0L,
                    isSeekable = true,
                    isMetadataLoading = false,
                    isMetadataParsed = true,
                    isLiveStream = false,
                    audioTracks = emptyList(),
                    selectedAudioTrackId = -1,
                    subtitleTracks = emptyList(),
                    selectedSubtitleTrackId = -1,
                    lastErrorMessage = null
                )
            }
            acquirePlaybackLocks()
            CastPlaybackService.startOrUpdate(appContext)
            castV2Controller.play(
                renderer = selectedRenderer,
                streamUrl = url,
                title = title,
                extension = normalizedExtEarly,
                startTimeMs = startTimeMs,
                isLiveHint = false
            )
            return
        }

        if (castV2Controller.hasActiveSession()) {
            castV2Controller.stop(emitState = false)
        }
        castV2ActiveForCurrentStream = false
        isCastV2FallbackAttempt = false

        val vlc = libVLC
        val player = mediaPlayer
        if (vlc == null || player == null) {
            _snapshot.update {
                it.copy(
                    phase = PlaybackPhase.ERROR,
                    lastErrorMessage = "LibVLC backend is not initialized yet."
                )
            }
            return
        }

        // When routing through LibVLC on the phone, convert any LAN proxy URL to loopback
        // so LibVLC pulls locally instead of hairpinning through Wi-Fi.
        val playbackSourceUrl = if (LocalStreamProxy.isProxyUrl(url)) {
            LocalStreamProxy.toLoopbackUrl(url)
        } else {
            url
        }

        try {
            val normalizedExt = extension.lowercase(Locale.US)
            val isAdaptiveStream = normalizedExt == "m3u8" || normalizedExt == "mpd"
            val isSameMediaRestart = preserveMetadata &&
                (playbackSourceUrl == lastPlaybackUrl || url == lastPlaybackUrl)
            val wasInternalReconnect = isInternalReconnect
            isInternalReconnect = false
            userRequestedStop = false
            cancelLiveReconnect()
            if (!wasInternalReconnect && !isSameMediaRestart) {
                liveReconnectAttempts = 0
                lastHealthyPlayAtMs = 0L
                lastAutoRetryWithH264Url = null
            }
            isRestartingPlayback = isActivelyStreaming()
            val newGen = playbackGeneration.incrementAndGet()
            activeMediaGeneration = newGen
            lastPlaybackUrl = playbackSourceUrl
            lastPlaybackTitle = title
            lastPlaybackExtension = normalizedExt
            hasStartedPlaying = false
            lastObservedTimeMs = startTimeMs.coerceAtLeast(0L)
            pendingStartSeekMs = if (startTimeMs > 2_000L) startTimeMs else 0L
            cancelSeekWatchdog()
            openingStartedAtMs = System.currentTimeMillis()

            if (!isSameMediaRestart) {
                parsedDurationMs = 0L
                parsedAudioTracks = emptyList()
                parsedSubtitleTracks = emptyList()
                preferredAudioTrackId = audioTrackId
                preferredAudioTrackIndex = audioTrackIndex
                preferredSubtitleTrackId = -1
                userSelectedAudioTrack = audioTrackId != null
                userSelectedSubtitleTrack = false
                didAutoSelectEnglishAudio = false
                didApplyDefaultSubtitle = false
                didNudgeTvOverlay = false
                cancelTvOverlayNudge()
                lastHttpReferer = httpReferer?.takeIf { it.isNotBlank() }
                lastHttpUserAgent = httpUserAgent?.takeIf { it.isNotBlank() }
                lastHttpCookies = httpCookies?.takeIf { it.isNotBlank() }
            } else {
                if (audioTrackId != null) preferredAudioTrackId = audioTrackId
                if (audioTrackIndex != null) preferredAudioTrackIndex = audioTrackIndex
                if (!httpReferer.isNullOrBlank()) lastHttpReferer = httpReferer
                if (!httpUserAgent.isNullOrBlank()) lastHttpUserAgent = httpUserAgent
                if (!httpCookies.isNullOrBlank()) lastHttpCookies = httpCookies
            }

            val currentRenderer = activeRendererItem?.takeUnless { isNativeReleased(it) }
            if (activeRendererItem != null && currentRenderer == null) {
                setActiveRendererItem(null)
                if (activeNsdDevice == null) {
                    activeNsdDevice = _snapshot.value.selectedRenderer
                }
            }
            val nsdTarget = activeNsdDevice
            val isCasting = currentRenderer != null || nsdTarget != null
            val selectedSnapRenderer = _snapshot.value.selectedRenderer
            val chromecastTargetIp = selectedSnapRenderer?.ipAddress
                ?: nsdTarget?.ipAddress
                ?: currentRenderer?.let { item ->
                    val norm = normalizeDeviceName(item.displayName.orEmpty().ifBlank { item.name.orEmpty() })
                    nsdDevices.values.firstOrNull {
                        it.protocol == CastProtocol.CHROMECAST && normalizeDeviceName(it.displayName) == norm
                    }?.ipAddress
                }
            val chromecastTargetPort = selectedSnapRenderer?.port
                ?: nsdTarget?.port
                ?: 8009
            val caps = ChromecastCapabilities.forRenderer(selectedSnapRenderer)
            val isChromecastTarget = isCasting &&
                (selectedSnapRenderer == null || selectedSnapRenderer.protocol == CastProtocol.CHROMECAST)
            val needsForcedH264Transcode = isChromecastTarget &&
                VideoCompatibilityInspector.requiresVideoTranscode(
                    renderer = selectedSnapRenderer,
                    settings = currentSettings,
                    videoInfo = effectiveVideoInfo
                )
            lastForcedH264Transcode = needsForcedH264Transcode

            val effectiveChromecastQuality = if (!caps.supports4k &&
                currentSettings.quality == TranscodeQuality.HIGH
            ) {
                // High (0) omits maxwidth/maxheight in libvlc chromecast sout; clamp to Medium (1080p)
                // on 1080p/legacy Chromecasts so fallback encodes never exceed receiver capabilities.
                TranscodeQuality.MEDIUM.vlcValue
            } else {
                currentSettings.quality.vlcValue
            }

            val containerNeedsTranscode = normalizedExt in TRANSCODE_EXTENSIONS
            val shouldApplyTranscode = isCasting &&
                (needsForcedH264Transcode ||
                    (currentSettings.autoTranscodeContainers && containerNeedsTranscode) ||
                    currentSettings.quality != TranscodeQuality.HIGH)

            val isHeavyCast = isCasting && (needsForcedH264Transcode || containerNeedsTranscode)
            val effectiveNetworkCaching = when {
                isHeavyCast -> maxOf(currentSettings.networkCachingMs, 8_000)
                isCasting -> maxOf(currentSettings.networkCachingMs, 5_000)
                isAdaptiveStream -> maxOf(currentSettings.networkCachingMs, 4_000)
                else -> currentSettings.networkCachingMs
            }

            val media = Media(vlc, Uri.parse(playbackSourceUrl))
            media.addOption(":network-caching=$effectiveNetworkCaching")
            media.addOption(":live-caching=${maxOf(effectiveNetworkCaching, 4_000)}")
            if (!isAdaptiveStream || isCasting) {
                media.addOption(":http-reconnect")
            }
            if (isAdaptiveStream) {
                media.addOption(":adaptive-livedelay=4000")
                media.addOption(":adaptive-maxbuffer=30000")
                media.addOption(":adaptive-logic=nearoptimal")
            }
            if (isCasting) {
                val muxCacheMs = if (isHeavyCast) 8_000 else 5_000
                media.addOption(":file-caching=$muxCacheMs")
                media.addOption(":sout-keep")
                media.addOption(":sout-mux-caching=$muxCacheMs")
                media.addOption(":sout-chromecast-sout-mux-caching=$muxCacheMs")
                // Speed up headless software decoding on phone CPU for high-bitrate (5-13 GB) streams
                media.addOption(":avcodec-threads=0")
                media.addOption(":avcodec-fast")
                media.addOption(":avcodec-skiploopfilter=1")
            }
            lastHttpReferer?.let { media.addOption(":http-referrer=$it") }
            lastHttpUserAgent?.let { media.addOption(":http-user-agent=$it") }
            lastHttpCookies?.let { media.addOption(":http-cookies=$it") }
            media.addOption(":sout-chromecast-audio-passthrough=${currentSettings.audioPassthrough}")
            media.addOption(":sout-chromecast-conversion-quality=$effectiveChromecastQuality")
            media.addOption(":sout-chromecast-show-perf-warning=0")
            media.addOption(":no-video-title-show")
            media.addOption(":no-osd")
            media.addOption(":audio-language=en,eng,english")

            if (!isCasting && preferredSubtitleTrackId >= 0) {
                media.addOption(":sub-track-id=$preferredSubtitleTrackId")
            } else {
                media.addOption(":sub-track=-1")
            }

            if (isCasting) {
                val chosenTrackId = preferredAudioTrackId
                val chosenTrackIdx = preferredAudioTrackIndex
                if (chosenTrackId != null && chosenTrackId >= 0) {
                    media.addOption(":no-sout-all")
                    media.addOption(":audio-track-id=$chosenTrackId")
                } else if (chosenTrackIdx != null && chosenTrackIdx >= 0) {
                    media.addOption(":no-sout-all")
                    media.addOption(":audio-track=$chosenTrackIdx")
                }
            }

            val canApplyStartTime = startTimeMs > 2_000L
            appliedStartTimeOnPlay = canApplyStartTime
            if (canApplyStartTime) {
                val startSec = String.format(Locale.US, "%.1f", startTimeMs / 1000.0)
                media.addOption(":start-time=$startSec")
                pendingSeekTargetMs = startTimeMs
                pendingSeekOriginMs = 0L
                seekHoldUntilMs = System.currentTimeMillis() + 6_500L
            } else {
                pendingSeekTargetMs = -1L
                pendingSeekOriginMs = -1L
                seekHoldUntilMs = 0L
            }

            if (isCasting) {
                // Headless sout casting has no local Android Surface; MediaCodec opaque surface
                // frames break VLC sout video transcoding, causing audio-only black-screen casting.
                media.setHWDecoderEnabled(false, false)
            } else {
                when (currentSettings.hwDecodeMode) {
                    HwDecodeMode.AUTO -> media.setHWDecoderEnabled(true, false)
                    HwDecodeMode.ENABLED -> media.setHWDecoderEnabled(true, true)
                    HwDecodeMode.DISABLED -> media.setHWDecoderEnabled(false, false)
                }
            }

            // Cleanly stop any prior LibVLC stream and detach local surface before switching renderer
            // or setting new media, avoiding native vout/sout race crashes.
            if (currentRenderer != null || activeNsdDevice != null) {
                detachLocalVideoLayout()
            }
            try {
                if (player.isPlaying) {
                    player.stop()
                }
            } catch (_: Throwable) {
            }

            if (needsForcedH264Transcode && !chromecastTargetIp.isNullOrBlank()) {
                val is4kSource = (effectiveVideoInfo?.height ?: 0) >= 1440 ||
                    (effectiveVideoInfo?.width ?: 0) >= 2560
                val downscaleForCpu = caps.isLegacyHardware && is4kSource
                val targetMaxW = when {
                    downscaleForCpu -> 1280
                    currentSettings.quality == TranscodeQuality.HIGH ||
                        currentSettings.quality == TranscodeQuality.MEDIUM -> minOf(caps.maxWidth, 1920)
                    else -> minOf(caps.maxWidth, 1280)
                }
                val targetMaxH = when {
                    downscaleForCpu -> 720
                    currentSettings.quality == TranscodeQuality.HIGH ||
                        currentSettings.quality == TranscodeQuality.MEDIUM -> minOf(caps.maxHeight, 1080)
                    else -> minOf(caps.maxHeight, 720)
                }
                val targetVbKbps = when {
                    downscaleForCpu && currentSettings.quality == TranscodeQuality.HIGH -> 4200
                    downscaleForCpu -> 3200
                    currentSettings.quality == TranscodeQuality.HIGH -> 5500
                    currentSettings.quality == TranscodeQuality.MEDIUM -> 4000
                    currentSettings.quality == TranscodeQuality.LOW -> 2200
                    else -> 3800
                }
                val maxRateKbps = (targetVbKbps * 1.25f).toInt()
                val bufSizeKbps = targetVbKbps * 2
                // Use ultrafast + multi-threading + VBV cap so mobile ARM CPUs keep up in real time
                // on heavy 5-13 GB HEVC/10-bit/4K streams without starving older Chromecasts.
                val soutChain = "#transcode{threads=0,vcodec=h264,venc=x264{preset=ultrafast,profile=main,level=4.1,bframes=0,vbv-maxrate=$maxRateKbps,vbv-bufsize=$bufSizeKbps},vb=$targetVbKbps,maxwidth=$targetMaxW,maxheight=$targetMaxH}:chromecast{ip=$chromecastTargetIp,port=$chromecastTargetPort}"
                Log.i(TAG, "Forcing Chromecast-compatible H.264 transcode: $soutChain")
                player.setRenderer(null)
                media.addOption(":sout=$soutChain")
                media.addOption(":demux-filter=demux_chromecast")
            } else if (currentRenderer != null) {
                val rc = try {
                    player.setRenderer(currentRenderer)
                } catch (_: Throwable) {
                    -1
                }
                if (rc != 0) {
                    if (!chromecastTargetIp.isNullOrBlank()) {
                        player.setRenderer(null)
                        media.addOption(":sout=#chromecast{ip=$chromecastTargetIp,port=$chromecastTargetPort}")
                        media.addOption(":demux-filter=demux_chromecast")
                    } else {
                        throw IllegalStateException("Cast device disconnected before stream started.")
                    }
                }
            } else if (nsdTarget != null && !nsdTarget.ipAddress.isNullOrBlank()) {
                player.setRenderer(null)
                media.addOption(":sout=#chromecast{ip=${nsdTarget.ipAddress},port=${nsdTarget.port}}")
                media.addOption(":demux-filter=demux_chromecast")
            } else {
                player.setRenderer(null)
            }

            player.media = media
            media.release()

            acquirePlaybackLocks()

            val initialDuration = if (isSameMediaRestart) parsedDurationMs else 0L
            val initialAudio = if (isSameMediaRestart) parsedAudioTracks else emptyList()
            val initialSubs = if (isSameMediaRestart) parsedSubtitleTracks else emptyList()

            _snapshot.update {
                it.copy(
                    currentUrl = url,
                    currentTitle = title,
                    currentExtension = normalizedExt.uppercase(Locale.US),
                    isTranscodingActive = shouldApplyTranscode,
                    phase = PlaybackPhase.OPENING,
                    bufferingPercent = 0f,
                    positionMs = startTimeMs.coerceAtLeast(0L),
                    durationMs = initialDuration,
                    isSeekable = initialDuration > 0L || !isAdaptiveStream,
                    isMetadataLoading = !isSameMediaRestart && !isAdaptiveStream,
                    isMetadataParsed = isSameMediaRestart || isAdaptiveStream,
                    isLiveStream = false,
                    audioTracks = initialAudio,
                    selectedAudioTrackId = preferredAudioTrackId ?: -1,
                    subtitleTracks = initialSubs,
                    selectedSubtitleTrackId = if (isSameMediaRestart) it.selectedSubtitleTrackId else -1,
                    lastErrorMessage = null
                )
            }

            isRestartingPlayback = false
            player.play()
            startPlaybackPoll()
            // Keep the process, WakeLock, Wi-Fi lock, and LibVLC HTTP relay alive when minimized
            CastPlaybackService.startOrUpdate(appContext)

            // Skip competing metadata probe on adaptive HLS/DASH livestreams so we don't open
            // a duplicate connection that can throttle or kick single-session live feeds.
            if (!isSameMediaRestart && !isAdaptiveStream) {
                startMetadataProbe(vlc, playbackSourceUrl, normalizedExt)
            }
        } catch (t: Throwable) {
            isRestartingPlayback = false
            Log.e(TAG, "Failed to start playback for $url", t)
            stopPlaybackPoll()
            releasePlaybackLocks()
            CastPlaybackService.stop(appContext)
            _snapshot.update {
                it.copy(
                    phase = PlaybackPhase.ERROR,
                    isMetadataLoading = false,
                    lastErrorMessage = t.localizedMessage ?: "Unable to open video stream."
                )
            }
        }
    }

    fun togglePlayPause() {
        if (activeExternalDevice != null) {
            externalController.togglePlayPause()
            return
        }
        if (castV2Controller.hasActiveSession()) {
            castV2Controller.togglePlayPause()
            return
        }
        val player = mediaPlayer ?: return
        cancelTvOverlayNudge()
        try {
            val shouldPause = try {
                player.isPlaying
            } catch (_: Throwable) {
                _snapshot.value.phase == PlaybackPhase.PLAYING
            }
            if (shouldPause) {
                pausePlayback()
            } else {
                resumePlayback()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "togglePlayPause failed", t)
        }
    }

    fun pausePlayback() {
        if (activeExternalDevice != null) {
            if (_snapshot.value.phase == PlaybackPhase.PLAYING) {
                externalController.togglePlayPause()
            }
            return
        }
        if (castV2Controller.hasActiveSession()) {
            castV2Controller.pause()
            return
        }
        val player = mediaPlayer ?: return
        cancelTvOverlayNudge()
        lastUserPauseAtMs = System.currentTimeMillis()
        try {
            player.pause()
            _snapshot.update { it.copy(phase = PlaybackPhase.PAUSED) }
        } catch (t: Throwable) {
            Log.w(TAG, "pausePlayback failed", t)
        }
    }

    fun resumePlayback() {
        if (activeExternalDevice != null) {
            if (_snapshot.value.phase != PlaybackPhase.PLAYING) {
                externalController.togglePlayPause()
            }
            return
        }
        if (castV2Controller.hasActiveSession()) {
            castV2Controller.resume()
            return
        }
        val player = mediaPlayer ?: return
        cancelTvOverlayNudge()
        lastUserResumeAtMs = System.currentTimeMillis()
        try {
            player.play()
            _snapshot.update {
                it.copy(phase = PlaybackPhase.PLAYING, bufferingPercent = 100f)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "resumePlayback failed", t)
        }
    }

    /**
     * Re-triggers the Chromecast Default Media Receiver's PLAYING state transition
     * via a brief pause/play nudge so a stuck TV player bar/overlay fades out.
     */
    fun refreshTvOverlay(isAuto: Boolean = false) {
        val player = mediaPlayer ?: return
        val isCasting = activeRendererItem != null || activeNsdDevice != null
        if (!isCasting) return
        val phase = _snapshot.value.phase
        if (phase != PlaybackPhase.PLAYING && phase != PlaybackPhase.BUFFERING && phase != PlaybackPhase.OPENING) {
            return
        }
        if (isAuto && didNudgeTvOverlay) return
        didNudgeTvOverlay = true
        cancelTvOverlayNudge()
        try {
            isNudgingTvOverlay = true
            player.pause()
            val resumeRunnable = Runnable {
                pendingTvOverlayNudgeRunnable = null
                isNudgingTvOverlay = false
                if (isReleased) return@Runnable
                try {
                    if (_snapshot.value.phase != PlaybackPhase.STOPPED &&
                        _snapshot.value.phase != PlaybackPhase.ENDED &&
                        _snapshot.value.phase != PlaybackPhase.ERROR
                    ) {
                        mediaPlayer?.play()
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "TV overlay resume failed", t)
                }
            }
            pendingTvOverlayNudgeRunnable = resumeRunnable
            mainHandler.postDelayed(resumeRunnable, 240L)
        } catch (t: Throwable) {
            isNudgingTvOverlay = false
            Log.w(TAG, "TV overlay nudge failed", t)
        }
    }

    private fun scheduleAutoTvOverlayNudge() {
        val isCasting = activeRendererItem != null || activeNsdDevice != null
        if (!isCasting || didNudgeTvOverlay || pendingTvOverlayNudgeRunnable != null) return
        val nudge = Runnable {
            pendingTvOverlayNudgeRunnable = null
            if (!isReleased && _snapshot.value.phase == PlaybackPhase.PLAYING) {
                refreshTvOverlay(isAuto = true)
            }
        }
        pendingTvOverlayNudgeRunnable = nudge
        mainHandler.postDelayed(nudge, 6_000L)
    }

    private fun cancelTvOverlayNudge() {
        isNudgingTvOverlay = false
        pendingTvOverlayNudgeRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingTvOverlayNudgeRunnable = null
    }

    fun beginOpeningStream(title: String?, url: String?, extension: String?) {
        val cleanUrl = url?.takeIf { it.isNotBlank() } ?: return
        val normalizedExt = extension.orEmpty().trim().lowercase(Locale.US)
        playbackGeneration.incrementAndGet()
        activeMediaGeneration = playbackGeneration.get()
        userRequestedStop = false
        cancelLiveReconnect()
        cancelTvOverlayNudge()
        stopPlaybackPoll()
        cancelMetadataProbe()
        _snapshot.update {
            it.copy(
                currentUrl = cleanUrl,
                currentTitle = title?.takeIf { t -> t.isNotBlank() } ?: it.currentTitle ?: "Video Stream",
                currentExtension = normalizedExt.uppercase(Locale.US),
                isTranscodingActive = false,
                phase = PlaybackPhase.OPENING,
                bufferingPercent = 0f,
                positionMs = 0L,
                durationMs = 0L,
                isSeekable = false,
                isMetadataLoading = true,
                isMetadataParsed = false,
                isLiveStream = normalizedExt == "m3u8" || normalizedExt == "mpd",
                audioTracks = emptyList(),
                selectedAudioTrackId = -1,
                subtitleTracks = emptyList(),
                selectedSubtitleTrackId = -1,
                lastErrorMessage = null
            )
        }
    }

    fun reportStreamError(title: String?, url: String?, message: String) {
        _snapshot.update {
            it.copy(
                phase = PlaybackPhase.ERROR,
                currentTitle = title?.takeIf { t -> t.isNotBlank() } ?: it.currentTitle,
                currentUrl = url?.takeIf { u -> u.isNotBlank() } ?: it.currentUrl,
                isMetadataLoading = false,
                lastErrorMessage = message
            )
        }
    }

    fun stopPlayback() {
        userRequestedStop = true
        playbackGeneration.incrementAndGet()
        activeMediaGeneration = playbackGeneration.get()
        cancelLiveReconnect()
        LocalStreamProxy.pinActiveUrl(null)
        if (activeExternalDevice != null || externalController.hasActiveSession()) {
            externalController.stop(emitState = true)
            return
        }
        if (castV2Controller.hasActiveSession()) {
            castV2ActiveForCurrentStream = false
            castV2Controller.stop(emitState = true)
            return
        }
        val player = mediaPlayer ?: return
        isRestartingPlayback = false
        cancelSeekWatchdog()
        pendingSeekTargetMs = -1L
        pendingSeekOriginMs = -1L
        seekHoldUntilMs = 0L
        cancelTvOverlayNudge()
        stopPlaybackPoll()
        cancelMetadataProbe()
        hasStartedPlaying = false
        try {
            player.stop()
        } catch (_: Throwable) {
        }
        releasePlaybackLocks()
        _snapshot.update {
            it.copy(
                phase = PlaybackPhase.STOPPED,
                positionMs = 0L,
                bufferingPercent = 0f,
                isMetadataLoading = false
            )
        }
        CastPlaybackService.stop(appContext)
    }

    private fun cancelSeekWatchdog() {
        pendingSeekWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingSeekWatchdogRunnable = null
    }

    private fun isSeekHoldActive(nowMs: Long = System.currentTimeMillis()): Boolean =
        pendingSeekTargetMs >= 0L && nowMs < seekHoldUntilMs

    private fun trySettlePendingSeek(reportedMs: Long, nowMs: Long = System.currentTimeMillis()): Boolean {
        val target = pendingSeekTargetMs
        if (target < 0L || nowMs >= seekHoldUntilMs) {
            if (target >= 0L) {
                pendingSeekTargetMs = -1L
                pendingSeekOriginMs = -1L
                seekHoldUntilMs = 0L
                cancelSeekWatchdog()
            }
            return false
        }
        val distToTarget = kotlin.math.abs(reportedMs - target)
        val distToOrigin = if (pendingSeekOriginMs >= 0L) {
            kotlin.math.abs(reportedMs - pendingSeekOriginMs)
        } else {
            Long.MAX_VALUE
        }
        val settled = distToTarget <= 6_000L &&
            (kotlin.math.abs(target - pendingSeekOriginMs) <= 6_000L || distToTarget < distToOrigin)
        if (settled) {
            pendingSeekTargetMs = -1L
            pendingSeekOriginMs = -1L
            seekHoldUntilMs = 0L
            cancelSeekWatchdog()
            return false
        }
        return true
    }

    private fun scheduleCastSeekFallbackWatchdog(targetMs: Long) {
        cancelSeekWatchdog()
        val runnable = Runnable {
            pendingSeekWatchdogRunnable = null
            if (isReleased || userRequestedStop || isRestartingPlayback) return@Runnable
            if (activeExternalDevice != null || castV2ActiveForCurrentStream) return@Runnable
            val isCasting = activeRendererItem != null || activeNsdDevice != null
            if (!isCasting || pendingSeekTargetMs != targetMs) return@Runnable
            val url = lastPlaybackUrl ?: return@Runnable
            val actualTime: Long = runCatching { mediaPlayer?.time ?: -1L }.getOrDefault(-1L)
            val distToTarget = if (actualTime >= 0L) kotlin.math.abs(actualTime - targetMs) else Long.MAX_VALUE
            val distToOrigin = if (actualTime >= 0L && pendingSeekOriginMs >= 0L) {
                kotlin.math.abs(actualTime - pendingSeekOriginMs)
            } else {
                Long.MAX_VALUE
            }
            val settled = actualTime >= 0L && distToTarget <= 8_000L &&
                (kotlin.math.abs(targetMs - pendingSeekOriginMs) <= 8_000L || distToTarget < distToOrigin)
            if (settled) {
                pendingSeekTargetMs = -1L
                pendingSeekOriginMs = -1L
                seekHoldUntilMs = 0L
                return@Runnable
            }
            Log.w(TAG, "Cast live seek to ${targetMs}ms did not settle (actual=${actualTime}ms); restarting stream at target")
            playUrl(
                url = url,
                title = lastPlaybackTitle,
                extension = lastPlaybackExtension,
                forceLocal = false,
                startTimeMs = targetMs,
                audioTrackId = preferredAudioTrackId,
                audioTrackIndex = preferredAudioTrackIndex,
                preserveMetadata = true,
                httpReferer = lastHttpReferer,
                httpUserAgent = lastHttpUserAgent,
                httpCookies = lastHttpCookies,
                videoInfo = lastVideoInfo
            )
        }
        pendingSeekWatchdogRunnable = runnable
        mainHandler.postDelayed(runnable, 2_200L)
    }

    fun seekTo(positionMs: Long) {
        if (activeExternalDevice != null) {
            externalController.seekTo(positionMs)
            return
        }
        if (castV2Controller.hasActiveSession()) {
            castV2Controller.seekTo(positionMs)
            return
        }
        val player = mediaPlayer ?: return
        val playerLength = runCatching { player.length }.getOrDefault(0L).coerceAtLeast(0L)
        val duration = maxOf(_snapshot.value.durationMs, parsedDurationMs, playerLength)
        val clamped = if (duration > 0L) {
            positionMs.coerceIn(0L, duration)
        } else {
            positionMs.coerceAtLeast(0L)
        }
        val isCasting = activeRendererItem != null || activeNsdDevice != null
        val nowMs = System.currentTimeMillis()
        try {
            val seekableNow = runCatching { player.isSeekable }.getOrDefault(false)
            if (isCasting && !seekableNow && !lastPlaybackUrl.isNullOrBlank()) {
                // Fallback for sout=#chromecast streams that don't expose live seek
                cancelSeekWatchdog()
                playUrl(
                    url = lastPlaybackUrl!!,
                    title = lastPlaybackTitle,
                    extension = lastPlaybackExtension,
                    forceLocal = false,
                    startTimeMs = clamped,
                    audioTrackId = preferredAudioTrackId,
                    audioTrackIndex = preferredAudioTrackIndex,
                    preserveMetadata = true,
                    httpReferer = lastHttpReferer,
                    httpUserAgent = lastHttpUserAgent,
                    httpCookies = lastHttpCookies,
                    videoInfo = lastVideoInfo
                )
                return
            }
            if (!isSeekHoldActive(nowMs)) {
                pendingSeekOriginMs = _snapshot.value.positionMs.coerceAtLeast(lastObservedTimeMs)
            }
            pendingSeekTargetMs = clamped
            seekHoldUntilMs = nowMs + 4_500L

            val setTimeResult = runCatching { player.setTime(clamped, true) }.getOrDefault(-1L)
            if (setTimeResult < 0L && duration > 0L) {
                runCatching {
                    player.setPosition((clamped.toFloat() / duration.toFloat()).coerceIn(0f, 1f), true)
                }
            }
            lastObservedTimeMs = clamped
            _snapshot.update { it.copy(positionMs = clamped) }

            if (isCasting && !lastPlaybackUrl.isNullOrBlank()) {
                scheduleCastSeekFallbackWatchdog(clamped)
            }
        } catch (_: Throwable) {
        }
    }

    fun seekBy(deltaMs: Long) {
        if (activeExternalDevice != null) {
            externalController.seekBy(deltaMs)
            return
        }
        if (castV2Controller.hasActiveSession()) {
            castV2Controller.seekBy(deltaMs)
            return
        }
        val nowMs = System.currentTimeMillis()
        val basePos = if (isSeekHoldActive(nowMs)) {
            pendingSeekTargetMs
        } else {
            _snapshot.value.positionMs.coerceAtLeast(lastObservedTimeMs)
        }
        seekTo(basePos + deltaMs)
    }

    fun setVolume(volumePercent: Int) {
        val clamped = volumePercent.coerceIn(0, 100)
        if (activeExternalDevice != null) {
            externalController.setVolume(clamped)
            return
        }
        if (castV2Controller.hasActiveSession()) {
            castV2Controller.setVolume(clamped)
            return
        }
        mediaPlayer?.let { player ->
            try {
                player.volume = clamped
            } catch (_: Throwable) {
            }
        }
        _snapshot.update { it.copy(volume = clamped) }
    }

    fun selectAudioTrack(trackId: Int) {
        val player = mediaPlayer ?: return
        val chosenOption = _snapshot.value.audioTracks.firstOrNull { it.id == trackId }
        userSelectedAudioTrack = true
        didAutoSelectEnglishAudio = true
        preferredAudioTrackId = trackId
        preferredAudioTrackIndex = chosenOption?.index

        val isCasting = activeRendererItem != null || activeNsdDevice != null
        val url = lastPlaybackUrl

        if (isCasting && !url.isNullOrBlank()) {
            val resumeMs = _snapshot.value.positionMs.coerceAtLeast(lastObservedTimeMs)
            playUrl(
                url = url,
                title = lastPlaybackTitle,
                extension = lastPlaybackExtension,
                forceLocal = false,
                startTimeMs = resumeMs,
                audioTrackId = trackId,
                audioTrackIndex = chosenOption?.index,
                preserveMetadata = true,
                httpReferer = lastHttpReferer,
                httpUserAgent = lastHttpUserAgent,
                httpCookies = lastHttpCookies,
                videoInfo = lastVideoInfo
            )
            return
        }

        try {
            player.audioTrack = trackId
            _snapshot.update { it.copy(selectedAudioTrackId = trackId) }
        } catch (_: Throwable) {
        }
    }

    fun selectSubtitleTrack(trackId: Int) {
        val isCasting = activeRendererItem != null || activeNsdDevice != null || activeExternalDevice != null
        if (isCasting || castV2ActiveForCurrentStream) {
            if (trackId >= 0) {
                _snapshot.update {
                    it.copy(
                        selectedSubtitleTrackId = -1,
                        lastErrorMessage = "Subtitles aren't supported while casting. Play on this phone to use subtitles."
                    )
                }
            }
            return
        }

        userSelectedSubtitleTrack = true
        didApplyDefaultSubtitle = true
        preferredSubtitleTrackId = trackId
        mediaPlayer?.let { player ->
            try {
                player.spuTrack = trackId
                _snapshot.update { it.copy(selectedSubtitleTrackId = trackId) }
            } catch (_: Throwable) {
            }
        }
    }

    fun clearError() {
        _snapshot.update { it.copy(lastErrorMessage = null) }
    }

    private fun startMetadataProbe(vlc: LibVLC, url: String, normalizedExt: String) {
        cancelMetadataProbe()
        val generation = ++probeGeneration
        try {
            val probe = Media(vlc, Uri.parse(url))
            probe.addOption(":network-caching=1500")
            probe.addOption(":http-reconnect")
            lastHttpReferer?.let { probe.addOption(":http-referrer=$it") }
            lastHttpUserAgent?.let { probe.addOption(":http-user-agent=$it") }
            lastHttpCookies?.let { probe.addOption(":http-cookies=$it") }
            probeMedia = probe

            probe.setEventListener { event ->
                if (event.type == IMedia.Event.ParsedChanged) {
                    mainHandler.post {
                        if (isReleased || generation != probeGeneration) return@post
                        applyParsedMetadata(probe, normalizedExt)
                    }
                }
            }

            // Safety timeout so loading state always clears even for unusual streams
            mainHandler.postDelayed({
                if (isReleased || generation != probeGeneration) return@postDelayed
                if (_snapshot.value.isMetadataLoading) {
                    applyParsedMetadata(probe, normalizedExt, forceFinish = true)
                }
            }, 8500L)

            probe.parseAsync(IMedia.Parse.ParseNetwork or IMedia.Parse.FetchNetwork, 8000)
        } catch (t: Throwable) {
            Log.w(TAG, "Metadata probe failed to start for $url", t)
            _snapshot.update { it.copy(isMetadataLoading = false, isMetadataParsed = true) }
        }
    }

    private fun applyParsedMetadata(probe: Media, normalizedExt: String, forceFinish: Boolean = false) {
        try {
            val duration = probe.duration.takeIf { it > 0L } ?: 0L
            if (duration > 0L) {
                parsedDurationMs = duration
            }

            val audioList = mutableListOf<TrackOption>()
            val subList = mutableListOf<TrackOption>()
            var parsedVideoInfo: VideoStreamInfo? = null
            val count = probe.trackCount
            for (i in 0 until count) {
                val track = probe.getTrack(i) ?: continue
                when (track.type) {
                    IMedia.Track.Type.Video -> {
                        val video = track as? IMedia.VideoTrack ?: continue
                        if (parsedVideoInfo == null) {
                            parsedVideoInfo = videoTrackToInfo(video)
                        }
                    }

                    IMedia.Track.Type.Audio -> {
                        val audio = track as? IMedia.AudioTrack ?: continue
                        audioList.add(
                            TrackOption(
                                id = audio.id,
                                name = formatAudioTrackLabel(audio, audioList.size + 1),
                                index = audioList.size,
                                language = audio.language?.takeIf { it.isNotBlank() },
                                codec = audio.codec?.takeIf { it.isNotBlank() }
                            )
                        )
                    }

                    IMedia.Track.Type.Text -> {
                        val sub = track as? IMedia.SubtitleTrack ?: continue
                        subList.add(
                            TrackOption(
                                id = sub.id,
                                name = formatSubtitleTrackLabel(sub, subList.size + 1),
                                index = subList.size,
                                language = sub.language?.takeIf { it.isNotBlank() },
                                codec = sub.codec?.takeIf { it.isNotBlank() }
                            )
                        )
                    }
                }
            }

            if (audioList.isNotEmpty()) parsedAudioTracks = audioList
            if (subList.isNotEmpty()) parsedSubtitleTracks = subList

            val isFinished = forceFinish || probe.isParsed || (duration > 0L && audioList.isNotEmpty())
            if (isFinished) {
                cancelMetadataProbe()
            }

            val effectiveDuration = maxOf(_snapshot.value.durationMs, parsedDurationMs, mediaPlayer?.length?.coerceAtLeast(0L) ?: 0L)
            val isHls = normalizedExt == "m3u8" || normalizedExt == "mpd"

            _snapshot.update { state ->
                state.copy(
                    durationMs = effectiveDuration,
                    isSeekable = state.isSeekable || effectiveDuration > 0L,
                    isMetadataLoading = !isFinished,
                    isMetadataParsed = isFinished,
                    isLiveStream = effectiveDuration <= 0L && (isHls || isFinished)
                )
            }
            refreshTracks()

            // Runtime safety net: if pre-cast HTTP probing timed out or container was MKV/AVI,
            // check the actual elementary video track and force H.264 transcoding if needed.
            val currentUrl = lastPlaybackUrl
            val selRenderer = _snapshot.value.selectedRenderer
            val isCastingNow = activeRendererItem != null || activeNsdDevice != null
            if (parsedVideoInfo != null &&
                isCastingNow &&
                !lastForcedH264Transcode &&
                selRenderer?.protocol == CastProtocol.CHROMECAST &&
                currentUrl != null &&
                lastAutoRetryWithH264Url != currentUrl &&
                VideoCompatibilityInspector.requiresVideoTranscode(selRenderer, currentSettings, parsedVideoInfo)
            ) {
                lastAutoRetryWithH264Url = currentUrl
                lastVideoInfo = parsedVideoInfo
                cancelMetadataProbe()
                val resumeMs = _snapshot.value.positionMs.coerceAtLeast(lastObservedTimeMs)
                Log.i(TAG, "LibVLC probe found incompatible video track ($parsedVideoInfo); restarting with H.264 transcode.")
                mainHandler.post {
                    if (isReleased || lastPlaybackUrl != currentUrl) return@post
                    isInternalReconnect = true
                    playUrl(
                        url = currentUrl,
                        title = lastPlaybackTitle,
                        extension = lastPlaybackExtension,
                        forceLocal = false,
                        startTimeMs = resumeMs,
                        audioTrackId = preferredAudioTrackId,
                        audioTrackIndex = preferredAudioTrackIndex,
                        preserveMetadata = true,
                        httpReferer = lastHttpReferer,
                        httpUserAgent = lastHttpUserAgent,
                        httpCookies = lastHttpCookies,
                        videoInfo = parsedVideoInfo
                    )
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed reading parsed media metadata", t)
            if (forceFinish) {
                cancelMetadataProbe()
                _snapshot.update { it.copy(isMetadataLoading = false, isMetadataParsed = true) }
            }
        }
    }

    private fun videoTrackToInfo(video: IMedia.VideoTrack): VideoStreamInfo {
        val normCodec = VideoCompatibilityInspector.normalizeCodec(
            video.codec?.takeIf { it.isNotBlank() }
                ?: video.originalCodec?.takeIf { it.isNotBlank() }
                ?: video.fourcc.takeIf { it != 0 }?.let { fcc ->
                    String(
                        byteArrayOf(
                            (fcc and 0xFF).toByte(),
                            ((fcc shr 8) and 0xFF).toByte(),
                            ((fcc shr 16) and 0xFF).toByte(),
                            ((fcc shr 24) and 0xFF).toByte()
                        ),
                        Charsets.US_ASCII
                    )
                }
        )
        val isAvc10BitOrUnsupported = normCodec == "h264" && (
            video.profile in setOf(110, 122, 244, 16, 32, 64) ||
                video.level > 42
            )
        val isHevc10Bit = normCodec == "hevc" && video.profile == 2
        return VideoStreamInfo(
            codec = normCodec,
            width = video.width.takeIf { it > 0 },
            height = video.height.takeIf { it > 0 },
            is10Bit = isAvc10BitOrUnsupported || isHevc10Bit,
            h264HighProfileUnsupported = isAvc10BitOrUnsupported,
            inspected = normCodec != null || video.width > 0
        )
    }

    private fun cancelMetadataProbe() {
        probeGeneration++
        probeMedia?.let { probe ->
            try {
                probe.setEventListener(null)
                probe.release()
            } catch (_: Throwable) {
            }
        }
        probeMedia = null
    }

    private fun formatAudioTrackLabel(track: IMedia.AudioTrack, number: Int): String {
        val desc = track.description?.trim().orEmpty()
        val langName = resolveLanguageName(track.language)
        val codec = normalizeCodecName(track.codec)
        val channels = when (track.channels) {
            1 -> "Mono"
            2 -> "2.0"
            6 -> "5.1"
            8 -> "7.1"
            else -> if (track.channels > 0) "${track.channels}ch" else ""
        }
        val baseTitle = when {
            desc.isNotBlank() && langName.isNotBlank() && !desc.contains(langName, ignoreCase = true) ->
                "$langName · $desc"
            desc.isNotBlank() -> desc
            langName.isNotBlank() -> langName
            else -> "Audio Track $number"
        }
        val tech = listOf(codec, channels).filter { it.isNotBlank() }.joinToString(" ")
        return if (tech.isNotBlank() && !baseTitle.contains(tech, ignoreCase = true)) {
            "$baseTitle ($tech)"
        } else {
            baseTitle
        }
    }

    private fun formatSubtitleTrackLabel(track: IMedia.SubtitleTrack, number: Int): String {
        val desc = track.description?.trim().orEmpty()
        val langName = resolveLanguageName(track.language)
        return when {
            desc.isNotBlank() && langName.isNotBlank() && !desc.contains(langName, ignoreCase = true) ->
                "$langName · $desc"
            desc.isNotBlank() -> desc
            langName.isNotBlank() -> langName
            else -> "Subtitle $number"
        }
    }

    private fun resolveLanguageName(code: String?): String {
        val cleaned = code?.trim()?.lowercase(Locale.US).orEmpty()
        if (cleaned.isBlank() || cleaned == "und" || cleaned == "unknown") return ""
        return try {
            val locale = Locale.forLanguageTag(cleaned.replace('_', '-'))
            val display = locale.getDisplayLanguage(Locale.getDefault())
            if (display.isNotBlank() && display.lowercase(Locale.US) != cleaned) {
                display.replaceFirstChar { it.uppercase() }
            } else {
                when (cleaned) {
                    "eng" -> "English"
                    "spa" -> "Spanish"
                    "fra", "fre" -> "French"
                    "deu", "ger" -> "German"
                    "ita" -> "Italian"
                    "por" -> "Portuguese"
                    "jpn" -> "Japanese"
                    "kor" -> "Korean"
                    "zho", "chi" -> "Chinese"
                    "rus" -> "Russian"
                    "ara" -> "Arabic"
                    "hin" -> "Hindi"
                    else -> cleaned.uppercase(Locale.US)
                }
            }
        } catch (_: Throwable) {
            cleaned.uppercase(Locale.US)
        }
    }

    private fun normalizeCodecName(raw: String?): String {
        val lower = raw?.trim()?.lowercase(Locale.US).orEmpty()
        return when {
            lower.isBlank() -> ""
            lower == "mp4a" -> "AAC"
            lower == "a52" || lower == "ac-3" || lower == "ac3" -> "AC3"
            lower == "eac3" || lower == "ec-3" -> "EAC3"
            lower == "dts" || lower == "dtsh" -> "DTS"
            lower == "truehd" || lower == "mlpa" -> "TrueHD"
            lower == "opus" -> "Opus"
            lower == "flac" -> "FLAC"
            lower == "vorb" -> "Vorbis"
            lower == "mpga" || lower == "mp3" -> "MP3"
            else -> lower.uppercase(Locale.US).take(6)
        }
    }

    private fun refreshTracks() {
        val player = mediaPlayer ?: return
        try {
            val liveAudio = player.audioTracks
                ?.filter { it.id >= 0 }
                .orEmpty()
                .mapIndexed { idx, desc ->
                    val meta = parsedAudioTracks.firstOrNull { it.id == desc.id }
                        ?: parsedAudioTracks.getOrNull(idx)
                    val label = when {
                        meta != null -> meta.name
                        !desc.name.isNullOrBlank() -> desc.name
                        else -> "Audio Track ${idx + 1}"
                    }
                    TrackOption(
                        id = desc.id,
                        name = label,
                        index = idx,
                        language = meta?.language,
                        codec = meta?.codec
                    )
                }

            val mergedAudio = if (liveAudio.size >= parsedAudioTracks.size && liveAudio.isNotEmpty()) {
                liveAudio
            } else if (parsedAudioTracks.isNotEmpty()) {
                parsedAudioTracks
            } else {
                liveAudio
            }

            val liveSubs = player.spuTracks
                ?.filter { it.id >= 0 }
                .orEmpty()
                .mapIndexed { idx, desc ->
                    val meta = parsedSubtitleTracks.firstOrNull { it.id == desc.id }
                        ?: parsedSubtitleTracks.getOrNull(idx)
                    val label = when {
                        meta != null -> meta.name
                        !desc.name.isNullOrBlank() -> desc.name
                        else -> "Subtitle ${idx + 1}"
                    }
                    TrackOption(
                        id = desc.id,
                        name = label,
                        index = idx,
                        language = meta?.language,
                        codec = meta?.codec
                    )
                }

            val mergedSubs = if (liveSubs.size >= parsedSubtitleTracks.size && liveSubs.isNotEmpty()) {
                liveSubs
            } else if (parsedSubtitleTracks.isNotEmpty()) {
                parsedSubtitleTracks
            } else {
                liveSubs
            }

            val currentAudioId = preferredAudioTrackId
                ?.takeIf { pref -> mergedAudio.any { it.id == pref } }
                ?: player.audioTrack.takeIf { id -> id >= 0 && mergedAudio.any { it.id == id } }
                ?: mergedAudio.firstOrNull()?.id
                ?: -1

            // Default audio track: English (prefer main track over commentary / AD)
            var resolvedAudioId = currentAudioId
            if (!userSelectedAudioTrack && !didAutoSelectEnglishAudio && mergedAudio.isNotEmpty()) {
                val engAudio = findDefaultEnglishAudioTrack(mergedAudio)
                if (engAudio != null) {
                    didAutoSelectEnglishAudio = true
                    preferredAudioTrackId = engAudio.id
                    preferredAudioTrackIndex = engAudio.index
                    resolvedAudioId = engAudio.id

                    val isCasting = activeRendererItem != null || activeNsdDevice != null
                    if (isCasting) {
                        val activeTrackId = try {
                            player.audioTrack
                        } catch (_: Throwable) {
                            -1
                        }
                        val isAdaptiveStream = lastPlaybackExtension == "m3u8" || lastPlaybackExtension == "mpd"
                        val firstTrackIsEnglish = mergedAudio.firstOrNull()?.id == engAudio.id
                        val shouldSwitchToEnglish = !isAdaptiveStream && !firstTrackIsEnglish &&
                            ((activeTrackId >= 0 && activeTrackId != engAudio.id) ||
                                (activeTrackId < 0 && mergedAudio.size > 1))
                        val url = lastPlaybackUrl
                        if (shouldSwitchToEnglish && !url.isNullOrBlank()) {
                            // Restart once at current position so MKVs with a non-English default
                            // track (e.g. Hindi at index 0) actually cast the English track.
                            val resumeMs = _snapshot.value.positionMs.coerceAtLeast(lastObservedTimeMs)
                            mainHandler.post {
                                if (isReleased || lastPlaybackUrl != url) return@post
                                playUrl(
                                    url = url,
                                    title = lastPlaybackTitle,
                                    extension = lastPlaybackExtension,
                                    forceLocal = false,
                                    startTimeMs = resumeMs,
                                    audioTrackId = engAudio.id,
                                    audioTrackIndex = engAudio.index,
                                    preserveMetadata = true,
                                    httpReferer = lastHttpReferer,
                                    httpUserAgent = lastHttpUserAgent,
                                    httpCookies = lastHttpCookies,
                                    videoInfo = lastVideoInfo
                                )
                            }
                            return
                        }
                        if (activeTrackId >= 0 && mergedAudio.any { it.id == activeTrackId }) {
                            resolvedAudioId = activeTrackId
                        }
                    } else {
                        try {
                            player.audioTrack = engAudio.id
                        } catch (_: Throwable) {
                        }
                    }
                }
            }

            // Default subtitle track: Forced English ONLY on local playback; keep subtitles OFF (-1)
            // while casting since LibVLC Chromecast does not support passthrough subtitles.
            val isCastingNow = activeRendererItem != null || activeNsdDevice != null || activeExternalDevice != null
            var resolvedSubId = if (isCastingNow) {
                -1
            } else if (userSelectedSubtitleTrack) {
                preferredSubtitleTrackId
            } else {
                player.spuTrack
            }
            if (!isCastingNow && !userSelectedSubtitleTrack && !didApplyDefaultSubtitle &&
                (mergedSubs.isNotEmpty() || _snapshot.value.isMetadataParsed)
            ) {
                val forcedEnglish = findDefaultForcedEnglishSubtitleTrack(mergedSubs)
                didApplyDefaultSubtitle = true
                val targetSubId = forcedEnglish?.id ?: -1
                preferredSubtitleTrackId = targetSubId
                resolvedSubId = targetSubId
                try {
                    player.spuTrack = targetSubId
                } catch (_: Throwable) {
                }
            } else if (!isCastingNow && !userSelectedSubtitleTrack && preferredSubtitleTrackId == -1 && player.spuTrack != -1) {
                resolvedSubId = -1
                try {
                    player.spuTrack = -1
                } catch (_: Throwable) {
                }
            }

            _snapshot.update {
                it.copy(
                    audioTracks = mergedAudio,
                    selectedAudioTrackId = resolvedAudioId,
                    subtitleTracks = mergedSubs,
                    selectedSubtitleTrackId = resolvedSubId
                )
            }
        } catch (_: Throwable) {
        }
    }

    private fun isEnglishTrack(track: TrackOption): Boolean {
        val lang = track.language?.trim()?.lowercase(Locale.US).orEmpty()
        if (lang == "en" || lang == "eng" || lang.startsWith("en-") || lang.startsWith("en_")) {
            return true
        }
        val nameLower = track.name.lowercase(Locale.US)
        return Regex("""\b(english|eng)\b""").containsMatchIn(nameLower)
    }

    private fun findDefaultEnglishAudioTrack(tracks: List<TrackOption>): TrackOption? {
        val englishTracks = tracks.filter { isEnglishTrack(it) }
        if (englishTracks.isEmpty()) return null
        return englishTracks.firstOrNull { track ->
            val n = track.name.lowercase(Locale.US)
            !n.contains("commentary") && !n.contains("description") && !n.contains("descriptive")
        } ?: englishTracks.first()
    }

    private fun findDefaultForcedEnglishSubtitleTrack(tracks: List<TrackOption>): TrackOption? {
        return tracks.firstOrNull { track ->
            val nameLower = track.name.lowercase(Locale.US)
            isEnglishTrack(track) && nameLower.contains("forced")
        }
    }

    private val playbackPollRunnable = object : Runnable {
        override fun run() {
            if (isReleased || !isPollingPlayback) return
            pollPlayerState()
            val delayMs = if (isAppInForeground) 1_000L else 3_000L
            mainHandler.postDelayed(this, delayMs)
        }
    }

    private fun startPlaybackPoll() {
        if (isPollingPlayback) return
        isPollingPlayback = true
        mainHandler.removeCallbacks(playbackPollRunnable)
        mainHandler.postDelayed(playbackPollRunnable, 500L)
    }

    private fun stopPlaybackPoll() {
        isPollingPlayback = false
        mainHandler.removeCallbacks(playbackPollRunnable)
    }

    private fun pollPlayerState() {
        val player = mediaPlayer ?: return
        val state = _snapshot.value
        if (state.phase == PlaybackPhase.IDLE ||
            state.phase == PlaybackPhase.STOPPED ||
            state.phase == PlaybackPhase.ENDED ||
            state.phase == PlaybackPhase.ERROR
        ) {
            stopPlaybackPoll()
            return
        }

        try {
            val isPlayingNow = player.isPlaying
            val lengthMs = player.length.takeIf { it > 0L } ?: 0L
            val bestDuration = maxOf(lengthMs, parsedDurationMs, state.durationMs)
            val rawTime = player.time.takeIf { it >= 0L } ?: -1L
            val rawPos = player.position
            val computedPos = when {
                rawTime > 0L -> rawTime
                bestDuration > 0L && rawPos > 0f -> (rawPos * bestDuration).toLong()
                else -> state.positionMs
            }
            val nowMs = System.currentTimeMillis()
            val holdSeekPos = trySettlePendingSeek(computedPos, nowMs)

            if (isPlayingNow || (!holdSeekPos && computedPos > lastObservedTimeMs)) {
                hasStartedPlaying = true
            }
            if (!holdSeekPos && computedPos > 0L) {
                lastObservedTimeMs = computedPos
            }

            val isCasting = activeRendererItem != null || activeNsdDevice != null
            val openingElapsed = nowMs - openingStartedAtMs
            val justPaused = nowMs - lastUserPauseAtMs < 650L
            val justResumed = nowMs - lastUserResumeAtMs < 800L
            // Always trust player.isPlaying when the user didn't just press pause, so
            // play/pause icons never get stuck after resuming or returning from background.
            val nextPhase = when {
                isPlayingNow && !justPaused -> PlaybackPhase.PLAYING
                justResumed -> PlaybackPhase.PLAYING
                state.phase == PlaybackPhase.PAUSED -> PlaybackPhase.PAUSED
                hasStartedPlaying && !justPaused -> PlaybackPhase.PLAYING
                isCasting && openingElapsed > 4_000L && state.phase == PlaybackPhase.OPENING ->
                    PlaybackPhase.PLAYING
                else -> state.phase
            }

            if (nextPhase == PlaybackPhase.PLAYING) {
                if (lastHealthyPlayAtMs == 0L) {
                    lastHealthyPlayAtMs = nowMs
                } else if (nowMs - lastHealthyPlayAtMs >= 30_000L && liveReconnectAttempts > 0) {
                    liveReconnectAttempts = 0
                }
            }

            val seekable = player.isSeekable || bestDuration > 0L
            val isLive = bestDuration <= 0L &&
                hasStartedPlaying &&
                openingElapsed > 4_000L &&
                (state.currentExtension == "M3U8" || state.currentExtension == "MPD" || state.isMetadataParsed)

            val newBuffering = if (nextPhase == PlaybackPhase.PLAYING) 100f else state.bufferingPercent
            val newPos = if (holdSeekPos && pendingSeekTargetMs >= 0L) {
                pendingSeekTargetMs
            } else {
                computedPos.coerceAtLeast(0L)
            }
            if (nextPhase != state.phase ||
                newBuffering != state.bufferingPercent ||
                newPos != state.positionMs ||
                bestDuration != state.durationMs ||
                seekable != state.isSeekable ||
                isLive != state.isLiveStream
            ) {
                _snapshot.update {
                    it.copy(
                        phase = nextPhase,
                        bufferingPercent = newBuffering,
                        positionMs = newPos,
                        durationMs = bestDuration,
                        isSeekable = seekable,
                        isLiveStream = isLive
                    )
                }
            }

            val seekTarget = pendingStartSeekMs
            if (seekTarget > 2_000L &&
                bestDuration > 0L &&
                (isPlayingNow || hasStartedPlaying) &&
                (!appliedStartTimeOnPlay || openingElapsed > 4_500L)
            ) {
                pendingStartSeekMs = 0L
                val playerTimeNow = try {
                    player.time
                } catch (_: Throwable) {
                    -1L
                }
                if (playerTimeNow in 0L..2_000L && seekTarget < bestDuration - 2_000L) {
                    if (runCatching { player.isSeekable }.getOrDefault(false)) {
                        seekTo(seekTarget)
                    }
                }
            }

            if (state.audioTracks.isEmpty()) {
                refreshTracks()
            }
        } catch (_: Throwable) {
        }
    }

    private val playerEventListener = MediaPlayer.EventListener { event ->
        val eventGen = activeMediaGeneration
        mainHandler.post {
            if (eventGen != playbackGeneration.get()) {
                return@post
            }
            when (event.type) {
                MediaPlayer.Event.Opening -> {
                    _snapshot.update {
                        it.copy(phase = PlaybackPhase.OPENING, lastErrorMessage = null)
                    }
                    startPlaybackPoll()
                }

                MediaPlayer.Event.Buffering -> {
                    val buf = event.buffering
                    val playerIsPlaying = try {
                        mediaPlayer?.isPlaying == true
                    } catch (_: Throwable) {
                        false
                    }
                    _snapshot.update {
                        val nextPhase = when {
                            it.phase == PlaybackPhase.PAUSED -> PlaybackPhase.PAUSED
                            buf >= 100f && (playerIsPlaying || hasStartedPlaying) -> PlaybackPhase.PLAYING
                            // Don't trap the UI in BUFFERING spinner once playback is active;
                            // Chromecast sout streams emit noisy <100% buffering events constantly.
                            hasStartedPlaying -> PlaybackPhase.PLAYING
                            buf < 100f -> PlaybackPhase.BUFFERING
                            else -> it.phase
                        }
                        it.copy(
                            bufferingPercent = buf,
                            phase = nextPhase
                        )
                    }
                }

                MediaPlayer.Event.Playing -> {
                    hasStartedPlaying = true
                    val len = try {
                        mediaPlayer?.length?.takeIf { it > 0L } ?: 0L
                    } catch (_: Throwable) {
                        0L
                    }
                    val bestDuration = maxOf(len, parsedDurationMs, _snapshot.value.durationMs)
                    val openingElapsed = System.currentTimeMillis() - openingStartedAtMs
                    _snapshot.update {
                        it.copy(
                            phase = PlaybackPhase.PLAYING,
                            bufferingPercent = 100f,
                            durationMs = bestDuration,
                            isSeekable = it.isSeekable || bestDuration > 0L,
                            isLiveStream = bestDuration <= 0L && it.isMetadataParsed && openingElapsed > 4_000L,
                            lastErrorMessage = null
                        )
                    }
                    startPlaybackPoll()
                    refreshTracks()
                }

                MediaPlayer.Event.Paused -> {
                    if (isNudgingTvOverlay) return@post
                    if (System.currentTimeMillis() - lastUserResumeAtMs < 500L) return@post
                    _snapshot.update { it.copy(phase = PlaybackPhase.PAUSED) }
                }

                MediaPlayer.Event.Stopped -> {
                    if (isRestartingPlayback || pendingLiveReconnectRunnable != null) {
                        return@post
                    }
                    if (tryScheduleLiveReconnect("Stopped")) {
                        return@post
                    }
                    stopPlaybackPoll()
                    releasePlaybackLocks()
                    if (userRequestedStop) {
                        _snapshot.update { it.copy(phase = PlaybackPhase.STOPPED) }
                    } else {
                        Log.w(TAG, "Unexpected LibVLC Stopped event for $lastPlaybackUrl; keeping player open with error")
                        _snapshot.update {
                            it.copy(
                                phase = PlaybackPhase.ERROR,
                                isMetadataLoading = false,
                                lastErrorMessage = "Stream stopped unexpectedly. Try another detected stream or reload the page."
                            )
                        }
                    }
                    CastPlaybackService.stop(appContext)
                }

                MediaPlayer.Event.EndReached -> {
                    if (isRestartingPlayback || pendingLiveReconnectRunnable != null) {
                        return@post
                    }
                    if (tryScheduleLiveReconnect("EndReached")) {
                        return@post
                    }
                    stopPlaybackPoll()
                    releasePlaybackLocks()
                    _snapshot.update {
                        it.copy(phase = PlaybackPhase.ENDED, positionMs = it.durationMs)
                    }
                    CastPlaybackService.stop(appContext)
                }

                MediaPlayer.Event.EncounteredError -> {
                    if (isRestartingPlayback || pendingLiveReconnectRunnable != null) {
                        return@post
                    }
                    if (tryScheduleLiveReconnect("EncounteredError")) {
                        return@post
                    }
                    stopPlaybackPoll()
                    releasePlaybackLocks()
                    _snapshot.update {
                        it.copy(
                            phase = PlaybackPhase.ERROR,
                            isMetadataLoading = false,
                            lastErrorMessage = "Stream could not be decoded or cast target disconnected."
                        )
                    }
                    CastPlaybackService.stop(appContext)
                }

                MediaPlayer.Event.TimeChanged -> {
                    val t = event.timeChanged.coerceAtLeast(0L)
                    val nowMs = System.currentTimeMillis()
                    val holdSeekPos = trySettlePendingSeek(t, nowMs)
                    if (holdSeekPos) {
                        return@post
                    }
                    val timeAdvanced = t > lastObservedTimeMs
                    if (t > 0L) {
                        hasStartedPlaying = true
                        lastObservedTimeMs = t
                    }
                    val notJustPaused = nowMs - lastUserPauseAtMs > 650L
                    _snapshot.update { state ->
                        val nextPhase = if (t > 0L && (
                                state.phase == PlaybackPhase.OPENING ||
                                    state.phase == PlaybackPhase.BUFFERING ||
                                    (state.phase == PlaybackPhase.PAUSED && timeAdvanced && notJustPaused)
                                )
                        ) {
                            PlaybackPhase.PLAYING
                        } else {
                            state.phase
                        }
                        state.copy(
                            positionMs = t,
                            phase = nextPhase,
                            bufferingPercent = if (nextPhase == PlaybackPhase.PLAYING) 100f else state.bufferingPercent
                        )
                    }
                }

                MediaPlayer.Event.LengthChanged -> {
                    val len = event.lengthChanged.coerceAtLeast(0L)
                    val bestDuration = maxOf(len, parsedDurationMs)
                    val openingElapsed = System.currentTimeMillis() - openingStartedAtMs
                    _snapshot.update {
                        it.copy(
                            durationMs = bestDuration,
                            isSeekable = it.isSeekable || bestDuration > 0L,
                            isLiveStream = bestDuration <= 0L && it.isMetadataParsed && hasStartedPlaying && openingElapsed > 4_000L
                        )
                    }
                }

                MediaPlayer.Event.SeekableChanged -> {
                    _snapshot.update { it.copy(isSeekable = event.seekable || it.durationMs > 0L) }
                }

                MediaPlayer.Event.ESAdded -> {
                    refreshTracks()
                }
            }
        }
    }

    private fun acquireMulticastLock() {
        try {
            if (multicastLock == null && wifiManager != null) {
                multicastLock = wifiManager.createMulticastLock("CastBeam:mDNS").apply {
                    setReferenceCounted(false)
                }
            }
            multicastLock?.takeIf { !it.isHeld }?.acquire()
        } catch (e: Exception) {
            Log.w(TAG, "Unable to acquire multicast lock", e)
        }
    }

    private fun releaseMulticastLock() {
        try {
            multicastLock?.takeIf { it.isHeld }?.release()
        } catch (_: Exception) {
        }
    }

    private fun acquirePlaybackLocks() {
        try {
            if (wakeLock == null && powerManager != null) {
                wakeLock = powerManager.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "CastBeam:Playback"
                ).apply { setReferenceCounted(false) }
            }
            wakeLock?.takeIf { !it.isHeld }?.acquire(8 * 60 * 60 * 1000L)

            if (wifiLock == null && wifiManager != null) {
                // WIFI_MODE_FULL_LOW_LATENCY deactivates when the screen turns off;
                // on Android 13 and below, WIFI_MODE_FULL_HIGH_PERF stays active in background.
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wifiManager.createWifiLock(
                    mode,
                    "CastBeam:Stream"
                ).apply { setReferenceCounted(false) }
            }
            wifiLock?.takeIf { !it.isHeld }?.acquire()
        } catch (e: Exception) {
            Log.w(TAG, "Unable to acquire playback locks", e)
        }
    }

    private fun releasePlaybackLocks() {
        try {
            wakeLock?.takeIf { it.isHeld }?.release()
        } catch (_: Exception) {
        }
        try {
            wifiLock?.takeIf { it.isHeld }?.release()
        } catch (_: Exception) {
        }
    }

    private fun stopDiscoveryInternal(clearRenderers: Boolean) {
        discoverers.forEach { discoverer ->
            try {
                discoverer.setEventListener(null)
                discoverer.stop()
                discoverer.release()
            } catch (_: Throwable) {
            }
        }
        discoverers.clear()
        nsdDiscovery.stop(clearDevices = clearRenderers)
        ssdpDiscovery.stop(clearDevices = clearRenderers)

        if (clearRenderers) {
            rendererItems.values.forEach { item -> safeRelease(item) }
            rendererItems.clear()
            nsdDevices.clear()
            ssdpDevices.clear()
            publishRenderers()
        }
    }

    private fun cancelLiveReconnect() {
        pendingLiveReconnectRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingLiveReconnectRunnable = null
    }

    private fun shouldAutoReconnectLiveStream(): Boolean {
        val isCasting = activeRendererItem != null || activeNsdDevice != null || castV2ActiveForCurrentStream
        val isLive = _snapshot.value.isLiveStream ||
            lastPlaybackExtension == "m3u8" ||
            lastPlaybackExtension == "mpd"
        return !isReleased &&
            !userRequestedStop &&
            isCasting &&
            isLive &&
            !lastPlaybackUrl.isNullOrBlank() &&
            liveReconnectAttempts < MAX_LIVE_RECONNECT_ATTEMPTS
    }

    private fun tryScheduleLiveReconnect(reason: String): Boolean {
        if (!shouldAutoReconnectLiveStream()) return false
        val url = lastPlaybackUrl ?: return false
        val attempt = ++liveReconnectAttempts
        val delayMs = when (attempt) {
            1 -> 1_500L
            2 -> 2_500L
            3 -> 4_000L
            else -> 6_000L
        }
        Log.w(TAG, "Live cast dropped ($reason); scheduling reconnect $attempt/$MAX_LIVE_RECONNECT_ATTEMPTS in ${delayMs}ms")
        lastHealthyPlayAtMs = 0L
        hasStartedPlaying = false
        _snapshot.update {
            it.copy(
                phase = PlaybackPhase.BUFFERING,
                bufferingPercent = 0f,
                lastErrorMessage = null
            )
        }
        val runnable = Runnable {
            pendingLiveReconnectRunnable = null
            if (isReleased || userRequestedStop || lastPlaybackUrl != url) return@Runnable
            val refreshedUrl = if (attempt >= 2) {
                runCatching { onRequestFreshStreamUrl?.invoke(url, lastPlaybackExtension) }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
            } else {
                null
            }
            val targetUrl = refreshedUrl ?: url
            isInternalReconnect = true
            playUrl(
                url = targetUrl,
                title = lastPlaybackTitle,
                extension = lastPlaybackExtension,
                forceLocal = false,
                startTimeMs = 0L,
                audioTrackId = preferredAudioTrackId,
                audioTrackIndex = preferredAudioTrackIndex,
                preserveMetadata = targetUrl == url,
                httpReferer = if (targetUrl == url) lastHttpReferer else null,
                httpUserAgent = if (targetUrl == url) lastHttpUserAgent else null,
                httpCookies = if (targetUrl == url) lastHttpCookies else null,
                videoInfo = if (targetUrl == url) lastVideoInfo else null
            )
        }
        pendingLiveReconnectRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs)
        return true
    }

    fun release() {
        if (isReleased) return
        isReleased = true
        userRequestedStop = true
        playbackGeneration.incrementAndGet()
        activeMediaGeneration = playbackGeneration.get()
        cancelLiveReconnect()
        LocalStreamProxy.pinActiveUrl(null)
        cancelSeekWatchdog()
        cancelTvOverlayNudge()
        stopPlaybackPoll()
        cancelMetadataProbe()
        pendingRescanRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingRescanRunnable = null
        if (hasNetworkCallback) {
            try {
                connectivityManager.unregisterNetworkCallback(networkCallback)
            } catch (_: Exception) {
            }
            hasNetworkCallback = false
        }
        stopDiscoveryInternal(clearRenderers = false)
        nsdDiscovery.release()
        ssdpDiscovery.release()
        externalController.release()
        castV2Controller.release()
        releaseMulticastLock()
        releasePlaybackLocks()
        CastPlaybackService.stop(appContext)
        detachLocalVideoLayout()

        try {
            mediaPlayer?.stop()
            mediaPlayer?.setEventListener(null)
            mediaPlayer?.setRenderer(null)
            mediaPlayer?.release()
        } catch (_: Throwable) {
        }
        mediaPlayer = null

        rendererItems.values.forEach { safeRelease(it) }
        rendererItems.clear()
        setActiveRendererItem(null)
        activeNsdDevice = null
        activeExternalDevice = null

        try {
            libVLC?.release()
        } catch (_: Throwable) {
        }
        libVLC = null
    }

    companion object {
        const val ANDROID_17_API_LEVEL = 37
        const val LOCAL_NETWORK_PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"

        val TRANSCODE_EXTENSIONS = setOf(
            "mkv", "avi", "wmv", "flv", "f4v", "ts", "mts", "m2ts", "vob",
            "divx", "ogv", "ogg", "3gp", "3g2", "asf", "mpeg", "mpg", "mxf", "rm", "rmvb"
        )
        val DIRECT_EXTENSIONS = setOf(
            "mp4", "m4v", "webm", "mov", "m3u8", "m3u", "mpd", "ism", "isml", "fmp4"
        )
        val ALL_VIDEO_EXTENSIONS = TRANSCODE_EXTENSIONS + DIRECT_EXTENSIONS
        private const val MAX_LIVE_RECONNECT_ATTEMPTS = 4
    }
}
