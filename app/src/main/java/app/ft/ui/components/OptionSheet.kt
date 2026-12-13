package app.ft.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import app.ft.R
import app.ft.ui.car.AppCatalog
import app.ft.ui.theme.Localized
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

internal val LocalSheetBackdrop = staticCompositionLocalOf<HazeState?> { null }
internal val LocalBarsBackdrop = staticCompositionLocalOf<HazeState?> { null }
internal val LocalSheetHost = staticCompositionLocalOf<SheetHostState?> { null }

internal fun glassBarStyle(surface: Color, dark: Boolean) = HazeStyle(
    backgroundColor = surface,
    tint = HazeTint(surface.copy(alpha = if (dark) 0.58f else 0.70f)),
    blurRadius = 20.dp,
    noiseFactor = 0.03f,
    fallbackTint = HazeTint(surface.copy(alpha = 0.94f))
)

internal class SheetEntry(
    val id: Any,
    onDismiss: () -> Unit,
    content: @Composable (close: (() -> Unit) -> Unit) -> Unit
) {
    var onDismiss by mutableStateOf(onDismiss)
    var content by mutableStateOf(content)
    val visible = MutableTransitionState(false)
    var closing by mutableStateOf(false)
}

/**
 * In-window modal bottom sheet host so Haze [hazeEffect] samples the Activity's [Scaffold]
 * directly within the same Android window (unlike [ModalBottomSheet], which uses a separate Dialog window).
 */
internal class SheetHostState {
    val entries = mutableStateListOf<SheetEntry>()

    fun upsert(
        id: Any,
        onDismiss: () -> Unit,
        content: @Composable (close: (() -> Unit) -> Unit) -> Unit
    ) {
        val existing = entries.firstOrNull { it.id === id }
        if (existing != null) {
            existing.onDismiss = onDismiss
            existing.content = content
        } else {
            entries += SheetEntry(id, onDismiss, content)
        }
    }

