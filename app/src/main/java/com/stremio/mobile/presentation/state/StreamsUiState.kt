package com.stremio.mobile.presentation.state

import com.stremio.mobile.data.model.CatalogItem
import com.stremio.mobile.data.model.EpisodeOption
import com.stremio.mobile.data.model.StreamOption
import com.stremio.mobile.data.model.StreamSortCriterion
import com.stremio.mobile.data.model.parseSizeBytes

data class SeasonDownloadConfirmationState(
    val season: Int,
    val episodesToDownload: List<EpisodeOption>,
    val availableStreams: List<StreamOption> = emptyList(),
    val selectedOption: StreamOption? = null,
    val isLoadingStreams: Boolean = true,
    val freeSpaceBytes: Long = 0L,
    val totalSpaceBytes: Long = 0L,
    val errorMessage: String? = null,
) {
    val episodeCount: Int get() = episodesToDownload.size
    val singleEpisodeBytes: Long
        get() = selectedOption?.size?.let { parseSizeBytes(it) } ?: 0L
    val estimatedTotalBytes: Long
        get() = singleEpisodeBytes * episodeCount
    val hasEnoughSpace: Boolean
        get() = freeSpaceBytes <= 0L || estimatedTotalBytes <= freeSpaceBytes
}

data class StreamsUiState(
    val forItem: CatalogItem? = null,
    val isOpen: Boolean = false,
    val isSeries: Boolean = false,
    val isLoading: Boolean = false,
    val isResolving: Boolean = false,
    val error: String? = null,
    val streams: List<StreamOption> = emptyList(),
    val episodes: List<EpisodeOption> = emptyList(),
    val seasons: List<Int> = emptyList(),
    val selectedSeason: Int? = null,
    val selectedVideoId: String? = null,
    val selectedEpisodeLabel: String? = null,
    val releaseDateLabel: String? = null,
    val selectedProvider: String? = null,
    val sortCriterion: StreamSortCriterion = StreamSortCriterion.DEFAULT,
    val forDownloadMode: Boolean = false,
    val promptTorrentFamilyNotice: Boolean = false,
    val seasonDownloadConfirmation: SeasonDownloadConfirmationState? = null,
    val resolvingDownloadVideoIds: Set<String> = emptySet(),
) {
    /** Series with no episode chosen yet show the episode picker; everything else shows streams. */
    val showingEpisodes: Boolean get() = isSeries && selectedVideoId == null
}
