package com.example.protocol

import java.io.InputStream
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Provides authenticated end-to-end encrypted framing over raw offline TCP sockets:
 * 1. Ephemeral ECDH (secp256r1) key agreement per session.
 * 2. Pairing-token bound SHA-256 key derivation + HMAC verification (rejects unauthorized peers).
 * 3. AES-256-GCM authenticated encryption with monotonic 96-bit nonces per direction.
 * Works identically on Android 8–16+ and local JVM tests with zero external crypto dependencies.
 */
object CryptoHelper {

    private val secureRandom = SecureRandom()

    fun generatePairingToken(): String {
        val bytes = ByteArray(24) // 192-bit CSPRNG pairing token
        secureRandom.nextBytes(bytes)
        return bytes.toHex()
    }

    fun generateSessionId(): String {
        val bytes = ByteArray(12)
        secureRandom.nextBytes(bytes)
        return bytes.toHex()
    }

    fun generateEcdhKeyPair(): KeyPair {
        val gen = KeyPairGenerator.getInstance("EC")
        gen.initialize(ECGenParameterSpec("secp256r1"), secureRandom)
        return gen.generateKeyPair()
    }

    fun deriveSharedSecret(ownKeyPair: KeyPair, peerPublicKeyBytes: ByteArray): ByteArray {
        val pubKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(peerPublicKeyBytes))
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(ownKeyPair.private)
        ka.doPhase(pubKey, true)
        return ka.generateSecret()
    }

    fun computeAuthProof(pairingToken: String, sessionId: String, sharedSecret: ByteArray, role: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(pairingToken.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        mac.update(sessionId.toByteArray(Charsets.UTF_8))
        mac.update(role.toByteArray(Charsets.UTF_8))
        mac.update(sharedSecret)
        return mac.doFinal()
    }

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    fun deriveSessionCipher(
        sharedSecret: ByteArray,
        pairingToken: String,
        sessionId: String,
        isInitiator: Boolean,
    ): SessionCipher {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(sharedSecret)
        md.update(pairingToken.toByteArray(Charsets.UTF_8))
        md.update(sessionId.toByteArray(Charsets.UTF_8))
        md.update("suii_v1_aes_gcm".toByteArray(Charsets.UTF_8))
        val keyBytes = md.digest()

        val sendPrefix = sha256Prefix4(keyBytes, if (isInitiator) "c2s" else "s2c")
        val recvPrefix = sha256Prefix4(keyBytes, if (isInitiator) "s2c" else "c2s")
        return SessionCipher(
            secretKey = SecretKeySpec(keyBytes, "AES"),
            sendNoncePrefix = sendPrefix,
            recvNoncePrefix = recvPrefix,
        )
    }

    private fun sha256Prefix4(key: ByteArray, label: String): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(key)
        md.update(label.toByteArray(Charsets.UTF_8))
        return md.digest().copyOfRange(0, 4)
    }

    fun sha256Stream(stream: InputStream, bufferSize: Int = ProtocolConstants.DEFAULT_CHUNK_SIZE): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(bufferSize)
        while (true) {
            val read = stream.read(buffer)
            if (read <= 0) break
            md.update(buffer, 0, read)
        }
        return md.digest().toHex()
    }

    fun sha256Bytes(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

    fun ByteArray.toHex(): String {
        val chars = CharArray(size * 2)
        val hex = "0123456789abcdef"
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            chars[i * 2] = hex[v ushr 4]
            chars[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(chars)
    }
}

class SessionCipher(
    private val secretKey: SecretKeySpec,
    private val sendNoncePrefix: ByteArray,
    private val recvNoncePrefix: ByteArray,
) {
    private var sendCounter: Long = 0L
    private var recvCounter: Long = 0L
    private val encryptCipher = Cipher.getInstance("AES/GCM/NoPadding")
    private val decryptCipher = Cipher.getInstance("AES/GCM/NoPadding")
    private val sendNonce = ByteArray(12).also { System.arraycopy(sendNoncePrefix, 0, it, 0, 4) }
    private val recvNonce = ByteArray(12).also { System.arraycopy(recvNoncePrefix, 0, it, 0, 4) }

    @Synchronized
    fun encrypt(plaintext: ByteArray): ByteArray {
        writeCounter(sendNonce, sendCounter++)
        encryptCipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(128, sendNonce))
        return encryptCipher.doFinal(plaintext)
    }

    @Synchronized
    fun encryptSlice(plaintext: ByteArray, offset: Int, length: Int): ByteArray {
        writeCounter(sendNonce, sendCounter++)
        encryptCipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(128, sendNonce))
        return encryptCipher.doFinal(plaintext, offset, length)
    }

    /**
     * Zero-allocation hot path: encrypts directly into caller-provided [outBuf]
     * (must be at least length + 16 bytes) and returns ciphertext byte count.
     */
    @Synchronized
    fun encryptInto(plaintext: ByteArray, offset: Int, length: Int, outBuf: ByteArray): Int {
        writeCounter(sendNonce, sendCounter++)
        encryptCipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(128, sendNonce))
        return encryptCipher.doFinal(plaintext, offset, length, outBuf, 0)
    }

    @Synchronized
    fun decrypt(ciphertext: ByteArray): ByteArray {
        writeCounter(recvNonce, recvCounter++)
        decryptCipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, recvNonce))
        return decryptCipher.doFinal(ciphertext)
    }

    /**
     * Zero-allocation hot path: decrypts directly into caller-provided [outBuf]
     * and returns plaintext byte count.
     */
    @Synchronized
    fun decryptInto(ciphertext: ByteArray, offset: Int, length: Int, outBuf: ByteArray): Int {
        writeCounter(recvNonce, recvCounter++)
        decryptCipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, recvNonce))
        return decryptCipher.doFinal(ciphertext, offset, length, outBuf, 0)
    }

    private fun writeCounter(nonce: ByteArray, counter: Long) {
        nonce[4] = (counter ushr 56).toByte()
        nonce[5] = (counter ushr 48).toByte()
        nonce[6] = (counter ushr 40).toByte()
        nonce[7] = (counter ushr 32).toByte()
        nonce[8] = (counter ushr 24).toByte()
        nonce[9] = (counter ushr 16).toByte()
        nonce[10] = (counter ushr 8).toByte()
        nonce[11] = counter.toByte()
    }
}
