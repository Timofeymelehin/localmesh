package com.localmesh.messenger.crypto

import com.localmesh.messenger.protocol.ConversationType
import com.localmesh.messenger.protocol.MessageKind
import com.localmesh.messenger.protocol.PeerInvite
import com.localmesh.messenger.protocol.WireEnvelope
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class IdentityKeyPair(
    val peerId: String,
    val publicKeyBase64: String,
    val privateKeyBase64: String,
)

/**
 * End-to-End Encryption engine using pure JCA (runs on Android API 26+ and JVM unit tests).
 * - Identity & Key Agreement: EC P-256 (secp256r1) + ECDH
 * - Key Derivation: HKDF-SHA256
 * - Symmetric AEAD: AES-256-GCM (12-byte random IV, 128-bit tag)
 * - Authenticity: SHA256withECDSA over canonical envelope fields
 */
object CryptoEngine {
    private const val EC_CURVE = "secp256r1"
    private const val AES_CIPHER = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128
    private const val GCM_IV_BYTES = 12
    private const val SIGN_ALGO = "SHA256withECDSA"
    private const val HKDF_INFO = "LocalMesh-E2EE-v1"
    private const val INVITE_PREFIX = "localmesh://"

    private val secureRandom = SecureRandom()
    private val json = Json { ignoreUnknownKeys = true }

