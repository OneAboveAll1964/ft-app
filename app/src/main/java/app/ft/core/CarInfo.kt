package app.ft.core

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Build
import android.os.Looper
import android.provider.CalendarContract
import app.ft.FTApp
import app.ft.R
import app.ft.ui.car.CarStyle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * Collects live telemetry for the car-home info widgets (battery, GPS speed, weather, and next calendar event).
 *
 * Listeners and polling coroutines run only for the widget IDs passed to [start] and are torn down by [stop].
 */
object CarInfo {
    private const val TAG = "Info"
    private const val WEATHER_EVERY_MS = 20 * 60 * 1000L
    private const val CALENDAR_EVERY_MS = 5 * 60 * 1000L
    private const val AHEAD_MS = 12 * 60 * 60 * 1000L

    /** Current weather reading in Celsius with WMO [code] and fetch timestamp [at] (epoch millis). */
    data class Weather(val celsius: Double, val code: Int, val at: Long)
    /** Upcoming calendar instance with [title], [start] time (epoch millis), and [allDay] flag. */
    data class Event(val title: String, val start: Long, val allDay: Boolean)

    private val _weather = MutableStateFlow<Weather?>(null)
    /** Latest fetched or cached weather snapshot, or `null` if unavailable. */
    val weather: StateFlow<Weather?> = _weather

    private val _battery = MutableStateFlow(-1)
    /** Phone battery percentage in `0..100`, or `-1` when unknown. */
    val battery: StateFlow<Int> = _battery

    private val _charging = MutableStateFlow(false)
    /** True while the phone is charging or full on external power. */
    val charging: StateFlow<Boolean> = _charging

    private val _speed = MutableStateFlow(-1f)
    /** GPS speed in km/h, or `-1f` when no valid speed fix is available. */
    val speed: StateFlow<Float> = _speed

    private val _event = MutableStateFlow<Event?>(null)
    /** Next calendar event within the next 12 hours, or `null` if none or permission is missing. */
    val event: StateFlow<Event?> = _event

    private val jobs = mutableListOf<Job>()
    private var batteryWatch: BroadcastReceiver? = null
    private var speedWatch: LocationListener? = null
    private var wanted = emptyList<String>()

    /** Starts observers and polling jobs for the requested [widgets], replacing any prior configuration. */
    fun start(context: Context, scope: CoroutineScope, widgets: List<String>) {
        if (widgets == wanted) return
        stop(context)
        wanted = widgets
        if (widgets.isEmpty()) return
        val ctx = context.applicationContext
        if (CarStyle.WIDGET_BATTERY in widgets) watchBattery(ctx)
        if (CarStyle.WIDGET_SPEED in widgets) watchSpeed(ctx)
        if (CarStyle.WIDGET_WEATHER in widgets) {
            jobs += scope.launch {
                cachedWeather()?.let { _weather.value = it }
                while (isActive) {
                    refreshWeather(ctx)
                    delay(WEATHER_EVERY_MS)
                }
            }
        }
        if (CarStyle.WIDGET_CALENDAR in widgets) {
            jobs += scope.launch {
                while (isActive) {
                    _event.value = withContext(Dispatchers.IO) { nextEvent(ctx) }
                    delay(CALENDAR_EVERY_MS)
                }
            }
        }
    }

    /** Cancels all widget polling jobs and unregisters battery/GPS listeners. */
    fun stop(context: Context) {
        wanted = emptyList()
        jobs.forEach { it.cancel() }
        jobs.clear()
        val ctx = context.applicationContext
        batteryWatch?.let { runCatching { ctx.unregisterReceiver(it) } }
        batteryWatch = null
        speedWatch?.let { listener ->
            runCatching { (ctx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager)?.removeUpdates(listener) }
        }
        speedWatch = null
        _speed.value = -1f
    }

    private fun granted(context: Context, permission: String) =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    /** Returns `true` if neither fine nor coarse location permission has been granted. */
    fun needsLocation(context: Context) =
        !granted(context, Manifest.permission.ACCESS_FINE_LOCATION) && !granted(context, Manifest.permission.ACCESS_COARSE_LOCATION)

    /** Returns `true` if `READ_CALENDAR` permission has not been granted. */
    fun needsCalendar(context: Context) = !granted(context, Manifest.permission.READ_CALENDAR)

