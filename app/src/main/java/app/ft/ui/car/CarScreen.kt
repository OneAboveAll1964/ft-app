package app.ft.ui.car

import androidx.compose.ui.unit.sp
import app.ft.ui.components.FitText
import app.ft.ui.theme.ownDirection
import app.ft.ui.components.InkText
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import android.content.Context
import android.content.Intent
import android.view.SurfaceView
import android.view.SurfaceHolder
import app.ft.aa.AaVideoView
import app.ft.aa.AaDisplayConfig
import app.ft.aa.AaVideoLayout
import android.graphics.Rect
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.graphics.drawable.toBitmap
import app.ft.FTApp
import app.ft.FTTouchService
import app.ft.aa.AaHeadUnitService
import app.ft.aa.AaSession
import app.ft.aa.AaState
import app.ft.aa.AaVideoSink
import app.ft.projection.CarControls
import app.ft.projection.CarControls.Phase
import app.ft.projection.CarControls.ScreenState
import app.ft.aa.AaTouchViewport
import app.ft.aa.AaViewport
import app.ft.core.DiagLog
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import app.ft.supercast.SuperCast
import app.ft.core.CarInfo
import app.ft.core.Links
import app.ft.media.CarPlayer
import app.ft.media.MediaLibrary
import app.ft.projection.CarTouchZones
import app.ft.projection.TouchProbe
import app.ft.projection.CarTouchCalibration
import app.ft.projection.MirrorSink
import app.ft.ui.theme.CarTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.AbsoluteAlignment
import app.ft.R
import app.ft.ui.theme.Localized
import app.ft.ui.theme.LeftToRight
import java.util.Calendar

/** Top-level destination views inside the car projection UI. */
enum class CarView { LAUNCHER, DRAWER, BROWSER, YOUTUBE, MUSIC, VIDEOS, SUPERCAST }

/**
 * Registers this composable's window-space bounds (expanded by [slopPx]) in [CarTouchZones]
 * so car touch routing can distinguish FT overlay controls from embedded projection surfaces.
 */
fun Modifier.touchZone(key: String, slopPx: Int = 8): Modifier = composed {
    DisposableEffect(key) { onDispose { CarTouchZones.remove(key) } }
    onGloballyPositioned { c ->
        val b = c.boundsInWindow()
        CarTouchZones.put(key, Rect(b.left.toInt() - slopPx, b.top.toInt() - slopPx, b.right.toInt() + slopPx, b.bottom.toInt() + slopPx))
    }
}

val CAR_EDGE = 14.dp
val CAR_ROW = 44.dp

val PILL_SPACE = 94.dp

private fun sidePadding(corner: Int): PaddingValues =
    PaddingValues(start = 28.dp, end = 28.dp, top = CAR_EDGE, bottom = 20.dp)

/**
 * Root composable for the external car display. Normalizes font scaling to 1.0x, applies
 * localization and [CarTheme], and routes between Android Auto-only mode and the full [CarRoot].
 */
@Composable
fun CarScreen() {
    val style by CarStyles.current.collectAsState()
    val state by CarControls.state.collectAsState()
    val aa by AaHeadUnitService.state.collectAsState()
    val showAa = state.aaOverlay && !state.waitingForShare
    // Lock fontScale to 1f so phone accessibility font-size settings don't break car layouts.
    CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1f)) {
        Localized {
            CarTheme(style.accentColor) {
                CompositionLocalProvider(LocalContentColor provides Color.White) {
                    Box(Modifier.fillMaxSize()) {
                        if (showAa) LeftToRight { AaOverlay(aa) }
                        if (style.aaOnly) {
                            CarPhoneScreen(aa.connected, panesVisible = false)
                            if (!showAa) AaOnlyCarScreen(state, aa)
                        } else {
                            CarRoot(style, state, aa, showAa)
                        }
                        if (!state.aaOverlay && !state.mirroring) TouchCalibrationOverlay()
                        TouchProbeOverlay(state)
                    }
                }
            }
        }
    }
}

/** Minimal car display shown when `style.aaOnly` is active and Android Auto is not overlaying. */
@Composable
private fun AaOnlyCarScreen(state: ScreenState, aa: AaState) {
    when {
        state.waitingForShare && state.shareForSound -> ShareWait("", forSound = true)
        else -> Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.home_aa_only), style = MaterialTheme.typography.titleLarge)
                LinkChip(state)
                if (state.phase == Phase.PROJECTING) {
                    Text(
                        if (aa.listening && !aa.connected) stringResource(R.string.car_aa_waiting, aa.port)
                        else stringResource(R.string.car_aa_not_showing),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Button(onClick = { CarControls.startAa() }) { Text(stringResource(R.string.home_aa_start)) }
                }
            }
        }
    }
}

/**
 * Main interactive car UI shell hosting the launcher, media/browser views, SuperCast panes,
 * mirror/AA overlays, return-home pill, touch calibration, and the [AlicePanel] overlay.
 */
