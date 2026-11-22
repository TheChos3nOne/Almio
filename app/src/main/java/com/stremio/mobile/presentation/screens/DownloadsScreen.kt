package com.stremio.mobile.presentation.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.DownloadForOffline
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.FolderSpecial
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.stremio.mobile.core.theme.AccentGreen
import com.stremio.mobile.core.theme.AccentPurple
import com.stremio.mobile.core.theme.CardFallback
import com.stremio.mobile.core.theme.GlassSurface
import com.stremio.mobile.core.theme.MutedText
import com.stremio.mobile.data.model.CatalogItem
import com.stremio.mobile.data.model.DownloadItemEntity
import com.stremio.mobile.data.model.DownloadStatus
import com.stremio.mobile.data.model.OfflineSeriesGroup
import com.stremio.mobile.data.model.StorageStats
import com.stremio.mobile.data.model.formatBytesHuman
import com.stremio.mobile.data.model.formatEtaHuman
import com.stremio.mobile.data.model.formatSpeedHuman
import com.stremio.mobile.presentation.components.ThemedButton
import com.stremio.mobile.presentation.components.ThemedCard
import com.stremio.mobile.presentation.components.ThemedChip
import com.stremio.mobile.presentation.components.ThemedIconButton

@Composable
fun DownloadsSectionContent(
    allDownloads: List<DownloadItemEntity>,
    seriesGroups: List<OfflineSeriesGroup>,
    movieDownloads: List<DownloadItemEntity>,
    storageStats: StorageStats,
    smartAutoDelete: Boolean,
    onPlayOfflineItem: (DownloadItemEntity) -> Unit,
    onPauseDownload: (String) -> Unit,
    onResumeDownload: (String) -> Unit,
    onDeleteDownload: (String) -> Unit,
    onDeleteSeries: (String) -> Unit,
    onPauseAll: () -> Unit,
    onResumeAll: () -> Unit,
    onOpenDetails: (CatalogItem) -> Unit,
    onOpenDownloadSettings: () -> Unit,
    onExploreCatalog: () -> Unit,
) {
    val expandedSeriesMap = remember { mutableStateMapOf<String, Boolean>() }
    val activeQueue = remember(allDownloads) {
        allDownloads.filter { it.status != DownloadStatus.COMPLETED }
    }
    val completedMovies = remember(movieDownloads) {
        movieDownloads.filter { it.status == DownloadStatus.COMPLETED }
    }
    val completedOrMixedSeries = remember(seriesGroups) {
        seriesGroups.filter { group -> group.episodes.any { it.status == DownloadStatus.COMPLETED } }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        // Header Row
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column {
                Text(
                    text = "Downloads",
                    color = Color.White,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.ExtraBold,
                )
                Text(
                    text = if (smartAutoDelete) "Smart Downloads: Auto-delete watched enabled" else "Watch anywhere, even without internet",
                    color = MutedText,
                    fontSize = 12.sp,
                )
            }
            ThemedIconButton(
                imageVector = Icons.Outlined.Settings,
                contentDescription = "Download Settings",
                onClick = onOpenDownloadSettings,
                modifier = Modifier.size(40.dp),
                containerColor = GlassSurface,
            )
        }

        // Storage Meter Card
        StorageMeterCard(storageStats = storageStats)

        // Active Queue Section
        if (activeQueue.isNotEmpty()) {
            val anyDownloading = activeQueue.any { it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.QUEUED }
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "Active Queue (${activeQueue.size})",
                        color = Color.White,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    ThemedChip(
                        selected = true,
                        onClick = { if (anyDownloading) onPauseAll() else onResumeAll() },
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                imageVector = if (anyDownloading) Icons.Outlined.Pause else Icons.Outlined.PlayArrow,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(14.dp),
                            )
                            Text(
                                text = if (anyDownloading) "Pause All" else "Resume All",
                                color = Color.White,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }
                }

                activeQueue.forEach { item ->
                    ActiveDownloadCard(
                        item = item,
                        onPause = { onPauseDownload(item.videoId) },
                        onResume = { onResumeDownload(item.videoId) },
                        onCancel = { onDeleteDownload(item.videoId) },
                    )
                }
            }
        }

        // Series Folders Section (Netflix Style)
        if (completedOrMixedSeries.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = "TV Series (${completedOrMixedSeries.size})",
                    color = Color.White,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                )
                completedOrMixedSeries.forEach { group ->
                    val isExpanded = expandedSeriesMap[group.metaId] ?: true
                    SeriesFolderCard(
                        group = group,
                        expanded = isExpanded,
                        onToggleExpand = { expandedSeriesMap[group.metaId] = !isExpanded },
                        onPlayEpisode = onPlayOfflineItem,
                        onPauseEpisode = onPauseDownload,
                        onResumeEpisode = onResumeDownload,
                        onDeleteEpisode = onDeleteDownload,
                        onDeleteSeries = { onDeleteSeries(group.metaId) },
                        onOpenSeriesDetails = {
                            group.meta?.toCatalogItem()?.let(onOpenDetails)
                        },
                    )
                }
            }
        }

        // Downloaded Movies Section
        if (completedMovies.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = "Movies (${completedMovies.size})",
                    color = Color.White,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                )
                completedMovies.forEach { movie ->
                    OfflineMovieCard(
                        item = movie,
                        onPlay = { onPlayOfflineItem(movie) },
                        onDelete = { onDeleteDownload(movie.videoId) },
                    )
                }
            }
        }

        // Empty State
        if (allDownloads.isEmpty()) {
            DownloadsEmptyState(onExploreCatalog = onExploreCatalog)
        }
    }
}

