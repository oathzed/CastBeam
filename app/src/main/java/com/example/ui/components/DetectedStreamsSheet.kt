package com.example.ui.components

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.browser.DetectedStream
import com.example.browser.StreamThumbnailLoader
import com.example.browser.VideoStreamExtractor
import com.example.ui.formatFileSize
import java.util.Locale
import androidx.compose.ui.res.painterResource
import com.example.ui.theme.AppIcons

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DetectedStreamsSheet(
    streams: List<DetectedStream>,
    onDismiss: () -> Unit,
    onCast: (DetectedStream) -> Unit,
    onCopy: (DetectedStream) -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var showAlternatives by remember { mutableStateOf(false) }

    // Permanently exclude known ads, pixels, tiny stub files, and duplicate quality variants
    val cleanStreams = remember(streams) {
        VideoStreamExtractor.collapseStreamFamilies(streams.filterNot { it.isJunk })
    }
    val watchableStreams = remember(cleanStreams) {
        cleanStreams.filter { it.isWatchableCandidate }
    }
    val extraStreams = remember(cleanStreams) {
        cleanStreams.filterNot { it.isWatchableCandidate }
    }

    val suggestedStream = watchableStreams.firstOrNull()
    val otherWatchable = remember(watchableStreams) {
        if (watchableStreams.size > 1) watchableStreams.drop(1) else emptyList()
    }
    val showFallbackExtras = watchableStreams.isEmpty() && extraStreams.isNotEmpty()
    val altCount = otherWatchable.size + extraStreams.size

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = stringResource(R.string.browser_streams_title),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = stringResource(R.string.browser_streams_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (watchableStreams.isEmpty() && extraStreams.isEmpty()) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            painter = painterResource(AppIcons.VideoLibrary),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(32.dp)
                        )
                        Text(
                            text = stringResource(R.string.browser_streams_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            } else {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(bottom = 8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 480.dp)
                ) {
                    if (suggestedStream != null) {
                        item(key = "suggested_header") {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.padding(top = 2.dp)
                            ) {
                                Icon(
                                    painter = painterResource(AppIcons.AutoAwesome),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = stringResource(R.string.browser_suggested_section),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }

                        item(key = "suggested_${suggestedStream.url}") {
                            SuggestedStreamCard(
                                stream = suggestedStream,
                                onCast = { onCast(suggestedStream) },
                                onCopy = { onCopy(suggestedStream) }
                            )
                        }
                    }

                    if (altCount > 0 && !showFallbackExtras) {
                        item(key = "alternatives_toggle") {
                            FilterChip(
                                selected = showAlternatives,
                                onClick = { showAlternatives = !showAlternatives },
                                label = {
                                    Text(stringResource(R.string.browser_show_alternatives, altCount))
                                },
                                modifier = Modifier
                                    .padding(top = 4.dp)
                                    .testTag("browser_toggle_alternatives_chip")
                            )
                        }
                    }

                    if (showAlternatives && otherWatchable.isNotEmpty()) {
                        item(key = "others_header") {
                            Text(
                                text = stringResource(R.string.browser_other_streams),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 4.dp)
                            )
                        }

                        items(items = otherWatchable, key = { it.url }) { stream ->
                            DetectedStreamCard(
                                stream = stream,
                                onCast = { onCast(stream) },
                                onCopy = { onCopy(stream) }
                            )
                        }
                    }

                    if ((showAlternatives || showFallbackExtras) && extraStreams.isNotEmpty()) {
                        items(items = extraStreams, key = { "extra_${it.url}" }) { stream ->
                            DetectedStreamCard(
                                stream = stream,
                                onCast = { onCast(stream) },
                                onCopy = { onCopy(stream) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SuggestedStreamCard(
    stream: DetectedStream,
    onCast: () -> Unit,
    onCopy: () -> Unit
) {
    val host = remember(stream.url) {
        runCatching { Uri.parse(stream.url).host.orEmpty() }.getOrDefault("")
    }

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f),
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("browser_suggested_stream_card")
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.Top
            ) {
                StreamPreviewThumbnail(
                    stream = stream,
                    width = 128.dp,
                    modifier = Modifier.clip(RoundedCornerShape(12.dp))
                )

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        StreamBadgeChip(
                            label = stringResource(R.string.browser_suggested_badge),
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        )
                        if (stream.isActivePlayer || stream.segmentHits > 0) {
                            StreamBadgeChip(
                                label = stringResource(R.string.browser_badge_playing),
                                containerColor = MaterialTheme.colorScheme.tertiary,
                                contentColor = MaterialTheme.colorScheme.onTertiary
                            )
                        }
                        StreamBadgeChip(
                            label = stream.extension.uppercase(Locale.US),
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                        if (stream.isLive) {
                            StreamBadgeChip(
                                label = stringResource(R.string.browser_badge_live),
                                containerColor = MaterialTheme.colorScheme.error,
                                contentColor = MaterialTheme.colorScheme.onError
                            )
                        }
                        if (!stream.resolution.isNullOrBlank()) {
                            StreamBadgeChip(
                                label = stream.resolution,
                                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        }
                        formatDurationBadge(stream.durationSeconds)?.let { durLabel ->
                            StreamBadgeChip(
                                label = durLabel,
                                containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                                contentColor = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }

                    Text(
                        text = stream.title,
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        if (stream.verified) {
                            Icon(
                                painter = painterResource(AppIcons.Verified),
                                contentDescription = stringResource(R.string.browser_badge_verified),
                                tint = MaterialTheme.colorScheme.secondary,
                                modifier = Modifier.size(13.dp)
                            )
                        }
                        val metaParts = buildList {
                            if (host.isNotBlank()) add(host)
                            if (stream.variantCount > 1) add("${stream.variantCount} qualities")
                            formatFileSize(stream.contentLengthBytes)?.let { add(it) }
                        }
                        Text(
                            text = metaParts.joinToString(" · "),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            Text(
                text = stream.url,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                    onClick = onCast,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("browser_cast_stream_button")
                ) {
                    Icon(
                        painter = painterResource(AppIcons.Cast),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.browser_action_cast))
                }
                IconButton(
                    onClick = onCopy,
                    modifier = Modifier.testTag("browser_copy_stream_button")
                ) {
                    Icon(
                        painter = painterResource(AppIcons.ContentCopy),
                        contentDescription = stringResource(R.string.browser_action_copy),
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(19.dp)
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DetectedStreamCard(
    stream: DetectedStream,
    onCast: () -> Unit,
    onCopy: () -> Unit
) {
    val host = remember(stream.url) {
        runCatching { Uri.parse(stream.url).host.orEmpty() }.getOrDefault("")
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(
            width = 1.dp,
            color = if (stream.isMasterPlaylist) {
                MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
            } else {
                MaterialTheme.colorScheme.outlineVariant
            }
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                StreamPreviewThumbnail(
                    stream = stream,
                    width = 104.dp,
                    modifier = Modifier.clip(RoundedCornerShape(10.dp))
                )

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        StreamBadgeChip(
                            label = stream.extension.uppercase(Locale.US),
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                        if (stream.isMasterPlaylist) {
                            StreamBadgeChip(
                                label = stringResource(R.string.browser_badge_master),
                                containerColor = MaterialTheme.colorScheme.secondary,
                                contentColor = MaterialTheme.colorScheme.onSecondary
                            )
                        } else if (stream.isLive) {
                            StreamBadgeChip(
                                label = stringResource(R.string.browser_badge_live),
                                containerColor = MaterialTheme.colorScheme.errorContainer,
                                contentColor = MaterialTheme.colorScheme.onErrorContainer
                            )
                        } else if (stream.isPlaylist) {
                            StreamBadgeChip(
                                label = stringResource(R.string.browser_badge_playlist),
                                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        }
                        if (!stream.resolution.isNullOrBlank()) {
                            StreamBadgeChip(
                                label = stream.resolution,
                                containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                                contentColor = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        if (stream.isSegment) {
                            StreamBadgeChip(
                                label = stringResource(R.string.browser_badge_segment),
                                containerColor = MaterialTheme.colorScheme.errorContainer,
                                contentColor = MaterialTheme.colorScheme.onErrorContainer
                            )
                        } else if (stream.needsTranscode) {
                            StreamBadgeChip(
                                label = stringResource(R.string.browser_badge_transcode),
                                containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                                contentColor = MaterialTheme.colorScheme.onTertiaryContainer
                            )
                        }
                    }

                    Text(
                        text = stream.title,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )

                    val subLine = buildList {
                        if (host.isNotBlank()) add(host)
                        formatFileSize(stream.contentLengthBytes)?.let { add(it) }
                        if (!stream.referer.isNullOrBlank() || !stream.origin.isNullOrBlank()) {
                            add(stringResource(R.string.browser_badge_headers))
                        }
                        add(stream.source)
                    }.joinToString(" · ")

                    Text(
                        text = subLine,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                    onClick = onCast,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        painter = painterResource(AppIcons.Cast),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.browser_action_cast))
                }
                IconButton(onClick = onCopy) {
                    Icon(
                        painter = painterResource(AppIcons.ContentCopy),
                        contentDescription = stringResource(R.string.browser_action_copy),
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(19.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun StreamPreviewThumbnail(
    stream: DetectedStream,
    width: Dp,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var bitmap by remember(stream.url) { mutableStateOf<Bitmap?>(StreamThumbnailLoader.getCached(stream.url)) }
    var isLoading by remember(stream.url) { mutableStateOf(bitmap == null && !stream.isSegment) }

    LaunchedEffect(stream.url) {
        if (bitmap == null && !stream.isSegment) {
            isLoading = true
            bitmap = StreamThumbnailLoader.loadPreview(context, stream)
            isLoading = false
        }
    }

    Box(
        modifier = modifier
            .width(width)
            .aspectRatio(16f / 9f)
            .background(
                Brush.linearGradient(
                    colors = listOf(
                        MaterialTheme.colorScheme.surfaceContainerHighest,
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    )
                )
            ),
        contentAlignment = Alignment.Center
    ) {
        val currentBitmap = bitmap
        if (currentBitmap != null) {
            Image(
                bitmap = currentBitmap.asImageBitmap(),
                contentDescription = stringResource(R.string.browser_cd_video_preview),
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
            // Subtle play overlay badge so users recognize it's a live video frame
            Surface(
                shape = CircleShape,
                color = Color.Black.copy(alpha = 0.55f),
                modifier = Modifier.size(28.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        painter = painterResource(AppIcons.PlayArrow),
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        } else if (isLoading) {
            CircularProgressIndicator(
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp)
            )
        } else {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Icon(
                    painter = painterResource(AppIcons.PlayArrow),
                    contentDescription = stringResource(R.string.browser_preview_unavailable),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp)
                )
                Text(
                    text = stream.resolution ?: stream.extension.uppercase(Locale.US),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun StreamBadgeChip(
    label: String,
    containerColor: Color,
    contentColor: Color
) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = containerColor
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = contentColor,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}

private fun formatDurationBadge(seconds: Int?): String? {
    val total = seconds ?: return null
    if (total <= 0) return null
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) {
        String.format(Locale.US, "%d:%02d:%02d", h, m, s)
    } else {
        String.format(Locale.US, "%d:%02d", m, s)
    }
}
