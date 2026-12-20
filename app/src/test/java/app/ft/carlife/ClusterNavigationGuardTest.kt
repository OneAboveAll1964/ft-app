package app.ft.carlife

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClusterNavigationGuardTest {
    private val now = 10 * 60_000L

    @Test fun dropSoonAfterACardShowsCounts() {
        assertEquals(1, ClusterNavigationGuard.drops(0, now - 8_000L, used = true, now = now))
        assertEquals(2, ClusterNavigationGuard.drops(1, now - 262_000L, used = true, now = now))
    }

    @Test fun dropLongAfterTheCardShowedClearsTheCount() {
        assertEquals(0, ClusterNavigationGuard.drops(1, now - ClusterNavigationGuard.WINDOW_MS - 1, used = true, now = now))
    }

    @Test fun cleanDriveWithDirectionsClearsTheCount() {
        assertEquals(0, ClusterNavigationGuard.drops(1, 0L, used = true, now = now))
    }

    @Test fun onlyTheDesayG6saHeadUnitRefusesTurnCards() {
        assertTrue(ClusterNavigationGuard.refusesCards("DesaySV", "g6sa", "g6sa"))
        assertTrue(ClusterNavigationGuard.refusesCards("desaysv", null, "G6SA"))
        assertFalse(ClusterNavigationGuard.refusesCards("DesaySV", "g6s", "g6s"))
        assertFalse(ClusterNavigationGuard.refusesCards("autochips", "ac8x_saic_zp", "ac8x_saic_zp"))
        assertFalse(ClusterNavigationGuard.refusesCards(null, null, null))
    }

    @Test fun driveWithoutDirectionsKeepsTheCount() {
        assertEquals(1, ClusterNavigationGuard.drops(1, 0L, used = false, now = now))
    }
}
