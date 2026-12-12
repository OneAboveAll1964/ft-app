package app.ft.projection

import app.ft.core.CarModel
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TouchCalibrationFileTest {
    private val width = 2422
    private val height = 1272
    private val quad = requireNotNull(TouchQuad.fromSamples(
        listOf(TouchPoint(350.0, 160.0), TouchPoint(2040.0, 160.0),
            TouchPoint(360.0, 1070.0), TouchPoint(2030.0, 1060.0)),
        width, height
    ))
    private val file = TouchCalibrationFile(CarModel.RAV4_XA60, listOf(SavedTouchCalibration(width, height, quad)))

    @Test
    fun roundTripPreservesCalibrationAndChecksKnownModel() {
        val restored = requireNotNull(TouchCalibrationFile.read(file.encode().byteInputStream()))
        assertTrue(restored.matches(CarModel.RAV4_XA60))
        assertTrue(restored.matches(CarModel.OTHER))
        assertFalse(restored.matches(CarModel.RAV4_XA50))
        val entry = restored.calibrations.single()
        assertEquals(width, entry.width)
        assertEquals(height, entry.height)
        assertEquals(quad.samples, entry.quad.samples)
        assertEquals(quad.map(1100, 550, width, height), entry.quad.map(1100, 550, entry.width, entry.height))
        assertNotNull(TouchCalibrationFile.decode(file.copy(model = null).encode()))
    }

    @Test
    fun rejectsOtherProtocolUnknownVersionAndDuplicateResolution() {
        assertNull(TouchCalibrationFile.decode(JSONObject(file.encode()).put("protocol", "carlife").toString()))
        assertNull(TouchCalibrationFile.decode(JSONObject(file.encode()).put("version", 2).toString()))
        assertNull(TouchCalibrationFile.decode(file.copy(calibrations = file.calibrations + file.calibrations).encode()))
    }

    @Test
    fun rejectsInvalidGeometryAndOversizedInput() {
        val json = JSONObject(file.encode())
        json.getJSONArray("calibrations").getJSONObject(0).put("width", 100)
        assertNull(TouchCalibrationFile.decode(json.toString()))
        assertNull(TouchCalibrationFile.read((" ".repeat(64 * 1024) + file.encode()).byteInputStream()))
    }

    @Test(expected = IllegalArgumentException::class)
    fun refusesToExportMoreThanTheImporterCanRead() {
        val entries = List(1000) { SavedTouchCalibration(width + it, height, quad) }
        file.copy(calibrations = entries).encode()
    }

    @Test
    fun rejectsCalibrationWithAnInvertedCorner() {
        val json = JSONObject(file.encode())
        val entry = json.getJSONArray("calibrations").getJSONObject(0)
        entry.put("width", 1000).put("height", 1000)
        entry.put("points", org.json.JSONArray("[[300,300],[550,0],[0,550],[1000,1000]]"))
        assertNull(TouchCalibrationFile.decode(json.toString()))
    }
}
