package com.localmesh.messenger.transport

import com.localmesh.messenger.protocol.TransportType
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

enum class TransportStatus {
    STOPPED,
    STARTING,
    ACTIVE,
    CONNECTING,
    NEEDS_PERMISSION,
    UNAVAILABLE,
    ERROR,
}

data class DiscoveredPeer(
    val peerId: String,
    val displayName: String,
    val publicKeyBase64: String?,
    val transport: TransportType,
    val lanHost: String? = null,
    val lanPort: Int? = null,
    val lastSeenMs: Long = System.currentTimeMillis(),
)

data class IncomingPacket(
    val fromPeerId: String?,
    val packetJson: String,
    val transport: TransportType,
)

interface MessageTransport {
    val type: TransportType
    val status: StateFlow<TransportStatus>
    val discoveredPeers: StateFlow<Map<String, DiscoveredPeer>>
    val incomingPackets: SharedFlow<IncomingPacket>
    val supportsOfflineSend: Boolean
        get() = false

    fun start(localPeerId: String, displayName: String, publicKeyBase64: String)
    fun stop()
    suspend fun send(targetPeerId: String, messageId: String, packetJson: String): Boolean
}
