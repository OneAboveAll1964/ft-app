package app.ft.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.clickable
import app.ft.ui.components.InkText
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Card
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import app.ft.ui.car.CarIcons
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.material3.TextButton
import androidx.compose.material3.Icon
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.Icons
import androidx.compose.foundation.layout.size
import androidx.compose.material3.FilterChip
import app.ft.ui.cars.title
import app.ft.ui.cars.displayName
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.ft.FTApp
import android.app.AppOpsManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Surface
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.ft.carlife.QuietShare
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import app.ft.carlife.JoinWatch
import app.ft.carlife.GearAction
import app.ft.carlife.WheelAction
import app.ft.ui.components.AaMissing
import app.ft.ui.components.AaStart
import app.ft.ui.components.rememberRootGranted
import app.ft.ui.components.rememberAaServerOn
import app.ft.ui.components.rememberAaStarterEnabled
import app.ft.ui.components.Option
import app.ft.ui.components.PickSetting
import app.ft.ui.car.CarStyles
import app.ft.aa.AaInstaller
import app.ft.aa.AaSwitch
import app.ft.aa.AaStarterAccessibilityService
import app.ft.core.CarAudioBus
import app.ft.core.CarVoiceAssistant
import app.ft.core.Links
import app.ft.core.MusicBufferHistory
import app.ft.core.Prefs
import app.ft.core.VoiceAssistant
import app.ft.core.CarProtocol
import app.ft.ui.components.rememberCarProtocol
import app.ft.ui.components.CarProtocolSetting
import app.ft.ui.components.example
import app.ft.ui.components.BluetoothCallsSetting
import app.ft.projection.VideoPlans
import app.ft.projection.VideoPlan
import app.ft.projection.VideoProfile
import app.ft.carlife.CarLifeService
import app.ft.carlife.CarLifeSession
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.annotation.StringRes
import androidx.compose.ui.res.stringResource
import app.ft.R
import app.ft.ui.components.DisclosureArrow
import app.ft.ui.components.disclosure

/** Top-level destinations in the Settings navigation hierarchy. */
enum class SettingsPage(@StringRes val title: Int, @StringRes val about: Int, val showsProfile: Boolean = false, private val carLifeOnly: Boolean = false) {
    NEW_CAR_DEFAULTS(R.string.settings_car_defaults, R.string.settings_car_defaults_about),
    LOOK(R.string.settings_look_title, R.string.settings_look_about),
    AA_SETUP(R.string.settings_aa_setup_title, R.string.aa_server_option),
    ADVANCED(R.string.settings_advanced_title, R.string.settings_diagnostics_about),
    BACKUP(R.string.settings_backup_title, R.string.backup_about),
    ABOUT(R.string.settings_about_title, R.string.settings_about_about),
    CALLS(R.string.bluetooth_calls_title, R.string.car_bt_reconnect, true),
    CAR(R.string.settings_car_title, R.string.settings_car_about, true),
    CONTROLS(R.string.settings_controls, R.string.controls_about, true, true),
    PICTURE(R.string.settings_picture_title, R.string.settings_picture_about, true),
    SOUND(R.string.settings_sound_title, R.string.settings_sound_about, true),
    CAR_SCREEN(R.string.settings_car_screen_title, R.string.settings_car_screen_about, true),
    ANDROID_AUTO(R.string.settings_aa_title, R.string.settings_aa_about, true),
    SUPERCAST(R.string.settings_supercast_title, R.string.settings_supercast_about, true),
    PORTS(R.string.settings_ports_title, R.string.settings_advanced_about, true, true),
    CAR_BACKUP(R.string.settings_backup_title, R.string.settings_backup_about, true);

    companion object {
        fun forVehicle(protocol: CarProtocol) = entries.filter {
            it.showsProfile && (!it.carLifeOnly || protocol == CarProtocol.CARLIFE)
        }
    }
}

private fun SettingsPage.icon(): ImageVector = when (this) {
    SettingsPage.NEW_CAR_DEFAULTS -> CarIcons.Car
    SettingsPage.LOOK -> CarIcons.Tune
    SettingsPage.CAR_SCREEN -> CarIcons.Apps
    SettingsPage.PICTURE -> CarIcons.Tune
    SettingsPage.SOUND -> CarIcons.Music
    SettingsPage.CONTROLS -> CarIcons.Car
    SettingsPage.CALLS, SettingsPage.CAR -> Icons.Filled.Share
    SettingsPage.AA_SETUP, SettingsPage.ANDROID_AUTO -> CarIcons.AndroidAuto
    SettingsPage.SUPERCAST -> CarIcons.Apps
    SettingsPage.PORTS, SettingsPage.ADVANCED -> Icons.Filled.Build
    SettingsPage.CAR_BACKUP, SettingsPage.BACKUP -> Icons.Filled.Share
    SettingsPage.ABOUT -> Icons.Filled.Info
}

/**
 * Root settings screen. Renders either the categorized settings index when [page] is null,
 * the Car Screen customizer with a sticky live preview header, or the selected sub-page.
 */
