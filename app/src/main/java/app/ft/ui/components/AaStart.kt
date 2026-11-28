package app.ft.ui.components

import app.ft.ui.theme.Localized
import androidx.annotation.DrawableRes
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.ft.FTApp
import app.ft.R
import app.ft.core.Root
import app.ft.aa.AaInstaller
import app.ft.aa.AaSwitch
import app.ft.aa.AaStarterAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import androidx.compose.ui.res.stringResource

/**
 * Polls whether Android Auto's head unit server is currently listening on the configured local port
 * every 2 seconds while the screen is resumed.
 *
 * @return `true` if running, `false` if stopped, or `null` before the initial probe completes.
 */
@Composable
fun rememberAaServerOn(): Boolean? {
    val port = FTApp.instance.prefs.aaSelfPort
    var on by remember { mutableStateOf<Boolean?>(null) }
    val scope = rememberCoroutineScope()
    LifecycleResumeEffect(port) {
        val job = scope.launch {
            while (isActive) {
                on = withContext(Dispatchers.IO) { AaInstaller.serverRunning(port) }
                delay(2000)
            }
        }
        onPauseOrDispose { job.cancel() }
    }
    return on
}

/**
 * Tracks whether [AaStarterAccessibilityService] is enabled in system Accessibility settings,
 * polling every 2 seconds while resumed and re-checking when its connection state changes.
 */
@Composable
fun rememberAaStarterEnabled(): Boolean {
    val context = LocalContext.current
    val connected by AaStarterAccessibilityService.connected.collectAsState()
    var enabled by remember { mutableStateOf(AaSwitch.isStarterServiceEnabled(context)) }
    val scope = rememberCoroutineScope()
    LifecycleResumeEffect(connected) {
        val job = scope.launch {
            while (isActive) {
                enabled = AaSwitch.isStarterServiceEnabled(context)
                delay(2000)
            }
        }
        onPauseOrDispose { job.cancel() }
    }
    return enabled
}

/** Maps an [AaSwitch.Result] failure code to a localized user-facing string resource. */
private fun AaSwitch.Result.message(): Int = when (this) {
    AaSwitch.Result.LOCKED -> R.string.aa_prepare_locked
    AaSwitch.Result.NO_HELPER -> R.string.aa_prepare_no_helper
    AaSwitch.Result.NOT_INSTALLED -> R.string.aa_prepare_not_installed
    AaSwitch.Result.NO_AA_WINDOW -> R.string.aa_switch_no_window
    AaSwitch.Result.MENU_UNAVAILABLE -> R.string.aa_switch_no_menu
    AaSwitch.Result.START_UNAVAILABLE -> R.string.aa_switch_no_start
    AaSwitch.Result.ACTION_REJECTED -> R.string.aa_switch_action_rejected
    AaSwitch.Result.NOT_CONFIRMED -> R.string.aa_switch_not_confirmed
    AaSwitch.Result.FOCUS_LOST -> R.string.aa_switch_focus_lost
    else -> R.string.aa_switch_failed
}

/**
 * Displays Android Auto head unit server status and controls for starting it automatically
 * (via root or the accessibility starter helper) or manually via [ServerHelpSheet].
 *
 * @param serverOn Current head unit server state, or `null` while probing.
 * @param ownCopy Whether FT installed its own managed copy of Android Auto.
 * @param framed Whether to wrap the content in a rounded card [Surface].
 */
