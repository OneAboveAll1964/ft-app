package app.ft

import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import app.ft.carlife.CarLifeHotspot
import app.ft.core.CarConnection
import app.ft.core.CarProtocol
import app.ft.core.DiagLog
import app.ft.core.Prefs

/**
 * Broadcast receiver that triggers automatic car connection on device boot,
 * app update, or Bluetooth ACL connection when `autoConnect` is enabled.
 */
class CarTriggerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val prefs = Prefs(context)
        if (!prefs.autoConnect) return
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> {
                val trigger = if (intent.action == Intent.ACTION_BOOT_COMPLETED) "Device booted" else "App package updated"
                DiagLog.i("Trigger", "$trigger, starting auto-connect | action=${intent.action}")
                CarConnection.startAuto(context)
            }
            BluetoothDevice.ACTION_ACL_CONNECTED -> {
                val dev: BluetoothDevice? = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) else @Suppress("DEPRECATION") intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                // Reading BluetoothDevice.name requires BLUETOOTH_CONNECT on Android 12+.
                val name = try {
                    dev?.name.orEmpty()
                } catch (e: SecurityException) {
                    DiagLog.w("Trigger", "Bluetooth connect permission denied, ignoring connection trigger")
                    return
                }
                // Empty carBtName acts as a wildcard matching any connected Bluetooth device.
                val want = prefs.carBtName.trim()
                val startHotspot = dev != null && prefs.carProtocol == CarProtocol.CARLIFE &&
                    prefs.linkMode == 0 && prefs.carLifeLocalHotspot && CarLifeHotspot.supported() &&
                    prefs.carLifeHotspotBluetoothAddress.equals(dev.address, ignoreCase = true) &&
                    CarLifeHotspot.hasAssociation(context, dev.address)
                if (startHotspot || want.isEmpty() || name.contains(want, true)) {
                    DiagLog.i("Trigger", "Target Bluetooth device connected, starting auto-connect | device=${name.ifBlank { "unknown" }}")
                    CarConnection.startAuto(context)
                }
            }
        }
    }
}
