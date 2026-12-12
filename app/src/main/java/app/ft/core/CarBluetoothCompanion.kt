package app.ft.core

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import java.util.Locale

internal class CarBluetoothCompanion private constructor(
    private val context: Context,
    private val manager: CompanionDeviceManager
) {
    fun association(address: String): AssociationInfo? =
        manager.myAssociations.firstOrNull {
            it.deviceMacAddress?.toString()?.equals(address, ignoreCase = true) == true
        }

    fun associate(address: String, callback: CompanionDeviceManager.Callback) {
        val macAddress = address.uppercase(Locale.ROOT)
        require(BluetoothAdapter.checkBluetoothAddress(macAddress))
        val filter = BluetoothDeviceFilter.Builder().setAddress(macAddress).build()
        val request = AssociationRequest.Builder().addDeviceFilter(filter).setSingleDevice(true).build()
        manager.associate(request, ContextCompat.getMainExecutor(context), callback)
    }

    fun remove(association: AssociationInfo) {
        manager.disassociate(association.id)
    }

    @SuppressLint("SoonBlockedPrivateApi")
    fun connect(device: BluetoothDevice): Int {
        // BluetoothDevice.connect() is public on API 37.
        return BluetoothDevice::class.java.getMethod("connect").invoke(device) as Int
    }

    companion object {
        fun create(context: Context): CarBluetoothCompanion? {
            if (Build.VERSION.SDK_INT < 33 ||
                !context.packageManager.hasSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP)
            ) return null
            val manager = context.getSystemService(CompanionDeviceManager::class.java) ?: return null
            return CarBluetoothCompanion(context.applicationContext, manager)
        }
    }
}
