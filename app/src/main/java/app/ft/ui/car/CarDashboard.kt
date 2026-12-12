package app.ft.ui.car

import android.graphics.Bitmap
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ft.FTApp
import app.ft.R
import app.ft.media.CarPlayer
import app.ft.media.MediaLibrary
import app.ft.media.Track
import app.ft.projection.CarControls
import app.ft.projection.CarControls.Phase
import app.ft.projection.CarControls.ScreenState
import app.ft.ui.components.FitText
import app.ft.ui.components.InkText
import app.ft.ui.theme.LeftToRight
import app.ft.ui.theme.ownDirection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Calendar
import java.util.Locale

/**
 * Asymmetric Bento home dashboard: pairs a refined clock/weather/media column with a
 * prominent featured primary tile (2x1) and clean secondary tiles.
 */
@Composable
internal fun BentoLauncher(
    state: ScreenState,
    style: CarStyle,
    preview: Boolean = false,
    onApp: (String) -> Boolean = { false },
    onOpen: (CarView, Boolean) -> Unit = { _, _ -> }
) {
    val player by CarPlayer.state.collectAsState()
    val hasInfo = style.showClock || style.showLink || style.showCarHome ||
        style.showMusic || style.showAa || style.widgets.isNotEmpty()
    val infoCol: @Composable RowScope.() -> Unit = {
        BentoInfoColumn(
            state = state,
            style = style,
            player = player,
            preview = preview,
            modifier = Modifier.weight(0.41f).fillMaxHeight(),
            onOpen = onOpen
        )
    }
    val gridCol: @Composable RowScope.() -> Unit = {
        BentoTileGrid(
            keys = style.tiles,
            modifier = Modifier.weight(if (hasInfo) 0.59f else 1f).fillMaxHeight(),
            interactive = !preview,
            onApp = onApp,
            onOpen = onOpen
        )
    }
    Row(Modifier.fillMaxSize().padding(20.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        if (hasInfo && !style.infoRight) {
            infoCol()
            gridCol()
        } else {
            gridCol()
            if (hasInfo) infoCol()
        }
    }
}

/**
 * Persistent side navigation rail (Coolwalk/CarPlay style) flanking the active car view,
 * allowing single-tap switching without relying on the floating return pill inside FT views.
 */
@Composable
internal fun RailCarShell(
    style: CarStyle,
    state: ScreenState,
    view: CarView,
    preview: Boolean = false,
    onView: (CarView) -> Unit,
    onStartAa: () -> Unit,
    content: @Composable (PaddingValues) -> Unit
) {
    val railPad = PaddingValues(top = 18.dp, bottom = 18.dp, start = 18.dp, end = 18.dp)
    val rail: @Composable () -> Unit = {
        SideRail(
            style = style,
            state = state,
            view = view,
            preview = preview,
            onView = onView,
            onStartAa = onStartAa
        )
    }
    Row(
        Modifier.fillMaxSize().padding(14.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        if (!style.infoRight) {
            rail()
            Box(Modifier.weight(1f).fillMaxHeight()) { content(railPad) }
        } else {
            Box(Modifier.weight(1f).fillMaxHeight()) { content(railPad) }
            rail()
        }
    }
}

/**
 * SuperCast-first dashboard: embeds a live app/navigation pane beside a compact Bento column
 * and an icon-backed app dock with optional Eco resolution & power-saving status.
 */
@Composable
internal fun SuperCastDashboard(
    state: ScreenState,
    style: CarStyle,
    panes: List<CarPane>,
    apps: List<Pair<String, String>>,
    ready: Boolean,
    preview: Boolean = false,
    onPickApp: (String, String) -> Unit,
    onClosePane: (String) -> Unit,
    onExpandSuperCast: () -> Unit,
    onOpenView: (CarView, Boolean) -> Unit
) {
    val player by CarPlayer.state.collectAsState()
    val context = LocalContext.current
    val mapsPkg = remember { FTApp.instance.prefs.mapsPackage }
    val activePane = panes.firstOrNull()
    val paneArea: @Composable RowScope.() -> Unit = {
        Box(Modifier.weight(0.62f).fillMaxHeight()) {
            when {
                preview -> PreviewMapPane(
                    packageName = mapsPkg,
                    label = tileLabel(context, "app:$mapsPkg"),
                    eco = style.eco,
                    modifier = Modifier.fillMaxSize()
                )
                activePane != null -> SuperCastPaneView(
                    pane = activePane,
                    full = false,
                    resizing = false,
                    eco = style.eco,
                    modifier = Modifier.fillMaxSize(),
                    showControls = true,
                    onClose = { onClosePane(activePane.name) }
                )
                else -> EmptyDashboardPane(
                    ready = ready,
                    mapsPkg = mapsPkg,
                    apps = apps,
                    onOpenMaps = {
                        val label = apps.firstOrNull { it.first == mapsPkg }?.second ?: tileLabel(context, "app:$mapsPkg")
                        onPickApp(mapsPkg, label)
                    },
                    onOpenSuperCast = onExpandSuperCast
                )
            }
        }
    }
    val sideArea: @Composable RowScope.() -> Unit = {
        BentoInfoColumn(
            state = state,
            style = style,
            player = player,
            preview = preview,
            compact = true,
            modifier = Modifier.weight(0.38f).fillMaxHeight(),
            onOpen = onOpenView
        )
    }

    Column(
        Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (!style.infoRight) {
                paneArea()
                sideArea()
            } else {
                sideArea()
                paneArea()
            }
        }
        DashboardDock(
            style = style,
            apps = apps,
            activePackage = activePane?.packageName,
            preview = preview,
            onPickApp = onPickApp,
            onExpand = onExpandSuperCast,
            onDrawer = { onOpenView(CarView.DRAWER, false) },
            onStartAa = { if (!preview) CarControls.startAa() }
        )
    }
}

@Composable
private fun BentoInfoColumn(
    state: ScreenState,
    style: CarStyle,
    player: CarPlayer.State,
    preview: Boolean,
    modifier: Modifier,
    compact: Boolean = false,
    onOpen: (CarView, Boolean) -> Unit
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (style.showClock || CarStyle.WIDGET_WEATHER in style.widgets) {
            ClockWeatherCard(style, compact = compact)
        }
        val remainingWidgets = remember(style.widgets) {
            style.widgets.filterNot { it == CarStyle.WIDGET_WEATHER }
        }
        if (remainingWidgets.isNotEmpty() || style.showLink || style.showCarHome) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (style.showCarHome) {
                    CarHomeButton { if (!preview) CarControls.goToCarHome() }
                }
                if (style.showLink && !compact) {
                    LinkChip(state, preview)
                }
                if (remainingWidgets.isNotEmpty()) {
                    CarWidgets(
                        style = style.copy(widgets = remainingWidgets),
                        modifier = Modifier.weight(1f),
                        preview = preview,
                        compact = true
                    )
                }
            }
        }
        if (style.showMusic) {
            Box(Modifier.weight(1f, fill = true), contentAlignment = Alignment.BottomCenter) {
                TintedNowPlayingCard(
                    player = player,
                    onOpen = { if (!preview) onOpen(CarView.MUSIC, player.track != null && !player.track!!.video) },
                    interactive = !preview
                )
            }
        } else {
            Spacer(Modifier.weight(1f))
        }
        if (style.showAa) {
            Button(
                onClick = { if (!preview) CarControls.startAa() },
                modifier = Modifier.fillMaxWidth().height(if (compact) 54.dp else 64.dp),
                shape = RoundedCornerShape(22.dp),
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary)
            ) {
                Icon(CarIcons.AndroidAuto, contentDescription = null, modifier = Modifier.size(26.dp))
                Spacer(Modifier.width(10.dp))
                Text("Android Auto", style = MaterialTheme.typography.titleLarge, maxLines = 1)
            }
        }
    }
}

