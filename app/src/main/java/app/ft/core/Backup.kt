package app.ft.core

import org.json.JSONObject
import java.util.Base64

/**
 * Exports and restores portable FT preferences as versioned JSON payloads or shareable `ft://look/...` links.
 *
 * Only allowlisted portable keys are included so device-specific pairing material, cached tokens,
 * and transient runtime state never leave the device.
 */
object Backup {
    /** Current backup schema version supported by [write] and [parse]. */
    const val VERSION = 2
    /** URI scheme used for shareable theme/look links. */
    const val SCHEME = "ft"
    /** URI host used for shareable theme/look links. */
    const val LOOK_HOST = "look"
    /** Backup `type` value indicating a multi-car export containing global settings and all profiles. */
    const val TYPE_ALL_CARS = "all_cars"

    // Strict per-type allowlists ensure only known, portable settings are serialized or restored.
    private val integerKeys = setOf(
        "cmdPort", "videoPort", "mediaPort", "ttsPort", "vrPort", "touchPort", "aaPort", "aaSelfPort",
        "aaWidth", "aaHeight", "aaFps", "aaDensity", "pictureSize", "videoWidth", "videoHeight",
        "videoFps", "videoMinFps", "pictureBitrate", "videoQpFloor", "carDensity", "aaCorner",
        "carAccent", "themeMode", "iccoaMicGain", "directions", "linkMode", "carJoinPollSeconds", "carJoinTimeoutSeconds",
        "carColumns", "carLayout", "carNightAccent", "voiceAssistant", "wheelLongNext", "wheelLongPrev", "gearReverse",
        "gearPark", "gearReverseSound", "gearParkSound", "gearReverseLevel", "gearParkLevel", "supercastWay",
        "autoBackupInterval", "carAudioBufferSeconds"
    )
    private val booleanKeys = setOf(
        "aaDensityBoost167", "aaPhoneScreenOff", "aaControlsLeft", "aaClusterNavigation", Prefs.AA_DRIVING_RESTRICTIONS, "aaMatchCar",
        "encoderSavePower", "carSizedApps", "muteWhileProjecting", "soundOverBluetooth", "hideChatAudio",
        "aaBluetooth", "aaAutoStart", "aaOnly", "aaPrepareBeforeConnect", "aaShowReturnButton", "carClock24",
        "aaStopServerOnDisconnect",
        "carShowLink", "carSongInfo", "modernPhoneUi", "glassPhoneUi", "autoConnect", "carBtReconnect",
        "showOtherDevicesInLogs", "vehicleCoordinateLogging", "swapTrackKeys", "carP2pAutoRole", "carP2pPhoneGroup",
        "carInfoRight", "carShowClock", "carShowMusic", "carShowAa", "carShowCarHome",
        "carGlass", "carEco", "carLauncherScreenOff",
        "weatherFahrenheit", "speedMph", "carDayNight", "supercastOn", "supercastScreenOff", "supercastDockHidden"
    )
    private val stringKeys = setOf(
        "aaPackage", "aaServerPackage", "carBackground", "carTiles", "language", "carName", "carProtocol",
        "aaServerStartLabel", "aaServerStopLabel",
        "carP2pName", "carBtName", "pkgMaps", "pkgMusic", "pkgVideo", "pkgPhone", "carWidgets",
        "carNightBackground", "openOnConnect", "openOnConnectSecond", "supercastApps"
    )

    /** Subset of visual/UI preference keys shared via `look` codes and links. */
    val LOOK_KEYS = listOf(
        "carBackground", "carAccent", "carLayout", "carGlass", "carEco", "carTiles", "carClock24", "carShowLink", "carSongInfo",
        "carInfoRight", "carColumns", "carShowClock", "carShowMusic", "carShowAa", "carShowCarHome",
        "carWidgets", "weatherFahrenheit", "speedMph", "carDayNight", "carNightBackground", "carNightAccent",
        "aaCorner"
    )

    /** Serializes all portable preferences from [prefs] into a single-car JSON backup string. */
    fun everything(prefs: Prefs): String = write(portableValues(prefs.all))

    fun vehicle(prefs: Prefs): String = write(portableValues(prefs.all, Prefs.PROFILE_KEYS))

    fun restoreVehicle(prefs: Prefs, text: String): Int {
        if (isAllCars(text)) return 0
        val parsed = parse(text) ?: return 0
        val values = portableValues(parsed, Prefs.PROFILE_KEYS)
        prefs.restoreBackup(values)
        return values.size
    }

