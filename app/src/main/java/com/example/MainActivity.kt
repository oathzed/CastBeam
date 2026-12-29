package com.example

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Badge
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.shape.RoundedCornerShape
import kotlinx.coroutines.launch
import androidx.core.content.ContextCompat
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ui.CastBeamViewModel
import com.example.ui.MainTab
import com.example.ui.components.AmbientMeshBackdrop
import com.example.ui.components.CastBeamGlassStyle
import com.example.ui.components.DevicePickerSheet
import com.example.ui.components.LiquidGlassBottomBar
import com.example.ui.components.LiquidGlassSurface
import com.example.ui.components.MorphingPlayerContainer
import com.example.ui.components.StremioAddonsSheet
import com.example.ui.components.StremioStreamsSheet
import com.example.ui.screens.BrowserScreen
import com.example.ui.screens.BrowserTabWebViewStore
import com.example.ui.screens.CastHomeScreen
import com.example.ui.screens.EngineScreen
import com.example.ui.screens.LibraryScreen
import com.example.ui.theme.CastBeamTheme
import com.example.ui.theme.LocalIsDarkTheme
import com.example.vlc.PlaybackPhase
import com.example.vlc.VlcCastEngine
import androidx.compose.ui.res.painterResource
import com.example.ui.theme.AppIcons

private enum class PlayerDragSource { NONE, MINI, FULL }

class MainActivity : ComponentActivity() {

    private val viewModel: CastBeamViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleIncomingIntent(intent)

