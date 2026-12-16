package com.stremio.mobile.presentation.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.DownloadForOffline
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.stremio.mobile.core.theme.AccentGreen
import com.stremio.mobile.core.theme.AccentPurple
import com.stremio.mobile.core.theme.GlassSurface
import com.stremio.mobile.core.theme.MutedText
import com.stremio.mobile.core.theme.StremioBackgroundBrush
import com.stremio.mobile.core.theme.StremioBorderRadius
import com.stremio.mobile.core.theme.StremioModalBg
import com.stremio.mobile.core.theme.StremioOverlayColor
import com.stremio.mobile.core.theme.StremioOverlayStrong
import com.stremio.mobile.core.theme.StremioPrimaryFg
import com.stremio.mobile.core.theme.StremioWatchedYellow
import com.stremio.mobile.data.model.DownloadItemEntity
import com.stremio.mobile.data.model.DownloadStatus
import com.stremio.mobile.data.model.EpisodeOption
import com.stremio.mobile.data.model.StreamOption
import com.stremio.mobile.data.model.StreamSortCriterion
import com.stremio.mobile.data.model.formatBytesHuman
import com.stremio.mobile.data.model.isDownloadable
import com.stremio.mobile.data.model.isDualAudio
import com.stremio.mobile.data.model.parseSeedCount
import com.stremio.mobile.data.model.parseSizeBytes
import com.stremio.mobile.data.model.qualityScore
import com.stremio.mobile.presentation.components.LocalGlobalUiTheme
import com.stremio.mobile.presentation.components.ThemedButton
import com.stremio.mobile.presentation.components.ThemedCard
import com.stremio.mobile.presentation.components.ThemedChip
import com.stremio.mobile.presentation.components.ThemedIconButton
import com.stremio.mobile.presentation.state.SeasonDownloadConfirmationState
import com.stremio.mobile.presentation.state.StreamsUiState

