package com.localmesh.messenger.data.local

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "local_profile")
data class LocalProfileEntity(
    @PrimaryKey val id: Int = 1,
    val peerId: String,
    val displayName: String,
    val publicKeyBase64: String,
    val privateKeyBase64: String,
    val relayUrl: String = DEFAULT_RELAY_URL,
    val lanEnabled: Boolean = true,
    val nearbyEnabled: Boolean = true,
    val relayEnabled: Boolean = true,
) {
    companion object {
        const val DEFAULT_RELAY_URL = "https://ntfy.sh"
        const val LEGACY_EMULATOR_RELAY_URL = "ws://10.0.2.2:8080"
    }
}

@Entity(tableName = "peers")
data class PeerEntity(
    @PrimaryKey val peerId: String,
    val displayName: String,
    val publicKeyBase64: String,
    val lastSeenMs: Long = 0L,
    val lastTransport: String? = null,
    val lanHost: String? = null,
    val lanPort: Int? = null,
)

@Entity(tableName = "conversations")
data class ConversationEntity(
    @PrimaryKey val conversationId: String,
    val type: String, // "DIRECT" | "GROUP"
    val title: String,
    val groupKeyBase64: String? = null,
    val createdAtMs: Long = System.currentTimeMillis(),
    val lastMessagePreview: String = "",
    val lastMessageAtMs: Long = 0L,
    val unreadCount: Int = 0,
)

@Entity(
    tableName = "conversation_members",
    primaryKeys = ["conversationId", "peerId"],
)
data class ConversationMemberEntity(
    val conversationId: String,
    val peerId: String,
    val joinedAtMs: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "messages",
    indices = [Index(value = ["conversationId", "timestampMs"])],
)
data class MessageEntity(
    @PrimaryKey val messageId: String,
    val conversationId: String,
    val senderPeerId: String,
    val senderName: String,
    val text: String? = null,
    val attachmentPath: String? = null,
    val attachmentName: String? = null,
    val attachmentMime: String? = null,
    val attachmentSize: Long = 0L,
    val timestampMs: Long,
    val status: String, // "PENDING" | "SENT" | "DELIVERED" | "FAILED"
    val transportUsed: String? = null,
)

@Entity(
    tableName = "outbox",
    indices = [Index(value = ["targetPeerId"]), Index(value = ["messageId"])],
)
data class OutboxEntity(
    @PrimaryKey(autoGenerate = true) val outboxId: Long = 0L,
    val messageId: String,
    val targetPeerId: String,
    val envelopeJson: String,
    val createdAtMs: Long = System.currentTimeMillis(),
    val retryCount: Int = 0,
    val nextAttemptAtMs: Long = 0L,
)

/**
 * Opaque E2EE packets carried temporarily for other peers (Mesh / DTN mule delivery).
 */
@Entity(
    tableName = "mesh_relay_bundles",
    indices = [Index(value = ["recipientPeerId"]), Index(value = ["expiresAtMs"])],
)
data class MeshRelayBundleEntity(
    @PrimaryKey val messageId: String,
    val recipientPeerId: String,
    val senderPeerId: String,
    val envelopeJson: String,
    val hopsRemaining: Int,
    val expiresAtMs: Long,
    val receivedAtMs: Long = System.currentTimeMillis(),
)
