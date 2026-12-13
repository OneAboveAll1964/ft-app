package app.ft.ui.settings

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import app.ft.R
import app.ft.ui.components.Option
import app.ft.ui.components.PickSetting
import app.ft.ui.theme.Localized

@Composable
internal fun SecondsSetting(
    title: String,
    about: String?,
    inputLabel: String,
    initial: Int,
    presets: List<Int>,
    range: IntRange,
    detail: String? = null,
    onChange: (Int) -> Unit
) {
    var current by remember(initial) { mutableIntStateOf(initial) }
    var editing by rememberSaveable { mutableStateOf(false) }
    val preset = presets.indexOf(current)
    val custom = if (preset < 0) stringResource(R.string.car_join_timeout_custom_value, current)
        else stringResource(R.string.car_join_timeout_custom)
    val options = listOf(Option(custom)) + presets.map { Option(stringResource(R.string.car_join_timeout_seconds, it)) }
    PickSetting(title, options, preset + 1, about = about, detail = detail) { index ->
        if (index == 0) {
            editing = true
        } else {
            current = presets[index - 1]
            onChange(current)
        }
    }
    if (editing) {
        var text by rememberSaveable { mutableStateOf(current.toString()) }
        val seconds = text.trim().toIntOrNull()
        val valid = seconds != null && seconds in range
        val focus = remember { FocusRequester() }
        fun save() {
            if (!valid) return
            current = seconds
            onChange(seconds)
            editing = false
        }
        AlertDialog(
            onDismissRequest = { editing = false },
            title = { Localized { Text(title) } },
            text = {
                Localized {
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        label = { Text(inputLabel) },
                        supportingText = {
                            Text(stringResource(R.string.car_join_timeout_range,
                                range.first, range.last))
                        },
                        isError = text.isNotEmpty() && !valid,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { save() }),
                        modifier = Modifier.fillMaxWidth().focusRequester(focus)
                    )
                    LaunchedEffect(Unit) { focus.requestFocus() }
                }
            },
            confirmButton = {
                Localized {
                    TextButton(onClick = { save() }, enabled = valid) { Text(stringResource(R.string.action_done)) }
                }
            },
            dismissButton = {
                Localized {
                    TextButton(onClick = { editing = false }) { Text(stringResource(R.string.action_cancel)) }
                }
            }
        )
    }
}
