package app.ft.ui.home

import android.Manifest
import app.ft.ui.components.titleProbe
import androidx.compose.ui.text.style.TextOverflow
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.ft.FTApp
import app.ft.R
import app.ft.core.CarConnection
import app.ft.iccoa.IccoaPhase
import app.ft.iccoa.IccoaService
import app.ft.iccoa.IccoaState
import app.ft.ui.components.ReportButton

/**
 * Coordinates ICCOA permission checks and service start/rescan actions.
 *
 * @property denied `true` if the user denied one or more required Bluetooth/location/Wi-Fi permissions.
 * @property start Requests permissions if missing, then starts [IccoaService] (or triggers a BLE
 *   rescan when `scanAgain` is `true` and the service is already running).
 */
class IccoaConnectionActions(val denied: Boolean, val start: (scanAgain: Boolean) -> Unit)

/**
 * Remembers an [IccoaConnectionActions] handler that gates ICCOA discovery behind the runtime
 * Location, Bluetooth (API 31+), and Nearby Wi-Fi (API 33+) permissions.
 */
@Composable
internal fun rememberIccoaConnectionActions(): IccoaConnectionActions {
    val context = LocalContext.current
    val prefs = FTApp.instance.prefs
    val state by IccoaService.state.collectAsState()
    var denied by remember { mutableStateOf(false) }
    var rescan by rememberSaveable { mutableStateOf(false) }
    var requestedProfileId by rememberSaveable { mutableStateOf<String?>(null) }
    val permissions = remember {
        buildList {
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            if (Build.VERSION.SDK_INT >= 31) {
                add(Manifest.permission.BLUETOOTH_SCAN)
                add(Manifest.permission.BLUETOOTH_CONNECT)
            }
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.NEARBY_WIFI_DEVICES)
        }.toTypedArray()
    }
    val permissionRequest = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        // Ignore stale permission results if the active car profile changed while the dialog was open.
        if (FTApp.instance.prefs.profileId != requestedProfileId) return@rememberLauncherForActivityResult
        // Coarse is requested alongside Fine for Android 12's location permission dialog.
        denied = permissions.any { it != Manifest.permission.ACCESS_COARSE_LOCATION && result[it] != true }
        if (!denied) {
            if (rescan && state.running) {
                prefs.autoConnect = true
                IccoaService.scanAgain(context)
            } else CarConnection.switchOn(context)
        }
    }
    fun start(scanAgain: Boolean) {
        requestedProfileId = FTApp.instance.prefs.profileId
        rescan = scanAgain
        if (permissions.any { it != Manifest.permission.ACCESS_COARSE_LOCATION && context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) permissionRequest.launch(permissions)
        else {
            denied = false
            if (scanAgain && state.running) {
                prefs.autoConnect = true
                IccoaService.scanAgain(context)
            } else CarConnection.switchOn(context)
        }
    }
    return IccoaConnectionActions(denied, ::start)
}

/**
 * Renders the ICCOA connection status summary, Wi-Fi-off prompt, 6-digit pairing PIN entry,
 * scan/disconnect controls, saved-car forget confirmation, and diagnostic report shortcut.
 */
@Composable
internal fun IccoaConnectionControls(state: IccoaState, actions: IccoaConnectionActions, wifiEnabled: Boolean) {
    val context = LocalContext.current
    var pin by remember { mutableStateOf("") }
    var forgetConfirmation by remember { mutableStateOf(false) }
    // Clear any leftover PIN input whenever the pairing prompt toggles.
    LaunchedEffect(state.pinRequired) { pin = "" }
    val scan = state.discovery
    val scanning = state.running && scan.phase in listOf(IccoaPhase.SCANNING, IccoaPhase.INSPECTING)
    val busy = scanning || state.connecting
    val phase = if (!state.running && scan.phase != IccoaPhase.PERMISSION_REQUIRED) R.string.state_off else when (scan.phase) {
        IccoaPhase.IDLE -> R.string.iccoa_ready
        IccoaPhase.SCANNING -> R.string.iccoa_scanning
        IccoaPhase.SCAN_COMPLETE -> R.string.iccoa_scan_complete
        IccoaPhase.INSPECTING -> R.string.iccoa_inspecting
        IccoaPhase.GATT_COMPLETE -> R.string.iccoa_inspect_complete
        IccoaPhase.BLUETOOTH_OFF -> R.string.iccoa_bluetooth_off
        IccoaPhase.PERMISSION_REQUIRED -> R.string.iccoa_permission
        IccoaPhase.LOCATION_OFF -> R.string.iccoa_location_off
        IccoaPhase.FAILED -> R.string.iccoa_failed
    }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (!state.connected) Text(stringResource(R.string.iccoa_experimental_body))
        Text(state.status.ifBlank { stringResource(phase) }, style = MaterialTheme.typography.titleMedium)
        if (!wifiEnabled && !state.connected) {
            val wifiOff = stringResource(R.string.connection_wifi_off)
            if (!state.status.startsWith(wifiOff)) Text(wifiOff)
            TextButton(onClick = { Fixes.open(context, Intent(Settings.ACTION_WIFI_SETTINGS)) }) {
                Text(stringResource(R.string.connection_wifi_settings))
            }
        }
        if (busy && !state.pinRequired) CircularProgressIndicator()
        if (state.pinRequired) {
            Text(stringResource(R.string.iccoa_pin_help))
            OutlinedTextField(
                value = pin,
                onValueChange = { value -> pin = value.filter { it in '0'..'9' }.take(6) },
                label = { Text(stringResource(R.string.iccoa_pin)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            FilledTonalButton(onClick = {
                IccoaService.submitPin(context, pin)
                pin = ""
            }, enabled = wifiEnabled && pin.length == 6) { Text(stringResource(R.string.iccoa_submit_pin)) }
        }
        if (state.connected) Text(stringResource(R.string.iccoa_connected_help))
        if (actions.denied || scan.phase == IccoaPhase.PERMISSION_REQUIRED) {
            Text(stringResource(R.string.iccoa_permission))
            TextButton(onClick = { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))) }) {
                Text(stringResource(R.string.iccoa_open_permissions))
            }
        }
        if (state.connected || state.connecting || state.pinRequired) {
            TextButton(onClick = { IccoaService.disconnect(context) }) {
                Text(stringResource(if (state.connected) R.string.iccoa_disconnect else R.string.iccoa_cancel))
            }
        } else {
            FilledTonalButton(onClick = { actions.start(true) }, enabled = !busy) { Text(stringResource(R.string.iccoa_scan_again)) }
        }
        if (!state.connected && !state.connecting) {
            Text(stringResource(R.string.iccoa_device_count, scan.peers.size))
            if (forgetConfirmation) {
                Text(stringResource(R.string.iccoa_msg_forget_body))
                Row {
                    TextButton(onClick = {
                        IccoaService.forget(context)
                        forgetConfirmation = false
                    }) { Text(stringResource(R.string.iccoa_msg_forget_confirm)) }
                    TextButton(onClick = { forgetConfirmation = false }) { Text(stringResource(R.string.iccoa_msg_cancel)) }
                }
            } else {
                TextButton(onClick = { forgetConfirmation = true }) {
                    Text(stringResource(R.string.iccoa_msg_forget))
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.iccoa_report), Modifier.weight(1f))
            ReportButton()
        }
    }
}

