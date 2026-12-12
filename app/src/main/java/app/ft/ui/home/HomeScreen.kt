package app.ft.ui.home

import android.content.ComponentName
import android.content.Intent
import app.ft.aa.AaSwitch
import app.ft.core.DuplicateAppHelper
import app.ft.ui.play.AccessibilityUse
import app.ft.ui.play.rememberAccessibilityConsent
import app.ft.core.LocalModernPhoneUi
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.foundation.Canvas
import android.provider.Settings
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import app.ft.ui.car.CarIcons
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.ft.FTApp
import app.ft.core.CarProfiles
import app.ft.FTTouchService
import app.ft.aa.AaInstaller
import app.ft.aa.AaHeadUnitService
import app.ft.ui.components.SystemReportHelp
import app.ft.ui.components.FitText
import app.ft.ui.components.Stepper
import app.ft.ui.components.StepState
import app.ft.ui.components.StepMark
import app.ft.ui.components.AaStart
import app.ft.ui.components.rememberRootGranted
import app.ft.core.RootPrep
import app.ft.ui.components.rememberAaServerOn
import app.ft.ui.components.StepItem
import app.ft.carlife.CarLifeService
import app.ft.carlife.CarLifeHotspot
import app.ft.carlife.CarLifeHotspotStatus
import app.ft.core.CarConnection
import app.ft.core.CarProtocol
import app.ft.iccoa.IccoaService
import app.ft.projection.CarControls
import app.ft.media.CarPlayer
import app.ft.core.CarAssistantPanel
import app.ft.ui.car.CarStyles
import app.ft.ui.components.rememberCarProtocol
import app.ft.ui.components.CarProtocolSetting
import app.ft.ui.components.BluetoothCallsSetting
import app.ft.carlife.CarLifeSession
import app.ft.carlife.CarState
import androidx.compose.ui.res.stringResource
import app.ft.R

/**
 * Summarized connection status for [StatusCard], where [level] drives the card's color semantics:
 * `0` = off, `1` = starting/waiting, `2` = connecting, `3` = connected/projecting.
 */
private data class Status(val title: String, val detail: String, val level: Int)

/**
 * Primary home dashboard for managing the active car profile, connection state and transport
 * (CarLife USB / Wi-Fi Direct / Hotspot, or ICCOA), missing system permissions, and Android Auto
 * launch/server preferences.
 */
