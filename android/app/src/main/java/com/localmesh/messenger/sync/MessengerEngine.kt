package com.localmesh.messenger.sync

import android.net.Uri
import android.util.Log
import com.localmesh.messenger.crypto.CryptoEngine
import com.localmesh.messenger.data.local.AttachmentStorage
import com.localmesh.messenger.data.local.ConversationDao
import com.localmesh.messenger.data.local.ConversationEntity
import com.localmesh.messenger.data.local.ConversationMemberEntity
import com.localmesh.messenger.data.local.LocalProfileEntity
import com.localmesh.messenger.data.local.MeshRelayBundleEntity
import com.localmesh.messenger.data.local.MeshRelayDao
import com.localmesh.messenger.data.local.MessageDao
import com.localmesh.messenger.data.local.MessageEntity
import com.localmesh.messenger.data.local.OutboxDao
import com.localmesh.messenger.data.local.OutboxEntity
import com.localmesh.messenger.data.local.PeerDao
import com.localmesh.messenger.data.local.PeerEntity
import com.localmesh.messenger.data.local.ProfileDao
import com.localmesh.messenger.protocol.ConversationType
import com.localmesh.messenger.protocol.DecryptedPayload
import com.localmesh.messenger.protocol.MessageKind
import com.localmesh.messenger.protocol.MessageStatus
import com.localmesh.messenger.protocol.PeerInvite
import com.localmesh.messenger.protocol.TransportType
import com.localmesh.messenger.protocol.WireEnvelope
import com.localmesh.messenger.transport.LanTransport
import com.localmesh.messenger.transport.NearbyP2pTransport
import com.localmesh.messenger.transport.RelayTransport
import com.localmesh.messenger.transport.TransportStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Core local-first messenger engine:
 * - All messages, peers, groups, and attachments live strictly on the device.
 * - Encrypts payloads end-to-end before handing them to TransportRouter.
 * - Queues undelivered packets in local Outbox and flushes automatically whenever any peer comes online.
 */
