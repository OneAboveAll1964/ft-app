package app.ft.ui.components

import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import app.ft.FTApp
import app.ft.core.CarProtocol

/**
 * Observes the active [CarProtocol] stored in app preferences and triggers recomposition
 * whenever the `"carProtocol"` preference changes (or preferences are cleared, `key == null`).
 */
@Composable
fun rememberCarProtocol(): CarProtocol {
    val prefs = FTApp.instance.prefs
    var protocol by remember { mutableStateOf(prefs.carProtocol) }
    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == "carProtocol") protocol = prefs.carProtocol
        }
        prefs.registerListener(listener)
        // Re-sync in case the preference changed between initial composition and effect attachment.
        protocol = prefs.carProtocol
        onDispose { prefs.unregisterListener(listener) }
    }
    return protocol
}
