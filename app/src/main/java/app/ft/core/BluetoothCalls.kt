package app.ft.core

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Connection state of the Android Bluetooth Hands-Free Profile (HFP). */
enum class BluetoothCallsStatus { CHECKING, CONNECTED, DISCONNECTED, OFF, PERMISSION_REQUIRED, UNAVAILABLE }

/** Snapshot of HFP availability and currently connected hands-free device labels. */
data class BluetoothCallsState(
    val status: BluetoothCallsStatus = BluetoothCallsStatus.CHECKING,
    val devices: List<String> = emptyList(),
    val devicesByAddress: Map<String, String> = emptyMap()
) {
    fun carDevice(address: String): String? = devicesByAddress.entries.firstOrNull {
        address.isNotBlank() && it.key.equals(address, ignoreCase = true)
    }?.value
}

/**
 * Observes the real HFP profile; BLE discovery and an ACL connection are not call audio.
 *
 * Binds to [BluetoothProfile.HEADSET], listens for adapter and headset connection broadcasts,
 * and exposes the current state via [state].
 */
@SuppressLint("MissingPermission")
class BluetoothCalls(
    context: Context,
    private val adapter: BluetoothAdapter? = context.getSystemService(BluetoothManager::class.java)?.adapter,
    private val handler: Handler = Handler(Looper.getMainLooper()),
    private val hasPermission: () -> Boolean = {
        Build.VERSION.SDK_INT < 31 ||
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    }
) : AutoCloseable {
    private val context = context.applicationContext
    private val mutableState = MutableStateFlow(BluetoothCallsState())
    /** Observable HFP call-audio status and connected device names/addresses. */
    val state: StateFlow<BluetoothCallsState> = mutableState
    private var profile: BluetoothProfile? = null
    private var serviceAvailable = false
    private var listener: BluetoothProfile.ServiceListener? = null
    private var registered = false
    private var closed = false
    // Guard against OEM Bluetooth stacks that never fire onServiceConnected.
    private val timeout = Runnable {
        if (!closed && mutableState.value.status == BluetoothCallsStatus.CHECKING) {
            publish(BluetoothCallsState(BluetoothCallsStatus.UNAVAILABLE))
        }
    }
    private fun requestProfile() {
        val callback = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(id: Int, proxy: BluetoothProfile) {
                // Close late bindings if this watcher was already closed or superseded.
                if (closed || listener !== this) {
                    runCatching { adapter?.closeProfileProxy(id, proxy) }
                    return
                }
                handler.removeCallbacks(timeout)
                profile?.takeIf { it !== proxy }?.let {
                    runCatching { adapter?.closeProfileProxy(id, it) }
                }
                profile = proxy
                serviceAvailable = true
                refresh()
            }

            override fun onServiceDisconnected(id: Int) {
                if (!closed && listener === this) {
                    // Keep the current binding for Android's transient service reconnect.
                    serviceAvailable = false
                    refresh()
                }
            }
        }
        listener = callback
        beginWait()
        if (adapter?.getProfileProxy(context, callback, BluetoothProfile.HEADSET) != true) {
            releaseProfile()
            publish(BluetoothCallsState(BluetoothCallsStatus.UNAVAILABLE))
        }
    }

    private fun beginWait() {
        publish(BluetoothCallsState())
        handler.removeCallbacks(timeout)
        handler.postDelayed(timeout, 5_000)
    }

    private fun releaseProfile() {
        handler.removeCallbacks(timeout)
        // Invalidate pending callbacks before closing the old binding.
        listener = null
        serviceAvailable = false
        val previous = profile
        profile = null
        previous?.let { runCatching { adapter?.closeProfileProxy(BluetoothProfile.HEADSET, it) } }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) { refresh() }
    }

    /** Registers Bluetooth state/HFP broadcast receivers and performs an initial [refresh]. */
    fun start() {
        if (closed) return
        if (!registered) {
            runCatching {
                // Bluetooth broadcasts originate from a privileged process outside the system UID.
                ContextCompat.registerReceiver(context, receiver, IntentFilter().apply {
                    addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
                    addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
                }, ContextCompat.RECEIVER_EXPORTED)
                registered = true
            }.onFailure { DiagLog.w("BluetoothCalls", "Could not register HFP broadcast receiver; relying on manual refresh | error=${it.javaClass.simpleName}") }
        }
        refresh()
    }

    /** Re-evaluates permissions, adapter power state, and connected HFP devices. */
    fun refresh() {
        if (closed) return
        try {
            when {
                !hasPermission() -> {
                    releaseProfile()
                    publish(BluetoothCallsState(BluetoothCallsStatus.PERMISSION_REQUIRED))
                }
                adapter == null -> publish(BluetoothCallsState(BluetoothCallsStatus.UNAVAILABLE))
                !adapter.isEnabled -> {
                    releaseProfile()
                    publish(BluetoothCallsState(BluetoothCallsStatus.OFF))
                }
                profile != null && serviceAvailable -> {
                    val devices = profile!!.connectedDevices
                    // Redact unrelated paired devices (e.g., personal headsets) from diagnostic logs unless opted in.
                    val loggedDevices = runCatching {
                        val prefs = Prefs(context)
                        val carAddress = (if (prefs.carProtocol == CarProtocol.CARLIFE) prefs.carLifeVehicleAddress else "")
                            .ifBlank { prefs.carBtAddress }
                        devices.filter { prefs.showOtherDevicesInLogs || carAddress.isNotBlank() && it.address.equals(carAddress, true) }
                            .map { it.name?.takeIf(String::isNotBlank) ?: it.address }.sorted()
                    }.getOrDefault(emptyList())
                    publish(BluetoothCallsState(
                        if (devices.isEmpty()) BluetoothCallsStatus.DISCONNECTED else BluetoothCallsStatus.CONNECTED,
                        devices.map { it.name?.takeIf(String::isNotBlank) ?: it.address }.sorted(),
                        devices.mapNotNull { device ->
                            device.address?.let { it to (device.name?.takeIf(String::isNotBlank) ?: it) }
                        }.toMap()
                    ), loggedDevices)
                }
                listener == null -> requestProfile()
                mutableState.value.status != BluetoothCallsStatus.CHECKING &&
                    mutableState.value.status != BluetoothCallsStatus.UNAVAILABLE -> beginWait()
            }
        } catch (_: SecurityException) {
            releaseProfile()
            publish(BluetoothCallsState(BluetoothCallsStatus.PERMISSION_REQUIRED))
        } catch (e: Exception) {
            publish(BluetoothCallsState(BluetoothCallsStatus.UNAVAILABLE))
            DiagLog.w("BluetoothCalls", "Failed to query HFP call-audio state; marking HFP unavailable | error=${e.javaClass.simpleName}")
        }
    }

    private var lastLog = ""
    private fun publish(value: BluetoothCallsState, loggedDevices: List<String> = emptyList()) {
        if (mutableState.value != value) {
            mutableState.value = value
        }
        val summary = when (value.status) {
            BluetoothCallsStatus.CHECKING -> "Checking Bluetooth HFP call-audio profile"
            BluetoothCallsStatus.CONNECTED -> "Bluetooth HFP call audio connected"
            BluetoothCallsStatus.DISCONNECTED -> "Bluetooth HFP call audio disconnected"
            BluetoothCallsStatus.OFF -> "Bluetooth adapter is off; HFP call audio unavailable"
            BluetoothCallsStatus.PERMISSION_REQUIRED -> "Bluetooth permission missing; cannot inspect HFP call audio"
            BluetoothCallsStatus.UNAVAILABLE -> "Bluetooth HFP call-audio profile unavailable"
        }
        val text = if (value.status == BluetoothCallsStatus.CONNECTED || value.devices.isNotEmpty()) {
            val devicesLabel = when {
                loggedDevices.isNotEmpty() -> loggedDevices.joinToString(", ")
                value.devices.isNotEmpty() -> "omitted"
                else -> "none"
            }
            "$summary | status=${value.status} devices=$devicesLabel"
        } else {
            "$summary | status=${value.status}"
        }
        if (text != lastLog) {
            lastLog = text
            DiagLog.i("BluetoothCalls", text)
        }
    }

    /** Unregisters receivers, cancels pending timeouts, and releases the HFP profile proxy. */
    override fun close() {
        if (closed) return
        closed = true
        handler.removeCallbacks(timeout)
        if (registered) runCatching { context.unregisterReceiver(receiver) }
        registered = false
        releaseProfile()
    }
}