@Composable
fun AaStart(serverOn: Boolean?, ownCopy: Boolean, framed: Boolean = true) {
    val context = LocalContext.current
    var help by remember { mutableStateOf(false) }
    if (ownCopy) {
        OptionCard(stringResource(R.string.aa_own_copy), active = true, status = stringResource(R.string.state_ready), framed = framed) {
            Note(stringResource(R.string.aa_own_copy_body))
            FilledTonalButton(onClick = { AaInstaller.openStore(context) }, modifier = Modifier.fillMaxWidth().padding(top = 10.dp)) {
                Text(stringResource(R.string.aa_open_store), maxLines = 1)
            }
        }
        return
    }
    val on = serverOn == true
    val root = rememberRootGranted()
    val scope = rememberCoroutineScope()
    var switching by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<AaSwitch.Result?>(null) }
    val helper by AaStarterAccessibilityService.connected.collectAsState()
    val openStarterSettings = app.ft.ui.play.rememberAccessibilityConsent(app.ft.ui.play.AccessibilityUse.AA_STARTER) {
        AaSwitch.openAccessibilitySettings(context)
    }
    val helperEnabled = rememberAaStarterEnabled()
    OptionCard(stringResource(R.string.aa_server_option), active = on, status = stringResource(when (serverOn) { true -> R.string.state_on; false -> R.string.state_off; null -> R.string.state_checking }), framed = framed) {
        Note(stringResource(R.string.aa_server_option_body))
        if (!on && !root) {
            Note(stringResource(when {
                helper -> R.string.aa_helper_ready
                helperEnabled -> R.string.aa_helper_disconnected
                else -> R.string.aa_let_ft_body
            }))
        }
        // Offer the accessibility helper setup if not rooted, or as a fallback when root start failed.
        if (!on && !helper && (!root || failure != null)) {
            FilledTonalButton(
                onClick = openStarterSettings,
                modifier = Modifier.fillMaxWidth().padding(top = 10.dp)
            ) {
                Text(stringResource(if (helperEnabled) R.string.aa_helper_settings else R.string.aa_let_ft), maxLines = 1)
            }
        }
        if (!on && (root || helper)) {
            FilledTonalButton(
                onClick = {
                    failure = null
                    switching = true
                    scope.launch {
                        try {
                            val result = runInterruptible(Dispatchers.IO) {
                                if (root) {
                                    if (Root.startAaServer(context)) AaSwitch.Result.ON else AaSwitch.Result.FAILED
                                } else {
                                    AaSwitch.start(context)
                                }
                            }
                            failure = result.takeUnless { it == AaSwitch.Result.ON }
                        } finally {
                            switching = false
                        }
                    }
                },
                enabled = !switching,
                modifier = Modifier.fillMaxWidth().padding(top = 10.dp)
            ) {
                Text(stringResource(if (switching) R.string.aa_switching_on else R.string.aa_switch_on), maxLines = 1)
            }
        }
        if (!on) failure?.let { Note(stringResource(it.message())) }
        if (!on) ButtonPair(stringResource(R.string.aa_show_me_how), { help = true }, stringResource(R.string.aa_open_aa), { AaInstaller.openSettings(context) })
    }
    if (help) ServerHelpSheet(serverOn) { help = false }
}

/**
 * Card or inline prompt displayed when Android Auto is not installed on the device,
 * offering a shortcut to install it from the app store.
 */
@Composable
fun AaMissing(framed: Boolean = true) {
    val context = LocalContext.current
    OptionCard(stringResource(R.string.aa_missing_title), active = false, status = null, framed = framed) {
        Note(stringResource(R.string.aa_missing_body))
        FilledTonalButton(onClick = { AaInstaller.openStore(context) }, modifier = Modifier.fillMaxWidth().padding(top = 10.dp)) {
            Text(stringResource(R.string.aa_open_store), maxLines = 1)
        }
    }
}

@Composable
private fun Note(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/**
 * Places two action buttons side by side when both fit comfortably in equal half-width columns,
 * or stacks them vertically when localized labels would otherwise wrap or ellipsize.
 */
@Composable
private fun ButtonPair(first: String, onFirst: () -> Unit, second: String, onSecond: () -> Unit) {
    val measurer = rememberTextMeasurer()
    val style = MaterialTheme.typography.labelLarge
    val density = LocalDensity.current
    val side = 16.dp
    BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 10.dp)) {
        val widest = remember(first, second, style, density) {
            with(density) { maxOf(measurer.measure(first, style).size.width, measurer.measure(second, style).size.width).toDp() }
        }
        val pad = PaddingValues(horizontal = side, vertical = 10.dp)
        // Check against half of available width minus the 8.dp inter-button gap.
        if (widest + side * 2 + 2.dp <= (maxWidth - 8.dp) / 2) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick = onFirst, contentPadding = pad, modifier = Modifier.weight(1f)) { Text(first, maxLines = 1) }
                OutlinedButton(onClick = onSecond, contentPadding = pad, modifier = Modifier.weight(1f)) { Text(second, maxLines = 1) }
            }
        } else {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick = onFirst, contentPadding = pad, modifier = Modifier.fillMaxWidth()) { Text(first, maxLines = 1) }
                OutlinedButton(onClick = onSecond, contentPadding = pad, modifier = Modifier.fillMaxWidth()) { Text(second, maxLines = 1) }
            }
        }
    }
}

