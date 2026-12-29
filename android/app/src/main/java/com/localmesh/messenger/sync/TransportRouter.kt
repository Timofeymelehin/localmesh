package com.localmesh.messenger.sync

import com.localmesh.messenger.protocol.TransportType
import com.localmesh.messenger.transport.DiscoveredPeer
import com.localmesh.messenger.transport.IncomingPacket
import com.localmesh.messenger.transport.MessageTransport
import com.localmesh.messenger.transport.TransportStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Coordinates hybrid transports with strict priority:
 * LAN (fastest, offline Wi-Fi) -> NEARBY_P2P (offline Bluetooth/Wi-Fi Direct) -> RELAY (internet).
 */
class TransportRouter(
    private val transports: List<MessageTransport>,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    private val orderedTransports: List<MessageTransport> =
        transports.sortedBy { priorityOf(it.type) }

    private val _statuses = MutableStateFlow<Map<TransportType, TransportStatus>>(
        transports.associate { it.type to it.status.value }
    )
    val statuses: StateFlow<Map<TransportType, TransportStatus>> = _statuses.asStateFlow()

    private val _onlinePeers = MutableStateFlow<Map<String, List<DiscoveredPeer>>>(emptyMap())
    val onlinePeers: StateFlow<Map<String, List<DiscoveredPeer>>> = _onlinePeers.asStateFlow()

    private val _incomingPackets = MutableSharedFlow<IncomingPacket>(extraBufferCapacity = 128)
    val incomingPackets: SharedFlow<IncomingPacket> = _incomingPackets.asSharedFlow()

    init {
        if (orderedTransports.isNotEmpty()) {
            scope.launch {
                combine(orderedTransports.map { t -> t.status }) { arr ->
                    orderedTransports.mapIndexed { idx, t -> t.type to arr[idx] }.toMap()
                }.collect { _statuses.value = it }
            }

            scope.launch {
                combine(orderedTransports.map { t -> t.discoveredPeers }) { arr ->
                    val merged = mutableMapOf<String, MutableList<DiscoveredPeer>>()
                    arr.forEach { map ->
                        map.values.forEach { peer ->
                            merged.getOrPut(peer.peerId) { mutableListOf() }.add(peer)
                        }
                    }
                    merged.mapValues { (_, list) -> list.sortedBy { priorityOf(it.transport) } }
                }.collect { _onlinePeers.value = it }
            }

            orderedTransports.forEach { transport ->
                scope.launch {
                    transport.incomingPackets.collect { packet ->
                        _incomingPackets.emit(packet)
                    }
                }
            }
        }
    }

    /**
     * Attempts delivery across available transports in priority order (LAN -> NEARBY_P2P -> RELAY).
     * Returns the transport that succeeded, or null if all transports failed/unreachable.
     */
    suspend fun send(targetPeerId: String, messageId: String, packetJson: String): TransportType? {
        for (transport in orderedTransports) {
            if (transport.status.value != TransportStatus.ACTIVE) continue
            // Try transports that know the peer is reachable, LAN (cached address), or store-and-forward relays
            val knownOnline = transport.discoveredPeers.value.containsKey(targetPeerId)
            if (!knownOnline && transport.type != TransportType.LAN && !transport.supportsOfflineSend) continue

            val ok = transport.send(targetPeerId, messageId, packetJson)
            if (ok) {
                return transport.type
            }
        }
        return null
    }

    fun bestTransportFor(peerId: String): TransportType? {
        return _onlinePeers.value[peerId]?.firstOrNull()?.transport
    }

    companion object {
        fun priorityOf(type: TransportType): Int = when (type) {
            TransportType.LAN -> 0
            TransportType.NEARBY_P2P -> 1
            TransportType.RELAY -> 2
        }
    }
}
