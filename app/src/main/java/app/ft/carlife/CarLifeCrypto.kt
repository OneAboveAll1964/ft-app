package app.ft.carlife

import android.util.Base64
import app.ft.core.DiagLog
import java.security.KeyFactory
import java.security.SecureRandom
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * Manages Baidu CarLife's optional session content encryption.
 *
 * Handshake progression:
 * 1. [aesKeyRequest] generates a 16-byte ASCII AES-128 key and wraps it with the head unit's RSA public key.
 * 2. [armIncoming] enables decryption of incoming messages once the AES key request is sent.
 * 3. [enableOutgoing] activates encryption of outgoing payloads after `HU_AES_REC_RESPONSE`.
 */
class CarLifeCrypto {
    @Volatile var started = false
    @Volatile private var key: SecretKeySpec? = null
    @Volatile private var incoming = false
    @Volatile private var outgoing = false
    private var decryptFailureLogged = false

    /** Whether outgoing encryption is fully active. */
    val active: Boolean get() = outgoing

    /** Clears all key material and encryption state for a new or reset session. */
    @Synchronized
    fun reset() {
        started = false
        key = null
        incoming = false
        outgoing = false
        decryptFailureLogged = false
    }

    /**
     * Generates a fresh 16-byte ASCII AES key, stores it as the pending session key, and returns
     * the Base64-encoded RSA/PKCS1-wrapped key for `CMD_MD_AES_KEY_SEND_REQUEST`, or `null` if invalid.
     */
    @Synchronized
    fun aesKeyRequest(rsaPublicKeyBase64: String): String? {
        key = null
        incoming = false
        outgoing = false
        decryptFailureLogged = false
        return runCatching {
            val spki = Base64.decode(rsaPublicKeyBase64.trim(), Base64.NO_WRAP)
            val pub = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(spki))
            val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
            val rnd = SecureRandom()
            // Baidu CarLife uses a 16-character alphanumeric ASCII string as the raw 128-bit AES key.
            val k = String(CharArray(16) { alphabet[rnd.nextInt(alphabet.length)] })
            val c = Cipher.getInstance("RSA/ECB/PKCS1Padding")
            c.init(Cipher.ENCRYPT_MODE, pub)
            val wrapped = c.doFinal(k.toByteArray(Charsets.UTF_8))
            val request = Base64.encodeToString(wrapped, Base64.NO_WRAP)
            key = SecretKeySpec(k.toByteArray(Charsets.UTF_8), "AES")
            request
        }.getOrNull()
    }

    /** Enables decryption of incoming payloads once the wrapped AES key has been sent to the head unit. */
    @Synchronized
    fun armIncoming() { incoming = true }

    /**
     * Activates outgoing AES encryption after the head unit acknowledges the AES key.
     * Returns `false` if no key is pending, incoming decryption isn't armed, or outgoing is already active.
     */
    @Synchronized
    fun enableOutgoing(): Boolean {
        if (key == null || !incoming || outgoing) return false
        outgoing = true
        return true
    }

    /** Encrypts the body after [prefixBytes], leaving room for the caller to fill the cleartext header. */
    fun encryptOut(payload: ByteArray, prefixBytes: Int = 0): ByteArray {
        val length = payload.size - prefixBytes
        if (length == 0) return payload
        val k = synchronized(this) { if (outgoing) key else null } ?: return payload
        val c = Cipher.getInstance("AES/ECB/PKCS5Padding")
        c.init(Cipher.ENCRYPT_MODE, k)
        if (prefixBytes == 0) return c.doFinal(payload)
        return ByteArray(prefixBytes + c.getOutputSize(length)).also {
            c.doFinal(payload, prefixBytes, length, it, prefixBytes)
        }
    }

    /**
     * Decrypts [payload] with AES/ECB/PKCS5Padding when incoming decryption is armed.
     * Falls back to returning the original bytes if decryption fails, as late handshake messages may still be plaintext.
     */
    fun decryptIn(payload: ByteArray): ByteArray {
        if (payload.isEmpty()) return payload
        val k = synchronized(this) { if (incoming) key else null } ?: return payload
        return try {
            val c = Cipher.getInstance("AES/ECB/PKCS5Padding")
            c.init(Cipher.DECRYPT_MODE, k)
            c.doFinal(payload)
        } catch (e: java.security.GeneralSecurityException) {
            // Log at most once per key incarnation to avoid flooding diagnostics on unencrypted replies.
            val report = synchronized(this) {
                if (key !== k || decryptFailureLogged) false
                else { decryptFailureLogged = true; true }
            }
            // Handshake replies can still be plaintext after incoming AES is armed.
            if (report) DiagLog.d("CarLife", "Incoming AES decryption failed, falling back to plaintext | bytes=${payload.size} error=${e.javaClass.simpleName}")
            payload
        }
    }
}
