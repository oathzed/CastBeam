package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.local.CastHistoryEntity
import com.example.stremio.StremioAddon
import com.example.stremio.StremioCatalogItem
import com.example.ui.CastUiState
import com.example.ui.components.StremioSearchCard
import com.example.ui.extractHostLabel
import com.example.ui.formatFileSize
import com.example.ui.formatRelativeTime
import com.example.vlc.CastEngineSettings
import com.example.vlc.CastEngineSnapshot
import com.example.vlc.CastProtocol
import com.example.vlc.DiscoveredRenderer
import com.example.vlc.DiscoverySource
import com.example.vlc.UrlProbeResult
import androidx.compose.ui.res.painterResource
import com.example.ui.theme.AppIcons

@Composable
fun CastHomeScreen(
    uiState: CastUiState,
    engine: CastEngineSnapshot,
    settings: CastEngineSettings,
    savedUrls: Set<String>,
    stremioAddons: List<StremioAddon>,
    onUrlChange: (String) -> Unit,
    onClearUrl: () -> Unit,
    onCastPrimary: () -> Unit,
    onOpenDevicePicker: () -> Unit,
    onToggleSaveProbe: () -> Unit,
    onStremioQueryChange: (String) -> Unit,
    onClearStremioSearch: () -> Unit,
    onSubmitStremioSearch: () -> Unit,
    onOpenStremioAddons: () -> Unit,
    onSelectStremioResult: (StremioCatalogItem) -> Unit,
    bottomPadding: PaddingValues,
    modifier: Modifier = Modifier
) {
    val clipboard = LocalClipboardManager.current
    val focusManager = LocalFocusManager.current
    val activeProbe = uiState.probeResult
    val isProbeSaved = activeProbe != null &&
        (activeProbe.resolvedUrl in savedUrls || activeProbe.originalUrl in savedUrls)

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
            item(key = "target_strip") {
                TargetStatusStrip(
                    engine = engine,
                    settings = settings,
                    onOpenDevicePicker = onOpenDevicePicker
                )
            }

            item(key = "stremio_search_card") {
                StremioSearchCard(
                    query = uiState.stremioSearchQuery,
                    isSearching = uiState.isSearchingStremio,
                    searchCompleted = uiState.stremioSearchCompleted,
                    results = uiState.stremioSearchResults,
                    enabledAddonCount = stremioAddons.count { it.enabled },
                    totalAddonCount = stremioAddons.size,
                    onQueryChange = onStremioQueryChange,
                    onClearQuery = onClearStremioSearch,
                    onSearchSubmit = {
                        focusManager.clearFocus()
                        onSubmitStremioSearch()
                    },
                    onOpenAddons = onOpenStremioAddons,
                    onSelectResult = { item ->
                        focusManager.clearFocus()
                        onSelectStremioResult(item)
                    }
                )
            }

            item(key = "url_card") {
                UrlComposerCard(
                    urlInput = uiState.urlInput,
                    urlError = uiState.urlError,
                    isProbing = uiState.isProbing,
                    probeResult = activeProbe,
                    isProbeSaved = isProbeSaved,
                    selectedRenderer = engine.selectedRenderer,
                    onUrlChange = onUrlChange,
                    onClearUrl = onClearUrl,
                    onPasteClick = {
                        val text = clipboard.getText()?.text?.trim().orEmpty()
                        if (text.isNotEmpty()) {
                            onUrlChange(text)
                        }
                    },
                    onToggleSaveProbe = onToggleSaveProbe,
                    onCastPrimary = {
                        focusManager.clearFocus()
                        onCastPrimary()
                    }
                )
            }

            item(key = "engine_error") {
                AnimatedVisibility(visible = !engine.engineReady && engine.engineError != null) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Icon(
                                painter = painterResource(AppIcons.Info),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error
                            )
                            Text(
                                text = engine.engineError.orEmpty(),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TargetStatusStrip(
    engine: CastEngineSnapshot,
    settings: CastEngineSettings,
    onOpenDevicePicker: () -> Unit
) {
    val selected = engine.selectedRenderer
    val isConnected = selected != null

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp, bottom = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Surface(
            onClick = onOpenDevicePicker,
            color = if (isConnected) {
                MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f)
            } else {
                MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.72f)
            },
            border = BorderStroke(
                1.dp,
                if (isConnected) {
                    MaterialTheme.colorScheme.secondary.copy(alpha = 0.55f)
                } else {
                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                }
            ),
            shape = RoundedCornerShape(999.dp),
            modifier = Modifier.testTag("hero_target_chip")
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    painter = painterResource(if (isConnected) AppIcons.CastConnected else AppIcons.Cast),
                    contentDescription = stringResource(R.string.cd_cast_devices),
                    tint = if (isConnected) MaterialTheme.colorScheme.secondary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = selected?.displayName ?: stringResource(R.string.status_no_tv_selected),
                    style = MaterialTheme.typography.labelLarge,
                    color = if (isConnected) MaterialTheme.colorScheme.onSecondaryContainer
                    else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        Surface(
            color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.56f),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.28f)),
            shape = CircleShape
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(
                            if (engine.engineReady) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.error
                        )
                )
                Text(
                    text = "VLC · ${settings.quality.shortLabel}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun UrlComposerCard(
    urlInput: String,
    urlError: String?,
    isProbing: Boolean,
    probeResult: UrlProbeResult?,
    isProbeSaved: Boolean,
    selectedRenderer: DiscoveredRenderer?,
    onUrlChange: (String) -> Unit,
    onClearUrl: () -> Unit,
    onPasteClick: () -> Unit,
    onToggleSaveProbe: () -> Unit,
    onCastPrimary: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(26.dp),
        color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.68f),
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.28f)),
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
                    Icon(
                        painter = painterResource(AppIcons.Link),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = stringResource(R.string.url_input_label),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }

                TextButton(
                    onClick = onPasteClick,
                    modifier = Modifier.testTag("paste_url_button")
                ) {
                    Icon(
                        painter = painterResource(AppIcons.ContentPaste),
                        contentDescription = stringResource(R.string.cd_paste_url),
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.action_paste))
                }
            }

            OutlinedTextField(
                value = urlInput,
                onValueChange = onUrlChange,
                placeholder = {
                    Text(
                        text = stringResource(R.string.url_input_placeholder),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                    )
                },
                textStyle = MaterialTheme.typography.bodyMedium.copy(
                    color = MaterialTheme.colorScheme.onSurface
                ),
                singleLine = true,
                isError = urlError != null,
                supportingText = if (urlError != null) {
                    { Text(urlError) }
                } else null,
                trailingIcon = {
                    if (isProbing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp
                        )
                    } else if (urlInput.isNotEmpty()) {
                        IconButton(onClick = onClearUrl) {
                            Icon(
                                painter = painterResource(AppIcons.Clear),
                                contentDescription = stringResource(R.string.cd_clear_url)
                            )
                        }
                    }
                },
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Go
                ),
                keyboardActions = KeyboardActions(
                    onGo = { onCastPrimary() }
                ),
                shape = RoundedCornerShape(18.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.86f),
                    unfocusedContainerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f),
                    focusedBorderColor = MaterialTheme.colorScheme.primary,
                    unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("video_url_input")
            )

            var lastProbe by remember { mutableStateOf<UrlProbeResult?>(null) }
            if (probeResult != null) {
                lastProbe = probeResult
            }

            AnimatedVisibility(
                visible = probeResult != null,
                enter = expandVertically(animationSpec = tween(220)) + fadeIn(animationSpec = tween(180)),
                exit = shrinkVertically(animationSpec = tween(220)) + fadeOut(animationSpec = tween(140))
            ) {
                lastProbe?.let { probe ->
                    ProbePreviewStrip(
                        probe = probe,
                        isSaved = isProbeSaved,
                        onToggleSave = onToggleSaveProbe
                    )
                }
            }

            Button(
                onClick = onCastPrimary,
                shape = CircleShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary
                ),
                contentPadding = PaddingValues(vertical = 14.dp, horizontal = 16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("cast_primary_button")
            ) {
                Icon(
                    painter = painterResource(if (selectedRenderer != null) AppIcons.CastConnected else AppIcons.Tv),
                    contentDescription = null,
                    modifier = Modifier.size(19.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (selectedRenderer != null) {
                        stringResource(R.string.action_cast_to_tv)
                    } else {
                        stringResource(R.string.action_select_device_and_cast)
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelLarge
                )
            }
        }
    }
}

