package app.ft

import android.app.Activity
import android.content.Intent
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import app.ft.carlife.CarLifeService
import app.ft.carlife.UsbCar
import app.ft.core.DiagLog

/**
 * Trampoline activity invoked by Android's `USB_ACCESSORY_ATTACHED` filter when a CarLife
 * head unit connects over USB; forwards the accessory to [CarLifeService] and immediately finishes.
 */
class UsbCarActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handle(intent)
        finish()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
        finish()
    }

    private fun handle(i: Intent?) {
        val acc: UsbAccessory? = if (Build.VERSION.SDK_INT >= 33) i?.getParcelableExtra(UsbManager.EXTRA_ACCESSORY, UsbAccessory::class.java)
            else @Suppress("DEPRECATION") i?.getParcelableExtra(UsbManager.EXTRA_ACCESSORY)
        if (acc == null) {
            DiagLog.w("USB", "USB attachment intent arrived without an accessory extra, ignoring")
            return
        }
        DiagLog.i("USB", "CarLife USB accessory attached | accessory=${UsbCar.describe(acc)}")
        if (!FTApp.instance.prefs.autoConnect) {
            DiagLog.i("USB", "Auto-connect is disabled, ignoring CarLife USB accessory")
            return
        }
        CarLifeService.useUsb(this, acc)
    }
}
