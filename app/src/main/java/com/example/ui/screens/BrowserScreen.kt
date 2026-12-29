package com.example.ui.screens

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import androidx.compose.ui.viewinterop.AndroidView
import com.example.R
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.browser.AdBlockEngine
import com.example.browser.AdBlockStats
import com.example.browser.BrowserBookmark
import com.example.browser.BrowserBookmarkStore
import com.example.browser.BrowserHistoryEntry
import com.example.browser.BrowserTabState
import com.example.browser.BrowserTabStore
import com.example.browser.DetectedStream
import com.example.browser.NetworkStreamProber
import com.example.browser.VideoStreamExtractor
import com.example.ui.components.BookmarkEditorDialog
import com.example.ui.components.BookmarkEditorRequest
import com.example.ui.components.BrowserAdBlockSheet
import com.example.ui.components.BrowserBookmarksSheet
import com.example.ui.components.BrowserHistorySheet
import com.example.ui.components.ChromeTabCountButton
import com.example.ui.components.ChromeTabSwitcher
import com.example.ui.components.DetectedStreamsSheet
import com.example.ui.components.GradientProgressBar
import java.net.URLEncoder
import java.util.Locale
import androidx.compose.ui.res.painterResource
import com.example.ui.theme.AppIcons

private val SUPPORTED_FORMAT_CHIPS = listOf(
    "M3U8", "MPD", "M2TS", "TS", "MKV", "MP4", "WEBM", "AVI", "MOV", "FLV", "ISM"
)

/**
 * Keeps the live Chromium WebView instance alive while switching between bottom-nav tabs
 * so returning to the Browser tab preserves DOM, video playback state, and scroll offset
 * without triggering a full page reload.
 */
class BrowserWebViewHolder {
    var webView: WebView? = null
    var lastLoadedUrl: String = ""
    var currentPageUrl: String = ""
    var currentPageTitle: String = ""
    var canGoBack: Boolean = false
    var canGoForward: Boolean = false
    var blockedOnPageCount: Int = 0
    var mainFrameError: BrowserPageError? = null

    val detectedVideoHosts: MutableSet<String> =
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())
    val autoRetriedHosts: MutableSet<String> = mutableSetOf()

    var onAdBlocked: () -> Unit = {}
    var onPopupBlocked: (url: String, referer: String) -> Unit = { _, _ -> }
    var onRememberVideoHost: (DetectedStream) -> Unit = {}
    var isAdBlockEnabled: () -> Boolean = { true }
    var onPageStarted: (String) -> Unit = {}
    var onPageFinished: (String, String, WebView) -> Unit = { _, _, _ -> }
    var onMainFrameError: (BrowserPageError) -> Unit = {}
    var onProgressChanged: (Int) -> Unit = {}
    var onTitleChanged: (String) -> Unit = {}
    var onNavStateChanged: (Boolean, Boolean) -> Unit = { _, _ -> }
    var onStreamDetected: (DetectedStream) -> Unit = {}
    var onSegmentActivity: (String) -> Unit = {}
    var onActiveVideoFrame: (frameUrl: String, durationSeconds: Int, width: Int, height: Int) -> Unit = { _, _, _, _ -> }

    fun resetStateOnly() {
        lastLoadedUrl = ""
        currentPageUrl = ""
        currentPageTitle = ""
        canGoBack = false
        canGoForward = false
        blockedOnPageCount = 0
        mainFrameError = null
        detectedVideoHosts.clear()
        autoRetriedHosts.clear()
    }

    fun destroy() {
        webView?.let { wv ->
            (wv.parent as? android.view.ViewGroup)?.removeView(wv)
            wv.stopLoading()
            wv.removeJavascriptInterface("CastBeamSniffer")
            wv.destroy()
        }
        webView = null
        resetStateOnly()
    }
}

class BrowserTabWebViewStore {
    private val holders = LinkedHashMap<String, BrowserWebViewHolder>()
    val thumbnails = mutableStateMapOf<String, Bitmap>()

    fun holderFor(tabId: String): BrowserWebViewHolder =
        holders.getOrPut(tabId) { BrowserWebViewHolder() }

