package app.ft.carlife

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import app.ft.MainActivity
import app.ft.core.DiagLog
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** One settings request per CarLife start. No global actions or coordinate gestures. */
class HotspotStarterService : AccessibilityService() {
    companion object {
        private val bound = MutableStateFlow<HotspotStarterService?>(null)
        internal val instance = bound.asStateFlow()

        private fun target(context: Context): Pair<String, Intent>? {
            val pm = context.packageManager
            val oplus = runCatching { pm.getApplicationInfo(HotspotRow.OPLUS, 0) }.isSuccess
            val intent = if (oplus) {
                Intent("android.settings.TETHER_SETTINGS").setPackage(HotspotRow.SETTINGS)
            } else {
                Intent().setComponent(ComponentName(HotspotRow.SETTINGS,
                    "com.android.settings.Settings\$WifiTetherSettingsActivity"))
            }
            val info = pm.resolveActivity(intent, 0)?.activityInfo ?: return null
            if (!info.exported) return null
            return (if (oplus) HotspotRow.OPLUS else HotspotRow.SETTINGS) to intent
        }

        internal fun supported(context: Context) = target(context) != null
    }

    override fun onServiceConnected() { bound.value = this }
    override fun onUnbind(intent: Intent?): Boolean {
        bound.compareAndSet(this, null)
        return super.onUnbind(intent)
    }
    override fun onInterrupt() = Unit
    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    private fun unlocked() = getSystemService(PowerManager::class.java).isInteractive &&
        !getSystemService(KeyguardManager::class.java).isKeyguardLocked

    internal suspend fun enableHotspot() {
        val (expected, intent) = target(this) ?: return
        if (!unlocked()) return
        if (runCatching { startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isFailure) return
        repeat(20) {
            delay(200)
            if (bound.value !== this || !unlocked()) return
            val root = rootInActiveWindow ?: return@repeat
            if (root.packageName?.toString() != expected) return@repeat
            val row = findRow(root, expected) ?: return@repeat
            if (!row.refresh() || !row.isVisibleToUser || !row.isEnabled || !row.isClickable) return
            val toggle = switches(row).singleOrNull() ?: return
            if (!toggle.isVisibleToUser || !toggle.isEnabled) return
            if (isOff(toggle)) {
                val clicked = row.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                DiagLog.i("Hotspot", "Requested hotspot switch | clicked=$clicked")
            }
            delay(600)
            if (unlocked() && rootInActiveWindow?.packageName?.toString() == expected) {
                runCatching { startActivity(Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)) }
            }
            return
        }
        DiagLog.w("Hotspot", "No matching hotspot switch, leaving settings for manual setup")
    }

    @Suppress("DEPRECATION")
    private fun isOff(toggle: AccessibilityNodeInfo): Boolean =
        if (Build.VERSION.SDK_INT >= 36) toggle.getChecked() == AccessibilityNodeInfo.CHECKED_STATE_FALSE
        else !toggle.isChecked

    private fun findRow(root: AccessibilityNodeInfo, pkg: String): AccessibilityNodeInfo? {
        val rows = mutableSetOf<AccessibilityNodeInfo>()
        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 20 || node.packageName?.toString() != pkg) return
            if (HotspotRow.matches(pkg, node.text) || HotspotRow.matches(pkg, node.contentDescription)) {
                var row = node
                while (!row.isClickable) row = row.parent ?: return
                if (row.packageName?.toString() == pkg && switches(row).size == 1) rows.add(row)
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { visit(it, depth + 1) }
        }
        visit(root, 0)
        return rows.singleOrNull()
    }

    private fun switches(node: AccessibilityNodeInfo, depth: Int = 0): List<AccessibilityNodeInfo> {
        if (depth > 5) return emptyList()
        if (node.isCheckable && (node.className?.toString()?.endsWith("Switch") == true ||
                node.viewIdResourceName?.substringAfterLast('/') in setOf("switchWidget", "switch_widget"))) {
            return listOf(node)
        }
        return (0 until node.childCount).flatMap { i ->
            node.getChild(i)?.let { switches(it, depth + 1) }.orEmpty()
        }
    }
}
