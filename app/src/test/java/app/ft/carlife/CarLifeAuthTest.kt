package app.ft.carlife

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import app.ft.core.Prefs
import app.ft.core.ProtoReader
import app.ft.core.ProtoWriter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito.*

class CarLifeAuthTest {
    @Test fun answersTheTwoPointZeroCheckLikeBaiduCarLife() {
        assertEquals("2fce147802726d1aeae532116434339d",
            CarLifeAuth.answer("2.0;2026-10-14-12-01-33", "HUAWEI", "ADY-LX9", "31"))
    }

    @Test fun onlyTheTwoPointZeroFormIsAnswered() {
        assertTrue(CarLifeAuth.isV2("2.0;2026-12-03-12-06-19"))
        assertFalse(CarLifeAuth.isV2("2.0;"))
        assertFalse(CarLifeAuth.isV2("1.0;2026-12-03-12-06-19"))
        assertFalse(CarLifeAuth.isV2("txGaIEnzYVCaFOEArS9O_0"))
        assertEquals(CarLifeAuth.answer("2.0;b", "a", "", ""), CarLifeAuth.answer("2.0;b;c", "a", "", ""))
    }

    @Test fun theSessionAnswersTheTwoPointZeroCheckAndStillEchoesOthers() = runTest {
        val link = TestLink()
        session(link, backgroundScope)
        val random = "2.0;2026-12-03-12-06-19"
        link.command(CarLifeProtocol.CMD_HU_AUTHEN_REQUEST, ProtoWriter().string(1, random).toByteArray())
        link.command(CarLifeProtocol.CMD_HU_AUTHEN_REQUEST, ProtoWriter().string(1, "abc").toByteArray())
        val answers = link.sent.filter { it.first == CarLifeProtocol.CMD_MD_AUTHEN_RESPONSE }
            .map { ProtoReader(it.second).string(1) }
        val expected = CarLifeAuth.answer(random, Build.BRAND.orEmpty(), Build.MODEL.orEmpty(), Build.VERSION.SDK_INT.toString())
        assertEquals(listOf(expected, "abc"), answers)
    }

    private fun session(link: TestLink, scope: CoroutineScope): CarLifeSession {
        val context = mock(Context::class.java)
        val shared = mock(SharedPreferences::class.java)
        `when`(context.getSharedPreferences("ft", Context.MODE_PRIVATE)).thenReturn(shared)
        `when`(shared.getInt(anyString(), anyInt())).thenAnswer { it.getArgument<Int>(1) }
        `when`(shared.getString(anyString(), anyString())).thenAnswer { it.getArgument<String>(1) }
        `when`(shared.getBoolean(anyString(), anyBoolean())).thenAnswer { it.getArgument<Boolean>(1) }
        return CarLifeSession(context, link, Prefs(context), scope).also { it.start() }
    }

    private class TestLink : CarLifeLink {
        override val name = "test"
        override val connected = true
        override val isOpen = true
        val sent = mutableListOf<Pair<Int, ByteArray>>()
        private lateinit var receive: LinkMessage
        override fun start(scope: CoroutineScope, onMessage: LinkMessage, onEvent: (String) -> Unit,
                           onConnected: () -> Unit, onClosed: (String) -> Unit) { receive = onMessage }
        override fun send(channel: Int, inner: ByteArray): Boolean {
            sent += CarLifeFraming.serviceId(channel, inner) to inner.copyOfRange(CarLifeProtocol.HEAD_CMD, inner.size)
            return true
        }
        override fun stop() = Unit
        fun command(id: Int, payload: ByteArray = ByteArray(0)) {
            val packet = CarLifeFraming.cmd(id, payload)
            receive(CarLifeProtocol.CH_CMD, packet.copyOfRange(0, CarLifeProtocol.HEAD_CMD), payload)
        }
    }
}
