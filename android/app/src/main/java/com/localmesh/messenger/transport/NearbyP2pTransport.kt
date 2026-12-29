package com.localmesh.messenger.transport

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionsClient
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import com.localmesh.messenger.protocol.TransportType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

@Serializable
private data class NearbyFrame(
    val frameType: String, // "HELLO" | "PACKET"
    val peerId: String = "",
    val displayName: String = "",
    val publicKeyBase64: String = "",
    val packetJson: String = "",
)

/**
 * Direct P2P transport using Google Play Services Nearby Connections (Bluetooth + Wi-Fi Direct).
 * Works with ZERO router and ZERO internet access.
 */
class NearbyP2pTransport(private val context: Context) : MessageTransport {
    override val type: TransportType = TransportType.NEARBY_P2P

    private val _status = MutableStateFlow(TransportStatus.STOPPED)
    override val status: StateFlow<TransportStatus> = _status.asStateFlow()

    private val _discoveredPeers = MutableStateFlow<Map<String, DiscoveredPeer>>(emptyMap())
    override val discoveredPeers: StateFlow<Map<String, DiscoveredPeer>> = _discoveredPeers.asStateFlow()

    private val _incomingPackets = MutableSharedFlow<IncomingPacket>(extraBufferCapacity = 64)
    override val incomingPackets: SharedFlow<IncomingPacket> = _incomingPackets.asSharedFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }

    private var client: ConnectionsClient? = null
    private var localPeerId: String = ""
    private var localDisplayName: String = ""
    private var localPublicKey: String = ""

    private val endpointToPeerId = ConcurrentHashMap<String, String>()
    private val peerIdToEndpoint = ConcurrentHashMap<String, String>()
    private val connectingEndpoints = ConcurrentHashMap.newKeySet<String>()

    fun hasRequiredPermissions(): Boolean {
        return requiredPermissions().all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun isPlayServicesAvailable(): Boolean {
        return try {
            GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS
        } catch (_: Exception) {
            false
        }
    }

    override fun start(localPeerId: String, displayName: String, publicKeyBase64: String) {
        if (_status.value == TransportStatus.ACTIVE || _status.value == TransportStatus.STARTING) return

        this.localPeerId = localPeerId
        this.localDisplayName = displayName
        this.localPublicKey = publicKeyBase64

        if (!isPlayServicesAvailable()) {
            _status.value = TransportStatus.UNAVAILABLE
            return
        }
        if (!hasRequiredPermissions()) {
            _status.value = TransportStatus.NEEDS_PERMISSION
            return
        }

        _status.value = TransportStatus.STARTING
        try {
            val cc = Nearby.getConnectionsClient(context)
            client = cc
            val endpointName = "$localPeerId|$displayName"

            cc.startAdvertising(
                endpointName,
                SERVICE_ID,
                connectionLifecycleCallback,
                AdvertisingOptions.Builder().setStrategy(Strategy.P2P_CLUSTER).build(),
            ).addOnSuccessListener {
                Log.i(TAG, "Nearby advertising started")
                _status.value = TransportStatus.ACTIVE
            }.addOnFailureListener { e ->
                Log.w(TAG, "Nearby advertising failed: ${e.message}")
                if (_status.value != TransportStatus.ACTIVE) {
                    _status.value = TransportStatus.ERROR
                }
            }

            cc.startDiscovery(
                SERVICE_ID,
                endpointDiscoveryCallback,
                DiscoveryOptions.Builder().setStrategy(Strategy.P2P_CLUSTER).build(),
            ).addOnSuccessListener {
                Log.i(TAG, "Nearby discovery started")
                _status.value = TransportStatus.ACTIVE
            }.addOnFailureListener { e ->
                Log.w(TAG, "Nearby discovery failed: ${e.message}")
            }
        } catch (se: SecurityException) {
            Log.w(TAG, "Missing Nearby permissions", se)
            _status.value = TransportStatus.NEEDS_PERMISSION
        } catch (e: Exception) {
            Log.e(TAG, "Nearby start error", e)
            _status.value = TransportStatus.ERROR
        }
    }

    override fun stop() {
        try {
            client?.stopAdvertising()
            client?.stopDiscovery()
            client?.stopAllEndpoints()
        } catch (_: Exception) {}
        endpointToPeerId.clear()
        peerIdToEndpoint.clear()
        connectingEndpoints.clear()
        _discoveredPeers.value = emptyMap()
        _status.value = TransportStatus.STOPPED
    }

    override suspend fun send(targetPeerId: String, messageId: String, packetJson: String): Boolean {
        val cc = client ?: return false
        val endpointId = peerIdToEndpoint[targetPeerId] ?: return false
        val frame = NearbyFrame(frameType = "PACKET", peerId = localPeerId, packetJson = packetJson)
        val bytes = json.encodeToString(frame).toByteArray(StandardCharsets.UTF_8)

        return suspendCancellableCoroutine { cont ->
            cc.sendPayload(endpointId, Payload.fromBytes(bytes))
                .addOnSuccessListener { if (cont.isActive) cont.resume(true) }
                .addOnFailureListener { if (cont.isActive) cont.resume(false) }
        }
    }

    private fun sendHello(endpointId: String) {
        val hello = NearbyFrame(
            frameType = "HELLO",
            peerId = localPeerId,
            displayName = localDisplayName,
            publicKeyBase64 = localPublicKey,
        )
        val bytes = json.encodeToString(hello).toByteArray(StandardCharsets.UTF_8)
        client?.sendPayload(endpointId, Payload.fromBytes(bytes))
    }

    private val endpointDiscoveryCallback = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(endpointId: String, info: DiscoveredEndpointInfo) {
            if (info.endpointName.startsWith("$localPeerId|")) return
            if (endpointToPeerId.containsKey(endpointId) || !connectingEndpoints.add(endpointId)) return
            client?.requestConnection("$localPeerId|$localDisplayName", endpointId, connectionLifecycleCallback)
                ?.addOnFailureListener {
                    connectingEndpoints.remove(endpointId)
                }
        }

        override fun onEndpointLost(endpointId: String) {
            connectingEndpoints.remove(endpointId)
        }
    }

    private val connectionLifecycleCallback = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(endpointId: String, info: ConnectionInfo) {
            try {
                client?.acceptConnection(endpointId, payloadCallback)
            } catch (e: Exception) {
                Log.w(TAG, "acceptConnection failed: ${e.message}")
                connectingEndpoints.remove(endpointId)
            }
        }

        override fun onConnectionResult(endpointId: String, result: ConnectionResolution) {
            connectingEndpoints.remove(endpointId)
            if (result.status.isSuccess) {
                Log.i(TAG, "Nearby connected: $endpointId")
                sendHello(endpointId)
            } else {
                Log.w(TAG, "Nearby connection rejected/failed: $endpointId (${result.status.statusMessage})")
            }
        }

        override fun onDisconnected(endpointId: String) {
            connectingEndpoints.remove(endpointId)
            val peerId = endpointToPeerId.remove(endpointId)
            if (peerId != null) {
                peerIdToEndpoint.remove(peerId)
                _discoveredPeers.value = _discoveredPeers.value - peerId
            }
        }
    }

    private val payloadCallback = object : PayloadCallback() {
        override fun onPayloadReceived(endpointId: String, payload: Payload) {
            val bytes = payload.asBytes() ?: return
            val raw = String(bytes, StandardCharsets.UTF_8)
            val frame = try {
                json.decodeFromString<NearbyFrame>(raw)
            } catch (e: Exception) {
                Log.w(TAG, "Malformed Nearby frame: ${e.message}")
                return
            }

            when (frame.frameType) {
                "HELLO" -> {
                    if (frame.peerId.isBlank() || frame.peerId == localPeerId) return
                    endpointToPeerId[endpointId] = frame.peerId
                    peerIdToEndpoint[frame.peerId] = endpointId
                    val peer = DiscoveredPeer(
                        peerId = frame.peerId,
                        displayName = frame.displayName.ifBlank { frame.peerId },
                        publicKeyBase64 = frame.publicKeyBase64.ifBlank { null },
                        transport = TransportType.NEARBY_P2P,
                        lastSeenMs = System.currentTimeMillis(),
                    )
                    _discoveredPeers.value = _discoveredPeers.value + (frame.peerId to peer)
                }

                "PACKET" -> {
                    scope.launch {
                        _incomingPackets.emit(
                            IncomingPacket(
                                fromPeerId = endpointToPeerId[endpointId] ?: frame.peerId.ifBlank { null },
                                packetJson = frame.packetJson,
                                transport = TransportType.NEARBY_P2P,
                            )
                        )
                    }
                }
            }
        }

        override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) {}
    }

    companion object {
        private const val TAG = "NearbyP2pTransport"
        private const val SERVICE_ID = "com.localmesh.messenger.nearby"

        fun requiredPermissions(): Array<String> {
            return when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> arrayOf(
                    Manifest.permission.BLUETOOTH_ADVERTISE,
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.NEARBY_WIFI_DEVICES,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                )
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> arrayOf(
                    Manifest.permission.BLUETOOTH_ADVERTISE,
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                )
                else -> arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                )
            }
        }
    }
}