class MessengerEngine(
    private val profileDao: ProfileDao,
    private val peerDao: PeerDao,
    private val conversationDao: ConversationDao,
    private val messageDao: MessageDao,
    private val outboxDao: OutboxDao,
    private val meshRelayDao: MeshRelayDao,
    private val attachmentStorage: AttachmentStorage,
    private val lanTransport: LanTransport,
    private val nearbyTransport: NearbyP2pTransport,
    private val relayTransport: RelayTransport,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }
    private val flushMutex = Mutex()
    private val meshMutex = Mutex()
    private val meshForwardedSet = ConcurrentHashMap.newKeySet<String>()
    private var periodicJob: Job? = null
    private var activeConversationId: String? = null

    val router = TransportRouter(listOf(lanTransport, nearbyTransport, relayTransport), scope)
    val transportStatuses: StateFlow<Map<TransportType, TransportStatus>> = router.statuses
    val onlinePeers = router.onlinePeers

    init {
        scope.launch {
            router.incomingPackets.collect { packet ->
                handleIncomingPacket(packet.packetJson, packet.transport)
            }
        }

        // Automatically persist discovered peers with public keys & flush outbox when peers appear
        scope.launch {
            var previousPeerIds = emptySet<String>()
            router.onlinePeers.collect { map ->
                val nowIds = map.keys
                for ((peerId, entries) in map) {
                    val best = entries.firstOrNull() ?: continue
                    val existing = peerDao.getPeer(peerId)
                    val pk = best.publicKeyBase64 ?: existing?.publicKeyBase64 ?: ""
                    if (pk.isNotBlank()) {
                        peerDao.upsertPeer(
                            PeerEntity(
                                peerId = peerId,
                                displayName = if (best.displayName != peerId) best.displayName else (existing?.displayName ?: best.displayName),
                                publicKeyBase64 = pk,
                                lastSeenMs = System.currentTimeMillis(),
                                lastTransport = best.transport.name,
                                lanHost = best.lanHost ?: existing?.lanHost,
                                lanPort = best.lanPort ?: existing?.lanPort,
                            )
                        )
                    }
                    if (best.lanHost != null && best.lanPort != null) {
                        lanTransport.registerKnownLanAddress(peerId, best.lanHost, best.lanPort)
                    }
                }
                if ((nowIds - previousPeerIds).isNotEmpty()) {
                    flushOutbox()
                    flushMeshRelayBundles()
                }
                previousPeerIds = nowIds
            }
        }

        periodicJob = scope.launch {
            while (true) {
                delay(10_000L)
                flushOutbox()
                flushMeshRelayBundles()
            }
        }
    }

    fun setActiveConversation(conversationId: String?) {
        activeConversationId = conversationId
        if (conversationId != null) {
            scope.launch { conversationDao.clearUnread(conversationId) }
        }
    }

    suspend fun createLocalProfile(displayName: String): LocalProfileEntity {
        val kp = CryptoEngine.generateIdentityKeyPair()
        val profile = LocalProfileEntity(
            id = 1,
            peerId = kp.peerId,
            displayName = displayName.trim().ifBlank { "Пользователь" },
            publicKeyBase64 = kp.publicKeyBase64,
            privateKeyBase64 = kp.privateKeyBase64,
        )
        profileDao.saveProfile(profile)
        applyTransportConfig(profile)
        return profile
    }

    fun onNetworkAvailable() {
        relayTransport.reconnectNow()
        scope.launch {
            flushOutbox()
            flushMeshRelayBundles()
        }
    }

    suspend fun bootstrapTransports() {
        var profile = profileDao.getProfile() ?: return
        // Migrate legacy emulator localhost relay URL to public HTTPS/WSS E2EE relay
        if (profile.relayUrl.isBlank() || profile.relayUrl == LocalProfileEntity.LEGACY_EMULATOR_RELAY_URL) {
            profile = profile.copy(relayUrl = LocalProfileEntity.DEFAULT_RELAY_URL)
            profileDao.saveProfile(profile)
        }
        peerDao.getAllPeers().forEach { peer ->
            if (peer.lanHost != null && peer.lanPort != null) {
                lanTransport.registerKnownLanAddress(peer.peerId, peer.lanHost, peer.lanPort)
            }
        }
        applyTransportConfig(profile)
        flushOutbox()
        flushMeshRelayBundles()
    }

    suspend fun updateSettings(
        displayName: String,
        relayUrl: String,
        lanEnabled: Boolean,
        nearbyEnabled: Boolean,
        relayEnabled: Boolean,
    ) {
        val current = profileDao.getProfile() ?: return
        val updated = current.copy(
            displayName = displayName.trim().ifBlank { current.displayName },
            relayUrl = relayUrl.trim(),
            lanEnabled = lanEnabled,
            nearbyEnabled = nearbyEnabled,
            relayEnabled = relayEnabled,
        )
        profileDao.saveProfile(updated)
        applyTransportConfig(updated)
    }

    fun applyTransportConfig(profile: LocalProfileEntity) {
        if (profile.lanEnabled) {
            lanTransport.start(profile.peerId, profile.displayName, profile.publicKeyBase64)
        } else {
            lanTransport.stop()
        }

        if (profile.nearbyEnabled) {
            nearbyTransport.start(profile.peerId, profile.displayName, profile.publicKeyBase64)
        } else {
            nearbyTransport.stop()
        }

        relayTransport.setRelayUrl(profile.relayUrl)
        if (profile.relayEnabled && profile.relayUrl.isNotBlank()) {
            relayTransport.start(profile.peerId, profile.displayName, profile.publicKeyBase64)
        } else {
            relayTransport.stop()
        }
    }

    suspend fun buildInviteCode(): String? {
        val p = profileDao.getProfile() ?: return null
        return CryptoEngine.encodeInviteCode(
            PeerInvite(
                peerId = p.peerId,
                displayName = p.displayName,
                publicKeyBase64 = p.publicKeyBase64,
            )
        )
    }

    suspend fun addPeerByInviteCode(code: String): Result<PeerEntity> {
        return runCatching {
            val invite = CryptoEngine.decodeInviteCode(code)
            val profile = profileDao.getProfile() ?: error("Профиль не создан")
            require(invite.peerId != profile.peerId) { "Нельзя добавить самого себя" }
            val peer = PeerEntity(
                peerId = invite.peerId,
                displayName = invite.displayName.ifBlank { invite.peerId },
                publicKeyBase64 = invite.publicKeyBase64,
                lastSeenMs = System.currentTimeMillis(),
            )
            peerDao.upsertPeer(peer)
            openOrCreateDirectChat(peer.peerId)
            peer
        }
    }

    suspend fun openOrCreateDirectChat(peerId: String): String {
        val profile = profileDao.getProfile() ?: error("Профиль не создан")
        val peer = peerDao.getPeer(peerId)
        val discovered = router.onlinePeers.value[peerId]?.firstOrNull()
        val pk = peer?.publicKeyBase64 ?: discovered?.publicKeyBase64 ?: ""
        val name = peer?.displayName ?: discovered?.displayName ?: peerId

        if (pk.isNotBlank() && peer == null) {
            peerDao.upsertPeer(
                PeerEntity(
                    peerId = peerId,
                    displayName = name,
                    publicKeyBase64 = pk,
                    lastSeenMs = System.currentTimeMillis(),
                    lastTransport = discovered?.transport?.name,
                    lanHost = discovered?.lanHost,
                    lanPort = discovered?.lanPort,
                )
            )
        }

        val convId = CryptoEngine.directConversationId(profile.peerId, peerId)
        if (conversationDao.getConversation(convId) == null) {
            conversationDao.upsertConversation(
                ConversationEntity(
                    conversationId = convId,
                    type = ConversationType.DIRECT.name,
                    title = name,
                )
            )
            conversationDao.addMember(ConversationMemberEntity(convId, profile.peerId))
            conversationDao.addMember(ConversationMemberEntity(convId, peerId))
        }
        return convId
    }

    suspend fun createGroupChat(title: String, memberPeerIds: List<String>): Result<String> {
        return runCatching {
            val profile = profileDao.getProfile() ?: error("Профиль не создан")
            val uniqueMembers = memberPeerIds.filter { it != profile.peerId }.distinct()
            require(title.isNotBlank()) { "Введите название группы" }
            require(uniqueMembers.isNotEmpty()) { "Выберите хотя бы одного участника" }

            val groupId = "grp_${UUID.randomUUID()}"
            val groupKey = CryptoEngine.generateGroupKeyBase64()
            val allMembers = uniqueMembers + profile.peerId
            val now = System.currentTimeMillis()

            conversationDao.upsertConversation(
                ConversationEntity(
                    conversationId = groupId,
                    type = ConversationType.GROUP.name,
                    title = title.trim(),
                    groupKeyBase64 = groupKey,
                    createdAtMs = now,
                    lastMessagePreview = "Группа создана (${allMembers.size} уч.)",
                    lastMessageAtMs = now,
                )
            )
            allMembers.forEach { memberId ->
                conversationDao.addMember(ConversationMemberEntity(groupId, memberId, now))
            }

            // Send E2EE GROUP_INVITE to every member using direct ECDH encryption
            val invitePayload = json.encodeToString(
                DecryptedPayload(
                    groupTitle = title.trim(),
                    groupKeyBase64 = groupKey,
                    groupMemberPeerIds = allMembers,
                )
            )
            for (memberId in uniqueMembers) {
                val peer = peerDao.getPeer(memberId) ?: continue
                if (peer.publicKeyBase64.isBlank()) continue
                val msgId = UUID.randomUUID().toString()
                val env = CryptoEngine.encryptDirect(
                    messageId = msgId,
                    conversationId = groupId,
                    senderPeerId = profile.peerId,
                    senderDisplayName = profile.displayName,
                    senderPublicKeyBase64 = profile.publicKeyBase64,
                    senderPrivateKeyBase64 = profile.privateKeyBase64,
                    recipientPublicKeyBase64 = peer.publicKeyBase64,
                    kind = MessageKind.GROUP_INVITE,
                    plaintext = invitePayload,
                    timestampMs = now,
                    recipientPeerId = memberId,
                    hopsRemaining = DEFAULT_MESH_HOPS,
                    expiresAtMs = now + MESH_TTL_MS,
                )
                outboxDao.enqueue(
                    OutboxEntity(
                        messageId = msgId,
                        targetPeerId = memberId,
                        envelopeJson = json.encodeToString(env),
                        createdAtMs = now,
                    )
                )
            }
            scope.launch { flushOutbox() }
            groupId
        }
    }

    suspend fun sendTextMessage(conversationId: String, text: String): Result<Unit> {
        return runCatching {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return@runCatching
            val profile = profileDao.getProfile() ?: error("Профиль не создан")
            val conversation = conversationDao.getConversation(conversationId) ?: error("Чат не найден")
            val messageId = UUID.randomUUID().toString()
            val now = System.currentTimeMillis()

            val msg = MessageEntity(
                messageId = messageId,
                conversationId = conversationId,
                senderPeerId = profile.peerId,
                senderName = profile.displayName,
                text = trimmed,
                timestampMs = now,
                status = MessageStatus.PENDING.name,
            )
            messageDao.insertMessage(msg)
            conversationDao.updateLastMessage(conversationId, trimmed, now)

            val payloadJson = json.encodeToString(DecryptedPayload(text = trimmed))
            enqueueMessageForConversation(profile, conversation, messageId, MessageKind.TEXT, payloadJson, now)
            scope.launch { flushOutbox() }
        }
    }

    suspend fun sendAttachmentMessage(conversationId: String, uri: Uri): Result<Unit> {
        return runCatching {
            val profile = profileDao.getProfile() ?: error("Профиль не создан")
            val conversation = conversationDao.getConversation(conversationId) ?: error("Чат не найден")
            val messageId = UUID.randomUUID().toString()
            val now = System.currentTimeMillis()

            val stored = attachmentStorage.copyFromUri(uri, messageId)
            val bytes = attachmentStorage.readBytes(stored.absolutePath)
            val isImage = stored.mimeType.startsWith("image/")
            val preview = if (isImage) "📷 Фото: ${stored.displayName}" else "📎 Файл: ${stored.displayName}"

            messageDao.insertMessage(
                MessageEntity(
                    messageId = messageId,
                    conversationId = conversationId,
                    senderPeerId = profile.peerId,
                    senderName = profile.displayName,
                    text = null,
                    attachmentPath = stored.absolutePath,
                    attachmentName = stored.displayName,
                    attachmentMime = stored.mimeType,
                    attachmentSize = stored.sizeBytes,
                    timestampMs = now,
                    status = MessageStatus.PENDING.name,
                )
            )
            conversationDao.updateLastMessage(conversationId, preview, now)

            val payloadJson = json.encodeToString(
                DecryptedPayload(
                    attachmentName = stored.displayName,
                    attachmentMime = stored.mimeType,
                    attachmentDataBase64 = CryptoEngine.b64Encode(bytes),
                )
            )
            enqueueMessageForConversation(profile, conversation, messageId, MessageKind.ATTACHMENT, payloadJson, now)
            scope.launch { flushOutbox() }
        }
    }

    private suspend fun enqueueMessageForConversation(
        profile: LocalProfileEntity,
        conversation: ConversationEntity,
        messageId: String,
        kind: MessageKind,
        payloadJson: String,
        timestampMs: Long,
    ) {
        val members = conversationDao.getMemberPeerIds(conversation.conversationId)
            .filter { it != profile.peerId }

        if (conversation.type == ConversationType.GROUP.name) {
            val groupKey = conversation.groupKeyBase64 ?: error("Отсутствует ключ группы")
            for (targetId in members) {
                val env = CryptoEngine.encryptGroup(
                    groupKeyBase64 = groupKey,
                    messageId = messageId,
                    conversationId = conversation.conversationId,
                    senderPeerId = profile.peerId,
                    senderDisplayName = profile.displayName,
                    senderPublicKeyBase64 = profile.publicKeyBase64,
                    senderPrivateKeyBase64 = profile.privateKeyBase64,
                    kind = kind,
                    plaintext = payloadJson,
                    timestampMs = timestampMs,
                    recipientPeerId = targetId,
                    hopsRemaining = DEFAULT_MESH_HOPS,
                    expiresAtMs = timestampMs + MESH_TTL_MS,
                )
                outboxDao.enqueue(
                    OutboxEntity(
                        messageId = messageId,
                        targetPeerId = targetId,
                        envelopeJson = json.encodeToString(env),
                        createdAtMs = timestampMs,
                    )
                )
            }
        } else {
            val targetId = members.firstOrNull() ?: error("Не найден собеседник")
            val peer = peerDao.getPeer(targetId)
            if (peer == null || peer.publicKeyBase64.isBlank()) {
                messageDao.updateStatus(messageId, MessageStatus.FAILED.name, null)
                error("Нет публичного ключа собеседника. Обменяйтесь кодом приглашения или дождитесь обнаружения.")
            }
            val env = CryptoEngine.encryptDirect(
                messageId = messageId,
                conversationId = conversation.conversationId,
                senderPeerId = profile.peerId,
                senderDisplayName = profile.displayName,
                senderPublicKeyBase64 = profile.publicKeyBase64,
                senderPrivateKeyBase64 = profile.privateKeyBase64,
                recipientPublicKeyBase64 = peer.publicKeyBase64,
                kind = kind,
                plaintext = payloadJson,
                timestampMs = timestampMs,
                recipientPeerId = targetId,
                hopsRemaining = DEFAULT_MESH_HOPS,
                expiresAtMs = timestampMs + MESH_TTL_MS,
            )
            outboxDao.enqueue(
                OutboxEntity(
                    messageId = messageId,
                    targetPeerId = targetId,
                    envelopeJson = json.encodeToString(env),
                    createdAtMs = timestampMs,
                )
            )
        }
    }

    suspend fun flushOutbox() {
        flushMutex.withLock {
            val pending = outboxDao.getAllPending()
            val now = System.currentTimeMillis()
            for (item in pending) {
                if (item.nextAttemptAtMs > now) continue
                val usedTransport = router.send(item.targetPeerId, item.messageId, item.envelopeJson)
                if (usedTransport != null) {
                    outboxDao.deleteById(item.outboxId)
                    messageDao.updateStatus(item.messageId, MessageStatus.SENT.name, usedTransport.name)
                } else {
                    // Offer opaque E2EE envelope to up to 2 nearby LAN/P2P peers as DTN mules
                    forwardAsMeshMule(item.messageId, item.targetPeerId, item.envelopeJson, senderPeerId = null, hopsRemaining = DEFAULT_MESH_HOPS - 1)
                    val backoff = (3_000L * (item.retryCount + 1).coerceAtMost(10))
                    outboxDao.markRetry(item.outboxId, now + backoff)
                }
            }
        }
    }

    suspend fun flushMeshRelayBundles() {
        meshMutex.withLock {
            val now = System.currentTimeMillis()
            meshRelayDao.deleteExpired(now)
            val bundles = meshRelayDao.getActiveBundles(now)
            for (bundle in bundles) {
                val delivered = router.send(bundle.recipientPeerId, bundle.messageId, bundle.envelopeJson)
                if (delivered != null) {
                    meshRelayDao.deleteBundle(bundle.messageId)
                    Log.i(TAG, "Delivered DTN mesh bundle ${bundle.messageId} to ${bundle.recipientPeerId} via $delivered")
                } else if (bundle.hopsRemaining > 0) {
                    forwardAsMeshMule(
                        messageId = bundle.messageId,
                        recipientPeerId = bundle.recipientPeerId,
                        envelopeJson = bundle.envelopeJson,
                        senderPeerId = bundle.senderPeerId,
                        hopsRemaining = bundle.hopsRemaining - 1,
                    )
                }
            }
        }
    }

    private suspend fun forwardAsMeshMule(
        messageId: String,
        recipientPeerId: String,
        envelopeJson: String,
        senderPeerId: String?,
        hopsRemaining: Int,
    ) {
        if (hopsRemaining < 0) return
        val localPeers = router.onlinePeers.value.entries
            .filter { (peerId, list) ->
                peerId != recipientPeerId &&
                    peerId != senderPeerId &&
                    !meshForwardedSet.contains("$messageId->$peerId") &&
                    list.any { it.transport == TransportType.LAN || it.transport == TransportType.NEARBY_P2P }
            }
            .take(MAX_MESH_FANOUT)

        if (localPeers.isEmpty()) return

        val forwardedJson = try {
            val env = json.decodeFromString<WireEnvelope>(envelopeJson)
            json.encodeToString(env.copy(hopsRemaining = hopsRemaining))
        } catch (_: Exception) {
            return
        }

        for ((neighborId, _) in localPeers) {
            val sent = router.send(neighborId, messageId, forwardedJson)
            if (sent != null) {
                meshForwardedSet.add("$messageId->$neighborId")
            }
        }
    }

    private suspend fun handleIncomingPacket(packetJson: String, transport: TransportType) {
        val profile = profileDao.getProfile() ?: return
        val envelope = try {
            json.decodeFromString<WireEnvelope>(packetJson)
        } catch (e: Exception) {
            Log.w(TAG, "Ignoring malformed WireEnvelope: ${e.message}")
            return
        }

        if (envelope.senderPeerId == profile.peerId) return

        // Mesh / DTN multi-hop forwarding: store & relay opaque E2EE packet without decrypting
        val targetPeerId = envelope.recipientPeerId
        if (targetPeerId != null && targetPeerId != profile.peerId) {
            if (!CryptoEngine.verifyEnvelopeSignature(envelope)) {
                Log.w(TAG, "Dropping invalid DTN bundle ${envelope.messageId}")
                return
            }
            val now = System.currentTimeMillis()
            val notExpired = envelope.expiresAtMs == 0L || envelope.expiresAtMs > now
            if (envelope.hopsRemaining > 0 && notExpired && meshRelayDao.getBundle(envelope.messageId) == null) {
                val decremented = envelope.copy(hopsRemaining = envelope.hopsRemaining - 1)
                meshRelayDao.upsertBundle(
                    MeshRelayBundleEntity(
                        messageId = decremented.messageId,
                        recipientPeerId = targetPeerId,
                        senderPeerId = decremented.senderPeerId,
                        envelopeJson = json.encodeToString(decremented),
                        hopsRemaining = decremented.hopsRemaining,
                        expiresAtMs = decremented.expiresAtMs,
                        receivedAtMs = now,
                    )
                )
                scope.launch { flushMeshRelayBundles() }
            }
            return
        }

        // Save/update sender's verified identity
        val existingPeer = peerDao.getPeer(envelope.senderPeerId)
        peerDao.upsertPeer(
            PeerEntity(
                peerId = envelope.senderPeerId,
                displayName = envelope.senderDisplayName.ifBlank { existingPeer?.displayName ?: envelope.senderPeerId },
                publicKeyBase64 = envelope.senderPublicKey,
                lastSeenMs = System.currentTimeMillis(),
                lastTransport = transport.name,
                lanHost = existingPeer?.lanHost,
                lanPort = existingPeer?.lanPort,
            )
        )

        val plaintext = try {
            if (envelope.conversationType == ConversationType.GROUP && envelope.kind != MessageKind.GROUP_INVITE) {
                val group = conversationDao.getConversation(envelope.conversationId) ?: return
                val groupKey = group.groupKeyBase64 ?: return
                CryptoEngine.decryptGroup(groupKey, envelope)
            } else {
                CryptoEngine.decryptDirect(profile.privateKeyBase64, envelope)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to verify/decrypt envelope ${envelope.messageId}: ${e.message}")
            return
        }

        val payload = try {
            json.decodeFromString<DecryptedPayload>(plaintext)
        } catch (e: Exception) {
            Log.w(TAG, "Invalid DecryptedPayload: ${e.message}")
            return
        }

        when (envelope.kind) {
            MessageKind.ACK -> {
                val ackId = payload.ackMessageId ?: return
                messageDao.updateStatus(ackId, MessageStatus.DELIVERED.name, transport.name)
            }

            MessageKind.GROUP_INVITE -> {
                val groupKey = payload.groupKeyBase64 ?: return
                val groupTitle = payload.groupTitle ?: "Группа"
                if (conversationDao.getConversation(envelope.conversationId) == null) {
                    conversationDao.upsertConversation(
                        ConversationEntity(
                            conversationId = envelope.conversationId,
                            type = ConversationType.GROUP.name,
                            title = groupTitle,
                            groupKeyBase64 = groupKey,
                            createdAtMs = envelope.timestampMs,
                            lastMessagePreview = "Вас добавили в группу",
                            lastMessageAtMs = envelope.timestampMs,
                            unreadCount = 1,
                        )
                    )
                }
                payload.groupMemberPeerIds.forEach { memberId ->
                    conversationDao.addMember(ConversationMemberEntity(envelope.conversationId, memberId))
                }
                sendAck(profile, envelope, transport)
            }

            MessageKind.TEXT -> {
                if (messageDao.getMessage(envelope.messageId) != null) {
                    sendAck(profile, envelope, transport)
                    return
                }
                ensureDirectConversationIfNeeded(envelope)
                val text = payload.text ?: ""
                messageDao.insertMessage(
                    MessageEntity(
                        messageId = envelope.messageId,
                        conversationId = envelope.conversationId,
                        senderPeerId = envelope.senderPeerId,
                        senderName = envelope.senderDisplayName,
                        text = text,
                        timestampMs = envelope.timestampMs,
                        status = MessageStatus.DELIVERED.name,
                        transportUsed = transport.name,
                    )
                )
                conversationDao.updateLastMessage(envelope.conversationId, text, envelope.timestampMs)
                if (activeConversationId != envelope.conversationId) {
                    conversationDao.incrementUnread(envelope.conversationId)
                }
                sendAck(profile, envelope, transport)
            }

            MessageKind.ATTACHMENT -> {
                if (messageDao.getMessage(envelope.messageId) != null) {
                    sendAck(profile, envelope, transport)
                    return
                }
                ensureDirectConversationIfNeeded(envelope)
                val dataB64 = payload.attachmentDataBase64 ?: return
                val fileName = payload.attachmentName ?: "file"
                val mime = payload.attachmentMime ?: "application/octet-stream"
                val bytes = CryptoEngine.b64Decode(dataB64)
                val stored = attachmentStorage.saveBytes(envelope.messageId, fileName, mime, bytes)
                val preview = if (mime.startsWith("image/")) "📷 Фото: $fileName" else "📎 Файл: $fileName"

                messageDao.insertMessage(
                    MessageEntity(
                        messageId = envelope.messageId,
                        conversationId = envelope.conversationId,
                        senderPeerId = envelope.senderPeerId,
                        senderName = envelope.senderDisplayName,
                        text = null,
                        attachmentPath = stored.absolutePath,
                        attachmentName = stored.displayName,
                        attachmentMime = stored.mimeType,
                        attachmentSize = stored.sizeBytes,
                        timestampMs = envelope.timestampMs,
                        status = MessageStatus.DELIVERED.name,
                        transportUsed = transport.name,
                    )
                )
                conversationDao.updateLastMessage(envelope.conversationId, preview, envelope.timestampMs)
                if (activeConversationId != envelope.conversationId) {
                    conversationDao.incrementUnread(envelope.conversationId)
                }
                sendAck(profile, envelope, transport)
            }
        }
    }

    private suspend fun ensureDirectConversationIfNeeded(envelope: WireEnvelope) {
        if (envelope.conversationType != ConversationType.DIRECT) return
        val profile = profileDao.getProfile() ?: return
        if (conversationDao.getConversation(envelope.conversationId) == null) {
            conversationDao.upsertConversation(
                ConversationEntity(
                    conversationId = envelope.conversationId,
                    type = ConversationType.DIRECT.name,
                    title = envelope.senderDisplayName.ifBlank { envelope.senderPeerId },
                    createdAtMs = envelope.timestampMs,
                )
            )
            conversationDao.addMember(ConversationMemberEntity(envelope.conversationId, profile.peerId))
            conversationDao.addMember(ConversationMemberEntity(envelope.conversationId, envelope.senderPeerId))
        }
    }

    private suspend fun sendAck(
        profile: LocalProfileEntity,
        originalEnvelope: WireEnvelope,
        preferredTransport: TransportType,
    ) {
        try {
            val ackId = UUID.randomUUID().toString()
            val ackPayload = json.encodeToString(DecryptedPayload(ackMessageId = originalEnvelope.messageId))
            val ackEnv = CryptoEngine.encryptDirect(
                messageId = ackId,
                conversationId = originalEnvelope.conversationId,
                senderPeerId = profile.peerId,
                senderDisplayName = profile.displayName,
                senderPublicKeyBase64 = profile.publicKeyBase64,
                senderPrivateKeyBase64 = profile.privateKeyBase64,
                recipientPublicKeyBase64 = originalEnvelope.senderPublicKey,
                kind = MessageKind.ACK,
                plaintext = ackPayload,
                recipientPeerId = originalEnvelope.senderPeerId,
                hopsRemaining = DEFAULT_MESH_HOPS,
                expiresAtMs = System.currentTimeMillis() + MESH_TTL_MS,
            )
            val ackJson = json.encodeToString(ackEnv)
            router.send(originalEnvelope.senderPeerId, ackId, ackJson)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to send ACK over $preferredTransport: ${e.message}")
        }
    }

    fun getStorageStatsBytes(): Long = attachmentStorage.getTotalStorageBytes()

    suspend fun getCurrentProfile(): LocalProfileEntity? = profileDao.observeProfile().firstOrNull()

    companion object {
        private const val TAG = "MessengerEngine"
        private const val DEFAULT_MESH_HOPS = 4
        private const val MAX_MESH_FANOUT = 2
        private const val MESH_TTL_MS = 24L * 60L * 60L * 1000L // 24 hours
    }
}