@Composable
private fun CarRoot(style: CarStyle, state: ScreenState, aa: AaState, showAa: Boolean) {
    val assistant by app.ft.core.CarAssistantPanel.state.collectAsState()
    var view by remember { mutableStateOf(CarView.LAUNCHER) }
    var nowPlaying by remember { mutableStateOf(false) }
    var wasAaVisible by remember { mutableStateOf(state.aaOverlay) }
    // Reset sub-views back to Launcher whenever the Android Auto overlay closes.
    LaunchedEffect(state.aaOverlay) {
        if (wasAaVisible && !state.aaOverlay) {
            view = CarView.LAUNCHER
            nowPlaying = false
        }
        wasAaVisible = state.aaOverlay
    }
    var panes by remember { mutableStateOf<List<CarPane>>(emptyList()) }
    var dockApps by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var autoDashOpened by remember(style.layout) { mutableStateOf(false) }
    var castFull by remember { mutableStateOf(false) }
    var dockHidden by remember { mutableStateOf(FTApp.instance.prefs.supercastDockHidden) }
    var split by remember { mutableStateOf(settleSplit(FTApp.instance.prefs.supercastSplit)) }
    val castFullNow = castFull && view == CarView.SUPERCAST && panes.isNotEmpty() && !state.aaOverlay && !state.mirroring && !state.waitingForShare
    val drawerGrid = rememberLazyGridState()
    val browser = remember { WebPage("https://duckduckgo.com") }
    val youtube = remember { WebPage("https://m.youtube.com", "https://m.youtube.com/results?search_query=%s") }
    DisposableEffect(Unit) {
        onDispose {
            browser.destroy()
            youtube.destroy()
            // Close open SuperCast panes if the user switched into AA-only mode.
            if (FTApp.instance.prefs.aaOnly && panes.isNotEmpty()) {
                val names = panes.map { it.name }
                SuperCast.later { names.forEach(SuperCast::closePane) }
            }
        }
    }
    val pad = sidePadding(style.corner)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    DisposableEffect(style.widgets) {
        CarInfo.start(context, scope, style.widgets)
        onDispose { CarInfo.stop(context) }
    }
    val superCastReady by SuperCast.ready.collectAsState()
    val panesLive = (view == CarView.SUPERCAST || (view == CarView.LAUNCHER && style.layout == CarLayout.SUPERCAST)) &&
        panes.isNotEmpty() && !state.aaOverlay && !state.mirroring && !state.waitingForShare
    val carProjecting = state.phase == Phase.PROJECTING && !state.aaOverlay && !state.mirroring && !state.waitingForShare
    CarPhoneScreen(aa.connected, panesLive, carProjecting = carProjecting)
    // Lazy-load the SuperCast dock app list on first entry once the helper is ready.
    LaunchedEffect(superCastReady, view, style.layout) {
        val wantsDock = view == CarView.SUPERCAST || style.layout == CarLayout.SUPERCAST
        if (superCastReady && wantsDock && dockApps.isEmpty()) {
            val all = withContext(Dispatchers.IO) { SuperCast.apps() }
            val wanted = FTApp.instance.prefs.supercastApps.split(',').filter { it.isNotBlank() }.toSet()
            dockApps = if (wanted.isEmpty()) all else all.filter { it.first in wanted }.ifEmpty { all }
            DiagLog.i("SuperCast", "Loaded SuperCast car dock app list from helper | totalApps=${all.size} shownApps=${dockApps.size} filtered=${wanted.isNotEmpty()}")
        }
    }
    LaunchedEffect(superCastReady, style.layout, view, dockApps.size) {
        if (style.layout == CarLayout.SUPERCAST && view == CarView.LAUNCHER && superCastReady && panes.isEmpty() && !autoDashOpened) {
            autoDashOpened = true
            val mapsPkg = FTApp.instance.prefs.mapsPackage
            val chosen = dockApps.firstOrNull { it.first == mapsPkg }
                ?: if (mapsPkg.isNotBlank()) mapsPkg to tileLabel(context, "app:$mapsPkg") else dockApps.firstOrNull()
            if (chosen != null) {
                panes = listOf(CarPane("pane-0", chosen.first, chosen.second))
            }
        }
    }
    LaunchedEffect(view, panes.isEmpty()) {
        if (view != CarView.SUPERCAST || panes.isEmpty()) castFull = false
    }
    LaunchedEffect(castFullNow) {
        if (view == CarView.SUPERCAST && panes.isNotEmpty()) {
            DiagLog.i(
                "SuperCast",
                if (castFullNow) "Switched SuperCast panes to fullscreen mode | fullscreen=true panes=${panes.size}"
                else "Exited SuperCast fullscreen mode back to framed panes | fullscreen=false panes=${panes.size}"
            )
        }
    }
    LaunchedEffect(view) {
        val viewLabel = when (view) {
            CarView.LAUNCHER -> "home launcher"
            CarView.DRAWER -> "app drawer"
            CarView.BROWSER -> "web browser"
            CarView.YOUTUBE -> "YouTube browser"
            CarView.MUSIC -> "music player"
            CarView.VIDEOS -> "video player"
            CarView.SUPERCAST -> "SuperCast app panes"
        }
        DiagLog.i("Car", "Switched car display view to $viewLabel | view=${view.name}")
        if (view == CarView.YOUTUBE || view == CarView.BROWSER || view == CarView.VIDEOS || view == CarView.SUPERCAST) {
            CarControls.soundSoon()
        }
    }
    LaunchedEffect(nowPlaying) {
        if (view == CarView.MUSIC) {
            DiagLog.i(
                "Car",
                if (nowPlaying) "Opened car music now-playing view | view=MUSIC nowPlaying=true"
                else "Switched to car music track list | view=MUSIC nowPlaying=false"
            )
        }
    }
    LaunchedEffect(Unit) {
        CarControls.openView.collect { key ->
            when (key) {
                "music" -> { view = CarView.MUSIC; nowPlaying = false }
                "videos" -> view = CarView.VIDEOS
                "youtube" -> view = CarView.YOUTUBE
                "browser" -> view = CarView.BROWSER
                "apps" -> view = CarView.DRAWER
                "supercast" -> view = CarView.SUPERCAST
            }
        }
    }
    // Route hardware/head-unit Home (key 3) and Back (key 4) events through the active overlay stack.
    LaunchedEffect(Unit) {
        CarControls.screenKeys.collect { key ->
            val panel = app.ft.core.CarAssistantPanel.state.value
            when {
                panel != null && (key == 3 || key == 4) -> app.ft.core.CarAssistantPanel.dismiss(panel)
                key == 3 -> { view = CarView.LAUNCHER; nowPlaying = false }
                castFull && view == CarView.SUPERCAST -> castFull = false
                view == CarView.MUSIC && nowPlaying -> nowPlaying = false
                view == CarView.BROWSER && browser.back() -> Unit
                view == CarView.YOUTUBE && youtube.back() -> Unit
                else -> view = CarView.LAUNCHER
            }
        }
    }
    CompositionLocalProvider(
        LocalCarCard provides style.cardColor,
        LocalCarGlass provides style.glass,
        LocalPillRow provides pillRowInset(style.corner, PILL_SPACE - 28.dp)
    ) {
        val openAppInPane: (String, String) -> Unit = { packageName, label ->
            val taken = panes.map { it.name }.toSet()
            val slot = listOf("pane-0", "pane-1").firstOrNull { it !in taken }
            panes = when {
                panes.any { it.packageName == packageName } -> panes
                style.layout == CarLayout.SUPERCAST && view == CarView.LAUNCHER -> listOf(CarPane("pane-0", packageName, label))
                slot != null -> panes + CarPane(slot, packageName, label)
                else -> listOf(panes.first(), CarPane(panes.last().name, packageName, label))
            }
        }
        val openLauncherApp: (String) -> Boolean = { packageName ->
            val label = dockApps.firstOrNull { it.first == packageName }?.second ?: packageName
            panes = listOf(CarPane("pane-0", packageName, label))
            view = CarView.SUPERCAST
            true
        }
        val onOpenDestination: (CarView, Boolean) -> Unit = { v, playing ->
            nowPlaying = playing
            view = v
        }
        val activeContent: @Composable (PaddingValues) -> Unit = { contentPad ->
            when (view) {
                CarView.DRAWER -> AppDrawer(drawerGrid, contentPad, onApp = { pkg ->
                    if (FTApp.instance.prefs.supercastOn && SuperCast.ready.value) openLauncherApp(pkg) else false
                }) { view = CarView.LAUNCHER }
                CarView.BROWSER -> CarBrowser(browser) { view = CarView.LAUNCHER }
                CarView.YOUTUBE -> CarBrowser(youtube) { view = CarView.LAUNCHER }
                CarView.MUSIC -> CarMusic(contentPad, nowPlaying) { nowPlaying = it }
                CarView.VIDEOS -> CarVideos(contentPad)
                CarView.SUPERCAST -> SuperCastScreen(
                    panes = panes,
                    apps = dockApps,
                    pad = contentPad,
                    ready = superCastReady,
                    full = castFullNow,
                    dockHidden = dockHidden,
                    corner = style.corner,
                    eco = style.eco,
                    split = { split },
                    onSplit = { value ->
                        if (value != split) {
                            split = value
                            FTApp.instance.prefs.supercastSplit = value
                            val leftPct = (value * 100).roundToInt()
                            DiagLog.i("SuperCast", "Resized SuperCast split panes ($leftPct% left, ${100 - leftPct}% right) | leftPercent=$leftPct split=$value")
                        }
                    },
                    onPick = { index ->
                        val chosen = dockApps.getOrNull(index) ?: return@SuperCastScreen
                        openAppInPane(chosen.first, chosen.second)
                    },
                    onClose = { name ->
                        SuperCast.later { SuperCast.closePane(name) }
                        panes = panes.filterNot { it.name == name }
                    },
                    onSwap = {
                        if (panes.size == 2) {
                            panes = listOf(panes[1], panes[0])
                            // Invert the split ratio so each app keeps its physical pixel width after swapping.
                            split = 1f - split
                            FTApp.instance.prefs.supercastSplit = split
                            val leftPct = (split * 100).roundToInt()
                            DiagLog.i("SuperCast", "Swapped left and right SuperCast panes while preserving pane widths | leftPercent=$leftPct split=$split")
                        }
                    },
                    onFull = { castFull = it },
                    onDock = { hidden ->
                        dockHidden = hidden
                        FTApp.instance.prefs.supercastDockHidden = hidden
                        DiagLog.i("SuperCast", if (hidden) "Collapsed SuperCast bottom app dock | dockHidden=true" else "Expanded SuperCast bottom app dock | dockHidden=false")
                    }
                )
                CarView.LAUNCHER -> when (style.layout) {
                    CarLayout.BENTO, CarLayout.RAIL -> BentoLauncher(
                        state = state,
                        style = style,
                        onApp = openLauncherApp,
                        onOpen = onOpenDestination
                    )
                    CarLayout.SUPERCAST -> SuperCastDashboard(
                        state = state,
                        style = style,
                        panes = panes,
                        apps = dockApps,
                        ready = superCastReady,
                        onPickApp = openAppInPane,
                        onClosePane = { name ->
                            SuperCast.later { SuperCast.closePane(name) }
                            panes = panes.filterNot { it.name == name }
                        },
                        onExpandSuperCast = { view = CarView.SUPERCAST },
                        onOpenView = onOpenDestination
                    )
                    CarLayout.CLASSIC -> Launcher(state, style, onApp = openLauncherApp, onOpen = onOpenDestination)
                }
            }
        }
        Box(Modifier.fillMaxSize()) {
            if (!showAa) CarBackground(style)
            when {
                state.waitingForShare -> ShareWait(state.mirrorPackage, state.shareForSound)
                showAa -> Unit
                state.mirroring -> LeftToRight { MirrorOverlay(style.corner) }
                style.layout == CarLayout.RAIL && !castFullNow -> RailCarShell(
                    style = style,
                    state = state,
                    view = view,
                    onView = { dest ->
                        if (dest == CarView.MUSIC) nowPlaying = false
                        view = dest
                    },
                    onStartAa = { CarControls.startAa() },
                    content = activeContent
                )
                else -> activeContent(pad)
            }
            AnimatedVisibility(
                visible = state.notice != 0,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 16.dp, start = 120.dp, end = 120.dp)
            ) {
                Surface(shape = RoundedCornerShape(50), color = Color.Black.copy(alpha = 0.82f), contentColor = Color.White) {
                    if (state.notice != 0) Text(stringResource(state.notice), style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp))
                }
            }
            val showPill = (state.aaOverlay || state.mirroring || (view != CarView.LAUNCHER && style.layout != CarLayout.RAIL)) &&
                !castFullNow && (!state.aaOverlay || style.aaShowReturnButton)
            if (showPill) {
                // FT163 field log: top-corner taps were intercepted by FT's return pill
                // rather than reaching small close buttons inside Android Auto.
                val returnHome = {
                    view = CarView.LAUNCHER
                    nowPlaying = false
                    CarControls.goHome()
                }
                val position = CarOverlayPlacement.corner(style.corner, aa = state.aaOverlay)
                if (position == CarOverlayPlacement.ABOVE_MICROPHONE) {
                    AaMicReturnButton(aa, returnHome)
                } else {
                    CornerPill(position, onClick = returnHome)
                }
            }
            // Key by request.id so reopening the panel creates a fresh AlicePanel lifecycle.
            assistant?.let { request -> key(request.id) { LeftToRight { AlicePanel(request) } } }
        }
    }
}