    fun generateIdentityKeyPair(): IdentityKeyPair {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec(EC_CURVE), secureRandom)
        val kp: KeyPair = kpg.generateKeyPair()
        val pubBytes = kp.public.encoded
        val privBytes = kp.private.encoded
        return IdentityKeyPair(
            peerId = derivePeerId(pubBytes),
            publicKeyBase64 = b64Encode(pubBytes),
            privateKeyBase64 = b64Encode(privBytes),
        )
    }

    fun derivePeerId(publicKeyBytes: ByteArray): String {
        val hash = MessageDigest.getInstance("SHA-256").digest(publicKeyBytes)
        val hex = hash.take(8).joinToString("") { "%02X".format(it) }
        return hex.chunked(4).joinToString("-")
    }

    fun generateGroupKeyBase64(): String {
        val key = ByteArray(32)
        secureRandom.nextBytes(key)
        return b64Encode(key)
    }

    fun decodePublicKey(publicKeyBase64: String): PublicKey {
        val bytes = b64Decode(publicKeyBase64)
        return KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(bytes))
    }

    fun decodePrivateKey(privateKeyBase64: String): PrivateKey {
        val bytes = b64Decode(privateKeyBase64)
        return KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(bytes))
    }

    fun encryptDirect(
        messageId: String,
        conversationId: String,
        senderPeerId: String,
        senderDisplayName: String,
        senderPublicKeyBase64: String,
        senderPrivateKeyBase64: String,
        recipientPublicKeyBase64: String,
        kind: MessageKind,
        plaintext: String,
        timestampMs: Long = System.currentTimeMillis(),
        recipientPeerId: String? = null,
        hopsRemaining: Int = 4,
        expiresAtMs: Long = 0L,
    ): WireEnvelope {
        val sharedKey = deriveDirectAesKey(senderPrivateKeyBase64, recipientPublicKeyBase64)
        return encryptWithKey(
            aesKey = sharedKey,
            messageId = messageId,
            conversationId = conversationId,
            conversationType = ConversationType.DIRECT,
            senderPeerId = senderPeerId,
            senderDisplayName = senderDisplayName,
            senderPublicKeyBase64 = senderPublicKeyBase64,
            senderPrivateKeyBase64 = senderPrivateKeyBase64,
            kind = kind,
            plaintext = plaintext,
            timestampMs = timestampMs,
            recipientPeerId = recipientPeerId,
            hopsRemaining = hopsRemaining,
            expiresAtMs = expiresAtMs,
        )
    }

    fun decryptDirect(
        recipientPrivateKeyBase64: String,
        envelope: WireEnvelope,
    ): String {
        verifySignatureOrThrow(envelope)
        val sharedKey = deriveDirectAesKey(recipientPrivateKeyBase64, envelope.senderPublicKey)
        return decryptWithKey(sharedKey, envelope)
    }

    fun encryptGroup(
        groupKeyBase64: String,
        messageId: String,
        conversationId: String,
        senderPeerId: String,
        senderDisplayName: String,
        senderPublicKeyBase64: String,
        senderPrivateKeyBase64: String,
        kind: MessageKind,
        plaintext: String,
        timestampMs: Long = System.currentTimeMillis(),
        recipientPeerId: String? = null,
        hopsRemaining: Int = 4,
        expiresAtMs: Long = 0L,
    ): WireEnvelope {
        val groupKey = b64Decode(groupKeyBase64)
        require(groupKey.size == 32) { "Group key must be 32 bytes" }
        return encryptWithKey(
            aesKey = groupKey,
            messageId = messageId,
            conversationId = conversationId,
            conversationType = ConversationType.GROUP,
            senderPeerId = senderPeerId,
            senderDisplayName = senderDisplayName,
            senderPublicKeyBase64 = senderPublicKeyBase64,
            senderPrivateKeyBase64 = senderPrivateKeyBase64,
            kind = kind,
            plaintext = plaintext,
            timestampMs = timestampMs,
            recipientPeerId = recipientPeerId,
            hopsRemaining = hopsRemaining,
            expiresAtMs = expiresAtMs,
        )
    }

    fun decryptGroup(
        groupKeyBase64: String,
        envelope: WireEnvelope,
    ): String {
        verifySignatureOrThrow(envelope)
        val groupKey = b64Decode(groupKeyBase64)
        require(groupKey.size == 32) { "Group key must be 32 bytes" }
        return decryptWithKey(groupKey, envelope)
    }

    fun verifyEnvelopeSignature(envelope: WireEnvelope): Boolean {
        return try {
            val pubKey = decodePublicKey(envelope.senderPublicKey)
            val derived = derivePeerId(pubKey.encoded)
            if (derived != envelope.senderPeerId) return false
            val sig = Signature.getInstance(SIGN_ALGO)
            sig.initVerify(pubKey)
            sig.update(canonicalSigningInput(envelope))
            sig.verify(b64Decode(envelope.signatureBase64))
        } catch (_: Exception) {
            false
        }
    }

    fun encodeInviteCode(invite: PeerInvite): String {
        val raw = json.encodeToString(invite).toByteArray(StandardCharsets.UTF_8)
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
        return INVITE_PREFIX + encoded
    }

    fun decodeInviteCode(code: String): PeerInvite {
        val trimmed = code.trim()
        require(trimmed.startsWith(INVITE_PREFIX)) { "Код должен начинаться с $INVITE_PREFIX" }
        val payload = trimmed.removePrefix(INVITE_PREFIX)
        val decoded = Base64.getUrlDecoder().decode(payload)
        val invite = json.decodeFromString<PeerInvite>(String(decoded, StandardCharsets.UTF_8))
        val derived = derivePeerId(decodePublicKey(invite.publicKeyBase64).encoded)
        require(derived == invite.peerId) { "Неверная подпись идентификатора в коде приглашения" }
        return invite
    }

    fun directConversationId(peerA: String, peerB: String): String {
        return listOf(peerA, peerB).sorted().joinToString("_")
    }

    private fun encryptWithKey(
        aesKey: ByteArray,
        messageId: String,
        conversationId: String,
        conversationType: ConversationType,
        senderPeerId: String,
        senderDisplayName: String,
        senderPublicKeyBase64: String,
        senderPrivateKeyBase64: String,
        kind: MessageKind,
        plaintext: String,
        timestampMs: Long,
        recipientPeerId: String?,
        hopsRemaining: Int,
        expiresAtMs: Long,
    ): WireEnvelope {
        val iv = ByteArray(GCM_IV_BYTES)
        secureRandom.nextBytes(iv)
        val cipher = Cipher.getInstance(AES_CIPHER)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
        val ciphertext = cipher.doFinal(plaintext.toByteArray(StandardCharsets.UTF_8))

        val ivB64 = b64Encode(iv)
        val ctB64 = b64Encode(ciphertext)
        val unsigned = WireEnvelope(
            messageId = messageId,
            conversationId = conversationId,
            conversationType = conversationType,
            senderPeerId = senderPeerId,
            senderDisplayName = senderDisplayName,
            senderPublicKey = senderPublicKeyBase64,
            kind = kind,
            ivBase64 = ivB64,
            ciphertextBase64 = ctB64,
            signatureBase64 = "",
            timestampMs = timestampMs,
            recipientPeerId = recipientPeerId,
            hopsRemaining = hopsRemaining,
            expiresAtMs = expiresAtMs,
        )

        val privKey = decodePrivateKey(senderPrivateKeyBase64)
        val sig = Signature.getInstance(SIGN_ALGO)
        sig.initSign(privKey, secureRandom)
        sig.update(canonicalSigningInput(unsigned))
        val signatureB64 = b64Encode(sig.sign())

        return unsigned.copy(signatureBase64 = signatureB64)
    }

    private fun decryptWithKey(aesKey: ByteArray, envelope: WireEnvelope): String {
        val iv = b64Decode(envelope.ivBase64)
        val ciphertext = b64Decode(envelope.ciphertextBase64)
        val cipher = Cipher.getInstance(AES_CIPHER)
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
        val plain = cipher.doFinal(ciphertext)
        return String(plain, StandardCharsets.UTF_8)
    }

    private fun verifySignatureOrThrow(envelope: WireEnvelope) {
        if (!verifyEnvelopeSignature(envelope)) {
            throw SecurityException("Invalid envelope signature or senderPeerId mismatch")
        }
    }

    private fun canonicalSigningInput(env: WireEnvelope): ByteArray {
        val str = listOf(
            env.messageId,
            env.conversationId,
            env.conversationType.name,
            env.senderPeerId,
            env.kind.name,
            env.ivBase64,
            env.ciphertextBase64,
            env.timestampMs.toString(),
        ).joinToString("|")
        return str.toByteArray(StandardCharsets.UTF_8)
    }

    private fun deriveDirectAesKey(privateKeyBase64: String, peerPublicKeyBase64: String): ByteArray {
        val privKey = decodePrivateKey(privateKeyBase64)
        val pubKey = decodePublicKey(peerPublicKeyBase64)
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(privKey)
        ka.doPhase(pubKey, true)
        val sharedSecret = ka.generateSecret()
        return hkdfSha256(sharedSecret, HKDF_INFO.toByteArray(StandardCharsets.UTF_8), 32)
    }

    private fun hkdfSha256(ikm: ByteArray, info: ByteArray, length: Int): ByteArray {
        val zeroSalt = ByteArray(32)
        val prk = hmacSha256(zeroSalt, ikm)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        mac.update(info)
        mac.update(0x01.toByte())
        return mac.doFinal().copyOf(length)
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    fun b64Encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
    fun b64Decode(b64: String): ByteArray = Base64.getDecoder().decode(b64)
}
