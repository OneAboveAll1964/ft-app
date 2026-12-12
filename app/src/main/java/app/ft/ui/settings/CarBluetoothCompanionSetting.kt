package app.ft.ui.settings

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothManager
import android.companion.AssociationInfo
import android.companion.CompanionDeviceManager
import android.content.IntentSender
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.ft.FTApp
import app.ft.R
import app.ft.carlife.CarLifeHotspot
import app.ft.carlife.CarLifeService
import app.ft.core.CarBluetoothCompanion
import app.ft.core.DiagLog
import app.ft.core.Prefs

@SuppressLint("MissingPermission")
@Composable
internal fun CarBluetoothCompanionSetting(prefs: Prefs, confirmedAddress: String, reconnectEnabled: Boolean) {
    val localHotspot = prefs.carLifeLocalHotspot && CarLifeHotspot.supported()
    if (Build.VERSION.SDK_INT < 37 && !localHotspot) return
    val context = LocalContext.current
    val companion = remember(context) { CarBluetoothCompanion.create(context) } ?: return
    var association by remember { mutableStateOf<AssociationInfo?>(null) }
    var pendingAddress by rememberSaveable { mutableStateOf<String?>(null) }
    var awaitingDialog by remember { mutableStateOf(false) }
    var choices by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var message by remember { mutableStateOf<Int?>(null) }
    var active by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { active = false } }

    fun reportFailure(error: Throwable) {
        DiagLog.w("BtReconnect", "Car companion association operation failed | error=${error.javaClass.simpleName}")
        message = R.string.car_bt_companion_failed
    }

    fun refreshAssociation() {
        runCatching { companion.association(prefs.carLifeHotspotBluetoothAddress) }
            .onSuccess { association = it }
            .onFailure(::reportFailure)
    }

    fun link(address: String) {
        prefs.carLifeHotspotBluetoothAddress = address
        refreshAssociation()
        CarLifeService.refreshBluetoothReconnect()
    }

    val confirmation = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val address = pendingAddress
        pendingAddress = null
        if (result.resultCode == Activity.RESULT_OK && address != null) {
            runCatching { checkNotNull(companion.association(address)) }
                .onSuccess { link(address) }.onFailure(::reportFailure)
        }
    }

    LifecycleResumeEffect(Unit) {
        refreshAssociation()
        onPauseOrDispose { }
    }

    fun associate(address: String) {
        choices = emptyList()
        message = null
        runCatching {
            if (companion.association(address) != null) {
                link(address)
                return
            }
            awaitingDialog = true
            companion.associate(address, object : CompanionDeviceManager.Callback() {
                override fun onAssociationPending(intentSender: IntentSender) {
                    if (!active) return
                    awaitingDialog = false
                    pendingAddress = address
                    runCatching { confirmation.launch(IntentSenderRequest.Builder(intentSender).build()) }
                        .onFailure {
                            pendingAddress = null
                            reportFailure(it)
                        }
                }

                override fun onFailure(error: CharSequence?) {
                    if (!active || !awaitingDialog) return
                    awaitingDialog = false
                    message = R.string.car_bt_companion_failed
                }
            })
        }.onFailure {
            awaitingDialog = false
            reportFailure(it)
        }
    }

    fun chooseCar() {
        message = null
        runCatching {
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            val paired = if (adapter?.isEnabled == true) adapter.bondedDevices.orEmpty() else emptySet()
            val confirmedCar = paired.firstOrNull { it.address.equals(confirmedAddress, ignoreCase = true) }
            when {
                confirmedCar != null -> associate(confirmedCar.address)
                confirmedAddress.isNotBlank() || paired.isEmpty() -> message = R.string.car_bt_companion_pair_first
                else -> choices = paired.map { it.address to (it.name ?: it.address) }.sortedBy { it.second }
            }
        }.onFailure(::reportFailure)
    }

    val permissions = arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
    val permissionRequest = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if (permissions.all { result[it] == true }) chooseCar()
        else message = R.string.car_bt_companion_permission
    }

    val linkedAddress = prefs.carLifeHotspotBluetoothAddress
    val wrongCar = association != null && confirmedAddress.isNotBlank() &&
        !confirmedAddress.equals(linkedAddress, ignoreCase = true)
    Column(Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.car_bt_companion_title), style = MaterialTheme.typography.titleSmall)
        Text(
            stringResource(message ?: when {
                wrongCar -> R.string.car_bt_companion_mismatch
                localHotspot && association == null -> R.string.hotspot_local_link_help
                localHotspot && !reconnectEnabled -> R.string.hotspot_local_help
                !reconnectEnabled -> R.string.car_bt_companion_enable_reconnect
                association != null -> R.string.car_bt_companion_bound
                else -> R.string.car_bt_companion_about
            }),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        val boundCar = association
        if (boundCar == null) {
            TextButton(onClick = {
                if (permissions.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) chooseCar()
                else permissionRequest.launch(permissions)
            }, enabled = (reconnectEnabled || localHotspot) && !awaitingDialog && pendingAddress == null) {
                Text(stringResource(R.string.car_bt_companion_bind))
            }
        } else {
            Text(prefs.carLifeHotspotBluetoothAddress, style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = {
                message = null
                if (FTApp.instance.cars.unlinkHotspotBluetooth(prefs.profileId)) {
                    refreshAssociation()
                    CarLifeService.refreshBluetoothReconnect()
                } else message = R.string.car_bt_companion_failed
            }) {
                Text(stringResource(R.string.car_bt_companion_remove))
            }
        }
    }
    if (choices.isNotEmpty()) AlertDialog(
        onDismissRequest = { choices = emptyList() },
        title = { Text(stringResource(R.string.car_bt_companion_choose)) },
        text = {
            Column(Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState())) {
                choices.forEach { (address, name) ->
                    TextButton(onClick = { associate(address) }) {
                        Text(if (name == address) name else "$name\n$address")
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { choices = emptyList() }) { Text(stringResource(R.string.action_cancel)) }
        }
    )
}
