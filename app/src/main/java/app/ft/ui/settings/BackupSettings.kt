package app.ft.ui.settings

import android.content.Intent
import android.net.Uri
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.ft.FTApp
import app.ft.R
import app.ft.core.Prefs
import app.ft.core.AutoBackup
import app.ft.core.Backup
import app.ft.core.CarConnection
import app.ft.core.DiagLog
import app.ft.ui.components.OptionRow
import app.ft.core.Lang
import app.ft.core.Language
import app.ft.core.Looks
import app.ft.ui.car.CarStyles
import app.ft.ui.theme.Localized
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/**
 * Backup and restore settings screen. Supports:
 * - Exporting and restoring all-car JSON backups via Storage Access Framework.
 * - Scheduling automatic backups and choosing a persistent SAF backup directory.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BackupSettings() {
    val context = LocalContext.current
    val prefs = FTApp.instance.prefs
    var autoBackupInterval by remember { mutableStateOf(prefs.autoBackupInterval) }
    var autoBackupInfo by remember { mutableStateOf(AutoBackup.info(context)) }
    var confirmRestoreAuto by remember { mutableStateOf(false) }
    var safFolderName by remember { mutableStateOf(prefs.autoBackupFolderName) }

    fun refreshAutoBackup() {
        autoBackupInfo = AutoBackup.info(context)
    }

    val safFolderLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            runCatching {
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                context.contentResolver.takePersistableUriPermission(uri, flags)
            }
            prefs.autoBackupFolderUri = uri.toString()
            val name = AutoBackup.getFolderDisplayName(context, uri)
            prefs.autoBackupFolderName = name
            safFolderName = name
            AutoBackup.performBackup(context, FTApp.instance.cars, prefs)
            refreshAutoBackup()
            Toast.makeText(context, R.string.backup_saved, Toast.LENGTH_SHORT).show()
        }
    }

    val saveAll = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val ok = runCatching {
            context.contentResolver.openOutputStream(uri)?.use {
                it.write(Backup.everythingAllCars(FTApp.instance.cars, prefs).toByteArray())
            }
            true
        }.getOrDefault(false)
        Toast.makeText(context, context.getString(if (ok) R.string.backup_saved else R.string.backup_failed), Toast.LENGTH_LONG).show()
    }

    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        // Refuse restore while a car session is active or if the active profile changed in the meantime.
        if (CarConnection.isBusy || prefs.profileId != FTApp.instance.prefs.profileId) {
            Toast.makeText(context, R.string.cars_backup_idle, Toast.LENGTH_LONG).show()
            return@rememberLauncherForActivityResult
        }
        val text = runCatching {
            context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
        }.getOrNull()
        val count = if (text == null) 0 else Backup.restore(prefs, text, profiles = FTApp.instance.cars)
        if (count > 0) {
            reloadBackupSettings(prefs)
            refreshAutoBackup()
        }
        if (count > 0) {
            DiagLog.i("Backup", "Restored settings from backup file | restoredCount=$count")
        } else {
            DiagLog.w("Backup", "Could not restore settings from backup file (unreadable or invalid format) | readable=${text != null} restoredCount=0")
        }
        Toast.makeText(
            context,
            if (count > 0) context.getString(R.string.backup_restored, count) else context.getString(R.string.backup_failed),
            Toast.LENGTH_LONG
        ).show()
    }

    Text(stringResource(R.string.backup_about), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { saveAll.launch("FT-all-cars-backup.json") }) { Text(stringResource(R.string.backup_save_all)) }
        TextButton(onClick = {
            if (CarConnection.isBusy) Toast.makeText(context, R.string.cars_backup_idle, Toast.LENGTH_LONG).show()
            else open.launch(arrayOf("application/json", "*/*"))
        }) { Text(stringResource(R.string.backup_load)) }
    }

    Text(stringResource(R.string.backup_auto_title), style = MaterialTheme.typography.titleMedium)
    Text(stringResource(R.string.backup_auto_about), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val intervals = listOf(
            Prefs.AUTO_BACKUP_OFF to R.string.backup_interval_off,
            Prefs.AUTO_BACKUP_AFTER_DRIVE to R.string.backup_interval_drive,
            Prefs.AUTO_BACKUP_DAILY to R.string.backup_interval_daily,
            Prefs.AUTO_BACKUP_WEEKLY to R.string.backup_interval_weekly
        )
        intervals.forEach { (interval, labelRes) ->
            FilterChip(
                selected = autoBackupInterval == interval,
                onClick = {
                    prefs.autoBackupInterval = interval
                    autoBackupInterval = interval
                },
                label = { Text(stringResource(labelRes)) }
            )
        }
    }

    OptionRow(
        title = stringResource(R.string.backup_saf_folder_title),
        value = if (safFolderName.isNotBlank()) safFolderName else stringResource(R.string.backup_saf_folder_none),
        detail = stringResource(R.string.backup_saf_folder_about),
        onClick = { safFolderLauncher.launch(null) }
    )
    if (safFolderName.isNotBlank()) {
        TextButton(onClick = {
            val oldUri = prefs.autoBackupFolderUri
            if (oldUri.isNotEmpty()) {
                runCatching {
                    val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    context.contentResolver.releasePersistableUriPermission(Uri.parse(oldUri), flags)
                }
            }
            prefs.autoBackupFolderUri = ""
            prefs.autoBackupFolderName = ""
            safFolderName = ""
        }) {
            Text(stringResource(R.string.backup_saf_folder_clear))
        }
    }

    val info = autoBackupInfo
    if (info != null) {
        Text(stringResource(R.string.backup_auto_last, info.formattedDate(context), info.carCount),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    } else {
        Text(stringResource(R.string.backup_auto_none),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }

    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { confirmRestoreAuto = true }, enabled = autoBackupInfo != null) {
            Text(stringResource(R.string.backup_restore_auto))
        }
        TextButton(onClick = {
            AutoBackup.performBackup(context, FTApp.instance.cars, prefs)
            refreshAutoBackup()
            Toast.makeText(context, R.string.backup_saved, Toast.LENGTH_SHORT).show()
        }) {
            Text(stringResource(R.string.backup_auto_now))
        }
        TextButton(onClick = {
            val file = AutoBackup.latestFile(context)
            if (file.exists()) {
                val send = Intent(Intent.ACTION_SEND)
                    .setType("application/json")
                    .putExtra(Intent.EXTRA_TEXT, file.readText())
                runCatching { context.startActivity(Intent.createChooser(send, context.getString(R.string.backup_share))) }
            }
        }, enabled = autoBackupInfo != null) {
            Text(stringResource(R.string.backup_share))
        }
    }

    if (confirmRestoreAuto) {
        AlertDialog(
            onDismissRequest = { confirmRestoreAuto = false },
            title = { Localized { Text(stringResource(R.string.backup_restore_auto)) } },
            text = { Localized { Text(stringResource(R.string.backup_restore_confirm)) } },
            confirmButton = {
                Localized {
                    TextButton(onClick = {
                        confirmRestoreAuto = false
                        val count = AutoBackup.restoreLatest(context, FTApp.instance.cars, prefs)
                        if (count > 0) reloadBackupSettings(prefs)
                        Toast.makeText(
                            context,
                            if (count > 0) context.getString(R.string.backup_restored, count) else context.getString(R.string.backup_failed),
                            Toast.LENGTH_LONG
                        ).show()
                    }) {
                        Text(stringResource(R.string.backup_load))
                    }
                }
            },
            dismissButton = {
                Localized {
                    TextButton(onClick = { confirmRestoreAuto = false }) {
                        Text(stringResource(R.string.action_cancel))
                    }
                }
            }
        )
    }
}

