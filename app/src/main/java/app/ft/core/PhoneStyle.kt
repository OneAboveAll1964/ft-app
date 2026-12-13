package app.ft.core

import androidx.compose.runtime.compositionLocalOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** CompositionLocal indicating whether frosted glass (Haze) styling is active for the phone UI. */
val LocalGlassPhoneUi = compositionLocalOf { false }

/** Holds and persists the user's phone UI style preferences for reactive Compose observation. */
object PhoneStyle {
    private lateinit var prefs: Prefs
    private val _glass = MutableStateFlow(false)
    val glass = _glass.asStateFlow()

    fun init(prefs: Prefs) {
        this.prefs = prefs
        _glass.value = prefs.glassPhoneUi
    }

    /** Persists [value] and emits it to [glass] subscribers. */
    fun setGlass(value: Boolean) {
        prefs.glassPhoneUi = value
        _glass.value = value
    }
}
