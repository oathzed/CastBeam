package com.example.tv

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.data.local.CastPreferences
import com.example.ui.components.AppUpdatesCard
import com.example.ui.theme.AppIcons
import com.example.ui.theme.CastBeamTheme
import com.example.update.GitHubReleaseInfo
import com.example.update.GitHubUpdateChecker
import com.example.update.UpdateCheckResult
import com.example.update.UpdateDownloadState
import com.example.vlc.ThemeMode
import kotlinx.coroutines.launch

/**
 * Android TV / NVIDIA Shield TV Leanback launcher activity.
 * Runs the CastBeam TV Companion listener so your phone can automatically open Kodi
 * whenever Kodi isn't already running.
 */
class TvCompanionActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        TvCompanionService.start(this)

        setContent {
            CastBeamTheme(themeMode = ThemeMode.DARK) {
                val preferences = remember { CastPreferences(applicationContext) }
                val scope = rememberCoroutineScope()
                val status by TvCompanionServer.status.collectAsStateWithLifecycle()
                val playerState by TvPlayerManager.state.collectAsStateWithLifecycle()
                val githubRepo by preferences.githubUpdateRepo.collectAsStateWithLifecycle(
                    initialValue = GitHubUpdateChecker.DEFAULT_REPO
                )
                var updateResult by remember { mutableStateOf<UpdateCheckResult>(UpdateCheckResult.Idle) }
                var downloadState by remember { mutableStateOf<UpdateDownloadState>(UpdateDownloadState.Idle) }

                TvCompanionScreen(
                    status = status,
                    playerState = playerState,
                    githubRepo = githubRepo,
                    updateResult = updateResult,
                    downloadState = downloadState,
                    onSaveRepo = { rawInput, onResult ->
                        val trimmed = rawInput.trim()
                        if (trimmed.isEmpty()) {
                            scope.launch {
                                preferences.setGithubUpdateRepo("")
                                updateResult = UpdateCheckResult.Idle
                                downloadState = UpdateDownloadState.Idle
                                onResult(true, null)
                            }
                        } else {
                            val normalized = GitHubUpdateChecker.normalizeRepo(trimmed)
                            if (normalized == null) {
                                onResult(false, "Enter a valid GitHub repo like owner/repo or its GitHub URL.")
                            } else {
                                scope.launch {
                                    preferences.setGithubUpdateRepo(normalized)
                                    updateResult = UpdateCheckResult.Checking
                                    downloadState = UpdateDownloadState.Idle
                                    onResult(true, null)
                                    updateResult = GitHubUpdateChecker.fetchLatestRelease(normalized)
                                }
                            }
                        }
                    },
                    onCheckUpdates = {
                        if (githubRepo.isBlank()) {
                            updateResult = UpdateCheckResult.Error("Set a GitHub repository first.")
                        } else if (updateResult !is UpdateCheckResult.Checking) {
                            updateResult = UpdateCheckResult.Checking
                            downloadState = UpdateDownloadState.Idle
                            scope.launch {
                                updateResult = GitHubUpdateChecker.fetchLatestRelease(githubRepo)
                            }
                        }
                    },
                    onDownloadAndInstall = { release ->
                        if (downloadState !is UpdateDownloadState.Downloading) {
                            if (release.apkDownloadUrl.isNullOrBlank()) {
                                downloadState = UpdateDownloadState.Error("This release does not have an .apk file attached.")
                            } else {
                                downloadState = UpdateDownloadState.Downloading(
                                    tagName = release.tagName,
                                    progressPercent = 0,
                                    bytesRead = 0L,
                                    totalBytes = release.apkSizeBytes ?: -1L
                                )
                                scope.launch {
                                    val result = GitHubUpdateChecker.downloadApk(
                                        applicationContext,
                                        release
                                    ) { progress ->
                                        downloadState = progress
                                    }
                                    result.fold(
                                        onSuccess = { apkFile ->
                                            val compatibilityError = GitHubUpdateChecker.validateApkCompatibility(
                                                applicationContext,
                                                apkFile
                                            )
                                            if (compatibilityError != null) {
                                                downloadState = UpdateDownloadState.Error(compatibilityError)
                                            } else if (GitHubUpdateChecker.canRequestPackageInstalls(applicationContext)) {
                                                val ok = GitHubUpdateChecker.installApk(applicationContext, apkFile)
                                                downloadState = if (ok) {
                                                    UpdateDownloadState.InstallerOpened(apkFile, release.tagName)
                                                } else {
                                                    UpdateDownloadState.Error("Could not launch the Android installer.")
                                                }
                                            } else {
                                                downloadState = UpdateDownloadState.NeedsInstallPermission(
                                                    apkFile = apkFile,
                                                    tagName = release.tagName
                                                )
                                            }
                                        },
                                        onFailure = { err ->
                                            downloadState = UpdateDownloadState.Error(
                                                err.message ?: "Download failed."
                                            )
                                        }
                                    )
                                }
                            }
                        }
                    },
                    onInstallDownloadedApk = {
                        val (apkFile, tagName) = when (val cur = downloadState) {
                            is UpdateDownloadState.ReadyToInstall -> cur.apkFile to cur.tagName
                            is UpdateDownloadState.NeedsInstallPermission -> cur.apkFile to cur.tagName
                            is UpdateDownloadState.InstallerOpened -> cur.apkFile to cur.tagName
                            else -> return@TvCompanionScreen
                        }
                        val compatibilityError = GitHubUpdateChecker.validateApkCompatibility(
                            applicationContext,
                            apkFile
                        )
                        if (compatibilityError != null) {
                            downloadState = UpdateDownloadState.Error(compatibilityError)
                        } else if (!GitHubUpdateChecker.canRequestPackageInstalls(applicationContext)) {
                            downloadState = UpdateDownloadState.NeedsInstallPermission(apkFile, tagName)
                            GitHubUpdateChecker.openInstallUnknownAppsSettings(applicationContext)
                        } else {
                            val ok = GitHubUpdateChecker.installApk(applicationContext, apkFile)
                            downloadState = if (ok) {
                                UpdateDownloadState.InstallerOpened(apkFile, tagName)
                            } else {
                                UpdateDownloadState.Error("Could not launch the Android installer.")
                            }
                        }
                    },
                    onRefreshInstallPermission = {
                        val cur = downloadState
                        if (cur is UpdateDownloadState.NeedsInstallPermission &&
                            GitHubUpdateChecker.canRequestPackageInstalls(applicationContext)
                        ) {
                            downloadState = UpdateDownloadState.ReadyToInstall(cur.apkFile, cur.tagName)
                        }
                    },
                    onToggleService = {
                        if (status.isRunning) {
                            TvCompanionService.stop(this)
                        } else {
                            TvCompanionService.start(this)
                        }
                    },
                    onOpenOverlaySettings = {
                        val intent = Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:$packageName")
                        )
                        runCatching { startActivity(intent) }
                    },
                    onTestLaunchKodi = {
                        TvCompanionServer.launchKodi(this)
                    },
                    onOpenPlayer = {
                        val intent = Intent(this, TvPlayerActivity::class.java).apply {
                            addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        }
                        runCatching { startActivity(intent) }
                    }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        TvCompanionServer.refreshDeviceStatus(this)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TvCompanionScreen(
    status: TvCompanionStatus,
    playerState: TvPlayerState,
    githubRepo: String,
    updateResult: UpdateCheckResult,
    downloadState: UpdateDownloadState,
    onSaveRepo: (String, (Boolean, String?) -> Unit) -> Unit,
    onCheckUpdates: () -> Unit,
    onDownloadAndInstall: (GitHubReleaseInfo) -> Unit,
    onInstallDownloadedApk: () -> Unit,
    onRefreshInstallPermission: () -> Unit,
    onToggleService: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onTestLaunchKodi: () -> Unit,
    onOpenPlayer: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .padding(32.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 720.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(56.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        painter = painterResource(AppIcons.Tv),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(30.dp)
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = stringResource(R.string.tv_companion_title),
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Text(
                        text = stringResource(R.string.tv_companion_subtitle),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Surface(
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    TvStatusRow(
                        label = stringResource(R.string.tv_status_listener),
                        value = if (status.isRunning) {
                            "${status.localIp ?: "LAN"}:${status.port}"
                        } else {
                            stringResource(R.string.tv_status_stopped)
                        },
                        ok = status.isRunning
                    )
                    TvStatusRow(
                        label = stringResource(R.string.tv_status_player),
                        value = if (playerState.isActive && playerState.title.isNotBlank()) {
                            playerState.title
                        } else {
                            stringResource(R.string.tv_status_player_ready)
                        },
                        ok = status.isRunning
                    )
                    TvStatusRow(
                        label = stringResource(R.string.tv_status_kodi),
                        value = if (status.kodiInstalled) {
                            stringResource(R.string.tv_status_installed)
                        } else {
                            stringResource(R.string.tv_status_missing)
                        },
                        ok = status.kodiInstalled
                    )
                    TvStatusRow(
                        label = stringResource(R.string.tv_status_overlay),
                        value = if (status.overlayGranted) {
                            stringResource(R.string.tv_status_allowed)
                        } else {
                            stringResource(R.string.tv_status_permission_needed)
                        },
                        ok = status.overlayGranted
                    )
                    TvStatusRow(
                        label = stringResource(R.string.tv_status_activity),
                        value = status.lastEvent,
                        ok = status.isRunning
                    )
                }
            }

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = onToggleService,
                    modifier = Modifier.testTag("tv_toggle_service_button")
                ) {
                    Text(
                        stringResource(
                            if (status.isRunning) R.string.tv_action_stop else R.string.tv_action_start
                        )
                    )
                }

                if (playerState.isActive) {
                    Button(
                        onClick = onOpenPlayer,
                        modifier = Modifier.testTag("tv_open_player_button")
                    ) {
                        Icon(
                            painter = painterResource(AppIcons.PlayArrow),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(stringResource(R.string.tv_action_return_player))
                    }
                }

                if (!status.overlayGranted) {
                    Button(
                        onClick = onOpenOverlaySettings,
                        modifier = Modifier.testTag("tv_grant_overlay_button")
                    ) {
                        Text(stringResource(R.string.tv_action_allow_overlay))
                    }
                } else {
                    OutlinedButton(
                        onClick = onOpenOverlaySettings,
                        modifier = Modifier.testTag("tv_grant_overlay_button")
                    ) {
                        Text(stringResource(R.string.tv_action_overlay_settings))
                    }
                }

                OutlinedButton(
                    onClick = onTestLaunchKodi,
                    enabled = status.kodiInstalled,
                    modifier = Modifier.testTag("tv_test_kodi_button")
                ) {
                    Icon(
                        painter = painterResource(AppIcons.PlayArrow),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.tv_action_test_kodi))
                }
            }

            Text(
                text = stringResource(R.string.tv_companion_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            AppUpdatesCard(
                repo = githubRepo,
                result = updateResult,
                downloadState = downloadState,
                onSaveRepo = onSaveRepo,
                onCheckUpdates = onCheckUpdates,
                onDownloadAndInstall = onDownloadAndInstall,
                onInstallDownloadedApk = onInstallDownloadedApk,
                onRefreshInstallPermission = onRefreshInstallPermission
            )
        }
    }
}

@Composable
private fun TvStatusRow(
    label: String,
    value: String,
    ok: Boolean
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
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
                    .clip(CircleShape)
                    .background(
                        if (ok) MaterialTheme.colorScheme.secondary
                        else MaterialTheme.colorScheme.error
                    )
            )
            Text(
                text = label,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
        Text(
            text = value,
            style = MaterialTheme.typography.labelLarge,
            color = if (ok) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error
        )
    }
}
