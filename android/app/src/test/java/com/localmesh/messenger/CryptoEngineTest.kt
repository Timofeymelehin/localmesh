package com.localmesh.messenger

import com.localmesh.messenger.crypto.CryptoEngine
import com.localmesh.messenger.protocol.MessageKind
import com.localmesh.messenger.protocol.PeerInvite
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CryptoEngineTest {

    @Test
    fun directEncryptDecryptRoundtrip() {
        val alice = CryptoEngine.generateIdentityKeyPair()
        val bob = CryptoEngine.generateIdentityKeyPair()
        val convId = CryptoEngine.directConversationId(alice.peerId, bob.peerId)
        val secretText = "Привет, это локальное E2EE-сообщение! 🔒"

        val envelope = CryptoEngine.encryptDirect(
            messageId = "msg-1",
            conversationId = convId,
            senderPeerId = alice.peerId,
            senderDisplayName = "Alice",
            senderPublicKeyBase64 = alice.publicKeyBase64,
            senderPrivateKeyBase64 = alice.privateKeyBase64,
            recipientPublicKeyBase64 = bob.publicKeyBase64,
            kind = MessageKind.TEXT,
            plaintext = secretText,
        )

        assertTrue(CryptoEngine.verifyEnvelopeSignature(envelope))
        assertNotEquals(secretText, envelope.ciphertextBase64)

        val decrypted = CryptoEngine.decryptDirect(bob.privateKeyBase64, envelope)
        assertEquals(secretText, decrypted)
    }

    @Test
    fun directTamperedCiphertextIsRejected() {
        val alice = CryptoEngine.generateIdentityKeyPair()
        val bob = CryptoEngine.generateIdentityKeyPair()
        val env = CryptoEngine.encryptDirect(
            messageId = "msg-tamper",
            conversationId = "conv-1",
            senderPeerId = alice.peerId,
            senderDisplayName = "Alice",
            senderPublicKeyBase64 = alice.publicKeyBase64,
            senderPrivateKeyBase64 = alice.privateKeyBase64,
            recipientPublicKeyBase64 = bob.publicKeyBase64,
            kind = MessageKind.TEXT,
            plaintext = "secret",
        )

        val rawCt = CryptoEngine.b64Decode(env.ciphertextBase64)
        rawCt[0] = (rawCt[0].toInt() xor 0xFF).toByte()
        val tampered = env.copy(ciphertextBase64 = CryptoEngine.b64Encode(rawCt))

        assertFalse(CryptoEngine.verifyEnvelopeSignature(tampered))
        try {
            CryptoEngine.decryptDirect(bob.privateKeyBase64, tampered)
            fail("Expected SecurityException for tampered envelope")
        } catch (_: SecurityException) {
            // Expected
        }
    }

    @Test
    fun directWrongSenderKeyRejected() {
        val alice = CryptoEngine.generateIdentityKeyPair()
        val bob = CryptoEngine.generateIdentityKeyPair()
        val mallory = CryptoEngine.generateIdentityKeyPair()

        val env = CryptoEngine.encryptDirect(
            messageId = "msg-spoof",
            conversationId = "conv-1",
            senderPeerId = alice.peerId,
            senderDisplayName = "Alice",
            senderPublicKeyBase64 = alice.publicKeyBase64,
            senderPrivateKeyBase64 = alice.privateKeyBase64,
            recipientPublicKeyBase64 = bob.publicKeyBase64,
            kind = MessageKind.TEXT,
            plaintext = "hello",
        )

        val spoofed = env.copy(senderPublicKey = mallory.publicKeyBase64)
        assertFalse(CryptoEngine.verifyEnvelopeSignature(spoofed))
    }

    @Test
    fun groupEncryptDecryptRoundtrip() {
        val alice = CryptoEngine.generateIdentityKeyPair()
        val groupKey = CryptoEngine.generateGroupKeyBase64()
        val env = CryptoEngine.encryptGroup(
            groupKeyBase64 = groupKey,
            messageId = "grp-msg-1",
            conversationId = "grp_123",
            senderPeerId = alice.peerId,
            senderDisplayName = "Alice",
            senderPublicKeyBase64 = alice.publicKeyBase64,
            senderPrivateKeyBase64 = alice.privateKeyBase64,
            kind = MessageKind.TEXT,
            plaintext = "Сообщение в зашифрованную группу",
        )

        val decrypted = CryptoEngine.decryptGroup(groupKey, env)
        assertEquals("Сообщение в зашифрованную группу", decrypted)

        val wrongKey = CryptoEngine.generateGroupKeyBase64()
        try {
            CryptoEngine.decryptGroup(wrongKey, env)
            fail("Expected decryption failure with wrong group key")
        } catch (_: Exception) {
            // Expected AEADBadTagException
        }
    }

    @Test
    fun inviteCodeRoundtripAndValidation() {
        val alice = CryptoEngine.generateIdentityKeyPair()
        val invite = PeerInvite(
            peerId = alice.peerId,
            displayName = "Алиса",
            publicKeyBase64 = alice.publicKeyBase64,
        )
        val code = CryptoEngine.encodeInviteCode(invite)
        assertTrue(code.startsWith("localmesh://"))
        val decoded = CryptoEngine.decodeInviteCode(code)
        assertEquals(invite, decoded)

        try {
            CryptoEngine.decodeInviteCode("invalid://code")
            fail("Expected IllegalArgumentException for invalid invite prefix")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun meshHopDecrementPreservesSignatureAndDecrypts() {
        val alice = CryptoEngine.generateIdentityKeyPair()
        val bob = CryptoEngine.generateIdentityKeyPair()
        val original = CryptoEngine.encryptDirect(
            messageId = "mesh-1",
            conversationId = CryptoEngine.directConversationId(alice.peerId, bob.peerId),
            senderPeerId = alice.peerId,
            senderDisplayName = "Alice",
            senderPublicKeyBase64 = alice.publicKeyBase64,
            senderPrivateKeyBase64 = alice.privateKeyBase64,
            recipientPublicKeyBase64 = bob.publicKeyBase64,
            kind = MessageKind.TEXT,
            plaintext = "Передано через соседа в лесу",
            recipientPeerId = bob.peerId,
            hopsRemaining = 4,
            expiresAtMs = System.currentTimeMillis() + 60_000L,
        )

        val hop1 = original.copy(hopsRemaining = original.hopsRemaining - 1)
        val hop2 = hop1.copy(hopsRemaining = hop1.hopsRemaining - 1)

        assertEquals(bob.peerId, hop2.recipientPeerId)
        assertEquals(2, hop2.hopsRemaining)
        assertTrue(CryptoEngine.verifyEnvelopeSignature(hop2))
        assertEquals("Передано через соседа в лесу", CryptoEngine.decryptDirect(bob.privateKeyBase64, hop2))
    }
}