@Composable
private fun TouchProbeOverlay(screen: ScreenState) {
    val sample by TouchProbe.state.collectAsState()
    val s = sample ?: return
    val calibration by CarTouchCalibration.state.collectAsState()
    DisposableEffect(Unit) { onDispose { TouchProbe.stop() } }
    LaunchedEffect(screen.aaOverlay, screen.mirroring, screen.waitingForShare, calibration.step) {
        if (!screen.aaOverlay && !screen.mirroring && !screen.waitingForShare && calibration.step == 0)
            kotlinx.coroutines.delay(30_000)
        TouchProbe.stop()
    }
    Box(Modifier.fillMaxSize().background(Color(0xFF0B1220))) {
        Column(Modifier.align(Alignment.TopCenter).padding(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Text(stringResource(R.string.touch_probe_hint), textAlign = TextAlign.Center)
            val count = if (s.touch == null) 0 else if (s.distance == null) 1 else 2
            Text(stringResource(R.string.touch_probe_count, count, s.distance?.toString() ?: "—"),
                style = MaterialTheme.typography.titleLarge)
        }
        Text(when {
            s.pairs > 0 -> stringResource(R.string.touch_probe_span, s.spread)
            s.sawSecond -> stringResource(R.string.touch_probe_missing)
            else -> stringResource(R.string.touch_probe_wait)
        }, Modifier.align(Alignment.BottomCenter).padding(12.dp), textAlign = TextAlign.Center)
        Canvas(Modifier.fillMaxSize()) {
            val t = s.touch ?: return@Canvas
            fun position(x: Int, y: Int) = Offset(size.width * x / s.width, size.height * y / s.height)
            val first = position(t.x, t.y)
            if (s.distance != null) {
                val second = position(t.x2, t.y2)
                drawLine(Color.White, first, second, 2.dp.toPx())
                drawCircle(Color(0xFF53E5BB), 18.dp.toPx(), second)
            }
            drawCircle(Color(0xFF429CFF), 18.dp.toPx(), first)
        }
    }
}

/** 4-corner touch calibration targets shown when [CarTouchCalibration] is active. */
@Composable
private fun TouchCalibrationOverlay() {
    val calibration by CarTouchCalibration.state.collectAsState()
    val step = calibration.step
    if (step !in 1..4) return
    Box(Modifier.fillMaxSize().background(Color(0xFF0B1220))) {
        val targetX = if (step == 1 || step == 3) .15f else .85f
        val targetY = if (step <= 2) .15f else .85f
        Canvas(Modifier.fillMaxSize()) {
            val center = Offset(size.width * targetX, size.height * targetY)
            drawCircle(
                color = Color(0xFF53E5BB),
                radius = 22.dp.toPx(),
                center = center
            )
            drawCircle(color = Color(0xFF0B1220), radius = 4.dp.toPx(), center = center)
        }
        Column(
            Modifier.align(Alignment.Center).padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (calibration.retry && step == 1) {
                Text(stringResource(R.string.touch_cal_retry), color = Color.White, textAlign = TextAlign.Center)
            }
            Text(
                stringResource(R.string.touch_cal_car_step, step),
                color = Color.White,
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center
            )
            Text(
                stringResource(R.string.touch_cal_car_cancel),
                color = Color.White.copy(alpha = 0.75f),
                textAlign = TextAlign.Center
            )
        }
    }
}

/** Full-screen prompt shown while waiting for the user to approve screen/audio capture on the phone. */
@Composable
private fun ShareWait(pkg: String, forSound: Boolean) {
    val context = LocalContext.current
    val label = remember(pkg) {
        runCatching {
            val pm = context.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault("")
    }
    Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(18.dp)) {
            LoadingIndicator()
            Text(
                stringResource(if (forSound) R.string.car_allow_sound else R.string.car_allow_share),
                style = MaterialTheme.typography.headlineSmall,
                color = Color.White
            )
            Text(
                when {
                    forSound -> stringResource(R.string.car_sound_soon)
                    label.isNotBlank() -> stringResource(R.string.car_app_soon, label)
                    else -> stringResource(R.string.car_any_app_soon)
                },
                style = MaterialTheme.typography.bodyLarge,
                color = Color.White.copy(alpha = 0.7f)
            )
            Button(onClick = { CarControls.cancelShareWait() }) { Text(stringResource(if (forSound) R.string.action_not_now else R.string.action_cancel)) }
        }
    }
}

