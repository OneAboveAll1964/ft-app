package app.ft.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import app.ft.FTApp
import app.ft.R
import app.ft.ui.components.DisclosureArrow
import app.ft.ui.components.disclosure
import app.ft.supercast.Helper
import app.ft.supercast.ShizukuSupport
import app.ft.supercast.SuperCast
import app.ft.ui.car.CarStyles
import app.ft.ui.components.AppChecklist
import app.ft.ui.components.Option
import app.ft.ui.components.OptionRow
import app.ft.ui.components.PickSetting
import app.ft.ui.components.rememberRootGranted
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

/**
 * Settings for launching apps inside the car screen via SuperCast: switches between standard
 * mirroring and virtual-display execution, configures screen-off / app whitelist options,
 * and presents expandable setup guides for Root, Shizuku, Wireless ADB, and Computer ADB.
 */
@Composable
fun SuperCastSettings() {
    val context = LocalContext.current
    val prefs = FTApp.instance.prefs
    val scope = rememberCoroutineScope()
    val root = rememberRootGranted()
    val ready by SuperCast.ready.collectAsState()
    var onCar by remember { mutableStateOf(prefs.supercastOn) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var open by remember { mutableIntStateOf(-1) }
    var shizukuRunning by remember { mutableStateOf(ShizukuSupport.isRunning()) }
    var shizukuGranted by remember { mutableStateOf(ShizukuSupport.hasPermission()) }

    /** Starts the privileged SuperCast helper asynchronously and ensures the request handle is closed. */
    fun setUp() {
        failed = false
        val request = SuperCast.prepareStart()
        try {
            scope.launch {
                busy = true
                try {
                    val ok = withContext(Dispatchers.IO) { request.start(context.applicationContext) }
                    failed = !ok
                } finally {
                    busy = false
                    request.close()
                }
            }.invokeOnCompletion { request.close() }
        } catch (error: Throwable) {
            request.close()
            throw error
        }
    }

    // Keep Shizuku running/permission state synchronized while this screen is visible.
    LifecycleResumeEffect(Unit) {
        shizukuRunning = ShizukuSupport.isRunning()
        shizukuGranted = ShizukuSupport.hasPermission()
        onPauseOrDispose { }
    }
    DisposableEffect(Unit) {
        val permListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == ShizukuSupport.REQUEST_CODE) {
                shizukuGranted = (grantResult == android.content.pm.PackageManager.PERMISSION_GRANTED)
                if (grantResult == android.content.pm.PackageManager.PERMISSION_GRANTED && !ready) {
                    setUp()
                }
            }
        }
        val binderListener = Shizuku.OnBinderReceivedListener {
            shizukuRunning = ShizukuSupport.isRunning()
            shizukuGranted = ShizukuSupport.hasPermission()
        }
        val deadListener = Shizuku.OnBinderDeadListener {
            shizukuRunning = false
            shizukuGranted = false
        }
        runCatching {
            Shizuku.addRequestPermissionResultListener(permListener)
            Shizuku.addBinderReceivedListener(binderListener)
            Shizuku.addBinderDeadListener(deadListener)
        }
        onDispose {
            runCatching {
                Shizuku.removeRequestPermissionResultListener(permListener)
                Shizuku.removeBinderReceivedListener(binderListener)
                Shizuku.removeBinderDeadListener(deadListener)
            }
        }
    }

    PickSetting(
        stringResource(R.string.apps_how),
        listOf(
            Option(stringResource(R.string.apps_mirror), stringResource(R.string.apps_mirror_about)),
            Option(stringResource(R.string.apps_run), stringResource(R.string.apps_run_about))
        ),
        if (onCar) 1 else 0
    ) { index ->
        onCar = index == 1
        prefs.supercastOn = onCar
        if (onCar) setUp() else if (!prefs.aaPhoneScreenOff) {
            scope.launch { withContext(Dispatchers.IO) { SuperCast.stopAll() } }
        }
    }

    if (!onCar) {
        BoolSetting(stringResource(R.string.apps_car_size), prefs.carSizedApps) { prefs.carSizedApps = it }
        Text(
            stringResource(R.string.apps_car_size_about),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        return
    }

    Status(ready, busy)
    if (!ready && !busy) {
        FilledTonalButton(onClick = { setUp() }) { Text(stringResource(R.string.apps_setup_now)) }
    }
    if (failed && !ready) {
        Text(stringResource(R.string.apps_failed), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
    }
    BoolSetting(stringResource(R.string.supercast_screen_off), prefs.supercastScreenOff, stringResource(R.string.supercast_screen_off_about)) { prefs.supercastScreenOff = it }
    BoolSetting(stringResource(R.string.car_launcher_screen_off), prefs.carLauncherScreenOff, stringResource(R.string.car_launcher_screen_off_about)) {
        prefs.carLauncherScreenOff = it
        CarStyles.reload()
    }
    var chosen by remember { mutableStateOf(prefs.supercastApps.split(',').filter { it.isNotBlank() }.toSet()) }
    var picking by remember { mutableStateOf(false) }
    OptionRow(
        stringResource(R.string.supercast_which_apps),
        if (chosen.isEmpty()) stringResource(R.string.supercast_all_apps) else stringResource(R.string.supercast_some_apps, chosen.size),
        detail = stringResource(R.string.supercast_which_about)
    ) { picking = true }
    if (picking) {
        AppChecklist(chosen, onDismiss = { picking = false }) { now ->
            chosen = now
            prefs.supercastApps = now.joinToString(",")
        }
    }

    Text(stringResource(R.string.supercast_ways), style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 8.dp))
    if (!app.ft.BuildConfig.PLAY) Way(
        index = 0,
        open = open,
        onOpen = { open = if (open == 0) -1 else 0 },
        title = stringResource(R.string.supercast_way_root),
        body = stringResource(R.string.supercast_way_root_body),
        best = root
    )
    Way(
        index = 1,
        open = open,
        onOpen = { open = if (open == 1) -1 else 1 },
        title = stringResource(R.string.supercast_way_shizuku),
        body = stringResource(R.string.supercast_way_shizuku_body),
        best = !root && (shizukuRunning || ShizukuSupport.isInstalled(context))
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when {
                !shizukuRunning -> {
                    Text(
                        stringResource(R.string.supercast_shizuku_not_running),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    TextButton(onClick = { ShizukuSupport.openShizukuApp(context) }) {
                        Text(stringResource(R.string.supercast_shizuku_open))
                    }
                }
                !shizukuGranted -> {
                    Text(
                        stringResource(R.string.supercast_shizuku_need_permission),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                    FilledTonalButton(onClick = { ShizukuSupport.requestPermission() }) {
                        Text(stringResource(R.string.supercast_shizuku_grant))
                    }
                }
                else -> {
                    Text(
                        stringResource(R.string.supercast_shizuku_granted),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                    if (!ready && !busy) {
                        FilledTonalButton(onClick = { setUp() }) {
                            Text(stringResource(R.string.supercast_shizuku_start))
                        }
                    }
                }
            }
        }
    }
    Way(
        index = 2,
        open = open,
        onOpen = { open = if (open == 2) -1 else 2 },
        title = stringResource(R.string.supercast_way_wireless),
        body = stringResource(R.string.supercast_way_wireless_body),
        best = !root && !shizukuRunning && !ShizukuSupport.isInstalled(context)
    ) {
        CopyLine(Helper.OPEN_BRIDGE)
    }
    Way(
        index = 3,
        open = open,
        onOpen = { open = if (open == 3) -1 else 3 },
        title = stringResource(R.string.supercast_way_computer),
        body = stringResource(R.string.supercast_way_computer_body)
    ) {
        SuperCastComputerCommand()
    }
}

/** Displays the current ADB shell command (with fresh helper token) and a one-tap Copy button. */
@Composable
internal fun SuperCastComputerCommand() {
    val context = LocalContext.current
    var command by remember { mutableStateOf(Helper.computerCommand(context, SuperCast.token)) }
    // Keep Shizuku running/permission state synchronized while this screen is visible.
    LifecycleResumeEffect(Unit) {
        command = Helper.computerCommand(context, SuperCast.token)
        onPauseOrDispose { }
    }
    SelectionContainer {
        Text(command, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
    }
    TextButton(onClick = {
        // The helper token may have changed since this screen was opened.
        val current = Helper.computerCommand(context, SuperCast.token)
        command = current
        context.getSystemService(ClipboardManager::class.java)
            ?.setPrimaryClip(ClipData.newPlainText("FT", current))
        Toast.makeText(context, context.getString(R.string.supercast_copy_command), Toast.LENGTH_SHORT).show()
    }) { Text(stringResource(R.string.supercast_copy_command)) }
}

@Composable
private fun CopyLine(line: String) {
    val context = LocalContext.current
    SelectionContainer {
        Text(line, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
    }
    TextButton(onClick = {
        context.getSystemService(ClipboardManager::class.java)
            ?.setPrimaryClip(ClipData.newPlainText("FT", line))
        Toast.makeText(context, context.getString(R.string.supercast_copy_command), Toast.LENGTH_SHORT).show()
    }) { Text(stringResource(R.string.supercast_copy_command)) }
}

@Composable
private fun Status(ready: Boolean, busy: Boolean) {
    val colour = when {
        ready -> MaterialTheme.colorScheme.primary
        busy -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.error
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (busy) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = colour)
        else Box(Modifier.size(10.dp).clip(CircleShape).background(colour))
        Spacer(Modifier.width(10.dp))
        Text(
            stringResource(
                when {
                    ready -> R.string.apps_ready_now
                    busy -> R.string.apps_setting_up
                    else -> R.string.supercast_not_ready
                }
            ),
            style = MaterialTheme.typography.bodyLarge,
            color = colour
        )
    }
}

/** Expandable card describing one setup method (Root, Shizuku, Wireless ADB, or Computer ADB). */
@Composable
private fun Way(
    index: Int,
    open: Int,
    onOpen: () -> Unit,
    title: String,
    body: String,
    best: Boolean = false,
    extra: @Composable (() -> Unit)? = null
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = if (best) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f) else MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column {
            Row(Modifier.fillMaxWidth().disclosure(open == index, onOpen).padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                DisclosureArrow(open == index)
            }
            AnimatedVisibility(visible = open == index) {
                Column(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 12.dp)) {
                    Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (extra != null) {
                        Spacer(Modifier.height(6.dp))
                        extra()
                    }
                }
            }
        }
    }
}