    /**
     * Serializes global preferences and every vehicle profile into a multi-car JSON backup.
     *
     * Global keys and [Prefs.PROFILE_KEYS] are separated so each car profile keeps its own settings.
     */
    fun everythingAllCars(profiles: CarProfiles, activePrefs: Prefs): String {
        val root = JSONObject()
        root.put("ft", VERSION)
        root.put("type", TYPE_ALL_CARS)
        root.put("timestamp", System.currentTimeMillis())
        root.put("activeId", profiles.state.value.activeId)

        val globalValues = portableValues(activePrefs.global.all.filterKeys { it !in Prefs.PROFILE_KEYS })
        val globalObj = JSONObject()
        globalValues.toSortedMap().forEach { (k, v) -> putJson(globalObj, k, v) }
        root.put("global", globalObj)
        val defaultsObj = JSONObject()
        profiles.newCarDefaults.newCarValues().toSortedMap().forEach { (key, value) -> putJson(defaultsObj, key, value) }
        root.put("newCarDefaults", defaultsObj)

        val profilesArray = org.json.JSONArray()
        profiles.state.value.profiles.forEach { profile ->
            val pPrefs = profiles.prefsFor(profile.id) ?: return@forEach
            val pValues = portableValues(pPrefs.all.filterKeys { it in Prefs.PROFILE_KEYS })
            val pObj = JSONObject()
            pObj.put("id", profile.id)
            pObj.put("name", profile.name)
            pObj.put("model", profile.model.name)
            pObj.put("protocol", profile.protocol.name)
            pObj.put("linkMode", profile.linkMode)
            pObj.put("autoConnect", profile.autoConnect)

            val valuesObj = JSONObject()
            pValues.toSortedMap().forEach { (k, v) -> putJson(valuesObj, k, v) }
            pObj.put("values", valuesObj)

            profilesArray.put(pObj)
        }
        root.put("profiles", profilesArray)
        return root.toString()
    }

    /** Returns `true` if [text] is a JSON backup in the multi-car (`all_cars`) format. */
    fun isAllCars(text: String): Boolean {
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return false
        return root.optString("type") == TYPE_ALL_CARS || root.has("profiles")
    }

    private fun putJson(body: JSONObject, key: String, value: Any?) {
        when (value) {
            is Boolean -> body.put(key, value)
            is Int -> body.put(key, value)
            is Long -> body.put(key, value)
            // JSONObject.put accepts Double cleanly; Float can otherwise stringify inconsistently.
            is Float -> body.put(key, value.toDouble())
            is String -> body.put(key, value)
        }
    }

    /** Serializes only the car-UI visual customization keys ([LOOK_KEYS]) from [prefs]. */
    fun look(prefs: Prefs): String = write(portableValues(prefs.all, LOOK_KEYS))

    /** Wraps [values] in a versioned JSON backup envelope with sorted keys for deterministic output. */
    internal fun write(values: Map<String, Any?>): String {
        val body = JSONObject()
        values.toSortedMap().forEach { (key, value) -> putJson(body, key, value) }
        return JSONObject().put("ft", VERSION).put("values", body).toString()
    }

    /** Parses a single-car JSON backup envelope, returning `null` on invalid JSON or unsupported versions. */
    internal fun parse(text: String): Map<String, Any>? {
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
        if (root.optInt("ft", 0) !in 1..VERSION) return null
        val body = root.optJSONObject("values") ?: return null
        val out = linkedMapOf<String, Any>()
        body.keys().forEach { key -> out[key] = body.get(key) }
        return out
    }

    /**
     * Restores preferences from a single-car or multi-car JSON backup [text].
     *
     * When [only] is non-null, only keys in that collection are applied. Returns the count of restored entries.
     */
    fun restore(prefs: Prefs, text: String, only: Collection<String>? = null, profiles: CarProfiles? = null): Int {
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return 0
        if (root.optInt("ft", 0) !in 1..VERSION) return 0

        if (root.optString("type") == TYPE_ALL_CARS || root.has("profiles")) {
            return restoreAllCars(prefs, root, profiles, only)
        }

        val parsed = parse(text) ?: return 0
        val values = portableValues(parsed, only)
        prefs.restoreBackup(values)
        return values.size
    }