@Composable
fun HomeScreen(pad: PaddingValues, onOpenAccessibility: () -> Unit, onOpenOverlay: () -> Unit, onOpenAaSetup: () -> Unit, onOpenConnectionSettings: () -> Unit, onOpenCars: () -> Unit = {}, iccoaConnectionActions: IccoaConnectionActions? = null) {
    val modern = LocalModernPhoneUi.current
    val context = LocalContext.current
    val app = FTApp.instance
    val prefs = app.prefs
    val profiles by app.cars.state.collectAsState()
    val activeCar = profiles.profiles.firstOrNull { it.id == profiles.activeId }
    val iccoa = rememberCarProtocol() == CarProtocol.ICCOA
    val iccoaActions = if (iccoa) iccoaConnectionActions ?: rememberIccoaConnectionActions() else null
    var iccoaShowAll by rememberSaveable { mutableStateOf(false) }
    val iccoaState by IccoaService.state.collectAsState()
    val screenState by CarControls.state.collectAsState()
    val car by CarLifeService.state.collectAsState()
    val disconnectHelp by AaHeadUnitService.disconnectHelpPending.collectAsState()
    var systemHelp by rememberSaveable { mutableStateOf(false) }
    if (systemHelp) SystemReportHelp(onDismiss = { systemHelp = false })
    var autoConnect by remember(prefs) { mutableStateOf(prefs.autoConnect) }
    var localHotspot by remember(prefs) { mutableStateOf(prefs.carLifeLocalHotspot) }
    var linkedCar by remember(prefs) { mutableStateOf(prefs.carLifeHotspotBluetoothAddress) }
    var aaAuto by remember(prefs) { mutableStateOf(prefs.aaAutoStart) }
    var aaOnly by remember(prefs) { mutableStateOf(prefs.aaOnly) }
    DisposableEffect(prefs) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == "autoConnect") autoConnect = prefs.autoConnect
            if (key == null || key == "carLifeLocalHotspot") localHotspot = prefs.carLifeLocalHotspot
            if (key == null || key == "carLifeHotspotBluetoothAddress") linkedCar = prefs.carLifeHotspotBluetoothAddress
            if (key == null || key == "aaAutoStart") aaAuto = prefs.aaAutoStart
            if (key == null || key == "aaOnly") aaOnly = prefs.aaOnly
        }
        prefs.registerListener(listener)
        onDispose { prefs.unregisterListener(listener) }
    }
    var linkMode by remember(prefs) { mutableIntStateOf(prefs.linkMode) }
    var resumed by remember { mutableIntStateOf(0) }
    // Bump `resumed` on each resume and root-prep update to re-read system permissions and packages.
    LifecycleResumeEffect(Unit) {
        resumed++
        onPauseOrDispose { }
    }
    LaunchedEffect(Unit) { RootPrep.revision.collect { resumed++ } }
    val radios = rememberRadios(context, resumed)
    val touchOn = remember(resumed) { FTTouchService.enabled }
    val openTouchSettings = rememberAccessibilityConsent(AccessibilityUse.TOUCH) {
        val component = ComponentName(context, FTTouchService::class.java)
        val detail = Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS")
            .putExtra(Intent.EXTRA_COMPONENT_NAME, component.flattenToString())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { context.startActivity(detail) }.isFailure) onOpenAccessibility()
    }
    val starterOn = remember(resumed) { AaSwitch.isStarterServiceEnabled(context) }
    val rootGranted = rememberRootGranted()
    val needsStarter = !rootGranted
    val openStarterSettings = rememberAccessibilityConsent(AccessibilityUse.AA_STARTER) {
        AaSwitch.openAccessibilitySettings(context)
    }
    val conflictingPackage = remember(resumed) { DuplicateAppHelper.findConflictingPackage(context) }
    val overlayOn = remember(resumed) { Settings.canDrawOverlays(context) }
    val backgroundOn = remember(resumed) { (context.getSystemService(android.content.Context.POWER_SERVICE) as? android.os.PowerManager)?.isIgnoringBatteryOptimizations(context.packageName) != false }
    val hasMissingPermissions = !touchOn || (needsStarter && !starterOn) || !overlayOn || !backgroundOn
    val aaOwnCopy = remember(resumed) { AaInstaller.weInstalledIt(context) }
    val aaInstalled = remember(resumed) { AaInstaller.installed(context) }

    val on = (if (iccoa) iccoaState.running else car.running) || autoConnect
    // Live USB attachment overrides hotspot/direct selection visually until disconnected.
    val cable = car.usb || linkMode == 2
    val direct = !cable && linkMode == 1
    val localHotspotSupported = CarLifeHotspot.supported()
    val useLocalHotspot = localHotspotSupported && localHotspot
    // `running` indicates the active CarLife service matches the currently displayed link mode.
    val running = car.running && if (cable) car.usb else !car.usb && car.direct == direct
    val session = car.session
    val connected = if (iccoa) iccoaState.connected else session !is CarLifeSession.State.Idle
    val projecting = if (iccoa) connected && screenState.via == "ICCOA" && screenState.phase == CarControls.Phase.PROJECTING else session is CarLifeSession.State.Projecting
    val way = stringResource(
        when {
            car.usb -> R.string.home_way_usb
            car.running -> if (car.direct) R.string.home_way_direct else R.string.home_way_hotspot
            else -> when (linkMode) { 1 -> R.string.home_way_direct; 2 -> R.string.home_way_usb; else -> R.string.home_way_hotspot }
        }
    )
    val status = when {
        projecting -> Status(
            stringResource(R.string.home_status_connected),
            stringResource(
                when {
                    (if (iccoa) screenState.aaOverlay else car.aaOverlay) -> R.string.home_detail_aa
                    (if (iccoa) screenState.mirroring else car.mirroring) -> R.string.home_detail_app
                    !iccoa && car.usb -> R.string.home_detail_ft_usb
                    else -> R.string.home_detail_ft
                }
            ),
            3
        )
        iccoa -> when {
            connected -> Status(stringResource(R.string.home_status_connected), iccoaState.status, 3)
            iccoaState.connecting -> Status(stringResource(R.string.home_status_connecting), iccoaState.status, 2)
            iccoaState.running -> Status(stringResource(R.string.home_status_waiting), iccoaState.status.ifBlank { stringResource(R.string.iccoa_home_setup) }, 1)
            on -> Status(stringResource(R.string.home_status_starting), iccoaState.status.ifBlank { stringResource(R.string.iccoa_home_setup) }, 1)
            else -> Status(stringResource(R.string.home_status_off), stringResource(R.string.home_detail_off), 0)
        }
        connected -> Status(stringResource(R.string.home_status_connecting), stringResource(if (car.usb) R.string.home_detail_starting_usb else R.string.home_detail_starting), 2)
        car.running -> Status(stringResource(R.string.home_status_waiting), way, 1)
        on -> Status(stringResource(R.string.home_status_starting), way, 1)
        else -> Status(stringResource(R.string.home_status_off), stringResource(R.string.home_detail_off), 0)
    }
    val aaPreparation = if (iccoa) iccoaState.aaPreparation else car.aaPreparation

    fun pickMode(value: Int) {
        if (value == linkMode) return
        linkMode = value
        app.prefs.linkMode = value
        if (car.running) CarConnection.startAuto(context)
    }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = pad.calculateTopPadding() + 12.dp, bottom = pad.calculateBottomPadding() + 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(onClick = onOpenCars, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                    Text(stringResource(R.string.cars_selected), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    Text(if (activeCar?.id == CarProfiles.LEGACY_ID && activeCar.name == CarProfiles.DEFAULT_NAME)
                        stringResource(R.string.cars_my_car) else activeCar?.name.orEmpty(), style = MaterialTheme.typography.titleMedium)
                }
            }
        }
        item {
            StatusCard(status, on) { want ->
                if (!want) CarConnection.switchOffFromHome(context)
                else if (iccoaActions != null) iccoaActions.start(false)
                else CarConnection.switchOn(context)
            }
        }

        if (iccoa && activeCar != null) item(key = "touch-calibration") {
            TouchCalibrationCard(activeCar, projecting, screenState.aaOverlay || screenState.mirroring)
        }

        if (conflictingPackage != null) item {
            DuplicateAppCard(conflictingPackage) {
                DuplicateAppHelper.requestUninstall(context, conflictingPackage)
            }
        }

        if (hasMissingPermissions) item {
            Section(stringResource(R.string.home_finish_setup)) {
                Text(
                    stringResource(R.string.home_finish_setup_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(4.dp))
                if (needsStarter) {
                    Check(stringResource(R.string.check_starter), starterOn, openStarterSettings)
                }
                Check(stringResource(R.string.check_touch), touchOn, openTouchSettings)
                Check(stringResource(R.string.check_overlay), overlayOn, onOpenOverlay)
                Check(stringResource(R.string.check_background), backgroundOn) { Fixes.open(context, Fixes.background(context)) }
                if (android.os.Build.VERSION.SDK_INT >= 33 && (!touchOn || (needsStarter && !starterOn))) {
                    RestrictedSettingsHelp()
                }
            }
        }

        if (on && aaPreparation != null) item {
            Text(stringResource(aaPreparation.message), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 8.dp))
        }

        if (iccoa) item {
            BluetoothCallsSetting(prominent = true, projectionConnected = connected)
        }

        if (disconnectHelp) item {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.report_disconnect_title), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.report_disconnect_detail), style = MaterialTheme.typography.bodyMedium)
                    TextButton(onClick = {
                        AaHeadUnitService.dismissDisconnectHelp()
                        systemHelp = true
                    }) { Text(stringResource(R.string.report_system_action)) }
                    TextButton(onClick = { AaHeadUnitService.dismissDisconnectHelp() }) {
                        Text(stringResource(R.string.report_system_close))
                    }
                }
            }
        }

        item {
            Section(stringResource(R.string.home_connection)) {
                CarProtocolSetting()
                if (iccoa) {
                    Spacer(Modifier.height(12.dp))
                    IccoaConnectionControls(iccoaState, checkNotNull(iccoaActions), wifiEnabled = radios.wifi)
                } else {
                    key(LocalLayoutDirection.current) {
                        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                            listOf(0 to stringResource(R.string.mode_hotspot), 1 to stringResource(R.string.mode_direct), 2 to stringResource(R.string.mode_usb)).forEachIndexed { i, (value, label) ->
                                SegmentedButton(
                                    selected = linkMode == value,
                                    onClick = { pickMode(value) },
                                    shape = SegmentedButtonDefaults.itemShape(i, 3)
                                ) { FitText(label) }
                            }
                        }
                    }
                    if (direct && !radios.wifi && !connected) {
                        Notice(stringResource(R.string.connection_wifi_off), stringResource(R.string.connection_wifi_settings)) {
                            Fixes.open(context, Fixes.wifi())
                        }
                    }
                    if (!direct && !cable) {
                        Spacer(Modifier.height(8.dp))
                        HotspotControls(
                            localSupported = localHotspotSupported,
                            wifiAllowed = radios.wifiAllowed,
                            useLocal = useLocalHotspot,
                            status = car.localHotspot,
                            onLinkCar = onOpenConnectionSettings.takeUnless {
                                remember(context, linkedCar, resumed) { CarLifeHotspot.hasAssociation(context, linkedCar) }
                            },
                            onSelect = { useLocal ->
                                if (localHotspot != useLocal) {
                                    localHotspot = useLocal
                                    prefs.carLifeLocalHotspot = useLocal
                                    if (car.running) CarConnection.startAuto(context)
                                }
                            },
                            onStart = { CarConnection.switchOn(context, startLocalHotspot = true) }
                        )
                    }
                    Spacer(Modifier.height(16.dp))
                    AnimatedContent(targetState = if (cable) 2 else if (direct) 1 else 0, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "steps") { mode ->
                        val steps = when (mode) {
                            2 -> usbSteps(running, connected, projecting)
                            1 -> directSteps(context, radios, car, running, connected, projecting)
                            else -> hotspotSteps(context, radios, running, connected, projecting, car.hotspotClients, useLocalHotspot, car.localHotspot)
                        }
                        Stepper(steps, running)
                    }
                    if (car.usb && linkMode != 2) {
                        Text(
                            stringResource(R.string.home_usb_takes_over, stringResource(if (linkMode == 1) R.string.mode_direct else R.string.mode_hotspot)),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp)
                        )
                    }
                    AnimatedVisibility(visible = car.blocked != 0 && !connected) {
                        val baidu = remember(car.blocked) { runCatching { context.packageManager.getPackageInfo("com.baidu.carlife", 0); true }.getOrDefault(false) }
                        if (car.blocked == 0) Unit
                        else if (baidu) Notice(stringResource(car.blocked), stringResource(R.string.action_open)) {
                            runCatching {
                                context.startActivity(android.content.Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:com.baidu.carlife")).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                            }
                        } else Notice(stringResource(car.blocked))
                    }
                    if (direct && running && !connected && !car.wifiDirect && car.joinTimedOutSeconds > 0) {
                        Notice(
                            stringResource(R.string.car_join_timeout_error, car.joinTimedOutSeconds),
                            stringResource(R.string.car_join_timeout_action),
                            onOpenConnectionSettings
                        )
                    }
                    val refused = car.refused
                    AnimatedVisibility(visible = refused != 0 && !connected && !cable) {
                        if (refused != 0) Notice(stringResource(refused), stringResource(R.string.home_use_mode, stringResource(if (direct) R.string.mode_hotspot else R.string.mode_direct))) { pickMode(if (direct) 0 else 1) }
                    }
                    if (direct && running && !connected) {
                        FilledTonalButton(
                            onClick = { CarLifeService.tryAgain() },
                            modifier = Modifier.fillMaxWidth().padding(top = 12.dp)
                        ) {
                            Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.home_try_again))
                        }
                    }
                }
            }
        }

        if (iccoa) {
            item {
                androidx.compose.material3.TextButton(onClick = { iccoaShowAll = !iccoaShowAll }) {
                    Text(stringResource(if (iccoaShowAll) R.string.iccoa_msg_carlink_only else R.string.iccoa_msg_show_all))
                }
            }
            iccoaDevices(iccoaState, showAll = iccoaShowAll, wifiEnabled = radios.wifi)
        }

        item {
            Section(stringResource(R.string.settings_aa_title)) {
                if (!aaInstalled) {
                    Text(
                        stringResource(R.string.home_aa_missing),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    TextButton(onClick = onOpenAaSetup, contentPadding = PaddingValues(horizontal = 0.dp)) { Text(stringResource(R.string.home_aa_open_settings)) }
                }
                if (aaInstalled) {
                    if (!rememberRootGranted()) {
                        AaStart(rememberAaServerOn(), aaOwnCopy)
                        Spacer(Modifier.height(8.dp))
                    }
                    SwitchRow(stringResource(R.string.home_aa_start_with_car), aaOnly || aaAuto, enabled = !aaOnly) {
                        prefs.aaAutoStart = it
                    }
                }
                SwitchRow(
                    title = stringResource(R.string.home_aa_only),
                    checked = aaOnly,
                    description = stringResource(R.string.home_aa_only_description)
                ) { enabled ->
                    prefs.aaOnly = enabled
                    if (enabled) {
                        CarPlayer.stop()
                        CarAssistantPanel.state.value?.let(CarAssistantPanel::dismiss)
                        if (screenState.waitingForShare && !screenState.shareForSound) CarControls.cancelShareWait()
                        if (screenState.mirroring) CarControls.stopMirror()
                        if (projecting && !screenState.aaOverlay) CarControls.startAa()
                    }
                    CarStyles.reload()
                }
                if (aaInstalled) {
                    FilledTonalButton(
                        onClick = { CarControls.startAa() },
                        enabled = projecting,
                        modifier = Modifier.fillMaxWidth().padding(top = 12.dp)
                    ) { Text(stringResource(R.string.home_aa_start), maxLines = 1) }
                    if (!projecting) {
                        Text(
                            stringResource(if (on) R.string.home_aa_works_once else R.string.home_aa_turn_on_first),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun usbSteps(running: Boolean, connected: Boolean, projecting: Boolean) = listOf(
    StepItem(stringResource(R.string.step_cable), connected, hint = if (running) stringResource(R.string.step_cable_hint) else null),
    StepItem(stringResource(R.string.step_on_car_screen), projecting, hint = if (connected) stringResource(R.string.step_starting_picture) else null, confirmsEarlierSteps = true)
)

@Composable
private fun HotspotControls(
    localSupported: Boolean,
    wifiAllowed: Boolean,
    useLocal: Boolean,
    status: CarLifeHotspotStatus,
    onLinkCar: (() -> Unit)?,
    onSelect: (Boolean) -> Unit,
    onStart: () -> Unit
) {
    val context = LocalContext.current
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        SegmentedButton(selected = !useLocal, onClick = { onSelect(false) }, shape = SegmentedButtonDefaults.itemShape(0, 2)) {
            FitText(stringResource(R.string.hotspot_system))
        }
        SegmentedButton(selected = useLocal, enabled = localSupported, onClick = { onSelect(true) }, shape = SegmentedButtonDefaults.itemShape(1, 2)) {
            FitText(stringResource(R.string.hotspot_local))
        }
    }
    Text(stringResource(R.string.hotspot_local_version), style = MaterialTheme.typography.bodySmall)
    if (useLocal) {
        Text(
            text = stringResource(R.string.hotspot_local_help),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(top = 4.dp)
        )
        onLinkCar?.let { TextButton(onClick = it) { Text(stringResource(R.string.car_bt_companion_bind)) } }
        if (!wifiAllowed) {
            Text(stringResource(R.string.car_bt_companion_permission), style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { Fixes.open(context, Fixes.appSettings(context)) }) {
                Text(stringResource(R.string.action_allow))
            }
            return
        }
        when (status) {
            CarLifeHotspotStatus.READY -> {
                val passphrase = remember(context) { CarLifeHotspot.passphrase(context) }
                Text(stringResource(R.string.hotspot_local_credentials, CarLifeHotspot.SSID, passphrase), style = MaterialTheme.typography.bodyMedium)
            }
            CarLifeHotspotStatus.STARTING -> Text(stringResource(R.string.hotspot_local_starting), style = MaterialTheme.typography.bodyMedium)
            else -> {
                if (status == CarLifeHotspotStatus.FAILED) {
                    Text(stringResource(R.string.hotspot_local_failed), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                if (status == CarLifeHotspotStatus.EXISTING_HOTSPOT) {
                    Text(stringResource(R.string.hotspot_local_existing), style = MaterialTheme.typography.bodySmall)
                }
                TextButton(onClick = onStart) { Text(stringResource(R.string.hotspot_local_start)) }
            }
        }
    }
}

@Composable
private fun hotspotSteps(
    context: android.content.Context,
    radios: Radios,
    running: Boolean,
    connected: Boolean,
    projecting: Boolean,
    clients: List<String>?,
    useLocal: Boolean,
    localStatus: CarLifeHotspotStatus
) = listOf(
    StepItem(
        stringResource(R.string.step_hotspot_on),
        radios.hotspot || localStatus == CarLifeHotspotStatus.READY || !clients.isNullOrEmpty(),
        action = if (useLocal) null else stringResource(R.string.action_turn_on),
        onAction = { Fixes.openHotspot(context) }
    ),
    StepItem(
        stringResource(R.string.step_car_connected),
        connected,
        confirmsEarlierSteps = true,
        hint = when {
            !running -> null
            !clients.isNullOrEmpty() -> stringResource(R.string.step_hotspot_joined, clients.joinToString())
            else -> stringResource(R.string.step_hotspot_join)
        }
    ),
    StepItem(stringResource(R.string.step_on_car_screen), projecting, hint = if (connected) stringResource(R.string.step_starting_picture) else null, confirmsEarlierSteps = true)
)

@Composable
private fun directSteps(
    context: android.content.Context,
    radios: Radios,
    car: CarState,
    running: Boolean,
    connected: Boolean,
    projecting: Boolean
): List<StepItem> {
    val bluetooth = when {
        !radios.nearby -> StepItem(stringResource(R.string.step_bluetooth_on), false, hint = stringResource(R.string.step_allow_nearby), action = stringResource(R.string.action_allow), onAction = { Fixes.open(context, Fixes.appSettings(context)) })
        else -> StepItem(stringResource(R.string.step_bluetooth_on), radios.bluetooth, action = stringResource(R.string.action_turn_on), onAction = { Fixes.open(context, Fixes.bluetooth(context)) })
    }
    val wifi = when {
        !radios.wifi -> StepItem(stringResource(R.string.step_wifi_on), false)
        !radios.wifiAllowed -> StepItem(stringResource(R.string.step_wifi_on), false, hint = stringResource(R.string.step_allow_nearby), action = stringResource(R.string.action_allow), onAction = { Fixes.open(context, Fixes.appSettings(context)) })
        !radios.location -> StepItem(stringResource(R.string.step_wifi_on), false, hint = stringResource(R.string.step_wifi_needs_location), action = stringResource(R.string.action_turn_on), onAction = { Fixes.open(context, Fixes.location()) })
        else -> StepItem(stringResource(R.string.step_wifi_on), true)
    }
    val carFound = car.carFound || car.wifiDirect
    return listOf(
        bluetooth,
        wifi,
        StepItem(
            stringResource(if (carFound) R.string.step_car_found else R.string.tile_looking),
            carFound,
            hint = when {
                !running -> null
                car.carWifiRecoveryNeeded -> stringResource(R.string.step_car_wifi_recovery)
                else -> car.carWifi?.let { stringResource(R.string.step_joining, it) } ?: stringResource(R.string.step_waiting_bt)
            }
        ),
        StepItem(
            stringResource(R.string.step_wifi_direct_connected),
            car.wifiDirect,
            // A P2P interface can have an IP while CarLife is still waiting for Bluetooth.
            confirmsEarlierSteps = connected,
            hint = when {
                !running || car.wifiDirect -> null
                car.carWifiRecoveryNeeded -> stringResource(R.string.step_car_wifi_recovery)
                else -> car.carWifi?.let { stringResource(R.string.step_joining, it) } ?: stringResource(R.string.step_asking_car)
            }
        ),
        StepItem(
            stringResource(R.string.step_on_car_screen),
            projecting,
            confirmsEarlierSteps = true,
            hint = when {
                connected -> stringResource(R.string.step_starting_picture)
                running && car.wifiDirect -> stringResource(R.string.step_waiting_car_connect)
                else -> null
            }
        )
    )
}


@Composable
private fun StatusCard(status: Status, checked: Boolean, onToggle: (Boolean) -> Unit) {
    if (!LocalModernPhoneUi.current) {
        ClassicStatusCard(status, checked, onToggle)
        return
    }
    val scheme = MaterialTheme.colorScheme
    val container by animateColorAsState(
        when (status.level) { 3 -> scheme.primaryContainer; 2 -> scheme.secondaryContainer; 1 -> scheme.tertiaryContainer; else -> scheme.surfaceContainerHigh },
        label = "status"
    )
    val content by animateColorAsState(
        when (status.level) { 3 -> scheme.onPrimaryContainer; 2 -> scheme.onSecondaryContainer; 1 -> scheme.onTertiaryContainer; else -> scheme.onSurface },
        label = "statusText"
    )
    val dot by animateColorAsState(
        when (status.level) { 3 -> scheme.primary; 2 -> scheme.secondary; 1 -> scheme.tertiary; else -> scheme.outline },
        label = "dot"
    )
    Card(shape = RoundedCornerShape(28.dp), colors = CardDefaults.cardColors(containerColor = container, contentColor = content)) {
        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Surface(shape = RoundedCornerShape(16.dp), color = content.copy(alpha = 0.08f), contentColor = content) {
                    Icon(CarIcons.Phone, contentDescription = null, modifier = Modifier.padding(12.dp).size(28.dp))
                }
                Spacer(Modifier.weight(1f))
                Switch(checked = checked, onCheckedChange = onToggle)
            }
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(dot))
                    Spacer(Modifier.width(8.dp))
                    Text(status.title, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                }
                Text(status.detail, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 4.dp))
            }
        }
    }
}

@Composable
private fun Notice(text: String, action: String? = null, onAction: () -> Unit = {}) {
    val scheme = MaterialTheme.colorScheme
    Surface(color = scheme.errorContainer, contentColor = scheme.onErrorContainer, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
        Column(Modifier.padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = if (action == null) 12.dp else 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Warning, contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(10.dp))
                Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            }
            if (action != null) TextButton(onClick = onAction, modifier = Modifier.align(Alignment.End)) {
                Text(action, color = scheme.onErrorContainer, textAlign = TextAlign.Center)
            }
        }
    }
}

