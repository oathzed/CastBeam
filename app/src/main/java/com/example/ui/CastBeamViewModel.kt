package com.example.ui

import android.app.Application
import android.webkit.CookieManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.browser.AdBlockEngine
import com.example.browser.AdBlockStats
import com.example.browser.BrowserBookmark
import com.example.browser.BrowserBookmarkStore
import com.example.browser.BrowserHistoryEntry
import com.example.browser.BrowserHistoryStore
import com.example.browser.BrowserTabState
import com.example.browser.BrowserTabStore
import com.example.browser.DetectedStream
import com.example.browser.LocalStreamProxy
import com.example.browser.StreamResolver
import com.example.browser.VideoStreamExtractor
import com.example.cast.GoogleCastV2Controller
import com.example.cast.KodiJsonRpcController
import com.example.cast.SoapResult
import com.example.cast.VideoCompatibilityInspector
import com.example.data.CastRepository
import com.example.data.local.CastBeamDatabase
import com.example.data.local.CastHistoryEntity
import com.example.data.local.CastPreferences
import com.example.data.remote.UrlProbeService
import com.example.stremio.NetworkSpeedEstimator
import com.example.stremio.NetworkSpeedInfo
import com.example.stremio.StremioAddon
import com.example.stremio.StremioCatalogItem
import com.example.stremio.StremioClient
import com.example.stremio.StremioEpisode
import com.example.stremio.StremioMetaDetails
import com.example.stremio.StremioStream
import com.example.update.GitHubReleaseInfo
import com.example.update.GitHubUpdateChecker
import com.example.update.UpdateCheckResult
import com.example.update.UpdateDownloadState
import com.example.vlc.CastEngineHolder
import com.example.vlc.CastEngineSettings
import com.example.vlc.CastEngineSnapshot
import com.example.vlc.CastProtocol
import com.example.vlc.ChromecastVideoMode
import com.example.vlc.DiscoveredRenderer
import com.example.vlc.HwDecodeMode
import com.example.vlc.KodiDeviceStore
import com.example.vlc.PlaybackPhase
import com.example.vlc.RecentCastDeviceStore
import com.example.vlc.SavedKodiDevice
import com.example.vlc.ThemeMode
import com.example.vlc.TranscodeQuality
import com.example.vlc.UrlProbeResult
import com.example.vlc.VideoStreamInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.videolan.libvlc.util.VLCVideoLayout

enum class MainTab {
    CAST,
    BROWSER,
    LIBRARY,
    ENGINE
}

enum class LibraryFilter(val label: String) {
    ALL("All"),
    SAVED("Saved"),
    DIRECT("Direct"),
    TRANSCODE("Transcode")
}

data class CastUiState(
    val activeTab: MainTab = MainTab.CAST,
    val urlInput: String = "",
    val urlError: String? = null,
    val isProbing: Boolean = false,
    val probeResult: UrlProbeResult? = null,
    val browserUrl: String = "",
    val browserUrlFocusTrigger: Int = 0,
    val browserPauseVideoTrigger: Int = 0,
    val browserTabs: List<BrowserTabState> = listOf(BrowserTabState(id = BrowserTabStore.DEFAULT_TAB_ID)),
    val activeBrowserTabId: String = BrowserTabStore.DEFAULT_TAB_ID,
    val browserStreamsByTab: Map<String, List<DetectedStream>> = emptyMap(),
    val browserStreams: List<DetectedStream> = emptyList(),
    val showBrowserTabsSheet: Boolean = false,
    val showBrowserStreamsSheet: Boolean = false,
    val showBrowserBookmarksSheet: Boolean = false,
    val showBrowserHistorySheet: Boolean = false,
    val showBrowserAdBlockSheet: Boolean = false,
    val showDevicePicker: Boolean = false,
    val showFullPlayer: Boolean = false,
    val pendingCastAfterDeviceSelect: Boolean = false,
    val librarySearch: String = "",
    val librarySearchFocusTrigger: Int = 0,
    val libraryFilter: LibraryFilter = LibraryFilter.ALL,
    val showClearHistoryDialog: Boolean = false,
    // Stremio add-ons & network-aware stream search
    val showStremioAddonsSheet: Boolean = false,
    val isInstallingAddon: Boolean = false,
    val addonInstallError: String? = null,
    val stremioSearchQuery: String = "",
    val isSearchingStremio: Boolean = false,
    val stremioSearchCompleted: Boolean = false,
    val stremioSearchResults: List<StremioCatalogItem> = emptyList(),
    val selectedStremioItem: StremioCatalogItem? = null,
    val selectedStremioMeta: StremioMetaDetails? = null,
    val selectedStremioEpisode: StremioEpisode? = null,
    val isLoadingStremioMeta: Boolean = false,
    val isLoadingStremioStreams: Boolean = false,
    val stremioStreams: List<StremioStream> = emptyList(),
    val stremioAddonErrors: List<String> = emptyList(),
    val stremioQueriedAddonCount: Int = 0,
    val networkSpeedInfo: NetworkSpeedInfo? = null
)

private data class PendingCastHeaders(
    val url: String,
    val title: String,
    val extension: String,
    val isPlaylist: Boolean,
    val needsTranscode: Boolean,
    val mimeType: String?,
    val referer: String?,
    val origin: String?,
    val userAgent: String?,
    val cookies: String?,
    val codecHint: String? = null,
    val resolutionPixels: Int? = null
)

class CastBeamViewModel(application: Application) : AndroidViewModel(application) {

    private val database = CastBeamDatabase.getInstance(application)
    private val repository = CastRepository(database.castHistoryDao())
    private val preferences = CastPreferences(application)
    private val probeService = UrlProbeService()
    private val vlcEngine = CastEngineHolder.get(application)

    val engineSnapshot: StateFlow<CastEngineSnapshot> = vlcEngine.snapshot