@Composable
private fun StorageMeterCard(storageStats: StorageStats) {
    val total = storageStats.totalSpaceBytes.coerceAtLeast(1L)
    val otherFraction = (storageStats.usedByOtherBytes.toFloat() / total.toFloat()).coerceIn(0f, 1f)
    val downloadsFraction = (storageStats.usedByDownloadsBytes.toFloat() / total.toFloat()).coerceIn(0f, 1f - otherFraction)

    ThemedCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 18.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Storage,
                        contentDescription = null,
                        tint = AccentPurple,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = "Offline Storage",
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
                Text(
                    text = "${formatBytesHuman(storageStats.freeSpaceBytes)} free",
                    color = MutedText,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }

            // Segmented Storage Bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(Color(0xFF232232)),
            ) {
                if (otherFraction > 0f) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(otherFraction)
                            .background(Color(0xFF555368)),
                    )
                }
                if (downloadsFraction > 0f) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(
                                if (1f - otherFraction > 0f) {
                                    (downloadsFraction / (1f - otherFraction)).coerceIn(0.02f, 1f)
                                } else {
                                    0f
                                }
                            )
                            .background(AccentPurple),
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(AccentPurple),
                    )
                    Text(
                        text = "Downloads: ${formatBytesHuman(storageStats.usedByDownloadsBytes)}",
                        color = Color.White,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Text(
                    text = "Total: ${formatBytesHuman(storageStats.totalSpaceBytes)}",
                    color = MutedText,
                    fontSize = 11.sp,
                )
            }
        }
    }
}