@Composable
fun StreamsSheet(
    state: StreamsUiState,
    preferredQuality: String,
    downloadsByVideoId: Map<String, DownloadItemEntity> = emptyMap(),
    onBack: () -> Unit,
    onSelect: (StreamOption) -> Unit,
    onDownloadStream: (StreamOption) -> Unit = {},
    onSelectEpisode: (EpisodeOption) -> Unit,
    onDownloadEpisode: (EpisodeOption) -> Unit = {},
    onDownloadSeason: (Int) -> Unit = {},
    onSelectSeasonDownloadOption: (StreamOption) -> Unit = {},
    onConfirmSeasonDownload: () -> Unit = {},
    onCancelSeasonDownload: () -> Unit = {},
    onToggleEpisodeWatched: (EpisodeOption) -> Unit = {},
    onMarkSeasonWatched: (Int, Boolean) -> Unit = { _, _ -> },
    onPlayOfflineItem: (DownloadItemEntity) -> Unit = {},
    onPauseDownload: (String) -> Unit = {},
    onResumeDownload: (String) -> Unit = {},
    onDeleteDownload: (String) -> Unit = {},
    onSelectSeason: (Int) -> Unit,
    onSelectProvider: (String?) -> Unit,
    onSelectSortCriterion: (StreamSortCriterion) -> Unit,
    modifier: Modifier = Modifier,
) {
    val theme = LocalGlobalUiTheme.current
    val isPlayStore = theme.isPlayStore

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(StremioBackgroundBrush)
            .windowInsetsPadding(WindowInsets.statusBars)
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // Header
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            ThemedIconButton(
                imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                contentDescription = "Back",
                onClick = onBack,
                modifier = Modifier
                    .size(40.dp),
                containerColor = GlassSurface,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = when {
                        state.showingEpisodes -> "Episodes"
                        state.promptTorrentFamilyNotice -> "Choose Torrent Family"
                        state.forDownloadMode -> "Choose Stream to Download"
                        else -> "Streams"
                    },
                    color = Color.White,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.ExtraBold,
                )
                state.forItem?.let {
                    Text(
                        text = buildString {
                            append(it.name)
                            state.selectedEpisodeLabel?.let { label ->
                                append(" · $label")
                            }
                        },
                        color = MutedText,
                        fontSize = 14.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                state.releaseDateLabel?.takeIf { it.isNotBlank() }?.let { releaseDate ->
                    Text(
                        text = "Released $releaseDate",
                        color = MutedText,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (state.isResolving) {
                CircularProgressIndicator(color = AccentPurple, modifier = Modifier.size(24.dp))
            }
        }

        if (state.promptTorrentFamilyNotice && !state.showingEpisodes) {
            ThemedCard(
                modifier = Modifier.fillMaxWidth(),
                cornerRadius = 12.dp,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(StremioOverlayStrong)
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.DownloadForOffline,
                        contentDescription = null,
                        tint = AccentPurple,
                        modifier = Modifier.size(24.dp),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Choose Torrent Family for Quick Download",
                            color = Color.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = "Select your preferred stream (provider, resolution, audio). It will be remembered automatically for future quick downloads in this series.",
                            color = MutedText,
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(4.dp))

        when {
            state.error != null && state.streams.isEmpty() && state.episodes.isEmpty() -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = state.error,
                        color = Color(0xFFFFC66D),
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
            state.isLoading && state.streams.isEmpty() && state.episodes.isEmpty() -> {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    CircularProgressIndicator(color = AccentPurple, modifier = Modifier.size(36.dp))
                    Spacer(modifier = Modifier.height(16.dp))
                    Text(
                        text = if (state.isSeries) "Loading episodes…" else "Finding streams across your addons…",
                        color = MutedText,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
            state.showingEpisodes -> {
                val activeSeason = state.selectedSeason ?: state.seasons.firstOrNull() ?: 1
                // Episode list filtered by selected season
                val filteredEpisodes = state.episodes.filter {
                    state.selectedSeason == null || it.season == state.selectedSeason
                }
                val allSeasonWatched = filteredEpisodes.isNotEmpty() && filteredEpisodes.all { it.watched }
                var seasonDropdownExpanded by remember { mutableStateOf(false) }

                // Season selector row + Season Watched + Batch "Download Season" actions
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    if (state.seasons.size > 1) {
                        Box {
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(StremioBorderRadius))
                                    .background(if (isPlayStore) StremioOverlayStrong else Color(0x1CFFFFFF))
                                    .clickable { seasonDropdownExpanded = true }
                                    .padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = "Season $activeSeason",
                                    color = Color.White,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                                Icon(
                                    imageVector = Icons.Default.ArrowDropDown,
                                    contentDescription = "Select Season",
                                    tint = StremioPrimaryFg.copy(alpha = 0.75f),
                                    modifier = Modifier.size(18.dp),
                                )
                            }

                            DropdownMenu(
                                expanded = seasonDropdownExpanded,
                                onDismissRequest = { seasonDropdownExpanded = false },
                                modifier = Modifier
                                    .background(StremioModalBg)
                                    .border(1.dp, StremioOverlayStrong, RoundedCornerShape(12.dp)),
                            ) {
                                state.seasons.forEach { season ->
                                    val isCurrent = season == activeSeason
                                    val epCount = state.episodes.count { it.season == season }
                                    DropdownMenuItem(
                                        text = {
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Text(
                                                    text = "Season $season",
                                                    color = if (isCurrent) AccentPurple else Color.White,
                                                    fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
                                                    fontSize = 14.sp,
                                                )
                                                Spacer(modifier = Modifier.width(16.dp))
                                                Text(
                                                    text = "$epCount eps",
                                                    color = MutedText,
                                                    fontSize = 12.sp,
                                                )
                                            }
                                        },
                                        trailingIcon = if (isCurrent) {
                                            {
                                                Icon(
                                                    imageVector = Icons.Outlined.Check,
                                                    contentDescription = "Selected",
                                                    tint = AccentPurple,
                                                    modifier = Modifier.size(16.dp),
                                                )
                                            }
                                        } else null,
                                        onClick = {
                                            onSelectSeason(season)
                                            seasonDropdownExpanded = false
                                        },
                                    )
                                }
                            }
                        }
                    } else {
                        Text(
                            text = "Season $activeSeason",
                            color = Color.White,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        ThemedChip(
                            selected = allSeasonWatched,
                            onClick = { onMarkSeasonWatched(activeSeason, !allSeasonWatched) },
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.CheckCircle,
                                    contentDescription = null,
                                    tint = if (allSeasonWatched) Color.White else MutedText,
                                    modifier = Modifier.size(14.dp),
                                )
                                Text(
                                    text = if (allSeasonWatched) "Watched" else "Mark Watched",
                                    color = if (allSeasonWatched) Color.White else MutedText,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }

                        ThemedChip(
                            selected = true,
                            onClick = { onDownloadSeason(activeSeason) },
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.DownloadForOffline,
                                    contentDescription = null,
                                    tint = Color.White,
                                    modifier = Modifier.size(15.dp),
                                )
                                Text(
                                    text = "Download",
                                    color = Color.White,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }
                }
                val listState = rememberLazyListState()
                val targetIndex = remember(filteredEpisodes) {
                    val currentIndex = filteredEpisodes.indexOfFirst { it.isCurrent }
                    if (currentIndex != -1) {
                        currentIndex
                    } else {
                        filteredEpisodes.indexOfLast { it.watched }
                    }
                }
                LaunchedEffect(targetIndex) {
                    if (targetIndex != -1) {
                        listState.scrollToItem(targetIndex)
                    } else {
                        listState.scrollToItem(0)
                    }
                }
                LazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                ) {
                    items(
                        count = filteredEpisodes.size,
                        key = { index -> "${filteredEpisodes[index].videoId}-$index" },
                    ) { index ->
                        val episode = filteredEpisodes[index]
                        val downloadItem = downloadsByVideoId[episode.videoId]
                        EpisodeRow(
                            episode = episode,
                            downloadItem = downloadItem,
                            isResolvingDownload = episode.videoId in state.resolvingDownloadVideoIds,
                            onClick = {
                                if (downloadItem?.isPlayableOffline == true) {
                                    onPlayOfflineItem(downloadItem)
                                } else {
                                    onSelectEpisode(episode)
                                }
                            },
                            onToggleWatchedClick = { onToggleEpisodeWatched(episode) },
                            onDownloadClick = { onDownloadEpisode(episode) },
                            onPauseClick = { onPauseDownload(episode.videoId) },
                            onResumeClick = { onResumeDownload(episode.videoId) },
                            onDeleteClick = { onDeleteDownload(episode.videoId) },
                        )
                    }
                }
            }
            else -> {
                // Loading streams for a selected episode
                if (state.isLoading) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        CircularProgressIndicator(color = AccentPurple, modifier = Modifier.size(36.dp))
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            text = "Finding streams across your addons…",
                            color = MutedText,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                } else {
                    val baseStreams = remember(state.streams, state.forDownloadMode) {
                        if (state.forDownloadMode) {
                            state.streams.filter { it.isDownloadable }
                        } else {
                            state.streams
                        }
                    }
                    val providers = remember(baseStreams) { baseStreams.map { it.addonTitle }.distinct() }
                    val visibleStreams = remember(baseStreams, state.selectedProvider, state.sortCriterion, preferredQuality) {
                        baseStreams
                            .filter { state.selectedProvider == null || it.addonTitle == state.selectedProvider }
                            .let { filtered ->
                                when (state.sortCriterion) {
                                    StreamSortCriterion.DEFAULT -> filtered
                                    StreamSortCriterion.SEEDS -> filtered.sortedByDescending { parseSeedCount(it.seeds) }
                                    StreamSortCriterion.SIZE -> filtered.sortedByDescending { parseSizeBytes(it.size) }
                                    StreamSortCriterion.QUALITY -> filtered.sortedByDescending { qualityScore(it.quality, preferredQuality) }
                                }
                            }
                    }

                    if (providers.size > 1 || state.sortCriterion != StreamSortCriterion.DEFAULT) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (providers.size > 1) {
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    item {
                                        FilterChip(label = "All", selected = state.selectedProvider == null, onClick = { onSelectProvider(null) })
                                    }
                                    items(providers) { provider ->
                                        FilterChip(label = provider, selected = state.selectedProvider == provider, onClick = { onSelectProvider(provider) })
                                    }
                                }
                            }
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                items(StreamSortCriterion.entries.toList()) { criterion ->
                                    FilterChip(
                                        label = "Sort: ${criterion.label}",
                                        selected = state.sortCriterion == criterion,
                                        onClick = { onSelectSortCriterion(criterion) },
                                    )
                                }
                            }
                        }
                    }

                    LazyColumn(
                        contentPadding = PaddingValues(bottom = 24.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                    ) {
                        items(
                            count = visibleStreams.size,
                            key = { index -> "${visibleStreams[index].key}-$index" },
                        ) { index ->
                            val option = visibleStreams[index]
                            StreamRow(
                                option = option,
                                enabled = !state.isResolving,
                                forDownloadMode = state.forDownloadMode,
                                onSelect = {
                                    if (state.forDownloadMode) {
                                        onDownloadStream(option)
                                    } else {
                                        onSelect(option)
                                    }
                                },
                                onDownload = { onDownloadStream(option) },
                            )
                        }
                    }
                }
            }
        }
    }

    if (state.seasonDownloadConfirmation != null) {
        SeasonDownloadConfirmationDialog(
            confirmation = state.seasonDownloadConfirmation,
            onSelectOption = onSelectSeasonDownloadOption,
            onConfirm = onConfirmSeasonDownload,
            onDismiss = onCancelSeasonDownload,
        )
    }
}