/** Floating circular "FT" pill that returns from overlays or sub-views back to [Launcher]. */
@Composable
private fun ReturnButton(
    modifier: Modifier = Modifier,
    size: androidx.compose.ui.unit.Dp = 48.dp,
    registerTouchZone: Boolean = true,
    onClick: () -> Unit
) {
    val label = stringResource(R.string.aa_return_to_ft)
    // The AA picture can be smaller than 48 local dp. Do not expand its touch target
    // into adjacent AA controls; the registered car touch zone is the exact button.
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
        Surface(
            onClick = onClick,
            shape = CircleShape,
            color = Color.Transparent,
            contentColor = Color(0xFFF1F3F4),
            modifier = modifier.size(size)
                .then(if (registerTouchZone) Modifier.touchZone("return-button", slopPx = 0) else Modifier)
                .semantics {
                contentDescription = label
                role = Role.Button
            }
        ) {
            Box(
                Modifier.fillMaxSize().padding(size / 24).background(Color(0xFF25272A), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Text("FT", fontSize = (size.value / 3).sp, fontWeight = FontWeight.Medium, modifier = Modifier.clearAndSetSemantics {})
            }
        }
    }
}

@Composable
private fun CornerPill(corner: Int, registerTouchZone: Boolean = true, onClick: () -> Unit) {
    val align = when (corner) {
        1 -> AbsoluteAlignment.TopRight
        2 -> AbsoluteAlignment.BottomLeft
        3 -> AbsoluteAlignment.BottomRight
        else -> AbsoluteAlignment.TopLeft
    }
    Box(Modifier.fillMaxSize().padding(CAR_EDGE), contentAlignment = align) {
        ReturnButton(registerTouchZone = registerTouchZone, onClick = onClick)
    }
}

/** Places the return button directly above Android Auto's microphone icon using AA display geometry. */
@Composable
private fun AaMicReturnButton(aa: app.ft.aa.AaState, onClick: () -> Unit) {
    val display = aa.display
    if (display == null) {
        CornerPill(2, onClick = onClick)
        return
    }
    val layout = aaVideoLayout(display)
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = AbsoluteAlignment.TopLeft) {
        val bounds = CarOverlayPlacement.aboveMicrophone(
            constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat(), layout, display
        ) ?: return@BoxWithConstraints
        ReturnButton(
            modifier = Modifier.absoluteOffset { IntOffset(bounds.left.roundToInt(), bounds.top.roundToInt()) },
            size = with(density) { bounds.size.toDp() },
            onClick = onClick
        )
    }
}