    private fun restoreAllCars(prefs: Prefs, root: JSONObject, profiles: CarProfiles?, only: Collection<String>? = null): Int {
        var totalRestored = 0
        val globalObj = root.optJSONObject("global")
        if (globalObj != null) {
            val globalValues = linkedMapOf<String, Any>()
            globalObj.keys().forEach { k -> globalValues[k] = globalObj.get(k) }
            val portable = portableValues(globalValues, only)
            prefs.restoreBackup(portable)
            totalRestored += portable.size
        }

        if (profiles != null && only == null) {
            root.optJSONObject("newCarDefaults")?.let { defaults ->
                val values = defaults.keys().asSequence().associateWith { defaults.get(it) }
                totalRestored += profiles.newCarDefaults.restoreNewCarValues(values)
            }
        }

        val profilesArray = root.optJSONArray("profiles")
        if (profilesArray != null) {
            for (i in 0 until profilesArray.length()) {
                val pObj = profilesArray.optJSONObject(i) ?: continue
                val id = pObj.optString("id")
                val name = pObj.optString("name", "Car")
                val modelStr = pObj.optString("model", CarModel.OTHER.name)
                val model = runCatching { CarModel.valueOf(modelStr) }.getOrDefault(CarModel.OTHER)
                val protocolStr = pObj.optString("protocol", CarProtocol.CARLIFE.name)
                val protocol = runCatching { CarProtocol.valueOf(protocolStr) }.getOrDefault(CarProtocol.CARLIFE)
                val linkMode = pObj.optInt("linkMode", 0)

                val targetPrefs = if (profiles != null) {
                    val targetId = when {
                        profiles.prefsFor(id) != null -> {
                            profiles.update(id, name, model)
                            id
                        }
                        // Fresh installs only have the single legacy profile; reuse it for the first imported car.
                        profiles.state.value.profiles.size == 1 && profiles.state.value.profiles[0].id == CarProfiles.LEGACY_ID -> {
                            profiles.update(CarProfiles.LEGACY_ID, name, model)
                            CarProfiles.LEGACY_ID
                        }
                        else -> {
                            profiles.createWithId(id, name, model, protocol, linkMode) ?: id
                        }
                    }
                    profiles.prefsFor(targetId) ?: prefs
                } else {
                    prefs
                }

                val valuesObj = pObj.optJSONObject("values")
                if (valuesObj != null) {
                    val pValues = linkedMapOf<String, Any>()
                    valuesObj.keys().forEach { k -> pValues[k] = valuesObj.get(k) }
                    val portable = portableValues(pValues, only)
                    targetPrefs.restoreBackup(portable)
                    totalRestored += portable.size
                }
            }
        }
        // Switch active profile only after all profile preference stores are populated.
        val activeId = root.optString("activeId", "")
        if (activeId.isNotEmpty() && profiles != null && profiles.prefsFor(activeId) != null) {
            profiles.select(activeId)
        }
        return totalRestored
    }

    /** Filters and coerces raw [values] against the known portable key sets, rejecting malformed types. */
    internal fun portableValues(values: Map<String, *>, only: Collection<String>? = null): Map<String, Any> = buildMap {
        values.forEach { (key, value) ->
            if (only != null && key !in only) return@forEach
            val typed = when {
                key in booleanKeys -> (value as? Boolean) ?: (value as? String)?.toBooleanStrictOrNull()
                // intValueExact rejects fractional numbers or values outside Int range.
                key in integerKeys && value is Number -> runCatching { value.toString().toBigDecimal().intValueExact() }.getOrNull()
                key in stringKeys -> value as? String
                key == "supercastSplit" -> (value as? Number)?.toFloat()?.takeIf(Float::isFinite)
                else -> null
            }
            if (typed != null) put(key, typed)
        }
    }

    /** Encodes UTF-8 text as unpadded URL-safe Base64 for compact look codes. */
    internal fun encode(text: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray())

    /** Decodes a URL-safe Base64 look code back to UTF-8 text, or `null` if malformed. */
    internal fun decode(code: String): String? =
        runCatching { String(Base64.getUrlDecoder().decode(code)) }.getOrNull()

    /** Returns an encoded Base64 string representing [prefs]'s visual look settings. */
    fun lookCode(prefs: Prefs): String = encode(look(prefs))

    /** Returns a shareable `ft://look/<code>` deep link for [prefs]'s visual look settings. */
    fun lookLink(prefs: Prefs): String = "$SCHEME://$LOOK_HOST/${lookCode(prefs)}"

    /** Parses a raw look code or `ft://look/...` URI and applies only [LOOK_KEYS] to [prefs]. */
    fun readLookCode(prefs: Prefs, raw: String): Int {
        val code = raw.trim()
            .removePrefix("$SCHEME://$LOOK_HOST/")
            .removePrefix("$SCHEME://$LOOK_HOST")
            .trim('/', ' ', '\n')
        if (code.isEmpty()) return 0
        val text = decode(code) ?: return 0
        return restore(prefs, text, LOOK_KEYS)
    }
}