@Composable
private fun Check(title: String, granted: Boolean, onGrant: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val stacked = maxWidth < 288.dp * LocalDensity.current.fontScale
        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min = if (stacked) 40.dp else 48.dp), verticalAlignment = Alignment.CenterVertically) {
                StepMark(0, if (granted) StepState.DONE else StepState.LATER, working = false)
                Spacer(Modifier.width(12.dp))
                Text(title, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f).padding(end = 8.dp))
                if (!stacked) {
                    if (granted) Text(stringResource(R.string.state_done), style = MaterialTheme.typography.labelLarge, color = scheme.primary)
                    else GrantButton(onGrant)
                }
            }
            if (stacked && !granted) GrantButton(onGrant, Modifier.align(Alignment.End))
        }
    }
}

@Composable
private fun GrantButton(onGrant: () -> Unit, modifier: Modifier = Modifier) {
    FilledTonalButton(onClick = onGrant, modifier = modifier, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
        Text(stringResource(R.string.action_allow), textAlign = TextAlign.Center)
    }
}

@Composable
private fun SwitchRow(
    title: String,
    checked: Boolean,
    enabled: Boolean = true,
    description: String? = null,
    onChange: (Boolean) -> Unit
) {
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            Spacer(Modifier.width(12.dp))
            Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
        }
        if (description != null) {
            Text(
                description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 8.dp)
            )
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    if (!LocalModernPhoneUi.current) {
        ClassicSection(title, content)
        return
    }
    Column(Modifier.fillMaxWidth()) {
        Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp, top = 8.dp, bottom = 8.dp))
        Card(shape = RoundedCornerShape(24.dp), colors = CardDefaults.cardColors(containerColor = app.ft.ui.theme.sectionCardColor())) {
            Column(Modifier.fillMaxWidth().padding(16.dp), content = content)
        }
    }
}

