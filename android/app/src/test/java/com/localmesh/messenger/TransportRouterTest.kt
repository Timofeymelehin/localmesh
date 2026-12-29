package com.localmesh.messenger

import com.localmesh.messenger.protocol.TransportType
import com.localmesh.messenger.sync.TransportRouter
import com.localmesh.messenger.transport.DiscoveredPeer
import com.localmesh.messenger.transport.IncomingPacket
import com.localmesh.messenger.transport.MessageTransport
import com.localmesh.messenger.transport.RelayTransport
import com.localmesh.messenger.transport.TransportStatus
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeTransport(
    override val type: TransportType,
    initialStatus: TransportStatus = TransportStatus.ACTIVE,
    var sendResult: Boolean = true,
    override val supportsOfflineSend: Boolean = false,
) : MessageTransport {
    val statusFlow = MutableStateFlow(initialStatus)
    override val status: StateFlow<TransportStatus> = statusFlow

    val peersFlow = MutableStateFlow<Map<String, DiscoveredPeer>>(emptyMap())
    override val discoveredPeers: StateFlow<Map<String, DiscoveredPeer>> = peersFlow

    private val packetsFlow = MutableSharedFlow<IncomingPacket>()
    override val incomingPackets: SharedFlow<IncomingPacket> = packetsFlow

    val sentMessages = mutableListOf<Pair<String, String>>()

    override fun start(localPeerId: String, displayName: String, publicKeyBase64: String) {
        statusFlow.value = TransportStatus.ACTIVE
    }

    override fun stop() {
        statusFlow.value = TransportStatus.STOPPED
    }

    override suspend fun send(targetPeerId: String, messageId: String, packetJson: String): Boolean {
        sentMessages.add(targetPeerId to messageId)
        return sendResult
    }

    fun markPeerOnline(peerId: String) {
        peersFlow.value = peersFlow.value + (
            peerId to DiscoveredPeer(
                peerId = peerId,
                displayName = peerId,
                publicKeyBase64 = "pk",
                transport = type,
            )
        )
    }
}

class TransportRouterTest {

    @Test
    fun selectsLanOverNearbyAndRelay() = runTest {
        val relay = FakeTransport(TransportType.RELAY).apply { markPeerOnline("PEER-1") }
        val nearby = FakeTransport(TransportType.NEARBY_P2P).apply { markPeerOnline("PEER-1") }
        val lan = FakeTransport(TransportType.LAN).apply { markPeerOnline("PEER-1") }

        // Pass in reverse order to prove router sorts by priority
        val router = TransportRouter(listOf(relay, nearby, lan))
        val used = router.send("PEER-1", "m1", "{}")

        assertEquals(TransportType.LAN, used)
        assertEquals(1, lan.sentMessages.size)
        assertEquals(0, nearby.sentMessages.size)
        assertEquals(0, relay.sentMessages.size)
    }

    @Test
    fun fallsBackFromLanToNearbyThenRelay() = runTest {
        val lan = FakeTransport(TransportType.LAN, sendResult = false).apply { markPeerOnline("PEER-2") }
        val nearby = FakeTransport(TransportType.NEARBY_P2P, sendResult = false).apply { markPeerOnline("PEER-2") }
        val relay = FakeTransport(TransportType.RELAY, sendResult = true).apply { markPeerOnline("PEER-2") }

        val router = TransportRouter(listOf(lan, nearby, relay))
        val used = router.send("PEER-2", "m2", "{}")

        assertEquals(TransportType.RELAY, used)
        assertEquals(1, lan.sentMessages.size)
        assertEquals(1, nearby.sentMessages.size)
        assertEquals(1, relay.sentMessages.size)
    }

    @Test
    fun returnsNullWhenAllTransportsOfflineOrUnreachable() = runTest {
        val lan = FakeTransport(TransportType.LAN, initialStatus = TransportStatus.STOPPED)
        val nearby = FakeTransport(TransportType.NEARBY_P2P, initialStatus = TransportStatus.ACTIVE)
        val relay = FakeTransport(TransportType.RELAY, initialStatus = TransportStatus.ACTIVE)

        val router = TransportRouter(listOf(lan, nearby, relay))
        val used = router.send("OFFLINE-PEER", "m3", "{}")

        assertNull(used)
    }

    @Test
    fun sendsViaOfflineCapableRelayWhenPeerNotNearby() = runTest {
        val lan = FakeTransport(TransportType.LAN, initialStatus = TransportStatus.ACTIVE, sendResult = false)
        val nearby = FakeTransport(TransportType.NEARBY_P2P, initialStatus = TransportStatus.ACTIVE, sendResult = false)
        val relay = FakeTransport(
            TransportType.RELAY,
            initialStatus = TransportStatus.ACTIVE,
            sendResult = true,
            supportsOfflineSend = true,
        )

        val router = TransportRouter(listOf(lan, nearby, relay))
        val used = router.send("REMOTE-PEER", "m4", "{}")

        assertEquals(TransportType.RELAY, used)
        assertEquals(1, relay.sentMessages.size)
        assertEquals(0, nearby.sentMessages.size)
    }

    @Test
    fun ntfyTopicIsDeterministicAndHidesPeerId() {
        val peerId = "ABCD-1234-EF56-7890"
        val t1 = RelayTransport.topicForPeer(peerId)
        val t2 = RelayTransport.topicForPeer(peerId)
        val t3 = RelayTransport.topicForPeer("OTHER-PEER-0000")

        assertEquals(t1, t2)
        assertNotEquals(t1, t3)
        assertTrue(t1.startsWith("lm1_"))
        assertFalse(t1.contains(peerId, ignoreCase = true))
        assertTrue(RelayTransport.isNtfyMode("https://ntfy.sh"))
        assertFalse(RelayTransport.isNtfyMode("ws://10.0.2.2:8080"))
    }
}
