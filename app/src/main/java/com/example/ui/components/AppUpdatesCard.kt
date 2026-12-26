package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.BuildConfig
import com.example.R
import com.example.ui.theme.AppIcons
import com.example.update.GitHubReleaseInfo
import com.example.update.GitHubUpdateChecker
import com.example.update.UpdateCheckResult
import com.example.update.UpdateDownloadState

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AppUpdatesCard(
    repo: String,
    result: UpdateCheckResult,
    downloadState: UpdateDownloadState = UpdateDownloadState.Idle,
    onSaveRepo: (String, (Boolean, String?) -> Unit) -> Unit,
    onCheckUpdates: () -> Unit,
    onDownloadAndInstall: (GitHubReleaseInfo) -> Unit = {},
    onInstallDownloadedApk: () -> Unit = {},
    onRefreshInstallPermission: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var showRepoDialog by remember { mutableStateOf(false) }
    var openError by remember { mutableStateOf<String?>(null) }
    val noBrowserMessage = stringResource(R.string.updates_no_browser)

    DisposableEffect(lifecycleOwner, downloadState) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME &&
                downloadState is UpdateDownloadState.NeedsInstallPermission
            ) {
                onRefreshInstallPermission()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.72f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.42f)),
        modifier = modifier
            .fillMaxWidth()
            .testTag("settings_updates_card")
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    painter = painterResource(AppIcons.Refresh),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.updates_title),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = stringResource(R.string.updates_current_version, BuildConfig.VERSION_NAME),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                TextButton(
                    onClick = { showRepoDialog = true },
                    modifier = Modifier.testTag("updates_edit_repo_button")
                ) {
                    Text(
                        stringResource(
                            if (repo.isBlank()) R.string.updates_set_repo else R.string.updates_edit_repo
                        )
                    )
                }
            }

            Text(
                text = if (repo.isBlank()) {
                    stringResource(R.string.updates_repo_unset)
                } else {
                    repo
                },
                style = MaterialTheme.typography.labelMedium,
                color = if (repo.isBlank()) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    MaterialTheme.colorScheme.primary
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            when (result) {
                UpdateCheckResult.Idle -> {
                    Text(
                        text = stringResource(R.string.updates_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                UpdateCheckResult.Checking -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp
                        )
                        Text(
                            text = stringResource(R.string.updates_checking),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                is UpdateCheckResult.UpToDate -> {
                    val release = result.latest
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            painter = painterResource(AppIcons.CheckCircle),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = stringResource(R.string.updates_up_to_date, release.tagName),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    }
                }

                is UpdateCheckResult.UpdateAvailable -> {
                    val release = result.latest
                    val sizeLabel = GitHubUpdateChecker.formatFileSize(release.apkSizeBytes)
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                        border = BorderStroke(
                            1.dp,
                            MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.updates_available, release.tagName),
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            val meta = listOfNotNull(release.publishedAt, sizeLabel).joinToString(" · ")
                            if (meta.isNotBlank()) {
                                Text(
                                    text = meta,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (release.notes.isNotBlank()) {
                                Text(
                                    text = release.notes,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 4,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }

                is UpdateCheckResult.NoReleases -> {
                    Text(
                        text = stringResource(R.string.updates_no_releases, result.repo),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                is UpdateCheckResult.Error -> {
                    Text(
                        text = result.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }

            when (downloadState) {
                UpdateDownloadState.Idle -> Unit

                is UpdateDownloadState.Downloading -> {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        val readMb = GitHubUpdateChecker.formatFileSize(downloadState.bytesRead) ?: "0.0 MB"
                        val totalMb = GitHubUpdateChecker.formatFileSize(downloadState.totalBytes)
                        val sizeText = if (totalMb != null) "$readMb / $totalMb" else readMb
                        val pct = downloadState.progressPercent
                        Text(
                            text = if (pct != null) {
                                stringResource(R.string.updates_downloading_pct, pct, sizeText)
                            } else {
                                stringResource(R.string.updates_downloading, downloadState.tagName)
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                        if (pct != null) {
                            LinearProgressIndicator(
                                progress = { pct / 100f },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("updates_download_progress")
                            )
                        } else {
                            LinearProgressIndicator(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("updates_download_progress")
                            )
                        }
                    }
                }

                is UpdateDownloadState.ReadyToInstall -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            painter = painterResource(AppIcons.CheckCircle),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = "${downloadState.tagName} ready to install.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    }
                }

                is UpdateDownloadState.NeedsInstallPermission -> {
                    Text(
                        text = stringResource(R.string.updates_permission_needed),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }

                is UpdateDownloadState.InstallerOpened -> {
                    Text(
                        text = stringResource(R.string.updates_installer_opened, downloadState.tagName),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                is UpdateDownloadState.Error -> {
                    Text(
                        text = downloadState.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }

            if (!openError.isNullOrBlank()) {
                Text(
                    text = openError.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            val latestRelease = when (result) {
                is UpdateCheckResult.UpdateAvailable -> result.latest
                is UpdateCheckResult.UpToDate -> result.latest
                else -> null
            }
            val isDownloading = downloadState is UpdateDownloadState.Downloading

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                when (downloadState) {
                    is UpdateDownloadState.NeedsInstallPermission -> {
                        Button(
                            onClick = { GitHubUpdateChecker.openInstallUnknownAppsSettings(context) },
                            modifier = Modifier.testTag("updates_allow_install_button")
                        ) {
                            Text(stringResource(R.string.updates_allow_install))
                        }
                    }

                    is UpdateDownloadState.ReadyToInstall,
                    is UpdateDownloadState.InstallerOpened -> {
                        Button(
                            onClick = onInstallDownloadedApk,
                            modifier = Modifier.testTag("updates_install_now_button")
                        ) {
                            Text(stringResource(R.string.updates_install_now))
                        }
                    }

                    else -> {
                        if (latestRelease != null && !latestRelease.apkDownloadUrl.isNullOrBlank()) {
                            Button(
                                onClick = {
                                    openError = null
                                    onDownloadAndInstall(latestRelease)
                                },
                                enabled = !isDownloading,
                                modifier = Modifier.testTag("updates_download_install_button")
                            ) {
                                Text(
                                    stringResource(
                                        if (result is UpdateCheckResult.UpdateAvailable) {
                                            R.string.updates_download_install
                                        } else {
                                            R.string.updates_reinstall_latest
                                        }
                                    )
                                )
                            }
                        }
                    }
                }

                OutlinedButton(
                    onClick = {
                        openError = null
                        if (repo.isBlank()) {
                            showRepoDialog = true
                        } else {
                            onCheckUpdates()
                        }
                    },
                    enabled = result !is UpdateCheckResult.Checking && !isDownloading,
                    modifier = Modifier.testTag("settings_check_updates_button")
                ) {
                    Text(
                        stringResource(
                            if (repo.isBlank()) R.string.updates_set_repo else R.string.updates_check_button
                        )
                    )
                }

                val releaseUrl = latestRelease?.let { it.apkDownloadUrl ?: it.htmlUrl }
                if (releaseUrl != null) {
                    TextButton(
                        onClick = {
                            val opened = GitHubUpdateChecker.openExternalUrl(context, releaseUrl)
                            openError = if (opened) null else noBrowserMessage
                        },
                        modifier = Modifier.testTag("updates_open_release_button")
                    ) {
                        Icon(
                            painter = painterResource(AppIcons.OpenInNew),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(stringResource(R.string.updates_open_download))
                    }
                }
            }

            Text(
                text = stringResource(R.string.updates_note_direct),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }

    if (showRepoDialog) {
        GitHubRepoDialog(
            initialRepo = repo,
            onSave = onSaveRepo,
            onDismiss = { showRepoDialog = false }
        )
    }
}

@Composable
private fun GitHubRepoDialog(
    initialRepo: String,
    onSave: (String, (Boolean, String?) -> Unit) -> Unit,
    onDismiss: () -> Unit
) {
    var input by remember(initialRepo) { mutableStateOf(initialRepo) }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.updates_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = stringResource(R.string.updates_dialog_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = input,
                    onValueChange = {
                        input = it
                        error = null
                    },
                    label = { Text(stringResource(R.string.updates_repo_label)) },
                    singleLine = true,
                    isError = error != null,
                    supportingText = error?.let { msg -> { Text(msg) } },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("updates_repo_input")
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onSave(input) { ok, errMsg ->
                        if (ok) {
                            onDismiss()
                        } else {
                            error = errMsg
                        }
                    }
                },
                modifier = Modifier.testTag("updates_repo_save_button")
            ) {
                Text(stringResource(R.string.action_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}
