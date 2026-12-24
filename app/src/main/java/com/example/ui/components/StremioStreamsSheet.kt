package com.example.ui.components

import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.stremio.PosterImageLoader
import com.example.stremio.StremioCatalogItem
import com.example.stremio.StremioClient
import com.example.stremio.StremioEpisode
import com.example.stremio.StremioMetaDetails
import com.example.stremio.StremioStream
import com.example.ui.formatFileSize
import androidx.compose.ui.res.painterResource
import com.example.ui.theme.AppIcons

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StremioStreamsSheet(
    item: StremioCatalogItem,
    meta: StremioMetaDetails?,
    selectedEpisode: StremioEpisode?,
    streams: List<StremioStream>,
    addonErrors: List<String>,
    queriedAddonCount: Int,
    isLoadingMeta: Boolean,
    isLoadingStreams: Boolean,
    onSelectEpisode: (StremioEpisode) -> Unit,
    onOpenAddons: () -> Unit,
    onCastStream: (StremioStream) -> Unit,
    onCopyStreamUrl: (StremioStream) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val bestStream = remember(streams) { streams.firstOrNull { it.isRecommended } }
    val otherStreams = remember(streams, bestStream) {
        if (bestStream != null) streams.filterNot { it.key == bestStream.key } else streams
    }
    val seasons = remember(meta) {
        meta?.episodes?.map { it.season }?.filter { it > 0 }?.distinct()?.sorted().orEmpty()
    }
    var selectedSeason by remember(item.id, seasons) {
        mutableStateOf(selectedEpisode?.season ?: seasons.firstOrNull() ?: 1)
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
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
            // Title header with poster
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                PosterThumb(
                    url = meta?.posterUrl ?: item.posterUrl,
                    modifier = Modifier
                        .width(56.dp)
                        .height(82.dp)
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = meta?.name ?: item.name,
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    val metaLine = listOfNotNull(
                        (meta?.year ?: item.year)?.takeIf { it.isNotBlank() },
                        item.type.replaceFirstChar { it.uppercase() },
                        (meta?.runtimeMinutes ?: item.runtimeMinutes)?.let { "${it}m" },
                        selectedEpisode?.let { "S${it.season}E${it.episode}" }
                    ).joinToString(" · ")
                    Text(
                        text = metaLine,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // Season & Episode selector for TV series
            if (StremioClient.isSeriesType(item.type)) {
                if (isLoadingMeta) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Text(
                            text = "Loading episodes…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else if (seasons.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        seasons.forEach { season ->
                            FilterChip(
                                selected = season == selectedSeason,
                                onClick = { selectedSeason = season },
                                label = { Text("S$season") }
                            )
                        }
                    }
                    val epsInSeason = remember(meta, selectedSeason) {
                        meta?.episodes?.filter { it.season == selectedSeason }.orEmpty()
                    }
                    if (epsInSeason.isNotEmpty()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            epsInSeason.forEach { ep ->
                                FilterChip(
                                    selected = selectedEpisode?.id == ep.id,
                                    onClick = { onSelectEpisode(ep) },
                                    label = {
                                        Text(
                                            text = "E${ep.episode} · ${ep.title}",
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                )
                            }
                        }
                    }
                }
            }

            // Streams list body
            when {
                isLoadingStreams -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 36.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                            Text(
                                text = stringResource(R.string.stremio_loading_streams),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                queriedAddonCount == 0 -> {
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.72f),
                        contentColor = MaterialTheme.colorScheme.onSurface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.stremio_no_stream_addons_title),
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = stringResource(R.string.stremio_no_stream_addons_body),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Button(
                                onClick = onOpenAddons,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.testTag("stremio_open_addons_from_empty")
                            ) {
                                Icon(
                                    painter = painterResource(AppIcons.Extension),
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(stringResource(R.string.stremio_manage_addons))
                            }
                        }
                    }
                }

                streams.isEmpty() -> {
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.65f),
                        contentColor = MaterialTheme.colorScheme.onSurface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.stremio_no_streams_found),
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            if (addonErrors.isNotEmpty()) {
                                Text(
                                    text = addonErrors.joinToString("\n"),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                            } else {
                                Text(
                                    text = stringResource(R.string.stremio_no_streams_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }

                else -> {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 420.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        contentPadding = PaddingValues(bottom = 8.dp)
                    ) {
                        if (bestStream != null) {
                            item(key = "recommended_header") {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Icon(
                                        painter = painterResource(AppIcons.AutoAwesome),
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Text(
                                        text = stringResource(R.string.stremio_best_match_header),
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                            item(key = "best_${bestStream.key}") {
                                StremioStreamCard(
                                    stream = bestStream,
                                    highlighted = true,
                                    onCast = { onCastStream(bestStream) },
                                    onCopy = { onCopyStreamUrl(bestStream) }
                                )
                            }
                        }

                        if (otherStreams.isNotEmpty()) {
                            item(key = "other_header") {
                                Text(
                                    text = stringResource(R.string.stremio_all_streams_header, otherStreams.size),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(top = 4.dp)
                                )
                            }
                            items(otherStreams, key = { it.key }) { stream ->
                                StremioStreamCard(
                                    stream = stream,
                                    highlighted = false,
                                    onCast = { onCastStream(stream) },
                                    onCopy = { onCopyStreamUrl(stream) }
                                )
                            }
                        }

                        if (addonErrors.isNotEmpty()) {
                            item(key = "addon_errors") {
                                Text(
                                    text = addonErrors.joinToString(" · "),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.padding(top = 4.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StremioStreamCard(
    stream: StremioStream,
    highlighted: Boolean,
    onCast: () -> Unit,
    onCopy: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = when {
            highlighted -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.30f)
            stream.isTorrentOnly -> MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.42f)
            else -> MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.78f)
        },
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(
            width = if (highlighted) 1.5.dp else 1.dp,
            color = when {
                highlighted -> MaterialTheme.colorScheme.primary.copy(alpha = 0.70f)
                stream.isRiskyForNetwork -> MaterialTheme.colorScheme.error.copy(alpha = 0.45f)
                else -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.38f)
            }
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Text(
                        text = stream.title,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (!stream.subtitle.isNullOrBlank()) {
                        Text(
                            text = stream.subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (!stream.recommendationReason.isNullOrBlank()) {
                        Text(
                            text = stream.recommendationReason,
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
                if (stream.isDirectPlayable) {
                    IconButton(
                        onClick = onCopy,
                        modifier = Modifier.testTag("stremio_copy_stream_${stream.key.hashCode()}")
                    ) {
                        Icon(
                            painter = painterResource(AppIcons.ContentCopy),
                            contentDescription = stringResource(R.string.browser_action_copy),
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                StreamBadgeChip(text = stream.addonName, tone = BadgeTone.NEUTRAL)
                stream.qualityLabel?.let { StreamBadgeChip(text = it, tone = BadgeTone.PRIMARY) }
                stream.estimatedBitrateMbps?.let { rate ->
                    StreamBadgeChip(
                        text = "~${rate} Mbps",
                        tone = if (stream.isRiskyForNetwork) BadgeTone.WARNING else BadgeTone.SECONDARY
                    )
                }
                formatFileSize(stream.fileSizeBytes)?.let { StreamBadgeChip(text = it, tone = BadgeTone.NEUTRAL) }
                stream.codecHint?.let { StreamBadgeChip(text = it, tone = BadgeTone.NEUTRAL) }
                if (stream.isRiskyForNetwork) {
                    StreamBadgeChip(text = "May buffer", tone = BadgeTone.WARNING)
                } else if (stream.isTorrentOnly) {
                    StreamBadgeChip(text = "P2P / Debrid required", tone = BadgeTone.WARNING)
                }
            }

            if (stream.isDirectPlayable) {
                Button(
                    onClick = onCast,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("stremio_cast_stream_${stream.key.hashCode()}")
                ) {
                    Icon(
                        painter = painterResource(AppIcons.Cast),
                        contentDescription = null,
                        modifier = Modifier.size(17.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.browser_action_cast))
                }
            } else if (stream.isTorrentOnly) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        painter = painterResource(AppIcons.WarningAmber),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(15.dp)
                    )
                    Text(
                        text = "Direct HTTP/HLS stream needed for TV casting (configure a Debrid/HTTP addon).",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

private enum class BadgeTone { NEUTRAL, PRIMARY, SECONDARY, WARNING }

@Composable
private fun StreamBadgeChip(text: String, tone: BadgeTone) {
    val bg = when (tone) {
        BadgeTone.PRIMARY -> MaterialTheme.colorScheme.primary.copy(alpha = 0.22f)
        BadgeTone.SECONDARY -> MaterialTheme.colorScheme.secondary.copy(alpha = 0.20f)
        BadgeTone.WARNING -> MaterialTheme.colorScheme.error.copy(alpha = 0.20f)
        BadgeTone.NEUTRAL -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val fg = when (tone) {
        BadgeTone.PRIMARY -> MaterialTheme.colorScheme.primary
        BadgeTone.SECONDARY -> MaterialTheme.colorScheme.secondary
        BadgeTone.WARNING -> MaterialTheme.colorScheme.error
        BadgeTone.NEUTRAL -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = bg,
        contentColor = fg
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
            color = fg,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
        )
    }
}

@Composable
fun PosterThumb(
    url: String?,
    modifier: Modifier = Modifier
) {
    var bitmap by remember(url) { mutableStateOf<Bitmap?>(null) }

    LaunchedEffect(url) {
        bitmap = PosterImageLoader.load(url)
    }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh),
        contentAlignment = Alignment.Center
    ) {
        val loaded = bitmap
        if (loaded != null) {
            Image(
                bitmap = loaded.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Icon(
                painter = painterResource(AppIcons.Movie),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                modifier = Modifier.size(22.dp)
            )
        }
    }
}
