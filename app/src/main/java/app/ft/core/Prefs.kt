package app.ft.core

import android.content.Context
import android.content.SharedPreferences
import app.ft.carlife.JoinWatch
import app.ft.projection.VideoPlans
import app.ft.projection.VideoProfile

/**
 * A preference handle stays bound to its vehicle, even after the selected vehicle changes.
 *
 * Settings listed in [PROFILE_KEYS] are stored per vehicle in `"ft-car-<id>"` (or `"ft"` for
 * [LEGACY_ID]); all other keys live in the shared `"ft"` store.
 */
class Prefs private constructor(context: Context, val profileId: String, private val newCarTemplate: Boolean) {
    constructor(context: Context, vehicleProfileId: String = CarProfiles.selectedId(context)) :
        this(context, vehicleProfileId.also { require(CarProfiles.isProfileId(it)) }, false)

    internal val global: SharedPreferences = context.getSharedPreferences("ft", Context.MODE_PRIVATE)
    private val sp: SharedPreferences = when {
        newCarTemplate -> context.getSharedPreferences("ft-new-car-defaults", Context.MODE_PRIVATE)
        profileId == LEGACY_ID -> global
        else -> context.getSharedPreferences(profileStoreName(profileId), Context.MODE_PRIVATE)
    }

    internal fun newCarValues(): Map<String, Any> {
        check(newCarTemplate)
        return Backup.portableValues(sp.all, NEW_CAR_KEYS)
    }

    internal fun restoreNewCarValues(values: Map<String, Any>): Int {
        check(newCarTemplate)
        val portable = Backup.portableValues(values, NEW_CAR_KEYS)
        val editor = sp.edit().clear()
        portable.forEach { (key, value) -> editor.putValue(key, value) }
        editor.apply()
        return portable.size
    }

    private fun storeFor(key: String) = if (key in PROFILE_KEYS) sp else global

    private fun int(key: String, def: Int) = storeFor(key).getInt(key, def)
    private fun set(key: String, v: Int) = storeFor(key).edit().putInt(key, v).apply()
    private fun bool(key: String, def: Boolean) = storeFor(key).getBoolean(key, def)
    private fun set(key: String, v: Boolean) = storeFor(key).edit().putBoolean(key, v).apply()
    private fun str(key: String, def: String) = storeFor(key).getString(key, def) ?: def
    private fun set(key: String, v: String) = storeFor(key).edit().putString(key, v).apply()
    private fun flt(key: String, def: Float) = storeFor(key).getFloat(key, def)
    private fun set(key: String, v: Float) = storeFor(key).edit().putFloat(key, v).apply()
    private fun lng(key: String, def: Long) = storeFor(key).getLong(key, def)
    private fun set(key: String, v: Long) = storeFor(key).edit().putLong(key, v).apply()

    /**
     * Merged view of global and per-vehicle preferences suitable for backup/export.
     *
     * Excludes [LOCAL_IDENTITY_KEYS] so hardware-bound pairing state is not exported across devices.
     */
    val all: Map<String, *> get() = global.all.filterKeys { it !in PROFILE_KEYS } +
        sp.all.filterKeys { it in PROFILE_KEYS && it !in LOCAL_IDENTITY_KEYS }