/** Main car home screen pairing the configurable info/media column with the [TileGrid]. */
@Composable
private fun Launcher(state: ScreenState, style: CarStyle, preview: Boolean = false, onApp: (String) -> Boolean = { false }, onOpen: (CarView, Boolean) -> Unit = { _, _ -> }) {
    val player by CarPlayer.state.collectAsState()
    val context = LocalContext.current
    val hasInfo = style.showClock || style.showLink || style.showCarHome || style.showMusic || style.showAa || style.widgets.isNotEmpty()
    val info: @Composable ColumnScope.() -> Unit = {
        // The player and the Android Auto button keep their size and gap; extra widgets scroll instead of pushing them.
        Column(
            Modifier.weight(1f).fillMaxWidth().clipToBounds().verticalScroll(androidx.compose.foundation.rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (style.showClock) Clock(style.clock24)
            if (style.showLink) LinkChip(state, preview)
            if (style.showCarHome) CarHomeButton { if (!preview) CarControls.goToCarHome() }
            CarWidgets(style, preview = preview)
        }
        if (style.showMusic) {
            NowPlayingCard(player, onOpen = { if (!preview) onOpen(CarView.MUSIC, player.track != null && !player.track!!.video) }, interactive = !preview)
        }
        if (style.showAa) {
            Button(
                onClick = { if (!preview) CarControls.startAa() },
                modifier = Modifier.fillMaxWidth().height(84.dp),
                shapes = ButtonDefaults.shapes(),
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary)
            ) {
                Icon(CarIcons.AndroidAuto, contentDescription = null, modifier = Modifier.size(34.dp))
                Spacer(Modifier.width(12.dp))
                Text("Android Auto", style = MaterialTheme.typography.headlineSmall, maxLines = 1)
            }
        }
    }
    Box(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxSize().padding(24.dp), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            if (hasInfo && !style.infoRight) {
                Column(Modifier.weight(0.42f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(12.dp), content = info)
            }
            TileGrid(style.tiles, Modifier.weight(if (hasInfo) 0.58f else 1f).fillMaxHeight(), interactive = !preview, columns = style.columns, onApp = onApp, onOpen = onOpen)
            if (hasInfo && style.infoRight) {
                Column(Modifier.weight(0.42f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(12.dp), content = info)
            }
        }
        Text(
            "OneAboveAll",
            style = MaterialTheme.typography.labelMedium,
            color = Color.White.copy(alpha = 0.3f),
            modifier = Modifier
                .align(AbsoluteAlignment.BottomRight)
                .padding(PaddingValues.Absolute(right = 20.dp, bottom = 2.dp))
                .clip(RoundedCornerShape(8.dp))
                .clickable(enabled = !preview) { Links.openOnPhone(context, Links.GITHUB) }
                .padding(horizontal = 6.dp, vertical = 3.dp)
        )
    }
}

@Composable
internal fun Clock(h24: Boolean) {
    val res = LocalContext.current.resources
    var now by remember { mutableStateOf(Calendar.getInstance()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = Calendar.getInstance()
            val ms = System.currentTimeMillis()
            delay((60_000L - (ms % 60_000L)).coerceAtLeast(500L))
        }
    }
    val hour = now.get(Calendar.HOUR_OF_DAY)
    val minute = now.get(Calendar.MINUTE)
    val time = if (h24) String.format(Locale.US, "%02d:%02d", hour, minute) else String.format(Locale.US, "%d:%02d", if (hour % 12 == 0) 12 else hour % 12, minute)
    val half = if (h24) "" else res.getString(if (hour < 12) R.string.car_am else R.string.car_pm)
    val date = res.getString(
        R.string.car_date,
        res.getStringArray(R.array.car_days)[now.get(Calendar.DAY_OF_WEEK) - 1],
        now.get(Calendar.DAY_OF_MONTH).toString(),
        res.getStringArray(R.array.car_months)[now.get(Calendar.MONTH)]
    )
    Column {
        Row {
            Text(time, style = MaterialTheme.typography.displayLarge, color = Color.White, fontWeight = FontWeight.Medium, modifier = Modifier.alignByBaseline())
            if (half.isNotEmpty()) {
                Text(half, style = MaterialTheme.typography.titleLarge, color = Color.White.copy(alpha = 0.7f), modifier = Modifier.alignByBaseline().padding(start = 8.dp))
            }
        }
        Text(date, style = MaterialTheme.typography.titleMedium, color = Color.White.copy(alpha = 0.75f))
    }
}

@Composable
internal fun CarHomeButton(onClick: () -> Unit) {
    Surface(onClick = onClick, shape = RoundedCornerShape(50), color = Color.White.copy(alpha = 0.12f), contentColor = Color.White) {
        Row(Modifier.padding(start = 12.dp, end = 18.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(CarIcons.Back, contentDescription = null, modifier = Modifier.size(22.dp))
            Text(stringResource(R.string.settings_car_screen_title), style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(start = 8.dp))
        }
    }
}

@Composable
internal fun LinkChip(state: ScreenState, preview: Boolean = false) {
    val s = state
    val label = when {
        s.phase == Phase.PROJECTING -> stringResource(R.string.link_projecting, s.via, s.width, s.height, s.fps)
        preview -> stringResource(R.string.link_projecting, "WiFi", 1920, 720, 30)
        s.phase == Phase.NEGOTIATED -> stringResource(R.string.link_getting_ready, s.via)
        s.phase == Phase.LINKED -> stringResource(R.string.link_connected, s.via)
        else -> stringResource(R.string.link_not_connected)
    }
    Surface(shape = RoundedCornerShape(50), color = Color.White.copy(alpha = 0.12f), contentColor = Color.White) {
        InkText(label, MaterialTheme.typography.labelLarge, Modifier.padding(horizontal = 14.dp, vertical = 6.dp))
    }
}

@Composable
private fun NowPlayingCard(player: CarPlayer.State, onOpen: () -> Unit, interactive: Boolean = true) {
    Surface(
        onClick = onOpen,
        shape = RoundedCornerShape(26.dp),
        color = LocalCarCard.current,
        contentColor = Color.White,
        border = carCardBorder(LocalCarGlass.current),
        modifier = Modifier.fillMaxWidth()
    ) {
        NowPlayingCardBody(player, onOpen, interactive)
    }
}

@Composable
internal fun NowPlayingCardBody(player: CarPlayer.State, onOpen: () -> Unit, interactive: Boolean = true) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val t = player.track
    Column {
            Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                if (t != null) {
                    Artwork(MediaLibrary.artUri(t), t.uri, 72.dp, 16.dp, if (t.video) CarIcons.Movie else CarIcons.Music)
                } else {
                    Box(
                        Modifier.size(72.dp).clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.primaryContainer),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(CarIcons.Music, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(34.dp))
                    }
                }
                Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                    Text(
                        t?.title ?: stringResource(R.string.tile_music),
                        style = MaterialTheme.typography.titleMedium.ownDirection(),
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        t?.artist?.takeIf { it.isNotBlank() } ?: if (t == null) stringResource(R.string.car_play_something) else "",
                        style = MaterialTheme.typography.bodyMedium.ownDirection(),
                        color = Color.White.copy(alpha = 0.7f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (t != null) {
                    LeftToRight {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            MiniKey(CarIcons.Previous, R.string.track_previous) { CarPlayer.previous() }
                            MiniKey(if (player.playing) CarIcons.Pause else CarIcons.Play, if (player.playing) R.string.track_pause else R.string.track_play, filled = true) { CarPlayer.toggle() }
                            MiniKey(CarIcons.Next, R.string.track_next) { CarPlayer.next() }
                        }
                    }
                } else {
                    MiniKey(CarIcons.Shuffle, R.string.music_shuffle_all, filled = true) {
                        if (interactive) scope.launch {
                            val songs = MediaLibrary.songs(context)
                            if (songs.isEmpty()) onOpen() else {
                                CarPlayer.play(context, songs.shuffled(), 0)
                                CarPlayer.setShuffle(true)
                            }
                        }
                    }
                }
            }
            if (t != null && player.durationMs > 0) LeftToRight {
                LinearProgressIndicator(
                    progress = { (player.positionMs.toFloat() / player.durationMs).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 10.dp).height(4.dp),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = Color.White.copy(alpha = 0.18f),
                    drawStopIndicator = {}
                )
            }
    }
}

