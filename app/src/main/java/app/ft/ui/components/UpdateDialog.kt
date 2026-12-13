package app.ft.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import app.ft.R
import app.ft.core.Updater
import app.ft.core.Updater.State

/** Shows the GitHub update flow: what's new, download progress, the install permission and errors. */
@Composable
fun UpdateDialog() {
    if (!Updater.supported) return
    val context = LocalContext.current
    val state by Updater.state.collectAsState()
    val busy = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false)
    when (val s = state) {
        State.Idle, State.Checking -> Unit
        State.UpToDate -> AlertDialog(
            onDismissRequest = Updater::dismiss,
            text = { Text(stringResource(R.string.update_up_to_date)) },
            confirmButton = { TextButton(onClick = Updater::dismiss) { Text(stringResource(R.string.action_close)) } }
        )
        is State.Available -> AlertDialog(
            onDismissRequest = Updater::dismiss,
            title = { Text(stringResource(R.string.update_available_title, s.release.version)) },
            text = {
                val notes = plainNotes(s.release.notes)
                if (notes.isNotBlank()) {
                    Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                        Text(notes, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            },
            confirmButton = { TextButton(onClick = { Updater.download(context, s.release) }) { Text(stringResource(R.string.update_now)) } },
            dismissButton = {
                if (s.manual) TextButton(onClick = Updater::dismiss) { Text(stringResource(R.string.action_not_now)) }
                else TextButton(onClick = { Updater.skip(context) }) { Text(stringResource(R.string.update_skip)) }
            }
        )
        is State.Downloading -> AlertDialog(
            onDismissRequest = {},
            properties = busy,
            title = { Text(stringResource(R.string.update_downloading, s.release.version)) },
            text = {
                if (s.progress > 0f) LinearProgressIndicator(progress = { s.progress }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
                else LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
            },
            confirmButton = { TextButton(onClick = Updater::dismiss) { Text(stringResource(R.string.action_cancel)) } }
        )
        is State.Installing -> AlertDialog(
            onDismissRequest = Updater::dismiss,
            title = { Text(stringResource(R.string.update_installing, s.release.version)) },
            text = { LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp)) },
            confirmButton = { TextButton(onClick = Updater::dismiss) { Text(stringResource(R.string.action_close)) } }
        )
        is State.NeedsPermission -> AlertDialog(
            onDismissRequest = Updater::dismiss,
            text = { Text(stringResource(R.string.update_permission_body)) },
            confirmButton = { TextButton(onClick = { Updater.openInstallPermission(context) }) { Text(stringResource(R.string.action_allow)) } },
            dismissButton = { TextButton(onClick = Updater::dismiss) { Text(stringResource(R.string.action_cancel)) } }
        )
        is State.Failed -> AlertDialog(
            onDismissRequest = Updater::dismiss,
            text = { Text(stringResource(R.string.update_failed)) },
            confirmButton = {
                TextButton(onClick = { s.release?.let { Updater.download(context, it) } ?: Updater.check(context) }) {
                    Text(stringResource(R.string.update_try_again))
                }
            },
            dismissButton = { TextButton(onClick = Updater::dismiss) { Text(stringResource(R.string.action_close)) } }
        )
    }
}

/** Turns the GitHub release's Markdown into plain lines that read well in a dialog. */
private fun plainNotes(markdown: String): String = markdown.lines()
    .map { line ->
        line.trim()
            .replace(Regex("^#{1,6}\\s*"), "")
            .replace(Regex("^[-*]\\s+"), "• ")
            .replace(Regex("\\*\\*(.+?)\\*\\*"), "$1")
            .replace(Regex("`([^`]+)`"), "$1")
            .replace(Regex("\\[([^]]+)]\\([^)]+\\)"), "$1")
    }
    .filterNot { it.startsWith("<!--") || it.startsWith("---") }
    .joinToString("\n")
    .replace(Regex("\n{3,}"), "\n\n")
    .trim()
