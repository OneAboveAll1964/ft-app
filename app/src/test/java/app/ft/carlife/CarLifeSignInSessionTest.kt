package app.ft.carlife

import app.ft.core.ProtoWriter
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class CarLifeSignInSessionTest {
    @Test fun aNewerCarHearsBackOnceItsSignInPasses() = runTest {
        val link = SessionTestLink().also { it.session(backgroundScope) }
        link.command(CarLifeProtocol.CMD_HU_PROTOCOL_VERSION, version(4, 2))
        link.command(CarLifeProtocol.CMD_STATISTIC_INFO)
        assertEquals(0, link.count(CarLifeProtocol.CMD_MD_AUTHEN_RESULT))
        link.command(CarLifeProtocol.CMD_HU_AUTHEN_RESULT, ProtoWriter().bool(1, true).toByteArray())
        assertEquals(1, link.count(CarLifeProtocol.CMD_MD_AUTHEN_RESULT))
    }

    @Test fun aFailedSignInGetsNoReply() = runTest {
        val link = SessionTestLink().also { it.session(backgroundScope) }
        link.command(CarLifeProtocol.CMD_HU_PROTOCOL_VERSION, version(4, 2))
        link.command(CarLifeProtocol.CMD_HU_AUTHEN_RESULT, ProtoWriter().bool(1, false).toByteArray())
        assertEquals(0, link.count(CarLifeProtocol.CMD_MD_AUTHEN_RESULT))
    }

    @Test fun anOlderCarHearsBackOnlyAfterItsStatistics() = runTest {
        val link = SessionTestLink().also { it.session(backgroundScope) }
        link.command(CarLifeProtocol.CMD_HU_PROTOCOL_VERSION, version(2, 0))
        link.command(CarLifeProtocol.CMD_STATISTIC_INFO)
        link.command(CarLifeProtocol.CMD_HU_AUTHEN_RESULT, ProtoWriter().bool(1, true).toByteArray())
        assertEquals(1, link.count(CarLifeProtocol.CMD_MD_AUTHEN_RESULT))
    }

    private fun version(major: Int, minor: Int) = ProtoWriter().int32(1, major).int32(2, minor).toByteArray()
}
