package app.ft.iccoa

/**
 * Decoded inbound ICCOA frame paired with whether it arrived on the encrypted CONTROL lane.
 * Parsing a frame on an auxiliary socket cannot confirm ownership of CONTROL.
 */
internal data class IccoaInboundFrame(
    /** Decrypted payload bytes (or raw plaintext bytes if the frame was unencrypted). */
    val body: ByteArray,
    /**
     * `true` only when the frame was encrypted, received on [IccoaLaneServer.CONTROL_PORT],
     * targets control category `1`, and is not method `23`.
     */
    val authenticatedControl: Boolean
) {
    companion object {
        /** Decrypts [frame] if encrypted and tags whether it is an authenticated CONTROL frame. */
        fun decode(port: Int, frame: IccoaControl.Frame, cipher: IccoaControl.Cipher): IccoaInboundFrame {
            val encrypted = IccoaControl.isEncrypted(frame.body)
            val body = if (encrypted) cipher.decrypt(frame.body) else frame.body
            // Only encrypted category-1 frames (excluding method 23) on CONTROL_PORT count as authenticated control.
            return IccoaInboundFrame(body, encrypted && port == IccoaLaneServer.CONTROL_PORT &&
                frame.category == 1 && frame.method != 23)
        }
    }
}