/** Container card (when [framed] is true) or flat block with a header title and optional [StatusChip]. */
@Composable
private fun OptionCard(
    title: String,
    active: Boolean,
    status: String?,
    framed: Boolean,
    content: @Composable ColumnScope.() -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val inside: @Composable () -> Unit = {
        Column(if (framed) Modifier.padding(horizontal = 16.dp, vertical = 14.dp) else Modifier) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    title,
                    style = if (framed) MaterialTheme.typography.titleSmall else MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                if (status != null) StatusChip(status, active)
            }
            Spacer(Modifier.height(6.dp))
            content()
        }
    }
    if (!framed) {
        inside()
        return
    }
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = if (active) scheme.primaryContainer.copy(alpha = 0.55f) else scheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth()
    ) { inside() }
}

@Composable
private fun StatusChip(status: String, active: Boolean) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(50),
        color = if (active) scheme.primary else scheme.surfaceContainerHighest,
        contentColor = if (active) scheme.onPrimary else scheme.onSurfaceVariant
    ) {
        InkText(status, MaterialTheme.typography.labelMedium, Modifier.padding(horizontal = 10.dp, vertical = 3.dp))
    }
}

/**
 * Interactive 4-step modal bottom sheet walking the user through enabling Android Auto's
 * Developer mode and starting its head unit server manually.
 */
@Composable
fun ServerHelpSheet(serverOn: Boolean?, onDismiss: () -> Unit) {
    MaterialTheme(motionScheme = SheetMotion) {
        val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        val pager = rememberPagerState { HELP_PAGES }
        val scope = rememberCoroutineScope()
        val icon = rememberAaIcon()
        val tall = LocalContext.current.resources.displayMetrics.heightPixels
        val shotMax = minOf(200.dp, with(LocalDensity.current) { (tall * 0.3f).toDp() })
        ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheet) {
            Localized {
                Column(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.aa_help_title), style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                        if (serverOn == true) StatusChip(stringResource(R.string.state_on), active = true)
                    }
                    Spacer(Modifier.height(18.dp))
                    TallestPage(HELP_PAGES, { HelpPage(it, icon, shotMax) }) { height ->
                        HorizontalPager(
                            state = pager,
                            modifier = Modifier.fillMaxWidth().height(height),
                            beyondViewportPageCount = HELP_PAGES - 1,
                            verticalAlignment = Alignment.Top,
                            overscrollEffect = null
                        ) { HelpPage(it, icon, shotMax) }
                    }
                    Spacer(Modifier.height(14.dp))
                    val page = pager.currentPage
                    val done = serverOn == true || page == HELP_PAGES - 1
                    Box(Modifier.fillMaxWidth().padding(start = 8.dp, end = 20.dp)) {
                        if (page > 0) {
                            TextButton(
                                onClick = { scope.launch { pager.animateScrollToPage((pager.targetPage - 1).coerceAtLeast(0)) } },
                                modifier = Modifier.align(Alignment.CenterStart)
                            ) { Text(stringResource(R.string.action_back)) }
                        }
                        Dots(HELP_PAGES, page, Modifier.align(Alignment.Center))
                        Button(
                            onClick = {
                                if (done) scope.launch { sheet.hide() }.invokeOnCompletion { if (!sheet.isVisible) onDismiss() }
                                else scope.launch { pager.animateScrollToPage((pager.targetPage + 1).coerceAtMost(HELP_PAGES - 1)) }
                            },
                            modifier = Modifier.align(Alignment.CenterEnd)
                        ) { Text(stringResource(if (done) R.string.state_done else R.string.action_next)) }
                    }
                }
            }
        }
    }
}

private const val HELP_PAGES = 4

private object SheetMotion : MotionScheme by MotionScheme.standard() {
    override fun <T> defaultSpatialSpec(): FiniteAnimationSpec<T> = tween(250, easing = LinearOutSlowInEasing)
}

