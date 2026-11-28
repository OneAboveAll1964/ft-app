package app.ft.ui.components

import app.ft.ui.components.StepState.DONE
import app.ft.ui.components.StepState.LATER
import app.ft.ui.components.StepState.NOW
import org.junit.Assert.assertEquals
import org.junit.Test

class StepsTest {
    private fun direct(bluetooth: Boolean, wifi: Boolean, found: Boolean, joined: Boolean = false, connected: Boolean = false) =
        stepStates(listOf(
            StepItem("Bluetooth", bluetooth, action = "Turn on"),
            StepItem("Wi-Fi", wifi),
            StepItem("Car found", found || joined),
            StepItem("Wi-Fi Direct connected", joined, confirmsEarlierSteps = connected),
            StepItem("Projecting", false, confirmsEarlierSteps = true)
        ))

    @Test fun enabledWifiKeepsBluetoothActionVisible() {
        assertEquals(listOf(NOW, DONE, LATER, LATER, LATER), direct(false, true, false))
    }

    @Test fun discoveryCannotHideMissingRadioOrPermission() {
        assertEquals(listOf(NOW, DONE, DONE, LATER, LATER), direct(false, true, true))
        assertEquals(listOf(DONE, NOW, DONE, LATER, LATER), direct(true, false, true))
    }

    @Test fun completingBothRadioChecksAdvancesToDiscovery() {
        assertEquals(listOf(DONE, DONE, NOW, LATER, LATER), direct(true, true, false))
    }

    @Test fun p2pGroupAloneCannotConfirmBluetooth() {
        assertEquals(listOf(NOW, DONE, DONE, DONE, LATER), direct(false, true, false, joined = true))
    }

    @Test fun establishedSessionAdvancesToProjectionEvenAfterDiscoveryStops() {
        assertEquals(listOf(DONE, DONE, DONE, DONE, NOW), direct(false, true, false, joined = true, connected = true))
    }
}
