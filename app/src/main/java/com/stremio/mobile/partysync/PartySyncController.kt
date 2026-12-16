package com.stremio.mobile.partysync

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import com.stremio.mobile.player.PlaybackManager
import com.stremio.mobile.player.Player
import com.stremio.mobile.player.PlayerRuntimeState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

class PartySyncController(
    context: Context,
    private val playbackManager: PlaybackManager,
) {
    private val client = PartySyncClient(context.applicationContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _uiState = MutableStateFlow(
        PartyUiState(
            serverUrl = client.serverUrl,
            displayName = client.displayName,
        ),
    )
    val uiState: StateFlow<PartyUiState> = _uiState.asStateFlow()

    private val _guestMediaLoadRequests = MutableSharedFlow<PartyMediaState>(extraBufferCapacity = 8)
    val guestMediaLoadRequests: SharedFlow<PartyMediaState> = _guestMediaLoadRequests.asSharedFlow()

    private val _guestExitPlayerRequests = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val guestExitPlayerRequests: SharedFlow<String> = _guestExitPlayerRequests.asSharedFlow()

    private var isPlayerOpen = false
    private var observedPlayer: Player? = null
    private var playerObserverJob: Job? = null
    private var heartbeatJob: Job? = null
    private var postLoadAlignJob: Job? = null
    private var bannerDismissJob: Job? = null
    private var bufferDebounceJob: Job? = null

    private var suppressOutgoingUntilMs = 0L
    private var guestStartupGuardUntilMs = 0L
    private var lastAppliedSeq: Long? = null
    private var lastSentBufferState: Boolean? = null
    private var lastGuestAutoLoadKey: String? = null
    private var lastHostBroadcastKey: String? = null
    private var activeMedia: PartyMediaState? = null
    private var initialPlayAdoptedKey: String? = null
    private var wasPlayingSnapshot = false
    private var pausedPositionMs = 0L
    private var activeNudgeRate: Float? = null
    private var lastHardSeekAtMs = 0L
    private var startupGraceAppliedKey: String? = null
    private var prevIsHost = false

    init {
        scope.launch {
            client.events.collect { event ->
                when (event) {
                    is PartyClientEvent.ConnectionChanged -> {
                        _uiState.update {
                            it.copy(
                                connected = event.connected,
                                connecting = event.connecting,
                            )
                        }
                    }

                    is PartyClientEvent.ClockSync -> {
                        _uiState.update {
                            it.copy(
                                rttMs = event.rttMs,
                                clockOffsetMs = event.clockOffsetMs,
                            )
                        }
                    }

                    is PartyClientEvent.ErrorMessage -> {
                        _uiState.update { it.copy(error = event.message) }
                        showBanner(event.message, 3500L)
                        if (event.code == "HOST_ONLY" && isPlayerOpen) {
                            client.room?.let { applyRemotePlayback(it.playback, isHardSync = true) }
                        }
                    }

                    is PartyClientEvent.ChatReceived -> {
                        val isFromOther = event.message.senderId != client.clientId
                        val isChatVisible = _uiState.value.isSheetOpen || _uiState.value.isChatPopupOpen
                        val isUnread = !isChatVisible && isFromOther
                        _uiState.update { state ->
                            state.copy(
                                chatMessages = (state.chatMessages + event.message).takeLast(100),
                                unreadChatCount = if (isUnread) state.unreadChatCount + 1 else state.unreadChatCount,
                            )
                        }
                        if (!isChatVisible && (isFromOther || isPlayerOpen)) {
                            showBanner("${event.message.senderName}: ${event.message.text}", 4000L)
                        }
                    }

                    is PartyClientEvent.RoomChanged -> {
                        onRoomChanged(event)
                    }

                    is PartyClientEvent.RoomJoined -> {
                        onRoomJoined(event.room)
                    }

                    is PartyClientEvent.SyncTick -> {
                        val currentRoom = client.room
                        if (currentRoom != null) {
                            _uiState.update { it.copy(room = currentRoom) }
                            val isBufferingLocally = lastSentBufferState == true ||
                                playbackManager.getPlayer()?.runtimeState?.value?.isBuffering == true
                            if (isPlayerOpen && !currentRoom.isHost && !isBufferingLocally) {
                                applyRemotePlayback(event.playback, isHardSync = false)
                            }
                        }
                    }
                }
            }
        }
    }

    fun isInRoom(): Boolean = _uiState.value.inRoom

    fun isHostInRoom(): Boolean = _uiState.value.isHost

    fun canControlPlayback(): Boolean = !_uiState.value.isGuestLocked

    fun openSheet() {
        _uiState.update { it.copy(isSheetOpen = true, isChatPopupOpen = false, unreadChatCount = 0) }
    }

    fun closeSheet() {
        _uiState.update { it.copy(isSheetOpen = false) }
    }

    fun openChatPopup() {
        if (!isInRoom()) return
        _uiState.update { it.copy(isChatPopupOpen = true, isSheetOpen = false, unreadChatCount = 0) }
    }

    fun closeChatPopup() {
        _uiState.update { it.copy(isChatPopupOpen = false) }
    }

    fun toggleChatPopup() {
        if (!isInRoom()) return
        _uiState.update { state ->
            val next = !state.isChatPopupOpen
            state.copy(
                isChatPopupOpen = next,
                isSheetOpen = if (next) false else state.isSheetOpen,
                unreadChatCount = if (next) 0 else state.unreadChatCount,
            )
        }
    }

    fun updateDisplayName(name: String) {
        val updated = client.updateDisplayName(name)
        _uiState.update { it.copy(displayName = updated) }
    }

    fun updateServerUrl(url: String) {
        val updated = client.updateServerUrl(url)
        _uiState.update { it.copy(serverUrl = updated, error = null) }
    }

    fun resetServerUrl() {
        val reset = client.resetServerUrl()
        _uiState.update { it.copy(serverUrl = reset, error = null) }
    }

    fun createRoom(name: String? = null) {
        scope.launch {
            _uiState.update { it.copy(error = null, connecting = true) }
            runCatching { client.createRoom(name) }
                .onFailure { err ->
                    val msg = err.message ?: "Could not connect to PartySync server"
                    _uiState.update { it.copy(connecting = false, error = msg) }
                }
        }
    }

    fun joinRoom(code: String, name: String? = null) {
        scope.launch {
            _uiState.update { it.copy(error = null, connecting = true) }
            runCatching { client.joinRoom(code, name) }
                .onFailure { err ->
                    val msg = err.message ?: "Could not join room"
                    _uiState.update { it.copy(connecting = false, error = msg) }
                }
        }
    }

    fun leaveRoom() {
        if (activeNudgeRate != null) {
            playbackManager.getPlayer()?.setPlaybackSpeed(1.0f)
        }
        client.leaveRoom()
        resetRoomSessionState()
    }

    fun sendChat(text: String) {
        client.sendChat(text)
    }

    fun setHostOnlyControl(enabled: Boolean) {
        if (!isHostInRoom()) return
        client.setHostOnlyControl(enabled)
    }

    fun transferHost(targetPeerId: String) {
        if (!isHostInRoom()) return
        client.transferHost(targetPeerId)
    }

    fun forceSyncFromHost() {
        val room = client.room ?: return
        if (!room.isHost) return
        if (room.media == null) {
            activeMedia?.let { broadcastHostMedia(it) }
        }
        val runtime = playbackManager.getPlayer()?.runtimeState?.value
        val pos = runtime?.positionMs ?: pausedPositionMs
        val status = if (runtime?.isPlaying == true) "playing" else "paused"
        val rate = effectivePlaybackRate(runtime?.speed)
        client.forceSync(pos, status, rate)
        showBanner("Synced everyone to your timestamp", 2200L)
    }

    private fun effectivePlaybackRate(reportedSpeed: Float? = null): Float {
        if (activeNudgeRate != null) {
            return client.room?.playback?.playbackRate?.coerceIn(0.25f, 4.0f) ?: 1.0f
        }
        val candidate = reportedSpeed ?: playbackManager.getPlayer()?.runtimeState?.value?.speed ?: 1.0f
        return if (candidate.isFinite() && candidate in 0.25f..4.0f) candidate else 1.0f
    }

    fun syncToHostNow() {
        val room = client.room ?: return
        if (room.isHost) return
        val media = room.media
        if (media != null && (!isPlayerOpen || media.identityKey() != lastGuestAutoLoadKey)) {
            closeSheet()
            lastGuestAutoLoadKey = media.identityKey()
            _guestMediaLoadRequests.tryEmit(media)
            return
        }
        applyRemotePlayback(room.playback, isHardSync = true)
        showBanner("Synced to host", 2000L)
    }

    fun showNoticeBanner(message: String, durationMs: Long = 3200L) {
        showBanner(message, durationMs)
    }

    fun setActiveSyncModeLabel(label: String?) {
        _uiState.update { it.copy(activeSyncModeLabel = label) }
    }

    fun setPlayerOpen(open: Boolean) {
        val currentPlayer = if (open) playbackManager.getPlayer() else null
        if (isPlayerOpen == open &&
            (!open || (playerObserverJob?.isActive == true && observedPlayer === currentPlayer))
        ) {
            return
        }
        isPlayerOpen = open
        playerObserverJob?.cancel()
        playerObserverJob = null
        heartbeatJob?.cancel()
        heartbeatJob = null
        postLoadAlignJob?.cancel()
        postLoadAlignJob = null
        bufferDebounceJob?.cancel()
        bufferDebounceJob = null
        lastAppliedSeq = null
        lastSentBufferState = null
        initialPlayAdoptedKey = null
        startupGraceAppliedKey = null
        activeNudgeRate = null
        lastHardSeekAtMs = 0L

        if (!open) {
            observedPlayer = null
            val hadActiveHostStream = client.room?.isHost == true &&
                (client.room?.media != null || activeMedia != null)
            activeMedia = null
            lastHostBroadcastKey = null
            if (isInRoom() && client.room != null) {
                client.sendBufferState(false, null)
                if (hadActiveHostStream) {
                    client.sendMediaClear()
                }
            }
            _uiState.update { it.copy(activeSyncModeLabel = null, isChatPopupOpen = false) }
            return
        }

        val player = currentPlayer ?: return
        observedPlayer = player
        val initialRuntime = player.runtimeState.value
        wasPlayingSnapshot = initialRuntime.isPlaying
        pausedPositionMs = initialRuntime.positionMs

        playerObserverJob = scope.launch {
            player.runtimeState.collectLatest { runtime ->
                onPlayerRuntimeTick(runtime)
            }
        }

        heartbeatJob = scope.launch {
            while (isPlayerOpen) {
                delay(HEARTBEAT_INTERVAL_MS)
                val room = client.room ?: continue
                if (!room.isHost || room.playback.status != "playing") continue
                val runtime = playbackManager.getPlayer()?.runtimeState?.value ?: continue
                if (runtime.isPlaying) {
                    client.sendPlaybackEvent("heartbeat", runtime.positionMs, effectivePlaybackRate(runtime.speed))
                }
            }
        }

        client.room?.let { activeRoom ->
            val switchingHostMedia = activeMedia != null && activeRoom.media?.identityKey() != activeMedia?.identityKey()
            if (activeRoom.isHost && (activeRoom.media == null || switchingHostMedia)) {
                activeMedia?.let { broadcastHostMedia(it) }
            } else {
                onRoomStateForPlayer(activeRoom, isInitial = true)
            }
        }
    }

    fun setActiveMedia(media: PartyMediaState?) {
        activeMedia = media
        if (media != null && client.room?.isHost == true) {
            broadcastHostMedia(media)
        }
        if (media != null && isPlayerOpen && playbackManager.getPlayer() !== observedPlayer) {
            setPlayerOpen(true)
        }
    }

    fun onHostMediaLoaded(
        media: PartyMediaState,
        isPlaying: Boolean,
        positionMs: Long,
        speed: Float,
    ) {
        activeMedia = media
        broadcastHostMedia(
            media = media,
            explicitIsPlaying = isPlaying,
            explicitPositionMs = positionMs,
            explicitSpeed = speed,
        )
    }

    private fun broadcastHostMedia(
        media: PartyMediaState,
        explicitIsPlaying: Boolean? = null,
        explicitPositionMs: Long? = null,
        explicitSpeed: Float? = null,
    ) {
        val room = client.room ?: return
        if (!room.isHost) return
        val key = "${room.code}:${media.identityKey()}"
        if (lastHostBroadcastKey == key && room.media != null) return
        lastHostBroadcastKey = key
        initialPlayAdoptedKey = null
        val runtime = playbackManager.getPlayer()?.runtimeState?.value
        val isPlaying = explicitIsPlaying ?: runtime?.isPlaying ?: playbackManager.state.value.isPlaying
        val positionMs = explicitPositionMs ?: runtime?.positionMs ?: pausedPositionMs
        val speed = explicitSpeed ?: effectivePlaybackRate(runtime?.speed)
        client.sendMediaChange(
            media = media,
            initialStatus = if (isPlaying) "playing" else "paused",
            initialPositionMs = positionMs,
            initialPlaybackRate = speed,
        )
    }

    fun onUserPlayPause(willPause: Boolean, positionMs: Long, speed: Float): Boolean {
        if (!isInRoom()) return true
        if (!canControlPlayback()) {
            showBanner("Host-only playback control is enabled", 2400L)
            return false
        }
        val livePos = if (willPause) {
            playbackManager.getPlayer()?.runtimeState?.value?.positionMs ?: positionMs
        } else {
            positionMs
        }
        if (willPause) {
            pausedPositionMs = livePos
        }
        suppressOutgoingUntilMs = System.currentTimeMillis() + SUPPRESS_OUTGOING_MS
        client.sendPlaybackEvent(
            action = if (willPause) "pause" else "play",
            positionMs = livePos,
            playbackRate = effectivePlaybackRate(speed),
        )
        return true
    }

    fun onUserSeek(targetPosMs: Long, speed: Float): Boolean {
        if (!isInRoom()) return true
        if (!canControlPlayback()) {
            showBanner("Host-only playback control is enabled", 2400L)
            return false
        }
        pausedPositionMs = targetPosMs.coerceAtLeast(0L)
        suppressOutgoingUntilMs = System.currentTimeMillis() + HARD_SEEK_SUPPRESS_MS
        client.sendPlaybackEvent(
            action = "seek",
            positionMs = pausedPositionMs,
            playbackRate = effectivePlaybackRate(speed),
        )
        return true
    }

    fun onUserSpeedChange(nextSpeed: Float, positionMs: Long): Boolean {
        if (!isInRoom()) return true
        if (!canControlPlayback()) {
            showBanner("Host-only playback control is enabled", 2400L)
            return false
        }
        activeNudgeRate = null
        suppressOutgoingUntilMs = System.currentTimeMillis() + SUPPRESS_OUTGOING_MS
        client.sendPlaybackEvent(
            action = "rate",
            positionMs = positionMs,
            playbackRate = nextSpeed,
        )
        return true
    }

    private fun onRoomChanged(event: PartyClientEvent.RoomChanged) {
        val nextRoom = event.room
        _uiState.update { state ->
            if (nextRoom == null) {
                state.copy(
                    room = null,
                    error = null,
                    chatMessages = emptyList(),
                    unreadChatCount = 0,
                    isChatPopupOpen = false,
                    activeSyncModeLabel = null,
                )
            } else {
                state.copy(
                    room = nextRoom,
                    error = null,
                )
            }
        }

        if (nextRoom == null) {
            resetRoomSessionState()
            return
        }

        val kind = event.noticeKind
        val noticeText = event.noticeText
        if (kind == "peer_joined" && event.noticeActorId != nextRoom.selfId) {
            playJoinChime()
        }
        if (!noticeText.isNullOrBlank()) {
            val isPlaybackAction = kind in PLAYBACK_ACTION_BANNER_KINDS
            val isOtherRoomNotice = event.noticeActorId != nextRoom.selfId && kind in NOTICE_BANNER_KINDS
            if (isPlaybackAction || isOtherRoomNotice) {
                val bannerText = if (kind == "seek") {
                    "$noticeText (${formatMediaTime(nextRoom.playback.positionMs)})"
                } else {
                    noticeText
                }
                showBanner(bannerText, 2800L)
            }
        }

        val selfBuffering = nextRoom.peers.firstOrNull { it.id == nextRoom.selfId }?.buffering == true
        if (!selfBuffering && lastSentBufferState == true && kind in BUFFER_RESET_KINDS) {
            lastSentBufferState = false
            bufferDebounceJob?.cancel()
            bufferDebounceJob = null
        }

        val media = nextRoom.media
        if (nextRoom.isHost && media == null && isPlayerOpen) {
            activeMedia?.let { broadcastHostMedia(it) }
        }
        if (!nextRoom.isHost) {
            if (media != null) {
                val mediaKey = media.identityKey()
                if (mediaKey.isNotEmpty() && lastGuestAutoLoadKey != mediaKey) {
                    val alreadyPlayingSameMedia = isPlayerOpen && (
                        activeMedia?.identityKey() == mediaKey ||
                            lastHostBroadcastKey == "${nextRoom.code}:$mediaKey"
                        )
                    lastGuestAutoLoadKey = mediaKey
                    if (!alreadyPlayingSameMedia) {
                        _guestMediaLoadRequests.tryEmit(media)
                    }
                }
            } else {
                lastGuestAutoLoadKey = null
                if (shouldExitGuestPlayer(nextRoom.isHost, isPlayerOpen, media, kind)) {
                    _guestExitPlayerRequests.tryEmit(noticeText?.takeIf { it.isNotBlank() } ?: "Host exited the stream")
                }
            }
        }

        if (!prevIsHost && nextRoom.isHost && activeNudgeRate != null) {
            activeNudgeRate = null
            playbackManager.getPlayer()?.setPlaybackSpeed(nextRoom.playback.playbackRate.coerceIn(0.25f, 4.0f))
        }

        if (isPlayerOpen) {
            val flippedHostToGuest = prevIsHost && !nextRoom.isHost
            if (flippedHostToGuest) {
                lastAppliedSeq = null
            }
            prevIsHost = nextRoom.isHost
            onRoomStateForPlayer(nextRoom, isInitial = lastAppliedSeq == null)
        } else {
            prevIsHost = nextRoom.isHost
        }
    }

    private fun onRoomJoined(joinedRoom: PartyRoomState) {
        lastAppliedSeq = null
        lastSentBufferState = false
        bufferDebounceJob?.cancel()
        bufferDebounceJob = null
        prevIsHost = joinedRoom.isHost
        if (!isPlayerOpen) return
        if (joinedRoom.isHost) {
            val runtime = playbackManager.getPlayer()?.runtimeState?.value
            val remotePlaying = joinedRoom.playback.status == "playing"
            if (runtime != null && runtime.isPlaying != remotePlaying) {
                applyRemotePlayback(joinedRoom.playback, isHardSync = false)
            }
            lastAppliedSeq = joinedRoom.seq
        }
    }

    private fun onRoomStateForPlayer(room: PartyRoomState, isInitial: Boolean) {
        if (lastAppliedSeq == room.seq) return
        lastAppliedSeq = room.seq

        val kind = room.lastEventKind
        if (kind == "options" && !isInitial) return
        val isMembershipEvent = kind == "peer_joined" || kind == "peer_left" || kind == "host_changed"
        if (room.isHost && (kind == "room_created" || isMembershipEvent)) return
        if (!room.isHost && !isInitial && isMembershipEvent) return
        if (room.lastActorId != null &&
            room.lastActorId == room.selfId &&
            kind != "force_sync" &&
            kind != "buffer_ready"
        ) {
            val runtime = playbackManager.getPlayer()?.runtimeState?.value
            val remotePlaying = room.playback.status == "playing"
            if (runtime != null &&
                shouldReconcileSelfEcho(
                    hasPendingOps = client.hasPendingPlaybackOps(),
                    localPlaying = runtime.isPlaying,
                    remotePlaying = remotePlaying,
                    isHost = room.isHost,
                    eventKind = kind,
                )
            ) {
                applyRemotePlayback(room.playback, isHardSync = false)
            }
            return
        }

        val graceKey = "${room.code}:${room.media?.identityKey().orEmpty()}"
        if (isInitial && !room.isHost && startupGraceAppliedKey != graceKey) {
            startupGraceAppliedKey = graceKey
            guestStartupGuardUntilMs = System.currentTimeMillis() + GUEST_STARTUP_GRACE_MS
            suppressOutgoingUntilMs = maxOf(suppressOutgoingUntilMs, guestStartupGuardUntilMs)
            applyRemotePlayback(room.playback, isHardSync = true)
            postLoadAlignJob?.cancel()
            postLoadAlignJob = scope.launch {
                val deadlineMs = System.currentTimeMillis() + 20_000L
                while (isPlayerOpen && System.currentTimeMillis() < deadlineMs) {
                    delay(400L)
                    val rt = playbackManager.getPlayer()?.runtimeState?.value
                    if (rt != null && rt.durationMs > 0L && !rt.isBuffering && lastSentBufferState != true) {
                        val refreshed = client.room?.takeIf { !it.isHost } ?: break
                        applyRemotePlayback(refreshed.playback, isHardSync = refreshed.playback.status != "playing")
                        break
                    }
                }
            }
            return
        }

        applyRemotePlayback(room.playback, isHardSync = isInitial || kind == "force_sync" || kind == "seek")
    }

    private fun onPlayerRuntimeTick(runtime: PlayerRuntimeState) {
        val room = client.room ?: return
        val now = System.currentTimeMillis()

        if (wasPlayingSnapshot && !runtime.isPlaying) {
            pausedPositionMs = runtime.positionMs
        } else if (runtime.isPlaying) {
            pausedPositionMs = runtime.positionMs
        }
        wasPlayingSnapshot = runtime.isPlaying

        if (shouldAdoptHostInitialPlay(
                isHost = room.isHost,
                isPlaying = runtime.isPlaying,
                roomPlaybackStatus = room.playback.status,
                lastEventKind = room.lastEventKind,
                hasMedia = room.media != null,
            )
        ) {
            val media = room.media ?: return
            val adoptKey = "${room.code}:${media.identityKey()}"
            if (initialPlayAdoptedKey != adoptKey) {
                initialPlayAdoptedKey = adoptKey
                suppressOutgoingUntilMs = now + SUPPRESS_OUTGOING_MS
                client.sendPlaybackEvent("play", runtime.positionMs, effectivePlaybackRate(runtime.speed))
            }
        }

        val shouldBuffer = shouldReportBuffering(
            peerCount = room.peers.size,
            roomPlaybackStatus = room.playback.status,
            isBuffering = runtime.isBuffering,
        )
        if (shouldBuffer) {
            if (lastSentBufferState != true && bufferDebounceJob?.isActive != true) {
                bufferDebounceJob = scope.launch {
                    delay(computeAdaptiveThresholds(client.rttMs).bufferDebounceMs)
                    val latest = playbackManager.getPlayer()?.runtimeState?.value
                    val latestRoom = client.room
                    val stillShouldBuffer = latestRoom != null && shouldReportBuffering(
                        peerCount = latestRoom.peers.size,
                        roomPlaybackStatus = latestRoom.playback.status,
                        isBuffering = latest?.isBuffering == true,
                    )
                    if (isPlayerOpen && stillShouldBuffer && lastSentBufferState != true) {
                        lastSentBufferState = true
                        client.sendBufferState(true, latest?.positionMs)
                    }
                }
            }
        } else if (!runtime.isBuffering) {
            bufferDebounceJob?.cancel()
            bufferDebounceJob = null
            if (lastSentBufferState == true) {
                lastSentBufferState = false
                client.sendBufferState(false, runtime.positionMs)
            }
        } else {
            bufferDebounceJob?.cancel()
            bufferDebounceJob = null
        }

        if (_uiState.value.isGuestLocked &&
            now > suppressOutgoingUntilMs &&
            !runtime.isBuffering &&
            lastSentBufferState != true &&
            room.playback.status != "buffering"
        ) {
            val shouldPlay = room.playback.status == "playing"
            if (playbackManager.state.value.isPlaying != shouldPlay) {
                applyRemotePlayback(room.playback, isHardSync = false)
            }
        }
    }

    private fun applyRemotePlayback(playback: PartyPlaybackState, isHardSync: Boolean) {
        val player = playbackManager.getPlayer() ?: return
        val runtime = player.runtimeState.value
        val selfBuffering = lastSentBufferState == true ||
            client.room?.peers?.firstOrNull { it.id == client.room?.selfId }?.buffering == true
        if (playback.status == "buffering" && selfBuffering) return
        val shouldPlay = playback.status == "playing"
        if (!isHardSync && (selfBuffering || runtime.isBuffering) && shouldPlay) return
        val baseRate = playback.playbackRate.coerceIn(0.25f, 4.0f)
        val targetPosMs = PartySyncMediaSanitizer.estimateTargetPositionMs(
            playback = playback,
            serverNowMs = client.estimateServerNowMs(),
        )
        val diffMs = targetPosMs - runtime.positionMs
        val absDiffMs = abs(diffMs)
        val mediaLoaded = !shouldDeferSeekUntilLoaded(runtime.durationMs)

        suppressOutgoingUntilMs = System.currentTimeMillis() + if (isHardSync) HARD_SEEK_SUPPRESS_MS else SUPPRESS_OUTGOING_MS

        if (shouldPlay) {
            val thresholds = computeAdaptiveThresholds(client.rttMs)
            val hardThreshold = if (isHardSync) 250L else thresholds.hardSeekDriftMs
            val isHost = client.room?.isHost == true
            val driftSpeed = computeDriftSpeed(
                isHost = isHost,
                baseRate = baseRate,
                diffMs = diffMs,
                softDriftMs = thresholds.softRateDriftMs,
            )
            val nowMs = System.currentTimeMillis()
            if (mediaLoaded &&
                absDiffMs > hardThreshold &&
                shouldAllowHardSeek(
                    isExplicitSync = isHardSync,
                    nowMs = nowMs,
                    lastHardSeekAtMs = lastHardSeekAtMs,
                    cooldownMs = thresholds.hardSeekCooldownMs,
                )
            ) {
                lastHardSeekAtMs = nowMs
                player.seekToExact(targetPosMs)
                if (abs(runtime.speed - baseRate) > 0.01f || activeNudgeRate != null) {
                    activeNudgeRate = null
                    player.setPlaybackSpeed(baseRate)
                }
            } else if (mediaLoaded && driftSpeed != null) {
                if (abs(runtime.speed - driftSpeed) > 0.01f) {
                    activeNudgeRate = driftSpeed
                    player.setPlaybackSpeed(driftSpeed)
                }
            } else if (activeNudgeRate != null || abs(runtime.speed - baseRate) > 0.01f) {
                activeNudgeRate = null
                player.setPlaybackSpeed(baseRate)
            }

            if (!runtime.isPlaying) {
                playbackManager.play()
            }
        } else {
            if (runtime.isPlaying || playbackManager.state.value.isPlaying) {
                playbackManager.pause()
            }
            pausedPositionMs = playback.positionMs
            val pauseThreshold = if (isHardSync) 100L else PAUSE_ALIGN_DIFF_MS
            if (mediaLoaded && abs(playback.positionMs - runtime.positionMs) > pauseThreshold) {
                lastHardSeekAtMs = System.currentTimeMillis()
                player.seekToExact(playback.positionMs)
            }
            if (activeNudgeRate != null || abs(runtime.speed - baseRate) > 0.01f) {
                activeNudgeRate = null
                player.setPlaybackSpeed(baseRate)
            }
        }
    }

    private fun resetRoomSessionState() {
        postLoadAlignJob?.cancel()
        postLoadAlignJob = null
        bufferDebounceJob?.cancel()
        bufferDebounceJob = null
        lastAppliedSeq = null
        lastSentBufferState = null
        lastGuestAutoLoadKey = null
        lastHostBroadcastKey = null
        initialPlayAdoptedKey = null
        activeNudgeRate = null
        lastHardSeekAtMs = 0L
        startupGraceAppliedKey = null
        prevIsHost = false
    }

    private fun showBanner(text: String, timeoutMs: Long) {
        bannerDismissJob?.cancel()
        _uiState.update { it.copy(bannerNotice = text) }
        bannerDismissJob = scope.launch {
            delay(timeoutMs)
            _uiState.update { if (it.bannerNotice == text) it.copy(bannerNotice = null) else it }
        }
    }

    private fun playJoinChime() {
        scope.launch(Dispatchers.Default) {
            runCatching {
                val sampleRate = 44_100
                val durationMs = 260
                val totalSamples = sampleRate * durationMs / 1000
                val samples = ShortArray(totalSamples)
                val firstEnd = sampleRate * 110 / 1000
                val secondStart = sampleRate * 90 / 1000
                for (i in 0 until totalSamples) {
                    var sum = 0.0
                    if (i < firstEnd) {
                        val t = i.toDouble() / sampleRate
                        val env = ((firstEnd - i).toDouble() / firstEnd).coerceIn(0.0, 1.0)
                        sum += sin(2.0 * PI * 523.25 * t) * env
                    }
                    if (i >= secondStart) {
                        val rel = i - secondStart
                        val rem = (totalSamples - secondStart).coerceAtLeast(1)
                        val t = rel.toDouble() / sampleRate
                        val env = ((rem - rel).toDouble() / rem).coerceIn(0.0, 1.0)
                        sum += sin(2.0 * PI * 659.25 * t) * env
                    }
                    samples[i] = (sum * 0.22 * Short.MAX_VALUE).roundToInt()
                        .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                        .toShort()
                }
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                val format = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
                val track = AudioTrack(
                    attrs,
                    format,
                    samples.size * 2,
                    AudioTrack.MODE_STATIC,
                    AudioManager.AUDIO_SESSION_ID_GENERATE,
                )
                try {
                    track.write(samples, 0, samples.size)
                    track.play()
                    delay(durationMs.toLong() + 80L)
                } finally {
                    runCatching { track.stop() }
                    track.release()
                }
            }
        }
    }

    companion object {
        private const val HEARTBEAT_INTERVAL_MS = 1500L
        private const val SUPPRESS_OUTGOING_MS = 1400L
        private const val HARD_SEEK_SUPPRESS_MS = 2400L
        private const val GUEST_STARTUP_GRACE_MS = 3000L
        private const val HARD_SEEK_DRIFT_MS = 1000L
        private const val SOFT_RATE_DRIFT_MS = 150L
        private const val PAUSE_ALIGN_DIFF_MS = 150L
        private const val BUFFER_TRUE_DEBOUNCE_MS = 450L
        private const val SYNC_TICK_HARD_SEEK_COOLDOWN_MS = 4000L

        private val PLAYBACK_ACTION_BANNER_KINDS = setOf(
            "play",
            "pause",
            "seek",
            "rate",
        )

        private val NOTICE_BANNER_KINDS = setOf(
            "peer_joined",
            "peer_left",
            "host_changed",
            "media_change",
            "media_cleared",
            "buffering",
            "buffer_ready",
            "force_sync",
            "options",
        )

        private val BUFFER_RESET_KINDS = setOf(
            "play",
            "pause",
            "force_sync",
            "buffer_ready",
            "buffer_timeout",
            "media_change",
            "media_cleared",
        )

        internal data class AdaptiveSyncThresholds(
            val hardSeekDriftMs: Long,
            val softRateDriftMs: Long,
            val hardSeekCooldownMs: Long,
            val bufferDebounceMs: Long,
        )

        internal fun computeAdaptiveThresholds(rttMs: Long?): AdaptiveSyncThresholds {
            val safeRtt = (rttMs ?: 0L).coerceIn(0L, 3000L)
            val extraOneWay = (safeRtt / 2L - 100L).coerceAtLeast(0L)
            return AdaptiveSyncThresholds(
                hardSeekDriftMs = (HARD_SEEK_DRIFT_MS + extraOneWay * 3L).coerceAtMost(3000L),
                softRateDriftMs = (SOFT_RATE_DRIFT_MS + extraOneWay).coerceAtMost(600L),
                hardSeekCooldownMs = (SYNC_TICK_HARD_SEEK_COOLDOWN_MS + extraOneWay * 6L).coerceAtMost(10_000L),
                bufferDebounceMs = (BUFFER_TRUE_DEBOUNCE_MS + extraOneWay * 2L).coerceAtMost(1500L),
            )
        }

        internal fun computeDriftSpeed(
            isHost: Boolean,
            baseRate: Float,
            diffMs: Long,
            softDriftMs: Long = SOFT_RATE_DRIFT_MS,
        ): Float? {
            if (isHost) return null
            // Only speed up when slightly behind (diffMs > softDriftMs); never slow down below baseRate
            if (diffMs <= softDriftMs) return null
            return (baseRate + 0.05f).coerceIn(baseRate, 4.0f)
        }

        internal fun formatMediaTime(ms: Long): String {
            if (ms <= 0L) return "0:00"
            val totalSec = ms / 1000L
            val hours = totalSec / 3600L
            val minutes = (totalSec % 3600L) / 60L
            val seconds = totalSec % 60L
            return if (hours > 0L) {
                "%d:%02d:%02d".format(hours, minutes, seconds)
            } else {
                "%d:%02d".format(minutes, seconds)
            }
        }

        internal fun shouldAllowHardSeek(
            isExplicitSync: Boolean,
            nowMs: Long,
            lastHardSeekAtMs: Long,
            cooldownMs: Long = SYNC_TICK_HARD_SEEK_COOLDOWN_MS,
        ): Boolean = isExplicitSync || (nowMs - lastHardSeekAtMs) >= cooldownMs

        internal fun shouldReportBuffering(
            peerCount: Int,
            roomPlaybackStatus: String,
            isBuffering: Boolean,
        ): Boolean = isBuffering &&
            peerCount >= 2 &&
            (roomPlaybackStatus == "playing" || roomPlaybackStatus == "buffering")

        internal fun shouldExitGuestPlayer(
            isHost: Boolean,
            isPlayerOpen: Boolean,
            media: PartyMediaState?,
            noticeKind: String?,
        ): Boolean = !isHost && isPlayerOpen && media == null && noticeKind == "media_cleared"

        internal fun guestSyncActionLabel(
            isPlayerOpen: Boolean,
            hasMedia: Boolean,
        ): String? = when {
            !hasMedia -> null
            isPlayerOpen -> "Sync to Host"
            else -> "Return to Stream"
        }

        internal fun shouldReconcileSelfEcho(
            hasPendingOps: Boolean,
            localPlaying: Boolean,
            remotePlaying: Boolean,
            isHost: Boolean = false,
            eventKind: String? = null,
        ): Boolean = !hasPendingOps &&
            !(isHost && eventKind == "media_change") &&
            localPlaying != remotePlaying

        internal fun shouldAdoptHostInitialPlay(
            isHost: Boolean,
            isPlaying: Boolean,
            roomPlaybackStatus: String,
            lastEventKind: String?,
            hasMedia: Boolean,
        ): Boolean = isHost &&
            isPlaying &&
            roomPlaybackStatus == "paused" &&
            hasMedia &&
            (lastEventKind == "media_change" || lastEventKind == "room_created")

        internal fun shouldDeferSeekUntilLoaded(durationMs: Long): Boolean = durationMs <= 0L
    }
}