@Composable
private fun ClockWeatherCard(style: CarStyle, compact: Boolean) {
    val weather by CarInfoWeather()
    val glass = LocalCarGlass.current
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = LocalCarCard.current,
        contentColor = Color.White,
        border = carCardBorder(glass),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = if (compact) 12.dp else 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            MinuteClock(h24 = style.clock24, showDate = !compact, showEcoBadge = style.eco)
            if (CarStyle.WIDGET_WEATHER in style.widgets) {
                val reading = weather ?: app.ft.core.CarInfo.Weather(22.0, 0, 0L)
                val deg = if (style.fahrenheit) reading.celsius * 9.0 / 5.0 + 32.0 else reading.celsius
                val unit = if (style.fahrenheit) "F" else "C"
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(horizontalAlignment = Alignment.End) {
                        InkText("${kotlin.math.round(deg).toInt()}°$unit", MaterialTheme.typography.titleLarge.ownDirection())
                        Text(
                            stringResource(app.ft.core.CarInfo.label(reading.code)),
                            style = MaterialTheme.typography.labelMedium,
                            color = Color.White.copy(alpha = 0.68f),
                            maxLines = 1
                        )
                    }
                    Box(
                        Modifier.size(40.dp).clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.primaryContainer),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(weatherIconCompat(reading.code), contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(22.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun CarInfoWeather() = app.ft.core.CarInfo.weather.collectAsState()

private fun weatherIconCompat(code: Int): ImageVector = when (code) {
    0, 1 -> CarIcons.Sunny
    45, 48, 2, 3 -> CarIcons.Cloud
    71, 73, 75, 77, 85, 86 -> CarIcons.Snow
    else -> CarIcons.Rain
}

@Composable
private fun MinuteClock(h24: Boolean, showDate: Boolean, showEcoBadge: Boolean) {
    val res = LocalContext.current.resources
    val now by produceState(Calendar.getInstance()) {
        while (true) {
            value = Calendar.getInstance()
            val ms = System.currentTimeMillis()
            delay((60_000L - (ms % 60_000L)).coerceAtLeast(500L))
        }
    }
    val hour = now.get(Calendar.HOUR_OF_DAY)
    val minute = now.get(Calendar.MINUTE)
    val time = if (h24) String.format(Locale.US, "%02d:%02d", hour, minute)
    else String.format(Locale.US, "%d:%02d", if (hour % 12 == 0) 12 else hour % 12, minute)
    val half = if (h24) "" else res.getString(if (hour < 12) R.string.car_am else R.string.car_pm)
    val date = res.getString(
        R.string.car_date,
        res.getStringArray(R.array.car_days)[now.get(Calendar.DAY_OF_WEEK) - 1],
        now.get(Calendar.DAY_OF_MONTH).toString(),
        res.getStringArray(R.array.car_months)[now.get(Calendar.MONTH)]
    )
    Column {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(time, style = MaterialTheme.typography.headlineLarge, color = Color.White, fontWeight = FontWeight.SemiBold, modifier = Modifier.alignByBaseline())
            if (half.isNotEmpty()) {
                Text(half, style = MaterialTheme.typography.titleMedium, color = Color.White.copy(alpha = 0.7f), modifier = Modifier.alignByBaseline().padding(start = 6.dp))
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (showDate) {
                Text(date, style = MaterialTheme.typography.labelLarge, color = Color.White.copy(alpha = 0.7f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (showEcoBadge) {
                Text("Eco", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
            }
        }
    }
}

@Composable
private fun TintedNowPlayingCard(player: CarPlayer.State, onOpen: () -> Unit, interactive: Boolean) {
    val context = LocalContext.current
    val t = player.track
    val defaultAccent = MaterialTheme.colorScheme.primary
    val artTint by produceState(defaultAccent, t?.id) {
        value = if (t == null) defaultAccent else withContext(Dispatchers.IO) {
            sampleBitmapTint(MediaLibrary.thumbnail(context, MediaLibrary.artUri(t), 32)) ?: defaultAccent
        }
    }
    val base = LocalCarCard.current
    val glass = LocalCarGlass.current
    val tintBrush = remember(artTint, base, t != null) {
        if (t == null) Brush.linearGradient(listOf(base, base))
        else Brush.linearGradient(listOf(lerp(base, artTint, 0.34f), base))
    }
    Surface(
        onClick = onOpen,
        shape = RoundedCornerShape(24.dp),
        color = Color.Transparent,
        contentColor = Color.White,
        border = carCardBorder(glass),
        modifier = Modifier.fillMaxWidth()
    ) {
        Box(Modifier.fillMaxWidth().background(tintBrush)) {
            NowPlayingCardBody(player = player, onOpen = onOpen, interactive = interactive)
        }
    }
}

private fun sampleBitmapTint(bitmap: Bitmap?): Color? {
    if (bitmap == null || bitmap.width <= 0 || bitmap.height <= 0) return null
    var rSum = 0L
    var gSum = 0L
    var bSum = 0L
    var count = 0
    val stepX = (bitmap.width / 6).coerceAtLeast(1)
    val stepY = (bitmap.height / 6).coerceAtLeast(1)
    var y = 0
    while (y < bitmap.height) {
        var x = 0
        while (x < bitmap.width) {
            val p = bitmap.getPixel(x, y)
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            if (r + g + b in 45..700) {
                rSum += r
                gSum += g
                bSum += b
                count++
            }
            x += stepX
        }
        y += stepY
    }
    if (count == 0) return null
    return Color((rSum / count).toInt(), (gSum / count).toInt(), (bSum / count).toInt())
}

@Composable
private fun BentoTileGrid(
    keys: List<String>,
    modifier: Modifier,
    interactive: Boolean,
    onApp: (String) -> Boolean,
    onOpen: (CarView, Boolean) -> Unit
) {
    val context = LocalContext.current
    val specs = remember(keys, context) { keys.map { tileSpec(context, it) } }
    if (specs.isEmpty()) {
        Box(modifier)
        return
    }
    val featured = specs.first()
    val rest = specs.drop(1)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // Featured top row: primary tile spans wide alongside optional second tile.
        if (rest.size >= 3) {
            Row(Modifier.weight(1.08f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                BentoFeaturedTile(featured, Modifier.weight(2f).fillMaxHeight()) {
                    if (interactive) openTile(featured.key, onOpen, onApp)
                }
                val second = rest.first()
                BentoCompactTile(second, Modifier.weight(1f).fillMaxHeight()) {
                    if (interactive) openTile(second.key, onOpen, onApp)
                }
            }
            val bottomRows = rest.drop(1).chunked(3)
            bottomRows.forEach { row ->
                Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    val spare = 3 - row.size
                    row.forEachIndexed { i, spec ->
                        val w = if (spare > 0 && i == row.lastIndex) 1f + spare else 1f
                        BentoCompactTile(spec, Modifier.weight(w).fillMaxHeight()) {
                            if (interactive) openTile(spec.key, onOpen, onApp)
                        }
                    }
                }
            }
        } else {
            BentoFeaturedTile(featured, Modifier.weight(1.1f).fillMaxWidth()) {
                if (interactive) openTile(featured.key, onOpen, onApp)
            }
            if (rest.isNotEmpty()) {
                Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    rest.forEach { spec ->
                        BentoCompactTile(spec, Modifier.weight(1f).fillMaxHeight()) {
                            if (interactive) openTile(spec.key, onOpen, onApp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BentoFeaturedTile(spec: TileSpec, modifier: Modifier, onClick: () -> Unit) {
    val glass = LocalCarGlass.current
    val accent = MaterialTheme.colorScheme.primary
    val base = LocalCarCard.current
    val bg = remember(accent, base) {
        Brush.linearGradient(listOf(lerp(base, accent, 0.24f), base))
    }
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(26.dp),
        color = Color.Transparent,
        contentColor = Color.White,
        border = carCardBorder(glass)
    ) {
        Column(
            Modifier.fillMaxSize().background(bg).padding(18.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(54.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(if (spec.app != null) Color.Transparent else MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    if (spec.app != null) Image(spec.app, contentDescription = null, modifier = Modifier.fillMaxSize())
                    else Icon(spec.icon ?: CarIcons.Apps, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(30.dp))
                }
                Surface(shape = RoundedCornerShape(50), color = Color.White.copy(alpha = 0.12f), contentColor = Color.White) {
                    InkText("FT", MaterialTheme.typography.labelMedium, Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
                }
            }
            FitText(spec.label, style = MaterialTheme.typography.headlineSmall.ownDirection(), maxLines = 1, smallest = 16.sp)
        }
    }
}

@Composable
private fun BentoCompactTile(spec: TileSpec, modifier: Modifier, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(24.dp),
        color = LocalCarCard.current,
        contentColor = Color.White,
        border = carCardBorder(LocalCarGlass.current)
    ) {
        Column(Modifier.fillMaxSize().padding(14.dp), verticalArrangement = Arrangement.SpaceBetween) {
            Box(
                Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(if (spec.app != null) Color.Transparent else MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center
            ) {
                if (spec.app != null) Image(spec.app, contentDescription = null, modifier = Modifier.fillMaxSize())
                else Icon(spec.icon ?: CarIcons.Apps, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(24.dp))
            }
            FitText(spec.label, style = MaterialTheme.typography.titleMedium.ownDirection(), maxLines = 2, smallest = 13.sp)
        }
    }
}

@Composable
private fun SideRail(
    style: CarStyle,
    state: ScreenState,
    view: CarView,
    preview: Boolean,
    onView: (CarView) -> Unit,
    onStartAa: () -> Unit
) {
    val now by produceState(Calendar.getInstance()) {
        while (true) {
            value = Calendar.getInstance()
            val ms = System.currentTimeMillis()
            delay((60_000L - (ms % 60_000L)).coerceAtLeast(500L))
        }
    }
    val time = String.format(Locale.US, "%02d:%02d", now.get(Calendar.HOUR_OF_DAY), now.get(Calendar.MINUTE))
    val linked = state.phase == Phase.PROJECTING || preview
    val items = listOf(
        Triple(CarView.LAUNCHER, CarIcons.Home, R.string.nav_home),
        Triple(CarView.SUPERCAST, CarIcons.Map, R.string.tile_supercast),
        Triple(CarView.MUSIC, CarIcons.Music, R.string.tile_music),
        Triple(CarView.DRAWER, CarIcons.Apps, R.string.tile_apps)
    )
    Surface(
        shape = RoundedCornerShape(26.dp),
        color = LocalCarCard.current,
        contentColor = Color.White,
        border = carCardBorder(LocalCarGlass.current),
        modifier = Modifier.width(74.dp).fillMaxHeight()
    ) {
        Column(
            Modifier.fillMaxSize().padding(vertical = 12.dp, horizontal = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                InkText(time, MaterialTheme.typography.titleSmall.ownDirection())
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Box(Modifier.size(7.dp).clip(CircleShape).background(if (linked) Color(0xFF34D399) else Color.White.copy(alpha = 0.4f)))
                    Text(if (style.eco) "Eco" else "FT", style = MaterialTheme.typography.labelSmall, color = Color.White.copy(alpha = 0.65f))
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                items.forEach { (dest, icon, titleRes) ->
                    val selected = view == dest || (dest == CarView.DRAWER && (view == CarView.VIDEOS || view == CarView.BROWSER || view == CarView.YOUTUBE))
                    Surface(
                        onClick = { if (!preview) onView(dest) },
                        shape = RoundedCornerShape(16.dp),
                        color = if (selected) MaterialTheme.colorScheme.primary else Color.White.copy(alpha = 0.08f),
                        contentColor = if (selected) MaterialTheme.colorScheme.onPrimary else Color.White,
                        modifier = Modifier.size(width = 56.dp, height = 46.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(icon, contentDescription = stringResource(titleRes), modifier = Modifier.size(22.dp))
                        }
                    }
                }
            }
            Surface(
                onClick = { if (!preview) onStartAa() },
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.size(width = 56.dp, height = 46.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(CarIcons.AndroidAuto, contentDescription = "Android Auto", modifier = Modifier.size(22.dp))
                }
            }
        }
    }
}

@Composable
private fun DashboardDock(
    style: CarStyle,
    apps: List<Pair<String, String>>,
    activePackage: String?,
    preview: Boolean,
    onPickApp: (String, String) -> Unit,
    onExpand: () -> Unit,
    onDrawer: () -> Unit,
    onStartAa: () -> Unit
) {
    val shownApps = if (preview && apps.isEmpty()) {
        listOf(
            "ru.yandex.yandexmaps" to stringResource(R.string.tile_maps),
            "app.ft.music" to stringResource(R.string.tile_music),
            "app.ft.apps" to stringResource(R.string.tile_apps)
        )
    } else apps
    Row(Modifier.fillMaxWidth().height(54.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Surface(
            onClick = { if (!preview) onExpand() },
            shape = RoundedCornerShape(16.dp),
            color = LocalCarCard.current,
            contentColor = Color.White,
            border = carCardBorder(LocalCarGlass.current),
            modifier = Modifier.fillMaxHeight()
        ) {
            Row(Modifier.padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(CarIcons.Fullscreen, contentDescription = null, modifier = Modifier.size(18.dp))
                InkText(stringResource(R.string.tile_supercast), MaterialTheme.typography.labelLarge)
            }
        }
        Surface(
            onClick = { if (!preview) onDrawer() },
            shape = RoundedCornerShape(16.dp),
            color = LocalCarCard.current,
            contentColor = Color.White,
            border = carCardBorder(LocalCarGlass.current),
            modifier = Modifier.fillMaxHeight()
        ) {
            Box(Modifier.padding(horizontal = 14.dp), contentAlignment = Alignment.Center) {
                Icon(CarIcons.Apps, contentDescription = stringResource(R.string.tile_apps), modifier = Modifier.size(20.dp))
            }
        }
        LazyRow(Modifier.weight(1f).fillMaxHeight(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(shownApps, key = { it.first }) { (pkg, label) ->
                val running = pkg == activePackage
                Surface(
                    onClick = { if (!preview) onPickApp(pkg, label) },
                    shape = RoundedCornerShape(16.dp),
                    color = if (running) MaterialTheme.colorScheme.primary.copy(alpha = 0.25f) else LocalCarCard.current,
                    contentColor = Color.White,
                    border = carCardBorder(LocalCarGlass.current || running),
                    modifier = Modifier.fillMaxHeight()
                ) {
                    Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!preview) SuperCastAppIcon(pkg, 26.dp)
                        else Icon(CarIcons.Apps, contentDescription = null, modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                        Text(label, style = MaterialTheme.typography.labelLarge.ownDirection(), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        if (!style.showAa) {
            Surface(
                onClick = onStartAa,
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.fillMaxHeight()
            ) {
                Box(Modifier.padding(horizontal = 14.dp), contentAlignment = Alignment.Center) {
                    Icon(CarIcons.AndroidAuto, contentDescription = "Android Auto", modifier = Modifier.size(22.dp))
                }
            }
        }
    }
}

@Composable
private fun PreviewMapPane(packageName: String, label: String, eco: Boolean, modifier: Modifier) {
    val accent = MaterialTheme.colorScheme.primary
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = Color(0xFF102230),
        contentColor = Color.White,
        border = carCardBorder(LocalCarGlass.current),
        modifier = modifier
    ) {
        Column(Modifier.fillMaxSize().padding(18.dp), verticalArrangement = Arrangement.SpaceBetween) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Surface(shape = RoundedCornerShape(50), color = Color.Black.copy(alpha = 0.45f), contentColor = Color.White) {
                    Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SuperCastAppIcon(packageName, 20.dp)
                        InkText("SuperCast · $label", MaterialTheme.typography.labelLarge)
                    }
                }
                if (eco) {
                    Surface(shape = RoundedCornerShape(50), color = accent.copy(alpha = 0.22f), contentColor = accent) {
                        InkText("Eco 75%", MaterialTheme.typography.labelMedium, Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.size(44.dp).clip(RoundedCornerShape(14.dp)).background(accent.copy(alpha = 0.2f)), contentAlignment = Alignment.Center) {
                    Icon(CarIcons.Map, contentDescription = null, tint = accent, modifier = Modifier.size(24.dp))
                }
                Column {
                    Text(label, style = MaterialTheme.typography.titleLarge, maxLines = 1)
                    Text(stringResource(R.string.car_layout_supercast_about), style = MaterialTheme.typography.bodyMedium, color = Color.White.copy(alpha = 0.7f), maxLines = 2)
                }
            }
        }
    }
}

@Composable
private fun EmptyDashboardPane(
    ready: Boolean,
    mapsPkg: String,
    apps: List<Pair<String, String>>,
    onOpenMaps: () -> Unit,
    onOpenSuperCast: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = LocalCarCard.current,
        contentColor = Color.White,
        border = carCardBorder(LocalCarGlass.current),
        modifier = Modifier.fillMaxSize()
    ) {
        Column(
            Modifier.fillMaxSize().padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(CarIcons.Map, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(44.dp))
            Spacer(Modifier.height(12.dp))
            Text(
                stringResource(if (ready) R.string.supercast_pick else R.string.supercast_not_set_up),
                style = MaterialTheme.typography.titleMedium,
                color = Color.White.copy(alpha = 0.8f)
            )
            Spacer(Modifier.height(14.dp))
            if (ready && (mapsPkg.isNotBlank() || apps.isNotEmpty())) {
                Button(onClick = onOpenMaps) {
                    Text(stringResource(R.string.tile_maps))
                }
            } else {
                Button(onClick = onOpenSuperCast) {
                    Text(stringResource(R.string.tile_supercast))
                }
            }
        }
    }
}