@Composable
private fun MiniKey(icon: ImageVector, description: Int, filled: Boolean = false, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = if (filled) MaterialTheme.colorScheme.primary else Color.Transparent,
        contentColor = if (filled) MaterialTheme.colorScheme.onPrimary else Color.White,
        modifier = Modifier.size(56.dp)
    ) {
        Box(contentAlignment = Alignment.Center) { Icon(icon, contentDescription = stringResource(description), modifier = Modifier.size(if (filled) 25.dp else 20.dp)) }
    }
}

internal data class TileSpec(val key: String, val label: String, val icon: ImageVector?, val app: ImageBitmap?)

/** Renders the configured launcher tiles in an evenly distributed multi-row grid. */
@Composable
private fun TileGrid(keys: List<String>, modifier: Modifier, columns: Int = 0, interactive: Boolean = true, onApp: (String) -> Boolean = { false }, onOpen: (CarView, Boolean) -> Unit) {
    val context = LocalContext.current
    val specs = remember(keys, context) { keys.map { tileSpec(context, it) } }
    val chosen = columns > 0
    val columns = if (chosen) columns.coerceAtMost(specs.size.coerceAtLeast(1)) else CarStyle.columns(specs.size)
    val rows = specs.chunked(columns)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(16.dp)) {
        rows.forEach { row ->
            val spare = columns - row.size
            Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                row.forEachIndexed { index, spec ->
                    // In auto-column mode, stretch the last tile to absorb trailing spare columns.
                    val wide = !chosen && spare > 0 && index == row.lastIndex
                    Tile(Modifier.weight(if (wide) 1f + spare else 1f), spec) { if (interactive) openTile(spec.key, onOpen, onApp) }
                }
                if (chosen) repeat(spare) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

/** Dispatches a launcher tile tap, preferring SuperCast virtual panes when active and supported. */
internal fun openTile(key: String, onOpen: (CarView, Boolean) -> Unit, onApp: (String) -> Boolean = { false }) {
    val prefs = FTApp.instance.prefs
    if (prefs.supercastOn && SuperCast.ready.value) {
        val packageName = when {
            key == "maps" -> prefs.mapsPackage
            key == "youtube" -> "com.google.android.youtube"
            key.startsWith("app:") -> key.removePrefix("app:")
            else -> null
        }
        if (packageName != null && onApp(packageName)) return
    }
    when {
        key == "music" -> onOpen(CarView.MUSIC, false)
        key == "videos" -> onOpen(CarView.VIDEOS, false)
        key == "youtube" -> onOpen(CarView.YOUTUBE, false)
        key == "browser" -> onOpen(CarView.BROWSER, false)
        key == "apps" -> onOpen(CarView.DRAWER, false)
        key == "supercast" -> onOpen(CarView.SUPERCAST, false)
        key == "maps" -> CarControls.launchApp(FTApp.instance.prefs.mapsPackage)
        key == "aa" -> CarControls.startAa()
        key == "phone" -> CarControls.showPhone()
        key.startsWith("app:") -> CarControls.launchApp(key.removePrefix("app:"))
    }
}

fun tileLabel(context: android.content.Context, key: String): String = when {
    key == "music" -> context.getString(R.string.tile_music)
    key == "videos" -> context.getString(R.string.tile_videos)
    key == "youtube" -> context.getString(R.string.tile_youtube)
    key == "browser" -> context.getString(R.string.tile_browser)
    key == "apps" -> context.getString(R.string.tile_apps)
    key == "maps" -> context.getString(R.string.tile_maps)
    key == "aa" -> context.getString(R.string.tile_aa)
    key == "phone" -> context.getString(R.string.tile_phone)
    key == "supercast" -> context.getString(R.string.tile_supercast)
    key.startsWith("app:") -> runCatching {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(key.removePrefix("app:"), 0)).toString()
    }.getOrDefault(key.removePrefix("app:").substringAfterLast('.'))
    else -> key
}

fun tileIcon(key: String): ImageVector = when (key) {
    "music" -> CarIcons.Music
    "videos" -> CarIcons.Movie
    "youtube" -> CarIcons.Video
    "browser" -> CarIcons.Web
    "apps" -> CarIcons.Apps
    "maps" -> CarIcons.Map
    "aa" -> CarIcons.AndroidAuto
    "phone" -> CarIcons.Phone
    "supercast" -> CarIcons.Apps
    else -> CarIcons.Apps
}

internal fun tileSpec(context: android.content.Context, key: String): TileSpec {
    val app = if (key.startsWith("app:")) {
        runCatching { context.packageManager.getApplicationIcon(key.removePrefix("app:")).toBitmap(144, 144).asImageBitmap() }.getOrNull()
    } else null
    return TileSpec(key, tileLabel(context, key), if (app == null) tileIcon(key) else null, app)
}

@Composable
private fun Tile(modifier: Modifier, spec: TileSpec, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = modifier.fillMaxHeight(),
        shape = RoundedCornerShape(28.dp),
        color = LocalCarCard.current,
        contentColor = Color.White,
        border = carCardBorder(LocalCarGlass.current)
    ) {
        Column(Modifier.fillMaxSize().padding(18.dp), verticalArrangement = Arrangement.SpaceBetween) {
            Box(
                Modifier
                    .size(56.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(if (spec.app != null) Color.Transparent else MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center
            ) {
                if (spec.app != null) Image(spec.app, contentDescription = null, modifier = Modifier.fillMaxSize())
                else Icon(spec.icon ?: CarIcons.Apps, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(30.dp))
            }
            FitText(spec.label, style = MaterialTheme.typography.titleLarge.ownDirection(), maxLines = 2, smallest = 15.sp)
        }
    }
}

@Composable
private fun aaVideoLayout(display: AaDisplayConfig): AaVideoLayout {
    val real by AaVideoSink.frame.collectAsState()
    val (frameW, frameH) = real ?: app.ft.aa.AaProtocol.standardSize(display.width, display.height)
    return AaVideoLayout.forFrame(display.width, display.height, frameW, frameH)
}

/**
 * Hosts the Android Auto video surface ([AaVideoView]), publishes its window bounds to
 * [AaTouchViewport] for touch coordinate translation, and shows a connection overlay until streaming.
 */
@Composable
private fun AaOverlay(aa: app.ft.aa.AaState, modifier: Modifier = Modifier) {
    val prefs = FTApp.instance.prefs
    val display = aa.display ?: AaDisplayConfig(prefs.aaWidth, prefs.aaHeight, prefs.aaDensity, prefs.aaControlsLeft)
    val layout = aaVideoLayout(display)
    DisposableEffect(Unit) { onDispose { AaTouchViewport.bounds = null } }
    BoxWithConstraints(modifier.fillMaxSize().clipToBounds().background(Color.Black)) {
        val ratio = layout.contentWidth.toFloat() / layout.contentHeight
        val picture = if (maxWidth / maxHeight > ratio) {
            Modifier.fillMaxHeight().aspectRatio(ratio)
        } else Modifier.fillMaxWidth().aspectRatio(ratio)
        LaunchedEffect(Unit) {
            delay(3000)
            if (AaVideoSink.surface.value == null) DiagLog.w("Car", "Android Auto overlay is active, but no video surface is attached after 3s | phase=${aa.phase?.name ?: "none"} connected=${aa.connected}")
        }
        AndroidView(
            factory = { ctx ->
                AaVideoView(ctx).apply { setVideoLayout(layout) }
            },
            update = { v -> v.setVideoLayout(layout) },
            modifier = picture.align(Alignment.Center).onGloballyPositioned { coordinates ->
                val b = coordinates.boundsInWindow()
                AaTouchViewport.bounds = AaViewport(b.left.toInt(), b.top.toInt(), b.width.toInt(), b.height.toInt())
            }
        )
        AnimatedVisibility(visible = aa.phase != AaSession.Phase.STREAMING, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    LoadingIndicator()
                    Text(
                        when {
                            aa.connected -> stringResource(R.string.car_aa_connecting, aa.deviceName.ifBlank { stringResource(R.string.car_aa_your_phone) })
                            aa.listening -> stringResource(R.string.car_aa_waiting, aa.port)
                            else -> stringResource(R.string.car_aa_starting)
                        },
                        color = Color.White,
                        style = MaterialTheme.typography.titleLarge
                    )
                }
            }
        }
    }
}

