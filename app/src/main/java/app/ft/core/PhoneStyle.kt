package app.ft.core

import androidx.compose.runtime.compositionLocalOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** CompositionLocal indicating whether the modern phone UI layout is active. */
val LocalModernPhoneUi = compositionLocalOf { false }

/** CompositionLocal indicating whether frosted glass (Haze) styling is active for the phone UI. */
val LocalGlassPhoneUi = compositionLocalOf { false }

/** Holds and persists the user's phone UI style preferences for reactive Compose observation. */
object PhoneStyle {
    private lateinit var prefs: Prefs
    private val _modern = MutableStateFlow(false)
    val modern = _modern.asStateFlow()
    private val _glass = MutableStateFlow(false)
    val glass = _glass.asStateFlow()

    /** Binds [prefs] and publishes the initial `modernPhoneUi` and `glassPhoneUi` flags. */
    fun init(prefs: Prefs) {
        this.prefs = prefs
        _modern.value = prefs.modernPhoneUi
        _glass.value = prefs.glassPhoneUi
    }

    /** Persists [value] and emits it to [modern] subscribers. */
    fun setModern(value: Boolean) {
        prefs.modernPhoneUi = value
        _modern.value = value
    }

    /** Persists [value] and emits it to [glass] subscribers. */
    fun setGlass(value: Boolean) {
        prefs.glassPhoneUi = value
        _glass.value = value
    }
}
