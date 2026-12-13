package app.ft.ui.cars

import androidx.compose.foundation.layout.Arrangement
import app.ft.ui.components.titleProbe
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.ft.FTApp
import app.ft.R
import app.ft.carlife.CarLifeService
import app.ft.core.CarConnection
import app.ft.core.CarModel
import app.ft.core.CarProfile
import app.ft.core.CarProfiles
import app.ft.core.CarProtocol
import app.ft.ui.components.example
import app.ft.ui.car.CarIcons
import app.ft.ui.components.Option
import app.ft.ui.components.OptionRow
import app.ft.ui.settings.OpenOnConnectSetting
import app.ft.core.Prefs
import app.ft.ui.car.tileLabel
import app.ft.ui.settings.defaultPictureSummary
import app.ft.ui.settings.SettingsPage

/**
 * Manages saved car profiles: list overview, profile creation ([NEW_CAR]), and per-car
 * connection/settings detail view. Profile switching, editing, and deletion are locked while
 * a projection session ([CarConnection.busy]) is active.
 */
@Composable
fun CarsScreen(
    pad: PaddingValues,
    page: String?,
    onOpen: (String?) -> Unit,
    onOpenSettings: (SettingsPage) -> Unit,
    onConnect: () -> Unit
) {
    val context = LocalContext.current
    val cars = FTApp.instance.cars
    val state by cars.state.collectAsStateWithLifecycle()
    val busy by CarConnection.busy.collectAsStateWithLifecycle()
    val adding = page == NEW_CAR
    val detailId = page.takeUnless { adding }
    var editName by rememberSaveable { mutableStateOf(false) }
    var deleteId by rememberSaveable { mutableStateOf<String?>(null) }
    var failed by rememberSaveable { mutableStateOf(false) }
    val profile = state.profiles.firstOrNull { it.id == detailId }
    val carsList = rememberLazyListState()
    val profileList = rememberSaveable(profile?.id, saver = LazyListState.Saver) { LazyListState() }

    fun select(id: String): Boolean {
        val success = !CarConnection.isBusy && cars.select(id)
        failed = !success
        return success
    }

    val contentPadding = PaddingValues(
        start = 16.dp,
        end = 16.dp,
        top = pad.calculateTopPadding() + 12.dp,
        bottom = pad.calculateBottomPadding() + 24.dp
    )
    if (adding) {
        CreateCarScreen(
            contentPadding = contentPadding,
            busy = busy,
            failed = failed,
            onDisconnect = { CarConnection.switchOff(context) },
            defaults = cars.newCarDefaults,
            onOpenDefaults = { onOpenSettings(SettingsPage.NEW_CAR_DEFAULTS) },
            onCreate = { name, model, protocol, mode ->
                val id = if (CarConnection.isBusy) null else cars.create(name, model, protocol, mode)
                failed = id == null
                if (id != null) onOpen(id)
                id != null
            }
        )
    } else {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = if (profile == null) carsList else profileList,
            contentPadding = contentPadding,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (profile == null) {
                item {
                    FilledTonalButton(onClick = { failed = false; onOpen(NEW_CAR) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.padding(end = 8.dp).size(20.dp))
                        Text(stringResource(R.string.cars_add))
                    }
                }
                if (busy) item { ConnectionLock { CarConnection.switchOff(context) } }
                if (failed) item { OperationError() }
                items(state.profiles, key = { it.id }) { car ->
                    CarProfileCard(car, car.id == state.activeId) {
                        failed = false
                        onOpen(car.id)
                    }
                }
            } else {
                val selected = profile.id == state.activeId
                item {
                    Card(shape = RoundedCornerShape(24.dp), colors = CardDefaults.cardColors(containerColor = app.ft.ui.theme.sectionCardColor())) {
                        CarIllustration(profile.model.illustration)
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(profile.displayName(), style = MaterialTheme.typography.headlineSmall)
                            Text(stringResource(profile.model.title), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (selected) SelectedCarLabel()
                        }
                    }
                }
                if (busy) item { ConnectionLock { CarConnection.switchOff(context) } }
                if (failed) item { OperationError() }
                if (!selected) item {
                    Text(
                        stringResource(R.string.cars_unselected_about),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!selected) OutlinedButton(
                            onClick = { select(profile.id) }, enabled = !busy, modifier = Modifier.fillMaxWidth()
                        ) { Text(stringResource(R.string.cars_select)) }
                        Button(
                            onClick = {
                                if (!CarConnection.isBusy && (cars.state.value.activeId == profile.id || select(profile.id))) onConnect()
                            },
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(stringResource(if (selected) R.string.cars_connect else R.string.cars_select_connect))
                        }
                    }
                }
                item {
                    CarsSection(stringResource(R.string.cars_profile)) {
                        OptionRow(stringResource(R.string.cars_name), profile.displayName(), enabled = !busy) { editName = true }
                        CarsChoice(
                            title = stringResource(R.string.cars_model),
                            options = CarModel.entries.map { Option(stringResource(it.title)) },
                            chosen = CarModel.entries.indexOf(profile.model),
                            enabled = !busy
                        ) { index ->
                            if (!CarConnection.isBusy) failed = !cars.update(profile.id, profile.name, CarModel.entries[index])
                        }
                    }
                }
                item {
                    CarsSection(stringResource(R.string.cars_connection)) {
                        CarsChoice(
                            title = stringResource(R.string.cars_protocol),
                            options = CarProtocol.entries.map { Option(stringResource(it.title), it.example()) },
                            chosen = CarProtocol.entries.indexOf(profile.protocol),
                            enabled = !busy
                        ) { index ->
                            if (CarConnection.isBusy) return@CarsChoice
                            val chosen = CarProtocol.entries[index]
                            if (cars.state.value.activeId == profile.id) {
                                CarConnection.selectProtocol(context, chosen)
                            } else {
                                cars.prefsFor(profile.id)?.carProtocol = chosen
                            }
                        }
                        if (profile.protocol == CarProtocol.CARLIFE) {
                            CarsChoice(
                                title = stringResource(R.string.cars_transport),
                                options = transportOptions(),
                                chosen = profile.linkMode.coerceIn(0, 2),
                                enabled = !busy
                            ) { mode ->
                                if (CarConnection.isBusy) return@CarsChoice
                                cars.prefsFor(profile.id)?.let { prefs ->
                                    if (prefs.linkMode != mode) {
                                        prefs.linkMode = mode
                                        if (cars.state.value.activeId == profile.id && CarLifeService.state.value.running) {
                                            CarConnection.startAuto(context)
                                        }
                                    }
                                }
                            }
                        } else Text(
                            stringResource(R.string.cars_iccoa_transport),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 8.dp)
                        )
                        cars.prefsFor(profile.id)?.let { carPrefs ->
                            OpenOnConnectSetting(carPrefs, enabled = !busy)
                        }
                        CarsSwitch(stringResource(R.string.cars_autoconnect), profile.autoConnect, enabled = !busy) { enabled ->
                            if (!CarConnection.isBusy) cars.prefsFor(profile.id)?.autoConnect = enabled
                        }
                    }
                }
                item {
                    CarsSection(stringResource(R.string.cars_settings)) {
                        val pages = SettingsPage.forVehicle(profile.protocol)
                        pages.forEachIndexed { index, page ->
                            OptionRow(
                                stringResource(page.title),
                                stringResource(page.about),
                                enabled = selected && !busy
                            ) {
                                if (!CarConnection.isBusy && cars.state.value.activeId == profile.id) {
                                    onOpenSettings(page)
                                }
                            }
                            if (index != pages.lastIndex) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                        }
                    }
                }
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        TextButton(
                            onClick = { deleteId = profile.id },
                            // Prevent deleting the active profile or the sole remaining profile.
                            enabled = !selected && !busy && state.profiles.size > 1,
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(stringResource(R.string.cars_delete)) }
                        if (selected || state.profiles.size <= 1) Text(
                            stringResource(if (state.profiles.size <= 1) R.string.cars_delete_last else R.string.cars_delete_selected),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }

    if (editName && profile != null && !busy) {
        CarNameDialog(profile, onDismiss = { editName = false }) { name ->
            if (!CarConnection.isBusy) failed = !cars.update(profile.id, name, profile.model)
            editName = false
        }
    }
    state.profiles.firstOrNull { it.id == deleteId }?.let { deleting ->
        AlertDialog(
            onDismissRequest = { deleteId = null },
            title = { Text(stringResource(R.string.cars_delete_title, deleting.displayName())) },
            text = { Text(stringResource(R.string.cars_delete_about)) },
            confirmButton = {
                TextButton(onClick = {
                    val success = !CarConnection.isBusy && cars.delete(deleting.id)
                    failed = !success
                    if (success) onOpen(null)
                    deleteId = null
                }, enabled = !busy && deleting.id != state.activeId) { Text(stringResource(R.string.cars_delete)) }
            },
            dismissButton = { TextButton(onClick = { deleteId = null }) { Text(stringResource(R.string.action_cancel)) } }
        )
    }
}