/**
 * Displays the mirrored phone screen via [MirrorSink] along with an accessibility-service
 * warning banner if needed and an expandable [PhoneKeys] navigation pill.
 */
@Composable
private fun MirrorOverlay(corner: Int) {
    val frame by MirrorSink.frame.collectAsState()
    val touch by produceState(FTTouchService.enabled) {
        while (true) {
            value = FTTouchService.enabled
            delay(2000)
        }
    }
    val ratio = if (frame.width > 0 && frame.height > 0) frame.width.toFloat() / frame.height else 16f / 9f
    Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
        // Recreate the SurfaceView whenever mirrored resolution or display ownership changes.
        key(frame.width, frame.height, frame.own) {
            AndroidView(
                factory = { ctx ->
                    SurfaceView(ctx).apply {
                        if (frame.width > 0 && frame.height > 0) holder.setFixedSize(frame.width, frame.height)
                        holder.addCallback(object : SurfaceHolder.Callback {
                            override fun surfaceCreated(h: SurfaceHolder) = MirrorSink.attach(h.surface)
                            override fun surfaceChanged(h: SurfaceHolder, format: Int, w: Int, height: Int) = Unit
                            override fun surfaceDestroyed(h: SurfaceHolder) = MirrorSink.gone(h.surface)
                        })
                    }
                },
                modifier = Modifier.aspectRatio(ratio)
            )
        }
        if (!touch) {
            Surface(
                shape = RoundedCornerShape(50),
                color = Color.Black.copy(alpha = 0.75f),
                contentColor = Color.White,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 14.dp)
            ) {
                Text(
                    stringResource(R.string.car_touch_needs_accessibility),
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                )
            }
        }
        val align = when (corner) {
            1 -> Alignment.BottomEnd
            2 -> Alignment.TopStart
            3 -> Alignment.TopEnd
            else -> Alignment.BottomStart
        }
        PhoneKeys(left = corner == 0 || corner == 2, rotate = !frame.own, modifier = Modifier.align(align).padding(14.dp))
    }
}

