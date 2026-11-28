package app.ft.aa

import app.ft.aa.AaVideoFocus.NATIVE
import app.ft.aa.AaVideoFocus.PROJECTED
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AaVideoRecoveryTest {
    private class Fixture(scope: TestScope) {
        val sent = mutableListOf<AaVideoFocus>()
        val results = mutableListOf<String>()
        var drawn = 40L
        val focus = AaVideoFocusControl({ true }, { mode, _ -> sent.add(mode) })
        val recovery = AaVideoRecovery(scope, { it() }, { scope.testScheduler.currentTime },
            { drawn }, { results.add(it) }) { mode, _ ->
            focus.state.value == PROJECTED && focus.sendIndication(mode, true)
        }
    }

    @Test fun bufferedFrameDefersFirstAttemptAndSilenceTriggersExactlyTwoAttempts() = runTest {
        val f = Fixture(this)
        f.recovery.decoderFailed()
        advanceTimeBy(1500)
        f.recovery.frameReceived()
        advanceTimeBy(2000)
        assertTrue(f.sent.isEmpty())
        runCurrent()
        assertEquals(listOf(NATIVE), f.sent)
        advanceTimeBy(12_000)
        f.recovery.decoderFailed()
        advanceTimeBy(5000)
        assertEquals(listOf(NATIVE, PROJECTED, NATIVE, PROJECTED), f.sent)
        assertEquals(listOf("codec-stall result=attempts_exhausted attempt=2 received=0 drawn=0"), f.results)
    }

    @Test fun frameAndStreamStopDuringTemporaryNativePreserveProjectedIntentAndReturn() = runTest {
        val f = Fixture(this)
        f.recovery.decoderFailed()
        advanceTimeBy(2100)
        assertTrue(f.recovery.temporaryNative)
        assertEquals(PROJECTED, f.focus.state.value)
        f.recovery.frameReceived()
        f.recovery.streamStopped()
        advanceTimeBy(300)
        runCurrent()
        assertFalse(f.recovery.temporaryNative)
        assertEquals(listOf(NATIVE, PROJECTED), f.sent)
        f.recovery.reset("session_closed")
        assertEquals(listOf("codec-stall result=session_closed attempt=1 received=0 drawn=0"), f.results)
    }

    @Test fun explicitNativeDuringEitherDelayWinsAndChannelCloseCancelsTimers() = runTest {
        for (elapsed in listOf(1000L, 2100L)) {
            val f = Fixture(this)
            f.recovery.decoderFailed()
            advanceTimeBy(elapsed)
            f.focus.phoneRequest(NATIVE.mode)
            f.recovery.reset("phone_focus_NATIVE")
            val before = f.sent.toList()
            advanceTimeBy(5000)
            assertEquals(before, f.sent)
            assertEquals(NATIVE, f.focus.state.value)
            val attempt = if (elapsed < 2000) 0 else 1
            assertEquals(listOf("codec-stall result=phone_focus_NATIVE attempt=$attempt received=0 drawn=0"), f.results)
        }
        val closed = Fixture(this)
        closed.recovery.decoderFailed()
        advanceTimeBy(2100)
        closed.recovery.reset("channel_closed")
        advanceTimeBy(5000)
        assertEquals(listOf(NATIVE), closed.sent)
        assertEquals(PROJECTED, closed.focus.state.value)
    }

    @Test fun sustainedFramesEndRecoveryAndAllowRecoveryFromALaterFailure() = runTest {
        val f = Fixture(this)
        f.recovery.decoderFailed()
        advanceTimeBy(2400)
        runCurrent()
        repeat(11) {
            f.recovery.frameReceived()
            f.drawn++
            advanceTimeBy(200)
        }
        advanceTimeBy(5000)
        assertEquals(listOf(NATIVE, PROJECTED), f.sent)
        assertEquals(listOf("codec-stall result=frames_rendered attempt=1 received=11 drawn=10"), f.results)
        f.recovery.decoderFailed()
        advanceTimeBy(2401)
        assertEquals(listOf(NATIVE, PROJECTED, NATIVE, PROJECTED), f.sent)
        f.recovery.reset("session_closed")
    }

    @Test fun sustainedInputWithoutDecoderOutputReportsInputOnly() = runTest {
        val f = Fixture(this)
        f.recovery.decoderFailed()
        repeat(11) {
            f.recovery.frameReceived()
            advanceTimeBy(200)
        }
        assertTrue(f.sent.isEmpty())
        assertEquals(listOf("codec-stall result=input_only attempt=0 received=11 drawn=0"), f.results)
    }
}