/** Export the selected car and share or import its appearance. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun VehicleBackupSettings() {
    val context = LocalContext.current
    val prefs = FTApp.instance.prefs
    var showCode by remember { mutableStateOf(false) }
    var pasting by remember { mutableStateOf(false) }

    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val ok = runCatching {
            context.contentResolver.openOutputStream(uri)?.use { it.write(Backup.vehicle(prefs).toByteArray()) } != null
        }.getOrDefault(false)
        Toast.makeText(context, context.getString(if (ok) R.string.backup_saved else R.string.backup_failed), Toast.LENGTH_LONG).show()
    }

    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        if (CarConnection.isBusy || prefs.profileId != FTApp.instance.prefs.profileId) {
            Toast.makeText(context, R.string.cars_backup_idle, Toast.LENGTH_LONG).show()
            return@rememberLauncherForActivityResult
        }
        val text = runCatching {
            context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
        }.getOrNull()
        if (text != null && Backup.isAllCars(text)) {
            Toast.makeText(context, R.string.cars_backup_full_in_general, Toast.LENGTH_LONG).show()
            return@rememberLauncherForActivityResult
        }
        val count = if (text == null) 0 else Backup.restoreVehicle(prefs, text)
        if (count > 0) reloadBackupSettings(prefs)
        Toast.makeText(
            context,
            if (count > 0) context.getString(R.string.backup_restored, count) else context.getString(R.string.backup_failed),
            Toast.LENGTH_LONG
        ).show()
    }

    Text(stringResource(R.string.cars_backup_about), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { save.launch("FT-settings.json") }) { Text(stringResource(R.string.backup_save)) }
        TextButton(onClick = {
            if (CarConnection.isBusy) Toast.makeText(context, R.string.cars_backup_idle, Toast.LENGTH_LONG).show()
            else open.launch(arrayOf("application/json", "*/*"))
        }) { Text(stringResource(R.string.backup_load)) }
    }

    Text(stringResource(R.string.backup_look_about), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { showCode = true }) { Text(stringResource(R.string.backup_show_code)) }
        TextButton(onClick = { pasting = true }) { Text(stringResource(R.string.backup_paste_code)) }
        TextButton(onClick = {
            val send = Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, Backup.lookLink(prefs))
            runCatching { context.startActivity(Intent.createChooser(send, context.getString(R.string.backup_show_code))) }
        }) { Text(stringResource(R.string.action_share)) }
    }

    if (showCode) {
        val link = remember { Backup.lookLink(prefs) }
        val code = remember(link) { qr(link) }
        AlertDialog(
            onDismissRequest = { showCode = false },
            title = { Localized { Text(stringResource(R.string.backup_show_code)) } },
            text = {
                Localized {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        if (code != null) {
                            Image(code.asImageBitmap(), contentDescription = null, modifier = Modifier.size(260.dp))
                        } else {
                            Text(link, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            },
            confirmButton = { Localized { TextButton(onClick = { showCode = false }) { Text(stringResource(R.string.action_close)) } } }
        )
    }

    if (pasting) {
        var typed by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { pasting = false },
            title = { Localized { Text(stringResource(R.string.backup_paste_code)) } },
            text = {
                Localized {
                    OutlinedTextField(
                        value = typed,
                        onValueChange = { typed = it },
                        singleLine = false,
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                    )
                }
            },
            confirmButton = {
                Localized {
                    TextButton(onClick = {
                        val count = Backup.readLookCode(prefs, typed)
                        if (count > 0) reloadBackupSettings(prefs)
                        pasting = false
                        Toast.makeText(
                            context,
                            if (count > 0) context.getString(R.string.backup_restored, count) else context.getString(R.string.backup_failed),
                            Toast.LENGTH_LONG
                        ).show()
                    }) { Text(stringResource(R.string.action_add)) }
                }
            },
            dismissButton = { Localized { TextButton(onClick = { pasting = false }) { Text(stringResource(R.string.action_cancel)) } } }
        )
    }

}

// Re-apply runtime singletons after restore so UI, theme, and car styles update immediately.
private fun reloadBackupSettings(prefs: Prefs) {
    Lang.init(prefs)
    Lang.set(Language.of(prefs.language))
    Looks.set(prefs.themeMode)
    app.ft.core.PhoneStyle.init(prefs)
    CarStyles.reload()
}

/** Encodes [text] into a 512x512 monochrome QR code bitmap, or returns null on failure. */
private fun qr(text: String): Bitmap? = runCatching {
    val size = 512
    val hints = mapOf(
        com.google.zxing.EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
        com.google.zxing.EncodeHintType.MARGIN to 1
    )
    val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints)
    val bitmap = Bitmap.createBitmap(matrix.width, matrix.height, Bitmap.Config.ARGB_8888)
    for (x in 0 until matrix.width) {
        for (y in 0 until matrix.height) {
            bitmap.setPixel(x, y, if (matrix.get(x, y)) AndroidColor.BLACK else AndroidColor.WHITE)
        }
    }
    bitmap
}.getOrNull()