@Composable
private fun CarProfileCard(profile: CarProfile, selected: Boolean, onClick: () -> Unit) {
    Card(
        onClick = onClick,
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = app.ft.ui.theme.sectionCardColor())
    ) {
        CarIllustration(profile.model.illustration)
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(profile.displayName(), maxLines = 1, overflow = TextOverflow.Ellipsis, onTextLayout = titleProbe, style = MaterialTheme.typography.titleLarge)
            val connection = stringResource(profile.protocol.title) + " · " + stringResource(
                if (profile.protocol == CarProtocol.ICCOA) R.string.cars_transport_wireless else transportTitle(profile.linkMode)
            )
            Text(connection, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (selected) SelectedCarLabel()
        }
    }
}

@Composable
private fun CreateCarScreen(
    contentPadding: PaddingValues,
    busy: Boolean,
    failed: Boolean,
    onDisconnect: () -> Unit,
    defaults: Prefs,
    onOpenDefaults: () -> Unit,
    onCreate: (String, CarModel, CarProtocol, Int) -> Boolean
) {
    var name by rememberSaveable { mutableStateOf("") }
    var model by rememberSaveable { mutableStateOf(CarModel.OTHER) }
    var chosenProtocol by rememberSaveable { mutableStateOf<CarProtocol?>(null) }
    var chosenMode by rememberSaveable { mutableStateOf<Int?>(null) }
    val protocol = chosenProtocol ?: defaults.carProtocol
    val mode = chosenMode ?: defaults.linkMode.coerceIn(0, 2)
    val context = LocalContext.current
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = contentPadding,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (busy) item { ConnectionLock(onDisconnect) }
        if (failed) item { OperationError() }
        item {
            Card(shape = RoundedCornerShape(24.dp), colors = CardDefaults.cardColors(containerColor = app.ft.ui.theme.sectionCardColor())) { CarIllustration(model.illustration) }
        }
        item {
            CarsSection(stringResource(R.string.cars_profile)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.cars_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                CarsChoice(
                    title = stringResource(R.string.cars_model),
                    options = CarModel.entries.map { Option(stringResource(it.title)) },
                    chosen = CarModel.entries.indexOf(model)
                ) { model = CarModel.entries[it] }
            }
        }
        item {
            CarsSection(stringResource(R.string.cars_connection)) {
                CarsChoice(
                    title = stringResource(R.string.cars_protocol),
                    options = CarProtocol.entries.map { Option(stringResource(it.title), it.example()) },
                    chosen = CarProtocol.entries.indexOf(protocol)
                ) { chosenProtocol = CarProtocol.entries[it] }
                if (protocol == CarProtocol.CARLIFE) {
                    CarsChoice(stringResource(R.string.cars_transport), transportOptions(), mode) { chosenMode = it }
                } else Text(
                    stringResource(R.string.cars_iccoa_transport),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        item {
            CarsSection(stringResource(R.string.settings_car_defaults)) {
                val launch = defaults.openOnConnect.takeIf { it.isNotEmpty() }?.let { tileLabel(context, it) }
                    ?: stringResource(R.string.connect_open_none)
                Text(stringResource(R.string.cars_default_setting, stringResource(R.string.connect_open), launch),
                    style = MaterialTheme.typography.bodyMedium)
                Text(defaultPictureSummary(defaults), style = MaterialTheme.typography.bodyMedium)
                val auto = stringResource(if (defaults.autoConnect) R.string.state_on else R.string.state_off)
                Text(stringResource(R.string.cars_default_setting, stringResource(R.string.cars_autoconnect), auto),
                    style = MaterialTheme.typography.bodyMedium)
                if (protocol == CarProtocol.CARLIFE) {
                    Text(stringResource(R.string.cars_default_buffer, defaults.carAudioBufferSeconds),
                        style = MaterialTheme.typography.bodyMedium)
                }
                OutlinedButton(onClick = onOpenDefaults, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.cars_edit_defaults))
                }
            }
        }
        item {
            Button(
                onClick = {
                    if (onCreate(name.trim(), model, protocol, mode)) {
                        name = ""
                        model = CarModel.OTHER
                        chosenProtocol = null
                        chosenMode = null
                    }
                },
                enabled = name.isNotBlank() && !busy,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(stringResource(R.string.cars_create))
            }
        }
    }
}

