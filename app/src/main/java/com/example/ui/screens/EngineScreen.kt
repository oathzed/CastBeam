package com.example.ui.screens

import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.components.AddKodiDialog
import com.example.ui.components.AppUpdatesCard
import com.example.ui.components.GradientSlider
import com.example.ui.theme.AppIcons
import com.example.update.GitHubReleaseInfo
import com.example.update.UpdateCheckResult
import com.example.update.UpdateDownloadState
import com.example.vlc.CastEngineSettings
import com.example.vlc.CastEngineSnapshot
import com.example.vlc.ChromecastVideoMode
import com.example.vlc.HwDecodeMode
import com.example.vlc.SavedKodiDevice
import com.example.vlc.ThemeMode
import com.example.vlc.TranscodeQuality
import kotlin.math.roundToInt

@Composable
fun EngineScreen(
    engine: CastEngineSnapshot,
    settings: CastEngineSettings,
    themeMode: ThemeMode,
    adBlockEnabled: Boolean = true,
    onQualitySelect: (TranscodeQuality) -> Unit,
    onAudioPassthroughChange: (Boolean) -> Unit,
    onAutoTranscodeChange: (Boolean) -> Unit,
    onHwDecodeSelect: (HwDecodeMode) -> Unit,
    onChromecastVideoModeSelect: (ChromecastVideoMode) -> Unit = {},
    onNetworkCachingChange: (Int) -> Unit,
    onThemeSelect: (ThemeMode) -> Unit,
    onAdBlockChange: (Boolean) -> Unit = {},
    onRescanDevices: () -> Unit,
    onRequestLocalNetworkPermission: () -> Unit,
    savedKodiDevices: List<SavedKodiDevice> = emptyList(),
    onAddKodiDevice: (
        name: String,
        host: String,
        port: String,
        username: String,
        password: String,
        onResult: (Boolean, String?) -> Unit
    ) -> Unit = { _, _, _, _, _, cb -> cb(false, "Unavailable") },
    onRemoveKodiDevice: (String) -> Unit = {},
    githubUpdateRepo: String = "",
    updateCheckResult: UpdateCheckResult = UpdateCheckResult.Idle,
    updateDownloadState: UpdateDownloadState = UpdateDownloadState.Idle,
    onSaveGithubUpdateRepo: (String, (Boolean, String?) -> Unit) -> Unit = { _, cb -> cb(false, "Unavailable") },
    onCheckForAppUpdates: () -> Unit = {},
    onDownloadAndInstallUpdate: (GitHubReleaseInfo) -> Unit = {},
    onInstallDownloadedUpdate: () -> Unit = {},
    onRefreshInstallPermission: () -> Unit = {},
    bottomPadding: PaddingValues,
    modifier: Modifier = Modifier
) {
    var showAddKodiDialog by remember { mutableStateOf(false) }
    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 680.dp),
            contentPadding = PaddingValues(
                start = 16.dp,
                end = 16.dp,
                top = 8.dp,
                bottom = bottomPadding.calculateBottomPadding() + 24.dp
            ),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item(key = "header") {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = stringResource(R.string.engine_title),
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Text(
                        text = stringResource(R.string.engine_subtitle),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            item(key = "diagnostics") {
                EngineDiagnosticsCard(
                    engine = engine,
                    onRescanDevices = onRescanDevices,
                    onRequestLocalNetworkPermission = onRequestLocalNetworkPermission
                )
            }

            item(key = "quality_header") {
                Text(
                    text = stringResource(R.string.engine_quality_title),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }

            item(key = "quality_options") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val items = listOf(
                        TranscodeQuality.HIGH to stringResource(R.string.engine_quality_high_desc),
                        TranscodeQuality.MEDIUM to stringResource(R.string.engine_quality_medium_desc),
                        TranscodeQuality.LOW to stringResource(R.string.engine_quality_low_desc),
                        TranscodeQuality.LOW_CPU to stringResource(R.string.engine_quality_low_cpu_desc)
                    )
                    items.forEach { (quality, desc) ->
                        QualityOptionCard(
                            title = quality.label,
                            description = desc,
                            selected = settings.quality == quality,
                            onClick = { onQualitySelect(quality) }
                        )
                    }
                    Text(
                        text = stringResource(R.string.engine_quality_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                    )
                }
            }

            item(key = "pipeline_switches") {
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.72f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.42f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        SettingSwitchRow(
                            icon = AppIcons.Transform,
                            title = stringResource(R.string.engine_auto_transcode_title),
                            description = stringResource(R.string.engine_auto_transcode_desc),
                            checked = settings.autoTranscodeContainers,
                            onCheckedChange = onAutoTranscodeChange,
                            tag = "switch_auto_transcode"
                        )
                        SettingSwitchRow(
                            icon = AppIcons.SurroundSound,
                            title = stringResource(R.string.engine_audio_passthrough_title),
                            description = stringResource(R.string.engine_audio_passthrough_desc),
                            checked = settings.audioPassthrough,
                            onCheckedChange = onAudioPassthroughChange,
                            tag = "switch_audio_passthrough"
                        )

                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Icon(
                                        painter = painterResource(AppIcons.Speed),
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary
                                    )
                                    Text(
                                        text = stringResource(R.string.engine_cache_title),
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                                Text(
                                    text = "${settings.networkCachingMs} ms",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.secondary
                                )
                            }
                            GradientSlider(
                                value = settings.networkCachingMs.toFloat(),
                                onValueChange = { onNetworkCachingChange((it / 100f).roundToInt() * 100) },
                                valueRange = 300f..5000f,
                                modifier = Modifier.testTag("network_cache_slider")
                            )
                            Text(
                                text = stringResource(R.string.engine_cache_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            item(key = "chromecast_compat") {
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.72f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.42f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                painter = painterResource(AppIcons.Cast),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Column {
                                Text(
                                    text = stringResource(R.string.engine_chromecast_compat_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = stringResource(R.string.engine_chromecast_compat_desc),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                            ChromecastVideoMode.entries.forEachIndexed { index, mode ->
                                SegmentedButton(
                                    selected = settings.chromecastVideoMode == mode,
                                    onClick = { onChromecastVideoModeSelect(mode) },
                                    shape = SegmentedButtonDefaults.itemShape(
                                        index = index,
                                        count = ChromecastVideoMode.entries.size
                                    ),
                                    modifier = Modifier.testTag("chromecast_mode_${mode.name.lowercase()}"),
                                    label = {
                                        Text(
                                            text = mode.shortLabel,
                                            maxLines = 1
                                        )
                                    }
                                )
                            }
                        }
                    }
                }
            }

            item(key = "kodi_receivers") {
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.72f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.42f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("settings_kodi_card")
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
                                painter = painterResource(AppIcons.Tv),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.engine_kodi_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = stringResource(R.string.engine_kodi_desc),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            TextButton(
                                onClick = { showAddKodiDialog = true },
                                modifier = Modifier.testTag("settings_add_kodi_button")
                            ) {
                                Text(stringResource(R.string.kodi_add_button))
                            }
                        }

                        if (savedKodiDevices.isEmpty()) {
                            Text(
                                text = stringResource(R.string.engine_kodi_empty),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                savedKodiDevices.forEach { device ->
                                    Surface(
                                        shape = RoundedCornerShape(16.dp),
                                        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.65f),
                                        border = BorderStroke(
                                            1.dp,
                                            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                                        ),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(start = 14.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                                        ) {
                                            Column(
                                                modifier = Modifier.weight(1f),
                                                verticalArrangement = Arrangement.spacedBy(2.dp)
                                            ) {
                                                Text(
                                                    text = device.displayName,
                                                    style = MaterialTheme.typography.titleSmall,
                                                    color = MaterialTheme.colorScheme.onSurface,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                Text(
                                                    text = listOfNotNull(
                                                        "${device.ipAddress}:${device.port}",
                                                        device.versionLabel
                                                    ).joinToString(" · "),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                            IconButton(
                                                onClick = { onRemoveKodiDevice(device.id) },
                                                modifier = Modifier.testTag("settings_remove_kodi_${device.id}")
                                            ) {
                                                Icon(
                                                    painter = painterResource(AppIcons.DeleteOutline),
                                                    contentDescription = stringResource(R.string.cd_remove_kodi_device),
                                                    tint = MaterialTheme.colorScheme.error,
                                                    modifier = Modifier.size(20.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            item(key = "app_updates") {
                AppUpdatesCard(
                    repo = githubUpdateRepo,
                    result = updateCheckResult,
                    downloadState = updateDownloadState,
                    onSaveRepo = onSaveGithubUpdateRepo,
                    onCheckUpdates = onCheckForAppUpdates,
                    onDownloadAndInstall = onDownloadAndInstallUpdate,
                    onInstallDownloadedApk = onInstallDownloadedUpdate,
                    onRefreshInstallPermission = onRefreshInstallPermission
                )
            }

            item(key = "hw_decode") {
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.72f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.42f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                painter = painterResource(AppIcons.Memory),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Column {
                                Text(
                                    text = stringResource(R.string.engine_hw_decode_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = stringResource(R.string.engine_hw_decode_desc),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                            HwDecodeMode.entries.forEachIndexed { index, mode ->
                                SegmentedButton(
                                    selected = settings.hwDecodeMode == mode,
                                    onClick = { onHwDecodeSelect(mode) },
                                    shape = SegmentedButtonDefaults.itemShape(
                                        index = index,
                                        count = HwDecodeMode.entries.size
                                    ),
                                    label = {
                                        Text(
                                            text = when (mode) {
                                                HwDecodeMode.AUTO -> "Auto"
                                                HwDecodeMode.ENABLED -> "HW"
                                                HwDecodeMode.DISABLED -> "SW"
                                            },
                                            maxLines = 1
                                        )
                                    }
                                )
                            }
                        }
                    }
                }
            }

            item(key = "browser_shield") {
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.72f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.42f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        SettingSwitchRow(
                            icon = AppIcons.Shield,
                            title = stringResource(R.string.adblock_setting_title),
                            description = stringResource(R.string.adblock_setting_desc),
                            checked = adBlockEnabled,
                            onCheckedChange = onAdBlockChange,
                            tag = "switch_adblock_enabled"
                        )
                    }
                }
            }

            item(key = "appearance") {
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.72f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.42f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.engine_theme_title),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                            ThemeMode.entries.forEachIndexed { index, mode ->
                                SegmentedButton(
                                    selected = themeMode == mode,
                                    onClick = { onThemeSelect(mode) },
                                    shape = SegmentedButtonDefaults.itemShape(
                                        index = index,
                                        count = ThemeMode.entries.size
                                    ),
                                    label = { Text(mode.label, maxLines = 1) }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showAddKodiDialog) {
        AddKodiDialog(
            onTestAndSave = onAddKodiDevice,
            onDismiss = { showAddKodiDialog = false }
        )
    }
}

@Composable
private fun EngineDiagnosticsCard(
    engine: CastEngineSnapshot,
    onRescanDevices: () -> Unit,
    onRequestLocalNetworkPermission: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.74f),
        border = BorderStroke(
            1.dp,
            if (engine.engineReady) MaterialTheme.colorScheme.secondary.copy(alpha = 0.45f)
            else MaterialTheme.colorScheme.error.copy(alpha = 0.45f)
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(
                                if (engine.engineReady) MaterialTheme.colorScheme.secondary
                                else MaterialTheme.colorScheme.error
                            )
                    )
                    Text(
                        text = stringResource(R.string.engine_status_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                Text(
                    text = if (engine.engineReady) "ONLINE" else "OFFLINE",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (engine.engineReady) MaterialTheme.colorScheme.secondary
                    else MaterialTheme.colorScheme.error
                )
            }

            DiagnosticRow(label = "Core", value = engine.vlcVersion)
            DiagnosticRow(
                label = "LibVLC mDNS",
                value = engine.activeDiscoverers.joinToString(", ").ifBlank { "Idle" }
            )
            DiagnosticRow(
                label = "Android NSD",
                value = when {
                    engine.nsdActive -> "Cast + Fire TV mDNS"
                    !engine.nsdError.isNullOrBlank() -> engine.nsdError
                    else -> "Idle"
                }
            )
            DiagnosticRow(
                label = "SSDP / DLNA / Roku",
                value = if (engine.ssdpActive) "Scanning UDP 1900" else "Idle"
            )
            DiagnosticRow(
                label = "Local Network",
                value = when {
                    !engine.localNetworkPermissionRequired -> "Implicit (API < 37)"
                    engine.localNetworkPermissionGranted -> "Granted"
                    else -> "Permission required"
                }
            )
            DiagnosticRow(
                label = "Network",
                value = when {
                    engine.isWifiConnected && engine.hasActiveVpn -> "Wi-Fi / LAN (VPN active)"
                    engine.isWifiConnected -> "Wi-Fi / LAN connected"
                    else -> "No Wi-Fi detected"
                },
                icon = if (engine.isWifiConnected) AppIcons.Wifi else AppIcons.WifiOff
            )
            DiagnosticRow(
                label = "Receivers found",
                value = "${engine.renderers.size}"
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
            ) {
                if (engine.localNetworkPermissionRequired && !engine.localNetworkPermissionGranted) {
                    androidx.compose.material3.TextButton(
                        onClick = onRequestLocalNetworkPermission,
                        modifier = Modifier.testTag("engine_grant_permission_button")
                    ) {
                        Text(stringResource(R.string.action_grant_access))
                    }
                } else {
                    androidx.compose.material3.TextButton(
                        onClick = onRescanDevices,
                        modifier = Modifier.testTag("engine_rescan_button")
                    ) {
                        Text(stringResource(R.string.action_rescan))
                    }
                }
            }
        }
    }
}

@Composable
private fun DiagnosticRow(
    label: String,
    value: String,
    @DrawableRes icon: Int? = null
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (icon != null) {
                Icon(
                    painter = painterResource(icon),
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = MaterialTheme.colorScheme.onSurface
                )
            }
            Text(
                text = value,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

@Composable
private fun QualityOptionCard(
    title: String,
    description: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(18.dp),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.58f)
        else MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.70f),
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = if (selected) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.outline.copy(alpha = 0.40f)
        ),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("quality_${title.substringBefore(' ').lowercase()}")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(
                painter = painterResource(if (selected) AppIcons.CheckCircle else AppIcons.RadioButtonUnchecked),
                contentDescription = null,
                tint = if (selected) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun SettingSwitchRow(
    @DrawableRes icon: Int,
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    tag: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(
            painter = painterResource(icon),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(tag)
        )
    }
}