@Composable
private fun ProbePreviewStrip(
    probe: UrlProbeResult,
    isSaved: Boolean,
    onToggleSave: () -> Unit
) {
    val sizeText = formatFileSize(probe.contentLengthBytes)
    val badgeColor = if (probe.needsTranscode) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.secondaryContainer
    }
    val badgeTextColor = if (probe.needsTranscode) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSecondaryContainer
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(badgeColor),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    painter = painterResource(if (probe.needsTranscode) AppIcons.Transform else AppIcons.VideoFile),
                    contentDescription = null,
                    tint = badgeTextColor,
                    modifier = Modifier.size(20.dp)
                )
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Text(
                    text = probe.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val formatLabel = probe.extension.uppercase().ifBlank {
                        if (probe.isLikelyVideo) "VIDEO" else "LINK"
                    }
                    Surface(
                        color = badgeColor,
                        shape = RoundedCornerShape(6.dp)
                    ) {
                        Text(
                            text = if (probe.needsTranscode) "$formatLabel · TRANSCODE" else "$formatLabel · DIRECT",
                            style = MaterialTheme.typography.labelSmall,
                            color = badgeTextColor,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                    if (sizeText != null) {
                        Text(
                            text = sizeText,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            IconButton(
                onClick = onToggleSave,
                modifier = Modifier.testTag("toggle_save_probe_button")
            ) {
                Icon(
                    painter = painterResource(if (isSaved) AppIcons.Bookmark else AppIcons.BookmarkBorder),
                    contentDescription = stringResource(R.string.cd_bookmark),
                    tint = if (isSaved) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
fun LocalNetworkPermissionCard(
    onGrantClick: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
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
                Text(
                    text = stringResource(R.string.devices_permission_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            Text(
                text = stringResource(R.string.devices_permission_body),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                    onClick = onGrantClick,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.testTag("grant_local_network_button")
                ) {
                    Text(stringResource(R.string.action_grant_access))
                }
                TextButton(
                    onClick = onOpenSettings,
                    modifier = Modifier.testTag("open_app_settings_button")
                ) {
                    Text(stringResource(R.string.action_open_settings))
                }
            }
        }
    }
}

fun formatScanLabel(engine: CastEngineSnapshot): String {
    val parts = buildList {
        if (engine.activeDiscoverers.isNotEmpty()) add("VLC")
        if (engine.nsdActive) add("NSD")
        if (engine.ssdpActive) add("DLNA/Roku")
    }
    return if (parts.isNotEmpty()) {
        "Scanning · ${parts.joinToString(" + ")}"
    } else {
        "Scanning Wi-Fi…"
    }
}

@Composable
private fun EmptyReceiversCard(
    isWifiConnected: Boolean,
    hasActiveVpn: Boolean,
    isScanning: Boolean,
    onRescan: () -> Unit,
    onOpenPicker: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.65f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.42f)),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpenPicker)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(52.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    painter = painterResource(if (!isWifiConnected) AppIcons.WifiOff else AppIcons.Cast),
                    contentDescription = null,
                    tint = if (!isWifiConnected) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(24.dp)
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (!isWifiConnected) {
                        Icon(
                            painter = painterResource(AppIcons.WifiOff),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                    Text(
                        text = if (!isWifiConnected) {
                            stringResource(R.string.devices_wifi_offline)
                        } else if (isScanning) {
                            "Listening for TVs & receivers…"
                        } else {
                            stringResource(R.string.devices_empty_title)
                        },
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                Text(
                    text = if (hasActiveVpn) {
                        stringResource(R.string.devices_vpn_warning)
                    } else {
                        stringResource(R.string.devices_empty_body)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (hasActiveVpn) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
fun RendererDeviceCard(
    renderer: DiscoveredRenderer,
    isSelected: Boolean,
    onClick: () -> Unit,
    onDisconnect: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(20.dp),
        color = if (isSelected) {
            MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.68f)
        } else {
            MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.72f)
        },
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(
            width = if (isSelected) 1.5.dp else 1.dp,
            color = if (isSelected) {
                MaterialTheme.colorScheme.secondary.copy(alpha = 0.72f)
            } else {
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.42f)
            }
        ),
        modifier = modifier
            .fillMaxWidth()
            .testTag("renderer_card_${renderer.name}")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(13.dp))
                    .background(
                        if (isSelected) MaterialTheme.colorScheme.secondary
                        else MaterialTheme.colorScheme.surfaceContainerHigh
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    painter = painterResource(if (isSelected) AppIcons.CastConnected else AppIcons.Tv),
                    contentDescription = null,
                    tint = if (isSelected) MaterialTheme.colorScheme.onSecondary
                    else MaterialTheme.colorScheme.onSurface
                )
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Text(
                    text = renderer.displayName,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    ProtocolBadge(protocol = renderer.protocol)
                    if (isSelected && onDisconnect != null) {
                        Surface(
                            color = MaterialTheme.colorScheme.secondary,
                            shape = RoundedCornerShape(6.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.status_connected),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSecondary,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    } else if (renderer.canVideo && renderer.protocol != CastProtocol.DIAL) {
                        CapabilityTag(stringResource(R.string.devices_cap_video))
                    }
                    val subtitleLabel = listOfNotNull(
                        renderer.manufacturer?.takeIf { it.isNotBlank() },
                        renderer.modelName?.takeIf { it.isNotBlank() }
                    ).distinct().joinToString(" · ").ifBlank {
                        when (renderer.protocol) {
                            CastProtocol.CHROMECAST -> "Google Cast"
                            CastProtocol.CASTBEAM_TV -> "CastBeam TV Player"
                            CastProtocol.DLNA -> "DLNA / UPnP"
                            CastProtocol.KODI -> "Kodi JSON-RPC"
                            CastProtocol.ROKU -> "Roku ECP"
                            CastProtocol.AIRPLAY -> "Apple AirPlay"
                            CastProtocol.DIAL -> "DIAL / Fire TV"
                        }
                    }
                    Text(
                        text = subtitleLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                }
            }

            if (isSelected) {
                if (onDisconnect != null) {
                    Surface(
                        onClick = onDisconnect,
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.88f),
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        border = BorderStroke(
                            1.dp,
                            MaterialTheme.colorScheme.error.copy(alpha = 0.35f)
                        ),
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("renderer_disconnect_${renderer.name}")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                painter = painterResource(AppIcons.LinkOff),
                                contentDescription = stringResource(R.string.action_disconnect),
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = stringResource(R.string.action_disconnect_short),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1
                            )
                        }
                    }
                } else {
                    Surface(
                        color = MaterialTheme.colorScheme.secondary,
                        shape = CircleShape
                    ) {
                        Text(
                            text = stringResource(R.string.status_connected),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSecondary,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ProtocolBadge(protocol: CastProtocol) {
    val bg = when (protocol) {
        CastProtocol.CHROMECAST -> MaterialTheme.colorScheme.primary.copy(alpha = 0.22f)
        CastProtocol.CASTBEAM_TV -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.92f)
        CastProtocol.DLNA -> MaterialTheme.colorScheme.secondary.copy(alpha = 0.22f)
        CastProtocol.KODI -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.9f)
        CastProtocol.ROKU -> MaterialTheme.colorScheme.tertiary.copy(alpha = 0.22f)
        CastProtocol.AIRPLAY -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f)
        CastProtocol.DIAL -> MaterialTheme.colorScheme.error.copy(alpha = 0.18f)
    }
    val fg = when (protocol) {
        CastProtocol.CHROMECAST -> MaterialTheme.colorScheme.primary
        CastProtocol.CASTBEAM_TV -> MaterialTheme.colorScheme.onPrimaryContainer
        CastProtocol.DLNA -> MaterialTheme.colorScheme.secondary
        CastProtocol.KODI -> MaterialTheme.colorScheme.onSecondaryContainer
        CastProtocol.ROKU -> MaterialTheme.colorScheme.tertiary
        CastProtocol.AIRPLAY -> MaterialTheme.colorScheme.onPrimaryContainer
        CastProtocol.DIAL -> MaterialTheme.colorScheme.error
    }
    Surface(
        color = bg,
        shape = RoundedCornerShape(6.dp)
    ) {
        Text(
            text = protocol.badgeLabel,
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
            color = fg,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}

@Composable
private fun CapabilityTag(text: String) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(6.dp)
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}

@Composable
fun ScanningPulseBadge(label: String) {
    val transition = rememberInfiniteTransition(label = "scan_pulse")
    val alpha by transition.animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(850),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulse_alpha"
    )
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        shape = RoundedCornerShape(999.dp)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.secondary.copy(alpha = alpha))
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer
            )
        }
    }
}

@Composable
private fun RecentStreamRow(
    entry: CastHistoryEntity,
    onLoad: () -> Unit,
    onCast: () -> Unit
) {
    Surface(
        onClick = onLoad,
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.70f),
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.40f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(11.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = entry.extension.uppercase().ifBlank { "VID" }.take(4),
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                    color = if (entry.needsTranscode) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.secondary
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = entry.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${extractHostLabel(entry.url)} · ${formatRelativeTime(entry.lastPlayedAtMs)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            IconButton(
                onClick = onCast,
                modifier = Modifier.testTag("recent_cast_${entry.id}")
            ) {
                Icon(
                    painter = painterResource(AppIcons.PlayArrow),
                    contentDescription = stringResource(R.string.action_cast_to_tv),
                    tint = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}
