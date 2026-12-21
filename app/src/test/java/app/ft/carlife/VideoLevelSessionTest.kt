package app.ft.carlife

import app.ft.core.ProtoWriter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Test

class VideoLevelSessionTest {
    private val config = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x34, 0x7a, 0x11) + byteArrayOf(0, 0, 0, 1, 0x68, 0x4e, 0x38, 0x01)
    private val idr = byteArrayOf(0, 0, 0, 1, 0x65, 0x11, 0x22, 0x33)

    @Test fun desayHeadUnitsGetTheLevelThePictureNeeds() = runTest {
        assertArrayEquals(byteArrayOf(0x42, 0x80.toByte(), 40), sentSps(backgroundScope, "DesaySV"))
        assertArrayEquals(byteArrayOf(0x42, 0x00, 0x34), sentSps(backgroundScope, "autochips"))
    }

    private fun sentSps(scope: CoroutineScope, manufacturer: String): ByteArray {
        val link = SessionTestLink()
        val session = link.session(scope)
        link.command(CarLifeProtocol.CMD_HU_PROTOCOL_VERSION, ProtoWriter().int32(1, 3).int32(2, 2).toByteArray())
        link.command(CarLifeProtocol.CMD_HU_INFO, ProtoWriter().string(2, "g6sa").string(4, manufacturer).string(13, manufacturer).toByteArray())
        link.command(CarLifeProtocol.CMD_VIDEO_ENCODER_INIT, ProtoWriter().int32(1, 1920).int32(2, 720).int32(3, 30).toByteArray())
        link.command(CarLifeProtocol.CMD_VIDEO_ENCODER_START)
        session.videoConfig(config)
        session.videoFrame(idr, key = true)
        val video = link.payloads(CarLifeProtocol.VIDEO_DATA).first { it.size > config.size }
        val at = (0..video.size - 5).first { video[it] == 0.toByte() && video[it + 1] == 0.toByte() && video[it + 2] == 0.toByte() && video[it + 3] == 1.toByte() && video[it + 4] == 0x67.toByte() } + 5
        return video.copyOfRange(at, at + 3)
    }
}
