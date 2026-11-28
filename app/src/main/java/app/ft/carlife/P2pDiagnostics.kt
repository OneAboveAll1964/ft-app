package app.ft.carlife

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import androidx.annotation.RequiresApi
import app.ft.core.DiagLog

/**
 * Hooks Android 15+ (SDK 35+) [WifiP2pManager.WifiP2pListener] events for diagnostics
 * and fast-fail recovery when the system aborts group formation before the join watchdog fires.
 */
internal object P2pDiagnostics {
    /** Maps Android's WifiP2pListener failure reason codes to human-readable text. */
    fun failureReasonName(reason: Int): String = when (reason) {
        0 -> "cancelled"
        1 -> "timed out"
        2 -> "user rejected"
        3 -> "provision discovery failed"
        4 -> "group removed"
        5 -> "invitation failed"
        else -> "code $reason"
    }

    /**
     * Registers a P2P diagnostic listener on Android 15+ (SDK 35+) and returns an
     * idempotent unregister callback. Returns a no-op lambda on older SDKs or if
     * registration fails.
     */
    fun register(
        context: Context,
        manager: WifiP2pManager,
        describe: () -> String,
        onGroupCreationFailed: ((Int) -> Unit)? = null
    ): () -> Unit {
        if (Build.VERSION.SDK_INT < 35) return {}
        return registerModern(context, manager, describe, onGroupCreationFailed)
    }

    /** Registers [WifiP2pManager.WifiP2pListener] on API 35+ and guards callbacks with [active]. */
    @RequiresApi(35)
    @SuppressLint("MissingPermission")
    private fun registerModern(
        context: Context,
        manager: WifiP2pManager,
        describe: () -> String,
        onGroupCreationFailed: ((Int) -> Unit)? = null
    ): () -> Unit {
        // Gate logs and failure callbacks so late main-executor deliveries after unregister are ignored.
        var active = true
        fun log(message: String, details: String? = null) {
            if (!active) return
            val ctx = describe().trim()
            val rhs = listOfNotNull(details?.takeIf { it.isNotBlank() }, ctx.takeIf { it.isNotBlank() }).joinToString(" ")
            DiagLog.i("P2P", if (rhs.isEmpty()) message else "$message | $rhs")
        }
        val listener = object : WifiP2pManager.WifiP2pListener {
            override fun onGroupCreating() = log("System started creating Wi-Fi Direct group")

            override fun onGroupNegotiationRejectedByUser() = log("User rejected Wi-Fi Direct group negotiation")

            override fun onGroupCreationFailed(reason: Int) {
                val reasonText = failureReasonName(reason)
                log("Wi-Fi Direct group creation failed ($reasonText)", "reason=$reason")
                if (active) onGroupCreationFailed?.invoke(reason)
            }

            override fun onGroupCreated(info: WifiP2pInfo, group: WifiP2pGroup) {
                val role = if (info.isGroupOwner) "phone is group owner" else "car is group owner"
                log(
                    "Wi-Fi Direct group created ($role)",
                    "iface=${group.`interface`} frequency=${group.frequency}MHz weAreOwner=${info.isGroupOwner} clients=${group.clientList.size}"
                )
            }

            override fun onGroupRemoved() = log("Wi-Fi Direct group removed")
        }
        try {
            manager.registerWifiP2pListener(context.mainExecutor, listener)
        } catch (e: RuntimeException) {
            // Some platform builds reject listener registration without full permissions or Wi-Fi P2P support.
            DiagLog.w("P2P", "Android P2P event listener unavailable; continuing without system callbacks | error=${e.javaClass.simpleName}")
            return {}
        }
        return {
            active = false
            runCatching { manager.unregisterWifiP2pListener(listener) }
        }
    }
}
