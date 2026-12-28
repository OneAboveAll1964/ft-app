package app.ft.carlife

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HotspotRowTest {
    @Test fun oplusPersonalHotspot() {
        assertTrue(HotspotRow.matches(HotspotRow.OPLUS, "Персональная точка доступа"))
        assertTrue(HotspotRow.matches(HotspotRow.OPLUS, "Personal hotspot"))
    }

    @Test fun androidWifiHotspot() {
        assertTrue(HotspotRow.matches(HotspotRow.SETTINGS, "Use Wi‑Fi hotspot"))
        assertTrue(HotspotRow.matches(HotspotRow.SETTINGS, "Точка доступа Wi-Fi"))
    }

    @Test fun unrelatedRowsAreIgnored() {
        assertFalse(HotspotRow.matches("other", "Personal hotspot"))
        assertFalse(HotspotRow.matches(HotspotRow.SETTINGS, "Turn off Wi-Fi hotspot automatically"))
        assertFalse(HotspotRow.matches(HotspotRow.OPLUS, "Персональная точка доступа 2"))
        assertFalse(HotspotRow.matches(HotspotRow.SETTINGS, null))
    }
}