@Composable
private fun ClassicStatusCard(status: Status, checked: Boolean, onToggle: (Boolean) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val container by animateColorAsState(
        when (status.level) { 3 -> scheme.primaryContainer; 2 -> scheme.secondaryContainer; 1 -> scheme.tertiaryContainer; else -> scheme.surfaceContainerHigh },
        label = "status"
    )
    val content by animateColorAsState(
        when (status.level) { 3 -> scheme.onPrimaryContainer; 2 -> scheme.onSecondaryContainer; 1 -> scheme.onTertiaryContainer; else -> scheme.onSurface },
        label = "statusText"
    )
    val dot by animateColorAsState(
        when (status.level) { 3 -> scheme.primary; 2 -> scheme.secondary; 1 -> scheme.tertiary; else -> scheme.outline },
        label = "dot"
    )
    Card(shape = RoundedCornerShape(28.dp), colors = CardDefaults.cardColors(containerColor = container, contentColor = content)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 20.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(12.dp).clip(CircleShape).background(dot))
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(status.title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text(status.detail, style = MaterialTheme.typography.bodyMedium)
            }
            Spacer(Modifier.width(12.dp))
            Switch(checked = checked, onCheckedChange = onToggle)
        }
    }
}

@Composable
private fun ClassicSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Card(shape = RoundedCornerShape(24.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 16.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(bottom = 12.dp))
            content()
        }
    }
}

@Composable
private fun DuplicateAppCard(packageName: String, onUninstall: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Card(
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = scheme.errorContainer, contentColor = scheme.onErrorContainer),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Warning, contentDescription = null, tint = scheme.error, modifier = Modifier.size(24.dp))
                Spacer(Modifier.width(10.dp))
                Text(
                    stringResource(R.string.duplicate_app_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = scheme.onErrorContainer
                )
            }
            Text(
                stringResource(R.string.duplicate_app_body, packageName),
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onErrorContainer
            )
            FilledTonalButton(
                onClick = onUninstall,
                colors = androidx.compose.material3.ButtonDefaults.filledTonalButtonColors(
                    containerColor = scheme.error,
                    contentColor = scheme.onError
                ),
                modifier = Modifier.align(Alignment.End)
            ) {
                Text(stringResource(R.string.duplicate_app_uninstall))
            }
        }
    }
}
