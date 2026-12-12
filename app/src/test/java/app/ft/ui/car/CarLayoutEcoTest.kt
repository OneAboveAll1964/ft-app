package app.ft.ui.car

import app.ft.core.Backup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CarLayoutEcoTest {
    @Test
    fun carLayoutMapsIdsWithClassicFallback() {
        assertEquals(CarLayout.CLASSIC, CarLayout.fromId(0))
        assertEquals(CarLayout.BENTO, CarLayout.fromId(1))
        assertEquals(CarLayout.RAIL, CarLayout.fromId(2))
        assertEquals(CarLayout.SUPERCAST, CarLayout.fromId(3))
        assertEquals(CarLayout.CLASSIC, CarLayout.fromId(-1))
        assertEquals(CarLayout.CLASSIC, CarLayout.fromId(99))
    }

    @Test
    fun ecoPaneScalingReducesBufferWhileKeepingProportionalDpi() {
        val (fullW, fullH, fullDpi) = scaledPaneSpec(1200, 600, 2.0f, eco = false)
        assertEquals(1200, fullW)
        assertEquals(600, fullH)
        assertEquals(320, fullDpi)

        val (ecoW, ecoH, ecoDpi) = scaledPaneSpec(1200, 600, 2.0f, eco = true)
        assertEquals(896, ecoW)
        assertTrue(ecoW < fullW)
        assertTrue(ecoH < fullH)
        assertEquals(0, ecoW % 8)
        assertEquals(0, ecoH % 8)
        assertTrue(ecoDpi in 120 until fullDpi)
    }

    @Test
    fun backupPreservesCarLayoutGlassEcoAndScreenOff() {
        val lookSample = mapOf(
            "carLayout" to 3,
            "carGlass" to true,
            "carEco" to true
        )
        assertEquals(lookSample, Backup.portableValues(lookSample, Backup.LOOK_KEYS))
        val fullSample = lookSample + ("carLauncherScreenOff" to true)
        assertEquals(fullSample, Backup.portableValues(fullSample))
    }
}