    fun captureThumbnail(tabId: String, webView: WebView? = holders[tabId]?.webView) {
        val wv = webView ?: holders[tabId]?.webView ?: return
        val w = wv.width
        val h = wv.height
        if (w <= 0 || h <= 0) return
        runCatching {
            val targetWidth = 360
            val scale = targetWidth.toFloat() / w.toFloat()
            val targetHeight = (h * scale).toInt().coerceIn(180, 640)
            val bitmap = Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.RGB_565)
            val canvas = android.graphics.Canvas(bitmap)
            canvas.scale(scale, scale)
            wv.draw(canvas)
            thumbnails[tabId] = bitmap
        }
    }

    fun clearThumbnail(tabId: String) {
        thumbnails.remove(tabId)
    }

    fun pruneClosedTabs(openTabIds: Set<String>) {
        val closedIds = holders.keys.filter { it !in openTabIds }
        closedIds.forEach { id ->
            holders.remove(id)?.destroy()
            thumbnails.remove(id)
        }
        val extraThumbs = thumbnails.keys.filter { it !in openTabIds }
        extraThumbs.forEach { thumbnails.remove(it) }
    }

    fun destroyAll() {
        holders.values.forEach { it.destroy() }
        holders.clear()
        thumbnails.clear()
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun BrowserScreen(
    currentUrl: String,
    detectedStreams: List<DetectedStream>,
    showStreamsSheet: Boolean,
    tabs: List<BrowserTabState> = listOf(BrowserTabState(id = BrowserTabStore.DEFAULT_TAB_ID, url = currentUrl)),
    activeTabId: String = tabs.firstOrNull()?.id ?: BrowserTabStore.DEFAULT_TAB_ID,
    streamsByTab: Map<String, List<DetectedStream>> = emptyMap(),
    showTabsSwitcher: Boolean = false,
    bookmarks: List<BrowserBookmark> = emptyList(),
    showBookmarksSheet: Boolean = false,
    historyEntries: List<BrowserHistoryEntry> = emptyList(),
    showHistorySheet: Boolean = false,
    adBlockEnabled: Boolean = true,
    adBlockStats: AdBlockStats = AdBlockStats(),
    showAdBlockSheet: Boolean = false,
    onUrlCommitted: (String) -> Unit,
    onTitleChanged: (String) -> Unit = {},
    onStreamDetected: (DetectedStream, String) -> Unit,
    onSegmentActivity: (String, String) -> Unit = { _, _ -> },
    onActiveVideoFrame: (String, Int, Int, Int, String) -> Unit = { _, _, _, _, _ -> },
    onClearStreams: (String) -> Unit,
    onSetTabsSwitcherVisible: (Boolean) -> Unit = {},
    onCreateNewTab: () -> Unit = {},
    onSelectTab: (String) -> Unit = {},
    onCloseTab: (String) -> Unit = {},
    onCloseAllTabs: () -> Unit = {},
    onSetStreamsSheetVisible: (Boolean) -> Unit,
    onSetBookmarksSheetVisible: (Boolean) -> Unit = {},
    onSaveBookmark: (String, String) -> Unit = { _, _ -> },
    onToggleBookmark: (String, String) -> Unit = { _, _ -> },
    onRemoveBookmark: (BrowserBookmark) -> Unit = {},
    onSetHistorySheetVisible: (Boolean) -> Unit = {},
    onRecordHistory: (String, String) -> Unit = { _, _ -> },
    onRemoveHistoryEntry: (BrowserHistoryEntry) -> Unit = {},
    onClearHistory: () -> Unit = {},
    onSetAdBlockSheetVisible: (Boolean) -> Unit = {},
    onToggleAdBlockEnabled: (Boolean) -> Unit = {},
    onRefreshAdBlockFilters: () -> Unit = {},
    onCastStream: (DetectedStream, String?) -> Unit,
    bottomPadding: PaddingValues,
    focusRequestCounter: Int = 0,
    onFocusRequestHandled: () -> Unit = {},
    pauseVideoTrigger: Int = 0,
    onPauseVideoHandled: () -> Unit = {},
    onNavigateBackToCast: () -> Unit = {},
    onBottomBarsMeasured: (totalBarHeightDp: Dp, addressBarHeightDp: Dp) -> Unit = { _, _ -> },
    tabWebViewStore: BrowserTabWebViewStore? = null,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val urlFocusRequester = remember { FocusRequester() }
    val density = LocalDensity.current
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val tabStore = tabWebViewStore ?: remember { BrowserTabWebViewStore() }
    val ownsStore = tabWebViewStore == null
    if (ownsStore) {
        DisposableEffect(Unit) {
            onDispose { tabStore.destroyAll() }
        }
    }

    LaunchedEffect(tabs) {
        tabStore.pruneClosedTabs(tabs.map { it.id }.toSet())
    }

    val activeTab = tabs.firstOrNull { it.id == activeTabId } ?: tabs.firstOrNull()
    val effectiveTabId = activeTab?.id ?: BrowserTabStore.DEFAULT_TAB_ID
    val activeTabUrl = activeTab?.url ?: currentUrl
    val holder = remember(effectiveTabId) { tabStore.holderFor(effectiveTabId) }
    val detectedVideoHosts = holder.detectedVideoHosts
    val rememberVideoHost: (DetectedStream) -> Unit = { stream ->
        if (!stream.isJunk && !AdBlockEngine.isExplicitVideoAdUrl(stream.url)) {
            extractHost(stream.url)?.let { detectedVideoHosts.add(it) }
        }
    }
    val streamProber = remember(effectiveTabId) {
        NetworkStreamProber { detected ->
            rememberVideoHost(detected)
            mainHandler.post { holder.onStreamDetected(detected) }
        }
    }

    var addressValue by remember(effectiveTabId, activeTabUrl) {
        mutableStateOf(TextFieldValue(activeTabUrl, TextRange(activeTabUrl.length)))
    }
    var isLoading by remember(effectiveTabId) { mutableStateOf(false) }
    var loadProgress by remember(effectiveTabId) { mutableIntStateOf(0) }
    var canGoBack by remember(effectiveTabId) { mutableStateOf(holder.canGoBack) }
    var canGoForward by remember(effectiveTabId) { mutableStateOf(holder.canGoForward) }
    var currentPageTitle by remember(effectiveTabId) { mutableStateOf(holder.currentPageTitle) }
    var currentPageUrl by remember(effectiveTabId) { mutableStateOf(holder.currentPageUrl.ifBlank { activeTabUrl }) }
    var webViewRef by remember(effectiveTabId) { mutableStateOf(holder.webView) }
    var lastLoadedUrl by remember(effectiveTabId) { mutableStateOf(holder.lastLoadedUrl) }
    var mainFrameError by remember(effectiveTabId) { mutableStateOf(holder.mainFrameError) }
    var blockedOnPageCount by remember(effectiveTabId) { mutableIntStateOf(holder.blockedOnPageCount) }
    var blockedPopupNotice by remember(effectiveTabId) { mutableStateOf<Pair<String, String>?>(null) }
    var showOverflowMenu by remember { mutableStateOf(false) }
    var pendingBookmarkEditor by remember { mutableStateOf<BookmarkEditorRequest?>(null) }
    var isAddressFocused by remember { mutableStateOf(false) }
    val currentAdBlockEnabled by rememberUpdatedState(adBlockEnabled)
    val autoRetriedHosts = holder.autoRetriedHosts
    val cookieManager = remember { CookieManager.getInstance() }

    val watchableCount = remember(detectedStreams) {
        detectedStreams.count { it.isWatchableCandidate }
    }
    val activePageUrl = currentPageUrl.ifBlank { activeTabUrl }
    val canBookmarkCurrent = BrowserBookmarkStore.isValidWebUrl(activePageUrl)
    val isCurrentBookmarked = remember(bookmarks, activePageUrl) {
        canBookmarkCurrent && bookmarks.any {
            BrowserBookmarkStore.normalizedKey(it.url) == BrowserBookmarkStore.normalizedKey(activePageUrl)
        }
    }

    val clearPageStreams: () -> Unit = {
        detectedVideoHosts.clear()
        streamProber.cancel()
        onClearStreams(effectiveTabId)
    }

    val navigateToUrl: (String) -> Unit = { url ->
        focusManager.clearFocus()
        keyboardController?.hide()
        mainFrameError = null
        holder.mainFrameError = null
        blockedOnPageCount = 0
        holder.blockedOnPageCount = 0
        if (BrowserBookmarkStore.normalizedKey(currentPageUrl) !=
            BrowserBookmarkStore.normalizedKey(url)
        ) {
            currentPageTitle = ""
            holder.currentPageTitle = ""
            clearPageStreams()
        }
        addressValue = TextFieldValue(url, TextRange(url.length))
        currentPageUrl = url
        holder.currentPageUrl = url
        onUrlCommitted(url)
        webViewRef?.let { wv ->
            lastLoadedUrl = url
            holder.lastLoadedUrl = url
            wv.loadUrl(url)
        }
    }

    val goHome: () -> Unit = {
        focusManager.clearFocus()
        keyboardController?.hide()
        mainFrameError = null
        blockedOnPageCount = 0
        currentPageTitle = ""
        currentPageUrl = ""
        lastLoadedUrl = ""
        canGoBack = false
        canGoForward = false
        isLoading = false
        loadProgress = 0
        addressValue = TextFieldValue("")
        clearPageStreams()
        tabStore.clearThumbnail(effectiveTabId)
        holder.destroy()
        webViewRef = null
        onUrlCommitted("")
    }

    val submitAddress: () -> Unit = {
        val normalized = normalizeBrowserInput(addressValue.text)
        if (normalized.isNotBlank()) {
            navigateToUrl(normalized)
        } else {
            focusManager.clearFocus()
            keyboardController?.hide()
        }
    }

    LaunchedEffect(Unit) {
        if (focusRequestCounter == 0) {
            focusManager.clearFocus()
            keyboardController?.hide()
        }
    }

    LaunchedEffect(focusRequestCounter) {
        if (focusRequestCounter > 0) {
            delay(60)
            addressValue = addressValue.copy(selection = TextRange(0, addressValue.text.length))
            runCatching { urlFocusRequester.requestFocus() }
            keyboardController?.show()
            onFocusRequestHandled()
        }
    }

    LaunchedEffect(pauseVideoTrigger) {
        if (pauseVideoTrigger > 0) {
            webViewRef?.evaluateJavascript(
                "(function(){try{document.querySelectorAll('video,audio').forEach(function(m){try{m.pause();}catch(e){}});document.querySelectorAll('iframe').forEach(function(f){try{f.contentDocument.querySelectorAll('video,audio').forEach(function(m){try{m.pause();}catch(e){}});}catch(e){}});}catch(e){}})();",
                null
            )
            onPauseVideoHandled()
        }
    }

    BackHandler(enabled = true) {
        val wv = webViewRef
        when {
            showTabsSwitcher -> onSetTabsSwitcherVisible(false)
            wv != null && wv.canGoBack() -> wv.goBack()
            activeTabUrl.isNotBlank() || currentPageUrl.isNotBlank() -> goHome()
            else -> onNavigateBackToCast()
        }
    }

    // Keep holder callbacks pointing at the active composition's state/lambdas
    SideEffect {
        holder.onRememberVideoHost = rememberVideoHost
        holder.isAdBlockEnabled = { currentAdBlockEnabled }
        holder.onAdBlocked = {
            blockedOnPageCount += 1
            holder.blockedOnPageCount = blockedOnPageCount
        }
        holder.onPopupBlocked = { url, referer ->
            blockedPopupNotice = url to referer
        }
        holder.onPageStarted = { url ->
            isLoading = true
            loadProgress = 10
            mainFrameError = null
            holder.mainFrameError = null
            blockedOnPageCount = 0
            holder.blockedOnPageCount = 0
            blockedPopupNotice = null
            if (BrowserBookmarkStore.normalizedKey(holder.currentPageUrl) !=
                BrowserBookmarkStore.normalizedKey(url)
            ) {
                currentPageTitle = ""
                holder.currentPageTitle = ""
                clearPageStreams()
            }
            currentPageUrl = url
            holder.currentPageUrl = url
            holder.lastLoadedUrl = url
            lastLoadedUrl = url
            addressValue = TextFieldValue(url, TextRange(url.length))
            onUrlCommitted(url)
            onRecordHistory(url, "")
        }
        holder.onPageFinished = { url, title, view ->
            isLoading = false
            loadProgress = 100
            currentPageUrl = url
            holder.currentPageUrl = url
            holder.lastLoadedUrl = url
            lastLoadedUrl = url
            if (title.isNotBlank()) {
                currentPageTitle = title
                holder.currentPageTitle = title
                onTitleChanged(title)
            }
            canGoBack = view.canGoBack()
            canGoForward = view.canGoForward()
            holder.canGoBack = canGoBack
            holder.canGoForward = canGoForward
            if (url.isNotBlank()) {
                onRecordHistory(url, title)
            }
        }
        holder.onMainFrameError = { error ->
            isLoading = false
            loadProgress = 0
            mainFrameError = error
            holder.mainFrameError = error
        }
        holder.onProgressChanged = { progress ->
            loadProgress = progress
            isLoading = progress in 1..99
        }
        holder.onTitleChanged = { title ->
            if (title.isNotBlank()) {
                currentPageTitle = title
                holder.currentPageTitle = title
                onTitleChanged(title)
                val active = holder.currentPageUrl
                if (active.isNotBlank()) {
                    onRecordHistory(active, title)
                }
            }
        }
        holder.onNavStateChanged = { back, forward ->
            canGoBack = back
            canGoForward = forward
            holder.canGoBack = back
            holder.canGoForward = forward
        }
        holder.onStreamDetected = { stream -> onStreamDetected(stream, effectiveTabId) }
        holder.onSegmentActivity = { segUrl -> onSegmentActivity(segUrl, effectiveTabId) }
        holder.onActiveVideoFrame = { frameUrl, durSec, width, height ->
            onActiveVideoFrame(frameUrl, durSec, width, height, effectiveTabId)
        }
    }

    // Load initial URL only if this holder has not already loaded it (prevents reloads on tab return)
    LaunchedEffect(effectiveTabId, activeTabUrl, webViewRef) {
        val wv = webViewRef ?: return@LaunchedEffect
        if (activeTabUrl.isNotBlank() && holder.lastLoadedUrl.isBlank()) {
            lastLoadedUrl = activeTabUrl
            holder.lastLoadedUrl = activeTabUrl
            holder.currentPageUrl = activeTabUrl
            wv.loadUrl(activeTabUrl)
        }
    }

    LaunchedEffect(adBlockEnabled, webViewRef) {
        val wv = webViewRef ?: return@LaunchedEffect
        if (adBlockEnabled) {
            if (currentPageUrl.isNotBlank()) {
                wv.evaluateJavascript(AdBlockEngine.buildCosmeticAndShieldScript(currentPageUrl), null)
            }
        } else {
            wv.evaluateJavascript(
                "(function(){var s=document.getElementById('castbeam-ubo-cosmetic');if(s)s.remove();})();",
                null
            )
        }
    }

    LaunchedEffect(blockedPopupNotice) {
        if (blockedPopupNotice != null) {
            kotlinx.coroutines.delay(6_000L)
            blockedPopupNotice = null
        }
    }

    val imeBottomDp = with(density) { WindowInsets.ime.getBottom(density).toDp() }
    val restBottomDp = bottomPadding.calculateBottomPadding()
    val addressBottomPadding = maxOf(imeBottomDp, restBottomDp)
    val imeAddressBgAlpha = ((imeBottomDp - restBottomDp) / 32.dp).coerceIn(0f, 1f) * 0.95f
    val addressBarSurfaceColor = MaterialTheme.colorScheme.background.copy(alpha = imeAddressBgAlpha)
    val barBorderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.28f)
    var measuredAddressBarPx by remember { mutableIntStateOf(0) }

    LaunchedEffect(measuredAddressBarPx) {
        if (measuredAddressBarPx > 0) {
            val barDp = with(density) { measuredAddressBarPx.toDp() }
            onBottomBarsMeasured(barDp, barDp)
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        if (showTabsSwitcher) {
            ChromeTabSwitcher(
                tabs = tabs,
                activeTabId = effectiveTabId,
                thumbnails = tabStore.thumbnails,
                streamsByTab = streamsByTab,
                bottomContentPaddingDp = restBottomDp,
                onSelectTab = onSelectTab,
                onCloseTab = onCloseTab,
                onCreateNewTab = {
                    tabStore.captureThumbnail(effectiveTabId, webViewRef)
                    onCreateNewTab()
                },
                onCloseAllTabs = onCloseAllTabs,
                onDismiss = { onSetTabsSwitcherVisible(false) }
            )
        } else {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(bottom = addressBottomPadding)
        ) {
        // WebView viewport or empty guidance
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .clipToBounds()
        ) {
            if (activeTabUrl.isBlank()) {
                BrowserEmptyState(
                    bookmarks = bookmarks,
                    historyEntries = historyEntries,
                    onSelectBookmark = { bookmark -> navigateToUrl(bookmark.url) },
                    onSelectHistoryEntry = { entry -> navigateToUrl(entry.url) },
                    onQuickSearch = { query ->
                        val url = normalizeBrowserInput(query)
                        navigateToUrl(url)
                    }
                )
            } else {
                key(effectiveTabId) {
                    AndroidView(
                        modifier = Modifier
                            .fillMaxSize()
                            .testTag("browser_webview"),
                        factory = { ctx ->
                            val existing = holder.webView
                            if (existing != null) {
                                (existing.parent as? android.view.ViewGroup)?.removeView(existing)
                                existing.onResume()
                                webViewRef = existing
                                existing
                            } else {
                                createConfiguredWebView(
                                    context = ctx,
                                    cookieManager = cookieManager,
                                    mainHandler = mainHandler,
                                    streamProber = streamProber,
                                    autoRetriedHosts = autoRetriedHosts,
                                    detectedVideoHosts = detectedVideoHosts,
                                    onRememberVideoHost = { stream -> holder.onRememberVideoHost(stream) },
                                    getPageTitle = { holder.currentPageTitle },
                                    getPageUrl = { holder.currentPageUrl },
                                    isAdBlockEnabled = { holder.isAdBlockEnabled() },
                                    onAdBlocked = { holder.onAdBlocked() },
                                    onPopupBlocked = { url, referer -> holder.onPopupBlocked(url, referer) },
                                    onPageStarted = { url -> holder.onPageStarted(url) },
                                    onPageFinished = { url, title, view -> holder.onPageFinished(url, title, view) },
                                    onMainFrameError = { error -> holder.onMainFrameError(error) },
                                    onProgressChanged = { progress -> holder.onProgressChanged(progress) },
                                    onTitleChanged = { title -> holder.onTitleChanged(title) },
                                    onNavStateChanged = { back, forward -> holder.onNavStateChanged(back, forward) },
                                    onStreamDetected = { stream -> holder.onStreamDetected(stream) },
                                    onSegmentActivity = { segUrl -> holder.onSegmentActivity(segUrl) },
                                    onActiveVideoFrame = { frameUrl, durSec, width, height ->
                                        holder.onActiveVideoFrame(frameUrl, durSec, width, height)
                                    }
                                ).also { wv ->
                                    holder.webView = wv
                                    webViewRef = wv
                                }
                            }
                        },
                        update = { view ->
                            holder.webView = view
                            webViewRef = view
                        }
                    )

                    val lifecycleOwner = LocalLifecycleOwner.current
                    DisposableEffect(lifecycleOwner, effectiveTabId) {
                        val observer = LifecycleEventObserver { _, event ->
                            when (event) {
                                Lifecycle.Event.ON_PAUSE -> {
                                    cookieManager.flush()
                                    webViewRef?.onPause()
                                }
                                Lifecycle.Event.ON_RESUME -> webViewRef?.onResume()
                                else -> Unit
                            }
                        }
                        lifecycleOwner.lifecycle.addObserver(observer)
                        onDispose {
                            lifecycleOwner.lifecycle.removeObserver(observer)
                            cookieManager.flush()
                            streamProber.cancel()
                            // Capture preview and pause without destroying so switching tabs preserves live page state
                            tabStore.captureThumbnail(effectiveTabId, holder.webView)
                            holder.webView?.let { wv ->
                                wv.onPause()
                                (wv.parent as? android.view.ViewGroup)?.removeView(wv)
                            }
                        }
                    }
                }

                mainFrameError?.let { pageError ->
                    BrowserErrorOverlay(
                        error = pageError,
                        onRetry = {
                            val targetUrl = pageError.url.ifBlank { activePageUrl }
                            mainFrameError = null
                            if (pageError.isRedirectLoop) {
                                expireCookiesForUrl(cookieManager, targetUrl)
                                webViewRef?.clearCache(false)
                            }
                            webViewRef?.loadUrl(targetUrl)
                        },
                        onClearAllCookiesAndRetry = {
                            val targetUrl = pageError.url.ifBlank { activePageUrl }
                            mainFrameError = null
                            autoRetriedHosts.clear()
                            cookieManager.removeAllCookies {
                                cookieManager.flush()
                                mainHandler.post {
                                    webViewRef?.clearCache(true)
                                    webViewRef?.loadUrl(targetUrl)
                                }
                            }
                        },
                        onOpenExternal = {
                            val targetUrl = pageError.url.ifBlank { activePageUrl }
                            runCatching {
                                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl)).apply {
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                context.startActivity(intent)
                            }
                        }
                    )
                }
            }

            // One-tap bypass banner when AdBlock blocks a link the user actually tapped
            androidx.compose.animation.AnimatedVisibility(
                visible = blockedPopupNotice != null,
                enter = fadeIn() + scaleIn(initialScale = 0.96f),
                exit = fadeOut() + scaleOut(targetScale = 0.96f),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(horizontal = 12.dp, vertical = 12.dp)
                    .widthIn(max = 520.dp)
                    .fillMaxWidth()
            ) {
                blockedPopupNotice?.let { (popupUrl, popupReferer) ->
                    val displayHost = remember(popupUrl) {
                        extractHost(popupUrl) ?: popupUrl.take(40)
                    }
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.inverseSurface,
                        contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                        tonalElevation = 6.dp,
                        shadowElevation = 6.dp,
                        modifier = Modifier.testTag("browser_blocked_popup_banner")
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp)
                        ) {
                            Icon(
                                painter = painterResource(AppIcons.Shield),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.inversePrimary,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(
                                text = stringResource(R.string.browser_popup_blocked, displayHost),
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(
                                onClick = {
                                    blockedPopupNotice = null
                                    val wv = webViewRef
                                    if (wv != null) {
                                        if (popupReferer.startsWith("http://", ignoreCase = true) ||
                                            popupReferer.startsWith("https://", ignoreCase = true)
                                        ) {
                                            wv.loadUrl(popupUrl, mapOf("Referer" to popupReferer))
                                        } else {
                                            wv.loadUrl(popupUrl)
                                        }
                                    }
                                },
                                colors = ButtonDefaults.textButtonColors(
                                    contentColor = MaterialTheme.colorScheme.inversePrimary
                                ),
                                modifier = Modifier
                                    .defaultMinSize(minHeight = 48.dp)
                                    .testTag("browser_blocked_popup_open")
                            ) {
                                Text(text = stringResource(R.string.browser_popup_open_anyway))
                            }
                            IconButton(
                                onClick = { blockedPopupNotice = null },
                                modifier = Modifier.testTag("browser_blocked_popup_dismiss")
                            ) {
                                Icon(
                                    painter = painterResource(AppIcons.Close),
                                    contentDescription = stringResource(R.string.browser_popup_dismiss),
                                    tint = MaterialTheme.colorScheme.inverseOnSurface.copy(alpha = 0.8f),
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
            }

            // Floating captured-streams pill
            androidx.compose.animation.AnimatedVisibility(
                visible = activeTabUrl.isNotBlank() || detectedStreams.isNotEmpty(),
                enter = fadeIn() + scaleIn(initialScale = 0.9f),
                exit = fadeOut() + scaleOut(targetScale = 0.9f),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(16.dp)
            ) {
                val badgeCount = watchableCount
                ExtendedFloatingActionButton(
                    onClick = {
                        webViewRef?.evaluateJavascript(VideoStreamExtractor.SNIFFER_JAVASCRIPT, null)
                        onSetStreamsSheetVisible(true)
                    },
                    icon = {
                        Icon(
                            painter = painterResource(if (badgeCount > 0) AppIcons.Cast else AppIcons.Videocam),
                            contentDescription = stringResource(R.string.browser_cd_open_streams)
                        )
                    },
                    text = {
                        Text(
                            text = stringResource(
                                if (badgeCount > 0) R.string.browser_video_ready else R.string.browser_video_waiting
                            )
                        )
                    },
                    containerColor = if (badgeCount > 0) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                    contentColor = if (badgeCount > 0) {
                        MaterialTheme.colorScheme.onPrimary
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    modifier = Modifier.testTag("browser_streams_fab")
                )
            }
        }

        // Single Chrome-style bottom omnibox row (Home, rounded URL pill, 3-dot menu)
        Surface(
            color = addressBarSurfaceColor,
            contentColor = MaterialTheme.colorScheme.onSurface,
            tonalElevation = 0.dp,
            modifier = Modifier
                .fillMaxWidth()
                .onSizeChanged { measuredAddressBarPx = it.height }
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                if (isLoading) {
                    GradientProgressBar(
                        progress = (loadProgress / 100f).coerceIn(0.05f, 1f),
                        height = 2.5.dp,
                        shape = RectangleShape,
                        trackColor = barBorderColor
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(1.dp)
                            .background(barBorderColor)
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = goHome,
                        enabled = activeTabUrl.isNotBlank(),
                        modifier = Modifier.testTag("browser_home_button")
                    ) {
                        Icon(
                            painter = painterResource(AppIcons.Home),
                            contentDescription = stringResource(R.string.browser_cd_home),
                            tint = if (activeTabUrl.isNotBlank()) {
                                MaterialTheme.colorScheme.onSurface
                            } else {
                                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                            }
                        )
                    }

                    val showClearInPill = addressValue.text.isNotEmpty() &&
                        (isAddressFocused || activeTabUrl.isBlank())
                    val showReloadInPill = !showClearInPill && (isLoading || activeTabUrl.isNotBlank())
                    val isHttps = activePageUrl.startsWith("https://", ignoreCase = true)

                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.92f),
                        border = BorderStroke(
                            width = 1.dp,
                            color = if (isAddressFocused) {
                                MaterialTheme.colorScheme.primary.copy(alpha = 0.7f)
                            } else {
                                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
                            }
                        ),
                        tonalElevation = 1.dp,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(
                                    start = 14.dp,
                                    end = if (showClearInPill || showReloadInPill) 0.dp else 14.dp
                                ),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                painter = painterResource(when {
                                    isAddressFocused || activeTabUrl.isBlank() -> AppIcons.Search
                                    isHttps -> AppIcons.Lock
                                    else -> AppIcons.Language
                                }),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Box(
                                modifier = Modifier.weight(1f),
                                contentAlignment = Alignment.CenterStart
                            ) {
                                if (addressValue.text.isEmpty()) {
                                    Text(
                                        text = stringResource(R.string.browser_url_placeholder),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                BasicTextField(
                                    value = addressValue,
                                    onValueChange = { addressValue = it },
                                    singleLine = true,
                                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                                        color = MaterialTheme.colorScheme.onSurface
                                    ),
                                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                    keyboardOptions = KeyboardOptions(
                                        keyboardType = KeyboardType.Uri,
                                        imeAction = ImeAction.Go
                                    ),
                                    keyboardActions = KeyboardActions(onGo = { submitAddress() }),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .focusRequester(urlFocusRequester)
                                        .onFocusChanged { isAddressFocused = it.isFocused }
                                        .testTag("browser_url_input")
                                )
                            }
                            if (showClearInPill) {
                                IconButton(
                                    onClick = { addressValue = TextFieldValue("") },
                                    modifier = Modifier.testTag("browser_clear_url_button")
                                ) {
                                    Icon(
                                        painter = painterResource(AppIcons.Close),
                                        contentDescription = stringResource(R.string.browser_cd_clear_url),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            } else if (showReloadInPill) {
                                IconButton(
                                    onClick = {
                                        if (isLoading) {
                                            webViewRef?.stopLoading()
                                        } else if (activeTabUrl.isNotBlank()) {
                                            webViewRef?.reload()
                                        }
                                    },
                                    modifier = Modifier.testTag("browser_reload_button")
                                ) {
                                    Icon(
                                        painter = painterResource(if (isLoading) {
                                            AppIcons.Close
                                        } else {
                                            AppIcons.Refresh
                                        }),
                                        contentDescription = stringResource(
                                            if (isLoading) {
                                                R.string.browser_cd_stop
                                            } else {
                                                R.string.browser_cd_reload
                                            }
                                        ),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                        }
                    }

                    IconButton(
                        onClick = {
                            focusManager.clearFocus()
                            keyboardController?.hide()
                            tabStore.captureThumbnail(effectiveTabId, webViewRef)
                            onCreateNewTab()
                        },
                        modifier = Modifier.testTag("browser_new_tab_button")
                    ) {
                        Icon(
                            painter = painterResource(AppIcons.Add),
                            contentDescription = stringResource(R.string.browser_new_tab),
                            tint = MaterialTheme.colorScheme.onSurface
                        )
                    }

                    ChromeTabCountButton(
                        tabCount = tabs.size,
                        isActive = showTabsSwitcher,
                        onClick = {
                            focusManager.clearFocus()
                            keyboardController?.hide()
                            tabStore.captureThumbnail(effectiveTabId, webViewRef)
                            onSetTabsSwitcherVisible(true)
                        }
                    )

                    Box {
                        IconButton(
                            onClick = { showOverflowMenu = true },
                            modifier = Modifier.testTag("browser_overflow_menu_button")
                        ) {
                            Icon(
                                painter = painterResource(AppIcons.MoreVert),
                                contentDescription = stringResource(R.string.browser_cd_more)
                            )
                        }

                        DropdownMenu(
                            expanded = showOverflowMenu,
                            onDismissRequest = { showOverflowMenu = false }
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 4.dp, vertical = 2.dp),
                                horizontalArrangement = Arrangement.SpaceEvenly,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                IconButton(
                                    onClick = {
                                        showOverflowMenu = false
                                        val wv = webViewRef
                                        when {
                                            wv != null && wv.canGoBack() -> wv.goBack()
                                            activeTabUrl.isNotBlank() || currentPageUrl.isNotBlank() -> goHome()
                                        }
                                    },
                                    enabled = canGoBack || activeTabUrl.isNotBlank() || currentPageUrl.isNotBlank(),
                                    modifier = Modifier.testTag("browser_back_button")
                                ) {
                                    Icon(
                                        painter = painterResource(AppIcons.ArrowBack),
                                        contentDescription = stringResource(R.string.browser_cd_back)
                                    )
                                }

                                IconButton(
                                    onClick = {
                                        showOverflowMenu = false
                                        webViewRef?.goForward()
                                    },
                                    enabled = canGoForward,
                                    modifier = Modifier.testTag("browser_forward_button")
                                ) {
                                    Icon(
                                        painter = painterResource(AppIcons.ArrowForward),
                                        contentDescription = stringResource(R.string.browser_cd_forward)
                                    )
                                }

                                IconButton(
                                    onClick = {
                                        showOverflowMenu = false
                                        if (isCurrentBookmarked) {
                                            onToggleBookmark(activePageUrl, currentPageTitle)
                                        } else {
                                            pendingBookmarkEditor = BookmarkEditorRequest(
                                                url = activePageUrl,
                                                initialTitle = currentPageTitle.ifBlank {
                                                    BrowserBookmark(activePageUrl, "").displayHost
                                                },
                                                isEditing = false
                                            )
                                        }
                                    },
                                    enabled = canBookmarkCurrent,
                                    modifier = Modifier.testTag("browser_bookmark_toggle_button")
                                ) {
                                    Icon(
                                        painter = painterResource(if (isCurrentBookmarked) {
                                            AppIcons.Bookmark
                                        } else {
                                            AppIcons.BookmarkBorder
                                        }),
                                        contentDescription = stringResource(
                                            if (isCurrentBookmarked) {
                                                R.string.browser_cd_bookmark_remove
                                            } else {
                                                R.string.browser_cd_bookmark_add
                                            }
                                        ),
                                        tint = if (isCurrentBookmarked) {
                                            MaterialTheme.colorScheme.primary
                                        } else if (canBookmarkCurrent) {
                                            MaterialTheme.colorScheme.onSurface
                                        } else {
                                            MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                                        }
                                    )
                                }

                                IconButton(
                                    onClick = {
                                        showOverflowMenu = false
                                        if (isLoading) {
                                            webViewRef?.stopLoading()
                                        } else if (activeTabUrl.isNotBlank()) {
                                            webViewRef?.reload()
                                        } else {
                                            submitAddress()
                                        }
                                    },
                                    modifier = Modifier.testTag("browser_menu_reload_button")
                                ) {
                                    Icon(
                                        painter = painterResource(if (isLoading) {
                                            AppIcons.Close
                                        } else {
                                            AppIcons.Refresh
                                        }),
                                        contentDescription = stringResource(
                                            if (isLoading) {
                                                R.string.browser_cd_stop
                                            } else {
                                                R.string.browser_cd_reload
                                            }
                                        )
                                    )
                                }
                            }

                            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

                            DropdownMenuItem(
                                text = {
                                    Text(stringResource(R.string.browser_new_tab))
                                },
                                leadingIcon = {
                                    Icon(
                                        painter = painterResource(AppIcons.Add),
                                        contentDescription = null
                                    )
                                },
                                onClick = {
                                    showOverflowMenu = false
                                    tabStore.captureThumbnail(effectiveTabId, webViewRef)
                                    onCreateNewTab()
                                },
                                modifier = Modifier.testTag("browser_menu_new_tab_button")
                            )

                            DropdownMenuItem(
                                text = {
                                    val label = stringResource(R.string.browser_bookmarks_title)
                                    Text(if (bookmarks.isNotEmpty()) "$label (${bookmarks.size})" else label)
                                },
                                leadingIcon = {
                                    Icon(
                                        painter = painterResource(AppIcons.Bookmarks),
                                        contentDescription = null
                                    )
                                },
                                onClick = {
                                    showOverflowMenu = false
                                    onSetBookmarksSheetVisible(true)
                                },
                                modifier = Modifier.testTag("browser_open_bookmarks_button")
                            )

                            DropdownMenuItem(
                                text = {
                                    Text(stringResource(R.string.browser_history_title))
                                },
                                leadingIcon = {
                                    Icon(
                                        painter = painterResource(AppIcons.History),
                                        contentDescription = null
                                    )
                                },
                                onClick = {
                                    showOverflowMenu = false
                                    onSetHistorySheetVisible(true)
                                },
                                modifier = Modifier.testTag("browser_open_history_button")
                            )

                            DropdownMenuItem(
                                text = {
                                    val base = stringResource(R.string.browser_menu_adblock)
                                    val suffix = when {
                                        !adBlockEnabled -> " · Off"
                                        blockedOnPageCount > 0 -> " · $blockedOnPageCount blocked"
                                        else -> " · On"
                                    }
                                    Text("$base$suffix")
                                },
                                leadingIcon = {
                                    Icon(
                                        painter = painterResource(AppIcons.Shield),
                                        contentDescription = null,
                                        tint = if (adBlockEnabled) {
                                            MaterialTheme.colorScheme.secondary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
                                        }
                                    )
                                },
                                onClick = {
                                    showOverflowMenu = false
                                    onSetAdBlockSheetVisible(true)
                                },
                                modifier = Modifier.testTag("browser_adblock_button")
                            )
                        }
                    }
                }
            }
        }
        }
        }
    }

    if (showStreamsSheet) {
        DetectedStreamsSheet(
            streams = detectedStreams,
            onDismiss = { onSetStreamsSheetVisible(false) },
            onCast = { stream ->
                val cookies = runCatching {
                    CookieManager.getInstance().getCookie(stream.url)
                }.getOrNull()
                onCastStream(stream, cookies)
            },
            onCopy = { stream ->
                copyToClipboard(context, stream.url)
            }
        )
    }

    if (showBookmarksSheet) {
        BrowserBookmarksSheet(
            bookmarks = bookmarks,
            currentUrl = activePageUrl,
            currentTitle = currentPageTitle,
            onSelectBookmark = { bookmark ->
                onSetBookmarksSheetVisible(false)
                navigateToUrl(bookmark.url)
            },
            onSaveBookmark = onSaveBookmark,
            onToggleCurrentBookmark = {
                onToggleBookmark(activePageUrl, currentPageTitle)
            },
            onRemoveBookmark = onRemoveBookmark,
            onDismiss = { onSetBookmarksSheetVisible(false) }
        )
    }

    val bookmarkEditor = pendingBookmarkEditor
    if (bookmarkEditor != null) {
        BookmarkEditorDialog(
            request = bookmarkEditor,
            onSave = { updatedTitle ->
                onSaveBookmark(bookmarkEditor.url, updatedTitle)
                pendingBookmarkEditor = null
            },
            onDismiss = { pendingBookmarkEditor = null }
        )
    }

    if (showHistorySheet) {
        BrowserHistorySheet(
            historyEntries = historyEntries,
            onSelectEntry = { entry ->
                onSetHistorySheetVisible(false)
                navigateToUrl(entry.url)
            },
            onRemoveEntry = onRemoveHistoryEntry,
            onClearAll = onClearHistory,
            onDismiss = { onSetHistorySheetVisible(false) }
        )
    }

    if (showAdBlockSheet) {
        BrowserAdBlockSheet(
            enabled = adBlockEnabled,
            stats = adBlockStats,
            blockedOnPage = blockedOnPageCount,
            onToggleEnabled = onToggleAdBlockEnabled,
            onRefreshFilters = onRefreshAdBlockFilters,
            onDismiss = { onSetAdBlockSheetVisible(false) }
        )
    }
}

data class BrowserPageError(
    val url: String,
    val errorCode: Int,
    val description: String,
    val isRedirectLoop: Boolean,
    val isConnectionClosed: Boolean = false
)

@SuppressLint("SetJavaScriptEnabled")
private fun createConfiguredWebView(
    context: Context,
    cookieManager: CookieManager,
    mainHandler: Handler,
    streamProber: NetworkStreamProber,
    autoRetriedHosts: MutableSet<String>,
    detectedVideoHosts: MutableSet<String>,
    onRememberVideoHost: (DetectedStream) -> Unit,
    getPageTitle: () -> String,
    getPageUrl: () -> String,
    isAdBlockEnabled: () -> Boolean,
    onAdBlocked: () -> Unit,
    onPopupBlocked: (String, String) -> Unit,
    onPageStarted: (String) -> Unit,
    onPageFinished: (String, String, WebView) -> Unit,
    onMainFrameError: (BrowserPageError) -> Unit,
    onProgressChanged: (Int) -> Unit,
    onTitleChanged: (String) -> Unit,
    onNavStateChanged: (Boolean, Boolean) -> Unit,
    onStreamDetected: (DetectedStream) -> Unit,
    onSegmentActivity: (String) -> Unit,
    onActiveVideoFrame: (frameUrl: String, durationSeconds: Int, width: Int, height: Int) -> Unit
): WebView {
    return WebView(context).apply {
        setBackgroundColor(android.graphics.Color.TRANSPARENT)
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(this, true)

        // Strip Android WebView tokens ("; wv" and "Version/x.x") so sites and anti-bot
        // gateways don't trap the browser in redirect loops.
        val cleanedUserAgent = sanitizeWebViewUserAgent(settings.userAgentString)
        settings.apply {
            userAgentString = cleanedUserAgent
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            cacheMode = WebSettings.LOAD_DEFAULT
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = true
            displayZoomControls = false
            allowFileAccess = false
            allowContentAccess = false
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = false
        }
        val defaultUserAgent = cleanedUserAgent

        addJavascriptInterface(
            object {
                @JavascriptInterface
                fun onMediaUrl(
                    url: String?,
                    mime: String?,
                    title: String?,
                    frameUrl: String?,
                    hint: String?,
                    poster: String?
                ) {
                    if (url.isNullOrBlank()) return
                    if (AdBlockEngine.isExplicitVideoAdUrl(url)) return
                    val referer = frameUrl?.takeIf { it.isNotBlank() }
                        ?: getPageUrl().takeIf { it.isNotBlank() }
                    val tokens = hint.orEmpty().split('|').map { it.trim() }.filter { it.isNotBlank() }
                    val isMaster = tokens.any { it.equals("MASTER", ignoreCase = true) }
                    val isPlaylist = isMaster || tokens.any { it.equals("PLAYLIST", ignoreCase = true) }
                    val isScript = tokens.any { it.equals("SCRIPT", ignoreCase = true) }
                    val isActive = tokens.any { it.equals("ACTIVE", ignoreCase = true) }
                    val durationSeconds = tokens
                        .firstOrNull { it.startsWith("DUR=", ignoreCase = true) }
                        ?.substringAfter('=')
                        ?.toIntOrNull()
                        ?.takeIf { it > 0 }
                    val effectiveTitle = title?.takeIf { it.isNotBlank() } ?: getPageTitle()
                    val cleanPoster = poster?.takeIf { it.startsWith("http", ignoreCase = true) }
                    val sourceLabel = when {
                        isPlaylist -> "Manifest"
                        isActive -> "Player"
                        isScript -> "Script"
                        else -> "DOM/XHR"
                    }

                    val detected = VideoStreamExtractor.inspect(
                        rawUrl = url,
                        mimeType = mime,
                        pageTitle = effectiveTitle,
                        referer = referer,
                        userAgent = defaultUserAgent,
                        frameUrl = frameUrl?.takeIf { it.isNotBlank() } ?: referer,
                        source = sourceLabel,
                        forcePlaylist = isPlaylist,
                        forceMasterPlaylist = isMaster,
                        verified = isPlaylist,
                        isActivePlayer = isActive,
                        durationSeconds = durationSeconds,
                        posterUrl = cleanPoster
                    )
                    if (detected != null) {
                        if (!detected.isJunk) {
                            if (detected.isSegment) {
                                mainHandler.post { onSegmentActivity(detected.url) }
                            } else {
                                onRememberVideoHost(detected)
                            }
                            mainHandler.post { onStreamDetected(detected) }
                        }
                    } else {
                        for (embedded in VideoStreamExtractor.extractEmbeddedStreamUrls(url)) {
                            if (AdBlockEngine.isExplicitVideoAdUrl(embedded)) continue
                            val sub = VideoStreamExtractor.inspect(
                                rawUrl = embedded,
                                pageTitle = effectiveTitle,
                                referer = referer,
                                userAgent = defaultUserAgent,
                                frameUrl = frameUrl?.takeIf { it.isNotBlank() } ?: referer,
                                source = "Embed",
                                posterUrl = cleanPoster
                            )
                            if (sub != null && !sub.isJunk) {
                                onRememberVideoHost(sub)
                                mainHandler.post { onStreamDetected(sub) }
                            }
                        }
                        streamProber.maybeProbe(
                            url = url,
                            headers = referer?.let { mapOf("Referer" to it, "User-Agent" to defaultUserAgent) },
                            pageUrl = getPageUrl(),
                            pageTitle = effectiveTitle,
                            defaultUserAgent = defaultUserAgent
                        )
                    }
                }

                @JavascriptInterface
                fun onActiveVideoFrame(
                    frameUrl: String?,
                    durationSec: Int,
                    width: Int,
                    height: Int
                ) {
                    val safeFrame = frameUrl?.takeIf { it.isNotBlank() } ?: return
                    if (AdBlockEngine.isExplicitVideoAdUrl(safeFrame)) return
                    mainHandler.post {
                        onActiveVideoFrame(safeFrame, durationSec.coerceAtLeast(0), width.coerceAtLeast(0), height.coerceAtLeast(0))
                    }
                }
            },
            "CastBeamSniffer"
        )

        // Inject unsandbox + stream sniffer at document_start in EVERY frame
        // (top frame, cross-origin embeds, and nested player iframes) before HTML parses.
        runCatching {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                WebViewCompat.addDocumentStartJavaScript(
                    this,
                    VideoStreamExtractor.UNSANDBOX_FAST_JAVASCRIPT,
                    setOf("*")
                )
                WebViewCompat.addDocumentStartJavaScript(
                    this,
                    VideoStreamExtractor.SNIFFER_JAVASCRIPT,
                    setOf("*")
                )
            }
        }

        webChromeClient = object : WebChromeClient() {
            private var injectedAtProgressUrl: String? = null
            private var lastUnsandboxBucketUrl: String? = null
            private var lastUnsandboxBucket = -1

            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                onProgressChanged(newProgress)
                if (view != null && newProgress in 10..95) {
                    val url = view.url.orEmpty()
                    if (url.startsWith("http")) {
                        val bucket = newProgress / 20
                        if (url != lastUnsandboxBucketUrl || bucket != lastUnsandboxBucket) {
                            lastUnsandboxBucketUrl = url
                            lastUnsandboxBucket = bucket
                            view.evaluateJavascript(VideoStreamExtractor.UNSANDBOX_FAST_JAVASCRIPT, null)
                        }
                        if (newProgress >= 20 && url != injectedAtProgressUrl) {
                            injectedAtProgressUrl = url
                            view.evaluateJavascript(VideoStreamExtractor.SNIFFER_JAVASCRIPT, null)
                        }
                    }
                }
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                onTitleChanged(title.orEmpty())
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: android.os.Message?
            ): Boolean {
                if (view == null) return false
                if (!isUserGesture) {
                    if (isAdBlockEnabled()) {
                        mainHandler.post { onAdBlocked() }
                    }
                    return false
                }

                val pageUrlAtClick = getPageUrl()

                fun navigateIfAllowed(targetUrl: String?) {
                    val cleaned = targetUrl?.trim().orEmpty()
                    if (!cleaned.startsWith("http://", ignoreCase = true) &&
                        !cleaned.startsWith("https://", ignoreCase = true)
                    ) {
                        return
                    }
                    val isVideoTarget = VideoStreamExtractor.inspect(cleaned)
                        ?.let { !it.isJunk } == true
                    val blockedByAdBlock = isAdBlockEnabled() && !isVideoTarget &&
                        AdBlockEngine.isPopupOrAdUrl(cleaned, pageUrlAtClick)
                    if (blockedByAdBlock) {
                        mainHandler.post {
                            onAdBlocked()
                            onPopupBlocked(cleaned, pageUrlAtClick)
                        }
                    } else {
                        mainHandler.post {
                            if (pageUrlAtClick.startsWith("http://", ignoreCase = true) ||
                                pageUrlAtClick.startsWith("https://", ignoreCase = true)
                            ) {
                                view.loadUrl(cleaned, mapOf("Referer" to pageUrlAtClick))
                            } else {
                                view.loadUrl(cleaned)
                            }
                        }
                    }
                }

                // Resolve target="_blank", <a target="_blank"><img></a>, and window.open(...) links
                // through a short-lived transport WebView so we always capture the REAL link URL
                // instead of the thumbnail image src from hitTestResult.extra.
                val transport = resultMsg?.obj as? WebView.WebViewTransport
                if (transport != null) {
                    val tempWebView = WebView(view.context)
                    var handled = false

                    fun cleanupTemp() {
                        mainHandler.post {
                            runCatching {
                                tempWebView.stopLoading()
                                tempWebView.destroy()
                            }
                        }
                    }

                    fun handleTargetUrl(targetUrl: String?) {
                        if (handled) return
                        val cleaned = targetUrl?.trim().orEmpty()
                        // Ignore blank / about:blank placeholder navigations so JS redirects
                        // (e.g. const w = window.open(""); w.location.href = url) can complete.
                        if (cleaned.isEmpty() || cleaned.equals("about:blank", ignoreCase = true)) {
                            return
                        }
                        if (!cleaned.startsWith("http://", ignoreCase = true) &&
                            !cleaned.startsWith("https://", ignoreCase = true)
                        ) {
                            return
                        }
                        handled = true
                        navigateIfAllowed(cleaned)
                        cleanupTemp()
                    }

                    tempWebView.settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        userAgentString = view.settings.userAgentString
                    }
                    tempWebView.webChromeClient = object : WebChromeClient() {
                        override fun onCreateWindow(
                            v: WebView?,
                            d: Boolean,
                            g: Boolean,
                            msg: android.os.Message?
                        ): Boolean = false
                    }
                    tempWebView.webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(
                            v: WebView?,
                            request: WebResourceRequest?
                        ): Boolean {
                            val nextUrl = request?.url?.toString()?.trim().orEmpty()
                            if (nextUrl.isEmpty() || nextUrl.equals("about:blank", ignoreCase = true)) {
                                return false
                            }
                            if (nextUrl.startsWith("http://", ignoreCase = true) ||
                                nextUrl.startsWith("https://", ignoreCase = true)
                            ) {
                                handleTargetUrl(nextUrl)
                                return true
                            }
                            return true
                        }

                        override fun onPageStarted(
                            v: WebView?,
                            url: String?,
                            favicon: Bitmap?
                        ) {
                            handleTargetUrl(url)
                        }
                    }
                    // Safety net so an empty/aborted window.open() never leaks a WebView.
                    mainHandler.postDelayed({
                        if (!handled) {
                            handled = true
                            cleanupTemp()
                        }
                    }, 8_000L)

                    transport.webView = tempWebView
                    resultMsg.sendToTarget()
                    return true
                }

                // Fallback when no WebViewTransport was supplied: resolve the actual <a href>
                // for both text and image links via requestFocusNodeHref.
                val hrefMsg = mainHandler.obtainMessage()
                hrefMsg.target = android.os.Handler(mainHandler.looper) { msg ->
                    val hrefUrl = msg.data?.getString("url")
                    navigateIfAllowed(hrefUrl)
                    true
                }
                view.requestFocusNodeHref(hrefMsg)
                return false
            }
        }

        webViewClient = object : WebViewClient() {
            private var failedUrlForCurrentLoad: String? = null

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val url = request?.url ?: return false
                val scheme = url.scheme?.lowercase(Locale.US).orEmpty()
                if (scheme != "http" && scheme != "https") return true

                val urlString = url.toString()
                if (VideoStreamExtractor.inspect(urlString)?.let { !it.isJunk } == true) {
                    return false
                }

                val navReferer = request.requestHeaders?.entries
                    ?.firstOrNull { it.key.equals("Referer", ignoreCase = true) }
                    ?.value
                    ?.takeIf { it.isNotBlank() }
                    ?: getPageUrl()
                if (isAdBlockEnabled() && AdBlockEngine.shouldBlockNavigation(
                        targetUrl = urlString,
                        currentPageUrl = navReferer,
                        hasUserGesture = request.hasGesture(),
                        isForMainFrame = request.isForMainFrame
                    )
                ) {
                    mainHandler.post { onAdBlocked() }
                    return true
                }
                return false
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                view?.setBackgroundColor(android.graphics.Color.TRANSPARENT)
                failedUrlForCurrentLoad = null
                if (!url.isNullOrBlank()) {
                    onPageStarted(url)
                    if (url.startsWith("http")) {
                        view?.evaluateJavascript(VideoStreamExtractor.UNSANDBOX_FAST_JAVASCRIPT, null)
                        view?.evaluateJavascript(VideoStreamExtractor.SNIFFER_JAVASCRIPT, null)
                    }
                }
                if (view != null) {
                    onNavStateChanged(view.canGoBack(), view.canGoForward())
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                cookieManager.flush()
                if (view != null) {
                    if (!url.isNullOrBlank() && failedUrlForCurrentLoad != url) {
                        extractHost(url)?.let { autoRetriedHosts.remove(it) }
                        if (isAdBlockEnabled()) {
                            view.evaluateJavascript(AdBlockEngine.buildCosmeticAndShieldScript(url), null)
                        }
                        view.evaluateJavascript(VideoStreamExtractor.SNIFFER_JAVASCRIPT, null)
                    }
                    onPageFinished(url.orEmpty(), view.title.orEmpty(), view)
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame != true || error == null) return
                val failingUrl = request.url?.toString().orEmpty()
                val description = error.description?.toString().orEmpty()
                val isRedirectLoop = error.errorCode == ERROR_REDIRECT_LOOP ||
                    description.contains("ERR_TOO_MANY_REDIRECTS", ignoreCase = true)
                failedUrlForCurrentLoad = failingUrl

                if (isRedirectLoop && view != null && failingUrl.isNotBlank()) {
                    val hostKey = extractHost(failingUrl)
                    if (hostKey != null && autoRetriedHosts.add(hostKey)) {
                        // Automatically clear stale cookies & cached redirects for this host once and retry
                        expireCookiesForUrl(cookieManager, failingUrl)
                        view.clearCache(false)
                        mainHandler.post { view.loadUrl(failingUrl) }
                        return
                    }
                }

                val isConnectionClosed = error.errorCode == ERROR_CONNECT ||
                    description.contains("ERR_CONNECTION_CLOSED", ignoreCase = true) ||
                    description.contains("ERR_CONNECTION_RESET", ignoreCase = true)
                onMainFrameError(
                    BrowserPageError(
                        url = failingUrl,
                        errorCode = error.errorCode,
                        description = description,
                        isRedirectLoop = isRedirectLoop,
                        isConnectionClosed = isConnectionClosed
                    )
                )
            }

            override fun onLoadResource(view: WebView?, url: String?) {
                super.onLoadResource(view, url)
                if (url.isNullOrBlank()) return
                val referer = getPageUrl().takeIf { it.isNotBlank() }
                val title = getPageTitle()
                val detected = if (AdBlockEngine.isExplicitVideoAdUrl(url)) null else VideoStreamExtractor.inspect(
                    rawUrl = url,
                    pageTitle = title,
                    referer = referer,
                    userAgent = defaultUserAgent,
                    frameUrl = referer,
                    source = "Resource"
                )
                if (detected != null) {
                    if (!detected.isJunk) {
                        if (detected.isSegment) {
                            mainHandler.post { onSegmentActivity(detected.url) }
                        } else {
                            onRememberVideoHost(detected)
                        }
                        mainHandler.post { onStreamDetected(detected) }
                        if (detected.isPlaylist || !detected.isSegment) {
                            streamProber.maybeProbe(
                                url = url,
                                headers = referer?.let { mapOf("Referer" to it, "User-Agent" to defaultUserAgent) },
                                pageUrl = referer,
                                pageTitle = title,
                                defaultUserAgent = defaultUserAgent
                            )
                        }
                    }
                } else {
                    val reqHost = extractHost(url)
                    val isKnownVideoHost = reqHost != null && reqHost in detectedVideoHosts &&
                        !AdBlockEngine.isExplicitVideoAdUrl(url)
                    if (!isKnownVideoHost && isAdBlockEnabled() && AdBlockEngine.shouldBlock(url, referer)) {
                        return
                    }
                    val normalizedUrl = url.trimEnd('/')
                    val isMainFrameDoc = (referer != null && normalizedUrl.equals(referer.trimEnd('/'), ignoreCase = true)) ||
                        (view?.url != null && normalizedUrl.equals(view.url?.trimEnd('/'), ignoreCase = true))
                    if (!isMainFrameDoc) {
                        streamProber.maybeProbe(
                            url = url,
                            headers = referer?.let { mapOf("Referer" to it, "User-Agent" to defaultUserAgent) },
                            pageUrl = referer,
                            pageTitle = title,
                            defaultUserAgent = defaultUserAgent
                        )
                    }
                }
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val reqUrl = request?.url?.toString()
                if (!reqUrl.isNullOrBlank()) {
                    val headers = request.requestHeaders
                    val accept = headers?.entries
                        ?.firstOrNull { it.key.equals("Accept", ignoreCase = true) }
                        ?.value
                    val referer = headers?.entries
                        ?.firstOrNull { it.key.equals("Referer", ignoreCase = true) }
                        ?.value
                        ?: getPageUrl().takeIf { it.isNotBlank() }
                    val origin = headers?.entries
                        ?.firstOrNull { it.key.equals("Origin", ignoreCase = true) }
                        ?.value
                    val userAgent = headers?.entries
                        ?.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
                        ?.value
                        ?: defaultUserAgent
                    val mimeHint = accept
                        ?.split(',')
                        ?.firstOrNull {
                            it.trim().startsWith("video/", ignoreCase = true) ||
                                it.contains("mpegurl", ignoreCase = true) ||
                                it.contains("dash+xml", ignoreCase = true) ||
                                it.contains("ms-sstr", ignoreCase = true)
                        }
                        ?.trim()
                    val title = getPageTitle()
                    val detected = if (AdBlockEngine.isExplicitVideoAdUrl(reqUrl)) null else VideoStreamExtractor.inspect(
                        rawUrl = reqUrl,
                        mimeType = mimeHint,
                        pageTitle = title,
                        referer = referer,
                        origin = origin,
                        userAgent = userAgent,
                        frameUrl = referer,
                        source = "Network"
                    )
                    if (detected != null) {
                        if (!detected.isJunk) {
                            if (detected.isSegment) {
                                mainHandler.post { onSegmentActivity(detected.url) }
                            } else {
                                onRememberVideoHost(detected)
                                cookieManager.flush()
                            }
                            mainHandler.post { onStreamDetected(detected) }
                            if (detected.isPlaylist || !detected.isSegment) {
                                streamProber.maybeProbe(
                                    url = reqUrl,
                                    headers = headers,
                                    pageUrl = getPageUrl(),
                                    pageTitle = title,
                                    defaultUserAgent = defaultUserAgent
                                )
                            }
                            // Never block valid detected video streams, manifests, or segments
                            return super.shouldInterceptRequest(view, request)
                        }
                    }

                    var hasEmbeddedStream = false
                    for (embedded in VideoStreamExtractor.extractEmbeddedStreamUrls(reqUrl)) {
                        if (AdBlockEngine.isExplicitVideoAdUrl(embedded)) continue
                        val sub = VideoStreamExtractor.inspect(
                            rawUrl = embedded,
                            pageTitle = title,
                            referer = referer,
                            origin = origin,
                            userAgent = userAgent,
                            frameUrl = referer,
                            source = "Embed"
                        )
                        if (sub != null && !sub.isJunk) {
                            hasEmbeddedStream = true
                            onRememberVideoHost(sub)
                            mainHandler.post { onStreamDetected(sub) }
                        }
                    }

                    val reqHost = extractHost(reqUrl)
                    val isKnownVideoHost = reqHost != null && reqHost in detectedVideoHosts &&
                        !AdBlockEngine.isExplicitVideoAdUrl(reqUrl)

                    if (isAdBlockEnabled() && !request.isForMainFrame && !hasEmbeddedStream && !isKnownVideoHost) {
                        val resourceType = AdBlockEngine.inferResourceType(
                            url = reqUrl,
                            acceptHeader = accept,
                            isMainFrame = false
                        )
                        val contextUrl = referer?.takeIf { it.isNotBlank() } ?: getPageUrl()
                        if (AdBlockEngine.shouldBlock(reqUrl, contextUrl, resourceType)) {
                            mainHandler.post { onAdBlocked() }
                            return AdBlockEngine.emptyBlockedResponse(reqUrl, resourceType)
                        }
                    }

                    if (detected == null && !request.isForMainFrame) {
                        // Probe only subresource requests so we never double-fetch a main-frame
                        // navigation URL or consume a single-use redirect/challenge token.
                        streamProber.maybeProbe(
                            url = reqUrl,
                            headers = headers,
                            pageUrl = getPageUrl(),
                            pageTitle = title,
                            defaultUserAgent = defaultUserAgent
                        )
                    }
                }
                return super.shouldInterceptRequest(view, request)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BrowserEmptyState(
    bookmarks: List<BrowserBookmark>,
    historyEntries: List<BrowserHistoryEntry>,
    onSelectBookmark: (BrowserBookmark) -> Unit,
    onSelectHistoryEntry: (BrowserHistoryEntry) -> Unit,
    onQuickSearch: (String) -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier.widthIn(max = 440.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                modifier = Modifier.size(72.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        painter = painterResource(AppIcons.Explore),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(36.dp)
                    )
                }
            }
            Text(
                text = stringResource(R.string.browser_empty_title),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onBackground,
                textAlign = TextAlign.Center
            )
            Text(
                text = stringResource(R.string.browser_empty_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)
            ) {
                SUPPORTED_FORMAT_CHIPS.take(6).forEach { fmt ->
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh
                    ) {
                        Text(
                            text = fmt,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)
            ) {
                SUPPORTED_FORMAT_CHIPS.drop(6).forEach { fmt ->
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh
                    ) {
                        Text(
                            text = fmt,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
            }

            if (bookmarks.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = stringResource(R.string.browser_empty_bookmarks_label),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        bookmarks.take(8).forEach { bookmark ->
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                contentColor = MaterialTheme.colorScheme.onSurface,
                                border = BorderStroke(
                                    1.dp,
                                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                                ),
                                modifier = Modifier
                                    .clickable { onSelectBookmark(bookmark) }
                                    .testTag("browser_empty_bookmark_chip")
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 13.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Icon(
                                        painter = painterResource(AppIcons.Bookmark),
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Text(
                                        text = bookmark.displayTitle,
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.widthIn(max = 180.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (historyEntries.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 2.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = stringResource(R.string.browser_empty_history_label),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        historyEntries.take(6).forEach { entry ->
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                contentColor = MaterialTheme.colorScheme.onSurface,
                                border = BorderStroke(
                                    1.dp,
                                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                                ),
                                modifier = Modifier
                                    .clickable { onSelectHistoryEntry(entry) }
                                    .testTag("browser_empty_history_chip")
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 13.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Icon(
                                        painter = painterResource(AppIcons.History),
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.secondary,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Text(
                                        text = entry.displayTitle,
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.widthIn(max = 180.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            OutlinedButton(
                onClick = { onQuickSearch("https://www.google.com") },
                modifier = Modifier
                    .padding(top = 8.dp)
                    .testTag("browser_open_search_button")
            ) {
                Icon(
                    painter = painterResource(AppIcons.Search),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("Open Google")
            }
        }
    }
}


private fun normalizeBrowserInput(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isBlank()) return ""
    if (trimmed.startsWith("http://", ignoreCase = true) ||
        trimmed.startsWith("https://", ignoreCase = true)
    ) {
        return trimmed
    }
    val looksLikeDomain = !trimmed.contains(' ') && trimmed.contains('.')
    return if (looksLikeDomain) {
        "https://$trimmed"
    } else {
        val encoded = URLEncoder.encode(trimmed, "UTF-8")
        "https://www.google.com/search?q=$encoded"
    }
}

private fun sanitizeWebViewUserAgent(rawUa: String): String {
    return rawUa
        .replace("; wv", "", ignoreCase = true)
        .replace(Regex("""\bVersion/\d+(?:\.\d+)*\s+"""), "")
        .replace(Regex("""\s{2,}"""), " ")
        .trim()
}

private fun extractHost(url: String): String? {
    return runCatching {
        Uri.parse(url).host?.lowercase(Locale.US)?.takeIf { it.isNotBlank() }
    }.getOrNull()
}

private fun expireCookiesForUrl(cookieManager: CookieManager, url: String) {
    val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return
    val scheme = uri.scheme?.lowercase(Locale.US)?.takeIf { it == "http" || it == "https" } ?: "https"
    val host = uri.host?.lowercase(Locale.US)?.takeIf { it.isNotBlank() } ?: return
    val cookieHeader = runCatching { cookieManager.getCookie(url) }.getOrNull().orEmpty()
    val names = cookieHeader.split(';')
        .mapNotNull { part -> part.substringBefore('=').trim().takeIf { it.isNotEmpty() } }
        .distinct()
    val domains = buildList {
        add(host)
        add(".$host")
        val parts = host.split('.')
        if (parts.size >= 2) {
            val root = parts.takeLast(2).joinToString(".")
            add(root)
            add(".$root")
        }
    }.distinct()
    val targets = listOf("$scheme://$host/", "https://$host/", "http://$host/").distinct()
    for (name in names) {
        for (target in targets) {
            cookieManager.setCookie(target, "$name=; Max-Age=0; path=/")
            for (domain in domains) {
                cookieManager.setCookie(target, "$name=; Max-Age=0; path=/; Domain=$domain")
            }
        }
    }
    cookieManager.flush()
}

@Composable
private fun BrowserErrorOverlay(
    error: BrowserPageError,
    onRetry: () -> Unit,
    onClearAllCookiesAndRetry: () -> Unit,
    onOpenExternal: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background.copy(alpha = 0.72f))
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            contentColor = MaterialTheme.colorScheme.onSurface,
            border = BorderStroke(
                1.dp,
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
            ),
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 420.dp)
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.size(56.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            painter = painterResource(AppIcons.Language),
                            contentDescription = null,
                            modifier = Modifier.size(28.dp)
                        )
                    }
                }
                Text(
                    text = stringResource(
                        when {
                            error.isRedirectLoop -> R.string.browser_error_redirect_title
                            error.isConnectionClosed -> R.string.browser_error_connection_title
                            else -> R.string.browser_error_generic_title
                        }
                    ),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = when {
                        error.isRedirectLoop -> stringResource(R.string.browser_error_redirect_body)
                        error.isConnectionClosed -> stringResource(R.string.browser_error_connection_body)
                        else -> error.description.ifBlank { error.url }
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
                if (error.url.isNotBlank()) {
                    Text(
                        text = error.url,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center
                    )
                }

                Spacer(modifier = Modifier.height(4.dp))

                Button(
                    onClick = onRetry,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("browser_error_retry_button")
                ) {
                    Icon(
                        painter = painterResource(AppIcons.Refresh),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.browser_action_retry))
                }

                if (error.isRedirectLoop) {
                    OutlinedButton(
                        onClick = onClearAllCookiesAndRetry,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("browser_error_clear_cookies_button")
                    ) {
                        Icon(
                            painter = painterResource(AppIcons.DeleteSweep),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.browser_action_clear_cookies_retry))
                    }
                }

                TextButton(
                    onClick = onOpenExternal,
                    modifier = Modifier.testTag("browser_error_open_external_button")
                ) {
                    Icon(
                        painter = painterResource(AppIcons.OpenInNew),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.browser_action_open_external))
                }
            }
        }
    }
}

private fun copyToClipboard(context: Context, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText("CastBeam Stream URL", text))
}
