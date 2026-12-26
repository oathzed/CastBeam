package com.example.cast

import android.os.Handler
import android.os.Looper
import android.util.Log
import com.example.vlc.DiscoveredRenderer
import com.example.vlc.PlaybackPhase
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

private const val TAG = "GoogleCastV2"

/**
 * Pure-Kotlin direct Google Cast v2 sender (TLS port 8009, Default Media Receiver `CC1AD845`).
 *
 * Streams Cast-native formats (MP4, M4V, WebM, MOV, HLS/M3U8) directly to the Chromecast
 * without routing bytes through LibVLC on the phone, giving true VOD runtime, native
 * instant seeking, lower battery/heat, and higher reliability.
 *
 * If the receiver rejects the media, fails TLS/handshake, or times out before playback
 * starts, [onLoadFailed] fires so the engine can fall back seamlessly to LibVLC.
 */
class GoogleCastV2Controller(
    private val onStateUpdate: (
        phase: PlaybackPhase?,
        positionMs: Long?,
        durationMs: Long?,
        isSeekable: Boolean?,
        isLive: Boolean?,
        volume: Int?,
        errorMessage: String?
    ) -> Unit,
    private val onLoadFailed: (reason: String) -> Unit,
    private val onPlaybackDropped: (reason: String) -> Unit,
    private val onSessionEnded: () -> Unit,
    private val isAppInForeground: () -> Boolean
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val writeExecutor = Executors.newSingleThreadExecutor()
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    private val sessionGen = AtomicInteger(0)
    private val requestIdGen = AtomicInteger(1)

    @Volatile
    private var activeRenderer: DiscoveredRenderer? = null

    @Volatile
    private var socket: SSLSocket? = null

    @Volatile
    private var outputStream: DataOutputStream? = null

    @Volatile
    private var readerThread: Thread? = null

    @Volatile
    private var transportId: String? = null

    @Volatile
    private var mediaSessionId: Long? = null

    @Volatile
    private var currentPhase: PlaybackPhase = PlaybackPhase.IDLE

    @Volatile
    private var hasEverPlayedInSession = false

    @Volatile
    private var isLiveSession = false

    @Volatile
    private var lastKnownDurationMs = 0L

    @Volatile
    private var lastKnownPositionMs = 0L

    @Volatile
    private var lastStatusUpdateAtMs = 0L

    @Volatile
    private var pendingSeekTargetMs = -1L

    @Volatile
    private var pendingSeekOriginMs = -1L

    @Volatile
    private var pendingSeekHoldUntilMs = 0L

    @Volatile
    private var userStopped = false

    private var heartbeatFuture: ScheduledFuture<*>? = null
    private var statusPollFuture: ScheduledFuture<*>? = null
    private var loadTimeoutFuture: ScheduledFuture<*>? = null
    private var loadRequestId: Int = -1
    private var launchRequestId: Int = -1

    fun hasActiveSession(): Boolean = activeRenderer != null

    fun play(
        renderer: DiscoveredRenderer,
        streamUrl: String,
        title: String,
        extension: String,
        startTimeMs: Long = 0L,
        isLiveHint: Boolean = false
    ) {
        val ip = renderer.ipAddress?.takeIf { it.isNotBlank() }
        if (ip == null) {
            mainHandler.post { onLoadFailed("Missing Chromecast IP address") }
            return
        }

        val gen = sessionGen.incrementAndGet()
        closeConnectionInternal()

        activeRenderer = renderer
        val ext = extension.lowercase(Locale.US)
        userStopped = false
        hasEverPlayedInSession = false
        transportId = null
        mediaSessionId = null
        lastKnownDurationMs = 0L
        lastKnownPositionMs = startTimeMs.coerceAtLeast(0L)
        lastStatusUpdateAtMs = 0L
        pendingSeekTargetMs = -1L
        pendingSeekOriginMs = -1L
        pendingSeekHoldUntilMs = 0L
        isLiveSession = isLiveHint
        currentPhase = PlaybackPhase.OPENING
        loadRequestId = -1
        launchRequestId = -1

        postUpdate(
            phase = PlaybackPhase.OPENING,
            positionMs = startTimeMs.coerceAtLeast(0L),
            durationMs = 0L,
            isSeekable = false,
            isLive = isLiveSession,
            errorMessage = null
        )

        val port = if (renderer.port > 0) renderer.port else DEFAULT_CAST_PORT

        loadTimeoutFuture = scheduler.schedule({
            if (sessionGen.get() == gen && !hasEverPlayedInSession && !userStopped) {
                failBeforeStart(gen, "Chromecast direct load timed out")
            }
        }, LOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)

        Thread({
            var rawSocket: Socket? = null
            var sslSocket: SSLSocket? = null
            try {
                rawSocket = Socket()
                rawSocket.tcpNoDelay = true
                rawSocket.keepAlive = true
                rawSocket.connect(InetSocketAddress(ip, port), CONNECT_TIMEOUT_MS)

                val factory = createTrustAllSocketFactory()
                sslSocket = (factory.createSocket(rawSocket, ip, port, true) as SSLSocket).apply {
                    soTimeout = SOCKET_READ_TIMEOUT_MS
                    startHandshake()
                }

                if (sessionGen.get() != gen || userStopped) {
                    runCatching { sslSocket.close() }
                    return@Thread
                }

                socket = sslSocket
                outputStream = DataOutputStream(sslSocket.outputStream)

                // Step 1: connect to receiver-0 and request Default Media Receiver launch
                sendMessageInternal(
                    sourceId = SENDER_ID,
                    destinationId = RECEIVER_ID,
                    namespace = NS_CONNECTION,
                    payload = JSONObject().put("type", "CONNECT").toString()
                )
                startHeartbeat(gen)

                val launchReq = requestIdGen.getAndIncrement()
                launchRequestId = launchReq
                sendMessageInternal(
                    sourceId = SENDER_ID,
                    destinationId = RECEIVER_ID,
                    namespace = NS_RECEIVER,
                    payload = JSONObject()
                        .put("type", "LAUNCH")
                        .put("appId", DEFAULT_MEDIA_RECEIVER_APP_ID)
                        .put("requestId", launchReq)
                        .toString()
                )

                val input = DataInputStream(sslSocket.inputStream)
                while (sessionGen.get() == gen && !userStopped && !sslSocket.isClosed) {
                    val length = input.readInt()
                    if (length <= 0 || length > MAX_FRAME_BYTES) {
                        throw IllegalStateException("Invalid Cast v2 frame length: $length")
                    }
                    val frame = ByteArray(length)
                    input.readFully(frame)
                    val msg = decodeCastMessage(frame) ?: continue
                    handleIncomingMessage(
                        gen = gen,
                        msg = msg,
                        streamUrl = streamUrl,
                        title = title,
                        extension = ext,
                        startTimeMs = startTimeMs
                    )
                }
            } catch (t: Throwable) {
                if (sessionGen.get() != gen || userStopped) return@Thread
                val reason = t.message ?: t::class.java.simpleName
                Log.w(TAG, "Cast v2 socket error: $reason")
                if (!hasEverPlayedInSession) {
                    failBeforeStart(gen, reason)
                } else {
                    handleMidStreamDrop(gen, reason)
                }
            } finally {
                runCatching { sslSocket?.close() }
                runCatching { rawSocket?.close() }
            }
        }, "CastBeam-CastV2-$gen").also {
            readerThread = it
            it.isDaemon = true
            it.start()
        }
    }

    private fun handleIncomingMessage(
        gen: Int,
        msg: CastMessage,
        streamUrl: String,
        title: String,
        extension: String,
        startTimeMs: Long
    ) {
        if (sessionGen.get() != gen || userStopped) return

        when (msg.namespace) {
            NS_HEARTBEAT -> {
                val json = runCatching { JSONObject(msg.payloadUtf8) }.getOrNull() ?: return
                if (json.optString("type") == "PING") {
                    sendAsync(
                        sourceId = SENDER_ID,
                        destinationId = msg.sourceId.ifBlank { RECEIVER_ID },
                        namespace = NS_HEARTBEAT,
                        payload = JSONObject().put("type", "PONG").toString()
                    )
                }
            }

            NS_CONNECTION -> {
                val json = runCatching { JSONObject(msg.payloadUtf8) }.getOrNull() ?: return
                if (json.optString("type") == "CLOSE" && msg.sourceId == transportId) {
                    if (!hasEverPlayedInSession) {
                        failBeforeStart(gen, "Receiver closed connection")
                    } else {
                        handleMidStreamDrop(gen, "Receiver closed connection")
                    }
                }
            }

            NS_RECEIVER -> {
                val json = runCatching { JSONObject(msg.payloadUtf8) }.getOrNull() ?: return
                when (json.optString("type")) {
                    "RECEIVER_STATUS" -> {
                        val status = json.optJSONObject("status") ?: return
                        status.optJSONObject("volume")?.let { vol ->
                            val level = vol.optDouble("level", -1.0)
                            if (level in 0.0..1.0) {
                                postUpdate(volume = (level * 100.0).toInt().coerceIn(0, 100))
                            }
                        }

                        val apps = status.optJSONArray("applications")
                        val app = findReceiverApp(apps)
                        if (app != null && transportId == null) {
                            val tid = app.optString("transportId").takeIf { it.isNotBlank() } ?: return
                            transportId = tid
                            Log.d(TAG, "Connected to Default Media Receiver transport=$tid")
                            sendAsync(
                                sourceId = SENDER_ID,
                                destinationId = tid,
                                namespace = NS_CONNECTION,
                                payload = JSONObject().put("type", "CONNECT").toString()
                            )
                            sendLoadCommand(
                                destinationId = tid,
                                streamUrl = streamUrl,
                                title = title,
                                extension = extension,
                                startTimeMs = startTimeMs
                            )
                        } else if (app == null && hasEverPlayedInSession && !userStopped) {
                            // User exited Cast on TV remote or app closed
                            handleSessionStoppedExternally(gen)
                        }
                    }

                    "LAUNCH_ERROR" -> {
                        if (!hasEverPlayedInSession) {
                            val err = json.optString("reason", "LAUNCH_ERROR")
                            failBeforeStart(gen, "Receiver launch failed: $err")
                        }
                    }
                }
            }

            NS_MEDIA -> {
                val json = runCatching { JSONObject(msg.payloadUtf8) }.getOrNull() ?: return
                when (json.optString("type")) {
                    "LOAD_FAILED", "INVALID_REQUEST", "LOAD_CANCELLED" -> {
                        val detail = json.optString("detailedErrorCode")
                            .ifBlank { json.optString("reason") }
                            .ifBlank { json.optString("type") }
                        if (!hasEverPlayedInSession) {
                            failBeforeStart(gen, "Cast receiver rejected stream ($detail)")
                        } else {
                            handleMidStreamDrop(gen, "Cast receiver error ($detail)")
                        }
                    }

                    "MEDIA_STATUS" -> {
                        val statuses = json.optJSONArray("status") ?: return
                        if (statuses.length() == 0) return
                        val s = statuses.optJSONObject(0) ?: return
                        handleMediaStatus(gen, s)
                    }
                }
            }
        }
    }

    private fun handleMediaStatus(gen: Int, s: JSONObject) {
        if (s.has("mediaSessionId")) {
            mediaSessionId = s.optLong("mediaSessionId")
        }
        val playerState = s.optString("playerState")
        val idleReason = s.optString("idleReason")

        val mediaObj = s.optJSONObject("media")
        if (mediaObj != null) {
            val streamType = mediaObj.optString("streamType")
            if (streamType.equals("LIVE", ignoreCase = true)) {
                isLiveSession = true
            } else if (streamType.equals("BUFFERED", ignoreCase = true)) {
                isLiveSession = false
            }
            val durationSec = mediaObj.optDouble("duration", -1.0)
            if (durationSec > 0.0 && durationSec.isFinite()) {
                lastKnownDurationMs = (durationSec * 1000.0).toLong()
                isLiveSession = false
            }
        }

        val currentTimeSec = s.optDouble("currentTime", -1.0)
        if (currentTimeSec >= 0.0 && currentTimeSec.isFinite()) {
            val reportedMs = (currentTimeSec * 1000.0).toLong()
            val nowMs = System.currentTimeMillis()
            val activeTarget = pendingSeekTargetMs
            if (activeTarget >= 0L && nowMs < pendingSeekHoldUntilMs) {
                val distToTarget = kotlin.math.abs(reportedMs - activeTarget)
                val distToOrigin = if (pendingSeekOriginMs >= 0L) {
                    kotlin.math.abs(reportedMs - pendingSeekOriginMs)
                } else {
                    Long.MAX_VALUE
                }
                val settled = distToTarget <= SEEK_SETTLE_TOLERANCE_MS &&
                    (kotlin.math.abs(activeTarget - pendingSeekOriginMs) <= SEEK_SETTLE_TOLERANCE_MS ||
                        distToTarget < distToOrigin)
                if (settled) {
                    pendingSeekTargetMs = -1L
                    pendingSeekOriginMs = -1L
                    pendingSeekHoldUntilMs = 0L
                    lastKnownPositionMs = reportedMs
                    lastStatusUpdateAtMs = nowMs
                }
            } else {
                pendingSeekTargetMs = -1L
                pendingSeekOriginMs = -1L
                pendingSeekHoldUntilMs = 0L
                lastKnownPositionMs = reportedMs
                lastStatusUpdateAtMs = nowMs
            }
        }

        when (playerState) {
            "PLAYING" -> {
                if (!hasEverPlayedInSession) {
                    hasEverPlayedInSession = true
                    cancelLoadTimeout()
                    startStatusPoll(gen)
                }
                currentPhase = PlaybackPhase.PLAYING
                val seekable = !isLiveSession || lastKnownDurationMs > 0L
                postUpdate(
                    phase = PlaybackPhase.PLAYING,
                    positionMs = lastKnownPositionMs,
                    durationMs = lastKnownDurationMs,
                    isSeekable = seekable,
                    isLive = isLiveSession,
                    errorMessage = null
                )
            }

            "BUFFERING", "LOADING" -> {
                if (!hasEverPlayedInSession) {
                    currentPhase = PlaybackPhase.OPENING
                } else {
                    currentPhase = PlaybackPhase.BUFFERING
                }
                val seekable = !isLiveSession || lastKnownDurationMs > 0L
                postUpdate(
                    phase = currentPhase,
                    positionMs = lastKnownPositionMs,
                    durationMs = lastKnownDurationMs,
                    isSeekable = seekable,
                    isLive = isLiveSession
                )
            }

            "PAUSED" -> {
                if (!hasEverPlayedInSession) {
                    hasEverPlayedInSession = true
                    cancelLoadTimeout()
                    startStatusPoll(gen)
                }
                currentPhase = PlaybackPhase.PAUSED
                val seekable = !isLiveSession || lastKnownDurationMs > 0L
                postUpdate(
                    phase = PlaybackPhase.PAUSED,
                    positionMs = lastKnownPositionMs,
                    durationMs = lastKnownDurationMs,
                    isSeekable = seekable,
                    isLive = isLiveSession
                )
            }

            "IDLE" -> {
                if (idleReason.equals("ERROR", ignoreCase = true)) {
                    if (!hasEverPlayedInSession) {
                        failBeforeStart(gen, "Receiver could not decode stream")
                    } else {
                        handleMidStreamDrop(gen, "Receiver playback error")
                    }
                } else if (idleReason.equals("FINISHED", ignoreCase = true) && hasEverPlayedInSession) {
                    if (isLiveSession) {
                        handleMidStreamDrop(gen, "Live stream ended unexpectedly")
                    } else {
                        closeConnectionAndEnd(gen, PlaybackPhase.ENDED)
                    }
                } else if (idleReason.equals("CANCELLED", ignoreCase = true) && hasEverPlayedInSession) {
                    handleSessionStoppedExternally(gen)
                }
            }
        }
    }

    private fun sendLoadCommand(
        destinationId: String,
        streamUrl: String,
        title: String,
        extension: String,
        startTimeMs: Long
    ) {
        val contentType = mimeTypeForExtension(extension)
        val streamType = if (isLiveSession) "LIVE" else "BUFFERED"
        val mediaJson = JSONObject()
            .put("contentId", streamUrl)
            .put("streamType", streamType)
            .put("contentType", contentType)
            .put(
                "metadata",
                JSONObject()
                    .put("metadataType", 0)
                    .put("title", title.ifBlank { "Video Stream" })
            )

        val reqId = requestIdGen.getAndIncrement()
        loadRequestId = reqId
        val payload = JSONObject()
            .put("type", "LOAD")
            .put("requestId", reqId)
            .put("autoplay", true)
            .put("media", mediaJson)
        if (!isLiveSession && startTimeMs > 2_000L) {
            payload.put("currentTime", startTimeMs / 1000.0)
        } else {
            payload.put("currentTime", 0)
        }

        Log.d(TAG, "Sending Cast v2 LOAD ($streamType, $contentType) -> $streamUrl")
        sendAsync(
            sourceId = SENDER_ID,
            destinationId = destinationId,
            namespace = NS_MEDIA,
            payload = payload.toString()
        )
    }

    fun togglePlayPause() {
        val shouldPause = currentPhase == PlaybackPhase.PLAYING || currentPhase == PlaybackPhase.BUFFERING
        if (shouldPause) pause() else resume()
    }

    fun pause() {
        val tid = transportId ?: return
        val msid = mediaSessionId ?: return
        sendAsync(
            sourceId = SENDER_ID,
            destinationId = tid,
            namespace = NS_MEDIA,
            payload = JSONObject()
                .put("type", "PAUSE")
                .put("mediaSessionId", msid)
                .put("requestId", requestIdGen.getAndIncrement())
                .toString()
        )
        currentPhase = PlaybackPhase.PAUSED
        postUpdate(phase = PlaybackPhase.PAUSED)
    }

    fun resume() {
        val tid = transportId ?: return
        val msid = mediaSessionId ?: return
        sendAsync(
            sourceId = SENDER_ID,
            destinationId = tid,
            namespace = NS_MEDIA,
            payload = JSONObject()
                .put("type", "PLAY")
                .put("mediaSessionId", msid)
                .put("requestId", requestIdGen.getAndIncrement())
                .toString()
        )
        currentPhase = PlaybackPhase.PLAYING
        postUpdate(phase = PlaybackPhase.PLAYING)
    }

    fun seekTo(positionMs: Long) {
        val tid = transportId ?: return
        val msid = mediaSessionId ?: return
        if (isLiveSession && lastKnownDurationMs <= 0L) return
        val clamped = if (lastKnownDurationMs > 0L) {
            positionMs.coerceIn(0L, lastKnownDurationMs)
        } else {
            positionMs.coerceAtLeast(0L)
        }
        val nowMs = System.currentTimeMillis()
        if (pendingSeekTargetMs < 0L || nowMs >= pendingSeekHoldUntilMs) {
            pendingSeekOriginMs = estimatedPositionMs()
        }
        pendingSeekTargetMs = clamped
        pendingSeekHoldUntilMs = nowMs + SEEK_HOLD_TIMEOUT_MS
        sendAsync(
            sourceId = SENDER_ID,
            destinationId = tid,
            namespace = NS_MEDIA,
            payload = JSONObject()
                .put("type", "SEEK")
                .put("mediaSessionId", msid)
                .put("currentTime", clamped / 1000.0)
                .put("resumeState", if (currentPhase == PlaybackPhase.PAUSED) "PLAYBACK_PAUSE" else "PLAYBACK_START")
                .put("requestId", requestIdGen.getAndIncrement())
                .toString()
        )
        lastKnownPositionMs = clamped
        lastStatusUpdateAtMs = nowMs
        postUpdate(positionMs = clamped)
    }

    fun seekBy(deltaMs: Long) {
        val nowMs = System.currentTimeMillis()
        val base = if (pendingSeekTargetMs >= 0L && nowMs < pendingSeekHoldUntilMs) {
            pendingSeekTargetMs
        } else {
            estimatedPositionMs()
        }
        seekTo(base + deltaMs)
    }

    fun setVolume(volumePercent: Int) {
        val clamped = volumePercent.coerceIn(0, 100)
        sendAsync(
            sourceId = SENDER_ID,
            destinationId = RECEIVER_ID,
            namespace = NS_RECEIVER,
            payload = JSONObject()
                .put("type", "SET_VOLUME")
                .put("volume", JSONObject().put("level", clamped / 100.0))
                .put("requestId", requestIdGen.getAndIncrement())
                .toString()
        )
        postUpdate(volume = clamped)
    }

    fun stop(emitState: Boolean = true) {
        userStopped = true
        val tid = transportId
        val msid = mediaSessionId
        sessionGen.incrementAndGet()
        activeRenderer = null
        currentPhase = PlaybackPhase.STOPPED

        if (tid != null && msid != null) {
            writeExecutor.execute {
                runCatching {
                    sendMessageInternal(
                        sourceId = SENDER_ID,
                        destinationId = tid,
                        namespace = NS_MEDIA,
                        payload = JSONObject()
                            .put("type", "STOP")
                            .put("mediaSessionId", msid)
                            .put("requestId", requestIdGen.getAndIncrement())
                            .toString()
                    )
                    sendMessageInternal(
                        sourceId = SENDER_ID,
                        destinationId = tid,
                        namespace = NS_CONNECTION,
                        payload = JSONObject().put("type", "CLOSE").toString()
                    )
                }
                closeConnectionInternal()
            }
        } else {
            closeConnectionInternal()
        }

        if (emitState) {
            postUpdate(
                phase = PlaybackPhase.STOPPED,
                positionMs = 0L,
                errorMessage = null
            )
            mainHandler.post { onSessionEnded() }
        }
    }

    fun release() {
        stop(emitState = false)
        runCatching { scheduler.shutdownNow() }
        runCatching { writeExecutor.shutdownNow() }
    }

    private fun estimatedPositionMs(): Long {
        val nowMs = System.currentTimeMillis()
        if (pendingSeekTargetMs >= 0L && nowMs < pendingSeekHoldUntilMs) {
            return pendingSeekTargetMs
        }
        if (currentPhase == PlaybackPhase.PLAYING && lastStatusUpdateAtMs > 0L) {
            val delta = (nowMs - lastStatusUpdateAtMs).coerceAtLeast(0L)
            val est = lastKnownPositionMs + delta
            return if (lastKnownDurationMs > 0L) est.coerceAtMost(lastKnownDurationMs) else est
        }
        return lastKnownPositionMs
    }

    private fun startHeartbeat(gen: Int) {
        heartbeatFuture?.cancel(false)
        heartbeatFuture = scheduler.scheduleAtFixedRate({
            if (sessionGen.get() != gen || userStopped) return@scheduleAtFixedRate
            sendAsync(
                sourceId = SENDER_ID,
                destinationId = RECEIVER_ID,
                namespace = NS_HEARTBEAT,
                payload = JSONObject().put("type", "PING").toString()
            )
        }, 5L, 5L, TimeUnit.SECONDS)
    }

    private fun startStatusPoll(gen: Int) {
        statusPollFuture?.cancel(false)
        var ticks = 0
        statusPollFuture = scheduler.scheduleAtFixedRate({
            if (sessionGen.get() != gen || userStopped) return@scheduleAtFixedRate
            val tid = transportId ?: return@scheduleAtFixedRate
            ticks++
            // Advance displayed time smoothly between polls when playing
            if (currentPhase == PlaybackPhase.PLAYING && !isLiveSession) {
                postUpdate(positionMs = estimatedPositionMs())
            }
            val shouldPoll = isAppInForeground() || ticks % 3 == 0
            if (shouldPoll) {
                sendAsync(
                    sourceId = SENDER_ID,
                    destinationId = tid,
                    namespace = NS_MEDIA,
                    payload = JSONObject()
                        .put("type", "GET_STATUS")
                        .put("requestId", requestIdGen.getAndIncrement())
                        .toString()
                )
            }
        }, 1L, 1L, TimeUnit.SECONDS)
    }

    private fun cancelLoadTimeout() {
        loadTimeoutFuture?.cancel(false)
        loadTimeoutFuture = null
    }

    private fun failBeforeStart(gen: Int, reason: String) {
        if (sessionGen.get() != gen || userStopped) return
        sessionGen.incrementAndGet()
        activeRenderer = null
        closeConnectionInternal()
        mainHandler.post { onLoadFailed(reason) }
    }

    private fun handleMidStreamDrop(gen: Int, reason: String) {
        if (sessionGen.get() != gen || userStopped) return
        sessionGen.incrementAndGet()
        activeRenderer = null
        closeConnectionInternal()
        mainHandler.post { onPlaybackDropped(reason) }
    }

    private fun handleSessionStoppedExternally(gen: Int) {
        if (sessionGen.get() != gen || userStopped) return
        closeConnectionAndEnd(gen, PlaybackPhase.STOPPED)
    }

    private fun closeConnectionAndEnd(gen: Int, endPhase: PlaybackPhase) {
        if (sessionGen.get() != gen) return
        sessionGen.incrementAndGet()
        activeRenderer = null
        currentPhase = endPhase
        closeConnectionInternal()
        postUpdate(
            phase = endPhase,
            positionMs = if (endPhase == PlaybackPhase.ENDED) lastKnownDurationMs else 0L
        )
        mainHandler.post { onSessionEnded() }
    }

    private fun closeConnectionInternal() {
        cancelLoadTimeout()
        heartbeatFuture?.cancel(false)
        heartbeatFuture = null
        statusPollFuture?.cancel(false)
        statusPollFuture = null
        pendingSeekTargetMs = -1L
        pendingSeekOriginMs = -1L
        pendingSeekHoldUntilMs = 0L
        val sock = socket
        socket = null
        outputStream = null
        transportId = null
        mediaSessionId = null
        readerThread = null
        runCatching { sock?.close() }
    }

    private fun sendAsync(
        sourceId: String,
        destinationId: String,
        namespace: String,
        payload: String
    ) {
        writeExecutor.execute {
            runCatching {
                sendMessageInternal(sourceId, destinationId, namespace, payload)
            }
        }
    }

    @Synchronized
    private fun sendMessageInternal(
        sourceId: String,
        destinationId: String,
        namespace: String,
        payload: String
    ) {
        val out = outputStream ?: return
        val bytes = encodeCastMessage(
            CastMessage(
                sourceId = sourceId,
                destinationId = destinationId,
                namespace = namespace,
                payloadUtf8 = payload
            )
        )
        out.writeInt(bytes.size)
        out.write(bytes)
        out.flush()
    }

    private fun findReceiverApp(apps: JSONArray?): JSONObject? {
        if (apps == null) return null
        for (i in 0 until apps.length()) {
            val app = apps.optJSONObject(i) ?: continue
            if (app.optString("appId") == DEFAULT_MEDIA_RECEIVER_APP_ID) {
                return app
            }
        }
        return null
    }

    private fun postUpdate(
        phase: PlaybackPhase? = null,
        positionMs: Long? = null,
        durationMs: Long? = null,
        isSeekable: Boolean? = null,
        isLive: Boolean? = null,
        volume: Int? = null,
        errorMessage: String? = null
    ) {
        mainHandler.post {
            onStateUpdate(phase, positionMs, durationMs, isSeekable, isLive, volume, errorMessage)
        }
    }

    private data class CastMessage(
        val sourceId: String,
        val destinationId: String,
        val namespace: String,
        val payloadUtf8: String
    )

    private fun encodeCastMessage(msg: CastMessage): ByteArray {
        val out = ByteArrayOutputStream(msg.payloadUtf8.length + 128)
        // field 1: protocol_version = 0 (CASTV2_1_0)
        writeVarintField(out, 1, 0L)
        // field 2: source_id
        writeStringField(out, 2, msg.sourceId)
        // field 3: destination_id
        writeStringField(out, 3, msg.destinationId)
        // field 4: namespace
        writeStringField(out, 4, msg.namespace)
        // field 5: payload_type = 0 (STRING)
        writeVarintField(out, 5, 0L)
        // field 6: payload_utf8
        writeStringField(out, 6, msg.payloadUtf8)
        return out.toByteArray()
    }

    private fun decodeCastMessage(bytes: ByteArray): CastMessage? {
        var i = 0
        var sourceId = ""
        var destinationId = ""
        var namespace = ""
        var payloadUtf8 = ""
        var payloadType = 0L

        while (i < bytes.size) {
            val (tag, nextIdx) = readVarint(bytes, i) ?: return null
            i = nextIdx
            val fieldNumber = (tag ushr 3).toInt()
            val wireType = (tag and 0x07L).toInt()
            when (wireType) {
                0 -> {
                    val (value, vNext) = readVarint(bytes, i) ?: return null
                    i = vNext
                    if (fieldNumber == 5) payloadType = value
                }
                2 -> {
                    val (lenLong, lNext) = readVarint(bytes, i) ?: return null
                    i = lNext
                    val len = lenLong.toInt()
                    if (len < 0 || i + len > bytes.size) return null
                    val str = String(bytes, i, len, Charsets.UTF_8)
                    i += len
                    when (fieldNumber) {
                        2 -> sourceId = str
                        3 -> destinationId = str
                        4 -> namespace = str
                        6 -> payloadUtf8 = str
                    }
                }
                5 -> i += 4
                1 -> i += 8
                else -> return null
            }
        }
        if (payloadType != 0L || namespace.isBlank() || payloadUtf8.isBlank()) return null
        return CastMessage(sourceId, destinationId, namespace, payloadUtf8)
    }

    private fun writeVarintField(out: ByteArrayOutputStream, fieldNumber: Int, value: Long) {
        writeVarint(out, ((fieldNumber shl 3) or 0).toLong())
        writeVarint(out, value)
    }

    private fun writeStringField(out: ByteArrayOutputStream, fieldNumber: Int, value: String) {
        val utf8 = value.toByteArray(Charsets.UTF_8)
        writeVarint(out, ((fieldNumber shl 3) or 2).toLong())
        writeVarint(out, utf8.size.toLong())
        out.write(utf8)
    }

    private fun writeVarint(out: ByteArrayOutputStream, raw: Long) {
        var v = raw
        while (true) {
            if ((v and 0x7FL.inv()) == 0L) {
                out.write(v.toInt())
                return
            }
            out.write(((v.toInt() and 0x7F) or 0x80))
            v = v ushr 7
        }
    }

    private fun readVarint(bytes: ByteArray, start: Int): Pair<Long, Int>? {
        var result = 0L
        var shift = 0
        var i = start
        while (i < bytes.size && shift < 64) {
            val b = bytes[i++].toInt() and 0xFF
            result = result or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) {
                return result to i
            }
            shift += 7
        }
        return null
    }

    private fun createTrustAllSocketFactory(): SSLSocketFactory {
        val trustManagers = arrayOf<TrustManager>(
            object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
        )
        return SSLContext.getInstance("TLS").apply {
            init(null, trustManagers, SecureRandom())
        }.socketFactory
    }

    companion object {
        private const val DEFAULT_CAST_PORT = 8009
        private const val CONNECT_TIMEOUT_MS = 5_000
        private const val SOCKET_READ_TIMEOUT_MS = 20_000
        private const val LOAD_TIMEOUT_SECONDS = 12L
        private const val SEEK_HOLD_TIMEOUT_MS = 4_000L
        private const val SEEK_SETTLE_TOLERANCE_MS = 6_000L
        private const val MAX_FRAME_BYTES = 2 * 1024 * 1024

        private const val SENDER_ID = "sender-0"
        private const val RECEIVER_ID = "receiver-0"
        private const val DEFAULT_MEDIA_RECEIVER_APP_ID = "CC1AD845"

        private const val NS_CONNECTION = "urn:x-cast:com.google.cast.tp.connection"
        private const val NS_HEARTBEAT = "urn:x-cast:com.google.cast.tp.heartbeat"
        private const val NS_RECEIVER = "urn:x-cast:com.google.cast.receiver"
        private const val NS_MEDIA = "urn:x-cast:com.google.cast.media"

        private val NATIVE_EXTENSIONS = setOf("mp4", "m4v", "webm", "m3u8", "mov")

        fun isSupportedExtension(extension: String): Boolean =
            extension.lowercase(Locale.US) in NATIVE_EXTENSIONS

        fun mimeTypeForExtension(extension: String): String = when (extension.lowercase(Locale.US)) {
            "m3u8" -> "application/x-mpegurl"
            "webm" -> "video/webm"
            "mp4", "m4v", "mov" -> "video/mp4"
            else -> "video/mp4"
        }
    }
}
