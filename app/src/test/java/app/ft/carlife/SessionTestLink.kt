package app.ft.carlife

import android.content.Context
import android.content.SharedPreferences
import app.ft.core.Prefs
import kotlinx.coroutines.CoroutineScope
import org.mockito.Mockito.*

internal class SessionTestLink : CarLifeLink {
    override val name = "test"
    override val connected = true
    override val isOpen = true
    private val sent = mutableListOf<Int>()
    private val packets = mutableListOf<Pair<Int, ByteArray>>()
    private lateinit var receive: LinkMessage

    override fun start(scope: CoroutineScope, onMessage: LinkMessage, onEvent: (String) -> Unit,
                       onConnected: () -> Unit, onClosed: (String) -> Unit) { receive = onMessage }
    override fun send(channel: Int, inner: ByteArray): Boolean {
        synchronized(sent) {
            sent += CarLifeFraming.serviceId(channel, inner)
            packets += channel to inner.copyOf()
        }
        return true
    }
    override fun stop() = Unit

    fun count(id: Int) = synchronized(sent) { sent.count { it == id } }

    fun payloads(id: Int): List<ByteArray> = synchronized(sent) {
        packets.filter { (channel, inner) -> CarLifeFraming.serviceId(channel, inner) == id }.map { (channel, inner) ->
            inner.copyOfRange(CarLifeFraming.headLen(channel), inner.size)
        }
    }

    fun waitFor(id: Int): Boolean {
        val until = System.currentTimeMillis() + 1_500
        while (System.currentTimeMillis() < until) {
            if (count(id) > 0) return true
            Thread.sleep(20)
        }
        return false
    }

    fun command(id: Int, payload: ByteArray = ByteArray(0)) {
        val packet = CarLifeFraming.cmd(id, payload)
        receive(CarLifeProtocol.CH_CMD, packet.copyOfRange(0, CarLifeProtocol.HEAD_CMD), payload)
    }

    fun session(scope: CoroutineScope): CarLifeSession {
        TestBuild.fill()
        val context = mock(Context::class.java)
        val shared = mock(SharedPreferences::class.java)
        `when`(context.getSharedPreferences("ft", Context.MODE_PRIVATE)).thenReturn(shared)
        `when`(shared.getInt(anyString(), anyInt())).thenAnswer { it.getArgument<Int>(1) }
        `when`(shared.getString(anyString(), anyString())).thenAnswer { it.getArgument<String>(1) }
        `when`(shared.getBoolean(anyString(), anyBoolean())).thenAnswer { it.getArgument<Boolean>(1) }
        return CarLifeSession(context, this, Prefs(context), scope).also { it.start() }
    }
}