    val engineSettings: StateFlow<CastEngineSettings> = preferences.engineSettings
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), CastEngineSettings())

    val themeMode: StateFlow<ThemeMode> = preferences.themeMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), ThemeMode.DARK)

    val allLibraryEntries: StateFlow<List<CastHistoryEntity>> = repository.allEntries
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val recentEntries: StateFlow<List<CastHistoryEntity>> = repository.recentEntries
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val stremioAddons: StateFlow<List<StremioAddon>> = preferences.stremioAddons
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val browserBookmarks: StateFlow<List<BrowserBookmark>> = preferences.browserBookmarks
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val browserHistory: StateFlow<List<BrowserHistoryEntry>> = preferences.browserHistory
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val adBlockEnabled: StateFlow<Boolean> = preferences.adBlockEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)

    val savedKodiDevices: StateFlow<List<SavedKodiDevice>> = preferences.savedKodiDevices
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val githubUpdateRepo: StateFlow<String> = preferences.githubUpdateRepo
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), GitHubUpdateChecker.DEFAULT_REPO)

    private val _updateCheckResult = MutableStateFlow<UpdateCheckResult>(UpdateCheckResult.Idle)
    val updateCheckResult: StateFlow<UpdateCheckResult> = _updateCheckResult.asStateFlow()

    private val _updateDownloadState = MutableStateFlow<UpdateDownloadState>(UpdateDownloadState.Idle)
    val updateDownloadState: StateFlow<UpdateDownloadState> = _updateDownloadState.asStateFlow()

    val adBlockStats: StateFlow<AdBlockStats> = AdBlockEngine.stats

    private val _uiState = MutableStateFlow(CastUiState())
    val uiState: StateFlow<CastUiState> = _uiState.asStateFlow()

    private var probeJob: Job? = null
    private var startStreamJob: Job? = null
    private var stremioSearchJob: Job? = null
    private var stremioStreamsJob: Job? = null
    private val browserHistoryMutex = Mutex()
    private val recentCastDevicesMutex = Mutex()
    private var pendingBrowserCast: PendingCastHeaders? = null
    private var pendingResumeUrl: String? = null
    private var pendingResumePositionMs: Long = 0L
    private var activeHistoryUrl: String? = null
    private var lastObservedLivePosMs: Long = 0L
    private var lastObservedLiveDurMs: Long = 0L
    private var lastSavedPosMs: Long = -1L
    private var lastSavedDurMs: Long = -1L
    private var lastProgressWriteAtMs: Long = 0L
    // Remembers referer/origin/userAgent/cookies for streams detected in the Browser tab
    // so copying a URL and hitting Preview or Cast on the main page still loads properly.
    private val knownStreamHeaders = LinkedHashMap<String, PendingCastHeaders>(32)
    private val knownVideoInfo = LinkedHashMap<String, VideoStreamInfo>(32)

    init {
        AdBlockEngine.initialize(application)
        vlcEngine.onRequestFreshStreamUrl = { currentUrl, ext ->
            findFreshBrowserStreamUrl(currentUrl, ext)
        }
        viewModelScope.launch {
            preferences.engineSettings.collect { settings ->
                vlcEngine.updateSettings(settings)
            }
        }
        viewModelScope.launch {
            preferences.recentCastDevices.collect { recentDevices ->
                vlcEngine.updateRecentCastDevices(recentDevices)
            }
        }
        viewModelScope.launch {
            preferences.savedKodiDevices.collect { kodiDevices ->
                vlcEngine.updateManualKodiDevices(kodiDevices)
            }
        }
        viewModelScope.launch {
            vlcEngine.snapshot.collect { snap ->
                handlePlaybackProgressSnapshot(snap)
            }
        }
        viewModelScope.launch {
            val (savedTabs, savedActiveId) = preferences.browserTabs.first()
            if (savedTabs.isNotEmpty()) {
                _uiState.update { state ->
                    val isStillDefault = state.browserTabs.size == 1 &&
                        state.browserTabs.first().id == BrowserTabStore.DEFAULT_TAB_ID &&
                        state.browserTabs.first().url.isBlank()
                    if (!isStillDefault) return@update state
                    val resolvedActive = savedActiveId?.takeIf { id -> savedTabs.any { it.id == id } }
                        ?: savedTabs.first().id
                    val activeUrl = savedTabs.firstOrNull { it.id == resolvedActive }?.url.orEmpty()
                    state.copy(
                        browserTabs = savedTabs,
                        activeBrowserTabId = resolvedActive,
                        browserUrl = activeUrl
                    )
                }
            }
        }
    }

    fun selectTab(tab: MainTab) {
        if (tab == MainTab.CAST && _uiState.value.activeTab == MainTab.CAST) {
            openDevicePicker(forCasting = false)
            return
        }
        _uiState.update { state ->
            when {
                tab == MainTab.BROWSER && state.activeTab == MainTab.BROWSER ->
                    state.copy(browserUrlFocusTrigger = state.browserUrlFocusTrigger + 1)
                tab == MainTab.LIBRARY && state.activeTab == MainTab.LIBRARY ->
                    state.copy(librarySearchFocusTrigger = state.librarySearchFocusTrigger + 1)
                else ->
                    state.copy(
                        activeTab = tab,
                        browserUrlFocusTrigger = 0,
                        librarySearchFocusTrigger = 0
                    )
            }
        }
    }

    fun consumeBrowserUrlFocusRequest() {
        _uiState.update { state ->
            if (state.browserUrlFocusTrigger != 0) state.copy(browserUrlFocusTrigger = 0) else state
        }
    }

    fun consumeLibrarySearchFocusRequest() {
        _uiState.update { state ->
            if (state.librarySearchFocusTrigger != 0) state.copy(librarySearchFocusTrigger = 0) else state
        }
    }

    fun onUrlInputChanged(value: String) {
        _uiState.update {
            val cleanedError = if (it.urlError != null) null else null
            it.copy(
                urlInput = value,
                urlError = cleanedError,
                probeResult = if (value.trim() == it.probeResult?.originalUrl) it.probeResult else null
            )
        }
        probeJob?.cancel()
        val trimmed = value.trim()
        if (probeService.isValidHttpUrl(trimmed)) {
            val quick = probeService.quickParse(trimmed)
            if (quick.isLikelyVideo) {
                _uiState.update { it.copy(probeResult = quick) }
            }
            probeJob = viewModelScope.launch {
                delay(550)
                runProbeInternal(trimmed)
            }
        }
    }

    fun handleIncomingTextOrUrl(raw: String) {
        val extracted = probeService.extractFirstUrl(raw) ?: raw.trim()
        if (!probeService.isValidHttpUrl(extracted)) return
        _uiState.update {
            it.copy(
                activeTab = MainTab.CAST,
                urlInput = extracted,
                urlError = null
            )
        }
        viewModelScope.launch {
            runProbeInternal(extracted)
        }
    }

    fun clearUrlInput() {
        probeJob?.cancel()
        _uiState.update { it.copy(urlInput = "", urlError = null, probeResult = null, isProbing = false) }
    }

    private suspend fun runProbeInternal(url: String): UrlProbeResult {
        _uiState.update { it.copy(isProbing = true, urlError = null) }
        val result = probeService.probe(url)
        _uiState.update {
            if (it.urlInput.trim() == url) {
                it.copy(isProbing = false, probeResult = result)
            } else {
                it.copy(isProbing = false)
            }
        }
        return result
    }

    fun onCastPrimaryClicked() {
        val raw = _uiState.value.urlInput.trim()
        if (!probeService.isValidHttpUrl(raw)) {
            _uiState.update { it.copy(urlError = "Enter a valid http:// or https:// video link.") }
            return
        }
        val currentRenderer = engineSnapshot.value.selectedRenderer
        if (currentRenderer == null) {
            // Open Chromecast discovery sheet and remember to cast once a device is picked
            _uiState.update {
                it.copy(
                    showDevicePicker = true,
                    pendingCastAfterDeviceSelect = true
                )
            }
            if (!engineSnapshot.value.isScanning) {
                vlcEngine.startDiscovery()
            }
        } else {
            startStream(raw, forceLocal = false)
        }
    }

    fun onPreviewLocalClicked() {
        val raw = _uiState.value.urlInput.trim()
        if (!probeService.isValidHttpUrl(raw)) {
            _uiState.update { it.copy(urlError = "Enter a valid http:// or https:// video link.") }
            return
        }
        startStream(raw, forceLocal = true)
    }

    fun loadAndCastEntry(entry: CastHistoryEntity, autoStart: Boolean) {
        val resumablePos = if (
            entry.lastPositionMs > 3_000L &&
            (entry.durationMs <= 0L || entry.lastPositionMs < entry.durationMs - 4_000L)
        ) {
            entry.lastPositionMs
        } else {
            0L
        }
        pendingResumeUrl = entry.url
        pendingResumePositionMs = resumablePos
        _uiState.update {
            it.copy(
                activeTab = MainTab.CAST,
                urlInput = entry.url,
                urlError = null,
                probeResult = UrlProbeResult(
                    originalUrl = entry.url,
                    resolvedUrl = entry.url,
                    title = entry.title,
                    extension = entry.extension,
                    contentType = entry.contentType,
                    contentLengthBytes = entry.contentLengthBytes,
                    isLikelyVideo = true,
                    needsTranscode = entry.needsTranscode,
                    isHlsOrDash = entry.extension == "m3u8" || entry.extension == "mpd",
                    probeSucceeded = true
                )
            )
        }
        if (autoStart) {
            onCastPrimaryClicked()
        }
    }

    fun onBrowserUrlCommitted(url: String) {
        updateActiveBrowserTabState(url = url, title = if (url.isBlank()) "" else null)
    }

    fun onBrowserTitleChanged(title: String) {
        val activeTab = _uiState.value.browserTabs.firstOrNull { it.id == _uiState.value.activeBrowserTabId }
        if (activeTab == null || activeTab.url.isBlank()) return
        updateActiveBrowserTabState(url = null, title = title)
    }

    fun setBrowserTabsSheetVisible(visible: Boolean) {
        if (!visible && _uiState.value.browserTabs.isEmpty()) {
            createNewBrowserTab(initialUrl = "", switchToTab = true)
            return
        }
        _uiState.update { it.copy(showBrowserTabsSheet = visible) }
    }

    fun createNewBrowserTab(initialUrl: String = "", switchToTab: Boolean = true) {
        val newTab = BrowserTabState(
            id = BrowserTabStore.newTabId(),
            url = initialUrl.trim()
        )
        var snapshotTabs: List<BrowserTabState> = emptyList()
        var snapshotActiveId: String = newTab.id
        _uiState.update { state ->
            val updatedTabs = state.browserTabs + newTab
            val nextActiveId = if (switchToTab || state.browserTabs.isEmpty()) newTab.id else state.activeBrowserTabId
            val activeTab = updatedTabs.firstOrNull { it.id == nextActiveId }
            val nextStreams = state.browserStreamsByTab[nextActiveId].orEmpty()
            snapshotTabs = updatedTabs
            snapshotActiveId = nextActiveId
            state.copy(
                browserTabs = updatedTabs,
                activeBrowserTabId = nextActiveId,
                browserUrl = activeTab?.url.orEmpty(),
                browserStreams = nextStreams,
                showBrowserTabsSheet = false,
                showBrowserStreamsSheet = false
            )
        }
        persistBrowserTabs(snapshotTabs, snapshotActiveId)
    }

    fun selectBrowserTab(tabId: String) {
        var snapshotTabs: List<BrowserTabState> = emptyList()
        var snapshotActiveId: String = tabId
        _uiState.update { state ->
            val target = state.browserTabs.firstOrNull { it.id == tabId } ?: return@update state
            val nextStreams = state.browserStreamsByTab[target.id].orEmpty()
            snapshotTabs = state.browserTabs
            snapshotActiveId = target.id
            state.copy(
                activeBrowserTabId = target.id,
                browserUrl = target.url,
                browserStreams = nextStreams,
                showBrowserTabsSheet = false,
                showBrowserStreamsSheet = false
            )
        }
        persistBrowserTabs(snapshotTabs, snapshotActiveId)
    }

    fun closeBrowserTab(tabId: String) {
        segmentHitsByTab.remove(tabId)
        activeFrameByTab.remove(tabId)
        var snapshotTabs: List<BrowserTabState> = emptyList()
        var snapshotActiveId: String? = null
        _uiState.update { state ->
            val idx = state.browserTabs.indexOfFirst { it.id == tabId }
            if (idx < 0) return@update state
            val remaining = state.browserTabs.filterNot { it.id == tabId }
            val updatedStreamsByTab = state.browserStreamsByTab - tabId
            val nextActiveId = when {
                remaining.isEmpty() -> ""
                state.activeBrowserTabId != tabId -> state.activeBrowserTabId
                else -> remaining.getOrElse(idx) { remaining.last() }.id
            }
            val activeTab = remaining.firstOrNull { it.id == nextActiveId }
            snapshotTabs = remaining
            snapshotActiveId = nextActiveId.takeIf { it.isNotEmpty() }
            state.copy(
                browserTabs = remaining,
                activeBrowserTabId = nextActiveId,
                browserUrl = activeTab?.url.orEmpty(),
                browserStreamsByTab = updatedStreamsByTab,
                browserStreams = if (nextActiveId.isNotEmpty()) updatedStreamsByTab[nextActiveId].orEmpty() else emptyList()
            )
        }
        persistBrowserTabs(snapshotTabs, snapshotActiveId)
    }

    fun closeAllBrowserTabs() {
        segmentHitsByTab.clear()
        activeFrameByTab.clear()
        _uiState.update { state ->
            state.copy(
                browserTabs = emptyList(),
                activeBrowserTabId = "",
                browserUrl = "",
                browserStreamsByTab = emptyMap(),
                browserStreams = emptyList(),
                showBrowserStreamsSheet = false
            )
        }
        persistBrowserTabs(emptyList(), null)
    }

    private fun updateActiveBrowserTabState(url: String?, title: String?) {
        var snapshotTabs: List<BrowserTabState>? = null
        var snapshotActiveId: String? = null
        _uiState.update { state ->
            val tabs = state.browserTabs.ifEmpty {
                listOf(BrowserTabState(id = BrowserTabStore.DEFAULT_TAB_ID))
            }
            val activeId = state.activeBrowserTabId.takeIf { id -> tabs.any { it.id == id } }
                ?: tabs.first().id
            val updatedTabs = tabs.map { tab ->
                if (tab.id != activeId) {
                    tab
                } else {
                    val nextUrl = url ?: tab.url
                    val nextTitle = when {
                        nextUrl.isBlank() -> ""
                        title != null -> title
                        url != null && tab.url != url -> ""
                        else -> tab.title
                    }
                    tab.copy(url = nextUrl, title = nextTitle)
                }
            }
            val activeUrl = updatedTabs.firstOrNull { it.id == activeId }?.url.orEmpty()
            if (updatedTabs != state.browserTabs || activeId != state.activeBrowserTabId) {
                snapshotTabs = updatedTabs
                snapshotActiveId = activeId
            }
            state.copy(
                browserTabs = updatedTabs,
                activeBrowserTabId = activeId,
                browserUrl = activeUrl
            )
        }
        val tabsToSave = snapshotTabs
        if (tabsToSave != null) {
            persistBrowserTabs(tabsToSave, snapshotActiveId)
        }
    }

    private fun persistBrowserTabs(tabs: List<BrowserTabState>, activeTabId: String?) {
        viewModelScope.launch {
            preferences.saveBrowserTabs(tabs, activeTabId)
        }
    }

    private fun rememberStreamHeaders(stream: DetectedStream, cookies: String? = null): PendingCastHeaders {
        val existing = knownStreamHeaders[stream.url]
        val entry = PendingCastHeaders(
            url = stream.url,
            title = stream.title.ifBlank { existing?.title ?: "Video Stream" },
            extension = stream.extension.ifBlank { existing?.extension.orEmpty() },
            isPlaylist = stream.isPlaylist || (existing?.isPlaylist == true),
            needsTranscode = stream.needsTranscode || (existing?.needsTranscode == true),
            mimeType = stream.mimeType ?: existing?.mimeType,
            referer = stream.referer ?: existing?.referer,
            origin = stream.origin ?: existing?.origin,
            userAgent = stream.userAgent ?: existing?.userAgent,
            cookies = cookies?.takeIf { it.isNotBlank() } ?: existing?.cookies,
            codecHint = existing?.codecHint,
            resolutionPixels = stream.resolution
                ?.let { Regex("""(\d+)\s*[xX]\s*(\d+)""").find(it)?.groupValues?.getOrNull(2)?.toIntOrNull() }
                ?: existing?.resolutionPixels
        )
        if (knownStreamHeaders.size >= 64) {
            val firstKey = knownStreamHeaders.keys.firstOrNull()
            if (firstKey != null) knownStreamHeaders.remove(firstKey)
        }
        knownStreamHeaders[stream.url] = entry
        return entry
    }

    private fun rememberResolvedHeaders(originalUrl: String, resolvedUrl: String, entry: PendingCastHeaders) {
        if (knownStreamHeaders.size >= 64) {
            val firstKey = knownStreamHeaders.keys.firstOrNull()
            if (firstKey != null) knownStreamHeaders.remove(firstKey)
        }
        knownStreamHeaders[originalUrl] = entry
        knownStreamHeaders[resolvedUrl] = entry.copy(url = resolvedUrl)
    }

    private data class ActiveFrameInfo(
        val frameUrl: String,
        val durationSeconds: Int,
        val width: Int,
        val height: Int
    )

    private val segmentHitsByTab = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.ConcurrentHashMap<String, Int>>()
    private val activeFrameByTab = java.util.concurrent.ConcurrentHashMap<String, ActiveFrameInfo>()

    fun onBrowserSegmentActivity(segmentUrl: String, tabId: String = _uiState.value.activeBrowserTabId) {
        val targetTabId = tabId.ifBlank { _uiState.value.activeBrowserTabId }
        val segFamily = VideoStreamExtractor.streamFamilyKey(segmentUrl)
        if (segFamily.isBlank()) return
        val tabHits = segmentHitsByTab.getOrPut(targetTabId) { java.util.concurrent.ConcurrentHashMap() }
        val nextCount = (tabHits[segFamily] ?: 0) + 1
        tabHits[segFamily] = nextCount.coerceAtMost(20)
        // Re-rank existing streams for this tab immediately so the actively playing playlist jumps to #1
        _uiState.update { state ->
            val currentList = state.browserStreamsByTab[targetTabId] ?: return@update state
            if (currentList.isEmpty()) return@update state
            val ranked = rescoreAndCollapseBrowserStreams(targetTabId, currentList)
            val nextMap = state.browserStreamsByTab + (targetTabId to ranked)
            state.copy(
                browserStreamsByTab = nextMap,
                browserStreams = if (targetTabId == state.activeBrowserTabId) ranked else state.browserStreams
            )
        }
    }

    fun onBrowserActiveVideoFrame(
        frameUrl: String,
        durationSeconds: Int,
        width: Int,
        height: Int,
        tabId: String = _uiState.value.activeBrowserTabId
    ) {
        val targetTabId = tabId.ifBlank { _uiState.value.activeBrowserTabId }
        if (frameUrl.isBlank()) return
        val existing = activeFrameByTab[targetTabId]
        val cleanDur = if (durationSeconds > 0) durationSeconds else (existing?.durationSeconds ?: 0)
        val info = ActiveFrameInfo(
            frameUrl = frameUrl.trimEnd('/'),
            durationSeconds = cleanDur,
            width = maxOf(width, existing?.width ?: 0),
            height = maxOf(height, existing?.height ?: 0)
        )
        if (existing == info) return
        activeFrameByTab[targetTabId] = info
        _uiState.update { state ->
            val currentList = state.browserStreamsByTab[targetTabId] ?: return@update state
            if (currentList.isEmpty()) return@update state
            val ranked = rescoreAndCollapseBrowserStreams(targetTabId, currentList)
            val nextMap = state.browserStreamsByTab + (targetTabId to ranked)
            state.copy(
                browserStreamsByTab = nextMap,
                browserStreams = if (targetTabId == state.activeBrowserTabId) ranked else state.browserStreams
            )
        }
    }

    private fun rescoreAndCollapseBrowserStreams(
        tabId: String,
        rawList: List<DetectedStream>
    ): List<DetectedStream> {
        val tabHits = segmentHitsByTab[tabId]
        val activeFrame = activeFrameByTab[tabId]
        val rescored = rawList.filterNot { it.isJunk }.map { stream ->
            val family = VideoStreamExtractor.streamFamilyKey(stream.url)
            var hits = stream.segmentHits
            if (tabHits != null && family.isNotBlank() && stream.isPlaylist) {
                var matched = 0
                for ((segFam, count) in tabHits) {
                    if (VideoStreamExtractor.isSegmentInFamily(segFam, family)) {
                        matched += count
                    }
                }
                if (matched > hits) hits = matched.coerceAtMost(20)
            }

            val normalizedFrame = stream.frameUrl?.trimEnd('/') ?: stream.referer?.trimEnd('/')
            val frameMatchesActive = activeFrame != null && !normalizedFrame.isNullOrBlank() &&
                normalizedFrame.equals(activeFrame.frameUrl, ignoreCase = true)
            val effectiveDuration = stream.durationSeconds
                ?: if (frameMatchesActive && activeFrame != null && activeFrame.durationSeconds > 0 && !stream.isLive) {
                    activeFrame.durationSeconds
                } else {
                    null
                }
            val effectiveActive = stream.isActivePlayer || (frameMatchesActive && stream.isPlaylist && !stream.isChildVariant)
            val effectiveShort = !stream.isLive && effectiveDuration != null && effectiveDuration in 1..44
            val path = runCatching { android.net.Uri.parse(stream.url).encodedPath.orEmpty().lowercase() }.getOrDefault("")
            val score = VideoStreamExtractor.computeScore(
                isMasterPlaylist = stream.isMasterPlaylist,
                isPlaylist = stream.isPlaylist,
                isChildVariant = stream.isChildVariant,
                isAudioOrSubOnly = stream.isAudioOrSubOnly,
                isSegment = stream.isSegment,
                isJunk = stream.isJunk,
                verified = stream.verified,
                isKnownVideoExt = stream.extension in com.example.vlc.VlcCastEngine.ALL_VIDEO_EXTENSIONS,
                hasVideoMime = !stream.mimeType.isNullOrBlank(),
                hasAuthHeaders = !stream.referer.isNullOrBlank() || !stream.origin.isNullOrBlank(),
                isActivePlayer = effectiveActive,
                isShortClip = effectiveShort,
                isLive = stream.isLive,
                durationSeconds = effectiveDuration,
                segmentHits = hits,
                resolution = stream.resolution,
                contentLengthBytes = stream.contentLengthBytes,
                urlPath = path,
                source = stream.source
            )
            stream.copy(
                segmentHits = hits,
                durationSeconds = effectiveDuration,
                isActivePlayer = effectiveActive,
                isShortClip = effectiveShort,
                priority = score
            )
        }

        val collapsed = VideoStreamExtractor.collapseStreamFamilies(rescored)
        return collapsed
            .sortedWith(
                compareByDescending<DetectedStream> { it.isWatchableCandidate }
                    .thenByDescending { !it.isShortClip }
                    .thenByDescending { it.priority }
                    .thenByDescending { it.segmentHits }
                    .thenByDescending { it.isActivePlayer }
                    .thenByDescending { it.verified }
                    .thenByDescending { it.detectedAtMs }
            )
            .take(60)
    }

    fun onBrowserStreamDetected(stream: DetectedStream, tabId: String = _uiState.value.activeBrowserTabId) {
        if (!stream.isJunk) {
            val cookies = runCatching { CookieManager.getInstance().getCookie(stream.url) }.getOrNull()
            rememberStreamHeaders(stream, cookies)
        }
        if (stream.isSegment && !stream.isJunk) {
            onBrowserSegmentActivity(stream.url, tabId)
        }
        _uiState.update { state ->
            val targetTabId = tabId.ifBlank { state.activeBrowserTabId }
            val currentList = state.browserStreamsByTab[targetTabId].orEmpty()
            val updated = currentList.toMutableList()
            val canonicalNew = VideoStreamExtractor.canonicalStreamKey(stream.url)
            val existingIndex = updated.indexOfFirst {
                it.url == stream.url || VideoStreamExtractor.canonicalStreamKey(it.url) == canonicalNew
            }
            if (stream.isJunk) {
                if (existingIndex >= 0) {
                    updated.removeAt(existingIndex)
                }
                val nextMap = state.browserStreamsByTab + (targetTabId to updated)
                return@update state.copy(
                    browserStreamsByTab = nextMap,
                    browserStreams = if (targetTabId == state.activeBrowserTabId) updated else state.browserStreams
                )
            }

            if (existingIndex >= 0) {
                val existing = updated[existingIndex]
                val primary = if (stream.priority >= existing.priority) stream else existing
                val secondary = if (primary === stream) existing else stream
                val merged = primary.copy(
                    referer = primary.referer ?: secondary.referer,
                    origin = primary.origin ?: secondary.origin,
                    userAgent = primary.userAgent ?: secondary.userAgent,
                    frameUrl = primary.frameUrl ?: secondary.frameUrl,
                    mimeType = primary.mimeType ?: secondary.mimeType,
                    isMasterPlaylist = primary.isMasterPlaylist || secondary.isMasterPlaylist,
                    isChildVariant = if (primary.isMasterPlaylist || secondary.isMasterPlaylist) false else primary.isChildVariant && secondary.isChildVariant,
                    isLive = primary.isLive || secondary.isLive,
                    isActivePlayer = primary.isActivePlayer || secondary.isActivePlayer,
                    segmentHits = maxOf(primary.segmentHits, secondary.segmentHits),
                    durationSeconds = primary.durationSeconds ?: secondary.durationSeconds,
                    isShortClip = if (primary.isLive || secondary.isLive) false else (primary.isShortClip && secondary.isShortClip),
                    verified = primary.verified || secondary.verified,
                    resolution = primary.resolution ?: secondary.resolution,
                    bandwidthKbps = listOfNotNull(primary.bandwidthKbps, secondary.bandwidthKbps).maxOrNull(),
                    variantCount = maxOf(primary.variantCount, secondary.variantCount),
                    contentLengthBytes = listOfNotNull(primary.contentLengthBytes, secondary.contentLengthBytes).maxOrNull(),
                    posterUrl = primary.posterUrl ?: secondary.posterUrl
                )
                updated[existingIndex] = merged
            } else {
                updated.add(stream)
            }
            val sorted = rescoreAndCollapseBrowserStreams(targetTabId, updated)
            val nextMap = state.browserStreamsByTab + (targetTabId to sorted)
            state.copy(
                browserStreamsByTab = nextMap,
                browserStreams = if (targetTabId == state.activeBrowserTabId) sorted else state.browserStreams
            )
        }
    }

    fun clearBrowserStreams(tabId: String = _uiState.value.activeBrowserTabId) {
        val targetTabId = tabId.ifBlank { _uiState.value.activeBrowserTabId }
        segmentHitsByTab.remove(targetTabId)
        activeFrameByTab.remove(targetTabId)
        _uiState.update { state ->
            val nextMap = state.browserStreamsByTab - targetTabId
            state.copy(
                browserStreamsByTab = nextMap,
                browserStreams = if (targetTabId == state.activeBrowserTabId) emptyList() else state.browserStreams
            )
        }
    }

    fun setBrowserStreamsSheetVisible(visible: Boolean) {
        _uiState.update { it.copy(showBrowserStreamsSheet = visible) }
    }

    fun setBrowserBookmarksSheetVisible(visible: Boolean) {
        _uiState.update { it.copy(showBrowserBookmarksSheet = visible) }
    }

    fun toggleBrowserBookmark(url: String, title: String) {
        val cleanUrl = url.trim()
        if (!BrowserBookmarkStore.isValidWebUrl(cleanUrl)) {
            return
        }
        val key = BrowserBookmarkStore.normalizedKey(cleanUrl)
        val current = browserBookmarks.value
        val existingIndex = current.indexOfFirst { BrowserBookmarkStore.normalizedKey(it.url) == key }
        viewModelScope.launch {
            if (existingIndex >= 0) {
                val updated = current.filterIndexed { idx, _ -> idx != existingIndex }
                preferences.saveBrowserBookmarks(updated)
            } else {
                val newBookmark = BrowserBookmark(
                    url = cleanUrl,
                    title = title.trim().ifBlank { BrowserBookmark(cleanUrl, "").displayHost },
                    savedAtMs = System.currentTimeMillis()
                )
                preferences.saveBrowserBookmarks(listOf(newBookmark) + current)
            }
        }
    }

    fun saveBrowserBookmark(url: String, title: String) {
        val cleanUrl = url.trim()
        if (!BrowserBookmarkStore.isValidWebUrl(cleanUrl)) {
            return
        }
        val key = BrowserBookmarkStore.normalizedKey(cleanUrl)
        val resolvedTitle = title.trim().ifBlank { BrowserBookmark(cleanUrl, "").displayHost }
        val current = browserBookmarks.value
        val existingIndex = current.indexOfFirst { BrowserBookmarkStore.normalizedKey(it.url) == key }
        viewModelScope.launch {
            val updated = if (existingIndex >= 0) {
                current.mapIndexed { idx, item ->
                    if (idx == existingIndex) item.copy(title = resolvedTitle) else item
                }
            } else {
                listOf(
                    BrowserBookmark(
                        url = cleanUrl,
                        title = resolvedTitle,
                        savedAtMs = System.currentTimeMillis()
                    )
                ) + current
            }
            preferences.saveBrowserBookmarks(updated)
        }
    }

    fun removeBrowserBookmark(bookmark: BrowserBookmark) {
        val key = BrowserBookmarkStore.normalizedKey(bookmark.url)
        viewModelScope.launch {
            val updated = browserBookmarks.value.filterNot {
                BrowserBookmarkStore.normalizedKey(it.url) == key
            }
            preferences.saveBrowserBookmarks(updated)
        }
    }

    fun setBrowserHistorySheetVisible(visible: Boolean) {
        _uiState.update { it.copy(showBrowserHistorySheet = visible) }
    }

    fun recordBrowserHistory(url: String, title: String) {
        val cleanUrl = url.trim()
        if (!BrowserBookmarkStore.isValidWebUrl(cleanUrl)) return
        viewModelScope.launch {
            browserHistoryMutex.withLock {
                val current = preferences.browserHistory.first()
                val updated = BrowserHistoryStore.recordVisit(
                    existing = current,
                    url = cleanUrl,
                    title = title
                )
                if (updated != current) {
                    preferences.saveBrowserHistory(updated)
                }
            }
        }
    }

    fun removeBrowserHistoryEntry(entry: BrowserHistoryEntry) {
        val key = BrowserBookmarkStore.normalizedKey(entry.url)
        viewModelScope.launch {
            browserHistoryMutex.withLock {
                val current = preferences.browserHistory.first()
                val updated = current.filterNot {
                    BrowserBookmarkStore.normalizedKey(it.url) == key
                }
                preferences.saveBrowserHistory(updated)
            }
        }
    }

    fun clearBrowserHistory() {
        viewModelScope.launch {
            browserHistoryMutex.withLock {
                preferences.saveBrowserHistory(emptyList())
            }
        }
    }

    fun setBrowserAdBlockSheetVisible(visible: Boolean) {
        _uiState.update { it.copy(showBrowserAdBlockSheet = visible) }
    }

    fun setAdBlockEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferences.setAdBlockEnabled(enabled)
        }
    }

    fun refreshAdBlockFilters() {
        AdBlockEngine.forceRefreshFilters()
    }

    fun loadBrowserStreamIntoCastTab(stream: DetectedStream) {
        val cookies = runCatching { CookieManager.getInstance().getCookie(stream.url) }.getOrNull()
        rememberStreamHeaders(stream, cookies)
        val probe = UrlProbeResult(
            originalUrl = stream.url,
            resolvedUrl = stream.url,
            title = stream.title,
            extension = stream.extension,
            contentType = stream.mimeType,
            contentLengthBytes = null,
            isLikelyVideo = true,
            needsTranscode = stream.needsTranscode,
            isHlsOrDash = stream.isPlaylist,
            probeSucceeded = true
        )
        _uiState.update {
            it.copy(
                activeTab = MainTab.CAST,
                showBrowserStreamsSheet = false,
                urlInput = stream.url,
                urlError = null,
                probeResult = probe
            )
        }
        probeJob?.cancel()
        probeJob = viewModelScope.launch {
            runProbeInternal(stream.url)
        }
    }

    fun castBrowserStream(stream: DetectedStream, cookies: String?) {
        val request = rememberStreamHeaders(stream, cookies)
        _uiState.update { it.copy(showBrowserStreamsSheet = false) }
        val currentRenderer = engineSnapshot.value.selectedRenderer
        if (currentRenderer == null) {
            pendingBrowserCast = request
            _uiState.update {
                it.copy(
                    showDevicePicker = true,
                    pendingCastAfterDeviceSelect = true
                )
            }
            if (!engineSnapshot.value.isScanning) {
                vlcEngine.startDiscovery()
            }
        } else {
            startBrowserStream(request, forceLocal = false)
        }
    }

    fun previewBrowserStream(stream: DetectedStream, cookies: String?) {
        val request = rememberStreamHeaders(stream, cookies)
        _uiState.update { it.copy(showBrowserStreamsSheet = false) }
        startBrowserStream(request, forceLocal = true)
    }

    private fun startBrowserStream(request: PendingCastHeaders, forceLocal: Boolean) {
        startStreamJob?.cancel()
        pendingBrowserCast = null
        // Show the cast player immediately so tapping Cast on a browser stream (especially
        // tokenized/header-protected .m3u8 URLs) never looks frozen while resolving.
        vlcEngine.beginOpeningStream(
            title = request.title,
            url = request.url,
            extension = request.extension
        )
        _uiState.update {
            it.copy(
                showDevicePicker = false,
                pendingCastAfterDeviceSelect = false,
                showFullPlayer = true
            )
        }
        startStreamJob = viewModelScope.launch {
            try {
            val rendererName = if (forceLocal) null else engineSnapshot.value.selectedRenderer?.displayName

            val resolved = StreamResolver.resolveBeforeCast(
                url = request.url,
                fallbackExtension = request.extension,
                referer = request.referer,
                origin = request.origin,
                userAgent = request.userAgent,
                cookies = request.cookies
            )

            if (resolved.errorMessage != null) {
                vlcEngine.reportStreamError(
                    title = request.title,
                    url = request.url,
                    message = resolved.errorMessage
                )
                return@launch
            }

            val targetRenderer = if (forceLocal) null else engineSnapshot.value.selectedRenderer
            val settingsNow = engineSettings.value
            val isLanTv = targetRenderer != null && (
                targetRenderer.protocol == CastProtocol.DLNA ||
                    targetRenderer.protocol == CastProtocol.KODI ||
                    targetRenderer.protocol == CastProtocol.CASTBEAM_TV ||
                    targetRenderer.protocol == CastProtocol.ROKU ||
                    targetRenderer.protocol == CastProtocol.AIRPLAY
                )

            val videoInfo = if (!forceLocal && targetRenderer?.protocol == CastProtocol.CHROMECAST) {
                VideoCompatibilityInspector.inspect(
                    url = resolved.url,
                    extension = resolved.extension,
                    title = request.title,
                    codecHint = request.codecHint,
                    resolutionPixels = request.resolutionPixels,
                    mimeType = resolved.mimeType ?: request.mimeType,
                    referer = resolved.referer,
                    origin = resolved.origin,
                    userAgent = resolved.userAgent,
                    cookies = resolved.cookies,
                    renderer = targetRenderer,
                    settings = settingsNow
                )
            } else {
                VideoCompatibilityInspector.inferFromHints(
                    title = request.title,
                    url = resolved.url,
                    codecHint = request.codecHint,
                    resolutionPixels = request.resolutionPixels
                )
            }

            val canCastDirectLan = targetRenderer != null &&
                targetRenderer.protocol == CastProtocol.CHROMECAST &&
                !targetRenderer.ipAddress.isNullOrBlank() &&
                VideoCompatibilityInspector.canUseDirectCastV2(
                    renderer = targetRenderer,
                    extension = resolved.extension,
                    settings = settingsNow,
                    videoInfo = videoInfo
                )

            val playbackUrl = if (resolved.needsProxy) {
                val allowDerivedOrigin = !resolved.suppressOrigin
                val dropReferer = resolved.suppressReferer
                if (isLanTv) {
                    val lanUrl = LocalStreamProxy.registerLan(
                        targetUrl = resolved.url,
                        extension = resolved.extension,
                        referer = resolved.referer,
                        origin = resolved.origin,
                        userAgent = resolved.userAgent,
                        cookies = resolved.cookies,
                        deriveOriginIfMissing = allowDerivedOrigin,
                        dropRefererInitially = dropReferer
                    )
                    if (lanUrl == null) {
                        vlcEngine.reportStreamError(
                            title = request.title,
                            url = resolved.url,
                            message = "Connect to Wi-Fi so your TV can reach this phone's stream relay."
                        )
                        _uiState.update { it.copy(showFullPlayer = true) }
                        return@launch
                    }
                    lanUrl
                } else if (canCastDirectLan) {
                    LocalStreamProxy.registerLan(
                        targetUrl = resolved.url,
                        extension = resolved.extension,
                        referer = resolved.referer,
                        origin = resolved.origin,
                        userAgent = resolved.userAgent,
                        cookies = resolved.cookies,
                        deriveOriginIfMissing = allowDerivedOrigin,
                        dropRefererInitially = dropReferer
                    ) ?: LocalStreamProxy.register(
                        targetUrl = resolved.url,
                        extension = resolved.extension,
                        referer = resolved.referer,
                        origin = resolved.origin,
                        userAgent = resolved.userAgent,
                        cookies = resolved.cookies,
                        deriveOriginIfMissing = allowDerivedOrigin,
                        dropRefererInitially = dropReferer
                    )
                } else {
                    LocalStreamProxy.register(
                        targetUrl = resolved.url,
                        extension = resolved.extension,
                        referer = resolved.referer,
                        origin = resolved.origin,
                        userAgent = resolved.userAgent,
                        cookies = resolved.cookies,
                        deriveOriginIfMissing = allowDerivedOrigin,
                        dropRefererInitially = dropReferer
                    )
                }
            } else {
                resolved.url
            }

            val updatedMeta = request.copy(
                url = resolved.url,
                extension = resolved.extension,
                isPlaylist = resolved.isPlaylist,
                mimeType = resolved.mimeType ?: request.mimeType,
                referer = resolved.referer,
                origin = resolved.origin,
                userAgent = resolved.userAgent,
                cookies = resolved.cookies
            )
            rememberResolvedHeaders(request.url, resolved.url, updatedMeta)
            if (playbackUrl != resolved.url) {
                rememberResolvedHeaders(playbackUrl, resolved.url, updatedMeta)
            }
            rememberVideoInfo(request.url, resolved.url, playbackUrl, info = videoInfo)

            val needsVideoTranscode = VideoCompatibilityInspector.requiresVideoTranscode(
                renderer = targetRenderer,
                settings = settingsNow,
                videoInfo = videoInfo
            )
            val probe = UrlProbeResult(
                originalUrl = request.url,
                resolvedUrl = resolved.url,
                title = request.title,
                extension = resolved.extension,
                contentType = resolved.mimeType ?: request.mimeType,
                contentLengthBytes = null,
                isLikelyVideo = true,
                needsTranscode = request.needsTranscode || needsVideoTranscode,
                isHlsOrDash = resolved.isPlaylist,
                probeSucceeded = true
            )

            if (forceLocal || targetRenderer == null) {
                _uiState.update {
                    it.copy(
                        urlInput = resolved.url,
                        probeResult = probe,
                        showDevicePicker = false,
                        pendingCastAfterDeviceSelect = false,
                        showFullPlayer = true
                    )
                }
            }

            val resumeMs = resolveResumePositionMs(resolved.url, request.url)
            val historyUrl = resolved.url.ifBlank { request.url }
            activeHistoryUrl = historyUrl
            lastObservedLivePosMs = resumeMs
            lastObservedLiveDurMs = 0L
            lastSavedPosMs = resumeMs
            lastSavedDurMs = 0L
            lastProgressWriteAtMs = 0L

            repository.recordStream(
                probe = probe,
                rendererName = rendererName
            )

            vlcEngine.playUrl(
                url = playbackUrl,
                title = request.title,
                extension = resolved.extension,
                forceLocal = forceLocal,
                startTimeMs = resumeMs,
                httpReferer = if (resolved.needsProxy) null else resolved.referer,
                httpUserAgent = if (resolved.needsProxy) null else resolved.userAgent,
                httpCookies = if (resolved.needsProxy) null else resolved.cookies,
                videoInfo = videoInfo
            )
            recordRecentCastDevice(targetRenderer)

            _uiState.update {
                it.copy(
                    urlInput = resolved.url,
                    probeResult = probe,
                    showDevicePicker = false,
                    pendingCastAfterDeviceSelect = false,
                    browserPauseVideoTrigger = if (!forceLocal && rendererName != null) {
                        it.browserPauseVideoTrigger + 1
                    } else {
                        it.browserPauseVideoTrigger
                    }
                )
            }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                vlcEngine.reportStreamError(
                    title = request.title,
                    url = request.url,
                    message = t.message?.takeIf { it.isNotBlank() } ?: "Could not start stream."
                )
            }
        }
    }

    private fun startStream(rawUrl: String, forceLocal: Boolean) {
        startStreamJob?.cancel()
        startStreamJob = viewModelScope.launch {
            val existingProbe = _uiState.value.probeResult
                ?.takeIf { it.originalUrl == rawUrl || it.resolvedUrl == rawUrl }
                ?: probeService.quickParse(rawUrl)

            val initialUrl = existingProbe.resolvedUrl.ifBlank { rawUrl }
            val cachedHeaders = knownStreamHeaders[rawUrl] ?: knownStreamHeaders[initialUrl]
            val targetRenderer = if (forceLocal) null else engineSnapshot.value.selectedRenderer
            val rendererName = targetRenderer?.displayName
            val isLanTv = targetRenderer != null && (
                targetRenderer.protocol == CastProtocol.DLNA ||
                    targetRenderer.protocol == CastProtocol.KODI ||
                    targetRenderer.protocol == CastProtocol.CASTBEAM_TV ||
                    targetRenderer.protocol == CastProtocol.ROKU ||
                    targetRenderer.protocol == CastProtocol.AIRPLAY
                )

            val playbackUrl: String
            val finalProbe: UrlProbeResult
            val directReferer: String?
            val directUserAgent: String?
            val directCookies: String?
            val settingsNow = engineSettings.value
            val videoInfo: VideoStreamInfo

            if (LocalStreamProxy.isProxyUrl(initialUrl)) {
                playbackUrl = initialUrl
                finalProbe = existingProbe
                directReferer = null
                directUserAgent = null
                directCookies = null
                videoInfo = knownVideoInfo[initialUrl]
                    ?: cachedHeaders?.url?.let { knownVideoInfo[it] }
                    ?: VideoCompatibilityInspector.inferFromHints(
                        title = cachedHeaders?.title ?: existingProbe.title,
                        url = cachedHeaders?.url ?: initialUrl,
                        codecHint = cachedHeaders?.codecHint,
                        resolutionPixels = cachedHeaders?.resolutionPixels
                    )
            } else {
                val cookies = cachedHeaders?.cookies
                    ?: runCatching { CookieManager.getInstance().getCookie(initialUrl) }.getOrNull()

                val resolved = StreamResolver.resolveBeforeCast(
                    url = initialUrl,
                    fallbackExtension = cachedHeaders?.extension?.ifBlank { existingProbe.extension } ?: existingProbe.extension,
                    referer = cachedHeaders?.referer,
                    origin = cachedHeaders?.origin,
                    userAgent = cachedHeaders?.userAgent,
                    cookies = cookies
                )

                if (resolved.errorMessage != null) {
                    vlcEngine.reportStreamError(
                        title = cachedHeaders?.title ?: existingProbe.title,
                        url = initialUrl,
                        message = resolved.errorMessage
                    )
                    _uiState.update {
                        it.copy(
                            showDevicePicker = false,
                            pendingCastAfterDeviceSelect = false,
                            showFullPlayer = true
                        )
                    }
                    return@launch
                }

                val resolvedTitle = cachedHeaders?.title?.takeIf { it.isNotBlank() && it != "Video Stream" }
                    ?: existingProbe.title
                videoInfo = if (!forceLocal && targetRenderer?.protocol == CastProtocol.CHROMECAST) {
                    VideoCompatibilityInspector.inspect(
                        url = resolved.url,
                        extension = resolved.extension,
                        title = resolvedTitle,
                        codecHint = cachedHeaders?.codecHint,
                        resolutionPixels = cachedHeaders?.resolutionPixels,
                        mimeType = resolved.mimeType ?: existingProbe.contentType,
                        referer = resolved.referer,
                        origin = resolved.origin,
                        userAgent = resolved.userAgent,
                        cookies = resolved.cookies,
                        renderer = targetRenderer,
                        settings = settingsNow
                    )
                } else {
                    VideoCompatibilityInspector.inferFromHints(
                        title = resolvedTitle,
                        url = resolved.url,
                        codecHint = cachedHeaders?.codecHint,
                        resolutionPixels = cachedHeaders?.resolutionPixels
                    )
                }

                val canCastDirectLan = targetRenderer != null &&
                    targetRenderer.protocol == CastProtocol.CHROMECAST &&
                    !targetRenderer.ipAddress.isNullOrBlank() &&
                    VideoCompatibilityInspector.canUseDirectCastV2(
                        renderer = targetRenderer,
                        extension = resolved.extension,
                        settings = settingsNow,
                        videoInfo = videoInfo
                    )

                playbackUrl = if (resolved.needsProxy) {
                    val allowDerivedOrigin = !resolved.suppressOrigin
                    if (isLanTv) {
                        val lanUrl = LocalStreamProxy.registerLan(
                            targetUrl = resolved.url,
                            extension = resolved.extension,
                            referer = resolved.referer,
                            origin = resolved.origin,
                            userAgent = resolved.userAgent,
                            cookies = resolved.cookies,
                            deriveOriginIfMissing = allowDerivedOrigin
                        )
                        if (lanUrl == null) {
                            vlcEngine.reportStreamError(
                                title = cachedHeaders?.title ?: existingProbe.title,
                                url = resolved.url,
                                message = "Connect to Wi-Fi so your TV can reach this phone's stream relay."
                            )
                            _uiState.update { it.copy(showFullPlayer = true) }
                            return@launch
                        }
                        lanUrl
                    } else if (canCastDirectLan) {
                        LocalStreamProxy.registerLan(
                            targetUrl = resolved.url,
                            extension = resolved.extension,
                            referer = resolved.referer,
                            origin = resolved.origin,
                            userAgent = resolved.userAgent,
                            cookies = resolved.cookies,
                            deriveOriginIfMissing = allowDerivedOrigin
                        ) ?: LocalStreamProxy.register(
                            targetUrl = resolved.url,
                            extension = resolved.extension,
                            referer = resolved.referer,
                            origin = resolved.origin,
                            userAgent = resolved.userAgent,
                            cookies = resolved.cookies,
                            deriveOriginIfMissing = allowDerivedOrigin
                        )
                    } else {
                        LocalStreamProxy.register(
                            targetUrl = resolved.url,
                            extension = resolved.extension,
                            referer = resolved.referer,
                            origin = resolved.origin,
                            userAgent = resolved.userAgent,
                            cookies = resolved.cookies,
                            deriveOriginIfMissing = allowDerivedOrigin
                        )
                    }
                } else {
                    resolved.url
                }

                directReferer = if (resolved.needsProxy) null else resolved.referer
                directUserAgent = if (resolved.needsProxy) null else resolved.userAgent
                directCookies = if (resolved.needsProxy) null else resolved.cookies
                if (resolved.needsProxy && playbackUrl != resolved.url) {
                    val proxyMeta = PendingCastHeaders(
                        url = resolved.url,
                        title = cachedHeaders?.title?.takeIf { it.isNotBlank() && it != "Video Stream" } ?: existingProbe.title,
                        extension = resolved.extension,
                        isPlaylist = resolved.isPlaylist,
                        needsTranscode = existingProbe.needsTranscode,
                        mimeType = resolved.mimeType ?: existingProbe.contentType,
                        referer = resolved.referer,
                        origin = resolved.origin,
                        userAgent = resolved.userAgent,
                        cookies = resolved.cookies,
                        codecHint = cachedHeaders?.codecHint,
                        resolutionPixels = cachedHeaders?.resolutionPixels
                    )
                    rememberResolvedHeaders(playbackUrl, resolved.url, proxyMeta)
                }
                rememberVideoInfo(rawUrl, initialUrl, resolved.url, playbackUrl, info = videoInfo)

                val needsVideoTranscode = VideoCompatibilityInspector.requiresVideoTranscode(
                    renderer = targetRenderer,
                    settings = settingsNow,
                    videoInfo = videoInfo
                )
                finalProbe = existingProbe.copy(
                    resolvedUrl = resolved.url,
                    extension = resolved.extension.ifBlank { existingProbe.extension },
                    contentType = resolved.mimeType ?: existingProbe.contentType,
                    isLikelyVideo = true,
                    needsTranscode = existingProbe.needsTranscode || needsVideoTranscode,
                    isHlsOrDash = resolved.isPlaylist,
                    probeSucceeded = true
                )
            }

            if (forceLocal || targetRenderer == null) {
                _uiState.update {
                    it.copy(
                        probeResult = finalProbe,
                        showDevicePicker = false,
                        pendingCastAfterDeviceSelect = false,
                        showFullPlayer = true
                    )
                }
            }

            val resumeMs = resolveResumePositionMs(
                finalProbe.resolvedUrl,
                finalProbe.originalUrl,
                rawUrl,
                initialUrl
            )
            val historyUrl = finalProbe.resolvedUrl.ifBlank { finalProbe.originalUrl }
            activeHistoryUrl = historyUrl
            lastObservedLivePosMs = resumeMs
            lastObservedLiveDurMs = 0L
            lastSavedPosMs = resumeMs
            lastSavedDurMs = 0L
            lastProgressWriteAtMs = 0L

            repository.recordStream(
                probe = finalProbe,
                rendererName = rendererName
            )

            vlcEngine.playUrl(
                url = playbackUrl,
                title = cachedHeaders?.title?.takeIf { it.isNotBlank() && it != "Video Stream" } ?: finalProbe.title,
                extension = finalProbe.extension,
                forceLocal = forceLocal,
                startTimeMs = resumeMs,
                httpReferer = directReferer,
                httpUserAgent = directUserAgent,
                httpCookies = directCookies,
                videoInfo = videoInfo
            )
            recordRecentCastDevice(targetRenderer)

            _uiState.update {
                it.copy(
                    probeResult = finalProbe,
                    showDevicePicker = false,
                    pendingCastAfterDeviceSelect = false,
                    showFullPlayer = true,
                    browserPauseVideoTrigger = if (!forceLocal && rendererName != null) {
                        it.browserPauseVideoTrigger + 1
                    } else {
                        it.browserPauseVideoTrigger
                    }
                )
            }
        }
    }

    fun openDevicePicker(forCasting: Boolean = false) {
        _uiState.update {
            it.copy(
                showDevicePicker = true,
                pendingCastAfterDeviceSelect = forCasting
            )
        }
        if (!engineSnapshot.value.isScanning) {
            vlcEngine.startDiscovery()
        }
    }

    fun dismissDevicePicker() {
        pendingBrowserCast = null
        _uiState.update {
            it.copy(
                showDevicePicker = false,
                pendingCastAfterDeviceSelect = false
            )
        }
    }

    fun rescanDevices() {
        vlcEngine.refreshNetworkAndPermissionState(restartIfNeeded = false)
        vlcEngine.rescanDevices()
    }

    fun refreshNetworkAndPermissionState(restartIfNeeded: Boolean = true) {
        vlcEngine.refreshNetworkAndPermissionState(restartIfNeeded = restartIfNeeded)
    }

    fun onLocalNetworkPermissionResult(granted: Boolean) {
        vlcEngine.refreshNetworkAndPermissionState(restartIfNeeded = false)
        if (granted) {
            vlcEngine.rescanDevices()
        }
    }

    fun selectRenderer(rendererId: String?) {
        val pendingCast = _uiState.value.pendingCastAfterDeviceSelect
        val browserPending = pendingBrowserCast
        val currentUrl = _uiState.value.urlInput.trim()
        val ok = vlcEngine.selectRendererById(rendererId)
        if (!ok && rendererId != null) {
            return
        }

        if (rendererId == null) {
            _uiState.update {
                it.copy(showDevicePicker = false, pendingCastAfterDeviceSelect = false)
            }
            if (pendingCast && browserPending != null) {
                startBrowserStream(browserPending, forceLocal = true)
            } else if (pendingCast && probeService.isValidHttpUrl(currentUrl)) {
                startStream(currentUrl, forceLocal = true)
            }
        } else {
            val selectedDevice = engineSnapshot.value.renderers.firstOrNull { it.id == rendererId }
            recordRecentCastDevice(selectedDevice)
            _uiState.update {
                it.copy(showDevicePicker = false, pendingCastAfterDeviceSelect = false)
            }
            if (pendingCast && browserPending != null) {
                startBrowserStream(browserPending, forceLocal = false)
            } else if (pendingCast && probeService.isValidHttpUrl(currentUrl)) {
                startStream(currentUrl, forceLocal = false)
            } else {
                // If already playing something, redirect active stream to the new TV!
                val activeUrl = engineSnapshot.value.currentUrl
                if (!activeUrl.isNullOrBlank() &&
                    engineSnapshot.value.phase in setOf(
                        PlaybackPhase.PLAYING,
                        PlaybackPhase.PAUSED,
                        PlaybackPhase.BUFFERING,
                        PlaybackPhase.OPENING
                    )
                ) {
                    val origHeaders = knownStreamHeaders[activeUrl]
                    if (LocalStreamProxy.isProxyUrl(activeUrl) && origHeaders != null) {
                        startBrowserStream(origHeaders, forceLocal = false)
                    } else {
                        startStreamJob?.cancel()
                        startStreamJob = viewModelScope.launch {
                            val title = engineSnapshot.value.currentTitle ?: "Video Stream"
                            val ext = engineSnapshot.value.currentExtension
                            val resumeMs = engineSnapshot.value.positionMs.coerceAtLeast(lastObservedLivePosMs)
                            val videoInfo = knownVideoInfo[activeUrl] ?: if (selectedDevice?.protocol == CastProtocol.CHROMECAST) {
                                VideoCompatibilityInspector.inspect(
                                    url = activeUrl,
                                    extension = ext,
                                    title = title,
                                    codecHint = origHeaders?.codecHint,
                                    resolutionPixels = origHeaders?.resolutionPixels,
                                    mimeType = origHeaders?.mimeType,
                                    referer = origHeaders?.referer,
                                    origin = origHeaders?.origin,
                                    userAgent = origHeaders?.userAgent,
                                    cookies = origHeaders?.cookies,
                                    renderer = selectedDevice,
                                    settings = engineSettings.value
                                ).also { rememberVideoInfo(activeUrl, info = it) }
                            } else {
                                null
                            }
                            vlcEngine.playUrl(
                                url = activeUrl,
                                title = title,
                                extension = ext,
                                forceLocal = false,
                                startTimeMs = resumeMs,
                                preserveMetadata = true,
                                videoInfo = videoInfo
                            )
                        }
                    }
                }
            }
        }
    }

    private fun recordRecentCastDevice(renderer: DiscoveredRenderer?) {
        if (renderer == null) return
        viewModelScope.launch {
            recentCastDevicesMutex.withLock {
                val current = preferences.recentCastDevices.first()
                val updated = RecentCastDeviceStore.recordUsage(
                    existing = current,
                    renderer = renderer
                )
                vlcEngine.updateRecentCastDevices(updated)
                preferences.saveRecentCastDevices(updated)
            }
        }
    }

    fun testAndSaveKodiDevice(
        nameInput: String,
        hostInput: String,
        portInput: String,
        usernameInput: String,
        passwordInput: String,
        onResult: (success: Boolean, errorMessage: String?) -> Unit
    ) {
        val host = KodiJsonRpcController.normalizeHost(hostInput)
        if (!KodiJsonRpcController.isValidHost(host)) {
            onResult(false, "Enter a valid Kodi IP address or hostname.")
            return
        }
        val port = portInput.trim().ifBlank { KodiJsonRpcController.DEFAULT_PORT.toString() }.toIntOrNull()
        if (port == null || port !in 1..65535) {
            onResult(false, "Port must be between 1 and 65535 (default 8080).")
            return
        }
        val user = usernameInput.trim().takeIf { it.isNotEmpty() }
        val pass = passwordInput.takeIf { it.isNotEmpty() }

        viewModelScope.launch {
            val probe = withContext(Dispatchers.IO) {
                KodiJsonRpcController.pingAndGetInfo(
                    ipAddress = host,
                    port = port,
                    username = user,
                    password = pass
                )
            }
            when (probe) {
                is SoapResult.Error -> onResult(false, probe.message)
                is SoapResult.Success -> {
                    val info = probe.value
                    val id = KodiDeviceStore.buildId(host, port)
                    val displayName = nameInput.trim().ifBlank { "Kodi ($host)" }
                    val newEntry = SavedKodiDevice(
                        id = id,
                        displayName = displayName,
                        ipAddress = host,
                        port = port,
                        username = user,
                        password = pass,
                        versionLabel = info.versionLabel
                    )
                    val existing = preferences.savedKodiDevices.first()
                    val updated = listOf(newEntry) + existing.filterNot { it.id == id }
                    vlcEngine.updateManualKodiDevices(updated)
                    preferences.saveKodiDevices(updated)
                    onResult(true, null)
                }
            }
        }
    }

    fun removeKodiDevice(id: String) {
        viewModelScope.launch {
            val existing = preferences.savedKodiDevices.first()
            val updated = existing.filterNot { it.id == id }
            if (engineSnapshot.value.selectedRenderer?.id == id) {
                vlcEngine.selectRendererById(null)
            }
            vlcEngine.updateManualKodiDevices(updated)
            preferences.saveKodiDevices(updated)
        }
    }

    fun saveGithubUpdateRepo(rawInput: String, onResult: (Boolean, String?) -> Unit) {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) {
            viewModelScope.launch {
                preferences.setGithubUpdateRepo("")
                _updateCheckResult.value = UpdateCheckResult.Idle
                onResult(true, null)
            }
            return
        }
        val normalized = GitHubUpdateChecker.normalizeRepo(trimmed)
        if (normalized == null) {
            onResult(false, "Enter a valid GitHub repo like owner/repo or its GitHub URL.")
            return
        }
        viewModelScope.launch {
            preferences.setGithubUpdateRepo(normalized)
            _updateCheckResult.value = UpdateCheckResult.Idle
            onResult(true, null)
            checkForAppUpdates(repoOverride = normalized)
        }
    }

    fun checkForAppUpdates(repoOverride: String? = null) {
        val repo = (repoOverride ?: githubUpdateRepo.value).trim()
        if (repo.isBlank()) {
            _updateCheckResult.value = UpdateCheckResult.Error("Set a GitHub repository first.")
            return
        }
        if (_updateCheckResult.value is UpdateCheckResult.Checking) return
        _updateCheckResult.value = UpdateCheckResult.Checking
        _updateDownloadState.value = UpdateDownloadState.Idle
        viewModelScope.launch {
            _updateCheckResult.value = GitHubUpdateChecker.fetchLatestRelease(repo)
        }
    }

    fun downloadAndInstallUpdate(release: GitHubReleaseInfo) {
        if (_updateDownloadState.value is UpdateDownloadState.Downloading) return
        if (release.apkDownloadUrl.isNullOrBlank()) {
            _updateDownloadState.value = UpdateDownloadState.Error("This release does not have an .apk file attached.")
            return
        }
        val appContext = getApplication<Application>()
        _updateDownloadState.value = UpdateDownloadState.Downloading(
            tagName = release.tagName,
            progressPercent = 0,
            bytesRead = 0L,
            totalBytes = release.apkSizeBytes ?: -1L
        )
        viewModelScope.launch {
            val result = GitHubUpdateChecker.downloadApk(appContext, release) { progress ->
                _updateDownloadState.value = progress
            }
            result.fold(
                onSuccess = { apkFile ->
                    val compatibilityError = GitHubUpdateChecker.validateApkCompatibility(appContext, apkFile)
                    if (compatibilityError != null) {
                        _updateDownloadState.value = UpdateDownloadState.Error(compatibilityError)
                        return@fold
                    }
                    if (GitHubUpdateChecker.canRequestPackageInstalls(appContext)) {
                        val launched = GitHubUpdateChecker.installApk(appContext, apkFile)
                        _updateDownloadState.value = if (launched) {
                            UpdateDownloadState.InstallerOpened(apkFile, release.tagName)
                        } else {
                            UpdateDownloadState.Error("Could not launch the Android installer.")
                        }
                    } else {
                        _updateDownloadState.value = UpdateDownloadState.NeedsInstallPermission(
                            apkFile = apkFile,
                            tagName = release.tagName
                        )
                    }
                },
                onFailure = { err ->
                    _updateDownloadState.value = UpdateDownloadState.Error(
                        err.message ?: "Download failed."
                    )
                }
            )
        }
    }

    fun installDownloadedUpdate() {
        val current = _updateDownloadState.value
        val (apkFile, tagName) = when (current) {
            is UpdateDownloadState.ReadyToInstall -> current.apkFile to current.tagName
            is UpdateDownloadState.NeedsInstallPermission -> current.apkFile to current.tagName
            is UpdateDownloadState.InstallerOpened -> current.apkFile to current.tagName
            else -> return
        }
        val appContext = getApplication<Application>()
        val compatibilityError = GitHubUpdateChecker.validateApkCompatibility(appContext, apkFile)
        if (compatibilityError != null) {
            _updateDownloadState.value = UpdateDownloadState.Error(compatibilityError)
            return
        }
        if (!GitHubUpdateChecker.canRequestPackageInstalls(appContext)) {
            _updateDownloadState.value = UpdateDownloadState.NeedsInstallPermission(apkFile, tagName)
            GitHubUpdateChecker.openInstallUnknownAppsSettings(appContext)
            return
        }
        val launched = GitHubUpdateChecker.installApk(appContext, apkFile)
        _updateDownloadState.value = if (launched) {
            UpdateDownloadState.InstallerOpened(apkFile, tagName)
        } else {
            UpdateDownloadState.Error("Could not launch the Android installer.")
        }
    }

    fun refreshInstallPermissionState() {
        val current = _updateDownloadState.value
        if (current is UpdateDownloadState.NeedsInstallPermission) {
            val appContext = getApplication<Application>()
            if (GitHubUpdateChecker.canRequestPackageInstalls(appContext)) {
                _updateDownloadState.value = UpdateDownloadState.ReadyToInstall(
                    apkFile = current.apkFile,
                    tagName = current.tagName
                )
            }
        }
    }

    fun setFullPlayerVisible(visible: Boolean) {
        _uiState.update { it.copy(showFullPlayer = visible) }
        if (!visible) {
            vlcEngine.detachLocalVideoLayout()
        }
    }

    fun attachLocalVideoLayout(layout: VLCVideoLayout) {
        vlcEngine.attachLocalVideoLayout(layout)
    }

    fun detachLocalVideoLayout() {
        vlcEngine.detachLocalVideoLayout()
    }

    fun togglePlayPause() = vlcEngine.togglePlayPause()

    fun stopPlayback() {
        startStreamJob?.cancel()
        startStreamJob = null
        pendingBrowserCast = null
        flushActivePlaybackProgress()
        vlcEngine.stopPlayback()
    }

    private fun resolveResumePositionMs(vararg candidateUrls: String?): Long {
        val candidates = candidateUrls.mapNotNull { it?.trim()?.takeIf { s -> s.isNotEmpty() } }
        if (candidates.isEmpty()) return 0L
        val pending = pendingResumePositionMs
        val pendingUrl = pendingResumeUrl
        if (pending > 3_000L && pendingUrl != null && candidates.any { it == pendingUrl }) {
            pendingResumePositionMs = 0L
            pendingResumeUrl = null
            return pending
        }
        val match = allLibraryEntries.value.firstOrNull { entry ->
            candidates.any { it == entry.url }
        } ?: return 0L
        return if (match.lastPositionMs > 3_000L &&
            (match.durationMs <= 0L || match.lastPositionMs < match.durationMs - 4_000L)
        ) {
            match.lastPositionMs
        } else {
            0L
        }
    }

    private fun handlePlaybackProgressSnapshot(snap: CastEngineSnapshot) {
        val engineUrl = snap.currentUrl ?: return
        val historyUrl = activeHistoryUrl
            ?: knownStreamHeaders[engineUrl]?.url
            ?: engineUrl
        if (snap.isLiveStream) return

        when (snap.phase) {
            PlaybackPhase.OPENING -> {
                if (snap.positionMs > 0L) lastObservedLivePosMs = snap.positionMs
                if (snap.durationMs > 0L) lastObservedLiveDurMs = snap.durationMs
            }

            PlaybackPhase.PLAYING, PlaybackPhase.BUFFERING -> {
                if (snap.positionMs > 0L) lastObservedLivePosMs = snap.positionMs
                if (snap.durationMs > 0L) lastObservedLiveDurMs = snap.durationMs
                val pos = lastObservedLivePosMs
                val dur = lastObservedLiveDurMs
                if (dur > 0L && pos > 2_000L) {
                    val nearEnd = pos >= (dur * 0.97).toLong() && dur - pos <= 15_000L
                    val targetPos = if (nearEnd) 0L else pos
                    val now = System.currentTimeMillis()
                    if (now - lastProgressWriteAtMs >= 4_000L &&
                        (kotlin.math.abs(targetPos - lastSavedPosMs) >= 2_000L || dur != lastSavedDurMs)
                    ) {
                        persistProgressAsync(historyUrl, targetPos, dur, now)
                    }
                }
            }

            PlaybackPhase.PAUSED -> {
                if (snap.positionMs > 0L) lastObservedLivePosMs = snap.positionMs
                if (snap.durationMs > 0L) lastObservedLiveDurMs = snap.durationMs
                val dur = lastObservedLiveDurMs
                val pos = lastObservedLivePosMs
                if (dur > 0L && pos >= 0L) {
                    val nearEnd = pos >= (dur * 0.97).toLong() && dur - pos <= 15_000L
                    val targetPos = if (nearEnd) 0L else pos
                    if (targetPos != lastSavedPosMs || dur != lastSavedDurMs) {
                        persistProgressAsync(historyUrl, targetPos, dur, System.currentTimeMillis())
                    }
                }
            }

            PlaybackPhase.ENDED -> {
                val dur = maxOf(snap.durationMs, lastObservedLiveDurMs)
                lastObservedLivePosMs = 0L
                if (dur > 0L) {
                    persistProgressAsync(historyUrl, 0L, dur, System.currentTimeMillis())
                }
            }

            PlaybackPhase.STOPPED, PlaybackPhase.ERROR -> {
                val dur = maxOf(snap.durationMs, lastObservedLiveDurMs)
                val pos = lastObservedLivePosMs
                if (dur > 0L && pos > 2_000L) {
                    val nearEnd = pos >= (dur * 0.97).toLong() && dur - pos <= 15_000L
                    val targetPos = if (nearEnd) 0L else pos
                    if (targetPos != lastSavedPosMs || dur != lastSavedDurMs) {
                        persistProgressAsync(historyUrl, targetPos, dur, System.currentTimeMillis())
                    }
                }
            }

            PlaybackPhase.IDLE -> Unit
        }
    }

    private fun flushActivePlaybackProgress() {
        val snap = engineSnapshot.value
        val engineUrl = snap.currentUrl ?: return
        if (snap.isLiveStream) return
        val historyUrl = activeHistoryUrl
            ?: knownStreamHeaders[engineUrl]?.url
            ?: engineUrl
        val dur = maxOf(snap.durationMs, lastObservedLiveDurMs)
        val pos = maxOf(snap.positionMs, lastObservedLivePosMs)
        if (dur > 0L && pos > 2_000L) {
            val nearEnd = pos >= (dur * 0.97).toLong() && dur - pos <= 15_000L
            val targetPos = if (nearEnd) 0L else pos
            persistProgressAsync(historyUrl, targetPos, dur, System.currentTimeMillis())
        }
    }

    private fun persistProgressAsync(url: String, positionMs: Long, durationMs: Long, nowMs: Long) {
        lastSavedPosMs = positionMs
        lastSavedDurMs = durationMs
        lastProgressWriteAtMs = nowMs
        viewModelScope.launch {
            repository.updateProgress(url = url, positionMs = positionMs, durationMs = durationMs)
        }
    }

    fun seekTo(positionMs: Long) = vlcEngine.seekTo(positionMs)

    fun seekBy(deltaMs: Long) = vlcEngine.seekBy(deltaMs)

    fun setVolume(volumePercent: Int) = vlcEngine.setVolume(volumePercent)

    fun selectAudioTrack(id: Int) = vlcEngine.selectAudioTrack(id)

    fun selectSubtitleTrack(id: Int) = vlcEngine.selectSubtitleTrack(id)

    fun toggleBookmarkForCurrentProbe() {
        val probe = _uiState.value.probeResult ?: return
        viewModelScope.launch {
            repository.toggleSavedForUrl(probe)
        }
    }

    fun toggleBookmark(entry: CastHistoryEntity) {
        viewModelScope.launch {
            repository.toggleSaved(entry)
        }
    }

    fun deleteLibraryEntry(id: Long) {
        viewModelScope.launch {
            repository.deleteEntry(id)
        }
    }

    fun onLibrarySearchChanged(query: String) {
        _uiState.update { it.copy(librarySearch = query) }
    }

    fun onLibraryFilterSelected(filter: LibraryFilter) {
        _uiState.update { it.copy(libraryFilter = filter) }
    }

    fun showClearHistoryDialog(show: Boolean) {
        _uiState.update { it.copy(showClearHistoryDialog = show) }
    }

    fun confirmClearHistory() {
        viewModelScope.launch {
            repository.clearUnsavedHistory()
            _uiState.update { it.copy(showClearHistoryDialog = false) }
        }
    }

    fun setTranscodeQuality(quality: TranscodeQuality) {
        viewModelScope.launch { preferences.setQuality(quality) }
    }

    fun setAudioPassthrough(enabled: Boolean) {
        viewModelScope.launch { preferences.setAudioPassthrough(enabled) }
    }

    fun setAutoTranscode(enabled: Boolean) {
        viewModelScope.launch { preferences.setAutoTranscode(enabled) }
    }

    fun setHwDecodeMode(mode: HwDecodeMode) {
        viewModelScope.launch { preferences.setHwDecodeMode(mode) }
    }

    fun setChromecastVideoMode(mode: ChromecastVideoMode) {
        viewModelScope.launch { preferences.setChromecastVideoMode(mode) }
    }

    fun setNetworkCachingMs(ms: Int) {
        viewModelScope.launch { preferences.setNetworkCachingMs(ms) }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch { preferences.setThemeMode(mode) }
    }

    // ── Stremio Add-ons, Search & Network-Matched Stream Selection ──────────

    fun setStremioAddonsSheetVisible(visible: Boolean) {
        _uiState.update {
            it.copy(
                showStremioAddonsSheet = visible,
                addonInstallError = if (visible) it.addonInstallError else null
            )
        }
    }

    fun clearAddonInstallError() {
        _uiState.update { it.copy(addonInstallError = null) }
    }

    fun installStremioAddon(rawUrl: String) {
        if (rawUrl.isBlank()) return
        viewModelScope.launch {
            _uiState.update { it.copy(isInstallingAddon = true, addonInstallError = null) }
            val result = StremioClient.fetchManifest(rawUrl)
            result.onSuccess { addon ->
                val current = stremioAddons.value.toMutableList()
                val existingIdx = current.indexOfFirst {
                    it.manifestUrl.equals(addon.manifestUrl, ignoreCase = true) ||
                        it.id.equals(addon.id, ignoreCase = true) && it.baseUrl.equals(addon.baseUrl, ignoreCase = true)
                }
                if (existingIdx >= 0) {
                    current[existingIdx] = addon.copy(enabled = true)
                } else {
                    current.add(0, addon)
                }
                preferences.saveStremioAddons(current)
                _uiState.update { it.copy(isInstallingAddon = false, addonInstallError = null) }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isInstallingAddon = false,
                        addonInstallError = err.message ?: "Could not load addon manifest."
                    )
                }
            }
        }
    }

    fun toggleStremioAddon(manifestUrl: String) {
        viewModelScope.launch {
            val updated = stremioAddons.value.map { addon ->
                if (addon.manifestUrl == manifestUrl) addon.copy(enabled = !addon.enabled) else addon
            }
            preferences.saveStremioAddons(updated)
        }
    }

    fun removeStremioAddon(manifestUrl: String) {
        viewModelScope.launch {
            val updated = stremioAddons.value.filterNot { it.manifestUrl == manifestUrl }
            preferences.saveStremioAddons(updated)
        }
    }

    fun onStremioSearchQueryChanged(query: String) {
        val trimmed = query.trim()
        stremioSearchJob?.cancel()
        if (trimmed.isEmpty()) {
            _uiState.update {
                it.copy(
                    stremioSearchQuery = query,
                    isSearchingStremio = false,
                    stremioSearchCompleted = false,
                    stremioSearchResults = emptyList()
                )
            }
            return
        }

        _uiState.update {
            it.copy(
                stremioSearchQuery = query,
                stremioSearchCompleted = false
            )
        }

        if (trimmed.length >= 2) {
            stremioSearchJob = viewModelScope.launch {
                delay(320)
                executeStremioSearch(trimmed)
            }
        }
    }

    fun clearStremioSearch() {
        stremioSearchJob?.cancel()
        _uiState.update {
            it.copy(
                stremioSearchQuery = "",
                isSearchingStremio = false,
                stremioSearchCompleted = false,
                stremioSearchResults = emptyList()
            )
        }
    }

    fun runStremioSearch() {
        val query = _uiState.value.stremioSearchQuery.trim()
        if (query.isEmpty()) return
        stremioSearchJob?.cancel()
        stremioSearchJob = viewModelScope.launch {
            executeStremioSearch(query)
        }
    }

    private suspend fun executeStremioSearch(query: String) {
        _uiState.update { it.copy(isSearchingStremio = true, stremioSearchCompleted = false) }
        val results = StremioClient.searchCatalog(query, stremioAddons.value)
        _uiState.update {
            if (it.stremioSearchQuery.trim() == query) {
                it.copy(
                    isSearchingStremio = false,
                    stremioSearchCompleted = true,
                    stremioSearchResults = results
                )
            } else {
                it.copy(isSearchingStremio = false)
            }
        }
    }

    fun openStremioItem(item: StremioCatalogItem) {
        stremioStreamsJob?.cancel()
        _uiState.update {
            it.copy(
                selectedStremioItem = item,
                selectedStremioMeta = null,
                selectedStremioEpisode = null,
                stremioStreams = emptyList(),
                stremioAddonErrors = emptyList(),
                stremioQueriedAddonCount = 0,
                isLoadingStremioMeta = StremioClient.isSeriesType(item.type) || item.runtimeMinutes == null,
                isLoadingStremioStreams = true
            )
        }

        stremioStreamsJob = viewModelScope.launch {
            val speedDeferred = async {
                NetworkSpeedEstimator.measure(getApplication(), forceRefresh = false)
            }
            val metaDeferred = async {
                StremioClient.fetchMeta(item, stremioAddons.value)
            }

            if (StremioClient.isSeriesType(item.type)) {
                var meta = metaDeferred.await()
                val speed = speedDeferred.await()
                var resolvedImdbId = meta?.imdbId
                    ?: item.id.takeIf { it.startsWith("tt", ignoreCase = true) }
                    ?: StremioClient.resolveImdbIdFallback(item)
                if ((meta == null || meta.episodes.isEmpty()) && resolvedImdbId != null && !resolvedImdbId.equals(item.id, ignoreCase = true)) {
                    val cinemetaMeta = StremioClient.fetchMeta(item.copy(id = resolvedImdbId), stremioAddons.value)
                    if (cinemetaMeta != null && cinemetaMeta.episodes.isNotEmpty()) {
                        meta = cinemetaMeta.copy(id = item.id, imdbId = cinemetaMeta.imdbId ?: resolvedImdbId)
                    }
                } else if (meta != null && meta.imdbId == null && resolvedImdbId != null) {
                    meta = meta.copy(imdbId = resolvedImdbId)
                }
                val firstEpisode = meta?.episodes?.firstOrNull { it.season > 0 }
                _uiState.update {
                    it.copy(
                        selectedStremioMeta = meta,
                        selectedStremioEpisode = firstEpisode,
                        isLoadingStremioMeta = false,
                        networkSpeedInfo = speed
                    )
                }
                if (firstEpisode != null) {
                    val fallbackIds = buildList {
                        if (resolvedImdbId != null && !firstEpisode.id.startsWith(resolvedImdbId, ignoreCase = true)) {
                            add("$resolvedImdbId:${firstEpisode.season}:${firstEpisode.episode}")
                        }
                    }
                    loadStreamsForVideoId(
                        type = item.type,
                        videoId = firstEpisode.id,
                        runtimeMinutes = meta.runtimeMinutes ?: 45,
                        knownSpeed = speed,
                        fallbackVideoIds = fallbackIds
                    )
                } else {
                    _uiState.update { it.copy(isLoadingStremioStreams = false) }
                }
            } else {
                // Movie: fetch streams & meta & speed concurrently, then retry with resolved IMDb ID if needed
                val addonsSnapshot = stremioAddons.value
                val streamsDeferred = async {
                    StremioClient.fetchStreams(
                        type = item.type,
                        videoId = item.id,
                        addons = addonsSnapshot,
                        runtimeMinutes = item.runtimeMinutes
                    )
                }
                val speed = speedDeferred.await()
                var meta = metaDeferred.await()
                var streamResult = streamsDeferred.await()

                val enabledStreamCount = addonsSnapshot.count { it.enabled && it.supportsStreams }
                val needsFallback = streamResult.streams.isEmpty() || streamResult.queriedAddonCount < enabledStreamCount
                if (needsFallback && enabledStreamCount > 0) {
                    val resolvedImdbId = meta?.imdbId
                        ?: item.id.takeIf { it.startsWith("tt", ignoreCase = true) }
                        ?: StremioClient.resolveImdbIdFallback(item)
                    if (meta != null && meta.imdbId == null && resolvedImdbId != null) {
                        meta = meta.copy(imdbId = resolvedImdbId)
                    }
                    if (resolvedImdbId != null && !resolvedImdbId.equals(item.id, ignoreCase = true)) {
                        val fallbackResult = StremioClient.fetchStreams(
                            type = item.type,
                            videoId = resolvedImdbId,
                            addons = addonsSnapshot,
                            runtimeMinutes = meta?.runtimeMinutes ?: item.runtimeMinutes,
                            fallbackVideoIds = listOf(item.id)
                        )
                        val merged = (streamResult.streams + fallbackResult.streams).distinctBy { it.key }
                        val mergedErrors = if (merged.isNotEmpty()) emptyList() else (streamResult.addonErrors + fallbackResult.addonErrors).distinct()
                        streamResult = fallbackResult.copy(
                            streams = merged,
                            addonErrors = mergedErrors,
                            queriedAddonCount = maxOf(streamResult.queriedAddonCount, fallbackResult.queriedAddonCount)
                        )
                    }
                }

                val ranked = NetworkSpeedEstimator.rankStreamsForNetwork(streamResult.streams, speed)
                _uiState.update {
                    it.copy(
                        selectedStremioMeta = meta,
                        isLoadingStremioMeta = false,
                        isLoadingStremioStreams = false,
                        stremioStreams = ranked,
                        stremioAddonErrors = streamResult.addonErrors,
                        stremioQueriedAddonCount = streamResult.queriedAddonCount,
                        networkSpeedInfo = speed
                    )
                }
            }
        }
    }

    fun selectStremioEpisode(episode: StremioEpisode) {
        val item = _uiState.value.selectedStremioItem ?: return
        val meta = _uiState.value.selectedStremioMeta
        val runtime = meta?.runtimeMinutes ?: 45
        val resolvedImdbId = meta?.imdbId ?: item.id.takeIf { it.startsWith("tt", ignoreCase = true) }
        val fallbackIds = buildList {
            if (resolvedImdbId != null && !episode.id.startsWith(resolvedImdbId, ignoreCase = true)) {
                add("$resolvedImdbId:${episode.season}:${episode.episode}")
            }
        }
        stremioStreamsJob?.cancel()
        _uiState.update {
            it.copy(
                selectedStremioEpisode = episode,
                isLoadingStremioStreams = true,
                stremioStreams = emptyList(),
                stremioAddonErrors = emptyList()
            )
        }
        stremioStreamsJob = viewModelScope.launch {
            loadStreamsForVideoId(
                type = item.type,
                videoId = episode.id,
                runtimeMinutes = runtime,
                knownSpeed = _uiState.value.networkSpeedInfo,
                fallbackVideoIds = fallbackIds
            )
        }
    }

    private suspend fun loadStreamsForVideoId(
        type: String,
        videoId: String,
        runtimeMinutes: Int?,
        knownSpeed: NetworkSpeedInfo?,
        fallbackVideoIds: List<String> = emptyList()
    ) {
        val speed = knownSpeed ?: NetworkSpeedEstimator.measure(getApplication(), forceRefresh = false)
        val result = StremioClient.fetchStreams(
            type = type,
            videoId = videoId,
            addons = stremioAddons.value,
            runtimeMinutes = runtimeMinutes,
            fallbackVideoIds = fallbackVideoIds
        )
        val ranked = NetworkSpeedEstimator.rankStreamsForNetwork(result.streams, speed)
        _uiState.update {
            it.copy(
                isLoadingStremioStreams = false,
                stremioStreams = ranked,
                stremioAddonErrors = result.addonErrors,
                stremioQueriedAddonCount = result.queriedAddonCount,
                networkSpeedInfo = speed
            )
        }
    }

    fun dismissStremioStreamsSheet() {
        stremioStreamsJob?.cancel()
        _uiState.update {
            it.copy(
                selectedStremioItem = null,
                selectedStremioMeta = null,
                selectedStremioEpisode = null,
                isLoadingStremioMeta = false,
                isLoadingStremioStreams = false,
                stremioStreams = emptyList(),
                stremioAddonErrors = emptyList()
            )
        }
    }

    fun castStremioStream(stream: StremioStream, forceLocal: Boolean) {
        val directUrl = stream.url?.takeIf { stream.isDirectPlayable } ?: return
        val item = _uiState.value.selectedStremioItem
        val ep = _uiState.value.selectedStremioEpisode
        val displayTitle = buildString {
            append(item?.name ?: stream.title)
            if (ep != null) append(" · S${ep.season}E${ep.episode}")
            if (!stream.qualityLabel.isNullOrBlank()) append(" (${stream.qualityLabel})")
        }

        val headerLookup = stream.headers.entries.associate { it.key.lowercase() to it.value }
        val combinedHint = listOfNotNull(stream.codecHint, stream.subtitle, stream.title)
            .joinToString(" ")
            .takeIf { it.isNotBlank() }
        val request = PendingCastHeaders(
            url = directUrl,
            title = displayTitle,
            extension = stream.extension,
            isPlaylist = stream.extension in setOf("m3u8", "mpd", "m3u"),
            needsTranscode = stream.extension in setOf("mkv", "avi", "wmv", "flv", "ts", "m2ts"),
            mimeType = null,
            referer = headerLookup["referer"] ?: headerLookup["referrer"],
            origin = headerLookup["origin"],
            userAgent = headerLookup["user-agent"],
            cookies = headerLookup["cookie"],
            codecHint = combinedHint,
            resolutionPixels = stream.resolutionPixels.takeIf { it > 0 }
        )
        rememberResolvedHeaders(directUrl, directUrl, request)
        dismissStremioStreamsSheet()

        if (forceLocal) {
            startBrowserStream(request, forceLocal = true)
            return
        }
        val currentRenderer = engineSnapshot.value.selectedRenderer
        if (currentRenderer == null) {
            pendingBrowserCast = request
            _uiState.update {
                it.copy(
                    showDevicePicker = true,
                    pendingCastAfterDeviceSelect = true
                )
            }
            if (!engineSnapshot.value.isScanning) {
                vlcEngine.startDiscovery()
            }
        } else {
            startBrowserStream(request, forceLocal = false)
        }
    }

    fun resolveStremioStreamUrlForCopy(
        stream: StremioStream,
        onResolved: (resolvedUrl: String) -> Unit
    ) {
        val rawUrl = stream.url?.takeIf { stream.isDirectPlayable } ?: return
        val headerLookup = stream.headers.entries.associate { it.key.lowercase() to it.value }
        viewModelScope.launch {
            val directUrl = StreamResolver.resolveDirectUrl(
                url = rawUrl,
                fallbackExtension = stream.extension,
                referer = headerLookup["referer"] ?: headerLookup["referrer"],
                origin = headerLookup["origin"],
                userAgent = headerLookup["user-agent"],
                cookies = headerLookup["cookie"]
            )
            onResolved(directUrl)
        }
    }

    fun setAppInForeground(inForeground: Boolean) {
        vlcEngine.setAppInForeground(inForeground)
    }

    fun clearEngineError() = vlcEngine.clearError()

    fun consumeBrowserPauseVideoRequest() {
        _uiState.update { it.copy(browserPauseVideoTrigger = 0) }
    }

    private fun findFreshBrowserStreamUrl(currentUrl: String, extension: String): String? {
        val currentHeaders = knownStreamHeaders[currentUrl]
        val currentOrigUrl = currentHeaders?.url ?: currentUrl
        val currentHost = runCatching { java.net.URI(currentOrigUrl).host?.lowercase() }.getOrNull()
        val extLower = extension.lowercase()
        val candidates = _uiState.value.browserStreams
            .filter { it.isWatchableCandidate && !it.isJunk }
        val freshest = candidates.firstOrNull { stream ->
            val hostMatches = currentHost != null &&
                runCatching { java.net.URI(stream.url).host?.lowercase() }.getOrNull() == currentHost
            val extMatches = stream.extension.equals(extLower, ignoreCase = true)
            hostMatches && extMatches && stream.url != currentOrigUrl
        } ?: return null

        val headers = knownStreamHeaders[freshest.url]
        val targetRenderer = engineSnapshot.value.selectedRenderer
        val hintInfo = knownVideoInfo[currentUrl] ?: knownVideoInfo[freshest.url]
        val canCastLan = targetRenderer != null &&
            targetRenderer.protocol == CastProtocol.CHROMECAST &&
            !targetRenderer.ipAddress.isNullOrBlank() &&
            VideoCompatibilityInspector.canUseDirectCastV2(
                renderer = targetRenderer,
                extension = extLower,
                settings = engineSettings.value,
                videoInfo = hintInfo
            )
        val hasHeaders = headers != null && (
            !headers.referer.isNullOrBlank() ||
                !headers.origin.isNullOrBlank() ||
                !headers.cookies.isNullOrBlank()
            )
        val isPlaylist = freshest.isPlaylist || extLower == "m3u8" || extLower == "mpd"
        val newUrl = if (hasHeaders || isPlaylist) {
            if (canCastLan) {
                LocalStreamProxy.registerLan(
                    targetUrl = freshest.url,
                    extension = extLower,
                    referer = headers?.referer ?: currentHeaders?.referer,
                    origin = headers?.origin ?: currentHeaders?.origin,
                    userAgent = headers?.userAgent ?: currentHeaders?.userAgent,
                    cookies = headers?.cookies ?: currentHeaders?.cookies
                ) ?: LocalStreamProxy.register(
                    targetUrl = freshest.url,
                    extension = extLower,
                    referer = headers?.referer ?: currentHeaders?.referer,
                    origin = headers?.origin ?: currentHeaders?.origin,
                    userAgent = headers?.userAgent ?: currentHeaders?.userAgent,
                    cookies = headers?.cookies ?: currentHeaders?.cookies
                )
            } else {
                LocalStreamProxy.register(
                    targetUrl = freshest.url,
                    extension = extLower,
                    referer = headers?.referer ?: currentHeaders?.referer,
                    origin = headers?.origin ?: currentHeaders?.origin,
                    userAgent = headers?.userAgent ?: currentHeaders?.userAgent,
                    cookies = headers?.cookies ?: currentHeaders?.cookies
                )
            }
        } else {
            freshest.url
        }
        val meta = (headers ?: currentHeaders)?.copy(url = freshest.url)
        if (meta != null) {
            rememberResolvedHeaders(newUrl, freshest.url, meta)
        }
        return newUrl
    }

    private fun rememberVideoInfo(vararg urls: String?, info: VideoStreamInfo) {
        urls.mapNotNull { it?.takeIf { u -> u.isNotBlank() } }.forEach { u ->
            if (knownVideoInfo.size >= 64) {
                val firstKey = knownVideoInfo.keys.firstOrNull()
                if (firstKey != null) knownVideoInfo.remove(firstKey)
            }
            knownVideoInfo[u] = info
        }
    }

    // Do NOT release vlcEngine here: CastEngineHolder owns the process-scoped
    // instance so active TV casts keep streaming when MainActivity is minimized or recreated.
}