        setContent {
            val themeMode by viewModel.themeMode.collectAsStateWithLifecycle()
            CastBeamTheme(themeMode = themeMode) {
                CastBeamApp(viewModel = viewModel)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        viewModel.setAppInForeground(true)
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshNetworkAndPermissionState(restartIfNeeded = false)
    }

    override fun onStop() {
        super.onStop()
        viewModel.setAppInForeground(false)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val shared = intent.getStringExtra(Intent.EXTRA_TEXT)
                if (!shared.isNullOrBlank()) {
                    viewModel.handleIncomingTextOrUrl(shared)
                }
            }

            Intent.ACTION_VIEW -> {
                val url = intent.dataString
                if (!url.isNullOrBlank()) {
                    viewModel.handleIncomingTextOrUrl(url)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CastBeamApp(viewModel: CastBeamViewModel) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val engine by viewModel.engineSnapshot.collectAsStateWithLifecycle()
    val settings by viewModel.engineSettings.collectAsStateWithLifecycle()
    val themeMode by viewModel.themeMode.collectAsStateWithLifecycle()
    val allEntries by viewModel.allLibraryEntries.collectAsStateWithLifecycle()
    val recentEntries by viewModel.recentEntries.collectAsStateWithLifecycle()
    val stremioAddons by viewModel.stremioAddons.collectAsStateWithLifecycle()
    val browserBookmarks by viewModel.browserBookmarks.collectAsStateWithLifecycle()
    val browserHistory by viewModel.browserHistory.collectAsStateWithLifecycle()
    val adBlockEnabled by viewModel.adBlockEnabled.collectAsStateWithLifecycle()
    val savedKodiDevices by viewModel.savedKodiDevices.collectAsStateWithLifecycle()
    val githubUpdateRepo by viewModel.githubUpdateRepo.collectAsStateWithLifecycle()
    val updateCheckResult by viewModel.updateCheckResult.collectAsStateWithLifecycle()
    val updateDownloadState by viewModel.updateDownloadState.collectAsStateWithLifecycle()
    val adBlockStats by viewModel.adBlockStats.collectAsStateWithLifecycle()

    val savedUrls = remember(allEntries) {
        allEntries.filter { it.isSaved }.map { it.url }.toSet()
    }

    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val localNetworkPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        viewModel.onLocalNetworkPermissionResult(granted)
    }

    val requestLocalNetworkPermission = remember(localNetworkPermissionLauncher, engine.localNetworkPermissionRequired) {
        {
            if (engine.localNetworkPermissionRequired) {
                localNetworkPermissionLauncher.launch(VlcCastEngine.LOCAL_NETWORK_PERMISSION)
            } else {
                viewModel.rescanDevices()
            }
        }
    }

    val openAppSettings = remember(context) {
        {
            val intent = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", context.packageName, null)
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    LaunchedEffect(engine.localNetworkPermissionRequired) {
        if (engine.localNetworkPermissionRequired && !engine.localNetworkPermissionGranted) {
            localNetworkPermissionLauncher.launch(VlcCastEngine.LOCAL_NETWORK_PERMISSION)
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { /* Foreground mediaPlayback casting continues even if notifications are denied */ }

    val hasActiveMedia = !engine.currentUrl.isNullOrBlank() &&
        engine.phase != PlaybackPhase.IDLE &&
        engine.phase != PlaybackPhase.STOPPED

    LaunchedEffect(hasActiveMedia) {
        if (hasActiveMedia && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    val isDark = LocalIsDarkTheme.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val navBarInsetBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val imeBottomDp = with(density) { WindowInsets.ime.getBottom(density).toDp() }
    val backdropLayer = rememberGraphicsLayer()
    var rootOriginInWindow by remember { mutableStateOf(Offset.Zero) }
    val hasActiveBrowserWebView =
        uiState.activeTab == MainTab.BROWSER &&
            uiState.browserUrl.isNotBlank() &&
            !uiState.showBrowserTabsSheet
    val blurAllowed = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !hasActiveBrowserWebView

    // Shared 0f (mini player) <-> 1f (expanded player) progress for silky finger-tracked morphing
    val expandProgress = remember { Animatable(if (uiState.showFullPlayer) 1f else 0f) }
    val miniEnterProgress = remember { Animatable(if (hasActiveMedia) 1f else 0f) }
    var activeDragSource by remember { mutableStateOf(PlayerDragSource.NONE) }
    val isPlayerDragging = activeDragSource != PlayerDragSource.NONE
    var miniMeasuredHeightPx by remember { mutableFloatStateOf(with(density) { 72.dp.toPx() }) }
    var miniAnchorPosInRoot by remember { mutableStateOf<Offset?>(null) }
    var miniAnchorSlotWidthPx by remember { mutableFloatStateOf(0f) }
    var browserTotalBarHeightDp by remember { mutableStateOf(60.dp) }
    var browserAddressBarHeightDp by remember { mutableStateOf(60.dp) }
    val browserTabWebViewStore = remember { BrowserTabWebViewStore() }
    DisposableEffect(Unit) {
        onDispose { browserTabWebViewStore.destroyAll() }
    }

    LaunchedEffect(hasActiveMedia) {
        if (hasActiveMedia) {
            miniEnterProgress.animateTo(
                targetValue = 1f,
                animationSpec = spring(dampingRatio = 0.84f, stiffness = 360f)
            )
        } else {
            miniAnchorPosInRoot = null
            miniEnterProgress.snapTo(0f)
        }
    }

    LaunchedEffect(uiState.showFullPlayer, hasActiveMedia) {
        if (!hasActiveMedia) {
            activeDragSource = PlayerDragSource.NONE
            expandProgress.snapTo(0f)
        } else {
            val target = if (uiState.showFullPlayer) 1f else 0f
            if (!isPlayerDragging && expandProgress.targetValue != target) {
                expandProgress.animateTo(
                    targetValue = target,
                    animationSpec = spring(
                        dampingRatio = Spring.DampingRatioNoBouncy,
                        stiffness = 360f
                    )
                )
            }
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .onGloballyPositioned { coords ->
                rootOriginInWindow = coords.positionInRoot()
            }
    ) {
        val useRail = maxWidth >= 600.dp
        val rootWidthPx = with(density) { maxWidth.toPx() }.coerceAtLeast(1f)
        val screenHeightPx = with(density) { maxHeight.toPx() }.coerceAtLeast(1f)
        val horizontalPadPx = with(density) { 16.dp.toPx() }
        val miniSlotHeightDp = with(density) { miniMeasuredHeightPx.toDp() }

        val onMiniDragStart: () -> Unit = { activeDragSource = PlayerDragSource.MINI }
        val onFullDragStart: () -> Unit = { activeDragSource = PlayerDragSource.FULL }
        val onPlayerVerticalDrag: (Float) -> Unit = { dyPx ->
            scope.launch {
                val next = (expandProgress.value - dyPx / screenHeightPx).coerceIn(0f, 1f)
                expandProgress.snapTo(next)
            }
        }
        val onMiniPlayerDragEnd: (Float) -> Unit = { velocityY ->
            activeDragSource = PlayerDragSource.NONE
            val shouldOpen = expandProgress.value > 0.16f || velocityY < -480f
            val target = if (shouldOpen) 1f else 0f
            val normalizedVelocity = (-velocityY / screenHeightPx).coerceIn(-6f, 6f)
            scope.launch {
                if (shouldOpen) {
                    viewModel.setFullPlayerVisible(true)
                }
                expandProgress.animateTo(
                    targetValue = target,
                    initialVelocity = normalizedVelocity,
                    animationSpec = spring(
                        dampingRatio = Spring.DampingRatioNoBouncy,
                        stiffness = 360f
                    )
                )
                if (!shouldOpen) {
                    viewModel.setFullPlayerVisible(false)
                }
            }
        }
        val onFullPlayerDragEnd: (Float) -> Unit = { velocityY ->
            activeDragSource = PlayerDragSource.NONE
            val shouldClose = expandProgress.value < 0.80f || velocityY > 520f
            val target = if (shouldClose) 0f else 1f
            val normalizedVelocity = (-velocityY / screenHeightPx).coerceIn(-6f, 6f)
            scope.launch {
                expandProgress.animateTo(
                    targetValue = target,
                    initialVelocity = normalizedVelocity,
                    animationSpec = spring(
                        dampingRatio = Spring.DampingRatioNoBouncy,
                        stiffness = 360f
                    )
                )
                if (shouldClose) {
                    viewModel.setFullPlayerVisible(false)
                }
            }
        }
        val collapsePlayerSmoothly: () -> Unit = {
            activeDragSource = PlayerDragSource.NONE
            scope.launch {
                expandProgress.animateTo(
                    targetValue = 0f,
                    animationSpec = spring(
                        dampingRatio = Spring.DampingRatioNoBouncy,
                        stiffness = 360f
                    )
                )
                viewModel.setFullPlayerVisible(false)
            }
        }

        val floatingBottomClearance = if (useRail) {
            navBarInsetBottom + if (hasActiveMedia) miniSlotHeightDp + 14.dp else 16.dp
        } else {
            navBarInsetBottom + 92.dp + if (hasActiveMedia) miniSlotHeightDp + 2.dp else 0.dp
        }
        val hideBottomChromeForBrowserIme =
            uiState.activeTab == MainTab.BROWSER && imeBottomDp > floatingBottomClearance

        Box(modifier = Modifier.fillMaxSize()) {
            // Recorded layer: ambient mesh + screen content scrolls UNDER the liquid-glass dock
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .then(
                        if (blurAllowed) {
                            Modifier.drawWithContent {
                                backdropLayer.record {
                                    this@drawWithContent.drawContent()
                                }
                                drawLayer(backdropLayer)
                            }
                        } else {
                            Modifier
                        }
                    )
            ) {
                AmbientMeshBackdrop()

                Row(modifier = Modifier.fillMaxSize()) {
                    if (useRail) {
                        NavigationRail(
                            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f),
                            modifier = Modifier.fillMaxHeight()
                        ) {
                            Spacer(modifier = Modifier.weight(0.15f))
                            MainTab.entries.forEach { tab ->
                                val selected = uiState.activeTab == tab
                                NavigationRailItem(
                                    selected = selected,
                                    onClick = { viewModel.selectTab(tab) },
                                    icon = { TabIcon(tab = tab, selected = selected) },
                                    label = { Text(tabLabel(tab)) },
                                    modifier = Modifier.testTag("rail_tab_${tab.name.lowercase()}")
                                )
                            }
                            Spacer(modifier = Modifier.weight(1f))
                        }
                    }

                    val contentPadding = PaddingValues(bottom = floatingBottomClearance)

                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                    ) {
                        // Sleek floating top bar space (cast button floats outside backdropLayer for real frosted blur)
                        GlassTopAppBar()

                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .clipToBounds()
                        ) {
                            when (uiState.activeTab) {
                                MainTab.CAST -> CastHomeScreen(
                                    uiState = uiState,
                                    engine = engine,
                                    settings = settings,
                                    savedUrls = savedUrls,
                                    stremioAddons = stremioAddons,
                                    onUrlChange = viewModel::onUrlInputChanged,
                                    onClearUrl = viewModel::clearUrlInput,
                                    onCastPrimary = viewModel::onCastPrimaryClicked,
                                    onOpenDevicePicker = { viewModel.openDevicePicker(forCasting = false) },
                                    onToggleSaveProbe = viewModel::toggleBookmarkForCurrentProbe,
                                    onStremioQueryChange = viewModel::onStremioSearchQueryChanged,
                                    onClearStremioSearch = viewModel::clearStremioSearch,
                                    onSubmitStremioSearch = viewModel::runStremioSearch,
                                    onOpenStremioAddons = { viewModel.setStremioAddonsSheetVisible(true) },
                                    onSelectStremioResult = viewModel::openStremioItem,
                                    bottomPadding = contentPadding
                                )

                                MainTab.BROWSER -> BrowserScreen(
                                    currentUrl = uiState.browserUrl,
                                    detectedStreams = uiState.browserStreams,
                                    showStreamsSheet = uiState.showBrowserStreamsSheet,
                                    tabs = uiState.browserTabs,
                                    activeTabId = uiState.activeBrowserTabId,
                                    streamsByTab = uiState.browserStreamsByTab,
                                    showTabsSwitcher = uiState.showBrowserTabsSheet,
                                    bookmarks = browserBookmarks,
                                    showBookmarksSheet = uiState.showBrowserBookmarksSheet,
                                    historyEntries = browserHistory,
                                    showHistorySheet = uiState.showBrowserHistorySheet,
                                    adBlockEnabled = adBlockEnabled,
                                    adBlockStats = adBlockStats,
                                    showAdBlockSheet = uiState.showBrowserAdBlockSheet,
                                    onUrlCommitted = viewModel::onBrowserUrlCommitted,
                                    onTitleChanged = viewModel::onBrowserTitleChanged,
                                    onStreamDetected = viewModel::onBrowserStreamDetected,
                                    onSegmentActivity = viewModel::onBrowserSegmentActivity,
                                    onActiveVideoFrame = viewModel::onBrowserActiveVideoFrame,
                                    onClearStreams = viewModel::clearBrowserStreams,
                                    onSetTabsSwitcherVisible = viewModel::setBrowserTabsSheetVisible,
                                    onCreateNewTab = { viewModel.createNewBrowserTab() },
                                    onSelectTab = viewModel::selectBrowserTab,
                                    onCloseTab = viewModel::closeBrowserTab,
                                    onCloseAllTabs = viewModel::closeAllBrowserTabs,
                                    onSetStreamsSheetVisible = viewModel::setBrowserStreamsSheetVisible,
                                    onSetBookmarksSheetVisible = viewModel::setBrowserBookmarksSheetVisible,
                                    onSaveBookmark = viewModel::saveBrowserBookmark,
                                    onToggleBookmark = viewModel::toggleBrowserBookmark,
                                    onRemoveBookmark = viewModel::removeBrowserBookmark,
                                    onSetHistorySheetVisible = viewModel::setBrowserHistorySheetVisible,
                                    onRecordHistory = viewModel::recordBrowserHistory,
                                    onRemoveHistoryEntry = viewModel::removeBrowserHistoryEntry,
                                    onClearHistory = viewModel::clearBrowserHistory,
                                    onSetAdBlockSheetVisible = viewModel::setBrowserAdBlockSheetVisible,
                                    onToggleAdBlockEnabled = viewModel::setAdBlockEnabled,
                                    onRefreshAdBlockFilters = viewModel::refreshAdBlockFilters,
                                    onCastStream = viewModel::castBrowserStream,
                                    bottomPadding = contentPadding,
                                    focusRequestCounter = uiState.browserUrlFocusTrigger,
                                    onFocusRequestHandled = viewModel::consumeBrowserUrlFocusRequest,
                                    pauseVideoTrigger = uiState.browserPauseVideoTrigger,
                                    onPauseVideoHandled = viewModel::consumeBrowserPauseVideoRequest,
                                    onNavigateBackToCast = { viewModel.selectTab(MainTab.CAST) },
                                    onBottomBarsMeasured = { totalDp, addressDp ->
                                        browserTotalBarHeightDp = totalDp
                                        browserAddressBarHeightDp = addressDp
                                    },
                                    tabWebViewStore = browserTabWebViewStore
                                )

                                MainTab.LIBRARY -> LibraryScreen(
                                    entries = allEntries,
                                    searchQuery = uiState.librarySearch,
                                    activeFilter = uiState.libraryFilter,
                                    showClearDialog = uiState.showClearHistoryDialog,
                                    onSearchChange = viewModel::onLibrarySearchChanged,
                                    onFilterSelect = viewModel::onLibraryFilterSelected,
                                    onToggleSave = viewModel::toggleBookmark,
                                    onDelete = viewModel::deleteLibraryEntry,
                                    onCastEntry = { viewModel.loadAndCastEntry(it, autoStart = true) },
                                    onShowClearDialog = viewModel::showClearHistoryDialog,
                                    onConfirmClear = viewModel::confirmClearHistory,
                                    bottomPadding = contentPadding,
                                    focusSearchTrigger = uiState.librarySearchFocusTrigger,
                                    onFocusSearchHandled = viewModel::consumeLibrarySearchFocusRequest
                                )

                                MainTab.ENGINE -> EngineScreen(
                                    engine = engine,
                                    settings = settings,
                                    themeMode = themeMode,
                                    adBlockEnabled = adBlockEnabled,
                                    onQualitySelect = viewModel::setTranscodeQuality,
                                    onAudioPassthroughChange = viewModel::setAudioPassthrough,
                                    onAutoTranscodeChange = viewModel::setAutoTranscode,
                                    onHwDecodeSelect = viewModel::setHwDecodeMode,
                                    onChromecastVideoModeSelect = viewModel::setChromecastVideoMode,
                                    onNetworkCachingChange = viewModel::setNetworkCachingMs,
                                    onThemeSelect = viewModel::setThemeMode,
                                    onAdBlockChange = viewModel::setAdBlockEnabled,
                                    onRescanDevices = viewModel::rescanDevices,
                                    onRequestLocalNetworkPermission = requestLocalNetworkPermission,
                                    savedKodiDevices = savedKodiDevices,
                                    onAddKodiDevice = viewModel::testAndSaveKodiDevice,
                                    onRemoveKodiDevice = viewModel::removeKodiDevice,
                                    githubUpdateRepo = githubUpdateRepo,
                                    updateCheckResult = updateCheckResult,
                                    updateDownloadState = updateDownloadState,
                                    onSaveGithubUpdateRepo = viewModel::saveGithubUpdateRepo,
                                    onCheckForAppUpdates = { viewModel.checkForAppUpdates() },
                                    onDownloadAndInstallUpdate = viewModel::downloadAndInstallUpdate,
                                    onInstallDownloadedUpdate = viewModel::installDownloadedUpdate,
                                    onRefreshInstallPermission = viewModel::refreshInstallPermissionState,
                                    bottomPadding = contentPadding
                                )
                            }
                        }
                    }
                }
            }

            // Soft bottom vignette fade so scrolled content melts smoothly under the glass dock
            if (!useRail && !hideBottomChromeForBrowserIme) {
                val fadeBase = if (isDark) Color(0xFF07090F) else Color(0xFFF2F5FC)
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(navBarInsetBottom + 94.dp)
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(Color.Transparent, fadeBase.copy(alpha = 0.34f))
                            )
                        )
                )
            }

            // Floating top-right Cast button sharing identical liquid-glass tokens & live blur with bottom nav
            GlassCastButton(
                isConnected = engine.selectedRenderer != null,
                rendererCount = engine.renderers.size,
                backdropLayer = backdropLayer,
                rootOriginInWindow = rootOriginInWindow,
                blurEnabled = blurAllowed,
                onCastClick = { viewModel.openDevicePicker(forCasting = false) },
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .statusBarsPadding()
                    .padding(end = 12.dp, top = 8.dp)
            )

            // Liquid-Glass Mini-Player + Bottom Navigation Dock
            if (!useRail && !hideBottomChromeForBrowserIme) {
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    if (hasActiveMedia) {
                        Spacer(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(miniSlotHeightDp)
                                .onGloballyPositioned { coords ->
                                    miniAnchorPosInRoot = coords.positionInRoot() - rootOriginInWindow
                                    miniAnchorSlotWidthPx = coords.size.width.toFloat()
                                }
                        )
                    }

                    LiquidGlassBottomBar(
                        activeTab = uiState.activeTab,
                        onSelectTab = viewModel::selectTab,
                        tabIcon = { tab, selected -> TabIcon(tab = tab, selected = selected) },
                        tabLabel = { tab -> tabLabel(tab) },
                        backdropLayer = backdropLayer,
                        rootOriginInWindow = rootOriginInWindow,
                        blurEnabled = blurAllowed,
                        modifier = Modifier.graphicsLayer {
                            val p = expandProgress.value.coerceIn(0f, 1f)
                            alpha = (1f - p * 2.6f).coerceIn(0f, 1f)
                            translationY = p * with(density) { 36.dp.toPx() }
                        }
                    )
                }
            } else if (useRail) {
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .widthIn(max = 560.dp)
                        .fillMaxWidth()
                        .padding(bottom = navBarInsetBottom + 14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (hasActiveMedia) {
                        Spacer(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(miniSlotHeightDp)
                                .onGloballyPositioned { coords ->
                                    miniAnchorPosInRoot = coords.positionInRoot() - rootOriginInWindow
                                    miniAnchorSlotWidthPx = coords.size.width.toFloat()
                                }
                        )
                    }
                }
            }

            // Unified morphing player container (single continuous surface from mini pill to full screen)
            val currentExpand = expandProgress.value
            val showUnifiedPlayer = hasActiveMedia &&
                (!hideBottomChromeForBrowserIme || uiState.showFullPlayer || currentExpand > 0.01f)
            if (showUnifiedPlayer) {
                if (currentExpand > 0.005f) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color.Black.copy(alpha = (currentExpand * 0.58f).coerceIn(0f, 0.58f)))
                    )
                }

                val defaultAnchorWidthPx = if (useRail) {
                    (minOf(with(density) { 560.dp.toPx() }, rootWidthPx) - horizontalPadPx * 2f).coerceAtLeast(1f)
                } else {
                    (rootWidthPx - horizontalPadPx * 2f).coerceAtLeast(1f)
                }
                val defaultAnchorLeftPx = if (useRail) {
                    (rootWidthPx - defaultAnchorWidthPx) / 2f
                } else {
                    horizontalPadPx
                }
                val defaultAnchorTopPx = if (useRail) {
                    screenHeightPx - with(density) { (navBarInsetBottom + 14.dp).toPx() } - miniMeasuredHeightPx
                } else {
                    screenHeightPx - with(density) { (navBarInsetBottom + 86.dp).toPx() } - miniMeasuredHeightPx
                }

                val measuredPos = miniAnchorPosInRoot
                val useMeasured = measuredPos != null && !hideBottomChromeForBrowserIme && miniAnchorSlotWidthPx > 0f
                val anchorLeftPx = if (useMeasured) measuredPos!!.x + horizontalPadPx else defaultAnchorLeftPx
                val anchorTopPx = if (useMeasured) measuredPos!!.y else defaultAnchorTopPx
                val anchorWidthPx = if (useMeasured) {
                    (miniAnchorSlotWidthPx - horizontalPadPx * 2f).coerceAtLeast(1f)
                } else {
                    defaultAnchorWidthPx
                }

                MorphingPlayerContainer(
                    engine = engine,
                    expandProgress = currentExpand,
                    showFullPlayer = uiState.showFullPlayer,
                    isDraggingFromMini = activeDragSource == PlayerDragSource.MINI,
                    isDraggingSheet = isPlayerDragging,
                    rootWidthPx = rootWidthPx,
                    rootHeightPx = screenHeightPx,
                    anchorLeftPx = anchorLeftPx,
                    anchorTopPx = anchorTopPx,
                    anchorWidthPx = anchorWidthPx,
                    anchorHeightPx = miniMeasuredHeightPx,
                    miniEnterProgress = miniEnterProgress.value,
                    backdropLayer = backdropLayer,
                    blurAllowed = blurAllowed,
                    onMiniMeasuredHeightPx = { measured ->
                        if (kotlin.math.abs(measured - miniMeasuredHeightPx) > 1f) {
                            miniMeasuredHeightPx = measured
                        }
                    },
                    onExpand = { viewModel.setFullPlayerVisible(true) },
                    onCollapse = collapsePlayerSmoothly,
                    onSwitchDevice = { viewModel.openDevicePicker(forCasting = false) },
                    onTogglePlayPause = viewModel::togglePlayPause,
                    onStop = viewModel::stopPlayback,
                    onSeekTo = viewModel::seekTo,
                    onSeekBy = viewModel::seekBy,
                    onSelectAudioTrack = viewModel::selectAudioTrack,
                    onSelectSubtitleTrack = viewModel::selectSubtitleTrack,
                    onAttachLocalVideo = viewModel::attachLocalVideoLayout,
                    onDetachLocalVideo = viewModel::detachLocalVideoLayout,
                    onMiniDragStart = onMiniDragStart,
                    onFullDragStart = onFullDragStart,
                    onVerticalDrag = onPlayerVerticalDrag,
                    onMiniDragEnd = onMiniPlayerDragEnd,
                    onFullDragEnd = onFullPlayerDragEnd
                )
            }