/** Auto-collapsing floating pill providing Android navigation/rotation keys during phone mirroring. */
@Composable
private fun PhoneKeys(left: Boolean, rotate: Boolean, modifier: Modifier) {
    var open by remember { mutableStateOf(false) }
    var poke by remember { mutableIntStateOf(0) }
    LaunchedEffect(open, poke) {
        if (open) {
            if (poke == 0) DiagLog.i("Car", "Expanded floating phone navigation keys pill on mirror overlay | rotateAvailable=$rotate")
            delay(6000)
            open = false
            poke = 0
        }
    }
    val turn by animateFloatAsState(if (open) 180f else 0f, spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMediumLow), label = "keys")
    Surface(
        shape = RoundedCornerShape(50),
        color = Color(0xFF14181C).copy(alpha = 0.9f),
        contentColor = Color.White,
        shadowElevation = 8.dp,
        modifier = modifier.touchZone("phone-keys")
    ) {
        Row(Modifier.padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
            val keys: @Composable () -> Unit = {
                AnimatedVisibility(
                    visible = open,
                    enter = fadeIn(tween(120)),
                    exit = fadeOut(tween(250))
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(horizontal = 6.dp)) {
                        PhoneKey(CarIcons.Back, stringResource(R.string.key_back)) { CarControls.navBack(); poke++ }
                        PhoneKey(Icons.Filled.Home, stringResource(R.string.key_home)) { CarControls.navHome(); poke++ }
                        PhoneKey(CarIcons.Recents, stringResource(R.string.key_recents)) { CarControls.navRecents(); poke++ }
                        if (rotate) PhoneKey(CarIcons.Rotate, stringResource(R.string.key_rotate)) { CarControls.rotatePhone(); poke++ }
                        PhoneKey(Icons.Filled.Notifications, stringResource(R.string.key_notifications)) { CarControls.navNotifications(); poke++ }
                    }
                }
            }
            val handle: @Composable () -> Unit = {
                Surface(
                    onClick = { open = !open },
                    shape = CircleShape,
                    color = if (open) MaterialTheme.colorScheme.primary else Color.White.copy(alpha = 0.14f),
                    contentColor = if (open) MaterialTheme.colorScheme.onPrimary else Color.White,
                    modifier = Modifier.size(52.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            CarIcons.Chevron,
                            contentDescription = stringResource(if (open) R.string.keys_hide else R.string.keys_show),
                            modifier = Modifier.size(28.dp).graphicsLayer { rotationZ = turn + if (left) 180f else 0f }
                        )
                    }
                }
            }
            if (left) {
                handle()
                keys()
            } else {
                keys()
                handle()
            }
        }
    }
}

@Composable
private fun PhoneKey(icon: ImageVector, label: String, onClick: () -> Unit) {
    Surface(onClick = onClick, shape = CircleShape, color = Color.White.copy(alpha = 0.08f), contentColor = Color.White, modifier = Modifier.size(52.dp)) {
        Box(contentAlignment = Alignment.Center) { Icon(icon, contentDescription = label, modifier = Modifier.size(26.dp)) }
    }
}

/** Full-screen adaptive grid of launchable phone applications sourced from [AppCatalog]. */
@Composable
internal fun AppDrawer(gridState: LazyGridState, pad: PaddingValues, onApp: (String) -> Boolean = { false }, onClose: () -> Unit) {
    val context = LocalContext.current
    val apps by AppCatalog.apps.collectAsState()
    val px = with(LocalDensity.current) { 44.dp.roundToPx() }
    LaunchedEffect(Unit) {
        AppCatalog.refresh(context)
        AppCatalog.apps.value?.let { AppCatalog.warm(context, it.take(30), px) }
    }
    Column(Modifier.fillMaxSize().padding(pad)) {
        Row(Modifier.fillMaxWidth().height(CAR_ROW).padding(LocalPillRow.current), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.tile_apps), style = MaterialTheme.typography.headlineMedium)
        }
        Spacer(Modifier.height(12.dp))
        val list = apps
        if (list == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { LoadingIndicator() }
            return@Column
        }
        LazyVerticalGrid(
            columns = GridCells.Adaptive(150.dp),
            state = gridState,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            items(list, key = { it.pkg }) { app -> AppCell(app, px, onApp, onClose) }
        }
    }
}

@Composable
private fun AppCell(app: AppCatalog.App, px: Int, onApp: (String) -> Boolean, onClose: () -> Unit) {
    val context = LocalContext.current
    val icon by produceState(AppCatalog.cachedIcon(app, px), app, px) {
        if (value == null) value = AppCatalog.icon(context, app, px)
    }
    Surface(
        onClick = {
            if (!onApp(app.pkg)) {
                onClose()
                CarControls.launchApp(app.pkg)
            }
        },
        shape = RoundedCornerShape(22.dp),
        color = LocalCarCard.current,
        contentColor = Color.White,
        border = carCardBorder(LocalCarGlass.current),
        modifier = Modifier.height(120.dp)
    ) {
        Column(Modifier.fillMaxSize().padding(14.dp), verticalArrangement = Arrangement.SpaceBetween) {
            val i = icon
            if (i != null) Image(i, contentDescription = null, modifier = Modifier.size(44.dp))
            else Icon(CarIcons.Apps, contentDescription = null, modifier = Modifier.size(44.dp))
            Text(app.label, style = MaterialTheme.typography.titleMedium.ownDirection(), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** Non-interactive preview of [CarStyle] rendered inside the phone customization settings UI. */
@Composable
fun CarPreview(style: CarStyle, modifier: Modifier = Modifier, pill: Boolean = false) {
    val state by CarControls.state.collectAsState()
    CarTheme(style.accentColor) {
        CompositionLocalProvider(
            LocalContentColor provides Color.White,
            LocalCarCard provides style.cardColor,
            LocalCarGlass provides style.glass,
            LocalPillRow provides pillRowInset(style.corner, PILL_SPACE - 28.dp)
        ) {
            Box(modifier.clip(RoundedCornerShape(16.dp))) {
                CarBackground(style)
                when (style.layout) {
                    CarLayout.CLASSIC -> Launcher(state, style, preview = true)
                    CarLayout.BENTO -> BentoLauncher(state, style, preview = true)
                    CarLayout.RAIL -> RailCarShell(
                        style = style,
                        state = state,
                        view = CarView.LAUNCHER,
                        preview = true,
                        onView = {},
                        onStartAa = {}
                    ) { BentoLauncher(state, style, preview = true) }
                    CarLayout.SUPERCAST -> SuperCastDashboard(
                        state = state,
                        style = style,
                        panes = emptyList(),
                        apps = emptyList(),
                        ready = true,
                        preview = true,
                        onPickApp = { _, _ -> },
                        onClosePane = {},
                        onExpandSuperCast = {},
                        onOpenView = { _, _ -> }
                    )
                }
                AnimatedVisibility(visible = pill, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.matchParentSize()) {
                    CornerPill(CarOverlayPlacement.corner(style.corner, aa = false), registerTouchZone = false) {}
                }
                // Absorb all pointer events so the preview remains purely visual.
                Box(
                    Modifier
                        .matchParentSize()
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                )
            }
        }
    }
}
