package app.ft.projection

import app.ft.core.CarModel
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.InputStream

internal data class SavedTouchCalibration(val width: Int, val height: Int, val quad: TouchQuad)

internal data class TouchCalibrationFile(val model: CarModel?, val calibrations: List<SavedTouchCalibration>) {
    fun matches(vehicleModel: CarModel): Boolean =
        model == null || knownModel(vehicleModel) == null || model == vehicleModel

    fun encode(): String {
        val entries = calibrations.map { (width, height, quad) ->
            val points = quad.samples.map { JSONArray(listOf(it.x, it.y)) }
            JSONObject().put("width", width).put("height", height).put("points", JSONArray(points))
        }
        return JSONObject()
            .put("format", FORMAT)
            .put("version", VERSION)
            .put("protocol", "iccoa")
            .put("model", model?.name)
            .put("calibrations", JSONArray(entries))
            .toString()
            .also { require(it.toByteArray(Charsets.UTF_8).size <= MAX_BYTES) }
    }

    companion object {
        private const val FORMAT = "ft-touch-calibration"
        private const val VERSION = 1
        private const val MAX_BYTES = 64 * 1024
        private const val MAX_DIMENSION = 16384

        fun knownModel(model: CarModel): CarModel? = when (model) {
            CarModel.RAV4_XA50, CarModel.RAV4_XA60, CarModel.COROLLA, CarModel.CAMRY -> model
            else -> null
        }

        fun read(input: InputStream): TouchCalibrationFile? {
            val bytes = ByteArray(MAX_BYTES + 1)
            var size = 0
            while (size < bytes.size) {
                val count = input.read(bytes, size, bytes.size - size)
                if (count < 0) break
                size += count
            }
            if (size > MAX_BYTES) return null
            return decode(String(bytes, 0, size, Charsets.UTF_8))
        }

        fun decode(text: String): TouchCalibrationFile? = try {
            parse(JSONObject(text))
        } catch (_: JSONException) {
            null
        }

        private fun parse(json: JSONObject): TouchCalibrationFile? {
            if (json.opt("format") != FORMAT || json.opt("version") != VERSION || json.opt("protocol") != "iccoa") return null
            val model = if (json.isNull("model")) null else {
                CarModel.entries.firstOrNull { it.name == json.opt("model") }?.let(::knownModel) ?: return null
            }
            val entries = json.getJSONArray("calibrations")
            if (entries.length() == 0) return null
            val resolutions = mutableSetOf<Pair<Int, Int>>()
            val calibrations = List(entries.length()) { index ->
                val entry = entries.getJSONObject(index)
                val width = entry.get("width") as? Int ?: return null
                val height = entry.get("height") as? Int ?: return null
                if (width !in 200..MAX_DIMENSION || height !in 150..MAX_DIMENSION || !resolutions.add(width to height)) return null
                val samples = entry.getJSONArray("points")
                if (samples.length() != 4) return null
                val points = List(4) { pointIndex ->
                    val point = samples.getJSONArray(pointIndex)
                    if (point.length() != 2) return null
                    val x = point.get(0) as? Number ?: return null
                    val y = point.get(1) as? Number ?: return null
                    TouchPoint(x.toDouble(), y.toDouble())
                }
                val quad = TouchQuad.fromSamples(points, width, height) ?: return null
                SavedTouchCalibration(width, height, quad)
            }
            return TouchCalibrationFile(model, calibrations)
        }
    }
}