@Composable
private fun CarNameDialog(profile: CarProfile, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    val initialName = profile.displayName()
    var name by rememberSaveable(profile.id) { mutableStateOf(initialName) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.cars_edit)) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(stringResource(R.string.cars_name)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = { TextButton(onClick = { onSave(name.trim()) }, enabled = name.isNotBlank()) { Text(stringResource(R.string.cars_save)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } }
    )
}

@Composable
private fun ConnectionLock(onDisconnect: () -> Unit) {
    Card(
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer, contentColor = MaterialTheme.colorScheme.onSecondaryContainer)
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.cars_locked_title), maxLines = 1, overflow = TextOverflow.Ellipsis, onTextLayout = titleProbe, style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.cars_locked_about), style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(onClick = onDisconnect, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.cars_disconnect)) }
        }
    }
}

@Composable
private fun OperationError() {
    Text(stringResource(R.string.cars_operation_failed), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
}

@Composable
private fun transportOptions() = (0..2).map { Option(stringResource(transportTitle(it))) }

/** Route sentinel passed as `page` to [CarsScreen] to open the new-car creation form. */
const val NEW_CAR = "+new"

/** Resolves the legacy default profile name to a localized "My Car" label for display. */
@Composable
internal fun CarProfile.displayName(): String = if (id == CarProfiles.LEGACY_ID && name == CarProfiles.DEFAULT_NAME) stringResource(R.string.cars_my_car) else name