    private fun watchBattery(context: Context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) {
                val level = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
                val scale = i?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
                if (level >= 0 && scale > 0) _battery.value = level * 100 / scale
                val status = i?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
                _charging.value = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
            }
        }
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        val sticky = runCatching {
            if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else context.registerReceiver(receiver, filter)
        }.getOrNull()
        batteryWatch = receiver
        // Seed initial battery state immediately from the sticky broadcast.
        sticky?.let { receiver.onReceive(context, it) }
    }

    private fun watchSpeed(context: Context) {
        if (needsLocation(context)) return
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        val listener = LocationListener { location ->
            // Android Location.speed is in m/s; convert to km/h.
            _speed.value = if (location.hasSpeed()) location.speed * 3.6f else -1f
            remember(location)
        }
        val ok = try {
            manager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, listener, Looper.getMainLooper())
            true
        } catch (_: SecurityException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        }
        if (ok) speedWatch = listener else DiagLog.w(TAG, "GPS speed provider unavailable; speed widget disabled | provider=gps")
    }

    private fun remember(location: Location) {
        val prefs = FTApp.instance.prefs
        prefs.lastLatitude = location.latitude.toFloat()
        prefs.lastLongitude = location.longitude.toFloat()
    }

    private fun cachedWeather(): Weather? {
        val prefs = FTApp.instance.prefs
        val at = prefs.weatherAt
        if (at == 0L) return null
        return Weather(prefs.weatherCelsius.toDouble(), prefs.weatherCode, at)
    }

    private suspend fun refreshWeather(context: Context) {
        val point = lastKnownPosition(context) ?: return
        val fetched = withContext(Dispatchers.IO) { fetchWeather(point.first, point.second) } ?: return
        val prefs = FTApp.instance.prefs
        prefs.weatherCelsius = fetched.celsius.toFloat()
        prefs.weatherCode = fetched.code
        prefs.weatherAt = fetched.at
        _weather.value = fetched
    }

    /** Returns the freshest cached device coordinates, falling back to saved preferences. */
    internal fun lastKnownPosition(context: Context): Pair<Double, Double>? {
        val prefs = FTApp.instance.prefs
        if (!needsLocation(context)) {
            val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            val last = try {
                manager?.getProviders(true)?.asSequence()
                    ?.mapNotNull { manager.getLastKnownLocation(it) }
                    ?.maxByOrNull { it.time }
            } catch (_: SecurityException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
            if (last != null) {
                remember(last)
                return last.latitude to last.longitude
            }
        }
        val latitude = prefs.lastLatitude.toDouble()
        val longitude = prefs.lastLongitude.toDouble()
        if (latitude == 0.0 && longitude == 0.0) return null
        return latitude to longitude
    }

    /** Queries Open-Meteo for current temperature and WMO weather code at ([latitude], [longitude]). */
    internal fun fetchWeather(latitude: Double, longitude: Double): Weather? {
        var connection: HttpURLConnection? = null
        return runCatching {
            val url = URL(
                String.format(
                    Locale.US,
                    // The Play build sends a location rounded to about a kilometre, as its privacy policy says.
                    if (app.ft.BuildConfig.PLAY) "https://api.open-meteo.com/v1/forecast?latitude=%.2f&longitude=%.2f&current=temperature_2m,weather_code"
                    else "https://api.open-meteo.com/v1/forecast?latitude=%.4f&longitude=%.4f&current=temperature_2m,weather_code",
                    latitude, longitude
                )
            )
            connection = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 8000
                requestMethod = "GET"
            }
            parseWeather(connection!!.inputStream.bufferedReader().use { it.readText() })
        }.onFailure {
            val sanitized = it.message?.substringBefore('?')?.takeIf { m -> m.isNotBlank() }?.let { m -> " detail=$m" } ?: ""
            DiagLog.w(TAG, "Failed to fetch weather from Open-Meteo; keeping cached reading | error=${it.javaClass.simpleName}$sanitized")
        }
            .also { runCatching { connection?.disconnect() } }
            .getOrNull()
    }

    /** Parses an Open-Meteo JSON response into a [Weather] snapshot, or `null` if malformed. */
    internal fun parseWeather(body: String): Weather? = runCatching {
        val current = JSONObject(body).getJSONObject("current")
        Weather(current.getDouble("temperature_2m"), current.optInt("weather_code", -1), System.currentTimeMillis())
    }.getOrNull()

    private fun nextEvent(context: Context): Event? {
        if (needsCalendar(context)) return null
        val now = System.currentTimeMillis()
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon()
            .appendPath(now.toString())
            .appendPath((now + AHEAD_MS).toString())
            .build()
        val columns = arrayOf(CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN, CalendarContract.Instances.ALL_DAY)
        return runCatching {
            context.contentResolver.query(uri, columns, null, null, CalendarContract.Instances.BEGIN + " ASC")?.use { cursor ->
                var found: Event? = null
                while (found == null && cursor.moveToNext()) {
                    val title = cursor.getString(0)?.trim().orEmpty()
                    val start = cursor.getLong(1)
                    val allDay = cursor.getInt(2) == 1
                    // Keep today's all-day events even though their UTC midnight start is already in the past.
                    if (title.isNotEmpty() && (allDay || start >= now)) found = Event(title, start, allDay)
                }
                found
            }
        }.onFailure {
            val detail = it.message?.takeIf { m -> m.isNotBlank() }?.let { m -> " detail=$m" } ?: ""
            DiagLog.w(TAG, "Failed to query upcoming calendar events; calendar widget cleared | error=${it.javaClass.simpleName}$detail")
        }.getOrNull()
    }

    /** Maps a WMO weather [code] to a localized string resource ID. */
    fun label(code: Int): Int = when (code) {
        0, 1 -> R.string.weather_clear
        2, 3 -> R.string.weather_cloudy
        45, 48 -> R.string.weather_fog
        51, 53, 55, 56, 57 -> R.string.weather_drizzle
        61, 63, 65, 66, 67, 80, 81, 82 -> R.string.weather_rain
        71, 73, 75, 77, 85, 86 -> R.string.weather_snow
        95, 96, 99 -> R.string.weather_thunder
        else -> R.string.weather_clear
    }
}
