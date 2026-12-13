package app.ft.core

import android.app.UiModeManager
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import android.os.LocaleList
import android.text.TextUtils
import android.view.View
import androidx.annotation.StringRes
import app.ft.FTApp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale

/**
 * Supported UI languages with their persisted preference [key] and BCP-47 [tag].
 *
 * RTL languages append `-u-nu-latn` so numbers render with Latin/Western digits
 * consistently across dashboards and telemetry readouts.
 */
enum class Language(val key: String, val tag: String?) {
    SYSTEM("", null),
    ENGLISH("en", "en"),
    ARABIC("ar", "ar-u-nu-latn"),
    SORANI("ckb", "ckb-u-nu-latn"),
    BADINI("kmr", "kmr-Arab-u-nu-latn"),
    RUSSIAN("ru", "ru"),
    CHINESE("zh-CN", "zh-Hans-CN"),
    GERMAN("de", "de"),
    SPANISH("es", "es"),
    UKRAINIAN("uk", "uk"),
    POLISH("pl", "pl"),
    ITALIAN("it", "it"),
    PORTUGUESE("pt", "pt-BR");

    companion object {
        /** Resolves a persisted language [key], falling back to [SYSTEM] if unknown. */
        fun of(key: String): Language = entries.firstOrNull { it.key == key } ?: SYSTEM
    }
}

/** Manages the active app [Language], RTL layout direction, and localized [Context] wrapping. */
object Lang {
    private val _current = MutableStateFlow(Language.SYSTEM)
    val current: StateFlow<Language> = _current

    /** Loads the saved language preference into [current]. */
    fun init(prefs: Prefs) {
        _current.value = Language.of(prefs.language)
    }

    /** Persists [language] and updates [current] immediately. */
    fun set(language: Language) {
        FTApp.instance.prefs.language = language.key
        _current.value = language
    }

    /** Returns the [Locale] for [language], or the system's primary locale for [Language.SYSTEM]. */
    fun locale(language: Language = current.value): Locale =
        language.tag?.let { Locale.forLanguageTag(it) } ?: Resources.getSystem().configuration.locales[0]

    /** Returns whether [language] uses right-to-left layout direction. */
    fun rtl(language: Language = current.value): Boolean = when (language) {
        Language.ARABIC, Language.SORANI, Language.BADINI -> true
        Language.ENGLISH, Language.RUSSIAN, Language.CHINESE, Language.GERMAN,
        Language.SPANISH, Language.UKRAINIAN, Language.POLISH, Language.ITALIAN,
        Language.PORTUGUESE -> false
        Language.SYSTEM -> TextUtils.getLayoutDirectionFromLocale(locale(language)) == View.LAYOUT_DIRECTION_RTL
    }

    /**
     * Wraps [base] with a [Configuration] overridden to [language].
     *
     * Returns [base] unchanged when [Language.SYSTEM] is selected.
     */
    fun wrap(base: Context, language: Language = current.value, config: Configuration? = null): Context {
        if (language == Language.SYSTEM) return base
        val c = Configuration(config ?: base.resources.configuration)
        val loc = locale(language)
        c.setLocales(LocaleList(loc))
        // Force layout direction using well-known locales because some dialects (e.g. ckb/kmr)
        // are not recognized as RTL by all Android framework versions.
        c.setLayoutDirection(if (rtl(language)) Locale("ar") else Locale.ENGLISH)
        return Localized(base, base.createConfigurationContext(c).resources)
    }

    /** Formats string resource [id] using the active app language. */
    fun str(@StringRes id: Int, vararg args: Any): String = wrap(FTApp.instance).getString(id, *args)

    private class Localized(base: Context, private val res: Resources) : ContextWrapper(base) {
        override fun getResources(): Resources = res
    }
}

/** Manages the app's light/dark theme preference and syncs it with [UiModeManager] on Android 12+. */
object Looks {
    const val AUTO = 0
    const val LIGHT = 1
    const val DARK = 2

    private val _mode = MutableStateFlow(AUTO)
    val mode: StateFlow<Int> = _mode

    /** Loads the persisted theme mode, clamping invalid values into [AUTO]..[DARK]. */
    fun init(prefs: Prefs) {
        _mode.value = prefs.themeMode.coerceIn(AUTO, DARK)
    }

    /** Persists [mode], emits it on [mode], and updates the system application night mode on API 31+. */
    fun set(mode: Int) {
        FTApp.instance.prefs.themeMode = mode
        _mode.value = mode
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) runCatching {
            FTApp.instance.getSystemService(UiModeManager::class.java).setApplicationNightMode(
                when (mode) {
                    LIGHT -> UiModeManager.MODE_NIGHT_NO
                    DARK -> UiModeManager.MODE_NIGHT_YES
                    else -> UiModeManager.MODE_NIGHT_AUTO
                }
            )
        }
    }

    /** Resolves whether dark theme should be rendered given [mode] and [systemDark]. */
    fun dark(mode: Int, systemDark: Boolean): Boolean = when (mode) {
        LIGHT -> false
        DARK -> true
        else -> systemDark
    }
}