    /** Registers [listener] on both the profile store and the global store (when distinct). */
    fun registerListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        sp.registerOnSharedPreferenceChangeListener(listener)
        if (global !== sp) global.registerOnSharedPreferenceChangeListener(listener)
    }

    /** Unregisters [listener] from both the profile store and the global store. */
    fun unregisterListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        sp.unregisterOnSharedPreferenceChangeListener(listener)
        if (global !== sp) global.unregisterOnSharedPreferenceChangeListener(listener)
    }

    /** Writes or removes (`value == null`) a single preference [key] in its owning store. */
    fun put(key: String, value: Any?) {
        val e = storeFor(key).edit()
        e.putValue(key, value)
        e.apply()
    }

    /**
     * Applies a backed-up key/value map into the appropriate stores, invalidating the cached
     * [savedVideoProfile] whenever any input in [VIDEO_PROFILE_INPUTS] changes.
     */
    internal fun restoreBackup(values: Map<String, Any>) = synchronized(videoProfileLock) {
        values.entries.groupBy { storeFor(it.key) }.forEach { (store, entries) ->
            val previous = store.all
            val editor = store.edit()
            val changed = entries.filter { (key, value) -> previous[key] != value }
            changed.forEach { (key, value) -> editor.putValue(key, value) }
            if (changed.any { (key) -> key in VIDEO_PROFILE_INPUTS }) {
                editor.remove("savedVideoProfile").putInt("videoProfileGeneration", videoProfileGeneration + 1)
            }
            editor.apply()
        }
    }

    private fun SharedPreferences.Editor.putValue(key: String, value: Any?) {
        when (value) {
            is Boolean -> putBoolean(key, value)
            is Int -> putInt(key, value)
            is Long -> putLong(key, value)
            is Float -> putFloat(key, value)
            is String -> putString(key, value)
            null -> remove(key)
        }
    }

    // CarLife / head-unit protocol TCP ports.
    var cmdPort: Int get() = int("cmdPort", 7240); set(v) = set("cmdPort", v)
    var videoPort: Int get() = int("videoPort", 8240); set(v) = set("videoPort", v)
    var mediaPort: Int get() = int("mediaPort", 9240); set(v) = set("mediaPort", v)
    var ttsPort: Int get() = int("ttsPort", 9241); set(v) = set("ttsPort", v)
    var vrPort: Int get() = int("vrPort", 9242); set(v) = set("vrPort", v)
    var touchPort: Int get() = int("touchPort", 9340); set(v) = set("touchPort", v)

    // Android Auto connection, stream geometry, and display options.
    var aaPort: Int get() = int("aaPort", 5288); set(v) = set("aaPort", v)
    var aaSelfPort: Int get() = int("aaSelfPort", 5277); set(v) = set("aaSelfPort", v)
    var aaWidth: Int get() = int("aaWidth", 1280); set(v) = set("aaWidth", v)
    var aaHeight: Int get() = int("aaHeight", 720); set(v) = set("aaHeight", v)
    var aaFps: Int get() = app.ft.aa.AaProtocol.supportedFps(int("aaFps", 30)); set(v) = set("aaFps", app.ft.aa.AaProtocol.supportedFps(v))
    // FT167: owner requests ~1.5x larger Android Auto targets.
    // Migrate only the legacy 160 DPI once; preserve intentional custom values.
    // Storing the marker also lets the user manually revert to 160 without
    // subsequent sessions silently overriding that choice.
    var aaDensity: Int
        get() {
            if (!bool("aaDensityBoost167", false)) synchronized(sp) {
                if (!bool("aaDensityBoost167", false)) {
                    val updated = app.ft.aa.AaUiDensity.migrate(int("aaDensity", 160))
                    sp.edit().putInt("aaDensity", updated)
                        .putBoolean("aaDensityBoost167", true).apply()
                }
            }
            return int("aaDensity", 240)
        }
        set(v) = synchronized(sp) {
            sp.edit().putInt("aaDensity", v.coerceIn(120, 480))
                .putBoolean("aaDensityBoost167", true).apply()
        }
    var aaPhoneScreenOff: Boolean get() = bool("aaPhoneScreenOff", true); set(v) = set("aaPhoneScreenOff", v)
    var aaControlsLeft: Boolean get() = bool("aaControlsLeft", true); set(v) = set("aaControlsLeft", v)
    var aaClusterNavigation: Boolean get() = bool("aaClusterNavigation", true); set(v) = set("aaClusterNavigation", v)
    internal var aaClusterNavigationDrops: Int get() = int("aaClusterNavigationDrops", 0); set(v) = set("aaClusterNavigationDrops", v)
    var aaDrivingRestrictions: Boolean get() = bool(AA_DRIVING_RESTRICTIONS, false); set(v) = set(AA_DRIVING_RESTRICTIONS, v)
    var aaMatchCar: Boolean get() = bool("aaMatchCar", true); set(v) = set("aaMatchCar", v)

    // Car-stream video encoder configuration and generation-stamped profile cache.
    var videoSize: Int get() = int("pictureSize", VideoPlans.SIZE_CAR); set(v) = setVideo("pictureSize", v)
    var videoWidth: Int get() = int("videoWidth", 0); set(v) = setVideo("videoWidth", v)
    var videoHeight: Int get() = int("videoHeight", 0); set(v) = setVideo("videoHeight", v)
    var videoFps: Int get() = int("videoFps", 0); set(v) = setVideo("videoFps", v)
    var videoMinFps: Int get() = int("videoMinFps", 0); set(v) = setVideo("videoMinFps", v)
    var videoBitrate: Int get() = int("pictureBitrate", VideoPlans.DEFAULT_BITRATE); set(v) = setVideo("pictureBitrate", v)
    var videoQpFloor: Int get() = int("videoQpFloor", 22); set(v) = setVideo("videoQpFloor", v)
    var carDensity: Int get() = int("carDensity", 160); set(v) = set("carDensity", v)
    var encoderSavePower: Boolean get() = bool("encoderSavePower", false); set(v) {
        synchronized(videoProfileLock) {
            if (v != encoderSavePower) sp.edit().putBoolean("encoderSavePower", v)
                .remove("savedVideoProfile").putInt("videoProfileGeneration", videoProfileGeneration + 1).apply()
        }
    }
    private fun setVideo(key: String, value: Int) = synchronized(videoProfileLock) {
        if (sp.contains(key) && int(key, 0) == value) return@synchronized
        sp.edit().putInt(key, value).remove("savedVideoProfile")
            .putInt("videoProfileGeneration", videoProfileGeneration + 1).apply()
    }
    /** Composite key of all encoder inputs used to verify [savedVideoProfile] freshness. */
    val videoSettingsKey: String get() = listOf(videoSize, videoWidth, videoHeight, videoFps,
        videoMinFps, videoBitrate, videoQpFloor, encoderSavePower).joinToString(":")
    val videoProfileGeneration: Int get() = int("videoProfileGeneration", 0)
    val savedVideoProfile: VideoProfile? get() = VideoProfile.decode(str("savedVideoProfile", ""))

    /**
     * Persists a negotiated [profile] only if [generation] and [videoSettingsKey] still match,
     * preventing stale async encoder probes from overwriting newer user settings.
     */
    fun saveVideoProfile(profile: VideoProfile, generation: Int) = synchronized(videoProfileLock) {
        if (generation != videoProfileGeneration || profile.settingsKey != videoSettingsKey) return@synchronized
        set("savedVideoProfile", profile.encode())
    }

    /** Invalidates [savedVideoProfile] and bumps [videoProfileGeneration]. */
    fun clearVideoProfile() = synchronized(videoProfileLock) {
        sp.edit().remove("savedVideoProfile")
            .putInt("videoProfileGeneration", videoProfileGeneration + 1).apply()
    }
    var carSizedApps: Boolean get() = bool("carSizedApps", false); set(v) = set("carSizedApps", v)
    var muteWhileProjecting: Boolean get() = bool("muteWhileProjecting", true); set(v) = set("muteWhileProjecting", v)
    var soundOverBluetooth: Boolean get() = bool("soundOverBluetooth", false); set(v) = set("soundOverBluetooth", v)
    var hideChatAudio: Boolean get() = bool("hideChatAudio", true); set(v) = set("hideChatAudio", v)

    var aaBluetooth: Boolean get() = bool("aaBluetooth", false); set(v) = set("aaBluetooth", v)
    var aaPackage: String get() = str("aaPackage", "com.google.android.projection.gearhead"); set(v) = set("aaPackage", v)
    var aaServerPackage: String get() = str("aaServerPackage", ""); set(v) = set("aaServerPackage", v)
    var aaStopServerOnDisconnect: Boolean get() = bool("aaStopServerOnDisconnect", false); set(v) = set("aaStopServerOnDisconnect", v)
    var aaServerStartLabel: String get() = str("aaServerStartLabel", ""); set(v) = set("aaServerStartLabel", v)
    var aaServerStopLabel: String get() = str("aaServerStopLabel", ""); set(v) = set("aaServerStopLabel", v)
    var aaAutoStart: Boolean get() = bool("aaAutoStart", false); set(v) = set("aaAutoStart", v)
    var aaOnly: Boolean get() = bool("aaOnly", false); set(v) = set("aaOnly", v)
    var analytics: Boolean get() = bool("analytics", true); set(v) = set("analytics", v)
    var updateCheckedAt: Long get() = lng("update_checked_at", 0L); set(v) = set("update_checked_at", v)
    var updateSkipped: String get() = str("update_skipped", ""); set(v) = set("update_skipped", v)
    val shouldAutoStartAa: Boolean
        get() = launchTarget == "aa"
    val launchTarget: String get() = if (aaOnly) "aa" else openOnConnect
    var aaPrepareBeforeConnect: Boolean get() = bool("aaPrepareBeforeConnect", true); set(v) = set("aaPrepareBeforeConnect", v)
    var aaShowReturnButton: Boolean get() = bool("aaShowReturnButton", true); set(v) = set("aaShowReturnButton", v)
    var aaCorner: Int get() = int("aaCorner", 0); set(v) = set("aaCorner", v)
    var carBackground: String get() = str("carBackground", "deep"); set(v) = set("carBackground", v)
    var carAccent: Int get() = int("carAccent", 0xFF5FE3C0.toInt()); set(v) = set("carAccent", v)
    var carLayout: Int get() = int("carLayout", 0); set(v) = set("carLayout", v)
    var carGlass: Boolean get() = bool("carGlass", false); set(v) = set("carGlass", v)
    var carEco: Boolean get() = bool("carEco", true); set(v) = set("carEco", v)
    var carLauncherScreenOff: Boolean get() = bool("carLauncherScreenOff", false); set(v) = set("carLauncherScreenOff", v)
    var carTiles: String get() = str("carTiles", "music,videos,youtube,maps,browser,apps"); set(v) = set("carTiles", v)
    var carClock24: Boolean get() = bool("carClock24", true); set(v) = set("carClock24", v)
    var carShowLink: Boolean get() = bool("carShowLink", false); set(v) = set("carShowLink", v)
    internal var musicBufferHistory: String
        get() = str("musicBufferHistory", "")
        set(value) = set("musicBufferHistory", value)

    var carAudioBufferSeconds: Int
        get() = int("carAudioBufferSeconds", DEFAULT_AUDIO_BUFFER_SECONDS).takeIf { it in AUDIO_BUFFER_RANGE } ?: DEFAULT_AUDIO_BUFFER_SECONDS
        set(value) = set("carAudioBufferSeconds", value.takeIf { it in AUDIO_BUFFER_RANGE } ?: DEFAULT_AUDIO_BUFFER_SECONDS)
    var carMusicRate: Int
        get() = int("carMusicRate", DEFAULT_MUSIC_RATE).takeIf { it in MUSIC_RATES } ?: DEFAULT_MUSIC_RATE
        set(value) = set("carMusicRate", value.takeIf { it in MUSIC_RATES } ?: DEFAULT_MUSIC_RATE)

    var carSongInfo: Boolean get() = bool("carSongInfo", true); set(v) = set("carSongInfo", v)

    var language: String get() = str("language", ""); set(v) = set("language", v)
    var glassPhoneUi: Boolean get() = bool("glassPhoneUi", false); set(v) = set("glassPhoneUi", v)
    var themeMode: Int get() = int("themeMode", 0); set(v) = set("themeMode", v)

    var carName: String get() = str("carName", "FT"); set(v) = set("carName", v)
    var autoConnect: Boolean get() = bool("autoConnect", false); set(v) = set("autoConnect", v)
    var carProtocol: CarProtocol get() = CarProtocol.fromId(str("carProtocol", "carlife")); set(v) = set("carProtocol", v.id)
    var carP2pName: String get() = str("carP2pName", ""); set(v) = set("carP2pName", v)
    var carBtName: String get() = str("carBtName", ""); set(v) = set("carBtName", v)
    var carBtAddress: String get() = str("carBtAddress", ""); set(v) = set("carBtAddress", v)
    var carBtReconnect: Boolean get() = bool("carBtReconnect", false); set(v) = set("carBtReconnect", v)
    var carLifeHotspotBluetoothAddress: String
        get() = str("carLifeHotspotBluetoothAddress", "")
        set(value) = set("carLifeHotspotBluetoothAddress", value)
    val carLifeVehicleAddress: String get() = str("carLifeVehicleAddress", "")
    val carLifeVehicleName: String get() = str("carLifeVehicleName", "")
    val carLifeWifiAddress: String get() = str("carLifeWifiAddress", "")
    val carLifeFrequencyMhz: Int get() = int("carLifeFrequencyMhz", 0)
    val carLifeVehicleRevision: Int get() = int("carLifeVehicleRevision", 0)
    var showOtherDevicesInLogs: Boolean get() = bool("showOtherDevicesInLogs", false); set(v) = set("showOtherDevicesInLogs", v)

    /** Called only after projection succeeded through this Bluetooth/Wi-Fi Direct exchange. */
    fun confirmCarLifeVehicle(address: String, name: String, wifiAddress: String, revision: Int, frequencyMhz: Int = 0): Boolean = synchronized(carLifeVehicleLock) {
        val bluetooth = address.trim()
        val wifi = wifiAddress.trim()
        // Reject stale confirmations after forgetCarLifeVehicle() bumped the revision,
        // and refuse to silently overwrite a different confirmed vehicle address.
        if (bluetooth.isEmpty() || wifi.isEmpty() || revision != carLifeVehicleRevision) return@synchronized false
        val saved = carLifeVehicleAddress
        if (saved.isNotEmpty() && !saved.equals(bluetooth, ignoreCase = true)) return@synchronized false
        sp.edit().putString("carLifeVehicleAddress", bluetooth)
            .putString("carLifeVehicleName", name.trim())
            .putString("carLifeWifiAddress", wifi)
            .also { if (frequencyMhz in 2400..7125) it.putInt("carLifeFrequencyMhz", frequencyMhz) }
            .putString("carBtAddress", bluetooth).apply()
        true
    }

    /** Clears confirmed CarLife pairing addresses and bumps [carLifeVehicleRevision] to fence in-flight probes. */
    fun forgetCarLifeVehicle() = synchronized(carLifeVehicleLock) {
        sp.edit().remove("carLifeVehicleAddress").remove("carLifeVehicleName").remove("carLifeWifiAddress").remove("carLifeFrequencyMhz")
            .remove("carBtAddress").remove("carP2pName").remove("carLifeHotspotBluetoothAddress")
            .putInt("carLifeVehicleRevision", carLifeVehicleRevision + 1).apply()
    }
    /** Consent to save exact vehicle coordinates in FT diagnostic logs; off by default. */
    var vehicleCoordinateLogging: Boolean get() = bool("vehicleCoordinateLogging", false); set(v) = set("vehicleCoordinateLogging", v)
    var iccoaMicGain: Int
        get() = Pcm16Gain.clamp(int("iccoaMicGain", 1))
        set(v) = set("iccoaMicGain", Pcm16Gain.clamp(v))
    var swapTrackKeys: Boolean get() = bool("swapTrackKeys", false); set(v) = set("swapTrackKeys", v)
    var guidanceMode: Int get() = int("directions", CarAudioBus.GUIDANCE_UNTOUCHED); set(v) = set("directions", v)
    var linkMode: Int get() = int("linkMode", 0); set(v) = set("linkMode", v)
    var autoHotspot: Boolean get() = bool("autoHotspot", false); set(v) = set("autoHotspot", v)
    var carP2pAutoRole: Boolean get() = bool("carP2pAutoRole", false); set(v) = set("carP2pAutoRole", v)
    var carP2pPhoneGroup: Boolean get() = bool("carP2pPhoneGroup", false); set(v) = set("carP2pPhoneGroup", v)
    var carWpsPin: String get() = str("carWpsPin", ""); set(v) = set("carWpsPin", v)
    var carJoinPollSeconds: Int
        get() = JoinWatch.pollSeconds(int("carJoinPollSeconds", JoinWatch.DEFAULT_POLL_SECONDS))
        set(v) = set("carJoinPollSeconds", JoinWatch.pollSeconds(v))

    var carJoinTimeoutSeconds: Int
        get() = JoinWatch.timeoutSeconds(int("carJoinTimeoutSeconds", JoinWatch.DEFAULT_TIMEOUT_SECONDS))
        set(v) = set("carJoinTimeoutSeconds", JoinWatch.timeoutSeconds(v))

    var mapsPackage: String get() = str("pkgMaps", "com.google.android.apps.maps"); set(v) = set("pkgMaps", v)
    var musicPackage: String get() = str("pkgMusic", "com.spotify.music"); set(v) = set("pkgMusic", v)
    var videoPackage: String get() = str("pkgVideo", "com.teamsmart.videomanager.tv"); set(v) = set("pkgVideo", v)
    var phonePackage: String get() = str("pkgPhone", "com.samsung.android.dialer"); set(v) = set("pkgPhone", v)

    var carInfoRight: Boolean get() = bool("carInfoRight", false); set(v) = set("carInfoRight", v)
    var carColumns: Int get() = int("carColumns", 0); set(v) = set("carColumns", v)
    var carShowClock: Boolean get() = bool("carShowClock", true); set(v) = set("carShowClock", v)
    var carShowMusic: Boolean get() = bool("carShowMusic", true); set(v) = set("carShowMusic", v)
    var carShowAa: Boolean get() = bool("carShowAa", true); set(v) = set("carShowAa", v)
    var carShowCarHome: Boolean get() = bool("carShowCarHome", true); set(v) = set("carShowCarHome", v)

    var carWidgets: String get() = str("carWidgets", ""); set(v) = set("carWidgets", v)
    var weatherFahrenheit: Boolean get() = bool("weatherFahrenheit", false); set(v) = set("weatherFahrenheit", v)
    var speedMph: Boolean get() = bool("speedMph", false); set(v) = set("speedMph", v)
    var lastLatitude: Float get() = flt("lastLatitude", 0f); set(v) = set("lastLatitude", v)
    var lastLongitude: Float get() = flt("lastLongitude", 0f); set(v) = set("lastLongitude", v)

    var carDayNight: Boolean get() = bool("carDayNight", false); set(v) = set("carDayNight", v)
    var carNightBackground: String get() = str("carNightBackground", "black"); set(v) = set("carNightBackground", v)
    var carNightAccent: Int get() = int("carNightAccent", 0); set(v) = set("carNightAccent", v)

    var voiceAssistant: VoiceAssistant get() = VoiceAssistant.fromStored(int("voiceAssistant", 0)); set(v) = set("voiceAssistant", v.stored)

    var wheelLongNext: Int get() = int("wheelLongNext", 0); set(v) = set("wheelLongNext", v)
    var wheelLongPrev: Int get() = int("wheelLongPrev", 0); set(v) = set("wheelLongPrev", v)
    var gearReverse: Int get() = int("gearReverse", 1); set(v) = set("gearReverse", v)
    var gearPark: Int get() = int("gearPark", 0); set(v) = set("gearPark", v)
    var gearReverseSound: Int get() = int("gearReverseSound", 0); set(v) = set("gearReverseSound", v)
    var gearParkSound: Int get() = int("gearParkSound", 0); set(v) = set("gearParkSound", v)
    var gearReverseLevel: Int get() = int("gearReverseLevel", 20); set(v) = set("gearReverseLevel", v)
    var gearParkLevel: Int get() = int("gearParkLevel", 20); set(v) = set("gearParkLevel", v)

    // Older profiles used a separate switch when no explicit target was selected.
    var openOnConnect: String
        get() = str("openOnConnect", "").trim().ifEmpty { if (aaAutoStart) "aa" else "" }
        set(value) {
            sp.edit().putString("openOnConnect", value).remove("aaAutoStart").apply()
        }
    var openOnConnectSecond: String get() = str("openOnConnectSecond", ""); set(v) = set("openOnConnectSecond", v)

    var weatherCelsius: Float get() = flt("weatherCelsius", 0f); set(v) = set("weatherCelsius", v)
    var weatherCode: Int get() = int("weatherCode", -1); set(v) = set("weatherCode", v)
    var weatherAt: Long get() = lng("weatherAt", 0L); set(v) = set("weatherAt", v)

    var supercastToken: String get() = str("supercastToken", ""); set(v) = set("supercastToken", v)
    var playPermissionsExplained: Boolean get() = bool("playPermissionsExplained", false); set(v) = set("playPermissionsExplained", v)
    var supercastOn: Boolean get() = bool("supercastOn", false); set(v) = set("supercastOn", v)
    var supercastScreenOff: Boolean get() = bool("supercastScreenOff", true); set(v) = set("supercastScreenOff", v)
    var supercastApps: String get() = str("supercastApps", ""); set(v) = set("supercastApps", v)
    var supercastWay: Int get() = int("supercastWay", 0); set(v) = set("supercastWay", v)
    var supercastDockHidden: Boolean get() = bool("supercastDockHidden", false); set(v) = set("supercastDockHidden", v)
    var supercastSplit: Float get() = flt("supercastSplit", 0.5f); set(v) = set("supercastSplit", v)

    var autoBackupInterval: Int get() = int("autoBackupInterval", AUTO_BACKUP_AFTER_DRIVE); set(v) = set("autoBackupInterval", v)
    var lastAutoBackupTime: Long get() = lng("lastAutoBackupTime", 0L); set(v) = set("lastAutoBackupTime", v)
    var autoBackupFolderUri: String get() = str("autoBackupFolderUri", ""); set(v) = set("autoBackupFolderUri", v)
    var autoBackupFolderName: String get() = str("autoBackupFolderName", ""); set(v) = set("autoBackupFolderName", v)

    companion object {
        const val AUTO_BACKUP_OFF = 0
        const val AUTO_BACKUP_AFTER_DRIVE = 1
        const val AUTO_BACKUP_DAILY = 2
        const val AUTO_BACKUP_WEEKLY = 3

        const val LEGACY_ID = "legacy"
        internal const val AA_DRIVING_RESTRICTIONS = "aaDrivingRestrictions"
        internal fun profileStoreName(id: String) = "ft-car-$id"
        const val DEFAULT_AUDIO_BUFFER_SECONDS = 12
        val AUDIO_BUFFER_RANGE = 1..60
        val AUDIO_BUFFER_SECONDS = listOf(3, 6, DEFAULT_AUDIO_BUFFER_SECONDS, 20, 30, 60)
        const val DEFAULT_MUSIC_RATE = 48000
        val MUSIC_RATES = listOf(DEFAULT_MUSIC_RATE, 44100, 32000, 24000, 22050, 16000)

        private val VIDEO_PROFILE_INPUTS = setOf(
            "pictureSize", "videoWidth", "videoHeight", "videoFps", "videoMinFps",
            "pictureBitrate", "videoQpFloor", "encoderSavePower"
        )

        // Opt in explicitly: new installation/runtime settings remain shared by all vehicles.
        internal val PROFILE_KEYS = setOf(
            "cmdPort", "videoPort", "mediaPort", "ttsPort", "vrPort", "touchPort",
            "aaPort", "aaSelfPort", "aaWidth", "aaHeight", "aaFps", "aaDensity", "aaDensityBoost167",
            "aaControlsLeft", "aaClusterNavigation", "aaClusterNavigationDrops", AA_DRIVING_RESTRICTIONS, "aaMatchCar", "aaBluetooth", "aaPackage", "aaServerPackage",
            "aaPhoneScreenOff", "aaAutoStart", "aaOnly", "aaPrepareBeforeConnect", "aaShowReturnButton", "aaCorner",
            "pictureSize", "videoWidth", "videoHeight", "videoFps", "videoMinFps", "pictureBitrate", "videoQpFloor",
            "carDensity", "encoderSavePower", "savedVideoProfile", "videoProfileGeneration", "carSizedApps",
            "muteWhileProjecting", "soundOverBluetooth", "hideChatAudio", "iccoaMicGain", "directions", "carAudioBufferSeconds", "carMusicRate", "musicBufferHistory",
            "carName", "autoConnect", "carProtocol", "linkMode", "carP2pName", "carBtName", "carBtAddress",
            "carBtReconnect", "carLifeVehicleAddress", "carLifeVehicleName", "carLifeWifiAddress", "carLifeVehicleRevision", "carLifeFrequencyMhz",
            "carLifeHotspotBluetoothAddress", "autoHotspot",
            "carWpsPin", "carJoinPollSeconds", "carJoinTimeoutSeconds", "carP2pAutoRole", "carP2pPhoneGroup", "swapTrackKeys", "wheelLongNext", "wheelLongPrev", "voiceAssistant",
            "gearReverse", "gearPark", "gearReverseSound", "gearParkSound", "gearReverseLevel", "gearParkLevel",
            "pkgMaps", "pkgMusic", "pkgVideo", "pkgPhone", "openOnConnect", "openOnConnectSecond",
            "carBackground", "carAccent", "carLayout", "carGlass", "carEco", "carLauncherScreenOff", "carTiles", "carClock24", "carShowLink", "carSongInfo",
            "carInfoRight", "carColumns", "carShowClock", "carShowMusic", "carShowAa", "carShowCarHome",
            "carWidgets", "weatherFahrenheit", "speedMph", "carDayNight", "carNightBackground", "carNightAccent",
            "supercastOn", "supercastScreenOff", "supercastApps", "supercastWay", "supercastDockHidden", "supercastSplit"
        )
        internal fun forNewCars(context: Context) = Prefs(context, "+defaults", true)

        // Settings offered in the new-car template. Pairing details and session data stay with the car.
        private val NEW_CAR_KEYS = VIDEO_PROFILE_INPUTS + setOf(
            "carProtocol", "linkMode", "autoConnect", "carBtReconnect", "openOnConnect", "aaPrepareBeforeConnect",
            "carDensity", "directions", "soundOverBluetooth", "muteWhileProjecting", "carAudioBufferSeconds", "carMusicRate",
            "carSongInfo", "hideChatAudio", "iccoaMicGain",
            "aaPhoneScreenOff", "aaClusterNavigation", AA_DRIVING_RESTRICTIONS, "aaShowReturnButton",
            "aaMatchCar", "aaControlsLeft", "aaPort", "aaWidth", "aaHeight", "aaFps", "aaDensity", "aaDensityBoost167",
            "swapTrackKeys", "wheelLongNext", "wheelLongPrev", "gearReverse", "gearPark",
            "gearReverseSound", "gearParkSound", "gearReverseLevel", "gearParkLevel"
        )

        // Hardware-bound addresses excluded from backup exports in [all].
        private val LOCAL_IDENTITY_KEYS = setOf(
            "carBtAddress", "carLifeVehicleAddress", "carLifeVehicleName", "carLifeWifiAddress", "carLifeVehicleRevision", "carLifeFrequencyMhz",
            "carLifeHotspotBluetoothAddress"
        )
    }
}

// Process-wide locks shared across Prefs instances targeting the same underlying SharedPreferences files.
private val videoProfileLock = Any()
private val carLifeVehicleLock = Any()