            if (uiState.showDevicePicker) {
                DevicePickerSheet(
                    engine = engine,
                    pendingCast = uiState.pendingCastAfterDeviceSelect,
                    onSelectRenderer = viewModel::selectRenderer,
                    onRescan = viewModel::rescanDevices,
                    onRequestLocalNetworkPermission = requestLocalNetworkPermission,
                    onOpenAppSettings = openAppSettings,
                    onAddKodiDevice = viewModel::testAndSaveKodiDevice,
                    onDismiss = viewModel::dismissDevicePicker
                )
            }

            if (uiState.showStremioAddonsSheet) {
                StremioAddonsSheet(
                    addons = stremioAddons,
                    isInstalling = uiState.isInstallingAddon,
                    installError = uiState.addonInstallError,
                    onInstallAddon = viewModel::installStremioAddon,
                    onToggleAddon = viewModel::toggleStremioAddon,
                    onRemoveAddon = viewModel::removeStremioAddon,
                    onDismiss = { viewModel.setStremioAddonsSheetVisible(false) },
                    onClearError = viewModel::clearAddonInstallError
                )
            }

            val selectedStremioItem = uiState.selectedStremioItem
            if (selectedStremioItem != null) {
                StremioStreamsSheet(
                    item = selectedStremioItem,
                    meta = uiState.selectedStremioMeta,
                    selectedEpisode = uiState.selectedStremioEpisode,
                    streams = uiState.stremioStreams,
                    addonErrors = uiState.stremioAddonErrors,
                    queriedAddonCount = uiState.stremioQueriedAddonCount,
                    isLoadingMeta = uiState.isLoadingStremioMeta,
                    isLoadingStreams = uiState.isLoadingStremioStreams,
                    onSelectEpisode = viewModel::selectStremioEpisode,
                    onOpenAddons = {
                        viewModel.dismissStremioStreamsSheet()
                        viewModel.setStremioAddonsSheetVisible(true)
                    },
                    onCastStream = { viewModel.castStremioStream(it, forceLocal = false) },
                    onCopyStreamUrl = { stream ->
                        viewModel.resolveStremioStreamUrlForCopy(stream) { directUrl ->
                            clipboard.setText(AnnotatedString(directUrl))
                        }
                    },
                    onDismiss = viewModel::dismissStremioStreamsSheet
                )
            }
        }
    }
}

