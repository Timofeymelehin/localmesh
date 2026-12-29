package com.localmesh.messenger.transport

import android.content.Context
import android.util.Log
import com.localmesh.messenger.protocol.TransportType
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
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Internet Relay transport supporting two modes:
 * 1) Public/self-hosted ntfy HTTPS+WSS relay (default: https://ntfy.sh) — works out of the box
 *    on mobile internet and Wi-Fi with store-and-forward for opaque E2EE envelopes.
 * 2) Custom stateless WebSocket relay (ws:// or wss://) using LocalMesh's relay-server protocol.
 */
class RelayTransport(context: Context) : MessageTransport {
    override val type: TransportType = TransportType.RELAY

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _status = MutableStateFlow(TransportStatus.STOPPED)
    override val status: StateFlow<TransportStatus> = _status.asStateFlow()

    private val _discoveredPeers = MutableStateFlow<Map<String, DiscoveredPeer>>(emptyMap())
    override val discoveredPeers: StateFlow<Map<String, DiscoveredPeer>> = _discoveredPeers.asStateFlow()

    private val _incomingPackets = MutableSharedFlow<IncomingPacket>(extraBufferCapacity = 64)
    override val incomingPackets: SharedFlow<IncomingPacket> = _incomingPackets.asSharedFlow()

    override val supportsOfflineSend: Boolean
        get() = isNtfyMode(relayUrl)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val httpClient = OkHttpClient.Builder()
        .pingInterval(25, TimeUnit.SECONDS)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private val postClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val pendingAcks = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

    @Volatile private var webSocket: WebSocket? = null
    @Volatile private var shouldRun = false
    @Volatile private var relayUrl: String = DEFAULT_PUBLIC_RELAY
    @Volatile private var localPeerId: String = ""
    @Volatile private var localDisplayName: String = ""
    @Volatile private var localPublicKey: String = ""
    private var reconnectJob: Job? = null
    private var reconnectAttempt = 0

    fun setRelayUrl(url: String) {
        val cleaned = url.trim().trimEnd('/')
        if (cleaned == relayUrl) return
        relayUrl = cleaned
        if (shouldRun && localPeerId.isNotBlank()) {
            stop()
            start(localPeerId, localDisplayName, localPublicKey)
        }
    }

    fun reconnectNow() {
        if (!shouldRun || relayUrl.isBlank() || localPeerId.isBlank()) return
        if (_status.value == TransportStatus.ACTIVE) return
        reconnectJob?.cancel()
        reconnectJob = null
        reconnectAttempt = 0
        try {
            webSocket?.cancel()
        } catch (_: Exception) {}
        webSocket = null
        connectInternal()
    }

    override fun start(localPeerId: String, displayName: String, publicKeyBase64: String) {
        this.localPeerId = localPeerId
        this.localDisplayName = displayName
        this.localPublicKey = publicKeyBase64
        if (relayUrl.isBlank()) {
            _status.value = TransportStatus.STOPPED
            return
        }
        if (shouldRun && (_status.value == TransportStatus.ACTIVE || _status.value == TransportStatus.CONNECTING)) {
            return
        }
        shouldRun = true
        reconnectAttempt = 0
        connectInternal()
    }

    override fun stop() {
        shouldRun = false
        reconnectJob?.cancel()
        reconnectJob = null
        try {
            webSocket?.close(1000, "client_stopped")
        } catch (_: Exception) {}
        webSocket = null
        _discoveredPeers.value = emptyMap()
        pendingAcks.values.forEach { it.complete(false) }
        pendingAcks.clear()
        _status.value = TransportStatus.STOPPED
    }

    override suspend fun send(targetPeerId: String, messageId: String, packetJson: String): Boolean {
        return if (isNtfyMode(relayUrl)) {
            sendViaNtfy(targetPeerId, packetJson)
        } else {
            sendViaCustomWs(targetPeerId, messageId, packetJson)
        }
    }

    private suspend fun sendViaNtfy(targetPeerId: String, packetJson: String): Boolean {
        val base = relayUrl.trimEnd('/')
        if (base.isBlank()) return false
        val url = "$base/${topicForPeer(targetPeerId)}"
        val bytes = packetJson.toByteArray(StandardCharsets.UTF_8)

        return withContext(Dispatchers.IO) {
            try {
                val request = if (bytes.size <= NTFY_INLINE_MAX_BYTES) {
                    Request.Builder()
                        .url(url)
                        .post(bytes.toRequestBody(MEDIA_TEXT))
                        .header("Cache", "yes")
                        .header("Title", "lm")
                        .header("User-Agent", "LocalMesh-Android")
                        .build()
                } else {
                    Request.Builder()
                        .url(url)
                        .put(bytes.toRequestBody(MEDIA_OCTET))
                        .header("Filename", "env.json")
                        .header("Cache", "yes")
                        .header("User-Agent", "LocalMesh-Android")
                        .build()
                }
                postClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        Log.w(TAG, "ntfy send failed: HTTP ${response.code}")
                    }
                    response.isSuccessful
                }
            } catch (e: Exception) {
                Log.w(TAG, "ntfy send error: ${e.message}")
                false
            }
        }
    }

    private suspend fun sendViaCustomWs(targetPeerId: String, messageId: String, packetJson: String): Boolean {
        val ws = webSocket ?: return false
        if (_status.value != TransportStatus.ACTIVE) return false

        val ackKey = "$messageId:$targetPeerId"
        val deferred = CompletableDeferred<Boolean>()
        pendingAcks[ackKey] = deferred
        pendingAcks[messageId] = deferred

        val payload = try {
            JSONObject()
                .put("type", "send")
                .put("toPeerId", targetPeerId)
                .put("messageId", messageId)
                .put("envelope", JSONObject(packetJson))
        } catch (_: Exception) {
            pendingAcks.remove(ackKey)
            pendingAcks.remove(messageId)
            return false
        }

        val sent = ws.send(payload.toString())
        if (!sent) {
            pendingAcks.remove(ackKey)
            pendingAcks.remove(messageId)
            return false
        }

        val delivered = withTimeoutOrNull(ACK_TIMEOUT_MS) { deferred.await() } ?: false
        pendingAcks.remove(ackKey)
        pendingAcks.remove(messageId)
        return delivered
    }

    private fun connectInternal() {
        if (!shouldRun || relayUrl.isBlank()) return
        if (isNtfyMode(relayUrl)) {
            connectNtfyWs()
        } else {
            connectCustomWs()
        }
    }

    private fun connectNtfyWs() {
        _status.value = TransportStatus.CONNECTING
        val wsBase = relayUrl.trimEnd('/')
            .replaceFirst("https://", "wss://")
            .replaceFirst("http://", "ws://")
        val myTopic = topicForPeer(localPeerId)
        val lastTime = prefs.getLong(KEY_LAST_EVENT_TIME, 0L)
        val since = if (lastTime > 0L) lastTime.toString() else "12h"
        val url = "$wsBase/$myTopic/ws?since=$since"

        val request = try {
            Request.Builder().url(url).build()
        } catch (e: Exception) {
            Log.w(TAG, "Invalid ntfy URL '$url': ${e.message}")
            _status.value = TransportStatus.ERROR
            return
        }

        webSocket = httpClient.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    reconnectAttempt = 0
                    _status.value = TransportStatus.ACTIVE
                    Log.i(TAG, "Connected to ntfy topic $myTopic")
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    handleNtfyMessage(text)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    Log.w(TAG, "ntfy WebSocket failure: ${t.message}")
                    if (this@RelayTransport.webSocket === webSocket) {
                        this@RelayTransport.webSocket = null
                        _status.value = TransportStatus.ERROR
                        scheduleReconnect()
                    }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (this@RelayTransport.webSocket === webSocket) {
                        this@RelayTransport.webSocket = null
                        if (shouldRun) {
                            _status.value = TransportStatus.CONNECTING
                            scheduleReconnect()
                        } else {
                            _status.value = TransportStatus.STOPPED
                        }
                    }
                }
            },
        )
    }

    private fun handleNtfyMessage(text: String) {
        val msg = try {
            JSONObject(text)
        } catch (_: Exception) {
            return
        }

        val event = msg.optString("event")
        if (event == "open") {
            _status.value = TransportStatus.ACTIVE
            return
        }
        if (event != "message") return

        val eventTime = msg.optLong("time", 0L)
        if (eventTime > 0L) {
            val prev = prefs.getLong(KEY_LAST_EVENT_TIME, 0L)
            if (eventTime >= prev) {
                prefs.edit().putLong(KEY_LAST_EVENT_TIME, eventTime).apply()
            }
        }

        val attachment = msg.optJSONObject("attachment")
        val attachmentUrl = attachment?.optString("url").orEmpty()
        if (attachmentUrl.isNotBlank()) {
            scope.launch {
                val downloaded = downloadNtfyAttachment(attachmentUrl)
                if (!downloaded.isNullOrBlank()) {
                    _incomingPackets.emit(
                        IncomingPacket(
                            fromPeerId = null,
                            packetJson = downloaded,
                            transport = TransportType.RELAY,
                        )
                    )
                }
            }
            return
        }

        val body = msg.optString("message")
        if (body.isNotBlank()) {
            scope.launch {
                _incomingPackets.emit(
                    IncomingPacket(
                        fromPeerId = null,
                        packetJson = body,
                        transport = TransportType.RELAY,
                    )
                )
            }
        }
    }

    private fun downloadNtfyAttachment(url: String): String? {
        return try {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "LocalMesh-Android")
                .build()
            postClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                response.body?.string()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed downloading ntfy attachment: ${e.message}")
            null
        }
    }

    private fun connectCustomWs() {
        _status.value = TransportStatus.CONNECTING
        val request = try {
            Request.Builder().url(relayUrl).build()
        } catch (e: Exception) {
            Log.w(TAG, "Invalid relay URL '$relayUrl': ${e.message}")
            _status.value = TransportStatus.ERROR
            return
        }

        webSocket = httpClient.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    reconnectAttempt = 0
                    val reg = JSONObject()
                        .put("type", "register")
                        .put("peerId", localPeerId)
                        .put("displayName", localDisplayName)
                        .put("publicKey", localPublicKey)
                    webSocket.send(reg.toString())
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    handleCustomWsMessage(text)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    Log.w(TAG, "Relay WebSocket failure: ${t.message}")
                    if (this@RelayTransport.webSocket === webSocket) {
                        this@RelayTransport.webSocket = null
                        _discoveredPeers.value = emptyMap()
                        _status.value = TransportStatus.ERROR
                        scheduleReconnect()
                    }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (this@RelayTransport.webSocket === webSocket) {
                        this@RelayTransport.webSocket = null
                        _discoveredPeers.value = emptyMap()
                        if (shouldRun) {
                            _status.value = TransportStatus.CONNECTING
                            scheduleReconnect()
                        } else {
                            _status.value = TransportStatus.STOPPED
                        }
                    }
                }
            },
        )
    }

    private fun handleCustomWsMessage(text: String) {
        val msg = try {
            JSONObject(text)
        } catch (_: Exception) {
            return
        }

        when (msg.optString("type")) {
            "registered" -> {
                _status.value = TransportStatus.ACTIVE
                val online = msg.optJSONArray("onlinePeers") ?: JSONArray()
                val map = mutableMapOf<String, DiscoveredPeer>()
                for (i in 0 until online.length()) {
                    val peerId = online.optString(i)
                    if (peerId.isNotBlank() && peerId != localPeerId) {
                        map[peerId] = DiscoveredPeer(
                            peerId = peerId,
                            displayName = peerId,
                            publicKeyBase64 = null,
                            transport = TransportType.RELAY,
                        )
                    }
                }
                _discoveredPeers.value = map
            }

            "presence" -> {
                val peerId = msg.optString("peerId")
                val online = msg.optBoolean("online", false)
                if (peerId.isNotBlank() && peerId != localPeerId) {
                    _discoveredPeers.value = if (online) {
                        _discoveredPeers.value + (
                            peerId to DiscoveredPeer(
                                peerId = peerId,
                                displayName = peerId,
                                publicKeyBase64 = null,
                                transport = TransportType.RELAY,
                            )
                        )
                    } else {
                        _discoveredPeers.value - peerId
                    }
                }
            }

            "deliver" -> {
                val fromPeerId = msg.optString("fromPeerId").ifBlank { null }
                val envelope = msg.optJSONObject("envelope")?.toString() ?: return
                scope.launch {
                    _incomingPackets.emit(
                        IncomingPacket(
                            fromPeerId = fromPeerId,
                            packetJson = envelope,
                            transport = TransportType.RELAY,
                        )
                    )
                }
            }

            "ack" -> {
                val messageId = msg.optString("messageId")
                val delivered = msg.optBoolean("delivered", false)
                pendingAcks[messageId]?.complete(delivered)
            }
        }
    }

    private fun scheduleReconnect() {
        if (!shouldRun) return
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            val delayMs = (2000L * (1L shl reconnectAttempt.coerceAtMost(4))).coerceAtMost(30_000L)
            reconnectAttempt++
            delay(delayMs)
            if (shouldRun) connectInternal()
        }
    }

    companion object {
        private const val TAG = "RelayTransport"
        private const val PREFS_NAME = "localmesh_relay"
        private const val KEY_LAST_EVENT_TIME = "last_event_time"
        private const val ACK_TIMEOUT_MS = 5000L
        private const val NTFY_INLINE_MAX_BYTES = 3500
        const val DEFAULT_PUBLIC_RELAY = "https://ntfy.sh"

        private val MEDIA_TEXT = "text/plain; charset=utf-8".toMediaType()
        private val MEDIA_OCTET = "application/octet-stream".toMediaType()

        fun isNtfyMode(url: String): Boolean {
            val trimmed = url.trim().lowercase()
            return trimmed.startsWith("https://") || trimmed.startsWith("http://")
        }

        fun topicForPeer(peerId: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("localmesh-v1:$peerId".toByteArray(StandardCharsets.UTF_8))
            val hex = digest.take(12).joinToString("") { "%02x".format(it) }
            return "lm1_$hex"
        }
    }
}
