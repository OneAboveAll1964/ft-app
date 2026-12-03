package app.ft.supercast.adb

import android.content.Context
import app.ft.core.DiagLog
import java.io.File
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.interfaces.RSAPrivateCrtKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.RSAPublicKeySpec
import javax.crypto.Cipher

/**
 * Manages the persistent 2048-bit RSA keypair used by [AdbClient] to sign ADB auth challenges
 * and present FT's public key on the device's local debug bridge.
 */
class AdbKeys private constructor(val privateKey: PrivateKey, val publicKey: RSAPublicKey) {
    /** Signs an ADB `AUTH_TOKEN` challenge using raw RSA over the PKCS#1 v1.5 SHA-1 block. */
    fun sign(token: ByteArray): ByteArray {
        // ADB expects raw RSA encryption of a pre-built PKCS#1 block rather than a re-hashed digest.
        val cipher = Cipher.getInstance("RSA/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, privateKey)
        return cipher.doFinal(AdbWire.signingBlock(token))
    }

    /** Formats the public key as an ADB `AUTH_PUBLIC_KEY` payload labeled with [name]. */
    fun line(name: String): ByteArray = AdbWire.publicKeyLine(publicKey, name)

    companion object {
        private const val TAG = "SuperCast"
        private const val FILE = "adb_private.key"

        /**
         * Loads the persisted private key from `filesDir` or generates a new 2048-bit RSA keypair
         * restricted to app-owner read access. Returns null if key initialization fails.
         */
        fun of(context: Context): AdbKeys? = runCatching {
            val file = File(context.filesDir, FILE)
            val factory = KeyFactory.getInstance("RSA")
            val private = if (file.exists()) {
                factory.generatePrivate(PKCS8EncodedKeySpec(file.readBytes()))
            } else {
                val made = KeyPairGenerator.getInstance("RSA")
                    .apply { initialize(AdbWire.KEY_SIZE) }
                    .generateKeyPair()
                file.writeBytes(made.private.encoded)
                // Restrict private key file to owner-only read before writing/using.
                file.setReadable(false, false)
                file.setReadable(true, true)
                DiagLog.i(TAG, "Generated a new RSA keypair for the phone's local debug bridge | keyBits=${AdbWire.KEY_SIZE}")
                made.private
            }
            val crt = private as RSAPrivateCrtKey
            val public = factory.generatePublic(RSAPublicKeySpec(crt.modulus, crt.publicExponent)) as RSAPublicKey
            AdbKeys(private, public)
        }.onFailure { DiagLog.e(TAG, "Failed to load or generate the local debug bridge RSA keypair", it) }.getOrNull()
    }
}
