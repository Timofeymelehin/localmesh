package com.localmesh.messenger.protocol

import kotlinx.serialization.Serializable

@Serializable
enum class ConversationType {
    DIRECT,
    GROUP,
}

@Serializable
enum class MessageKind {
    TEXT,
    ATTACHMENT,
    GROUP_INVITE,
    ACK,
}

@Serializable
enum class MessageStatus {
    PENDING,
    SENT,
    DELIVERED,
    FAILED,
}

@Serializable
enum class TransportType {
    LAN,
    NEARBY_P2P,
    RELAY,
}

/**
 * Signed & E2EE encrypted envelope exchanged over LAN TCP, Nearby P2P, or WebSocket Relay.
 * Only routing metadata and opaque ciphertext are visible on the wire.
 */
@Serializable
data class WireEnvelope(
    val messageId: String,
    val conversationId: String,
    val conversationType: ConversationType,
    val senderPeerId: String,
    val senderDisplayName: String,
    val senderPublicKey: String,
    val kind: MessageKind,
    val ivBase64: String,
    val ciphertextBase64: String,
    val signatureBase64: String,
    val timestampMs: Long,
    val recipientPeerId: String? = null,
    val hopsRemaining: Int = 4,
    val expiresAtMs: Long = 0L,
)

/**
 * Plaintext payload serialized as JSON before E2EE encryption.
 */
@Serializable
data class DecryptedPayload(
    val text: String? = null,
    val attachmentName: String? = null,
    val attachmentMime: String? = null,
    val attachmentDataBase64: String? = null,
    val groupTitle: String? = null,
    val groupKeyBase64: String? = null,
    val groupMemberPeerIds: List<String> = emptyList(),
    val ackMessageId: String? = null,
)

@Serializable
data class PeerInvite(
    val peerId: String,
    val displayName: String,
    val publicKeyBase64: String,
)
