package app.ft.iccoa

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import app.ft.core.DiagLog

/** Snapshot of a nearby BLE peer observed during an ICCOA discovery scan. */
data class IccoaPeer(val address: String, val name: String, val rssi: Int, val connectable: Boolean,
                     val hint: Boolean, val receiverToken: String = "", val lastSeenElapsedMs: Long = 0L)

/** Lifecycle states emitted by [IccoaDiscovery] to UI/diagnostics observers. */
enum class IccoaPhase { IDLE, SCANNING, SCAN_COMPLETE, INSPECTING, GATT_COMPLETE, BLUETOOTH_OFF, PERMISSION_REQUIRED, LOCATION_OFF, FAILED }

/** Immutable discovery state published to the [IccoaDiscovery] listener on the main thread. */
data class IccoaDiscoveryState(
    val phase: IccoaPhase = IccoaPhase.IDLE,
    val peers: List<IccoaPeer> = emptyList(),
    val inspected: String = "",
    val reportedServiceFound: Boolean = false
)

/** BLE discovery and optional GATT inspection. Pairing belongs to IccoaSession. State lives on main. */
@SuppressLint("MissingPermission")
class IccoaDiscovery(private val context: Context, private val onState: (IccoaDiscoveryState) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val adapter get() = context.getSystemService(BluetoothManager::class.java)?.adapter
    private var state = IccoaDiscoveryState()
    private var scanner: BluetoothLeScanner? = null
    private var callback: ScanCallback? = null
    private var gatt: BluetoothGatt? = null
    private var samples = AdvertisementSamples()
    // Preserves discovery order while bounding memory to 128 unique MAC addresses per scan.
    private val devices = LinkedHashMap<String, BluetoothDevice>()
    private val peers = LinkedHashMap<String, IccoaPeer>()
    // Monotonic token used to discard late BLE/GATT callbacks from superseded runs.
    private var generation = 0
    private var lastPublish = 0L
    private val scanTimeout = Runnable { finishScan() }
    private val gattTimeout = Runnable { failGatt("GATT service discovery timed out after 15s | timeoutMs=15000") }

    /**
     * Resets prior discovery state, validates runtime prerequisites (permissions, Bluetooth, and
     * legacy location setting), and starts a 60-second unfiltered low-latency BLE scan.
     */
    fun start() {
        // Starting a NEW scan must not advertise the interrupted old scan as
        // SCAN_COMPLETE. In recovery mode that false terminal event consumes
        // another retry slot and can exhaust all three attempts immediately.
        // Invalidate callbacks and release the old scan without publishing.
        generation++
        endScan()
        closeGatt()
        samples = AdvertisementSamples()
        devices.clear()
        peers.clear()
        state = IccoaDiscoveryState()
        lastPublish = 0L
        val permissions = if (Build.VERSION.SDK_INT >= 31) listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            else listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (permissions.any { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) {
            publish(IccoaPhase.PERMISSION_REQUIRED)
            DiagLog.w(TAG, "Cannot start BLE discovery scan: missing Bluetooth/Nearby devices permission (or Location on Android 10/11) | sdk=${Build.VERSION.SDK_INT}")
            return
        }
        if (runCatching { adapter?.isEnabled }.getOrDefault(false) != true) {
            publish(IccoaPhase.BLUETOOTH_OFF)
            return
        }
        if (Build.VERSION.SDK_INT < 31 && context.getSystemService(LocationManager::class.java)?.isLocationEnabled != true) {
            publish(IccoaPhase.LOCATION_OFF)
            return
        }
        val token = generation
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) { main.post { if (token == generation && callback === this) record(result) } }
            override fun onBatchScanResults(results: MutableList<ScanResult>) { main.post { if (token == generation && callback === this) results.forEach(::record) } }
            override fun onScanFailed(errorCode: Int) { main.post {
                if (token != generation || callback !== this) return@post
                endScan()
                DiagLog.w(TAG, "BLE discovery scan failed (${scanErrorDesc(errorCode)}); stopping scan | errorCode=$errorCode")
                publish(IccoaPhase.FAILED)
            } }
        }
        callback = cb
        runCatching {
            scanner = adapter?.bluetoothLeScanner ?: error("No BLE scanner")
            val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).setReportDelay(0).build()
            publish(IccoaPhase.SCANNING)
            DiagLog.i(TAG, "Starting 60s unfiltered BLE evidence scan (no ICCOA session established; manifest neverForLocation may filter some beacons) | durationMs=60000 phone=${Build.MODEL} build=${Build.DISPLAY}")
            scanner!!.startScan(null, settings, cb)
            main.postDelayed(scanTimeout, 60_000)
        }.onFailure {
            endScan()
            DiagLog.w(TAG, "Cannot start BLE discovery scan | error=${it.javaClass.simpleName} msg=${it.message}")
            publish(if (it is SecurityException) IccoaPhase.PERMISSION_REQUIRED else IccoaPhase.FAILED)
        }
    }

    private fun record(result: ScanResult) {
        runCatching {
            val address = result.device.address
            val now = SystemClock.elapsedRealtime()
            // Batch delivery can be delayed. Freshness starts at radio observation,
            // not when a queued callback happens to reach the main looper.
            val observedAt = result.timestampNanos / 1_000_000L
            val old = peers[address]
            // Reject invalid timestamps or out-of-order packets older than the latest observation.
            if (observedAt <= 0L || observedAt > now ||
                (old != null && observedAt < old.lastSeenElapsedMs)) return
            if (address !in devices && devices.size >= 128) return
            devices[address] = result.device
            val record = result.scanRecord
            val name = record?.deviceName ?: result.device.name.orEmpty()
            val services = record?.serviceUuids.orEmpty().map { it.toString() }
            val serviceData = record?.serviceData.orEmpty().entries.joinToString { "${it.key}=${hex(it.value)}" }
            val manufacturer = record?.manufacturerSpecificData?.let { data ->
                (0 until data.size()).joinToString { "${data.keyAt(it)}=${hex(data.valueAt(it))}" }
            }.orEmpty()
            val raw = hex(record?.bytes ?: byteArrayOf())
            val hint = IccoaEvidence.hint(name, services + record?.serviceData.orEmpty().keys.map { it.toString() })
            val tokenBytes = record?.serviceData.orEmpty().entries.firstOrNull {
                it.key.toString().equals(IccoaEvidence.RECEIVER_TOKEN_SERVICE_DATA, ignoreCase = true)
            }?.value
            val receiverToken = IccoaEvidence.receiverToken(tokenBytes)
            // Keep previously observed name/hint/token if a subsequent scan response omits them.
            peers[address] = IccoaPeer(address, name.ifBlank { old?.name.orEmpty() }, result.rssi,
                result.isConnectable, hint || old?.hint == true,
                receiverToken.ifBlank { old?.receiverToken.orEmpty() }, observedAt)
            if (samples.record(address, raw)) {
                DiagLog.i(TAG, "Observed ${if (hint) "likely ICCOA/Carlink " else ""}BLE advertisement | address=$address name='$name' rssi=${result.rssi} connectable=${result.isConnectable} hint=$hint timestampNanos=${result.timestampNanos} services=$services serviceData=[$serviceData] manufacturer=[$manufacturer] raw=$raw")
            }
            // Publish new peers immediately; throttle RSSI-only refreshes to once per second.
            if (old == null || now - lastPublish >= 1_000) {
                lastPublish = now
                publish()
            }
        }.onFailure {
            if (it is SecurityException) {
                endScan()
                publish(IccoaPhase.PERMISSION_REQUIRED)
            }
            DiagLog.w(TAG, "Failed to read BLE advertisement | error=${it.javaClass.simpleName} msg=${it.message}")
        }
    }

    /** User-selected device only. Enumerate GATT metadata, without reading/writing values or bonding. */
    fun inspect(address: String) {
        val device = devices[address] ?: return
        if (peers[address]?.connectable != true || state.phase == IccoaPhase.INSPECTING) return
        endScan()
        closeGatt()
        val token = generation
        state = state.copy(inspected = address, reportedServiceFound = false)
        publish(IccoaPhase.INSPECTING)
        DiagLog.i(TAG, "Starting read-only GATT service discovery for selected peer (no writes or bonding) | address=$address")
        val cb = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(link: BluetoothGatt, status: Int, newState: Int) { main.post {
                if (token != generation || link !== gatt) return@post
                if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                    failGatt("GATT connection failed or disconnected (${gattStatusDesc(status)}, ${profileStateDesc(newState)}) | address=$address status=$status state=$newState")
                } else if (newState == BluetoothProfile.STATE_CONNECTED) {
                    runCatching { check(link.discoverServices()) { "discoverServices returned false" } }
                        .onFailure { failGatt("Failed to start GATT service discovery | address=$address error=${it.message ?: it.javaClass.simpleName}") }
                }
            } }

            override fun onServicesDiscovered(link: BluetoothGatt, status: Int) { main.post {
                if (token != generation || link !== gatt) return@post
                if (status != BluetoothGatt.GATT_SUCCESS) { failGatt("GATT service discovery failed (${gattStatusDesc(status)}) | address=$address status=$status"); return@post }
                runCatching {
                    val services = link.services
                    val found = services.any { it.uuid.toString().equals(IccoaEvidence.REPORTED_SERVICE, ignoreCase = true) }
                    services.forEach { service ->
                        val serviceType = if (service.type == BluetoothGattService.SERVICE_TYPE_PRIMARY) "primary" else "secondary"
                        DiagLog.i(TAG, "Discovered $serviceType GATT service | address=$address service=${service.uuid} type=${service.type}")
                        service.characteristics.forEach { ch ->
                            DiagLog.i(TAG, "Discovered GATT characteristic (${gattPropertiesDesc(ch.properties)}) | address=$address characteristic=${ch.uuid} properties=0x${ch.properties.toString(16)} permissions=0x${ch.permissions.toString(16)} descriptors=${ch.descriptors.map { it.uuid }}")
                        }
                    }
                    DiagLog.i(TAG, "GATT service discovery completed (not an authenticated ICCOA connection) | address=$address services=${services.size} iccoaServiceFound=$found")
                    state = state.copy(reportedServiceFound = found)
                    closeGatt()
                    publish(IccoaPhase.GATT_COMPLETE)
                }.onFailure {
                    failGatt("Failed to enumerate GATT services | address=$address error=${it.javaClass.simpleName} msg=${it.message}", it is SecurityException)
                }
            } }
        }
        runCatching {
            // Force TRANSPORT_LE and autoConnect=false so inspection fails fast rather than lingering.
            gatt = device.connectGatt(context, false, cb, BluetoothDevice.TRANSPORT_LE) ?: error("connectGatt returned null")
            main.postDelayed(gattTimeout, 15_000)
        }.onFailure { failGatt("Failed to open GATT connection | address=$address error=${it.javaClass.simpleName} msg=${it.message}", it is SecurityException) }
    }

    private fun finishScan() {
        if (state.phase != IccoaPhase.SCANNING) return
        endScan()
        DiagLog.i(TAG, "BLE discovery scan completed (capped at 8 samples per device, 128 devices) | devices=${peers.size} iccoaHints=${peers.values.count { it.hint }}")
        publish(IccoaPhase.SCAN_COMPLETE)
    }

    private fun failGatt(reason: String, permissionDenied: Boolean = false) {
        DiagLog.w(TAG, reason)
        closeGatt()
        publish(if (permissionDenied) IccoaPhase.PERMISSION_REQUIRED else IccoaPhase.FAILED)
    }

    private fun publish(phase: IccoaPhase = state.phase) {
        // Rank likely ICCOA candidates first, then sort by strongest signal strength.
        state = state.copy(phase = phase, peers = peers.values.sortedWith(compareByDescending<IccoaPeer> { it.hint }.thenByDescending { it.rssi }))
        onState(state)
    }

    private fun endScan() {
        main.removeCallbacks(scanTimeout)
        val old = callback
        callback = null
        if (old != null) runCatching { scanner?.stopScan(old) }
        scanner = null
    }

    private fun closeGatt() {
        main.removeCallbacks(gattTimeout)
        val old = gatt
        gatt = null
        if (old != null) {
            runCatching { old.disconnect() }
            runCatching { old.close() }
        }
    }

    /** Cancels any active scan or GATT inspection and marks in-flight work as [IccoaPhase.SCAN_COMPLETE]. */
    fun stop() {
        generation++
        endScan()
        closeGatt()
        if (state.phase == IccoaPhase.SCANNING || state.phase == IccoaPhase.INSPECTING) {
            publish(IccoaPhase.SCAN_COMPLETE)
        }
    }

    companion object {
        private const val TAG = "ICCOA"
        private val HEX = "0123456789abcdef".toCharArray()
        private fun hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
            bytes.forEach { b -> val n = b.toInt() and 255; append(HEX[n ushr 4]); append(HEX[n and 15]) }
        }

        private fun scanErrorDesc(code: Int): String = when (code) {
            ScanCallback.SCAN_FAILED_ALREADY_STARTED -> "already started"
            ScanCallback.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED -> "app registration failed"
            ScanCallback.SCAN_FAILED_INTERNAL_ERROR -> "internal error"
            ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED -> "feature unsupported"
            5 -> "out of hardware resources"
            6 -> "scanning too frequently"
            else -> "Android error"
        }

        private fun gattStatusDesc(status: Int): String = when (status) {
            BluetoothGatt.GATT_SUCCESS -> "success"
            8 -> "connection timeout"
            19 -> "remote peer terminated"
            22 -> "local host terminated"
            133 -> "GATT generic error"
            BluetoothGatt.GATT_FAILURE -> "GATT failure"
            else -> "GATT error"
        }

        private fun profileStateDesc(state: Int): String = when (state) {
            BluetoothProfile.STATE_DISCONNECTED -> "disconnected"
            BluetoothProfile.STATE_CONNECTING -> "connecting"
            BluetoothProfile.STATE_CONNECTED -> "connected"
            BluetoothProfile.STATE_DISCONNECTING -> "disconnecting"
            else -> "unknown state"
        }

        private fun gattPropertiesDesc(props: Int): String = buildList {
            if (props and BluetoothGattCharacteristic.PROPERTY_BROADCAST != 0) add("BROADCAST")
            if (props and BluetoothGattCharacteristic.PROPERTY_READ != 0) add("READ")
            if (props and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) add("WRITE_NO_RSP")
            if (props and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) add("WRITE")
            if (props and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) add("NOTIFY")
            if (props and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) add("INDICATE")
            if (props and BluetoothGattCharacteristic.PROPERTY_SIGNED_WRITE != 0) add("SIGNED_WRITE")
            if (props and BluetoothGattCharacteristic.PROPERTY_EXTENDED_PROPS != 0) add("EXTENDED")
        }.ifEmpty { listOf("NONE") }.joinToString("+")
    }
}
