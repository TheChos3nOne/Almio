package com.stremio.mobile.partysync

object PartySyncDefaults {
    const val DEFAULT_SERVER_URL = "wss://almio-party-sync.almio-partysync.workers.dev"
}

data class PartyPeer(
    val id: String,
    val name: String,
    val isHost: Boolean,
    val buffering: Boolean = false,
    val rttMs: Long? = null,
    val joinedAt: Long = 0L,
)

data class PartyPlaybackState(
    val status: String = "paused",
    val positionMs: Long = 0L,
    val playbackRate: Float = 1.0f,
    val updatedAtServerMs: Long = 0L,
    val resumeAfterBuffer: Boolean = false,
)

data class PartyMediaState(
    val title: String = "Shared Stream",
    val contentType: String? = null,
    val metaId: String? = null,
    val videoId: String? = null,
    val streamHash: String? = null,
    val fileIdx: Int? = null,
    val fileName: String? = null,
    val streamUrl: String? = null,
    val streamName: String? = null,
    val detailPath: String? = null,
    val playerPath: String? = null,
    val isDebridSanitized: Boolean = false,
) {
    fun identityKey(): String = PartySyncMediaSanitizer.mediaIdentityKey(this)
}

data class PartyRoomState(
    val code: String,
    val hostId: String,
    val selfId: String?,
    val isHost: Boolean,
    val hostOnlyControl: Boolean = false,
    val seq: Long = 0L,
    val lastActorId: String? = null,
    val lastEventKind: String? = null,
    val serverTime: Long = 0L,
    val media: PartyMediaState? = null,
    val playback: PartyPlaybackState = PartyPlaybackState(),
    val peers: List<PartyPeer> = emptyList(),
)

data class PartyChatMessage(
    val id: String,
    val senderId: String,
    val senderName: String,
    val isHost: Boolean,
    val text: String,
    val serverTime: Long,
)

data class PartyUiState(
    val connected: Boolean = false,
    val connecting: Boolean = false,
    val serverUrl: String = PartySyncDefaults.DEFAULT_SERVER_URL,
    val displayName: String = "",
    val room: PartyRoomState? = null,
    val rttMs: Long? = null,
    val clockOffsetMs: Long = 0L,
    val chatMessages: List<PartyChatMessage> = emptyList(),
    val unreadChatCount: Int = 0,
    val isSheetOpen: Boolean = false,
    val isChatPopupOpen: Boolean = false,
    val error: String? = null,
    val bannerNotice: String? = null,
    val activeSyncModeLabel: String? = null,
) {
    val inRoom: Boolean get() = room != null
    val isHost: Boolean get() = room?.isHost == true
    val hostOnlyControl: Boolean get() = room?.hostOnlyControl == true
    val isGuestLocked: Boolean get() = room != null && room.hostOnlyControl && !room.isHost
}