@Composable
private fun GlassTopAppBar() {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(start = 20.dp, end = 12.dp, top = 8.dp, bottom = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .background(
                        brush = Brush.linearGradient(
                            colors = listOf(
                                MaterialTheme.colorScheme.primary,
                                MaterialTheme.colorScheme.secondary
                            )
                        ),
                        shape = CircleShape
                    )
            )
            Text(
                text = stringResource(R.string.app_name),
                style = MaterialTheme.typography.headlineSmall.copy(
                    fontWeight = androidx.compose.ui.text.font.FontWeight.Bold
                ),
                color = MaterialTheme.colorScheme.onBackground
            )
        }

        // Reserves exact height/width for the floating GlassCastButton rendered outside backdropLayer
        Spacer(modifier = Modifier.size(48.dp))
    }
}

@Composable
private fun GlassCastButton(
    isConnected: Boolean,
    rendererCount: Int,
    backdropLayer: androidx.compose.ui.graphics.layer.GraphicsLayer?,
    rootOriginInWindow: Offset,
    blurEnabled: Boolean,
    onCastClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(modifier = modifier) {
        LiquidGlassSurface(
            shape = CircleShape,
            backdropLayer = backdropLayer,
            rootOriginInWindow = rootOriginInWindow,
            blurEnabled = blurEnabled,
            blurRadius = CastBeamGlassStyle.BlurRadius,
            elevation = CastBeamGlassStyle.Elevation,
            borderAccent = if (isConnected) MaterialTheme.colorScheme.secondary else null,
            sheenStrength = CastBeamGlassStyle.SheenStrength,
            borderStrength = CastBeamGlassStyle.BorderStrength,
            borderWidth = CastBeamGlassStyle.BorderWidth
        ) {
            IconButton(
                onClick = onCastClick,
                modifier = Modifier.testTag("topbar_cast_button")
            ) {
                Icon(
                    painter = painterResource(if (isConnected) {
                        AppIcons.CastConnected
                    } else {
                        AppIcons.Cast
                    }),
                    contentDescription = stringResource(R.string.cd_cast_devices),
                    tint = if (isConnected) {
                        MaterialTheme.colorScheme.secondary
                    } else {
                        MaterialTheme.colorScheme.onBackground
                    }
                )
            }
        }
        if (rendererCount > 0 && !isConnected) {
            Badge(
                containerColor = MaterialTheme.colorScheme.secondary,
                contentColor = MaterialTheme.colorScheme.onSecondary,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .offset(x = 4.dp, y = (-4).dp)
            ) {
                Text(
                    text = "$rendererCount",
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    }
}

@Composable
private fun TabIcon(tab: MainTab, selected: Boolean) {
    val icon = when (tab) {
        MainTab.CAST -> if (selected) AppIcons.CastConnected else AppIcons.Cast
        MainTab.BROWSER -> if (selected) AppIcons.ExploreFilled else AppIcons.Explore
        MainTab.LIBRARY -> if (selected) AppIcons.VideoLibraryFilled else AppIcons.VideoLibrary
        MainTab.ENGINE -> if (selected) AppIcons.SettingsFilled else AppIcons.Settings
    }
    Icon(painter = painterResource(icon), contentDescription = null, modifier = Modifier.size(22.dp))
}

@Composable
private fun tabLabel(tab: MainTab): String = when (tab) {
    MainTab.CAST -> stringResource(R.string.nav_cast)
    MainTab.BROWSER -> stringResource(R.string.nav_browser)
    MainTab.LIBRARY -> stringResource(R.string.nav_library)
    MainTab.ENGINE -> stringResource(R.string.nav_engine)
}
