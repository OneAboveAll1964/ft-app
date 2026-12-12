package app.ft.ui.car

import androidx.compose.ui.res.painterResource
import app.ft.R
import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import app.ft.FTApp
import app.ft.core.Prefs
import app.ft.core.SunTimes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.io.File

/** Selectable layout presets for FT's car display launcher. */
enum class CarLayout(val id: Int) {
    CLASSIC(0),
    BENTO(1),
    RAIL(2),
    SUPERCAST(3);

    companion object {
        fun fromId(id: Int): CarLayout = entries.firstOrNull { it.id == id } ?: CLASSIC
    }
}

/**
 * Snapshot of car-display theme, layout, widget, and day/night appearance preferences.
 */
data class CarStyle(
    val background: String = DEFAULT_BACKGROUND,
    val accent: Int = DEFAULT_ACCENT,
    val layout: CarLayout = CarLayout.CLASSIC,
    val glass: Boolean = false,
    val eco: Boolean = true,
    val launcherScreenOff: Boolean = false,
    val tiles: List<String> = parseTiles(DEFAULT_TILES),
    val clock24: Boolean = true,
    val showLink: Boolean = false,
    val corner: Int = 0,
    val aaShowReturnButton: Boolean = true,
    val photoStamp: Long = 0,
    val infoRight: Boolean = false,
    val columns: Int = 0,
    val showClock: Boolean = true,
    val showMusic: Boolean = true,
    val showAa: Boolean = true,
    val showCarHome: Boolean = true,
    val widgets: List<String> = emptyList(),
    val fahrenheit: Boolean = false,
    val mph: Boolean = false,
    val dayNight: Boolean = false,
    val nightBackground: String = "",
    val nightAccent: Int = 0,
    val night: Boolean = false,
    val aaOnly: Boolean = false
) {
    private val dark: Boolean get() = dayNight && night

    /** Active background key, switching to [nightBackground] when auto day/night is in night mode. */
    val backgroundNow: String get() = if (dark && nightBackground.isNotEmpty()) nightBackground else background
    /** Active accent ARGB color, switching to [nightAccent] when auto day/night is in night mode. */
    val accentNow: Int get() = if (dark && nightAccent != 0) nightAccent else accent
    val accentColor: Color get() = Color(accentNow)
    // Pure black/graphite backgrounds need light translucent cards rather than dark ones for contrast.
    val cardColor: Color
        get() = when {
            glass && backgroundNow in LIGHT_CARDS -> Color.White.copy(alpha = 0.11f)
            glass -> Color(0xFF0D1520).copy(alpha = 0.56f)
            backgroundNow in LIGHT_CARDS -> Color.White.copy(alpha = 0.09f)
            else -> Color.Black.copy(alpha = 0.3f)
        }

    companion object {
        const val PHOTO = "photo"
        const val DEFAULT_BACKGROUND = "deep"
        val DEFAULT_ACCENT = 0xFF5FE3C0.toInt()
        const val DEFAULT_TILES = "music,videos,youtube,maps,browser,apps"
        const val MAX_TILES = 8

        const val WIDGET_WEATHER = "weather"
        const val WIDGET_BATTERY = "battery"
        const val WIDGET_SPEED = "speed"
        const val WIDGET_COORDINATES = "coordinates"
        const val WIDGET_COURSE = "course"
        const val WIDGET_CALENDAR = "calendar"
        val WIDGETS = listOf(WIDGET_WEATHER, WIDGET_BATTERY, WIDGET_SPEED,
            WIDGET_COORDINATES, WIDGET_COURSE, WIDGET_CALENDAR)

        fun parseWidgets(raw: String): List<String> =
            raw.split(',').map { it.trim() }.filter { it in WIDGETS }.distinct()

        val PICTURES: List<Pair<String, Int>> = listOf(
            "blade" to R.drawable.car_bg_blade
        )

        fun picture(name: String): Int? = PICTURES.firstOrNull { it.first == name }?.second

        private val LIGHT_CARDS = setOf("black", "graphite")

        val BACKGROUNDS: List<Pair<String, List<Color>>> = listOf(
            "deep" to listOf(Color(0xFF0B1D2A), Color(0xFF0F2634)),
            "mesh" to listOf(Color(0xFF08121B), Color(0xFF111F2D)),
            "midnight" to listOf(Color(0xFF0A0F1F), Color(0xFF1C2541)),
            "ocean" to listOf(Color(0xFF022A3A), Color(0xFF075E7A)),
            "forest" to listOf(Color(0xFF0B2016), Color(0xFF1F4B2E)),
            "sunset" to listOf(Color(0xFF26102E), Color(0xFF7A3414)),
            "rose" to listOf(Color(0xFF2A0F1C), Color(0xFF6B1F3A)),
            "graphite" to listOf(Color(0xFF111111), Color(0xFF2B2B2B)),
            "black" to listOf(Color(0xFF000000), Color(0xFF000000))
        )

        val ACCENTS: List<Int> = listOf(
            0xFF5FE3C0, 0xFF6EA8FE, 0xFFB69CFF, 0xFFFF8AC0, 0xFFFFB066,
            0xFFFFD54F, 0xFF8FE388, 0xFFFF6B6B, 0xFFE6E6E6
        ).map { it.toInt() }

        val BUILT_IN_TILES = listOf("music", "videos", "youtube", "browser", "maps", "apps", "aa", "phone", "supercast")

        fun parseTiles(raw: String): List<String> =
            raw.split(',').map { it.trim() }.filter { it.isNotEmpty() && (it in BUILT_IN_TILES || it.startsWith("app:")) }
                .take(MAX_TILES)

        /** Chooses an automatic column count: single row up to 3 tiles, balanced two-row grid for 4-8. */
        fun columns(count: Int): Int = if (count <= 3) count.coerceAtLeast(1) else (count + 1) / 2

        /** Returns the two-stop gradient colors for [name], falling back to the default background. */
        fun gradient(name: String): List<Color> =
            BACKGROUNDS.firstOrNull { it.first == name }?.second ?: BACKGROUNDS.first().second
    }
}

