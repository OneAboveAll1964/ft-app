package app.ft.carlife

internal object HotspotRow {
    const val OPLUS = "com.oplus.wirelesssettings"
    const val SETTINGS = "com.android.settings"

    fun matches(pkg: String, label: CharSequence?): Boolean {
        val value = label?.toString()?.trim()?.lowercase()?.replace('‑', '-') ?: return false
        return when (pkg) {
            OPLUS -> value == "персональная точка доступа" || value == "personal hotspot"
            SETTINGS -> value in setOf("wi-fi hotspot", "use wi-fi hotspot", "точка доступа wi-fi",
                "использовать точку доступа wi-fi", "включить точку доступа wi-fi")
            else -> false
        }
    }
}
