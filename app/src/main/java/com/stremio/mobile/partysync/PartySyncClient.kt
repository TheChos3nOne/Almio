package com.stremio.mobile.partysync

import android.content.Context
import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToLong

sealed class PartyClientEvent {
    data class RoomChanged(
        val room: PartyRoomState?,
        val noticeKind: String?,
        val noticeActorId: String?,
        val noticeActorName: String?,
        val noticeText: String?,
    ) : PartyClientEvent()

    data class RoomJoined(val room: PartyRoomState) : PartyClientEvent()

    data class SyncTick(
        val playback: PartyPlaybackState,
        val seq: Long,
    ) : PartyClientEvent()

    data class ChatReceived(val message: PartyChatMessage) : PartyClientEvent()
    data class ErrorMessage(val message: String, val code: String? = null) : PartyClientEvent()
    data class ClockSync(val rttMs: Long, val clockOffsetMs: Long) : PartyClientEvent()
    data class ConnectionChanged(val connected: Boolean, val connecting: Boolean) : PartyClientEvent()
}

class PartySyncClient(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val okHttp = OkHttpClient.Builder()
        .pingInterval(25, TimeUnit.SECONDS)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val _events = MutableSharedFlow<PartyClientEvent>(extraBufferCapacity = 64)
    val events: SharedFlow<PartyClientEvent> = _events.asSharedFlow()

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private val _connecting = MutableStateFlow(false)
    val connecting: StateFlow<Boolean> = _connecting.asStateFlow()

    var serverUrl: String = loadServerUrl()
        private set
    var displayName: String = loadDisplayName()
        private set

    @Volatile
    var room: PartyRoomState? = null
        private set
    @Volatile
    var clientId: String? = null
        private set
    @Volatile
    var rttMs: Long? = null
        private set
    @Volatile
    var clockOffsetMs: Long = 0L
        private set

    @Volatile
    private var socket: WebSocket? = null
    @Volatile
    private var activeSocketKey: String? = null
    @Volatile
    private var welcomeDeferred: CompletableDeferred<String>? = null
    private val clientToken: String = UUID.randomUUID().toString()
    @Volatile
    private var wantedRoomCode: String? = null
    @Volatile
    private var wantedCreate = false
    @Volatile
    private var isManualDisconnect = false
    private var reconnectJob: Job? = null
    private var pingJob: Job? = null
    private var lastPingSentAt = 0L
    private var reconnectAttempts = 0
    private val pendingPlaybackOps = AtomicInteger(0)
    @Volatile
    private var pendingOpExpiresAtMs = 0L
    private val clockSamples = mutableListOf<ClockSample>()
    @Volatile
    private var hasClockSample = false

    fun updateServerUrl(rawUrl: String): String {
        val normalized = normalizeServerUrl(rawUrl)
        val changed = normalized != serverUrl
        serverUrl = normalized
        prefs.edit().putString(KEY_SERVER_URL, normalized).apply()
        if (changed && (socket != null || room != null)) {
            disconnect()
        }
        return normalized
    }

    fun resetServerUrl(): String = updateServerUrl(PartySyncDefaults.DEFAULT_SERVER_URL)

    fun updateDisplayName(rawName: String): String {
        val clean = rawName.trim().replace(Regex("\\s+"), " ").take(24)
            .ifEmpty { "Mobile Guest" }
        displayName = clean
        prefs.edit().putString(KEY_DISPLAY_NAME, clean).apply()
        if (_connected.value) {
            sendJson(JSONObject().apply {
                put("type", "update_name")
                put("name", clean)
            })
        }
        return clean
    }

    fun estimateServerNowMs(): Long = System.currentTimeMillis() + clockOffsetMs

    fun hasPendingPlaybackOps(nowMs: Long = System.currentTimeMillis()): Boolean =
        pendingPlaybackOps.get() > 0 && nowMs < pendingOpExpiresAtMs

    private fun markPendingPlaybackOp() {
        pendingPlaybackOps.incrementAndGet()
        pendingOpExpiresAtMs = System.currentTimeMillis() + pendingOpTimeoutMs(rttMs)
    }

    private fun clearPendingPlaybackOps() {
        pendingPlaybackOps.set(0)
        pendingOpExpiresAtMs = 0L
    }

    suspend fun createRoom(name: String? = null) {
        reconnectJob?.cancel()
        reconnectJob = null
        reconnectAttempts = 0
        val resolvedName = name?.let { updateDisplayName(it) } ?: displayName
        wantedRoomCode = null
        wantedCreate = true
        isManualDisconnect = false
        ensureConnected(targetRoomCode = null)
        sendJson(JSONObject().apply {
            put("type", "create_room")
            put("name", resolvedName)
            put("clientToken", clientToken)
        })
    }

    suspend fun joinRoom(rawCode: String, name: String? = null) {
        reconnectJob?.cancel()
        reconnectJob = null
        reconnectAttempts = 0
        val code = normalizeRoomCode(rawCode)
        require(code.length == 6) { "Enter a valid 6-character party code." }
        val resolvedName = name?.let { updateDisplayName(it) } ?: displayName
        wantedRoomCode = code
        wantedCreate = false
        isManualDisconnect = false
        ensureConnected(targetRoomCode = code)
        sendJson(JSONObject().apply {
            put("type", "join_room")
            put("code", code)
            put("name", resolvedName)
            put("clientToken", clientToken)
        })
    }

    fun leaveRoom() {
        wantedRoomCode = null
        wantedCreate = false
        clearPendingPlaybackOps()
        if (_connected.value) {
            sendJson(JSONObject().apply { put("type", "leave_room") })
        }
        room = null
        _events.tryEmit(PartyClientEvent.RoomChanged(null, null, null, null, null))
        disconnect()
    }

    fun disconnect() {
        isManualDisconnect = true
        wantedRoomCode = null
        wantedCreate = false
        reconnectAttempts = 0
        clearPendingPlaybackOps()
        synchronized(clockSamples) {
            clockSamples.clear()
            hasClockSample = false
        }
        reconnectJob?.cancel()
        reconnectJob = null
        pingJob?.cancel()
        pingJob = null
        closeSocketSilently()
        _connected.value = false
        _connecting.value = false
        clientId = null
        if (room != null) {
            room = null
            _events.tryEmit(PartyClientEvent.RoomChanged(null, null, null, null, null))
        }
        _events.tryEmit(PartyClientEvent.ConnectionChanged(connected = false, connecting = false))
    }

    fun sendMediaChange(
        media: PartyMediaState,
        initialStatus: String? = null,
        initialPositionMs: Long? = null,
        initialPlaybackRate: Float? = null,
    ) {
        if (!_connected.value || room == null) return
        val mediaJson = JSONObject().apply {
            media.playerPath?.let { put("playerPath", it) }
            put("title", media.title)
            media.contentType?.let { put("contentType", it) }
            media.metaId?.let { put("metaId", it) }
            media.videoId?.let { put("videoId", it) }
            media.streamHash?.let { put("streamHash", it) }
            media.fileIdx?.let { put("fileIdx", it) }
            media.fileName?.let { put("fileName", it) }
            media.streamUrl?.let { put("streamUrl", it) }
            media.streamName?.let { put("streamName", it) }
            media.detailPath?.let { put("detailPath", it) }
            put("isDebridSanitized", media.isDebridSanitized)
            initialStatus?.let { put("initialStatus", it) }
            initialPositionMs?.let { put("initialPositionMs", it.coerceAtLeast(0L)) }
            initialPlaybackRate?.let { put("initialPlaybackRate", it) }
        }
        sendJson(JSONObject().apply {
            put("type", "media_change")
            put("media", mediaJson)
        })
    }

    fun sendMediaClear() {
        if (!_connected.value || room?.isHost != true) return
        sendJson(JSONObject().apply {
            put("type", "media_change")
            put("media", JSONObject.NULL)
        })
    }

    fun sendPlaybackEvent(action: String, positionMs: Long? = null, playbackRate: Float? = null) {
        if (!_connected.value || room == null) return
        val sent = sendJson(JSONObject().apply {
            put("type", "playback_event")
            put("action", action)
            positionMs?.let { put("positionMs", it.coerceAtLeast(0L)) }
            playbackRate?.let { put("playbackRate", it.toDouble()) }
        })
        if (sent && action != "heartbeat") {
            markPendingPlaybackOp()
        }
    }

    fun sendBufferState(buffering: Boolean, positionMs: Long? = null) {
        if (!_connected.value || room == null) return
        sendJson(JSONObject().apply {
            put("type", "buffer_state")
            put("buffering", buffering)
            positionMs?.let { put("positionMs", it.coerceAtLeast(0L)) }
        })
    }

    fun forceSync(positionMs: Long?, status: String?, playbackRate: Float?) {
        if (!_connected.value || room == null) return
        sendJson(JSONObject().apply {
            put("type", "force_sync")
            positionMs?.let { put("positionMs", it.coerceAtLeast(0L)) }
            status?.let { put("status", it) }
            playbackRate?.let { put("playbackRate", it.toDouble()) }
        })
    }

    fun setHostOnlyControl(enabled: Boolean) {
        if (!_connected.value || room == null) return
        sendJson(JSONObject().apply {
            put("type", "set_room_options")
            put("hostOnlyControl", enabled)
        })
    }

    fun transferHost(targetPeerId: String) {
        val currentRoom = room ?: return
        if (!_connected.value || !currentRoom.isHost) return
        if (targetPeerId.isBlank() || targetPeerId == currentRoom.selfId) return
        sendJson(JSONObject().apply {
            put("type", "transfer_host")
            put("targetId", targetPeerId)
        })
    }

    fun sendChat(text: String) {
        val clean = text.trim()
        if (clean.isEmpty() || !_connected.value || room == null) return
        sendJson(JSONObject().apply {
            put("type", "chat_message")
            put("text", clean.take(400))
        })
    }

    private suspend fun ensureConnected(targetRoomCode: String?) {
        val wsUrl = buildConnectionUrl(serverUrl, targetRoomCode)
        if (_connected.value && socket != null && activeSocketKey == wsUrl) {
            return
        }

        closeSocketSilently()
        val deferred = CompletableDeferred<String>()
        welcomeDeferred = deferred
        activeSocketKey = wsUrl
        _connecting.value = true
        _events.tryEmit(PartyClientEvent.ConnectionChanged(connected = false, connecting = true))

        val request = Request.Builder().url(wsUrl).build()
        val ws = okHttp.newWebSocket(request, SocketListener(wsUrl, deferred))
        socket = ws

        try {
            withTimeout(10_000L) {
                deferred.await()
            }
        } catch (t: Throwable) {
            if (socket === ws) {
                closeSocketSilently()
                _connecting.value = false
                _events.tryEmit(PartyClientEvent.ConnectionChanged(connected = false, connecting = false))
            } else {
                runCatching { ws.close(1000, "Connect timeout") }
            }
            throw t
        }
    }

    private fun closeSocketSilently() {
        val old = socket
        socket = null
        activeSocketKey = null
        welcomeDeferred?.cancel()
        welcomeDeferred = null
        runCatching { old?.close(1000, "Replacing socket") }
    }

    private fun sendJson(obj: JSONObject): Boolean {
        val ws = socket ?: return false
        return ws.send(obj.toString())
    }

    private fun startPingLoop() {
        pingJob?.cancel()
        pingJob = scope.launch {
            measurePing()
            delay(160)
            measurePing()
            delay(160)
            measurePing()
            while (_connected.value) {
                delay(10_000L)
                if (_connected.value) measurePing()
            }
        }
    }

    private fun measurePing() {
        val now = System.currentTimeMillis()
        lastPingSentAt = now
        sendJson(JSONObject().apply {
            put("type", "ping")
            put("clientTime", now)
            rttMs?.let { put("rttMs", it) }
        })
    }

    private fun scheduleReconnectIfNeeded() {
        if (isManualDisconnect) return
        if (wantedRoomCode == null) return
        if (reconnectJob?.isActive == true) return
        reconnectJob = scope.launch {
            while (!isManualDisconnect) {
                val codeToRejoin = wantedRoomCode ?: return@launch
                val delayMs = RECONNECT_DELAYS_MS[reconnectAttempts.coerceAtMost(RECONNECT_DELAYS_MS.lastIndex)]
                reconnectAttempts += 1
                delay(delayMs)
                if (isManualDisconnect || wantedRoomCode != codeToRejoin) return@launch
                val ok = runCatching {
                    ensureConnected(codeToRejoin)
                    sendJson(JSONObject().apply {
                        put("type", "join_room")
                        put("code", codeToRejoin)
                        put("name", displayName)
                        put("clientToken", clientToken)
                    })
                }.onFailure { err ->
                    Timber.w(err, "PartySync reconnect attempt failed")
                }.getOrDefault(false)
                if (ok) return@launch
            }
        }
    }

    private fun handleIncomingMessage(text: String) {
        val obj = runCatching { JSONObject(text) }.getOrNull() ?: return
        when (obj.optString("type")) {
            "welcome" -> {
                val id = obj.optString("clientId").takeIf { it.isNotEmpty() } ?: return
                clientId = id
                reconnectAttempts = 0
                _connected.value = true
                _connecting.value = false
                welcomeDeferred?.complete(id)
                _events.tryEmit(PartyClientEvent.ConnectionChanged(connected = true, connecting = false))
                startPingLoop()
            }

            "pong" -> {
                val now = System.currentTimeMillis()
                val sentAt = obj.optLong("clientTime", lastPingSentAt)
                val serverTime = obj.optLong("serverTime", now)
                val sampleRtt = (now - sentAt).coerceIn(0L, 10_000L)
                val sampleOffset = (serverTime + sampleRtt / 2L) - now
                rttMs = rttMs?.let { prev -> ((prev * 0.6) + (sampleRtt * 0.4)).roundToLong() } ?: sampleRtt
                val nextOffset = synchronized(clockSamples) {
                    val updated = updateClockOffset(
                        samples = clockSamples,
                        currentOffsetMs = clockOffsetMs,
                        hasClockSample = hasClockSample,
                        sampleRttMs = sampleRtt,
                        sampleOffsetMs = sampleOffset,
                        nowMs = now,
                    )
                    hasClockSample = true
                    updated
                }
                clockOffsetMs = nextOffset
                _events.tryEmit(PartyClientEvent.ClockSync(rttMs ?: sampleRtt, nextOffset))
            }

            "room_created", "room_joined", "room_state" -> {
                val msgType = obj.optString("type")
                val roomJson = obj.optJSONObject("room") ?: return
                val parsed = parseRoom(roomJson)
                if (msgType == "room_created" || msgType == "room_joined") {
                    clearPendingPlaybackOps()
                } else if (parsed.lastEventKind == "force_sync") {
                    clearPendingPlaybackOps()
                } else if (
                    parsed.lastActorId != null &&
                    parsed.lastActorId == parsed.selfId &&
                    parsed.lastEventKind in PLAYBACK_OP_KINDS
                ) {
                    if (pendingPlaybackOps.updateAndGet { (it - 1).coerceAtLeast(0) } == 0) {
                        pendingOpExpiresAtMs = 0L
                    }
                }
                room = parsed
                if (parsed.code.isNotEmpty()) {
                    wantedRoomCode = parsed.code
                    wantedCreate = false
                }
                if (msgType == "room_joined") {
                    _events.tryEmit(PartyClientEvent.RoomJoined(parsed))
                }
                val notice = obj.optJSONObject("notice")
                _events.tryEmit(
                    PartyClientEvent.RoomChanged(
                        room = parsed,
                        noticeKind = notice?.optNullableString("kind"),
                        noticeActorId = notice?.optNullableString("actorId"),
                        noticeActorName = notice?.optNullableString("actorName"),
                        noticeText = notice?.optNullableString("text"),
                    ),
                )
            }

            "sync_tick" -> {
                if (hasPendingPlaybackOps()) return
                val playbackJson = obj.optJSONObject("playback") ?: return
                val playback = parsePlayback(playbackJson)
                val seq = obj.optLong("seq", room?.seq ?: 0L)
                room = room?.copy(seq = seq, playback = playback)
                _events.tryEmit(PartyClientEvent.SyncTick(playback, seq))
            }

            "room_left" -> {
                clearPendingPlaybackOps()
                wantedRoomCode = null
                room = null
                _events.tryEmit(PartyClientEvent.RoomChanged(null, null, null, null, null))
            }

            "chat_message" -> {
                val chat = PartyChatMessage(
                    id = obj.optString("id"),
                    senderId = obj.optString("senderId"),
                    senderName = obj.optString("senderName", "Guest"),
                    isHost = obj.optBoolean("isHost", false),
                    text = obj.optString("text"),
                    serverTime = obj.optLong("serverTime", System.currentTimeMillis()),
                )
                if (chat.text.isNotEmpty()) {
                    _events.tryEmit(PartyClientEvent.ChatReceived(chat))
                }
            }

            "error" -> {
                clearPendingPlaybackOps()
                val code = obj.optString("code")
                if (code == "ROOM_NOT_FOUND") {
                    wantedRoomCode = null
                    if (room != null) {
                        room = null
                        _events.tryEmit(PartyClientEvent.RoomChanged(null, null, null, null, null))
                    }
                }
                val msg = obj.optString("message").ifBlank { "PartySync error" }
                _events.tryEmit(PartyClientEvent.ErrorMessage(msg, code.ifBlank { null }))
            }
        }
    }

    private fun parseRoom(obj: JSONObject): PartyRoomState {
        val peersArr = obj.optJSONArray("peers") ?: JSONArray()
        val peers = buildList(peersArr.length()) {
            for (i in 0 until peersArr.length()) {
                val p = peersArr.optJSONObject(i) ?: continue
                add(
                    PartyPeer(
                        id = p.optString("id"),
                        name = p.optString("name", "Guest"),
                        isHost = p.optBoolean("isHost", false),
                        buffering = p.optBoolean("buffering", false),
                        rttMs = if (p.isNull("rttMs")) null else p.optLong("rttMs"),
                        joinedAt = p.optLong("joinedAt", 0L),
                    ),
                )
            }
        }
        val media = obj.optJSONObject("media")?.let { parseMedia(it) }
        val playback = obj.optJSONObject("playback")?.let { parsePlayback(it) } ?: PartyPlaybackState()
        return PartyRoomState(
            code = obj.optString("code"),
            hostId = obj.optString("hostId"),
            selfId = obj.optNullableString("selfId"),
            isHost = obj.optBoolean("isHost", false),
            hostOnlyControl = obj.optBoolean("hostOnlyControl", false),
            seq = obj.optLong("seq", 0L),
            lastActorId = obj.optNullableString("lastActorId"),
            lastEventKind = obj.optNullableString("lastEventKind"),
            serverTime = obj.optLong("serverTime", System.currentTimeMillis()),
            media = media,
            playback = playback,
            peers = peers,
        )
    }

    private fun parseMedia(obj: JSONObject): PartyMediaState {
        return PartyMediaState(
            title = obj.optString("title", "Shared Stream"),
            contentType = obj.optNullableString("contentType"),
            metaId = obj.optNullableString("metaId"),
            videoId = obj.optNullableString("videoId"),
            streamHash = obj.optNullableString("streamHash"),
            fileIdx = if (obj.isNull("fileIdx")) null else obj.optInt("fileIdx"),
            fileName = obj.optNullableString("fileName"),
            streamUrl = obj.optNullableString("streamUrl"),
            streamName = obj.optNullableString("streamName"),
            detailPath = obj.optNullableString("detailPath"),
            playerPath = obj.optNullableString("playerPath"),
            isDebridSanitized = obj.optBoolean("isDebridSanitized", false),
        )
    }

    private fun parsePlayback(obj: JSONObject): PartyPlaybackState {
        val rawRate = obj.optDouble("playbackRate", 1.0).toFloat()
        val safeRate = if (rawRate.isFinite() && rawRate > 0f && rawRate <= 4f) rawRate else 1.0f
        return PartyPlaybackState(
            status = obj.optString("status", "paused"),
            positionMs = obj.optLong("positionMs", 0L).coerceAtLeast(0L),
            playbackRate = safeRate,
            updatedAtServerMs = obj.optLong("updatedAtServerMs", System.currentTimeMillis()),
            resumeAfterBuffer = obj.optBoolean("resumeAfterBuffer", false),
        )
    }

    private inner class SocketListener(
        private val url: String,
        private val deferred: CompletableDeferred<String>,
    ) : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            if (socket !== webSocket) return
            handleIncomingMessage(text)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, reason)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (socket !== webSocket) return
            socket = null
            activeSocketKey = null
            clearPendingPlaybackOps()
            _connected.value = false
            _connecting.value = false
            pingJob?.cancel()
            pingJob = null
            if (!deferred.isCompleted) {
                deferred.completeExceptionally(IllegalStateException("WebSocket closed before welcome: $reason"))
            }
            _events.tryEmit(PartyClientEvent.ConnectionChanged(connected = false, connecting = false))
            if (code != 1000 && !isManualDisconnect && wantedRoomCode != null) {
                scheduleReconnectIfNeeded()
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (socket !== webSocket) return
            Timber.w(t, "PartySync WebSocket failure on %s", url)
            socket = null
            activeSocketKey = null
            clearPendingPlaybackOps()
            _connected.value = false
            _connecting.value = false
            pingJob?.cancel()
            pingJob = null
            if (!deferred.isCompleted) {
                deferred.completeExceptionally(t)
            }
            _events.tryEmit(PartyClientEvent.ConnectionChanged(connected = false, connecting = false))
            _events.tryEmit(
                PartyClientEvent.ErrorMessage(
                    t.message?.takeIf { it.isNotBlank() } ?: "Could not reach PartySync server",
                ),
            )
            if (!isManualDisconnect && wantedRoomCode != null) {
                scheduleReconnectIfNeeded()
            }
        }
    }

    private fun loadServerUrl(): String {
        val saved = prefs.getString(KEY_SERVER_URL, null)
        return normalizeServerUrl(saved ?: PartySyncDefaults.DEFAULT_SERVER_URL)
    }

    private fun loadDisplayName(): String {
        val saved = prefs.getString(KEY_DISPLAY_NAME, null)?.trim()
        if (!saved.isNullOrEmpty()) return saved
        return android.os.Build.MODEL?.takeIf { it.isNotBlank() }?.take(24) ?: "Mobile Viewer"
    }

    internal data class ClockSample(
        val rttMs: Long,
        val offsetMs: Long,
        val timestampMs: Long,
    )

    companion object {
        private const val PREFS_NAME = "almio_partysync_prefs"
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_DISPLAY_NAME = "display_name"
        private const val PENDING_OP_TIMEOUT_MS = 2500L
        private const val CLOCK_SAMPLE_MAX_AGE_MS = 120_000L
        private const val CLOCK_SAMPLE_WINDOW = 8
        private val RECONNECT_DELAYS_MS = longArrayOf(600L, 1500L, 2500L)
        private val PLAYBACK_OP_KINDS = setOf("play", "pause", "seek", "rate")

        internal fun pendingOpTimeoutMs(rttMs: Long?): Long {
            val safe = (rttMs ?: 0L).coerceIn(0L, 3000L)
            return (safe * 3L + 1200L).coerceIn(PENDING_OP_TIMEOUT_MS, 8000L)
        }

        internal fun updateClockOffset(
            samples: MutableList<ClockSample>,
            currentOffsetMs: Long,
            hasClockSample: Boolean,
            sampleRttMs: Long,
            sampleOffsetMs: Long,
            nowMs: Long,
        ): Long {
            samples.removeAll { (nowMs - it.timestampMs) > CLOCK_SAMPLE_MAX_AGE_MS }
            val prevBestRtt = samples.minOfOrNull { it.rttMs } ?: Long.MAX_VALUE
            samples.add(ClockSample(sampleRttMs, sampleOffsetMs, nowMs))
            while (samples.size > CLOCK_SAMPLE_WINDOW) {
                samples.removeAt(0)
            }
            val best = samples.minWith(
                compareBy<ClockSample> { it.rttMs }.thenByDescending { it.timestampMs },
            )
            if (!hasClockSample) {
                return best.offsetMs
            }
            if (sampleRttMs > (best.rttMs * 1.35).toLong() + 40L) {
                return currentOffsetMs
            }
            return if (sampleRttMs <= prevBestRtt) {
                (currentOffsetMs * 0.5 + best.offsetMs * 0.5).roundToLong()
            } else {
                (currentOffsetMs * 0.75 + best.offsetMs * 0.25).roundToLong()
            }
        }

        fun normalizeRoomCode(raw: String): String {
            return raw.uppercase().replace(Regex("[^2-9A-Z]"), "").take(6)
        }

        fun normalizeServerUrl(raw: String): String {
            val trimmed = raw.trim().trimEnd('/')
            if (trimmed.isEmpty()) return PartySyncDefaults.DEFAULT_SERVER_URL
            return when {
                trimmed.startsWith("https://", ignoreCase = true) -> "wss://" + trimmed.substring(8)
                trimmed.startsWith("http://", ignoreCase = true) -> "ws://" + trimmed.substring(7)
                trimmed.startsWith("wss://", ignoreCase = true) || trimmed.startsWith("ws://", ignoreCase = true) -> trimmed
                else -> "wss://$trimmed"
            }
        }

        fun buildConnectionUrl(baseUrl: String, roomCode: String?): String {
            val normalizedBase = normalizeServerUrl(baseUrl)
            val sep = if ('?' in normalizedBase) '&' else '?'
            return if (roomCode.isNullOrBlank()) {
                "$normalizedBase${sep}action=create"
            } else {
                "$normalizedBase${sep}room=${normalizeRoomCode(roomCode)}"
            }
        }

        private fun JSONObject.optNullableString(key: String): String? {
            if (!has(key) || isNull(key)) return null
            return optString(key).takeIf { it.isNotEmpty() && it != "null" }
        }
    }
}
