package com.localmesh.messenger.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface ProfileDao {
    @Query("SELECT * FROM local_profile WHERE id = 1")
    fun observeProfile(): Flow<LocalProfileEntity?>

    @Query("SELECT * FROM local_profile WHERE id = 1")
    suspend fun getProfile(): LocalProfileEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveProfile(profile: LocalProfileEntity)
}

@Dao
interface PeerDao {
    @Query("SELECT * FROM peers ORDER BY displayName ASC")
    fun observePeers(): Flow<List<PeerEntity>>

    @Query("SELECT * FROM peers")
    suspend fun getAllPeers(): List<PeerEntity>

    @Query("SELECT * FROM peers WHERE peerId = :peerId")
    suspend fun getPeer(peerId: String): PeerEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPeer(peer: PeerEntity)
}

@Dao
interface ConversationDao {
    @Query("SELECT * FROM conversations ORDER BY lastMessageAtMs DESC, createdAtMs DESC")
    fun observeConversations(): Flow<List<ConversationEntity>>

    @Query("SELECT * FROM conversations WHERE conversationId = :conversationId")
    fun observeConversation(conversationId: String): Flow<ConversationEntity?>

    @Query("SELECT * FROM conversations WHERE conversationId = :conversationId")
    suspend fun getConversation(conversationId: String): ConversationEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertConversation(conversation: ConversationEntity)

    @Query("UPDATE conversations SET lastMessagePreview = :preview, lastMessageAtMs = :timestampMs WHERE conversationId = :conversationId")
    suspend fun updateLastMessage(conversationId: String, preview: String, timestampMs: Long)

    @Query("UPDATE conversations SET unreadCount = unreadCount + 1 WHERE conversationId = :conversationId")
    suspend fun incrementUnread(conversationId: String)

    @Query("UPDATE conversations SET unreadCount = 0 WHERE conversationId = :conversationId")
    suspend fun clearUnread(conversationId: String)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun addMember(member: ConversationMemberEntity)

    @Query("SELECT peerId FROM conversation_members WHERE conversationId = :conversationId")
    suspend fun getMemberPeerIds(conversationId: String): List<String>

    @Query("SELECT COUNT(*) FROM conversations")
    fun observeConversationCount(): Flow<Int>
}

@Dao
interface MessageDao {
    @Query("SELECT * FROM messages WHERE conversationId = :conversationId ORDER BY timestampMs ASC")
    fun observeMessages(conversationId: String): Flow<List<MessageEntity>>

    @Query("SELECT * FROM messages WHERE messageId = :messageId")
    suspend fun getMessage(messageId: String): MessageEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMessage(message: MessageEntity): Long

    @Query("UPDATE messages SET status = :status, transportUsed = COALESCE(:transportUsed, transportUsed) WHERE messageId = :messageId")
    suspend fun updateStatus(messageId: String, status: String, transportUsed: String?)

    @Query("SELECT COUNT(*) FROM messages")
    fun observeMessageCount(): Flow<Int>
}

@Dao
interface OutboxDao {
    @Query("SELECT * FROM outbox ORDER BY createdAtMs ASC")
    suspend fun getAllPending(): List<OutboxEntity>

    @Query("SELECT * FROM outbox WHERE targetPeerId = :peerId ORDER BY createdAtMs ASC")
    suspend fun getPendingForPeer(peerId: String): List<OutboxEntity>

    @Query("SELECT COUNT(*) FROM outbox")
    fun observePendingCount(): Flow<Int>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun enqueue(item: OutboxEntity): Long

    @Query("DELETE FROM outbox WHERE outboxId = :outboxId")
    suspend fun deleteById(outboxId: Long)

    @Query("UPDATE outbox SET retryCount = retryCount + 1, nextAttemptAtMs = :nextAttemptAtMs WHERE outboxId = :outboxId")
    suspend fun markRetry(outboxId: Long, nextAttemptAtMs: Long)
}

@Dao
interface MeshRelayDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun upsertBundle(bundle: MeshRelayBundleEntity)

    @Query("SELECT * FROM mesh_relay_bundles WHERE messageId = :messageId")
    suspend fun getBundle(messageId: String): MeshRelayBundleEntity?

    @Query("SELECT * FROM mesh_relay_bundles WHERE expiresAtMs = 0 OR expiresAtMs > :nowMs ORDER BY receivedAtMs ASC")
    suspend fun getActiveBundles(nowMs: Long): List<MeshRelayBundleEntity>

    @Query("DELETE FROM mesh_relay_bundles WHERE messageId = :messageId")
    suspend fun deleteBundle(messageId: String)

    @Query("DELETE FROM mesh_relay_bundles WHERE expiresAtMs > 0 AND expiresAtMs <= :nowMs")
    suspend fun deleteExpired(nowMs: Long)

    @Query("SELECT COUNT(*) FROM mesh_relay_bundles")
    fun observeBundleCount(): Flow<Int>
}