@Composable
private fun EpisodeRow(
    episode: EpisodeOption,
    downloadItem: DownloadItemEntity?,
    isResolvingDownload: Boolean = false,
    onClick: () -> Unit,
    onToggleWatchedClick: () -> Unit = {},
    onDownloadClick: () -> Unit,
    onPauseClick: () -> Unit,
    onResumeClick: () -> Unit,
    onDeleteClick: () -> Unit,
) {
    val theme = LocalGlobalUiTheme.current
    val isPlayStore = theme.isPlayStore

    ThemedCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = if (isPlayStore) StremioBorderRadius else 14.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(if (episode.isCurrent) (if (isPlayStore) StremioOverlayStrong else Color(0x332A2042)) else Color.Transparent)
                .clickable(onClick = onClick)
                .padding(if (isPlayStore) 10.dp else 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
        Box(
            modifier = Modifier
                .width(if (isPlayStore) 90.dp else 86.dp)
                .height(if (isPlayStore) 52.dp else 48.dp)
                .clip(RoundedCornerShape(if (isPlayStore) 8.dp else 10.dp))
                .background(if (isPlayStore) StremioOverlayColor else Color(0xFF202033)),
        ) {
            val thumbModel = downloadItem?.bestThumbModel ?: episode.thumbnail
            if (!thumbModel.isNullOrBlank()) {
                AsyncImage(
                    model = thumbModel,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "E${episode.episode}",
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
            if (!isPlayStore) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(5.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(if (episode.isCurrent) AccentPurple else Color(0xB3000000))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = "E${episode.episode}",
                        color = Color.White,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
        Spacer(modifier = Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "${episode.episode}. ${episode.title}",
                color = if (isPlayStore) StremioPrimaryFg else Color.White,
                fontSize = if (isPlayStore) 13.sp else 14.sp,
                lineHeight = 17.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            val subtitleText = when {
                downloadItem?.isPlayableOffline == true -> {
                    "Downloaded (${formatBytesHuman(downloadItem.totalBytes.coerceAtLeast(downloadItem.downloadedBytes))})"
                }
                downloadItem != null -> {
                    when {
                        downloadItem.status == DownloadStatus.QUEUED -> "Pending in queue…"
                        downloadItem.status == DownloadStatus.PAUSED -> "${downloadItem.progressPercent}% (${formatBytesHuman(downloadItem.downloadedBytes)}) • Paused"
                        downloadItem.status == DownloadStatus.FAILED -> "Failed • Tap to retry"
                        downloadItem.downloadedBytes <= 0L -> "Connecting to peers… (0 MB)"
                        downloadItem.downloadSpeedBps > 0L -> "${downloadItem.progressPercent}% (${formatBytesHuman(downloadItem.downloadedBytes)}) • ${formatBytesHuman(downloadItem.downloadSpeedBps)}/s"
                        else -> "${downloadItem.progressPercent}% (${formatBytesHuman(downloadItem.downloadedBytes)}) • Active"
                    }
                }
                isResolvingDownload -> "Finding stream…"
                !episode.releaseDate.isNullOrBlank() -> episode.releaseDate
                else -> null
            }

            Spacer(modifier = Modifier.height(4.dp))
            if (downloadItem != null || isResolvingDownload) {
                subtitleText?.let { sub ->
                    Text(
                        text = sub,
                        color = if (downloadItem?.isPlayableOffline == true) AccentGreen else AccentPurple,
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (isPlayStore) {
                    Spacer(modifier = Modifier.height(4.dp))
                    EpisodeWatchedBadge(
                        watched = episode.watched,
                        onClick = onToggleWatchedClick,
                    )
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    subtitleText?.let { sub ->
                        Text(
                            text = sub,
                            color = if (isPlayStore) StremioPrimaryFg.copy(alpha = 0.55f) else MutedText,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }
                    if (isPlayStore) {
                        EpisodeWatchedBadge(
                            watched = episode.watched,
                            onClick = onToggleWatchedClick,
                        )
                    }
                }
            }
        }
        Spacer(modifier = Modifier.width(8.dp))

        // Watched status toggle button for non-playstore theme only
        if (!isPlayStore) {
            ThemedIconButton(
                imageVector = Icons.Outlined.CheckCircle,
                contentDescription = if (episode.watched) "Watched - Tap to mark unwatched" else "Unwatched - Tap to mark watched",
                onClick = onToggleWatchedClick,
                modifier = Modifier
                    .padding(end = 6.dp)
                    .size(32.dp),
                containerColor = if (episode.watched) AccentPurple.copy(alpha = 0.38f) else Color(0x14FFFFFF),
            )
        }

        // Offline Download Controls for Episode
        when {
            downloadItem == null -> {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(if (isPlayStore) StremioOverlayStrong else AccentPurple.copy(alpha = 0.22f))
                        .clickable(enabled = !isResolvingDownload, onClick = onDownloadClick),
                    contentAlignment = Alignment.Center,
                ) {
                    if (isResolvingDownload) {
                        CircularProgressIndicator(
                            color = AccentPurple,
                            strokeWidth = 2.5.dp,
                            modifier = Modifier.size(22.dp),
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Outlined.DownloadForOffline,
                            contentDescription = "Download Episode",
                            tint = StremioPrimaryFg.copy(alpha = 0.85f),
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
            downloadItem.isPlayableOffline -> {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(AccentGreen.copy(alpha = if (isPlayStore) 0.9f else 0.4f))
                            .clickable(onClick = onClick),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.PlayArrow,
                            contentDescription = "Downloaded - Tap to Play Offline",
                            tint = Color.White,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(if (isPlayStore) StremioOverlayStrong else Color(0x18FFFFFF))
                            .clickable(onClick = onDeleteClick),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.DeleteOutline,
                            contentDescription = "Delete Episode Download",
                            tint = StremioPrimaryFg.copy(alpha = 0.75f),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
            else -> {
                val isRunning = downloadItem.status.isActive
                val isStartingOrQueued = isRunning &&
                    (downloadItem.status == DownloadStatus.QUEUED || downloadItem.downloadedBytes <= 0L)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(if (isPlayStore) StremioOverlayStrong else Color(0x18FFFFFF))
                            .clickable(onClick = if (isRunning) onPauseClick else onResumeClick),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (isStartingOrQueued) {
                            CircularProgressIndicator(
                                color = AccentPurple,
                                strokeWidth = 2.5.dp,
                                modifier = Modifier.size(34.dp),
                            )
                        } else {
                            CircularProgressIndicator(
                                progress = { downloadItem.progressFraction },
                                color = AccentPurple,
                                strokeWidth = 2.5.dp,
                                modifier = Modifier.size(34.dp),
                            )
                        }
                        Icon(
                            imageVector = if (isRunning) Icons.Outlined.Pause else Icons.Outlined.PlayArrow,
                            contentDescription = if (isRunning) "Pause" else "Resume",
                            tint = Color.White,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(if (isPlayStore) StremioOverlayStrong else Color(0x18FFFFFF))
                            .clickable(onClick = onDeleteClick),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.DeleteOutline,
                            contentDescription = "Cancel Episode Download",
                            tint = StremioPrimaryFg.copy(alpha = 0.75f),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
        }
    }
}

@Composable
private fun EpisodeWatchedBadge(
    watched: Boolean,
    onClick: () -> Unit,
) {
    if (watched) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(4.dp))
                .background(StremioWatchedYellow)
                .clickable(onClick = onClick)
                .padding(horizontal = 5.dp, vertical = 2.dp),
        ) {
            Text(
                text = "WATCHED",
                color = Color(0xFF0C0B11),
                fontSize = 9.sp,
                fontWeight = FontWeight.ExtraBold,
                maxLines = 1,
                softWrap = false,
            )
        }
    } else {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(4.dp))
                .background(StremioOverlayStrong)
                .clickable(onClick = onClick)
                .padding(horizontal = 5.dp, vertical = 2.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Check,
                    contentDescription = "Mark watched",
                    tint = StremioPrimaryFg.copy(alpha = 0.55f),
                    modifier = Modifier.size(10.dp),
                )
                Text(
                    text = "WATCH",
                    color = StremioPrimaryFg.copy(alpha = 0.55f),
                    fontSize = 8.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

@Composable
private fun StreamRow(
    option: StreamOption,
    enabled: Boolean,
    forDownloadMode: Boolean = false,
    onSelect: () -> Unit,
    onDownload: () -> Unit = {},
) {
    val theme = LocalGlobalUiTheme.current
    val isPlayStore = theme.isPlayStore

    ThemedCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = if (isPlayStore) StremioBorderRadius else 16.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = enabled, onClick = onSelect)
                .padding(if (isPlayStore) 12.dp else 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isPlayStore) {
                // stremio-web Stream.js left column: addon/stream name (e.g. Torrentio\n1080p)
                Column(
                    modifier = Modifier.width(88.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    option.quality?.let { qual ->
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .background(StremioOverlayStrong)
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = qual.uppercase(),
                                color = StremioPrimaryFg,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }
                    Text(
                        text = option.name,
                        color = StremioPrimaryFg,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        lineHeight = 16.sp,
                    )
                    if (option.addonTitle.isNotBlank() && !option.name.contains(option.addonTitle, ignoreCase = true)) {
                        Text(
                            text = option.addonTitle,
                            color = StremioPrimaryFg.copy(alpha = 0.55f),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }

                Spacer(modifier = Modifier.width(10.dp))

                // stremio-web Stream.js middle column: complete full torrent name and details (NO truncation!)
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    val fullDescription = option.description ?: option.cleanDescription ?: option.name
                    Text(
                        text = fullDescription,
                        color = StremioPrimaryFg,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        fontWeight = FontWeight.Normal,
                    )

                    if (option.seeds != null || option.size != null) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            option.seeds?.let { s ->
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.Person,
                                        contentDescription = "Seeds",
                                        tint = AccentGreen,
                                        modifier = Modifier.size(12.dp),
                                    )
                                    Text(
                                        text = s,
                                        color = AccentGreen,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                            }
                            option.size?.let { sz ->
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.Storage,
                                        contentDescription = "Size",
                                        tint = StremioPrimaryFg.copy(alpha = 0.55f),
                                        modifier = Modifier.size(12.dp),
                                    )
                                    Text(
                                        text = sz,
                                        color = StremioPrimaryFg.copy(alpha = 0.55f),
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.width(10.dp))

                // stremio-web Stream.js right column: Play button & Download button
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    ThemedIconButton(
                        imageVector = if (forDownloadMode) Icons.Outlined.DownloadForOffline else Icons.Outlined.PlayArrow,
                        contentDescription = "Play Stream",
                        onClick = onSelect,
                        modifier = Modifier.size(38.dp),
                        containerColor = AccentGreen,
                    )
                    if (!forDownloadMode && option.isDownloadable) {
                        ThemedIconButton(
                            imageVector = Icons.Outlined.DownloadForOffline,
                            contentDescription = "Download Stream",
                            onClick = onDownload,
                            modifier = Modifier.size(38.dp),
                            containerColor = StremioOverlayStrong,
                        )
                    }
                }
            } else {
                // Classic / Modern style with FULL un-truncated torrent name
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(AccentPurple),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (forDownloadMode) Icons.Outlined.DownloadForOffline else Icons.Outlined.PlayArrow,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(22.dp),
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        option.quality?.let { qual ->
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(Color(0xFF3B3B4F))
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                            ) {
                                Text(
                                    text = qual.uppercase(),
                                    color = Color.White,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                        }

                        if (option.addonTitle.isNotBlank()) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(AccentPurple.copy(alpha = 0.12f))
                                    .border(1.dp, AccentPurple.copy(alpha = 0.24f), RoundedCornerShape(4.dp))
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                            ) {
                                Text(
                                    text = option.addonTitle,
                                    color = AccentPurple,
                                    fontSize = 9.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }

                        Text(
                            text = option.name,
                            color = Color.White,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }

                    if (option.seeds != null || option.size != null || option.origin != null) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            option.seeds?.let { s ->
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.Person,
                                        contentDescription = "Seeds",
                                        tint = Color(0xFF4CAF50),
                                        modifier = Modifier.size(12.dp),
                                    )
                                    Text(
                                        text = s,
                                        color = Color(0xFF81C784),
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                }
                            }
                            option.size?.let { sz ->
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.Storage,
                                        contentDescription = "Size",
                                        tint = MutedText,
                                        modifier = Modifier.size(12.dp),
                                    )
                                    Text(
                                        text = sz,
                                        color = MutedText,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                }
                            }
                            option.origin?.let { o ->
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.Cloud,
                                        contentDescription = "Origin",
                                        tint = MutedText,
                                        modifier = Modifier.size(12.dp),
                                    )
                                    Text(
                                        text = o,
                                        color = MutedText,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                }
                            }
                        }
                    }

                    // Complete un-truncated description with entire torrent name
                    val desc = option.description ?: option.cleanDescription ?: option.addonTitle
                    if (desc.isNotBlank()) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = desc,
                            color = MutedText,
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                        )
                    }
                }
                if (!forDownloadMode && option.isDownloadable) {
                    Spacer(modifier = Modifier.width(8.dp))
                    ThemedIconButton(
                        imageVector = Icons.Outlined.DownloadForOffline,
                        contentDescription = "Download Stream",
                        onClick = onDownload,
                        modifier = Modifier.size(38.dp),
                        containerColor = AccentPurple.copy(alpha = 0.22f),
                    )
                }
            }
        }
    }
}

@Composable
private fun FilterChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    ThemedChip(
        selected = selected,
        onClick = onClick,
    ) {
        Text(
            text = label,
            color = if (selected) Color.White else MutedText,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
        )
    }
}

@Composable
private fun SeasonDownloadConfirmationDialog(
    confirmation: SeasonDownloadConfirmationState,
    onSelectOption: (StreamOption) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = StremioModalBg,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "Download Season ${confirmation.season}",
                    color = StremioPrimaryFg,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = "${confirmation.episodeCount} episodes to download",
                    color = StremioPrimaryFg.copy(alpha = 0.65f),
                    fontSize = 13.sp,
                )
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // Storage Estimation Card
                ThemedCard(
                    modifier = Modifier.fillMaxWidth(),
                    cornerRadius = 10.dp,
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(StremioOverlayColor)
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("Est. Per Episode:", color = MutedText, fontSize = 12.sp)
                            Text(
                                text = if (confirmation.singleEpisodeBytes > 0) {
                                    "~${formatBytesHuman(confirmation.singleEpisodeBytes)}"
                                } else {
                                    "Calculating…"
                                },
                                color = StremioPrimaryFg,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("Total Required Storage:", color = MutedText, fontSize = 12.sp)
                            Text(
                                text = if (confirmation.estimatedTotalBytes > 0) {
                                    "~${formatBytesHuman(confirmation.estimatedTotalBytes)}"
                                } else {
                                    "Calculating…"
                                },
                                color = if (confirmation.hasEnoughSpace) AccentGreen else Color(0xFFFF5252),
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("Free Storage on Device:", color = MutedText, fontSize = 12.sp)
                            Text(
                                text = formatBytesHuman(confirmation.freeSpaceBytes),
                                color = if (confirmation.hasEnoughSpace) StremioPrimaryFg else Color(0xFFFF5252),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        if (!confirmation.hasEnoughSpace && confirmation.estimatedTotalBytes > 0) {
                            Text(
                                text = "⚠️ Low Storage: Requires ~${formatBytesHuman(confirmation.estimatedTotalBytes)}, only ${formatBytesHuman(confirmation.freeSpaceBytes)} available.",
                                color = Color(0xFFFF5252),
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }
                    }
                }

                Text(
                    text = "Select Torrent Family (Provider, Quality & Audio):",
                    color = StremioPrimaryFg,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                )

                if (confirmation.isLoadingStreams) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 24.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(color = AccentPurple, modifier = Modifier.size(24.dp))
                        Spacer(modifier = Modifier.width(10.dp))
                        Text("Finding streams across addons…", color = MutedText, fontSize = 12.sp)
                    }
                } else if (confirmation.availableStreams.isEmpty()) {
                    Text(
                        text = "No downloadable streams found for this season.",
                        color = Color(0xFFFFC66D),
                        fontSize = 12.sp,
                        modifier = Modifier.padding(vertical = 12.dp),
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 280.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(
                            count = confirmation.availableStreams.size,
                            key = { index -> "${confirmation.availableStreams[index].key}-$index" },
                        ) { index ->
                            val opt = confirmation.availableStreams[index]
                            val isSelected = opt.key == confirmation.selectedOption?.key
                            val isDual = isDualAudio(opt.name, opt.description)
                            val optSingleBytes = parseSizeBytes(opt.size)
                            val optTotalBytes = optSingleBytes * confirmation.episodeCount

                            ThemedCard(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onSelectOption(opt) },
                                cornerRadius = 10.dp,
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(if (isSelected) StremioOverlayStrong else StremioOverlayColor)
                                        .border(
                                            width = if (isSelected) 1.5.dp else 0.5.dp,
                                            color = if (isSelected) AccentGreen else StremioOverlayColor,
                                            shape = RoundedCornerShape(10.dp),
                                        )
                                        .padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Outlined.CheckCircle,
                                            contentDescription = null,
                                            tint = if (isSelected) AccentGreen else StremioPrimaryFg.copy(alpha = 0.3f),
                                            modifier = Modifier.size(16.dp),
                                        )
                                        opt.quality?.let { q ->
                                            Box(
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(4.dp))
                                                    .background(StremioOverlayStrong)
                                                    .padding(horizontal = 4.dp, vertical = 1.dp),
                                            ) {
                                                Text(q.uppercase(), color = StremioPrimaryFg, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                                            }
                                        }
                                        if (isDual) {
                                            Box(
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(4.dp))
                                                    .background(AccentPurple.copy(alpha = 0.25f))
                                                    .padding(horizontal = 4.dp, vertical = 1.dp),
                                            ) {
                                                Text("DUAL AUDIO", color = AccentPurple, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                                            }
                                        }
                                        Text(
                                            text = opt.addonTitle,
                                            color = AccentPurple,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold,
                                        )
                                        Spacer(modifier = Modifier.weight(1f))
                                        if (optTotalBytes > 0) {
                                            Text(
                                                text = "Total: ~${formatBytesHuman(optTotalBytes)}",
                                                color = AccentGreen,
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.Bold,
                                            )
                                        }
                                    }
                                    Text(
                                        text = opt.description ?: opt.cleanDescription ?: opt.name,
                                        color = StremioPrimaryFg,
                                        fontSize = 11.sp,
                                        lineHeight = 14.sp,
                                        maxLines = 3,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            ThemedButton(
                onClick = onConfirm,
                enabled = !confirmation.isLoadingStreams && confirmation.selectedOption != null,
            ) {
                Text(
                    text = if (confirmation.estimatedTotalBytes > 0) {
                        "Download (~${formatBytesHuman(confirmation.estimatedTotalBytes)})"
                    } else {
                        "Download Season"
                    },
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = MutedText)
            }
        },
    )
}
