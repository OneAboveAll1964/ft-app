package app.ft.iccoa

import app.ft.core.ProtoWriter
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Normal (PIN) or Quick (pinned car identity) ICCOA SignIn handshake. Keys and PIN are scoped to one connection.
 *
 * @property pin Six-digit pairing PIN for Normal auth, or `null` when using [pinnedCarIdentity].
 * @property clientId Hex client identifier from [IccoaClientProfile].
 * @property model Device model string advertised to the car.
 * @property identity Long-lived or connection-scoped P-256 signing key pair.
 * @property pinnedCarIdentity Uncompressed 64-byte (`X || Y`) P-256 public key of a previously trusted car.
 */
class IccoaAuth(private val pin: String?, private val clientId: String, private val model: String,
    private val identity: KeyPair = newKeyPair(), private val pinnedCarIdentity: ByteArray? = null) {
    private val agreement = newKeyPair()
    private val nonce = ByteArray(32).also(SecureRandom()::nextBytes)

    /** The verified identity is only eligible for persistence after CONTROL is authenticated. */
    var verifiedCarIdentity: ByteArray? = null
        private set

    /** `true` when authenticating via a previously pinned car identity instead of a PIN. */
    val quick: Boolean get() = pinnedCarIdentity != null

    init {
        require((pin == null) == (pinnedCarIdentity != null)) { "Exactly one ICCOA authentication method is required" }
        if (pin != null) require(pin.matches(Regex("[0-9]{6}"))) { "PIN must contain six digits" }
        // Uncompressed secp256r1 point coordinates (32-byte X + 32-byte Y) without 0x04 prefix.
        if (pinnedCarIdentity != null) require(pinnedCarIdentity.size == 64) { "Invalid pinned car key" }
    }

    /**
     * Builds the serialized SignIn request payload containing the client's ephemeral ECDH key,
     * nonce, ECDSA signature, and (for Normal auth) the client identity key and PIN HMAC.
     */
    fun request(): ByteArray {
        val identityBytes = publicBytes(identity.public as ECPublicKey)
        val agreementBytes = publicBytes(agreement.public as ECPublicKey)
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(identity.private)
            update(agreementBytes + nonce)
            sign()
        }
        val request = ProtoWriter().int32(1, 1793)
        // OEM QUICK intentionally omits authPk, authPkHmac and userConfirmed.
        if (pin != null) request.bytes(2, identityBytes).bytes(3, pinMac(pin, identityBytes, nonce))
        request.bytes(4, agreementBytes).bytes(5, signature).bytes(6, nonce)
            .string(7, clientId).string(8, model)
        if (pin != null) request.int32(9, 1)
        return request.int32(10, 769).string(11, model).toByteArray()
    }

    /**
     * Verifies the car's SignIn response and derives the 16-byte AES-GCM [IccoaControl.Cipher].
     *
     * Throws [IccoaHandshakeException] if the receiver reports an error, PIN MAC verification fails,
     * the car identity mismatches the pinned key, or the ECDSA agreement signature is invalid.
     */
    fun accept(response: ByteArray, onProgress: (String) -> Unit = {}): IccoaControl.Cipher {
        onProgress("parse-response")
        val fields = IccoaControl.Fields(response)
        onProgress("response-fields ${fields.shape()}")
        val result = fields.number(7)
        onProgress("receiver-result=$result")
        if (result != 0L) throw IccoaHandshakeException(IccoaHandshakeException.Reason.RESPONSE_RESULT, result)
        // QUICK may omit authPk: only the previously pinned car identity is trusted.
        // NORMAL must still supply the server identity in the wire response.
        val responseIdentity = if (quick) fields.optionalBytes(2) ?: ByteArray(0) else fields.bytes(2)
        val carIdentity = if (quick) {
            val known = pinnedCarIdentity ?: error("No pinned car key")
            // Some OEM builds omit authPk during QUICK; if present it must match.
            if (responseIdentity.isNotEmpty() && !MessageDigest.isEqual(responseIdentity, known))
                throw IccoaHandshakeException(IccoaHandshakeException.Reason.TRUSTED_IDENTITY_MISMATCH)
            known
        } else responseIdentity.also {
            if (it.size != 64) throw IccoaHandshakeException(IccoaHandshakeException.Reason.IDENTITY_LENGTH)
        }
        val carAgreement = fields.bytes(4).also { if (it.size != 64) throw IccoaHandshakeException(IccoaHandshakeException.Reason.AGREEMENT_LENGTH) }
        val carNonce = fields.bytes(6).also { if (it.size != 32) throw IccoaHandshakeException(IccoaHandshakeException.Reason.NONCE_LENGTH) }
        onProgress("verify-pin-mac")
        if (pin != null) {
            val expectedMac = pinMac(pin, carIdentity + publicBytes(identity.public as ECPublicKey), carNonce + nonce)
            if (!MessageDigest.isEqual(expectedMac, fields.bytes(3)))
                throw IccoaHandshakeException(IccoaHandshakeException.Reason.PIN_MAC)
        }
        onProgress("verify-agreement-signature")
        val verified = Signature.getInstance("SHA256withECDSA").run {
            initVerify(publicKey(carIdentity))
            update(carAgreement + publicBytes(agreement.public as ECPublicKey) + carNonce + nonce)
            verify(fields.bytes(5))
        }
        if (!verified) throw IccoaHandshakeException(IccoaHandshakeException.Reason.AGREEMENT_SIGNATURE)
        // Authentication is proven cryptographically; the CONTROL lane must still open before persistence.
        verifiedCarIdentity = carIdentity.copyOf()
        onProgress("derive-session-key")
        val shared = KeyAgreement.getInstance("ECDH").run {
            init(agreement.private)
            doPhase(publicKey(carAgreement), true)
            generateSecret()
        }
        return try {
            val key = hkdf(shared, sha256(nonce + carNonce), "session_key".toByteArray(), 16)
            try { IccoaControl.Cipher(key) } finally { key.fill(0) }
        } finally { shared.fill(0) }
    }

    /** Builds the encrypted SignIn confirmation payload carrying the local endpoint address. */
    fun confirm(cipher: IccoaControl.Cipher, localAddress: String): ByteArray =
        ProtoWriter().bytes(1, cipher.encrypt("$localAddress:0".toByteArray(Charsets.UTF_8))).toByteArray()

    companion object {
        /** Generates a fresh ephemeral `secp256r1` (P-256) EC key pair. */
        internal fun newKeyPair(): KeyPair = KeyPairGenerator.getInstance("EC").run {
            initialize(ECGenParameterSpec("secp256r1"))
            generateKeyPair()
        }

        /** Encodes an EC public key as 64 raw big-endian bytes (`X || Y`, 32 bytes each). */
        internal fun publicBytes(key: ECPublicKey): ByteArray {
            fun coordinate(value: BigInteger): ByteArray {
                val encoded = value.toByteArray()
                // BigInteger may prepend a leading 0x00 sign byte or omit leading zeros; right-align into 32 bytes.
                return ByteArray(32).also {
                    val size = minOf(encoded.size, 32)
                    encoded.copyInto(it, 32 - size, encoded.size - size)
                }
            }
            return coordinate(key.w.affineX) + coordinate(key.w.affineY)
        }

        /** Reconstructs a `secp256r1` [ECPublicKey] from 64 raw `X || Y` coordinate bytes. */
        internal fun publicKey(encoded: ByteArray): ECPublicKey {
            require(encoded.size == 64)
            val parameters = AlgorithmParameters.getInstance("EC").run {
                init(ECGenParameterSpec("secp256r1"))
                getParameterSpec(ECParameterSpec::class.java)
            }
            val point = ECPoint(BigInteger(1, encoded.copyOfRange(0, 32)), BigInteger(1, encoded.copyOfRange(32, 64)))
            return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, parameters)) as ECPublicKey
        }

        /** Computes the SHA-256 digest of [value]. */
        internal fun sha256(value: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(value)

        /** Computes HMAC-SHA256 over [value] using [key]. */
        internal fun hmac(key: ByteArray, value: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            doFinal(value)
        }

        /** Derives the ICCOA PIN proof MAC keyed by `SHA-256(salt || pin)`. */
        internal fun pinMac(pin: String, message: ByteArray, salt: ByteArray): ByteArray =
            hmac(sha256(salt + pin.toByteArray(Charsets.UTF_8)), message)

        /** RFC 5869 HKDF-SHA256 extract-and-expand returning [size] bytes, zeroing intermediate key material. */
        internal fun hkdf(secret: ByteArray, salt: ByteArray, info: ByteArray, size: Int): ByteArray {
            require(size in 1..(255 * 32))
            val prk = hmac(salt, secret)
            val result = ByteArray(size)
            var previous = ByteArray(0)
            var position = 0
            var counter = 1
            try {
                while (position < size) {
                    previous = hmac(prk, previous + info + byteArrayOf(counter++.toByte()))
                    val count = minOf(previous.size, size - position)
                    previous.copyInto(result, position, 0, count)
                    position += count
                }
            } finally { prk.fill(0); previous.fill(0) }
            return result
        }
    }
}
