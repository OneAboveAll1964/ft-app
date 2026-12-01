package app.ft.core

import android.media.AudioDeviceInfo
import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

class CarCallRouteTest {
    @Test fun callModesIncludeCellularRingtoneAndMessengerCommunication() {
        assertFalse(CarCallRoute.isCallMode(AudioManager.MODE_NORMAL))
        assertTrue(CarCallRoute.isCallMode(AudioManager.MODE_RINGTONE))
        assertTrue(CarCallRoute.isCallMode(AudioManager.MODE_IN_CALL))
        assertTrue(CarCallRoute.isCallMode(AudioManager.MODE_IN_COMMUNICATION))
        assertTrue(CarCallRoute.isCallMode(CarCallRoute.MODE_COMMUNICATION_REDIRECT))

        assertFalse(CarCallRoute.isMessengerMode(AudioManager.MODE_NORMAL))
        assertFalse(CarCallRoute.isMessengerMode(AudioManager.MODE_RINGTONE))
        assertFalse(CarCallRoute.isMessengerMode(AudioManager.MODE_IN_CALL))
        assertTrue(CarCallRoute.isMessengerMode(AudioManager.MODE_IN_COMMUNICATION))
        assertTrue(CarCallRoute.isMessengerMode(CarCallRoute.MODE_COMMUNICATION_REDIRECT))
    }

    @Test fun retriesWhenMessengerOverridesRouteDuringInitialWindowAndRelaxesOnceStable() {
        val attempt = CarCallRoute.Attempt(startedAtMs = 1_000L)
        assertEquals(CarCallRoute.FAST_POLL_MS, attempt.nextPollDelayMs(1_000L))

        // Initial request when earpiece is active.
        assertTrue(attempt.shouldRequest(1_000L, carId = 7, activeId = 1, activeType = AudioDeviceInfo.TYPE_BUILTIN_EARPIECE))
        attempt.onRequestResult(true)

        // Cooldown prevents immediate duplicate request at +250ms, then retries when Telegram overrides to speaker/earpiece.
        assertFalse(attempt.shouldRequest(1_250L, carId = 7, activeId = 2, activeType = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))
        assertTrue(attempt.shouldRequest(1_500L, carId = 7, activeId = 2, activeType = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))
        attempt.onRequestResult(true)

        // Car becomes active at 1_750ms and stays stable past 3_750ms (2s).
        assertFalse(attempt.shouldRequest(1_750L, carId = 7, activeId = 7, activeType = AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
        assertFalse(attempt.carWasStable)
        assertFalse(attempt.shouldRequest(3_750L, carId = 7, activeId = 7, activeType = AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
        assertTrue(attempt.carWasStable)
        assertEquals(CarCallRoute.STEADY_POLL_MS, attempt.nextPollDelayMs(3_750L))
    }

    @Test fun respectsManualSpeakerAfterCarRouteWasStableButRecoversEarpieceDrop() {
        val attempt = CarCallRoute.Attempt(startedAtMs = 0L)
        assertFalse(attempt.shouldRequest(0L, carId = 7, activeId = 7, activeType = AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
        assertFalse(attempt.shouldRequest(2_000L, carId = 7, activeId = 7, activeType = AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
        assertTrue(attempt.carWasStable)

        // After initial window, user tapping speakerphone is preserved.
        assertFalse(attempt.shouldRequest(7_000L, carId = 7, activeId = 2, activeType = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))
        // Dropping back to earpiece is recovered.
        assertTrue(attempt.shouldRequest(7_000L, carId = 7, activeId = 1, activeType = AudioDeviceInfo.TYPE_BUILTIN_EARPIECE))
    }

    @Test fun boundsRepeatedRejectionsAndIgnoredRequests() {
        val rejected = CarCallRoute.Attempt(startedAtMs = 0L)
        repeat(CarCallRoute.MAX_REJECTED_STREAK) { i ->
            assertTrue(rejected.shouldRequest(i * 600L, carId = 7, activeId = 1, activeType = AudioDeviceInfo.TYPE_BUILTIN_EARPIECE))
            rejected.onRequestResult(false)
        }
        assertFalse(rejected.shouldRequest(10_000L, carId = 7, activeId = 1, activeType = AudioDeviceInfo.TYPE_BUILTIN_EARPIECE))

        val ignored = CarCallRoute.Attempt(startedAtMs = 0L)
        repeat(CarCallRoute.MAX_REQUESTS_WITHOUT_ACTIVE) { i ->
            assertTrue(ignored.shouldRequest(i * 2_000L, carId = 7, activeId = 1, activeType = AudioDeviceInfo.TYPE_BUILTIN_EARPIECE))
            ignored.onRequestResult(true)
        }
        assertFalse(ignored.shouldRequest(20_000L, carId = 7, activeId = 1, activeType = AudioDeviceInfo.TYPE_BUILTIN_EARPIECE))
    }

    @Test fun resolvesAndMatchesCarByAddressNameOrAutomotiveClassWithoutHijackingEarbuds() {
        val prefs = mock(Prefs::class.java)
        `when`(prefs.carProtocol).thenReturn(CarProtocol.CARLIFE)
        `when`(prefs.carLifeVehicleAddress).thenReturn("")
        `when`(prefs.carLifeVehicleName).thenReturn("")
        `when`(prefs.carBtAddress).thenReturn("")
        `when`(prefs.carBtName).thenReturn("")

        val earbuds = CarCallRoute.BondedCar("11:22:33:44:55:66", "Enco", isAutomotive = false)
        val rav4 = CarCallRoute.BondedCar("AA:BB:CC:DD:EE:FF", "RAV4", isAutomotive = true)

        val earbudsOnlyTarget = CarCallRoute.resolveTarget(prefs, listOf(earbuds))
        val earbudsCandidate = CarCallRoute.DeviceCandidate(10, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, "11:22:33:44:55:66", "Enco")
        assertNull(CarCallRoute.matchCommunicationDevice(listOf(earbudsCandidate), earbudsOnlyTarget))

        val withCarTarget = CarCallRoute.resolveTarget(prefs, listOf(earbuds, rav4))
        val rav4Candidate = CarCallRoute.DeviceCandidate(11, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, "AA:BB:CC:DD:EE:FF", "RAV4")
        assertEquals(rav4Candidate, CarCallRoute.matchCommunicationDevice(listOf(earbudsCandidate, rav4Candidate), withCarTarget))

        // Anonymized/blank MAC falls back to exact car productName.
        val maskedRav4 = CarCallRoute.DeviceCandidate(12, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, "02:00:00:00:00:00", "RAV4")
        assertEquals(maskedRav4, CarCallRoute.matchCommunicationDevice(listOf(earbudsCandidate, maskedRav4), withCarTarget))

        // Locked vehicle address refuses a different automotive device.
        `when`(prefs.carLifeVehicleAddress).thenReturn("DE:AD:BE:EF:00:01")
        val lockedTarget = CarCallRoute.resolveTarget(prefs, listOf(earbuds, rav4))
        assertNull(CarCallRoute.matchCommunicationDevice(listOf(rav4Candidate, maskedRav4), lockedTarget))
    }
}
