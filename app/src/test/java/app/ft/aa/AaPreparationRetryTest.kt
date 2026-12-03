package app.ft.aa

import app.ft.FTApp
import app.ft.core.ConnectionPreparation
import app.ft.core.Prefs
import java.net.InetAddress
import java.net.ServerSocket
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AaPreparationRetryTest {
    @Test fun delayedHelperFindsManuallyStartedServerAfterTransportContinues() = runTest {
        val helper = MutableStateFlow(false)
        val app = mock(FTApp::class.java)
        val prefs = mock(Prefs::class.java)
        `when`(app.prefs).thenReturn(prefs)
        `when`(prefs.profileId).thenReturn("car")
        `when`(app.applicationContext).thenReturn(app)
        val field = FTApp::class.java.getDeclaredField("instance").apply { isAccessible = true }
        val original = field.get(null)
        var connected = false
        val result = kotlinx.coroutines.CompletableDeferred<AaSwitch.Result>()
        try {
            field.set(null, app)
            ServerSocket().use { manualServer ->
                val gate = ConnectionPreparation(this) {
                    launch {
                        if (AaConnectionPreparation.awaitHelper(helper)) {
                            result.complete(AaServerLifecycle.start(app, manualServer.localPort))
                        }
                    }
                }
                gate.run(true) { connected = true }
                runCurrent()
                assertTrue(connected)
                manualServer.bind(java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
                helper.value = true
                assertEquals(AaSwitch.Result.ON, result.await())
            }
        } finally {
            field.set(null, original)
        }
    }

    @Test fun expiredOrCancelledAttemptIgnoresLateHelper() = runTest {
        for (cancel in listOf(false, true)) {
            val helper = MutableStateFlow(false)
            var starts = 0
            val gate = ConnectionPreparation(this) {
                launch { if (AaConnectionPreparation.awaitHelper(helper)) starts++ }
            }
            gate.run(true) {}
            runCurrent()
            if (cancel) gate.cancel() else advanceTimeBy(10_001)
            helper.value = true
            runCurrent()
            assertEquals(0, starts)
        }
    }

    @After fun reset() { AaKeep.preparing() }

    @Test fun failedAttemptDoesNotSuppressAnotherVehicleOrDisabledOption() {
        for (result in AaSwitch.Result.entries.filter { it.failedAttempt }) {
            AaKeep.prepared("car-a", result)
            assertTrue(AaKeep.preparationFailed("car-a", true))
            assertFalse(AaKeep.preparationFailed("car-b", true))
            assertFalse(AaKeep.preparationFailed("car-a", false))
            AaKeep.preparing()
            assertFalse(AaKeep.preparationFailed("car-a", true))
        }
    }

    @Test fun unlockAndHelperEnableCanRecoverWithoutTenMinuteWait() {
        for (result in listOf(AaSwitch.Result.LOCKED, AaSwitch.Result.NO_HELPER, AaSwitch.Result.ON)) {
            AaKeep.prepared("car-a", result)
            assertFalse(AaKeep.preparationFailed("car-a", true))
        }
    }
}
