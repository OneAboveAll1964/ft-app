package app.ft.aa

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.LocaleList
import android.os.SystemClock
import java.util.Locale

internal data class AaCommandLabels(val start: Set<String>, val stop: Set<String>) {
    interface Strings {
        fun type(id: Int): String?
        fun text(id: Int): String?
    }

    class Loaded(val key: String, val labels: AaCommandLabels, val ids: Int, val locales: Int, val millis: Long)

    companion object {
        const val ENGLISH_START = "Start head unit server"
        const val ENGLISH_STOP = "Stop head unit server"
        val BUILT_IN = AaCommandLabels(
            setOf(ENGLISH_START, "Запустить сервер головного устройства", "Вкл. сервер головного устр-ва"),
            setOf(ENGLISH_STOP, "Остановить сервер головного устройства")
        )
        private const val APP_PACKAGE_ID = 0x7f
        private const val TYPE_PROBES = 16
        private const val MISSING_TYPES = 8
        private const val MISSING_ENTRIES = 512

        fun resourceId(type: Int, entry: Int): Int = (APP_PACKAGE_ID shl 24) or (type shl 16) or entry

        fun find(strings: Strings, targets: Set<String>): Map<String, List<Int>> {
            val found = LinkedHashMap<String, MutableList<Int>>()
            var missingTypes = 0
            for (type in 1..0xff) {
                val name = (0 until TYPE_PROBES).firstNotNullOfOrNull { strings.type(resourceId(type, it)) }
                if (name == null) {
                    if (++missingTypes >= MISSING_TYPES) break
                    continue
                }
                missingTypes = 0
                if (name != "string") continue
                var missing = 0
                for (entry in 0..0xffff) {
                    val id = resourceId(type, entry)
                    val text = strings.text(id)
                    if (text == null) {
                        if (++missing >= MISSING_ENTRIES) break
                        continue
                    }
                    missing = 0
                    if (text in targets) found.getOrPut(text) { mutableListOf() }.add(id)
                }
            }
            return found
        }

        fun translations(ids: List<Int>, tables: List<Strings>): Set<String> =
            tables.flatMapTo(LinkedHashSet()) { table -> ids.mapNotNull { id -> table.text(id)?.takeIf { it.isNotBlank() } } }

        fun combine(start: Set<String>, stop: Set<String>): AaCommandLabels {
            val both = start intersect stop
            return AaCommandLabels(BUILT_IN.start + (start - both), BUILT_IN.stop + (stop - both))
        }

        fun load(context: Context, previousKey: String?): Loaded? {
            val begin = SystemClock.elapsedRealtime()
            val info = context.packageManager.getPackageInfo(AaInstaller.GEARHEAD, 0)
            val key = "${info.longVersionCode}/${info.lastUpdateTime}/${Resources.getSystem().configuration.locales.toLanguageTags()}"
            if (key == previousKey) return null
            val aa = context.createPackageContext(AaInstaller.GEARHEAD, 0)
            val found = find(strings(resources(aa, Locale.US)), setOf(ENGLISH_START, ENGLISH_STOP))
            val locales = locales(aa)
            val tables = if (found.isEmpty()) emptyList() else locales.map { strings(resources(aa, it)) }
            val labels = combine(translations(found[ENGLISH_START].orEmpty(), tables), translations(found[ENGLISH_STOP].orEmpty(), tables))
            return Loaded(key, labels, found.values.sumOf { it.size }, locales.size, SystemClock.elapsedRealtime() - begin)
        }

        fun locales(context: Context): List<Locale> {
            val system = Resources.getSystem().configuration.locales
            return buildList {
                for (i in 0 until system.size()) add(system[i])
                context.assets.locales.mapNotNullTo(this) { tag -> Locale.forLanguageTag(tag).takeIf { it.language.isNotEmpty() } }
            }.distinct()
        }

        fun resources(context: Context, locale: Locale): Resources {
            val config = Configuration(context.resources.configuration)
            config.setLocales(LocaleList(locale))
            return context.createConfigurationContext(config).resources
        }

        fun strings(resources: Resources): Strings = object : Strings {
            override fun type(id: Int): String? = try {
                resources.getResourceTypeName(id)
            } catch (_: Resources.NotFoundException) {
                null
            }

            override fun text(id: Int): String? = try {
                resources.getText(id).toString()
            } catch (_: Resources.NotFoundException) {
                null
            }
        }
    }
}
