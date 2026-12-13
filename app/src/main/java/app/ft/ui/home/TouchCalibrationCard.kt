package app.ft.ui.home

import android.content.ClipData
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import app.ft.FTApp
import app.ft.R
import app.ft.ui.components.DisclosureArrow
import app.ft.ui.components.disclosure
import app.ft.projection.TouchProbe
import app.ft.core.CarProfile
import app.ft.core.CarProfiles
import app.ft.core.CarProtocol
import app.ft.iccoa.IccoaService
import app.ft.projection.CarControls
import app.ft.projection.CarTouchCalibration
import app.ft.projection.TouchCalibrationFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TouchCalibrationCard(car: CarProfile, projecting: Boolean, projectionModeOpen: Boolean, canProbe: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by CarTouchCalibration.state.collectAsState()
    val probe by TouchProbe.state.collectAsState()
    val revision by CarTouchCalibration.savedRevision.collectAsState()
    val saved = remember(car.id, revision) { CarTouchCalibration.saved(context, car.id) }
    val carName = if (car.id == CarProfiles.LEGACY_ID && car.name == CarProfiles.DEFAULT_NAME)
        stringResource(R.string.cars_my_car) else car.name
    val calibrating = state.profileId == car.id && state.step > 0
    val completed = state.profileId == car.id && state.completed
    var expanded by rememberSaveable(car.id) { mutableStateOf(false) }
    var pickerProfile by rememberSaveable { mutableStateOf<String?>(null) }
    var pending by remember(car.id) { mutableStateOf<TouchCalibrationFile?>(null) }

    fun selectedCar(): CarProfile? {
        val cars = FTApp.instance.cars.state.value
        return cars.profiles.firstOrNull { it.id == cars.activeId && it.protocol == CarProtocol.ICCOA }
    }

    fun notify(message: Int) = Toast.makeText(context, message, Toast.LENGTH_SHORT).show()

    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val profile = pickerProfile
        pickerProfile = null
        if (uri != null && profile != null) {
            scope.launch {
                val file = withContext(Dispatchers.IO) {
                    runCatching { context.contentResolver.openInputStream(uri)?.use { TouchCalibrationFile.read(it) } }.getOrNull()
                }
                val selected = selectedCar()
                when {
                    selected?.id != profile || selected.id != car.id -> notify(R.string.touch_cal_import_unavailable)
                    file == null -> notify(R.string.touch_cal_import_invalid)
                    !file.matches(selected.model) -> notify(R.string.touch_cal_import_model)
                    else -> pending = file
                }
            }
        }
    }

    Card(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth()
                .disclosure(expanded) { expanded = !expanded }
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(stringResource(if (canProbe) R.string.check_touch else R.string.touch_cal_title), style = MaterialTheme.typography.labelLarge)
                Text(
                    stringResource(R.string.touch_cal_about),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            DisclosureArrow(expanded)
        }
        if (!expanded) return@Card

        Column(
            Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (canProbe) {
                TouchProbeButton()
                Text(stringResource(R.string.touch_cal_title), style = MaterialTheme.typography.labelLarge)
            }
            val hint = when {
                calibrating && state.retry && state.step == 1 -> stringResource(R.string.touch_cal_retry)
                calibrating -> stringResource(R.string.touch_cal_step, state.step)
                completed -> stringResource(R.string.touch_cal_complete)
                !projecting -> stringResource(R.string.touch_cal_connect)
                projectionModeOpen -> stringResource(R.string.touch_cal_open_ft_hint)
                else -> stringResource(R.string.touch_cal_ready)
            }
            Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (calibrating) {
                TextButton(onClick = CarTouchCalibration::cancel) {
                    Text(stringResource(R.string.action_cancel))
                }
            } else if (projecting && projectionModeOpen) {
                FilledTonalButton(onClick = CarControls::goHome) {
                    Text(stringResource(R.string.touch_cal_open_ft))
                }
            } else {
                FilledTonalButton(enabled = projecting && probe == null, onClick = IccoaService::calibrateTouch) {
                    Text(stringResource(R.string.touch_cal_start))
                }
            }
            if (!calibrating && !completed && saved.isNotEmpty()) {
                Text(stringResource(R.string.touch_cal_saved), style = MaterialTheme.typography.labelLarge)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (saved.isNotEmpty()) {
                    TextButton(enabled = !calibrating, onClick = {
                        scope.launch {
                            val uri = withContext(Dispatchers.IO) {
                                runCatching {
                                    val directory = File(context.cacheDir, "touch-calibrations").apply { mkdirs() }
                                    val file = File.createTempFile("FT-touch-calibration-", ".json", directory)
                                    file.writeText(TouchCalibrationFile(TouchCalibrationFile.knownModel(car.model), saved).encode())
                                    FileProvider.getUriForFile(context, "${context.packageName}.touch-calibration-files", file)
                                }.getOrNull()
                            }
                            val shared = uri != null && runCatching {
                                val send = Intent(Intent.ACTION_SEND)
                                    .setType("application/json")
                                    .putExtra(Intent.EXTRA_STREAM, uri)
                                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    .apply { clipData = ClipData.newRawUri("FT touch calibration", uri) }
                                context.startActivity(Intent.createChooser(send, context.getString(R.string.touch_cal_share)))
                            }.isSuccess
                            if (!shared) notify(R.string.touch_cal_share_failed)
                        }
                    }) {
                        Text(stringResource(R.string.touch_cal_share))
                    }
                }
                TextButton(enabled = !calibrating, onClick = {
                    pickerProfile = car.id
                    open.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
                }) {
                    Text(stringResource(R.string.touch_cal_import))
                }
                if (projecting && !projectionModeOpen) {
                    TextButton(enabled = !calibrating, onClick = IccoaService::resetTouchCalibration) {
                        Text(stringResource(R.string.touch_cal_reset))
                    }
                }
            }
        }
    }

    pending?.let { file ->
        val resolutions = file.calibrations.joinToString { "${it.width}×${it.height}" }
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text(stringResource(R.string.touch_cal_import)) },
            text = {
                Text(
                    stringResource(R.string.touch_cal_import_confirm, carName, resolutions),
                    modifier = Modifier.verticalScroll(rememberScrollState())
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pending = null
                    val selected = selectedCar()
                    when {
                        selected?.id != car.id || CarTouchCalibration.state.value.step > 0 ->
                            notify(R.string.touch_cal_import_unavailable)
                        !file.matches(selected.model) -> notify(R.string.touch_cal_import_model)
                        else -> {
                            CarTouchCalibration.save(context, car.id, file.calibrations)
                            notify(R.string.touch_cal_import_done)
                        }
                    }
                }) { Text(stringResource(R.string.touch_cal_import_apply)) }
            },
            dismissButton = {
                TextButton(onClick = { pending = null }) { Text(stringResource(R.string.action_cancel)) }
            }
        )
    }
}

@Composable
internal fun TouchProbeButton() {
    val probe by TouchProbe.state.collectAsState()
    val calibration by CarTouchCalibration.state.collectAsState()
    TextButton(
        enabled = calibration.step == 0,
        onClick = { if (probe == null) TouchProbe.start() else TouchProbe.stop() }
    ) {
        Text(stringResource(if (probe == null) R.string.touch_probe_start else R.string.touch_probe_stop))
    }
}