@Composable
private fun HelpPage(page: Int, icon: ImageBitmap?, shotMax: Dp) {
    when (page) {
        0 -> HelpStep(1, stringResource(R.string.aa_help_1), stringResource(R.string.aa_help_1_body)) {
            val context = LocalContext.current
            Box(
                Modifier
                    .heightIn(max = shotMax)
                    .aspectRatio(720f / 520f)
                    .clip(RoundedCornerShape(14.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(Modifier.size(56.dp)) {
                        if (icon != null) Image(icon, contentDescription = null, modifier = Modifier.fillMaxSize())
                    }
                    Spacer(Modifier.height(14.dp))
                    FilledTonalButton(onClick = { AaInstaller.openSettings(context) }) { Text(stringResource(R.string.aa_open_aa), maxLines = 1) }
                }
            }
        }
        1 -> HelpStep(2, stringResource(R.string.aa_help_2), stringResource(R.string.aa_help_2_body)) {
            Shot(R.drawable.aa_server_version, shotMax)
        }
        2 -> HelpStep(3, stringResource(R.string.aa_help_3)) {
            Shot(R.drawable.aa_server_menu, shotMax)
        }
        else -> HelpStep(4, stringResource(R.string.aa_help_4), stringResource(R.string.aa_help_4_body)) {
            Shot(R.drawable.aa_server_start, shotMax)
        }
    }
}

/**
 * Subcomposes all [count] pager pages offscreen with unbounded height to measure the tallest page,
 * then invokes [content] with that fixed height so swiping pages never resizes the bottom sheet.
 */
@Composable
private fun TallestPage(count: Int, page: @Composable (Int) -> Unit, content: @Composable (Dp) -> Unit) {
    SubcomposeLayout(Modifier.fillMaxWidth()) { constraints ->
        val loose = constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity)
        var tallest = 0
        for (i in 0 until count) {
            subcompose(i) { page(i) }.forEach { tallest = maxOf(tallest, it.measure(loose).height) }
        }
        val shown = subcompose(count) { content(tallest.toDp()) }.map { it.measure(constraints.copy(minHeight = 0)) }
        layout(constraints.maxWidth, shown.maxOfOrNull { it.height } ?: 0) { shown.forEach { it.place(0, 0) } }
    }
}

/** Animated pill-dot page indicator for [ServerHelpSheet]. */
@Composable
private fun Dots(count: Int, current: Int, modifier: Modifier) {
    val scheme = MaterialTheme.colorScheme
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        repeat(count) { i ->
            val width by animateDpAsState(if (i == current) 18.dp else 6.dp, label = "dot")
            Box(
                Modifier
                    .size(width, 6.dp)
                    .clip(CircleShape)
                    .background(if (i == current) scheme.primary else scheme.outlineVariant)
            )
        }
    }
}

/** Loads Android Auto's launcher icon asynchronously on [Dispatchers.IO], returning `null` if unavailable. */
@Composable
private fun rememberAaIcon(): ImageBitmap? {
    val context = LocalContext.current
    val size = with(LocalDensity.current) { 56.dp.roundToPx() }
    val icon by produceState<ImageBitmap?>(null, size) {
        value = withContext(Dispatchers.IO) {
            runCatching { context.packageManager.getApplicationIcon(AaInstaller.GEARHEAD).toBitmap(size, size).asImageBitmap() }.getOrNull()
        }
    }
    return icon
}

@Composable
private fun HelpStep(number: Int, title: String, detail: String? = null, visual: @Composable () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            StepMark(number, StepState.NOW, working = false)
            Spacer(Modifier.width(12.dp))
            Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
        }
        if (detail != null) {
            Spacer(Modifier.height(8.dp))
            Text(detail, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant, modifier = Modifier.fillMaxWidth())
        }
        Spacer(Modifier.height(14.dp))
        visual()
    }
}

@Composable
private fun Shot(@DrawableRes id: Int, max: Dp) {
    val painter = painterResource(id)
    Image(
        painter,
        contentDescription = null,
        contentScale = ContentScale.Fit,
        modifier = Modifier
            .heightIn(max = max)
            .aspectRatio(painter.intrinsicSize.width / painter.intrinsicSize.height)
            .clip(RoundedCornerShape(14.dp))
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(14.dp))
    )
}