    fun remove(id: Any) {
        entries.removeAll { it.id === id }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SheetHostOverlay(host: SheetHostState, backdrop: HazeState?) {
    val entries = host.entries
    if (entries.isEmpty()) return
    val scope = rememberCoroutineScope()
    val surface = MaterialTheme.colorScheme.surfaceContainer
    val dark = surface.luminance() < 0.5f
    val shape = BottomSheetDefaults.ExpandedShape
    val glassStyle = remember(surface, dark) {
        HazeStyle(
            backgroundColor = surface,
            tint = HazeTint(surface.copy(alpha = if (dark) 0.60f else 0.74f)),
            blurRadius = 24.dp,
            noiseFactor = 0.04f,
            fallbackTint = HazeTint(surface.copy(alpha = 0.96f))
        )
    }
    val borderColor = (if (dark) Color.White else Color.Black).copy(alpha = if (dark) 0.12f else 0.08f)
    entries.forEach { entry ->
        key(entry.id) {
            LaunchedEffect(entry.id) {
                entry.visible.targetState = true
            }
            var dragOffset by remember(entry.id) { mutableFloatStateOf(0f) }
            val animatedDrag by animateFloatAsState(
                targetValue = dragOffset,
                animationSpec = tween(durationMillis = 150),
                label = "sheetDrag"
            )
            val close: (() -> Unit) -> Unit = { after ->
                if (!entry.closing) {
                    entry.closing = true
                    scope.launch {
                        entry.visible.targetState = false
                        snapshotFlow { entry.visible.isIdle && !entry.visible.currentState }.first { it }
                        after()
                        entry.onDismiss()
                    }
                }
            }
            BackHandler(enabled = entry === entries.lastOrNull()) {
                close {}
            }
            Box(Modifier.fillMaxSize()) {
                AnimatedVisibility(
                    visibleState = entry.visible,
                    enter = fadeIn(tween(180)),
                    exit = fadeOut(tween(160))
                ) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .background(BottomSheetDefaults.ScrimColor)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = { close {} }
                            )
                    )
                }
                AnimatedVisibility(
                    visibleState = entry.visible,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .statusBarsPadding()
                        .padding(top = 48.dp)
                        .imePadding(),
                    enter = slideInVertically(tween(220)) { it },
                    exit = slideOutVertically(tween(180)) { it }
                ) {
                    val glassMod = if (backdrop == null) {
                        Modifier.background(BottomSheetDefaults.ContainerColor, shape)
                    } else {
                        Modifier
                            .clip(shape)
                            .hazeEffect(state = backdrop, style = glassStyle)
                            .border(1.dp, borderColor, shape)
                    }
                    Surface(
                        modifier = Modifier
                            .widthIn(max = BottomSheetDefaults.SheetMaxWidth)
                            .fillMaxWidth()
                            .offset { IntOffset(0, (if (dragOffset > 0f) dragOffset else animatedDrag).roundToInt()) }
                            .then(glassMod)
                            .draggable(
                                orientation = Orientation.Vertical,
                                state = rememberDraggableState { delta ->
                                    dragOffset = (dragOffset + delta).coerceAtLeast(0f)
                                },
                                onDragStopped = { velocity ->
                                    if (dragOffset > 140f || velocity > 900f) close {}
                                    else dragOffset = 0f
                                }
                            )
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = {}
                            ),
                        shape = shape,
                        color = Color.Transparent,
                        contentColor = MaterialTheme.colorScheme.onSurface
                    ) {
                        Column(Modifier.fillMaxWidth()) {
                            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                                BottomSheetDefaults.DragHandle()
                            }
                            entry.content(close)
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PickerSheet(
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.(close: (() -> Unit) -> Unit) -> Unit
) {
    val backdrop = LocalSheetBackdrop.current
    val host = LocalSheetHost.current
    if (backdrop != null && host != null) {
        val id = remember { Any() }
        val latestOnDismiss by rememberUpdatedState(onDismiss)
        val latestContent by rememberUpdatedState(content)
        DisposableEffect(host, id) {
            host.upsert(id, { latestOnDismiss() }) { close ->
                Column(Modifier.fillMaxWidth()) {
                    latestContent(close)
                }
            }
            onDispose { host.remove(id) }
        }
        SideEffect {
            host.upsert(id, { latestOnDismiss() }) { close ->
                Column(Modifier.fillMaxWidth()) {
                    latestContent(close)
                }
            }
        }
        return
    }
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val close: (() -> Unit) -> Unit = { after ->
        scope.launch { sheet.hide() }.invokeOnCompletion {
            after()
            onDismiss()
        }
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheet) {
        content(close)
    }
}

/**
 * Selectable item model displayed by [OptionSheet] and [PickSetting].
 *
 * @property label Primary display title.
 * @property detail Optional secondary description shown below [label].
 * @property icon Optional leading icon rendered beside the radio indicator.
 */
data class Option(val label: String, val detail: String? = null, val icon: ImageVector? = null)

/**
 * Clickable setting row showing [title], the selected [value], optional [detail], and a trailing
 * chevron arrow.
 */
@Composable
fun OptionRow(title: String, value: String, modifier: Modifier = Modifier, detail: String? = null, help: String? = null, enabled: Boolean = true, onClick: () -> Unit) {
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            TitleWithHelp(title, help)
            Text(
                value,
                style = MaterialTheme.typography.bodyMedium,
                color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (detail != null) {
                Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(Modifier.width(12.dp))
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/**
 * Setting row paired with a modal [OptionSheet] picker for selecting one item from [options].
 */
@Composable
fun PickSetting(title: String, options: List<Option>, chosen: Int, modifier: Modifier = Modifier, about: String? = null, detail: String? = null, onPick: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    OptionRow(title, options.getOrNull(chosen)?.label.orEmpty(), modifier, detail = detail, help = about) { open = true }
    if (open) {
        OptionSheet(title, options, chosen, onDismiss = { open = false }) { index ->
            onPick(index)
        }
    }
}

/**
 * Modal bottom sheet presenting a single-choice radio list of [options]. Animates sheet dismissal
 * before invoking [onPick] and [onDismiss].
 */
@Composable
fun OptionSheet(
    title: String,
    options: List<Option>,
    chosen: Int,
    about: String? = null,
    onDismiss: () -> Unit,
    onPick: (Int) -> Unit
) {
    PickerSheet(onDismiss) { close ->
        Localized {
            Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = 16.dp)) {
                Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, onTextLayout = titleProbe, style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(horizontal = 24.dp))
                if (about != null) {
                    Text(
                        about,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 6.dp)
                    )
                }
                Spacer(Modifier.size(12.dp))
                LazyColumn(Modifier.fillMaxWidth().selectableGroup()) {
                    itemsIndexed(options) { index, option ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 56.dp)
                                .selectable(selected = index == chosen, role = Role.RadioButton) { close { onPick(index) } }
                                .padding(horizontal = 24.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(selected = index == chosen, onClick = null)
                            Spacer(Modifier.width(16.dp))
                            if (option.icon != null) {
                                Icon(option.icon, contentDescription = null, modifier = Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                Spacer(Modifier.width(16.dp))
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(option.label, style = MaterialTheme.typography.bodyLarge)
                                if (option.detail != null) {
                                    Text(option.detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Reusable modal bottom sheet hosting a scrollable [LazyColumn] and an optional trailing [footer].
 * Supplies a `close` helper to [content] that hides the sheet before running an action and [onDismiss].
 */
@Composable
fun ListSheet(title: String, onDismiss: () -> Unit, header: (@Composable () -> Unit)? = null, footer: (@Composable () -> Unit)? = null, content: androidx.compose.foundation.lazy.LazyListScope.(close: (() -> Unit) -> Unit) -> Unit) {
    PickerSheet(onDismiss) { close ->
        Localized {
            Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = 8.dp)) {
                Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, onTextLayout = titleProbe, style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(horizontal = 24.dp))
                Spacer(Modifier.size(8.dp))
                header?.invoke()
                Box(Modifier.weight(1f, fill = false)) {
                    LazyColumn(Modifier.fillMaxWidth()) { content(close) }
                }
                if (footer != null) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.End) { footer() }
                }
            }
        }
    }
}

/**
 * Multi-select modal sheet for picking which installed apps (excluding FT itself) are included
 * in SuperCast filtering. Commits [picked] via [onChange] when the sheet is dismissed.
 *
 * @param chosen Currently selected package names; an empty set means all apps.
 */
@Composable
fun AppChecklist(chosen: Set<String>, onDismiss: () -> Unit, onChange: (Set<String>) -> Unit) {
    val context = LocalContext.current
    val apps by AppCatalog.apps.collectAsState()
    LaunchedEffect(Unit) { AppCatalog.refresh(context) }
    var picked by remember(chosen) { mutableStateOf(chosen) }
    val ours = context.packageName
    val list = remember(apps, ours) { apps.orEmpty().filter { it.pkg != ours } }
    ListSheet(
        title = stringResource(R.string.supercast_which_apps),
        onDismiss = {
            onChange(picked)
            onDismiss()
        },
        footer = {
            if (picked.isNotEmpty()) {
                TextButton(onClick = { picked = emptySet() }) { Text(stringResource(R.string.supercast_all_apps)) }
            }
        }
    ) { _ ->
        items(list, key = { it.pkg }) { app ->
            val on = app.pkg in picked
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .selectable(selected = on, role = Role.Checkbox) {
                        picked = if (on) picked - app.pkg else picked + app.pkg
                    }
                    .padding(horizontal = 24.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Checkbox(checked = on, onCheckedChange = null)
                Spacer(Modifier.width(16.dp))
                Text(app.label, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, onTextLayout = titleProbe)
            }
        }
    }
}
