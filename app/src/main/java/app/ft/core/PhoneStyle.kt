package app.ft.core

import androidx.compose.runtime.compositionLocalOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** CompositionLocal indicating whether the modern phone UI layout is active. */
val LocalModernPhoneUi = compositionLocalOf { false }

/** Holds and persists the user's phone UI style preference for reactive Compose observation. */
object PhoneStyle {
    private lateinit var prefs: Prefs
    private val _modern = MutableStateFlow(false)
    val modern = _modern.asStateFlow()

    /** Binds [prefs] and publishes the initial `modernPhoneUi` flag. */
    fun init(prefs: Prefs) {
        this.prefs = prefs
        _modern.value = prefs.modernPhoneUi
    }

    /** Persists [value] and emits it to [modern] subscribers. */
    fun setModern(value: Boolean) {
        prefs.modernPhoneUi = value
        _modern.value = value
    }
}