/**
 * Holds the reactive [CarStyle] state flow and manages profile-scoped custom background photos
 * and sunset/sunrise day-night polling.
 */
object CarStyles {
    private val _current = MutableStateFlow(CarStyle())
    val current: StateFlow<CarStyle> = _current

    /** Returns the custom background JPEG file for [profileId] after validating against path traversal. */
    fun photoFile(context: Context, profileId: String = FTApp.instance.prefs.profileId): File {
        require(profileId == Prefs.LEGACY_ID || runCatching {
            java.util.UUID.fromString(profileId).toString() == profileId
        }.getOrDefault(false))
        return File(context.filesDir, if (profileId == Prefs.LEGACY_ID) "car_background.jpg" else "car_background_$profileId.jpg")
    }

    /** Rebuilds [current] from the active profile's preferences and background photo timestamp. */
    fun reload() {
        val p = FTApp.instance.prefs
        val photo = photoFile(FTApp.instance)
        _current.value = CarStyle(
            background = p.carBackground,
            accent = p.carAccent,
            layout = CarLayout.fromId(p.carLayout),
            glass = p.carGlass,
            eco = p.carEco,
            launcherScreenOff = p.carLauncherScreenOff,
            tiles = CarStyle.parseTiles(p.carTiles).ifEmpty { CarStyle.parseTiles(CarStyle.DEFAULT_TILES) },
            clock24 = p.carClock24,
            showLink = p.carShowLink,
            corner = p.aaCorner.coerceIn(0, CarOverlayPlacement.ABOVE_MICROPHONE),
            aaShowReturnButton = p.aaShowReturnButton,
            photoStamp = if (photo.exists()) photo.lastModified() else 0,
            infoRight = p.carInfoRight,
            columns = p.carColumns.coerceIn(0, 4),
            showClock = p.carShowClock,
            showMusic = p.carShowMusic,
            showAa = p.carShowAa,
            showCarHome = p.carShowCarHome,
            widgets = CarStyle.parseWidgets(p.carWidgets),
            fahrenheit = p.weatherFahrenheit,
            mph = p.speedMph,
            dayNight = p.carDayNight,
            nightBackground = p.carNightBackground,
            nightAccent = p.carNightAccent,
            night = nightNow(p),
            aaOnly = p.aaOnly
        )
    }

    /** Computes whether it is currently night using the last known coordinates (or solar fallback). */
    fun nightNow(p: Prefs, millis: Long = System.currentTimeMillis()): Boolean {
        if (!p.carDayNight) return false
        val latitude = p.lastLatitude.toDouble()
        val longitude = p.lastLongitude.toDouble()
        val position = if (latitude != 0.0 || longitude != 0.0) latitude to longitude else null
        return SunTimes.nightAt(position, millis)
    }

    /** Polls [nightNow] every minute on [scope] to flip day/night styling automatically. */
    fun watchDayNight(scope: CoroutineScope) {
        scope.launch {
            while (true) {
                val p = FTApp.instance.prefs
                val night = nightNow(p)
                val style = _current.value
                if (style.dayNight != p.carDayNight || style.night != night) {
                    _current.value = style.copy(dayNight = p.carDayNight, night = night)
                }
                delay(60_000)
            }
        }
    }

