package app.ft.carlife

import app.ft.core.NavigationInfo
import app.ft.core.ProtoReader
import app.ft.core.ProtoWriter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ClusterCardsSessionTest {
    @Test fun theDesayG6saHeadUnitGetsPlainTurnCards() = runTest {
        @Suppress("UNCHECKED_CAST")
        val icons = NavigationIcons::class.java.getDeclaredField("cache").apply { isAccessible = true }.get(null) as HashMap<Pair<Int, Int>, ByteArray>
        icons[1 to 0] = byteArrayOf(1)
        val other = SessionTestLink()
        drive(other, backgroundScope, "autochips", "ac8x")
        assertTrue(other.waitFor(CarLifeProtocol.CMD_NAVI_NEXT_TURN_INFO))
        val usual = ProtoReader(other.payloads(CarLifeProtocol.CMD_NAVI_NEXT_TURN_INFO).first())
        assertEquals(23, usual.int(2, -1))
        assertEquals("", usual.string(3))
        val desay = SessionTestLink()
        drive(desay, backgroundScope, "DesaySV", "g6sa")
        assertTrue(desay.waitFor(CarLifeProtocol.CMD_NAVI_NEXT_TURN_INFO))
        val plain = ProtoReader(desay.payloads(CarLifeProtocol.CMD_NAVI_NEXT_TURN_INFO).first())
        assertEquals(1, plain.int(2, -1))
        assertEquals(NavigationRelay.UNNAMED_ROAD, plain.string(3))
    }

    private fun drive(link: SessionTestLink, scope: CoroutineScope, manufacturer: String, board: String) {
        val session = link.session(scope)
        link.command(CarLifeProtocol.CMD_HU_PROTOCOL_VERSION, ProtoWriter().int32(1, 3).int32(2, 2).toByteArray())
        link.command(CarLifeProtocol.CMD_HU_INFO, ProtoWriter().string(2, board).string(7, board).string(13, manufacturer).toByteArray())
        link.command(CarLifeProtocol.CMD_CARLIFE_DATA_SUBSCRIBE_START,
            ProtoWriter().bytes(2, ProtoWriter().int32(1, 0).toByteArray()).toByteArray())
        session.sendNavigation(NavigationInfo(true, 1, "", distanceMeters = 300))
    }
}