/**
 * Appends discovered BLE peers into the parent `LazyColumn` while idle/scanning, allowing the
 * user to connect, run GATT inspection, or trigger normal pairing with a fresh PIN.
 */
internal fun LazyListScope.iccoaDevices(state: IccoaState, showAll: Boolean, wifiEnabled: Boolean, onToggle: () -> Unit) {
    val scan = state.discovery
    val busy = scan.phase in listOf(IccoaPhase.SCANNING, IccoaPhase.INSPECTING)
    if (!state.connected && !state.connecting && !state.pinRequired) {
        item { Text(stringResource(R.string.iccoa_device_help), style = MaterialTheme.typography.bodySmall) }
        // Keep unfiltered BLE evidence, filter only presentation. Never hide a car
        // when it is the sole non-advertising candidate.
        val remembered = app.ft.iccoa.IccoaRememberedCar(FTApp.instance)
            .select(scan.peers, scan.phase == IccoaPhase.SCAN_COMPLETE)
        val carlink = scan.peers.filter { it.hint || it.address == remembered?.address }
        if (carlink.isEmpty() && scan.peers.isNotEmpty()) {
            item { Text(stringResource(R.string.iccoa_no_match), style = MaterialTheme.typography.bodyMedium) }
        } else if (carlink.isNotEmpty() && carlink.size < scan.peers.size) {
            item {
                TextButton(onClick = onToggle) {
                    Text(stringResource(if (showAll) R.string.iccoa_msg_carlink_only else R.string.iccoa_msg_show_all))
                }
            }
        }
        val peers = if (showAll || carlink.isEmpty()) scan.peers else carlink
        items(peers, key = { it.address }) { peer ->
            val context = LocalContext.current
            val canConnect = wifiEnabled && state.running && scan.phase != IccoaPhase.INSPECTING && peer.connectable
            Card {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(peer.name.ifBlank { stringResource(R.string.iccoa_unnamed) }, maxLines = 1, overflow = TextOverflow.Ellipsis, onTextLayout = titleProbe, style = MaterialTheme.typography.titleMedium)
                    var details by rememberSaveable(peer.address) { mutableStateOf(false) }
                    if (peer.hint) Text(stringResource(R.string.iccoa_hint), style = MaterialTheme.typography.bodySmall)
                    if (scan.inspected == peer.address && scan.phase == IccoaPhase.GATT_COMPLETE) Text(stringResource(R.string.iccoa_inspect_complete))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        FilledTonalButton(onClick = { IccoaService.connect(context, peer.address) }, enabled = canConnect) {
                            Text(stringResource(R.string.iccoa_connect))
                        }
                        TextButton(onClick = { details = !details }) {
                            Text(stringResource(if (details) R.string.action_close else R.string.device_details))
                        }
                    }
                    if (!details) return@Column
                    Text("${peer.address} · ${peer.rssi} dBm", style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = { IccoaService.inspect(context, peer.address) }, enabled = state.running && !busy && peer.connectable) {
                        Text(stringResource(R.string.iccoa_inspect))
                    }
                    TextButton(onClick = { IccoaService.connectNormal(context, peer.address) },
                        enabled = canConnect) {
                        Text(stringResource(R.string.iccoa_msg_normal_new_pin))
                    }
                }
            }
        }
    }
}