@Composable
private fun ActiveDownloadCard(
    item: DownloadItemEntity,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancel: () -> Unit,
) {
    ThemedCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 16.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .width(76.dp)
                        .height(46.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(CardFallback),
                ) {
                    if (!item.bestThumbModel.isNullOrBlank()) {
                        AsyncImage(
                            model = item.bestThumbModel,
                            contentDescription = item.displayFullTitle,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    item.quality?.let { q ->
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .padding(4.dp)
                                .clip(RoundedCornerShape(4.dp))
                                .background(Color(0xCC000000))
                                .padding(horizontal = 5.dp, vertical = 1.dp),
                        ) {
                            Text(
                                text = q.uppercase(),
                                color = Color.White,
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }
                }

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.displayFullTitle,
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val statusSubtitle = when (item.status) {
                        DownloadStatus.DOWNLOADING -> if (item.downloadedBytes <= 0L) {
                            "Connecting to peers…${if (item.totalBytes > 0L) " • 0 B / ${formatBytesHuman(item.totalBytes)}" else ""}"
                        } else {
                            buildString {
                                append("${item.progressPercent}%")
                                if (item.totalBytes > 0L) {
                                    append(" • ${formatBytesHuman(item.downloadedBytes)} / ${formatBytesHuman(item.totalBytes)}")
                                } else {
                                    append(" • ${formatBytesHuman(item.downloadedBytes)}")
                                }
                                if (item.downloadSpeedBps > 0L) {
                                    append(" • ${formatSpeedHuman(item.downloadSpeedBps)}")
                                }
                                if (item.etaSeconds >= 0L) {
                                    append(" • ${formatEtaHuman(item.etaSeconds)}")
                                }
                            }
                        }
                        DownloadStatus.QUEUED -> item.errorReason ?: "Queued…"
                        DownloadStatus.PAUSED -> "Paused • ${item.progressPercent}% (${formatBytesHuman(item.downloadedBytes)})"
                        DownloadStatus.FAILED -> "Failed: ${item.errorReason ?: "Network error"}"
                        DownloadStatus.COMPLETED -> "Completed"
                    }
                    Text(
                        text = statusSubtitle,
                        color = if (item.status == DownloadStatus.FAILED) Color(0xFFFF8A80) else MutedText,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                // Pause / Resume / Retry button
                val isRunning = item.status == DownloadStatus.DOWNLOADING || item.status == DownloadStatus.QUEUED
                ThemedIconButton(
                    imageVector = when {
                        isRunning -> Icons.Outlined.Pause
                        item.status == DownloadStatus.FAILED -> Icons.Outlined.Refresh
                        else -> Icons.Outlined.PlayArrow
                    },
                    contentDescription = if (isRunning) "Pause" else "Resume",
                    onClick = if (isRunning) onPause else onResume,
                    modifier = Modifier.size(36.dp),
                    containerColor = AccentPurple.copy(alpha = 0.25f),
                )

                // Cancel button
                ThemedIconButton(
                    imageVector = Icons.Outlined.Close,
                    contentDescription = "Cancel Download",
                    onClick = onCancel,
                    modifier = Modifier.size(36.dp),
                    containerColor = Color(0x22FF5252),
                )
            }

            LinearProgressIndicator(
                progress = { item.progressFraction },
                color = if (item.status == DownloadStatus.FAILED) Color(0xFFFF5252) else AccentPurple,
                trackColor = Color(0xFF252436),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(5.dp)
                    .clip(RoundedCornerShape(999.dp)),
            )
        }
    }
}

@Composable
private fun SeriesFolderCard(
    group: OfflineSeriesGroup,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onPlayEpisode: (DownloadItemEntity) -> Unit,
    onPauseEpisode: (String) -> Unit,
    onResumeEpisode: (String) -> Unit,
    onDeleteEpisode: (String) -> Unit,
    onDeleteSeries: () -> Unit,
    onOpenSeriesDetails: () -> Unit,
) {
    ThemedCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 18.dp,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // Series Folder Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggleExpand)
                    .padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .width(54.dp)
                        .height(78.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(CardFallback)
                        .clickable(onClick = onOpenSeriesDetails),
                ) {
                    if (!group.posterModel.isNullOrBlank()) {
                        AsyncImage(
                            model = group.posterModel,
                            contentDescription = group.seriesName,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Outlined.FolderSpecial,
                            contentDescription = null,
                            tint = AccentPurple,
                            modifier = Modifier
                                .align(Alignment.Center)
                                .size(26.dp),
                        )
                    }
                }

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = group.seriesName,
                        color = Color.White,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.ExtraBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = buildString {
                            append("${group.completedCount} Downloaded")
                            if (group.activeCount > 0) {
                                append(" • ${group.activeCount} In Progress")
                            }
                            append(" • ${formatBytesHuman(group.totalBytes)}")
                        },
                        color = MutedText,
                        fontSize = 12.sp,
                    )
                }

                ThemedIconButton(
                    imageVector = Icons.Outlined.DeleteOutline,
                    contentDescription = "Delete All Series Downloads",
                    onClick = onDeleteSeries,
                    modifier = Modifier.size(36.dp),
                    containerColor = Color(0x18FFFFFF),
                )

                Icon(
                    imageVector = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    contentDescription = if (expanded) "Collapse" else "Expand",
                    tint = Color.White,
                    modifier = Modifier.size(24.dp),
                )
            }

            // Collapsible Episode List
            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 14.dp, end = 14.dp, bottom = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    group.episodes.forEach { episodeItem ->
                        OfflineEpisodeRow(
                            item = episodeItem,
                            onPlay = { onPlayEpisode(episodeItem) },
                            onPause = { onPauseEpisode(episodeItem.videoId) },
                            onResume = { onResumeEpisode(episodeItem.videoId) },
                            onDelete = { onDeleteEpisode(episodeItem.videoId) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun OfflineEpisodeRow(
    item: DownloadItemEntity,
    onPlay: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onDelete: () -> Unit,
) {
    val isCompleted = item.status == DownloadStatus.COMPLETED
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0x331E1D2F))
            .border(0.7.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(12.dp))
            .clickable(enabled = isCompleted, onClick = onPlay)
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Episode Thumbnail + Watch Progress
        Box(
            modifier = Modifier
                .width(84.dp)
                .height(48.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(CardFallback),
        ) {
            if (!item.bestThumbModel.isNullOrBlank()) {
                AsyncImage(
                    model = item.bestThumbModel,
                    contentDescription = item.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            item.displayEpisodeCode?.let { epCode ->
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(4.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color(0xB3000000))
                        .padding(horizontal = 5.dp, vertical = 1.dp),
                ) {
                    Text(
                        text = epCode,
                        color = Color.White,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
            if (item.watchProgressFraction > 0.02f) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .height(3.dp)
                        .background(Color(0x66000000)),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(item.watchProgressFraction)
                            .background(AccentPurple),
                    )
                }
            }
        }

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.title,
                color = Color.White,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = if (isCompleted) {
                    buildString {
                        append(formatBytesHuman(item.totalBytes.coerceAtLeast(item.downloadedBytes)))
                        item.quality?.let { append(" • ${it.uppercase()}") }
                        if (item.watchProgressFraction >= 0.90f) {
                            append(" • Watched")
                        } else if (item.watchProgressFraction > 0.02f) {
                            append(" • ${(item.watchProgressFraction * 100).toInt()}% watched")
                        }
                    }
                } else {
                    val dl = formatBytesHuman(item.downloadedBytes)
                    val total = if (item.totalBytes > 0L) " / ${formatBytesHuman(item.totalBytes)}" else ""
                    val speed = if (item.downloadSpeedBps > 0L) " • ${formatSpeedHuman(item.downloadSpeedBps)}" else ""
                    "${item.progressPercent}% ($dl$total)$speed • ${item.status.name.lowercase().replaceFirstChar { it.uppercase() }}"
                },
                color = MutedText,
                fontSize = 11.sp,
                lineHeight = 14.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (isCompleted) {
            ThemedIconButton(
                imageVector = Icons.Outlined.PlayArrow,
                contentDescription = "Play Offline",
                onClick = onPlay,
                modifier = Modifier.size(34.dp),
                containerColor = AccentGreen,
            )
        } else {
            val isRunning = item.status.isActive
            ThemedIconButton(
                imageVector = if (isRunning) Icons.Outlined.Pause else Icons.Outlined.PlayArrow,
                contentDescription = if (isRunning) "Pause" else "Resume",
                onClick = if (isRunning) onPause else onResume,
                modifier = Modifier.size(34.dp),
                containerColor = AccentPurple,
            )
        }

        ThemedIconButton(
            imageVector = Icons.Outlined.DeleteOutline,
            contentDescription = "Delete Episode",
            onClick = onDelete,
            modifier = Modifier.size(34.dp),
            containerColor = Color(0x18FFFFFF),
        )
    }
}

@Composable
private fun OfflineMovieCard(
    item: DownloadItemEntity,
    onPlay: () -> Unit,
    onDelete: () -> Unit,
) {
    ThemedCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 18.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onPlay)
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Box(
                modifier = Modifier
                    .width(64.dp)
                    .height(92.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(CardFallback),
            ) {
                if (!item.bestThumbModel.isNullOrBlank()) {
                    AsyncImage(
                        model = item.bestThumbModel,
                        contentDescription = item.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                if (item.watchProgressFraction > 0.02f) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .fillMaxWidth()
                            .height(4.dp)
                            .background(Color(0x66000000)),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .fillMaxWidth(item.watchProgressFraction)
                                .background(AccentPurple),
                        )
                    }
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = item.title,
                    color = Color.White,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.ExtraBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.CheckCircle,
                        contentDescription = null,
                        tint = AccentGreen,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        text = buildString {
                            append(formatBytesHuman(item.totalBytes.coerceAtLeast(item.downloadedBytes)))
                            item.quality?.let { append(" • ${it.uppercase()}") }
                            if (item.addonTitle.isNotBlank()) {
                                append(" • ${item.addonTitle}")
                            }
                        },
                        color = MutedText,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (item.watchProgressFraction > 0.02f) {
                    Text(
                        text = if (item.watchProgressFraction >= 0.90f) "Watched" else "${(item.watchProgressFraction * 100).toInt()}% watched",
                        color = AccentPurple,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }

            ThemedIconButton(
                imageVector = Icons.Outlined.PlayArrow,
                contentDescription = "Play Movie Offline",
                onClick = onPlay,
                modifier = Modifier.size(42.dp),
                containerColor = AccentGreen,
            )

            ThemedIconButton(
                imageVector = Icons.Outlined.DeleteOutline,
                contentDescription = "Delete Movie",
                onClick = onDelete,
                modifier = Modifier.size(38.dp),
                containerColor = Color(0x18FFFFFF),
            )
        }
    }
}

@Composable
private fun DownloadsEmptyState(onExploreCatalog: () -> Unit) {
    ThemedCard(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 18.dp),
        cornerRadius = 24.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(64.dp)
                    .clip(CircleShape)
                    .background(AccentPurple.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Outlined.DownloadForOffline,
                    contentDescription = null,
                    tint = AccentPurple,
                    modifier = Modifier.size(34.dp),
                )
            }
            Text(
                text = "No Offline Downloads Yet",
                color = Color.White,
                fontSize = 18.sp,
                fontWeight = FontWeight.ExtraBold,
            )
            Text(
                text = "Download movies or entire TV seasons over Direct HTTP/Debrid or BitTorrent so you can watch them anytime—even on a plane or without Wi-Fi.",
                color = MutedText,
                fontSize = 13.sp,
                lineHeight = 18.sp,
                textAlign = TextAlign.Center,
            )
            Spacer(modifier = Modifier.height(4.dp))
            ThemedButton(
                text = "Find Something to Download",
                onClick = onExploreCatalog,
                containerColor = AccentPurple,
                modifier = Modifier.fillMaxWidth(0.78f),
            )
        }
    }
}

@Composable
fun OfflineModeBanner(
    downloadCount: Int,
    onGoToDownloads: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFF281F3D))
            .border(1.dp, AccentPurple.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
            .clickable(onClick = onGoToDownloads)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.weight(1f),
        ) {
            Icon(
                imageVector = Icons.Outlined.ErrorOutline,
                contentDescription = null,
                tint = Color(0xFFFFC66D),
                modifier = Modifier.size(20.dp),
            )
            Column {
                Text(
                    text = "You're Offline",
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.ExtraBold,
                )
                Text(
                    text = if (downloadCount > 0) {
                        "$downloadCount downloaded video${if (downloadCount == 1) "" else "s"} ready to watch offline"
                    } else {
                        "Connect to the internet to browse catalogs"
                    },
                    color = MutedText,
                    fontSize = 11.sp,
                )
            }
        }
        Text(
            text = "Open Downloads →",
            color = AccentPurple,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}

