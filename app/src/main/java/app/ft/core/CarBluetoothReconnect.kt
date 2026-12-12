package app.ft.core

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*

/** Opt-in recovery of classic audio profiles, shared by the projection backends.
 * Recovery uses fresh Bluetooth discovery, or an active CarLife hotspot session for HFP on the bound car.
 * All state is confined to the main dispatcher, including Android Bluetooth callbacks.
 */
@SuppressLint("MissingPermission")
internal class CarBluetoothReconnect(
    context: Context,
    private val prefs: Prefs,
    private val adapter: BluetoothAdapter? = context.getSystemService(BluetoothManager::class.java)?.adapter,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val hasPermission: () -> Boolean = {
        if (Build.VERSION.SDK_INT >= 31) {
            listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN).all {
                context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
            }
        } else context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    },
    // True while the projection carries music itself; HFP remains independent.
    private val projectionAudio: () -> Boolean = { false },
    // Keep a deferred A2DP loss only if Bluetooth music will be wanted after projection.
    private val retainSuppressedA2dp: () -> Boolean = { true },
    private val companion: CarBluetoothCompanion? =
        if (Build.VERSION.SDK_INT >= 37) CarBluetoothCompanion.create(context) else null,
    private val requestConnection: (BluetoothProfile, BluetoothDevice) -> Boolean = { proxy, device ->
        // Used for individual profiles. Some phones refuse profile-specific requests.
        proxy.javaClass.getMethod("connect", BluetoothDevice::class.java).invoke(proxy, device) == true
    }
) : AutoCloseable {
    private val context = context.applicationContext
    private val profiles = mutableMapOf<Int, BluetoothProfile>()
    private val listeners = mutableMapOf<Int, BluetoothProfile.ServiceListener>()
    private val unavailableProfiles = mutableSetOf<Int>()
    private var activeRoundProfiles = emptySet<Int>()
    private val connected = mutableSetOf<Int>()
    private val missing = mutableSetOf<Int>()
    private val attempts = mutableMapOf<Int, Int>()
    private val stableConnections = mutableMapOf<Int, Job>()
    private var job: Job? = null
    private var generation = 0
    private var found: CompletableDeferred<Unit>? = null
    private var ownDiscovery = false
    private var registered = false
    private var started = false
    private var closed = false
    private var target = ""
    private var projectionAudioActive = false
    private var hotspotCallsActive = false
    private var hotspotHfpAttempts = 0
    private var hotspotHasAssociation = false
    private val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "carLifeHotspotBluetoothAddress" ||
            key in setOf("carBtReconnect", "carBtAddress", "carLifeVehicleAddress", "carProtocol", "soundOverBluetooth")
        ) scope.launch { refresh() }
    }
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            intent ?: return
            try {
                when (intent.action) {
                    BluetoothAdapter.ACTION_STATE_CHANGED -> refresh()
                    BluetoothDevice.ACTION_FOUND -> device(intent)?.let(::onDeviceFound)
                    BluetoothDevice.ACTION_ACL_DISCONNECTED -> device(intent)?.let { car ->
                        if (isTarget(car)) {
                            connected.toList().forEach { id ->
                                onConnectionChanged(id, car, BluetoothProfile.STATE_DISCONNECTED, BluetoothProfile.STATE_CONNECTED)
                            }
                        }
                    }
                    BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED,
                    BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED -> device(intent)?.let { car ->
                        onConnectionChanged(
                            if (intent.action == BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED) BluetoothProfile.A2DP else BluetoothProfile.HEADSET,
                            car, intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1),
                            intent.getIntExtra(BluetoothProfile.EXTRA_PREVIOUS_STATE, -1)
                        )
                    }
                }
            } catch (e: SecurityException) {
                cancelRecovery()
                DiagLog.w(TAG, "Bluetooth permission missing while handling event; cancelling profile recovery | error=SecurityException")
            }
        }
    }

    /** Starts listening to preferences and Bluetooth state to recover dropped car A2DP/HFP profiles. */
    fun start() {
        if (started || closed) return
        started = true
        prefs.registerListener(preferenceListener)
        refresh()
    }

    internal fun setHotspotCallsActive(active: Boolean) {
        val enteringHotspot = active && !hotspotCallsActive
        hotspotCallsActive = active
        refresh(reconcileHotspot = enteringHotspot)
    }

    /** Reconciles preference state, receiver registration, profile proxies, and recovery scheduling. */
    internal fun refresh(reconcileHotspot: Boolean = false) {
        if (closed) return
        if (!prefs.carBtReconnect) {
            disable()
            return
        }
        val address = lockedAddress().ifBlank { prefs.carBtAddress }
        val targetChanged = !target.equals(address, ignoreCase = true)
        if (targetChanged) {
            cancelRecovery()
            resetAttempts()
            connected.clear()
            target = address
        }
        hotspotHasAssociation = companion?.takeIf {
            isHotspotCallsTarget(BluetoothProfile.HEADSET) &&
                target.equals(prefs.carLifeHotspotBluetoothAddress, ignoreCase = true)
        }?.let { manager ->
            runCatching { manager.association(target) != null }.getOrElse {
                DiagLog.w(TAG, "Could not read car companion association | error=${it.javaClass.simpleName}")
                false
            }
        } ?: false
        if (!registered) {
            runCatching {
                ContextCompat.registerReceiver(context, receiver, IntentFilter().apply {
                    addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
                    addAction(BluetoothDevice.ACTION_FOUND)
                    addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
                    addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
                    addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
                }, ContextCompat.RECEIVER_EXPORTED)
                registered = true
            }.onFailure { DiagLog.w(TAG, "Could not register Bluetooth broadcast receiver; profile recovery paused | error=${it.javaClass.simpleName}") }
        }
        if (!available()) {
            cancelRecovery()
            resetAttempts()
            releaseProfiles()
            connected.clear()
            return
        }
        if ((targetChanged || reconcileHotspot) && hotspotCallsActive) {
            usableProfile(BluetoothProfile.HEADSET)?.let { reconcileConnectedDevices(BluetoothProfile.HEADSET, it) }
        }
        for (id in PROFILE_IDS) {
            if (id in listeners) continue
            val listener = object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                    if (closed || !prefs.carBtReconnect || listeners[id] !== this) {
                        runCatching { adapter?.closeProfileProxy(profile, proxy) }
                        return
                    }
                    unavailableProfiles.remove(id)
                    profiles.put(id, proxy)?.takeIf { it !== proxy }?.let {
                        runCatching { adapter?.closeProfileProxy(id, it) }
                    }
                    reconcileConnectedDevices(id, proxy)
                    updateRecovery()
                }
                override fun onServiceDisconnected(profile: Int) {
                    if (listeners[id] !== this) return
                    // Retain the binding for replacement callbacks and eventual close, but never use its dead proxy.
                    unavailableProfiles.add(id)
                    stableConnections.remove(id)?.cancel()
                    updateRecovery()
                }
            }
            listeners[id] = listener
            if (runCatching { adapter?.getProfileProxy(context, listener, id) }.getOrNull() != true) listeners.remove(id)
        }
        val audioActive = projectionAudio()
        if (audioActive != projectionAudioActive) {
            projectionAudioActive = audioActive
            DiagLog.i(
                TAG,
                if (audioActive) "Projection now carries music; pausing A2DP media recovery while keeping HFP call recovery active | projectionAudio=true"
                else "Projection released music route; allowing A2DP media recovery again | projectionAudio=false"
            )
        }
        updateRecovery()
    }

    private fun reconcileConnectedDevices(id: Int, proxy: BluetoothProfile) {
        runCatching {
            val devices = proxy.connectedDevices
            if (isHotspotCallsTarget(id) && devices.none(::isTarget)) {
                connected.remove(id)
                stableConnections.remove(id)?.cancel()
            }
            devices.forEach { onConnectionChanged(id, it, BluetoothProfile.STATE_CONNECTED, -1) }
        }
    }

    /** Handles a profile connection transition for [car], updating recovery targets and stability timers. */
    internal fun onConnectionChanged(id: Int, car: BluetoothDevice, state: Int, previous: Int) {
        if (closed || !prefs.carBtReconnect || !available()) return
        if (state == BluetoothProfile.STATE_CONNECTED) rememberCar(car)
        if (!isTarget(car)) return
        when (state) {
            BluetoothProfile.STATE_CONNECTED -> {
                val newlyConnected = connected.add(id)
                missing.remove(id)
                updateRecovery()
                if (newlyConnected && isHotspotCallsTarget(id)) {
                    DiagLog.i(TAG, "Car Bluetooth calls profile connected during hotspot projection | profile=HFP")
                }
                val usedAttempts = attempts.getOrDefault(id, 0) > 0 ||
                    (id == BluetoothProfile.HEADSET && hotspotHfpAttempts > 0)
                if ((newlyConnected || stableConnections[id] == null) && usedAttempts) {
                    // Brief connections must not restart an endless series of recovery cycles.
                    stableConnections[id] = scope.launch {
                        delay(STABLE_CONNECTION_MS)
                        attempts.remove(id)
                        if (id == BluetoothProfile.HEADSET) hotspotHfpAttempts = 0
                        stableConnections.remove(id)
                        DiagLog.i(TAG, "${profileName(id)} connection remained stable; recovery attempt budget reset | profile=${profileName(id)} profileId=$id stableSec=${STABLE_CONNECTION_MS / 1000}")
                    }
                }
            }
            BluetoothProfile.STATE_DISCONNECTED -> {
                stableConnections.remove(id)?.cancel()
                val wasConnected = connected.remove(id)
                if (wasConnected || previous == BluetoothProfile.STATE_CONNECTED) {
                    if (attempts.getOrDefault(id, 0) < MAX_ATTEMPTS) {
                        missing.add(id)
                    } else {
                        DiagLog.w(TAG, "Paused ${profileName(id)} recovery after reaching attempt limit; waiting for a stable connection | profile=${profileName(id)} profileId=$id attempts=$MAX_ATTEMPTS maxAttempts=$MAX_ATTEMPTS")
                    }
                }
                if (wasConnected || previous == BluetoothProfile.STATE_CONNECTED || canRequestDuringHotspot(id)) {
                    updateRecovery()
                }
            }
        }
    }

    private fun lockedAddress(): String {
        if (prefs.carProtocol != CarProtocol.CARLIFE) return ""
        return prefs.carLifeVehicleAddress.orEmpty().ifBlank {
            if (hotspotCallsActive && companion != null) prefs.carLifeHotspotBluetoothAddress.orEmpty() else ""
        }
    }

    private fun rememberCar(car: BluetoothDevice) {
        if (lockedAddress().isNotBlank()) return
        val known = isTarget(car)
        val named = prefs.carBtName.isNotBlank() && car.name?.contains(prefs.carBtName, ignoreCase = true) == true
        val automotive = car.bluetoothClass?.deviceClass == BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO
        // Never adopt arbitrary headphones just because they are paired or connected.
        if (car.bondState == BluetoothDevice.BOND_BONDED && (known || named || automotive)) {
            if (!known) {
                cancelRecovery()
                resetAttempts()
                connected.clear()
                target = car.address
                prefs.carBtAddress = target
            }
        }
    }

    /** Completes the active proximity discovery wait when the bonded target [car] is sighted. */
    internal fun onDeviceFound(car: BluetoothDevice) {
        if (!closed && prefs.carBtReconnect && isTarget(car) && car.bondState == BluetoothDevice.BOND_BONDED) found?.complete(Unit)
    }

    private fun isTarget(car: BluetoothDevice) = target.isNotBlank() && car.address.equals(target, ignoreCase = true)
    private fun available() = runCatching { !closed && prefs.carBtReconnect && hasPermission() && adapter?.isEnabled == true }.getOrDefault(false)

    private fun profileAllowed(id: Int) = id != BluetoothProfile.A2DP || !projectionAudio()

    private fun usableProfile(id: Int) = profiles[id]?.takeUnless { id in unavailableProfiles }

    private fun isHotspotCallsTarget(id: Int) = id == BluetoothProfile.HEADSET && hotspotCallsActive &&
        target.isNotBlank() && target.equals(lockedAddress(), ignoreCase = true)

    private fun canRequestDuringHotspot(id: Int) =
        isHotspotCallsTarget(id) && (companion == null || hotspotHasAssociation)

    private fun needsRecovery(id: Int) = if (canRequestDuringHotspot(id)) {
        id !in connected
    } else id in missing

    private fun pendingProfiles() = PROFILE_IDS.filter {
        val usedAttempts = if (canRequestDuringHotspot(it)) hotspotHfpAttempts else attempts.getOrDefault(it, 0)
        needsRecovery(it) && profileAllowed(it) && usableProfile(it) != null && usedAttempts < MAX_ATTEMPTS
    }

    private fun updateRecovery() {
        if (!profileAllowed(BluetoothProfile.A2DP) && !retainSuppressedA2dp()) missing.remove(BluetoothProfile.A2DP)
        // An in-flight third attempt still counts as work even after its budget was charged.
        val active = activeRoundProfiles.any { needsRecovery(it) && profileAllowed(it) && usableProfile(it) != null }
        if (pendingProfiles().isEmpty() && !active) cancelRecovery(clearMissing = false) else recover()
    }

    private fun recover() {
        if (job?.isActive == true || pendingProfiles().isEmpty() || !available() || !registered) return
        val address = target
        val car = runCatching { adapter?.bondedDevices?.firstOrNull { it.address.equals(address, true) } }.getOrNull() ?: return
        // Generation ticket prevents an older cancelled coroutine's finally block from clearing a newer job's state.
        val ticket = ++generation
        job = scope.launch {
            try {
                var firstRound = true
                while (true) {
                    activeRoundProfiles = emptySet()
                    delay(if (firstRound) 3_000 else 15_000)
                    firstRound = false
                    if (!available() || target != address) break
                    refresh()
                    currentCoroutineContext().ensureActive()
                    PROFILE_IDS.filter {
                        needsRecovery(it) && usableProfile(it)?.getConnectionState(car) == BluetoothProfile.STATE_CONNECTED
                    }.forEach { onConnectionChanged(it, car, BluetoothProfile.STATE_CONNECTED, -1) }
                    currentCoroutineContext().ensureActive()
                    val pending = pendingProfiles()
                    if (pending.isEmpty() || car.bondState != BluetoothDevice.BOND_BONDED) break
                    activeRoundProfiles = pending.toSet()
                    // A paired head unit can accept a profile connection without being discoverable.
                    val (direct, search) = pending.partition(::canRequestDuringHotspot)
                    requestProfiles(direct, car, hotspot = true)
                    if (search.isNotEmpty()) {
                        for (id in search) attempts[id] = attempts.getOrDefault(id, 0) + 1
                        if (!awaitCarDiscovery(search)) continue
                        requestProfiles(search, car, hotspot = false)
                    }
                    // An accepted request is not a connection; wait for the real profile event.
                    delay(8_000)
                    if (pendingProfiles().isEmpty()) break
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                DiagLog.w(TAG, "Bluetooth profile recovery loop stopped unexpectedly | error=${e.javaClass.simpleName}")
            } finally {
                if (ticket == generation) {
                    activeRoundProfiles = emptySet()
                    found = null
                    stopDiscovery()
                    job = null
                }
            }
        }
    }

    private suspend fun awaitCarDiscovery(pending: List<Int>): Boolean {
        val sighting = CompletableDeferred<Unit>()
        found = sighting
        if (adapter?.isDiscovering != true) ownDiscovery = adapter?.startDiscovery() == true
        val profileSummary = pending.joinToString(", ") { "${profileName(it)} (${attempts[it]}/$MAX_ATTEMPTS)" }
        val profileParams = pending.joinToString(",") { "${profileName(it)}:${attempts[it]}/$MAX_ATTEMPTS" }
        DiagLog.i(TAG, "Scanning for bonded car to recover dropped Bluetooth profiles ($profileSummary) | profiles=$profileParams discoveryStarted=$ownDiscovery")
        val seen = withTimeoutOrNull(15_000) { sighting.await(); true } == true
        found = null
        stopDiscovery()
        // Leave discovery started by another app alone and wait for the radio to become idle.
        repeat(20) { if (adapter?.isDiscovering == true) delay(100) }
        return seen
    }

    private fun requestProfiles(pending: List<Int>, car: BluetoothDevice, hotspot: Boolean) {
        if (pending.isEmpty() || !available() || !isTarget(car) || car.bondState != BluetoothDevice.BOND_BONDED ||
            adapter?.isDiscovering == true) return
        for (id in pending) {
            if (hotspot != canRequestDuringHotspot(id) || !needsRecovery(id) || !profileAllowed(id)) continue
            val proxy = usableProfile(id) ?: continue
            val state = proxy.getConnectionState(car)
            if (state == BluetoothProfile.STATE_CONNECTED || state == BluetoothProfile.STATE_CONNECTING ||
                (hotspot && state != BluetoothProfile.STATE_DISCONNECTED)) continue
            val attempt = if (hotspot) ++hotspotHfpAttempts else attempts.getOrDefault(id, 0)
            val manager = companion
            if (hotspot && manager != null) {
                val result = runCatching { manager.connect(car) }
                val status = result.getOrNull()
                val error = result.exceptionOrNull()?.let { (it.cause ?: it).javaClass.simpleName }
                DiagLog.i(TAG, "Requested car Bluetooth profiles through companion association | " +
                    "profile=HFP attempt=$attempt/$MAX_ATTEMPTS requested=${status == BluetoothStatusCodes.SUCCESS} status=$status error=$error")
                continue
            }
            val result = runCatching { requestConnection(proxy, car) }
            val accepted = result.getOrDefault(false)
            val error = result.exceptionOrNull()?.let { " error=${(it.cause ?: it).javaClass.simpleName}" }.orEmpty()
            DiagLog.i(
                TAG,
                if (accepted) "Requested ${profileName(id)} reconnect to car; waiting for profile connection event | profile=${profileName(id)} profileId=$id attempt=$attempt/$MAX_ATTEMPTS requested=true hotspot=$hotspot"
                else "System declined ${profileName(id)} reconnect request; will retry if budget remains | profile=${profileName(id)} profileId=$id attempt=$attempt/$MAX_ATTEMPTS requested=false hotspot=$hotspot$error"
            )
        }
    }

    private fun stopDiscovery() {
        if (ownDiscovery) runCatching { adapter?.cancelDiscovery() }
        ownDiscovery = false
    }

    private fun cancelRecovery(clearMissing: Boolean = true) {
        generation++
        job?.cancel()
        job = null
        activeRoundProfiles = emptySet()
        found = null
        if (clearMissing) missing.clear()
        stopDiscovery()
    }

    private fun resetAttempts() {
        stableConnections.values.forEach { it.cancel() }
        stableConnections.clear()
        attempts.clear()
        hotspotHfpAttempts = 0
    }

    private fun releaseProfiles() {
        listeners.clear() // Invalidates callbacks from bindings still being acquired.
        profiles.toMap().forEach { (id, proxy) -> runCatching { adapter?.closeProfileProxy(id, proxy) } }
        profiles.clear()
        unavailableProfiles.clear()
    }

    private fun disable() {
        cancelRecovery()
        resetAttempts()
        connected.clear()
        releaseProfiles()
        if (registered) runCatching { context.unregisterReceiver(receiver) }
        registered = false
    }

    /** Permanently stops recovery, unregisters receivers/listeners, closes profile proxies, and cancels [scope]. */
    override fun close() {
        if (closed) return
        closed = true
        if (started) prefs.unregisterListener(preferenceListener)
        disable()
        scope.cancel()
    }

    @Suppress("DEPRECATION")
    private fun device(intent: Intent): BluetoothDevice? = if (Build.VERSION.SDK_INT >= 33) {
        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
    } else intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)

    private companion object {
        const val TAG = "BtReconnect"
        const val MAX_ATTEMPTS = 3
        const val STABLE_CONNECTION_MS = 60_000L
        val PROFILE_IDS = listOf(BluetoothProfile.A2DP, BluetoothProfile.HEADSET)

        private fun profileName(id: Int) = when (id) {
            BluetoothProfile.A2DP -> "A2DP"
            BluetoothProfile.HEADSET -> "HFP"
            else -> "profile($id)"
        }
    }
}