    /** Decodes [uri] subsampled to <= 2560px on each side and saves it as the profile's JPEG backdrop. */
    fun savePhoto(context: Context, uri: Uri, profileId: String = FTApp.instance.prefs.profileId): Boolean = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (bounds.outWidth / sample > 2560 || bounds.outHeight / sample > 2560) sample *= 2
        val bitmap = context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: return false
        photoFile(context, profileId).outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 88, it) }
        true
    }.getOrDefault(false)
}

/** Derives a car dark [ColorScheme] tinted by [accent], adapting `onPrimary` for bright accents. */
fun carScheme(base: ColorScheme, accent: Color): ColorScheme = base.copy(
    primary = accent,
    onPrimary = if (accent.luminance() > 0.45f) Color(0xFF0B1D2A) else Color.White,
    primaryContainer = lerp(accent, Color.Black, 0.62f),
    onPrimaryContainer = lerp(accent, Color.White, 0.7f),
    secondary = lerp(accent, Color.White, 0.25f),
    onSecondary = Color(0xFF0B1D2A),
    secondaryContainer = lerp(accent, Color.Black, 0.72f),
    onSecondaryContainer = lerp(accent, Color.White, 0.75f),
    onBackground = Color.White,
    onSurface = Color.White
)

/** Card background color supplied by the active [CarStyle]. */
val LocalCarCard = staticCompositionLocalOf { Color.Black.copy(alpha = 0.3f) }

/** Whether frosted-glass borders and pre-blurred backdrops are active on the car screen. */
val LocalCarGlass = staticCompositionLocalOf { false }

/** Crisp specular rim border used on frosted-glass car cards with minimal GPU/encoder cost. */
fun carCardBorder(glass: Boolean): BorderStroke? =
    if (glass) BorderStroke(1.dp, Color.White.copy(alpha = 0.14f)) else null

/** Horizontal padding applied to top header rows so they clear the floating return pill. */
val LocalPillRow = androidx.compose.runtime.compositionLocalOf { androidx.compose.foundation.layout.PaddingValues(0.dp) }

/**
 * Returns horizontal padding for top-bar rows when the return pill sits in the top-left (`0`)
 * or top-right (`1`) corner so header titles and controls don't collide with it.
 */
fun pillRowInset(corner: Int, space: androidx.compose.ui.unit.Dp): androidx.compose.foundation.layout.PaddingValues {
    val top = corner == 0 || corner == 1
    if (!top) return androidx.compose.foundation.layout.PaddingValues(0.dp)
    val left = corner == 0
    return androidx.compose.foundation.layout.PaddingValues.Absolute(
        left = if (left) space else 0.dp,
        right = if (left) 0.dp else space
    )
}

/** Renders the configured car backdrop: built-in artwork, custom photo, mesh glow, or gradient. */
@Composable
fun CarBackground(style: CarStyle, modifier: Modifier = Modifier) {
    val bgBlur = if (style.glass) Modifier.blur(22.dp) else Modifier
    val picture = CarStyle.picture(style.backgroundNow)
    if (picture != null) {
        Box(modifier.fillMaxSize().background(Color.Black)) {
            Image(painterResource(picture), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize().then(bgBlur))
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.35f), Color.Black.copy(alpha = 0.65f)))))
        }
        return
    }
    if (style.backgroundNow == CarStyle.PHOTO && style.photoStamp > 0) {
        val photo by produceState<ImageBitmap?>(null, style.photoStamp) {
            value = withContext(Dispatchers.IO) {
                runCatching {
                    BitmapFactory.decodeFile(CarStyles.photoFile(FTApp.instance).path)?.asImageBitmap()
                }.getOrNull()
            }
        }
        Box(modifier.fillMaxSize().background(Color.Black)) {
            photo?.let { Image(it, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize().then(bgBlur)) }
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.35f), Color.Black.copy(alpha = 0.65f)))))
        }
        return
    }
    if (style.backgroundNow == "mesh") {
        val accent = style.accentColor
        Box(modifier.fillMaxSize().background(Brush.linearGradient(CarStyle.gradient("mesh")))) {
            Box(
                Modifier.fillMaxSize().background(
                    Brush.radialGradient(
                        colors = listOf(accent.copy(alpha = 0.26f), Color.Transparent),
                        center = Offset(220f, 160f),
                        radius = 650f
                    )
                )
            )
            Box(
                Modifier.fillMaxSize().background(
                    Brush.radialGradient(
                        colors = listOf(Color(0xFF6EA8FE).copy(alpha = 0.22f), Color.Transparent),
                        center = Offset(1100f, 420f),
                        radius = 700f
                    )
                )
            )
        }
        return
    }
    Box(modifier.fillMaxSize().background(Brush.linearGradient(CarStyle.gradient(style.backgroundNow))))
}
