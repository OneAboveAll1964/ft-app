package app.ft.iccoa

import app.ft.core.ProtoWriter

/**
 * RAV4 OEM Carlink.apk ucar.proto ControlIndex methods 2/3.
 * Requests carry ServerType enum: SENSOR=1, AUDIO=2, UIBC=3.
 * Only the SENSOR port is mapped: FT binds this authenticated lane explicitly.
 */
internal object IccoaPortNegotiation {
    /** ControlIndex method ID for the head unit's GetPortRequest. */
    const val REQUEST = 2
    /** ControlIndex method ID for FT's GetPortResponse. */
    const val RESPONSE = 3
    /** ServerType enum value for the OEM sensor lane. */
    const val SENSOR = 1
    /** Local TCP port bound by [IccoaLaneServer] for the authenticated sensor channel. */
    const val SENSOR_PORT = 57239

    /** Returns an encoded GetPortResponse for a valid SENSOR request, or null if unsupported/malformed. */
    fun responseFor(request: ByteArray): ByteArray? {
        // OEM ucar.proto: GetPortRequest has exactly one enum field (type=1).
        // Protobuf's canonical encoding for SENSOR=1 is 08 01.
        // ProtoReader is intentionally permissive on truncated trailing fields:
        // do not acknowledge an incomplete or duplicate port request.
        if (!request.contentEquals(byteArrayOf(0x08, 0x01))) return null
        return ProtoWriter().enum(1, 1).int32(2, SENSOR_PORT).toByteArray()
    }
}
