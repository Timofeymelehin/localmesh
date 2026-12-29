package com.localmesh.messenger.transport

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
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Internet Relay transport via stateless zero-storage WebSocket relay server.
 * Only routes opaque E2EE envelopes; never stores message history on the server.
 */
class RelayTransport : MessageTransport {
    override val type: TransportType = TransportType.RELAY

    private val _status = MutableStateFlow(TransportStatus.STOPPED)
    override val status: StateFlow<TransportStatus> = _status.asStateFlow()

    private val _discoveredPeers = MutableStateFlow<Map<String, DiscoveredPeer>>(emptyMap())
    override val discoveredPeers: StateFlow<Map<String, DiscoveredPeer>> = _discoveredPeers.asStateFlow()

    private val _incomingPackets = MutableSharedFlow<IncomingPacket>(extraBufferCapacity = 64)
    override val incomingPackets: SharedFlow<IncomingPacket> = _incomingPackets.asSharedFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val httpClient = OkHttpClient.Builder()
        .pingInterval(25, TimeUnit.SECONDS)
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val pendingAcks = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

    @Volatile private var webSocket: WebSocket? = null
    @Volatile private var shouldRun = false
    @Volatile private var relayUrl: String = ""
    @Volatile private var localPeerId: String = ""
    @Volatile private var localDisplayName: String = ""
    @Volatile private var localPublicKey: String = ""
    private var reconnectJob: Job? = null
    private var reconnectAttempt = 0

    fun setRelayUrl(url: String) {
        val cleaned = url.trim()
        if (cleaned == relayUrl) return
        relayUrl = cleaned
        if (shouldRun && localPeerId.isNotBlank()) {
            stop()
            start(localPeerId, localDisplayName, localPublicKey)
        }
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
        val ws = webSocket ?: return false
        if (_status.value != TransportStatus.ACTIVE) return false

        val ackKey = "$messageId:$targetPeerId"
        val deferred = CompletableDeferred<Boolean>()
        pendingAcks[ackKey] = deferred
        // Track messageId directly for relay's ack format
        pendingAcks[messageId] = deferred

        val payload = try {
            JSONObject()
                .put("type", "send")
                .put("toPeerId", targetPeerId)
                .put("messageId", messageId)
                .put("envelope", JSONObject(packetJson))
        } catch (e: Exception) {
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
                    handleMessage(text)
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

    private fun handleMessage(text: String) {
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
        private const val ACK_TIMEOUT_MS = 5000L
    }
}
