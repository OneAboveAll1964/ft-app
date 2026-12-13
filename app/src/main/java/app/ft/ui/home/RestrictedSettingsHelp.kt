package app.ft.ui.home

import androidx.compose.foundation.Image
import app.ft.ui.components.titleProbe
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.ft.R

@Composable
internal fun RestrictedSettingsHelp() {
    val context = LocalContext.current
    var open by rememberSaveable { mutableStateOf(false) }
    val title = stringResource(R.string.ft_access_help)
    HorizontalDivider(Modifier.padding(top = 8.dp))
    TextButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) {
        Text(title, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
    }
    if (!open) return
    AlertDialog(
        onDismissRequest = { open = false },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, onTextLayout = titleProbe, style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.ft_access_warning))
                Text(stringResource(R.string.ft_access_menu))
                Text(stringResource(R.string.ft_access_return,
                    stringResource(R.string.touch_service_label), stringResource(R.string.aa_starter_service_label)))
                if (androidx.compose.ui.platform.LocalConfiguration.current.locales[0].language == "ru") {
                    var showImages by rememberSaveable { mutableStateOf(false) }
                    TextButton(onClick = { showImages = !showImages }) {
                        Text(stringResource(if (showImages) R.string.ft_hide_examples else R.string.ft_show_examples))
                    }
                    if (showImages) {
                        Image(painterResource(R.drawable.ft_restricted_services), null, Modifier.fillMaxWidth())
                        Image(painterResource(R.drawable.ft_app_info_menu), null, Modifier.fillMaxWidth())
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { Fixes.open(context, Fixes.appSettings(context)) }) {
                Text(stringResource(R.string.ft_access_open))
            }
        },
        dismissButton = {
            TextButton(onClick = { open = false }) { Text(stringResource(R.string.action_close)) }
        }
    )
}