@Composable
fun SettingsScreen(pad: PaddingValues, page: SettingsPage?, vehicleScope: Boolean, onScope: (Boolean) -> Unit, onOpen: (SettingsPage) -> Unit) {
    val context = LocalContext.current
    val defaults = FTApp.instance.cars.newCarDefaults
    var defaultProtocol by remember(defaults) { mutableStateOf(defaults.carProtocol) }
    val protocol = rememberCarProtocol()
    val profiles by FTApp.instance.cars.state.collectAsStateWithLifecycle()
    val vehicle = profiles.profiles.firstOrNull { it.id == profiles.activeId }
    var query by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    val carPage = page == SettingsPage.CAR_SCREEN
    val preview = rememberCarPreviewState()
    val list = remember(page) { LazyListState() }
    val pinned by remember(list) { derivedStateOf { list.firstVisibleItemIndex > 0 || list.firstVisibleItemScrollOffset > 0 } }
    LazyColumn(
        // Apply top scaffold padding on the container for CAR_SCREEN so the sticky preview pins right below the top bar.
        if (carPage) Modifier.fillMaxSize().padding(top = pad.calculateTopPadding()) else Modifier.fillMaxSize(),
        state = list,
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = if (carPage) 12.dp else pad.calculateTopPadding() + 12.dp,
            bottom = pad.calculateBottomPadding() + 24.dp
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        when {
            page == null -> {
                item {
                    OutlinedTextField(query, { query = it }, singleLine = true,
                        modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(28.dp),
                        placeholder = { Text(stringResource(R.string.ui_search)) },
                        trailingIcon = { if (query.isNotEmpty()) androidx.compose.material3.IconButton(onClick = { query = "" }) { Icon(Icons.Filled.Close, stringResource(R.string.cd_clear_log)) } })
                }
                val byCar = vehicleScope && vehicle != null
                if (query.isBlank()) item {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (vehicle != null) FilterChip(selected = byCar, onClick = { onScope(true) },
                            label = { Text(stringResource(R.string.ui_car)) })
                        FilterChip(selected = !byCar, onClick = { onScope(false) },
                            label = { Text(stringResource(R.string.settings_general)) })
                    }
                    Text(if (byCar) stringResource(R.string.ui_current, vehicle.displayName()) else stringResource(R.string.ui_all),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                }
                val sections = listOf(
                    R.string.ui_connect to listOf(SettingsPage.CAR, SettingsPage.CALLS, SettingsPage.ANDROID_AUTO),
                    R.string.ui_display to listOf(SettingsPage.CAR_SCREEN, SettingsPage.PICTURE, SettingsPage.SOUND, SettingsPage.CONTROLS, SettingsPage.SUPERCAST, SettingsPage.CAR_BACKUP),
                    R.string.ui_app to listOf(SettingsPage.LOOK, SettingsPage.NEW_CAR_DEFAULTS, SettingsPage.AA_SETUP, SettingsPage.ABOUT),
                    R.string.ui_data to listOf(SettingsPage.BACKUP, SettingsPage.ADVANCED)
                )
                var found = false
                for ((heading, pages) in sections) {
                    val filtered = pages.filter { p ->
                        (if (p.showsProfile) vehicle != null && p in SettingsPage.forVehicle(protocol)
                        else p != SettingsPage.ABOUT || app.ft.BuildConfig.PLAY) &&
                        if (query.isBlank()) byCar == p.showsProfile
                        else (context.getString(p.title) + " " + context.getString(p.about) + " " + p.keywords(context, protocol)).contains(query.trim(), true)
                    }
                    if (filtered.isEmpty()) continue
                    found = true
                    item {
                        Text(stringResource(heading), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(start = 6.dp, bottom = 6.dp))
                        Card(shape = RoundedCornerShape(24.dp), colors = CardDefaults.cardColors(containerColor = app.ft.ui.theme.sectionCardColor())) {
                            filtered.forEachIndexed { index, p ->
                                PageButton(p) { onOpen(p) }
                                if (index < filtered.lastIndex) HorizontalDivider(modifier = Modifier.padding(start = 60.dp, end = 16.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                            }
                        }
                    }
                }
                if (!found) item { Text(stringResource(R.string.ui_empty)) }
                item { MadeBy() }
            }
            page == SettingsPage.NEW_CAR_DEFAULTS -> {
                item {
                    Group {
                        Text(stringResource(R.string.settings_car_defaults_about), style = MaterialTheme.typography.bodyMedium)
                        TemplateSectionTitle(R.string.cars_connection)
                        PickSetting(
                            stringResource(R.string.cars_protocol),
                            CarProtocol.entries.map { Option(stringResource(it.title), it.example()) },
                            CarProtocol.entries.indexOf(defaultProtocol)
                        ) { index ->
                            defaultProtocol = CarProtocol.entries[index]
                            defaults.carProtocol = defaultProtocol
                        }
                        if (defaultProtocol == CarProtocol.CARLIFE) {
                            var mode by remember { mutableIntStateOf(defaults.linkMode) }
                            PickSetting(
                                stringResource(R.string.cars_transport),
                                (0..2).map { Option(stringResource(app.ft.ui.cars.transportTitle(it))) },
                                mode.coerceIn(0, 2)
                            ) { mode = it; defaults.linkMode = it }
                        }
                        BoolSetting(stringResource(R.string.cars_autoconnect), defaults.autoConnect) { defaults.autoConnect = it }
                        BoolSetting(stringResource(R.string.car_bt_reconnect), defaults.carBtReconnect,
                            detail = stringResource(R.string.car_bt_reconnect_about)) { defaults.carBtReconnect = it }
                        OpenOnConnectSetting(defaults)
                        AaPreparationSetting(defaults)
                    }
                }
                item {
                    Group {
                        TemplateSectionTitle(R.string.settings_picture_title)
                        PictureSettings(defaults, showSession = false)
                    }
                }
                item {
                    Group {
                        TemplateSectionTitle(R.string.settings_sound_title)
                        SoundSettings(defaults, defaultProtocol, showSession = false)
                    }
                }
                item {
                    Group {
                        TemplateSectionTitle(R.string.settings_aa_title)
                        AndroidAutoSettings(defaults, active = false)
                    }
                }
                if (defaultProtocol == CarProtocol.CARLIFE) item {
                    Group {
                        TemplateSectionTitle(R.string.settings_controls)
                        ControlSettings(defaults)
                    }
                }
            }
            carPage -> {
                stickyHeader(key = "preview") { CarPreviewHeader(preview, pinned) }
                item(key = "colours") { Group { CarColourSettings(preview) } }
                item(key = "home") { Group { CarHomeSettings() } }
                item(key = "buttons") { Group { CarButtonSettings() } }
                item(key = "widgets") { Group { CarWidgetSettings() } }
                item(key = "corner") { Group { CarCornerSettings(preview) } }
                item(key = "connect") { Group { CarConnectSettings() } }
            }
            else -> {
                item { Group { PageContent(page) } }
            }
        }
    }
}

@Composable
private fun PageButton(page: SettingsPage, expanded: Boolean? = null, onClick: () -> Unit) {
    val action = if (expanded == null) Modifier.clickable(role = Role.Button, onClick = onClick)
        else Modifier.disclosure(expanded, onClick)
    Row(Modifier.fillMaxWidth().then(action).padding(horizontal = 16.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
        Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.secondaryContainer, contentColor = MaterialTheme.colorScheme.onSecondaryContainer) {
            Icon(page.icon(), contentDescription = null, modifier = Modifier.padding(8.dp).size(20.dp))
        }
        Column(Modifier.weight(1f).padding(start = 16.dp, end = 8.dp)) {
            Text(stringResource(page.title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(page.about), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (expanded != null) DisclosureArrow(expanded)
        else Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun MadeBy() {
    val context = LocalContext.current
    val version = remember {
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull().orEmpty()
    }
    Column(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        TextButton(onClick = {
            runCatching {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(app.ft.core.Links.GITHUB)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }) {
            Text(stringResource(R.string.made_by, "OneAboveAll1964"), style = MaterialTheme.typography.titleSmall)
        }
        app.ft.ui.play.ContributorCredit()
        if (version.isNotBlank() && app.ft.BuildConfig.PLAY) {
            // Google Play builds update only through Play, so the version does not link to other downloads.
            Text("FT $version", style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(8.dp))
        } else if (version.isNotBlank()) {
            TextButton(onClick = { app.ft.core.Links.openOnPhone(context, app.ft.core.Links.RELEASES) }) {
                Text("FT $version", style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}


@Composable
private fun AaSetup(p: Prefs) {
    val context = LocalContext.current
    var resumed by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        resumed++
        onPauseOrDispose { }
    }
    val installed = remember(resumed) { AaInstaller.installed(context) }
    val ownCopy = remember(resumed) { AaInstaller.weInstalledIt(context) }
    val serverOn = rememberAaServerOn()
    if (!rememberRootGranted()) {
        if (installed) AaStart(serverOn, ownCopy, framed = false) else AaMissing(framed = false)
    }

    var stopOnDisconnect by remember { mutableStateOf(p.aaStopServerOnDisconnect) }
    Row(
        modifier = Modifier.fillMaxWidth().toggleable(
            value = stopOnDisconnect,
            role = Role.Checkbox,
            onValueChange = {
                stopOnDisconnect = it
                p.aaStopServerOnDisconnect = it
            }
        ).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Checkbox(checked = stopOnDisconnect, onCheckedChange = null)
        Column {
            Text(stringResource(R.string.aa_stop_server_on_disconnect), style = MaterialTheme.typography.bodyLarge)
            Text(
                stringResource(R.string.aa_stop_server_on_disconnect_body),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
    if (installed) AaCommandSettings(p)
}

@Composable
private fun AaCommandSettings(p: Prefs) {
    val context = LocalContext.current
    var start by remember { mutableStateOf(p.aaServerStartLabel) }
    var stop by remember { mutableStateOf(p.aaServerStopLabel) }
    Text(stringResource(R.string.aa_command_names), style = MaterialTheme.typography.titleMedium)
    Text(stringResource(R.string.aa_command_names_body), style = MaterialTheme.typography.bodyMedium)
    OutlinedButton(onClick = { AaInstaller.openSettings(context) }) {
        Text(stringResource(R.string.aa_open_aa))
    }
    TextSetting(stringResource(R.string.aa_start_command_name), start) {
        start = it
        p.aaServerStartLabel = it
    }
    TextSetting(stringResource(R.string.aa_stop_command_name), stop) {
        stop = it
        p.aaServerStopLabel = it
    }
    val title = stringResource(R.string.aa_command_report_title)
    OutlinedButton(enabled = start.isNotBlank() || stop.isNotBlank(), onClick = {
        val body = buildString {
            appendLine("Android Auto: ${AaInstaller.version(context)}")
            appendLine("Android: ${android.os.Build.VERSION.RELEASE}")
            if (start.isNotBlank()) appendLine("Start: ${start.trim()}")
            if (stop.isNotBlank()) appendLine("Stop: ${stop.trim()}")
        }
        val url = Uri.parse(Links.NEW_ISSUE).buildUpon()
            .appendQueryParameter("title", title)
            .appendQueryParameter("body", body)
            .build()
        Links.openOnPhone(context, url.toString())
    }) {
        Text(stringResource(R.string.aa_command_report))
    }
}

@Composable
private fun PageContent(page: SettingsPage) {
    val p = FTApp.instance.prefs
    when (page) {
        SettingsPage.NEW_CAR_DEFAULTS -> Unit
        SettingsPage.LOOK -> LookSettings()
        SettingsPage.CAR_SCREEN -> Unit
        SettingsPage.PICTURE -> PictureSettings()
        SettingsPage.SOUND -> SoundSettings(p, rememberCarProtocol())
        SettingsPage.CAR -> {
            val protocol = CarProtocolSetting()
            AaPreparationSetting()
            if (protocol == CarProtocol.ICCOA) VoiceAssistantSetting(p)
            else {
                var expanded by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
                Row(Modifier.fillMaxWidth().disclosure(expanded) { expanded = !expanded }.padding(vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.settings_advanced_title), modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    DisclosureArrow(expanded)
                }
                var showPorts by remember { mutableStateOf(false) }
                if (!expanded) return
                TextSetting(stringResource(R.string.car_name_label), p.carName) { p.carName = it }
                TextSetting(stringResource(R.string.car_p2p_label), p.carP2pName) { p.carP2pName = it }
                TextSetting(stringResource(R.string.car_bt_label), p.carBtName) { p.carBtName = it }
                TextSetting(stringResource(R.string.car_pin_label), p.carWpsPin) { p.carWpsPin = it }
                SecondsSetting(
                    title = stringResource(R.string.car_join_timeout),
                    about = stringResource(R.string.car_join_timeout_about),
                    inputLabel = stringResource(R.string.car_join_timeout_input),
                    initial = p.carJoinTimeoutSeconds,
                    presets = JoinWatch.TIMEOUT_SECONDS,
                    range = JoinWatch.MIN_TIMEOUT_SECONDS..JoinWatch.MAX_TIMEOUT_SECONDS
                ) { p.carJoinTimeoutSeconds = it }
                SecondsSetting(
                    title = stringResource(R.string.car_join_poll),
                    about = stringResource(R.string.car_join_poll_about),
                    inputLabel = stringResource(R.string.car_join_poll_input),
                    initial = p.carJoinPollSeconds,
                    presets = JoinWatch.POLL_SECONDS,
                    range = JoinWatch.POLL_RANGE
                ) { p.carJoinPollSeconds = it }
                PageButton(SettingsPage.PORTS, expanded = showPorts) { showPorts = !showPorts }
                if (showPorts) PageContent(SettingsPage.PORTS)
                BoolSetting(stringResource(R.string.car_p2p_auto_role), p.carP2pAutoRole,
                    detail = stringResource(R.string.car_p2p_auto_role_about)) { p.carP2pAutoRole = it }
                BoolSetting(stringResource(R.string.car_p2p_phone_group), p.carP2pPhoneGroup,
                    detail = stringResource(R.string.car_p2p_phone_group_about)) { p.carP2pPhoneGroup = it }
            }
        }
        SettingsPage.CALLS -> {
            val protocol = rememberCarProtocol()
            var reconnectEnabled by remember(p) { mutableStateOf(p.carBtReconnect) }
            BoolSetting(stringResource(R.string.car_bt_reconnect), reconnectEnabled,
                detail = stringResource(R.string.car_bt_reconnect_about)) {
                p.carBtReconnect = it
                reconnectEnabled = it
            }
            BluetoothCallsSetting()
            if (protocol == CarProtocol.ICCOA) {
                Text(stringResource(R.string.iccoa_settings_about), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                IccoaMicrophoneGainSetting(p.iccoaMicGain) { p.iccoaMicGain = it }
            } else {
                RememberedCarSetting(reconnectEnabled)
            }
        }
        SettingsPage.CONTROLS -> {
            VoiceAssistantSetting(p)
            ControlSettings(p)
        }
        SettingsPage.ANDROID_AUTO -> AndroidAutoSettings(p)
        SettingsPage.ADVANCED -> {
            BoolSetting(
                stringResource(R.string.show_other_devices_logs),
                p.showOtherDevicesInLogs,
                detail = stringResource(R.string.show_other_devices_logs_about)
            ) { p.showOtherDevicesInLogs = it }
            BoolSetting(
                stringResource(R.string.vehicle_coordinate_log),
                p.vehicleCoordinateLogging,
                detail = stringResource(R.string.vehicle_coordinate_log_about)
            ) { p.vehicleCoordinateLogging = it }
            QuietShareSetting()
        }
        SettingsPage.PORTS -> {
            Text(stringResource(R.string.adv_ports), style = MaterialTheme.typography.labelLarge)
            IntSetting(stringResource(R.string.adv_command), p.cmdPort) { p.cmdPort = it }
            IntSetting(stringResource(R.string.adv_video), p.videoPort) { p.videoPort = it }
            IntSetting(stringResource(R.string.adv_media), p.mediaPort) { p.mediaPort = it }
            IntSetting(stringResource(R.string.adv_tts), p.ttsPort) { p.ttsPort = it }
            IntSetting(stringResource(R.string.adv_voice), p.vrPort) { p.vrPort = it }
            IntSetting(stringResource(R.string.adv_touch), p.touchPort) { p.touchPort = it }
        }
        SettingsPage.SUPERCAST -> SuperCastSettings()
        SettingsPage.AA_SETUP -> AaSetup(p)
        SettingsPage.CAR_BACKUP -> VehicleBackupSettings()
        SettingsPage.BACKUP -> BackupSettings()
        SettingsPage.ABOUT -> app.ft.ui.play.AboutSettings()
    }
}

/**
 * Displays the currently remembered CarLife head-unit (name and MAC/address) and offers
 * a confirmation dialog to forget it and stop the active CarLife service.
 */
@Composable
private fun RememberedCarSetting(reconnectEnabled: Boolean) {
    val p = FTApp.instance.prefs
    val context = LocalContext.current
    var savedAddress by remember { mutableStateOf(p.carLifeVehicleAddress) }
    var savedName by remember { mutableStateOf(p.carLifeVehicleName) }
    var change by remember { mutableStateOf(false) }
    var changeFailed by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(p.carLifeVehicleRevision) }
    DisposableEffect(p) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "carLifeVehicleAddress" || key == "carLifeVehicleName") {
                savedAddress = p.carLifeVehicleAddress
                savedName = p.carLifeVehicleName
            }
            if (key == "carLifeVehicleRevision") revision = p.carLifeVehicleRevision
        }
        p.registerListener(listener)
        onDispose { p.unregisterListener(listener) }
    }
    Column(Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.car_remembered), style = MaterialTheme.typography.titleSmall)
        Text(
            if (savedAddress.isBlank()) stringResource(R.string.car_remembered_empty)
            else listOf(savedName, savedAddress).filter { it.isNotBlank() }.joinToString("\n"),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        TextButton(onClick = { change = true; changeFailed = false }) { Text(stringResource(R.string.car_change)) }
    }
    key(p.profileId, revision, savedAddress) {
        CarBluetoothCompanionSetting(p, savedAddress, reconnectEnabled)
    }
    if (change) AlertDialog(
        onDismissRequest = { change = false },
        title = { Text(stringResource(R.string.car_change)) },
        text = { Text(stringResource(if (changeFailed) R.string.car_bt_companion_failed else R.string.car_change_about)) },
        confirmButton = {
            TextButton(onClick = {
                if (FTApp.instance.cars.unlinkHotspotBluetooth(p.profileId)) {
                    CarLifeService.switchOff(context)
                    p.forgetCarLifeVehicle()
                    change = false
                } else changeFailed = true
            }) { Text(stringResource(R.string.car_change)) }
        },
        dismissButton = { TextButton(onClick = { change = false }) { Text(stringResource(R.string.action_cancel)) } }
    )
}

private val GUIDANCE = listOf(
    Triple(CarAudioBus.GUIDANCE_UNTOUCHED, R.string.guidance_like_baidu, R.string.guidance_like_baidu_body),
    Triple(CarAudioBus.GUIDANCE_IN_STEP, R.string.guidance_in_step, R.string.guidance_in_step_body),
    Triple(CarAudioBus.GUIDANCE_DIP, R.string.guidance_on_time, R.string.guidance_on_time_body)
)

@Composable
private fun TemplateSectionTitle(@StringRes title: Int) {
    Text(stringResource(title), style = MaterialTheme.typography.titleMedium)
}

@Composable
private fun SoundSettings(p: Prefs, protocol: CarProtocol, showSession: Boolean = true) {
    GuidanceSetting(p, showSession)
    BoolSetting(stringResource(R.string.sound_bluetooth), p.soundOverBluetooth) { p.soundOverBluetooth = it }
    BoolSetting(stringResource(R.string.sound_silence_phone), p.muteWhileProjecting) { p.muteWhileProjecting = it }
    Text(stringResource(R.string.sound_music_section), style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 8.dp))
    if (protocol == CarProtocol.CARLIFE) {
        val about = stringResource(R.string.car_audio_buffer_about)
        val advice = if (showSession) MusicBufferAdvice(p) else null
        SecondsSetting(
            title = stringResource(R.string.car_audio_buffer),
            about = if (advice == null) about else "$about\n$advice",
            inputLabel = stringResource(R.string.car_audio_buffer_input),
            initial = p.carAudioBufferSeconds,
            presets = Prefs.AUDIO_BUFFER_SECONDS,
            range = Prefs.AUDIO_BUFFER_RANGE
        ) { p.carAudioBufferSeconds = it }
    } else if (!showSession) {
        IccoaMicrophoneGainSetting(p.iccoaMicGain) { p.iccoaMicGain = it }
    }
    BoolSetting(stringResource(R.string.look_song_info), p.carSongInfo) { p.carSongInfo = it }
    BoolSetting(stringResource(R.string.look_hide_chat_audio), p.hideChatAudio) { p.hideChatAudio = it }
}

@Composable
private fun MusicBufferAdvice(p: Prefs): String {
    var history by remember(p) { mutableStateOf(p.musicBufferHistory) }
    DisposableEffect(p) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "musicBufferHistory" || key == null) history = p.musicBufferHistory
        }
        p.registerListener(listener)
        onDispose { p.unregisterListener(listener) }
    }
    val recommended = MusicBufferHistory.recommendation(history, System.currentTimeMillis())
    return when (recommended) {
        null -> stringResource(R.string.car_audio_buffer_no_history)
        MusicBufferHistory.aboveMaximum -> stringResource(R.string.car_audio_buffer_max, Prefs.AUDIO_BUFFER_SECONDS.last())
        else -> stringResource(R.string.car_audio_buffer_advice, recommended)
    }
}

@Composable
private fun ControlSettings(p: Prefs) {
    BoolSetting(stringResource(R.string.car_swap_keys), p.swapTrackKeys) { p.swapTrackKeys = it }
    Text(stringResource(R.string.wheel_title), style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 8.dp))
    Text(
        stringResource(R.string.wheel_about),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    WheelSetting(stringResource(R.string.wheel_next_again), p.wheelLongNext) { p.wheelLongNext = it }
    WheelSetting(stringResource(R.string.wheel_prev_again), p.wheelLongPrev) { p.wheelLongPrev = it }
    Text(stringResource(R.string.gear_title), style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 8.dp))
    Text(
        stringResource(R.string.gear_about),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    GearSetting(stringResource(R.string.gear_reverse), p.gearReverse) { p.gearReverse = it }
    GearSoundSetting(stringResource(R.string.gear_reverse_sound), p.gearReverseSound, p.gearReverseLevel, { p.gearReverseSound = it }) { p.gearReverseLevel = it }
    GearSetting(stringResource(R.string.gear_park), p.gearPark) { p.gearPark = it }
    GearSoundSetting(stringResource(R.string.gear_park_sound), p.gearParkSound, p.gearParkLevel, { p.gearParkSound = it }) { p.gearParkLevel = it }
}

@Composable
private fun AndroidAutoSettings(p: Prefs, active: Boolean = true) {
    if (active) {
        AaPhoneScreenSetting(p)
    } else {
        BoolSetting(stringResource(R.string.aa_phone_screen_off), p.aaPhoneScreenOff,
            stringResource(R.string.aa_phone_screen_off_body)) { p.aaPhoneScreenOff = it }
    }
    BoolSetting(stringResource(R.string.aa_cluster_navigation), p.aaClusterNavigation,
        detail = stringResource(R.string.aa_cluster_navigation_body)) { p.aaClusterNavigation = it }
    BoolSetting(stringResource(R.string.aa_driving_restrictions), p.aaDrivingRestrictions,
        detail = stringResource(R.string.aa_driving_restrictions_body)) { p.aaDrivingRestrictions = it }
    BoolSetting(stringResource(R.string.aa_show_return_button), p.aaShowReturnButton) {
        p.aaShowReturnButton = it
        if (active) CarStyles.reload()
    }
    Text(stringResource(R.string.aa_show_return_button_about), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    BoolSetting(stringResource(R.string.aa_match_car), p.aaMatchCar) { p.aaMatchCar = it }
    BoolSetting(stringResource(R.string.aa_controls_left), p.aaControlsLeft) { p.aaControlsLeft = it }
    IntSetting(stringResource(R.string.aa_port), p.aaPort) { p.aaPort = it }
    IntSetting(stringResource(R.string.aa_width), p.aaWidth) { p.aaWidth = it }
    IntSetting(stringResource(R.string.aa_height), p.aaHeight) { p.aaHeight = it }
    var fps by remember { mutableIntStateOf(p.aaFps) }
    PickSetting(
        stringResource(R.string.aa_fps),
        listOf(Option("30"), Option("60")),
        if (fps == 60) 1 else 0
    ) { index -> fps = if (index == 1) 60 else 30; p.aaFps = fps }
    Text(stringResource(R.string.aa_fps_body), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    IntSetting(stringResource(R.string.aa_density), p.aaDensity) { p.aaDensity = it }
}

@Composable
private fun GuidanceSetting(p: Prefs, active: Boolean) {
    var mode by remember { mutableIntStateOf(p.guidanceMode) }
    val chosen = GUIDANCE.indexOfFirst { it.first == mode }.coerceAtLeast(0)
    PickSetting(
        stringResource(R.string.guidance_title),
        GUIDANCE.map { (_, label, body) -> Option(stringResource(label), stringResource(body)) },
        chosen
    ) { index ->
        val value = GUIDANCE[index].first
        mode = value
        p.guidanceMode = value
        if (active) CarAudioBus.guidance = value
    }
    Text(stringResource(GUIDANCE[chosen].third), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/**
 * Shows and toggles `QuietShare` (Android's `PROJECT_MEDIA` AppOp), letting the user copy or
 * share the ADB command to grant or revoke silent screen-capture permission.
 */
@Composable
private fun QuietShareSetting() {
    val context = LocalContext.current
    var resumed by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        resumed++
        onPauseOrDispose { }
    }
    var allowed by remember { mutableStateOf(QuietShare.allowed(context)) }
    LaunchedEffect(resumed) { allowed = QuietShare.allowed(context) }
    DisposableEffect(Unit) {
        // Watch AppOps changes live so granting QuietShare via ADB updates the badge immediately.
        val ops = context.getSystemService(AppOpsManager::class.java)
        val watch = AppOpsManager.OnOpChangedListener { _, _ -> allowed = QuietShare.allowed(context) }
        runCatching { ops?.startWatchingMode(QuietShare.OP, context.packageName, watch) }
        onDispose { runCatching { ops?.stopWatchingMode(watch) } }
    }
    val command = if (allowed) QuietShare.undo(context) else QuietShare.command(context)
    Column(Modifier.fillMaxWidth().padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.quiet_title), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            Surface(
                shape = RoundedCornerShape(50),
                color = if (allowed) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest,
                contentColor = if (allowed) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
            ) {
                InkText(stringResource(if (allowed) R.string.state_on else R.string.state_off), MaterialTheme.typography.labelLarge, Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
            }
        }
        Text(
            stringResource(if (allowed) R.string.quiet_on_body else R.string.quiet_off_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceContainerHighest, modifier = Modifier.fillMaxWidth()) {
            SelectionContainer {
                Text(command, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(12.dp))
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton(onClick = {
                context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("FT", command))
            }) { Text(stringResource(R.string.action_copy)) }
            OutlinedButton(onClick = {
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, command)
                runCatching { context.startActivity(Intent.createChooser(send, null)) }
            }) { Text(stringResource(R.string.action_share)) }
        }
    }
}

@Composable
private fun Group(content: @Composable ColumnScope.() -> Unit) {
    Card(shape = RoundedCornerShape(20.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            content()
        }
    }
}

@Composable
private fun IntSetting(label: String, initial: Int, rev: Int = 0, onChange: (Int) -> Unit) {
    var text by remember(rev) { mutableStateOf(initial.toString()) }
    OutlinedTextField(
        value = text,
        onValueChange = { v -> text = v; v.toIntOrNull()?.let(onChange) },
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth()
    )
}

@Composable
private fun TextSetting(label: String, initial: String, onChange: (String) -> Unit) {
    var text by remember { mutableStateOf(initial) }
    OutlinedTextField(
        value = text,
        onValueChange = { v -> text = v; onChange(v) },
        label = { Text(label) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
    )
}

/** Reusable toggle row backed by a Material3 [Switch]. */
@Composable
internal fun BoolSetting(label: String, initial: Boolean, detail: String? = null, onChange: (Boolean) -> Unit) {
    var on by remember(initial) { mutableStateOf(initial) }
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            if (detail != null) Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = on, onCheckedChange = { on = it; onChange(it) })
    }
}

@Composable
private fun AaPreparationSetting(prefs: Prefs = FTApp.instance.prefs) {
    val context = LocalContext.current
    var enabled by remember(prefs.profileId) { mutableStateOf(prefs.aaPrepareBeforeConnect) }
    val root = rememberRootGranted()
    val helper by AaStarterAccessibilityService.connected.collectAsStateWithLifecycle()
    val helperEnabled = rememberAaStarterEnabled()
    val openStarterSettings = app.ft.ui.play.rememberAccessibilityConsent(app.ft.ui.play.AccessibilityUse.AA_STARTER) {
        AaSwitch.openAccessibilitySettings(context)
    }
    BoolSetting(stringResource(R.string.aa_prepare_before_connect), enabled,
        stringResource(R.string.aa_prepare_before_connect_body)) {
        enabled = it
        prefs.aaPrepareBeforeConnect = it
    }
    if (enabled && !root && !helper) {
        Text(stringResource(if (helperEnabled) R.string.aa_helper_disconnected else R.string.aa_prepare_helper_body), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        TextButton(onClick = openStarterSettings) {
            Text(stringResource(if (helperEnabled) R.string.aa_helper_settings else R.string.aa_let_ft))
        }
    }
}

private val SIZE_CHOICES = listOf(
    VideoPlans.SIZE_CAR to R.string.picture_size_car,
    VideoPlans.SIZE_BAIDU to R.string.picture_size_baidu,
    VideoPlans.SIZE_CUSTOM to R.string.picture_size_custom
)

@Composable
internal fun defaultPictureSummary(p: Prefs): String {
    val size = if (p.videoSize == VideoPlans.SIZE_CUSTOM) {
        stringResource(R.string.cars_default_picture_size, p.videoWidth, p.videoHeight)
    } else {
        stringResource(SIZE_CHOICES.firstOrNull { it.first == p.videoSize }?.second ?: R.string.picture_size_car)
    }
    val fps = if (p.videoFps == 0) stringResource(R.string.choice_auto) else p.videoFps.toString()
    return stringResource(R.string.cars_default_picture, size, fps)
}

private val FPS_CHOICES = listOf(0 to "", 15 to "15", 20 to "20", 24 to "24", 30 to "30")

private val RATE_CHOICES = listOf(2_000_000 to "2", 2_560_000 to "2.56", 3_000_000 to "3", 3_840_000 to "3.84", 5_000_000 to "5")

private val FLOOR_CHOICES = listOf(0 to "", 18 to "18", 22 to "22", 26 to "26")

/**
 * CarLife video-encoding settings (resolution, FPS, bitrate, QP floor, density, power saving)
 * plus a status card comparing the live projecting stream against the saved profile.
 */
@Composable
private fun PictureSettings(p: Prefs = FTApp.instance.prefs, showSession: Boolean = true) {
    // Incrementing rev forces remembered field states to re-read from Prefs after Reset.
    var rev by remember { mutableIntStateOf(0) }
    var size by remember(rev) { mutableIntStateOf(p.videoSize) }
    var fps by remember(rev) { mutableIntStateOf(p.videoFps) }
    var rate by remember(rev) { mutableIntStateOf(p.videoBitrate) }
    var floor by remember(rev) { mutableIntStateOf(p.videoQpFloor) }
    var savePower by remember(rev) { mutableStateOf(p.encoderSavePower) }
    var saved by remember { mutableStateOf(p.savedVideoProfile) }
    if (showSession) {
        DisposableEffect(p) {
            val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == "savedVideoProfile") saved = p.savedVideoProfile
            }
            p.registerListener(listener)
            onDispose { p.unregisterListener(listener) }
        }
        val car by CarLifeService.state.collectAsStateWithLifecycle()
        VideoStatus(car.video.takeIf { car.session is CarLifeSession.State.Projecting },
            saved?.takeIf { it.settingsKey == p.videoSettingsKey })
    }
    val defaults = size == VideoPlans.SIZE_CAR && fps == 0 && rate == VideoPlans.DEFAULT_BITRATE && p.videoMinFps == 0 && floor == DEFAULT_FLOOR && !savePower
    if (showSession) Text(
        stringResource(if (defaults) R.string.picture_defaults_body else R.string.picture_changed_body),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    PickSetting(
        stringResource(R.string.picture_size_label),
        SIZE_CHOICES.map { (_, label) -> Option(stringResource(label)) },
        SIZE_CHOICES.indexOfFirst { it.first == size }.coerceAtLeast(0)
    ) { index -> size = SIZE_CHOICES[index].first; p.videoSize = size }
    if (size == VideoPlans.SIZE_CUSTOM) {
        IntSetting(stringResource(R.string.picture_width), p.videoWidth, rev) { p.videoWidth = it }
        IntSetting(stringResource(R.string.picture_height), p.videoHeight, rev) { p.videoHeight = it }
    }
    PickSetting(
        stringResource(R.string.picture_fps_label),
        FPS_CHOICES.map { (_, label) -> Option(label.ifEmpty { stringResource(R.string.choice_auto) }) },
        FPS_CHOICES.indexOfFirst { it.first == fps }.coerceAtLeast(0)
    ) { index -> fps = FPS_CHOICES[index].first; p.videoFps = fps }
    PickSetting(
        stringResource(R.string.picture_rate_label),
        RATE_CHOICES.map { (_, label) -> Option(label) },
        RATE_CHOICES.indexOfFirst { it.first == rate }.coerceAtLeast(0),
        about = stringResource(R.string.picture_rate_note)
    ) { index -> rate = RATE_CHOICES[index].first; p.videoBitrate = rate }
    PickSetting(
        stringResource(R.string.picture_floor_label),
        FLOOR_CHOICES.map { (_, label) -> Option(label.ifEmpty { stringResource(R.string.state_off) }) },
        FLOOR_CHOICES.indexOfFirst { it.first == floor }.coerceAtLeast(0),
        about = stringResource(R.string.picture_floor_note)
    ) { index -> floor = FLOOR_CHOICES[index].first; p.videoQpFloor = floor }
    IntSetting(stringResource(R.string.picture_min_fps), p.videoMinFps, rev) { p.videoMinFps = it }
    IntSetting(stringResource(R.string.picture_density), p.carDensity, rev) { p.carDensity = it }
    key(rev) {
        BoolSetting(stringResource(R.string.picture_save_power), savePower, stringResource(R.string.picture_save_power_body)) { savePower = it; p.encoderSavePower = it }
    }
    OutlinedButton(
        onClick = {
            p.clearVideoProfile()
            p.videoSize = VideoPlans.SIZE_CAR
            p.videoWidth = 0
            p.videoHeight = 0
            p.videoFps = 0
            p.videoMinFps = 0
            p.videoBitrate = VideoPlans.DEFAULT_BITRATE
            p.videoQpFloor = DEFAULT_FLOOR
            p.carDensity = 160
            p.encoderSavePower = false
            rev++
        },
        enabled = !defaults || p.carDensity != 160 || saved != null,
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(stringResource(if (defaults && p.carDensity == 160 && saved == null) R.string.picture_at_defaults else R.string.picture_reset))
    }
}

@Composable
private fun VideoStatus(current: VideoPlan?, saved: VideoProfile?) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.picture_stream_now), style = MaterialTheme.typography.titleSmall)
            Text(if (current != null) videoSummary(current) else stringResource(R.string.picture_stream_inactive))
            if (current != null && current == saved?.plan) {
                Text(stringResource(R.string.picture_stream_using_saved), color = MaterialTheme.colorScheme.primary)
            } else {
                HorizontalDivider()
                Text(stringResource(R.string.picture_stream_saved), style = MaterialTheme.typography.titleSmall)
                Text(if (saved != null) videoSummary(saved.plan) else stringResource(R.string.picture_stream_unsaved))
            }
            if (saved != null) {
                Text(stringResource(R.string.picture_stream_mode,
                    stringResource(if (saved.automaticSize) R.string.choice_auto else R.string.picture_stream_manual),
                    stringResource(if (saved.automaticFps) R.string.choice_auto else R.string.picture_stream_manual)))
            }
            Text(stringResource(R.string.picture_stream_note), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun videoSummary(plan: VideoPlan): String = stringResource(R.string.picture_stream_summary,
    plan.streamWidth, plan.streamHeight, plan.fps,
    java.text.NumberFormat.getNumberInstance().apply { maximumFractionDigits = 2 }.format(plan.bitrate / 1_000_000.0))

private const val DEFAULT_FLOOR = 22

@Composable
private fun VoiceAssistantSetting(prefs: Prefs) {
    var chosen by remember(prefs) { mutableStateOf(prefs.voiceAssistant) }
    val context = LocalContext.current
    val press by CarVoiceAssistant.lastWheelPress.collectAsStateWithLifecycle()
    var detected by remember { mutableStateOf(false) }
    LaunchedEffect(press) {
        val remaining = press?.let { 30_000L - (android.os.SystemClock.elapsedRealtime() - it) } ?: 0L
        detected = remaining > 0
        if (detected) {
            kotlinx.coroutines.delay(remaining)
            detected = false
        }
    }
    if (detected) Text(stringResource(R.string.voice_wheel_received), color = MaterialTheme.colorScheme.primary)
    if (prefs.aaOnly) {
        Text(stringResource(R.string.voice_aa_only), style = MaterialTheme.typography.bodyMedium)
        return
    }
    val preview = remember(context, prefs) { CarVoiceAssistant(context, { prefs }, { false }) {} }
    PickSetting(
        stringResource(R.string.voice_assistant_title),
        VoiceAssistant.entries.map { assistant ->
            Option(stringResource(when (assistant) {
                VoiceAssistant.DEFAULT -> R.string.voice_assistant_default
                VoiceAssistant.ALICE -> R.string.voice_alice_panel
                VoiceAssistant.ALICE_PHONE -> R.string.voice_alice_phone
                VoiceAssistant.GOOGLE -> R.string.voice_google
            }))
        },
        VoiceAssistant.entries.indexOf(chosen),
        about = stringResource(R.string.voice_assistant_about)
    ) { index ->
        chosen = VoiceAssistant.entries[index]
        prefs.voiceAssistant = chosen
    }
    if (chosen == VoiceAssistant.ALICE) {
        Text(
            stringResource(R.string.voice_alice_adb_about, stringResource(R.string.settings_supercast_title)),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        SuperCastComputerCommand()
    }
    if (chosen != VoiceAssistant.DEFAULT) {
        TextButton(onClick = { preview.press() }) {
            Text(stringResource(if (chosen == VoiceAssistant.GOOGLE) R.string.voice_google_test else R.string.voice_alice_test))
        }
    }
}

@Composable
private fun WheelSetting(label: String, initial: Int, onChange: (Int) -> Unit) {
    var chosen by remember { mutableIntStateOf(initial) }
    PickSetting(
        label,
        WheelAction.ALL.map { Option(stringResource(WheelAction.label(it)), icon = wheelIcon(it)) },
        WheelAction.ALL.indexOf(chosen).coerceAtLeast(0)
    ) { index ->
        chosen = WheelAction.ALL[index]
        onChange(chosen)
    }
}

@Composable
private fun GearSetting(label: String, initial: Int, onChange: (Int) -> Unit) {
    var chosen by remember { mutableIntStateOf(initial) }
    PickSetting(
        label,
        GearAction.ALL.map { Option(stringResource(GearAction.label(it)), icon = gearIcon(it)) },
        GearAction.ALL.indexOf(chosen).coerceAtLeast(0)
    ) { index ->
        chosen = GearAction.ALL[index]
        onChange(chosen)
    }
}

@Composable
private fun GearSoundSetting(label: String, initialSound: Int, initialLevel: Int, onSound: (Int) -> Unit, onLevel: (Int) -> Unit) {
    var sound by remember { mutableIntStateOf(initialSound) }
    var level by remember { mutableIntStateOf(initialLevel) }
    PickSetting(
        label,
        GearAction.SOUNDS.map { Option(stringResource(GearAction.soundLabel(it)), icon = soundIcon(it)) },
        GearAction.SOUNDS.indexOf(sound).coerceAtLeast(0),
        about = stringResource(R.string.gear_sound_about)
    ) { index ->
        sound = GearAction.SOUNDS[index]
        onSound(sound)
    }
    if (sound == GearAction.SOUND_LOWER) {
        val levels = GearAction.LEVELS.map { Option(levelLabel(it)) }
        PickSetting(
            stringResource(R.string.gear_level),
            levels,
            GearAction.LEVELS.indexOf(level).coerceAtLeast(0),
            modifier = Modifier.padding(start = 16.dp),
            about = stringResource(R.string.gear_level_about)
        ) { index ->
            level = GearAction.LEVELS[index]
            onLevel(level)
        }
    }
}

@Composable
private fun levelLabel(level: Int): String =
    if (level == 0) stringResource(R.string.gear_level_silent) else stringResource(R.string.gear_level_percent, level)

private fun soundIcon(sound: Int): ImageVector = when (sound) {
    GearAction.SOUND_PAUSE -> CarIcons.Pause
    GearAction.SOUND_LOWER -> CarIcons.VolumeDown
    else -> CarIcons.VolumeUp
}

private fun gearIcon(action: Int): ImageVector = when (action) {
    GearAction.CAR_SCREEN -> CarIcons.Apps
    GearAction.FT_HOME -> CarIcons.Home
    GearAction.MAPS -> CarIcons.Map
    GearAction.ANDROID_AUTO -> CarIcons.AndroidAuto
    else -> Icons.Filled.Close
}

private fun wheelIcon(action: Int): ImageVector = when (action) {
    WheelAction.ANDROID_AUTO -> CarIcons.AndroidAuto
    WheelAction.CAR_HOME -> CarIcons.Home
    WheelAction.MAPS -> CarIcons.Map
    WheelAction.PHONE_SCREEN -> CarIcons.Phone
    WheelAction.PLAY_PAUSE -> CarIcons.Play
    WheelAction.VOICE -> CarIcons.Mic
    else -> Icons.Filled.Close
}

private fun SettingsPage.keywords(context: android.content.Context, protocol: CarProtocol): String {
    val assistant = listOf(R.string.voice_assistant_title, R.string.voice_assistant_alice, R.string.voice_assistant_about)
    val ids = when (this) {
        SettingsPage.CAR -> if (protocol == CarProtocol.ICCOA) assistant else
            listOf(R.string.settings_ports_title, R.string.car_join_timeout, R.string.car_pin_label, R.string.car_join_poll)
        SettingsPage.CALLS -> listOf(R.string.car_bt_companion_bind, R.string.car_bt_reconnect_about)
        SettingsPage.CONTROLS -> assistant
        SettingsPage.LOOK -> listOf(R.string.look_language, R.string.look_theme, R.string.look_phone_glass)
        else -> emptyList()
    }
    return ids.joinToString(" ") { context.getString(it) }
}
