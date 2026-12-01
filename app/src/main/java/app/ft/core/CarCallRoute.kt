package app.ft.core

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Keeps VoIP/messenger calls (`MODE_IN_COMMUNICATION` / `MODE_COMMUNICATION_REDIRECT`) routed to
 * the paired car Bluetooth HFP/BLE headset while a car projection session is connected.
 *
 * Messengers such as Telegram or Max frequently initialize their audio engine slightly after
 * entering communication mode and reset the communication device to the phone earpiece or speaker.
 * [Attempt] retries route selection across that startup window and recovers drops back to the
 * earpiece, while respecting an explicit user switch to speakerphone or another headset once the
 * car route has been stable.
 */
class CarCallRoute(
    private val context: Context,
    private val prefs: Prefs,
    private val scope: CoroutineScope,
    private val tag: String,
    private val canRoute: () -> Boolean,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val nowMs: () -> Long = SystemClock::elapsedRealtime
) {
    internal data class BondedCar(
        val address: String,
        val name: String,
        val isAutomotive: Boolean
    )

    internal data class DeviceCandidate(
        val id: Int,
        val type: Int,
        val address: String,
        val productName: String
    )

    internal data class Target(
        val address: String,
        val exactName: String,
        val nameFilter: String,
        val automotiveAddresses: Set<String>,
        val automotiveNames: Set<String>
    )

    /** Pure decision state machine for route stabilization and bounded retries. */
    internal class Attempt(private val startedAtMs: Long) {
        private var carConfirmedSinceMs: Long? = null
        var carWasStable: Boolean = false
            private set
        private var lastRequestAtMs: Long = Long.MIN_VALUE
        var requestsSinceActive: Int = 0
            private set
        private var rejectedStreak: Int = 0

        fun nextPollDelayMs(now: Long): Long =
            if (!carWasStable && now - startedAtMs < INITIAL_WINDOW_MS) FAST_POLL_MS else STEADY_POLL_MS

        fun shouldRequest(now: Long, carId: Int?, activeId: Int?, activeType: Int?): Boolean {
            if (carId == null) {
                carConfirmedSinceMs = null
                return false
            }
            if (activeId == carId) {
                val since = carConfirmedSinceMs ?: now.also { carConfirmedSinceMs = it }
                if (now - since >= STABLE_MS) carWasStable = true
                requestsSinceActive = 0
                rejectedStreak = 0
                return false
            }
            carConfirmedSinceMs = null
            val inInitialWindow = now - startedAtMs < INITIAL_WINDOW_MS
            // Once car audio has been stable, do not override an explicit user switch to speakerphone or another headset.
            if (carWasStable && !inInitialWindow && activeType != null &&
                activeType != AudioDeviceInfo.TYPE_BUILTIN_EARPIECE &&
                activeType != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
            ) {
                return false
            }
            if (requestsSinceActive >= MAX_REQUESTS_WITHOUT_ACTIVE || rejectedStreak >= MAX_REJECTED_STREAK) {
                return false
            }
            val cooldown = if (inInitialWindow) INITIAL_RETRY_COOLDOWN_MS else LATER_RETRY_COOLDOWN_MS
            if (lastRequestAtMs != Long.MIN_VALUE && now - lastRequestAtMs < cooldown) {
                return false
            }
            lastRequestAtMs = now
            requestsSinceActive++
            return true
        }

        fun onRequestResult(accepted: Boolean) {
            if (accepted) rejectedStreak = 0 else rejectedStreak++
        }
    }

    private var job: Job? = null
    private var requested = false
    private var scoStarted = false

    fun start(audioManager: AudioManager? = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager) {
        val am = audioManager ?: return
        if (!canRoute() || !isMessengerMode(am.mode) || job?.isActive == true) return
        val attempt = Attempt(nowMs())
        var previousStatus: String? = null
        var launched: Job? = null
        launched = scope.launch(dispatcher, start = CoroutineStart.LAZY) {
            try {
                while (isActive && canRoute() && isMessengerMode(am.mode)) {
                    val now = nowMs()
                    val target = resolveTarget(prefs, readBondedCars())
                    var failed = false
                    runCatching {
                        if (Build.VERSION.SDK_INT >= 31) {
                            stepApi31(am, target, attempt, now, previousStatus) { previousStatus = it }
                        } else {
                            stepLegacy(am, target, attempt, now, previousStatus) { previousStatus = it }
                        }
                    }.onFailure {
                        DiagLog.w(tag, "Could not check messenger call route | error=${it.javaClass.simpleName}")
                        failed = true
                    }
                    if (failed) break
                    delay(attempt.nextPollDelayMs(now))
                }
            } finally {
                if (job === launched) job = null
            }
        }
        job = launched
        launched.start()
    }

    fun stop(audioManager: AudioManager? = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager) {
        job?.cancel()
        job = null
        val am = audioManager ?: run {
            requested = false
            scoStarted = false
            return
        }
        if (Build.VERSION.SDK_INT >= 31) {
            if (requested) {
                runCatching { am.clearCommunicationDevice() }
                    .onFailure { DiagLog.w(tag, "Could not release messenger call route | error=${it.javaClass.simpleName}") }
                requested = false
                DiagLog.i(tag, "Released messenger call audio route")
            }
        } else if (scoStarted) {
            @Suppress("DEPRECATION")
            runCatching {
                am.isBluetoothScoOn = false
                am.stopBluetoothSco()
            }.onFailure { DiagLog.w(tag, "Could not release legacy Bluetooth SCO call route | error=${it.javaClass.simpleName}") }
            scoStarted = false
            DiagLog.i(tag, "Released legacy Bluetooth SCO call audio route")
        }
    }

    @SuppressLint("NewApi")
    private fun stepApi31(
        am: AudioManager,
        target: Target,
        attempt: Attempt,
        now: Long,
        previousStatus: String?,
        updateStatus: (String) -> Unit
    ) {
        val candidates = am.availableCommunicationDevices
            .filter(::isHeadsetCommunicationDevice)
            .map { DeviceCandidate(it.id, it.type, it.address.orEmpty(), it.productName?.toString().orEmpty()) }
        val carCandidate = matchCommunicationDevice(candidates, target)
        val car = carCandidate?.let { match -> am.availableCommunicationDevices.firstOrNull { it.id == match.id } }
        val active = am.communicationDevice
        val status = "mode=${audioModeName(am.mode)} activeType=${active?.type} candidates=${candidates.size} " +
            "carAvailable=${car != null} carActive=${car != null && car.id == active?.id}"
        if (status != previousStatus) {
            DiagLog.i(tag, "Messenger call audio route | $status")
            updateStatus(status)
        }
        if (attempt.shouldRequest(now, car?.id, active?.id, active?.type) && car != null) {
            val accepted = am.setCommunicationDevice(car)
            attempt.onRequestResult(accepted)
            if (accepted) requested = true
            DiagLog.i(tag, "Requested car for messenger call | type=${car.type} accepted=$accepted attempt=${attempt.requestsSinceActive}")
        }
    }

    @Suppress("DEPRECATION")
    private fun stepLegacy(
        am: AudioManager,
        target: Target,
        attempt: Attempt,
        now: Long,
        previousStatus: String?,
        updateStatus: (String) -> Unit
    ) {
        val candidates = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
            .map { DeviceCandidate(it.id, it.type, it.address.orEmpty(), it.productName?.toString().orEmpty()) }
        val car = matchCommunicationDevice(candidates, target)
        val activeId = if (am.isBluetoothScoOn && car != null) car.id else null
        val activeType = if (am.isBluetoothScoOn) AudioDeviceInfo.TYPE_BLUETOOTH_SCO else null
        val status = "mode=${audioModeName(am.mode)} scoOn=${am.isBluetoothScoOn} candidates=${candidates.size} carAvailable=${car != null}"
        if (status != previousStatus) {
            DiagLog.i(tag, "Messenger call audio route | $status")
            updateStatus(status)
        }
        if (attempt.shouldRequest(now, car?.id, activeId, activeType) && car != null) {
            am.startBluetoothSco()
            am.isBluetoothScoOn = true
            scoStarted = true
            attempt.onRequestResult(true)
            DiagLog.i(tag, "Requested legacy Bluetooth SCO for messenger call | attempt=${attempt.requestsSinceActive}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun readBondedCars(): List<BondedCar> {
        if (Build.VERSION.SDK_INT >= 31 &&
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            return emptyList()
        }
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter ?: return emptyList()
        return runCatching {
            adapter.bondedDevices?.map { device ->
                BondedCar(
                    address = device.address.orEmpty(),
                    name = runCatching { device.name }.getOrNull().orEmpty(),
                    isAutomotive = runCatching {
                        device.bluetoothClass?.deviceClass == BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO
                    }.getOrDefault(false)
                )
            }.orEmpty()
        }.getOrDefault(emptyList())
    }

    companion object {
        const val MODE_COMMUNICATION_REDIRECT = 6

        internal const val INITIAL_WINDOW_MS = 6_000L
        internal const val STABLE_MS = 2_000L
        internal const val FAST_POLL_MS = 250L
        internal const val STEADY_POLL_MS = 1_000L
        internal const val INITIAL_RETRY_COOLDOWN_MS = 500L
        internal const val LATER_RETRY_COOLDOWN_MS = 1_500L
        internal const val MAX_REQUESTS_WITHOUT_ACTIVE = 6
        internal const val MAX_REJECTED_STREAK = 4

        /** True when any phone or messenger voice call is active or ringing. */
        fun isCallMode(mode: Int?): Boolean =
            mode == AudioManager.MODE_RINGTONE ||
                mode == AudioManager.MODE_IN_CALL ||
                isMessengerMode(mode)

        /** True when a VoIP/messenger communication call route is active. */
        fun isMessengerMode(mode: Int?): Boolean =
            mode == AudioManager.MODE_IN_COMMUNICATION ||
                mode == MODE_COMMUNICATION_REDIRECT

        fun audioModeName(mode: Int): String = when (mode) {
            AudioManager.MODE_NORMAL -> "normal"
            AudioManager.MODE_RINGTONE -> "ringtone"
            AudioManager.MODE_IN_CALL -> "in_call"
            AudioManager.MODE_IN_COMMUNICATION -> "in_communication"
            4 -> "call_screening"
            5 -> "call_redirect"
            MODE_COMMUNICATION_REDIRECT -> "communication_redirect"
            else -> "unknown"
        }

        internal fun isHeadsetCommunicationDevice(info: AudioDeviceInfo): Boolean =
            info.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || info.type == AudioDeviceInfo.TYPE_BLE_HEADSET

        internal fun resolveTarget(prefs: Prefs, bonded: List<BondedCar>): Target {
            val locked = if (prefs.carProtocol == CarProtocol.CARLIFE) prefs.carLifeVehicleAddress.trim() else ""
            val preferredAddress = locked.ifBlank { prefs.carBtAddress.trim() }
            val nameFilter = if (locked.isBlank()) prefs.carBtName.trim() else ""
            val matchedBonded = when {
                preferredAddress.isNotEmpty() -> bonded.firstOrNull { it.address.equals(preferredAddress, true) }
                nameFilter.isNotEmpty() -> bonded.firstOrNull { it.name.contains(nameFilter, true) }
                else -> bonded.singleOrNull { it.isAutomotive }
            }
            val savedName = if (prefs.carProtocol == CarProtocol.CARLIFE) prefs.carLifeVehicleName.trim() else ""
            val exactName = matchedBonded?.name?.takeIf { it.isNotBlank() } ?: savedName
            val autoDevices = if (locked.isBlank()) bonded.filter { it.isAutomotive } else emptyList()
            return Target(
                address = preferredAddress.ifBlank { matchedBonded?.address.orEmpty() },
                exactName = exactName,
                nameFilter = nameFilter,
                automotiveAddresses = autoDevices.mapNotNull { it.address.takeIf(String::isNotBlank) }.toSet(),
                automotiveNames = autoDevices.mapNotNull { it.name.takeIf(String::isNotBlank) }.toSet()
            )
        }

        private fun String.isUnusableAddress(): Boolean = isBlank() || this == "02:00:00:00:00:00"

        internal fun matchCommunicationDevice(candidates: List<DeviceCandidate>, target: Target): DeviceCandidate? {
            val headsets = candidates.filter {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            }
            if (headsets.isEmpty()) return null
            if (!target.address.isUnusableAddress()) {
                headsets.firstOrNull { it.address.equals(target.address, true) }?.let { return it }
            }
            if (target.exactName.isNotBlank()) {
                headsets.singleOrNull {
                    (it.address.isUnusableAddress() || target.address.isUnusableAddress()) &&
                        target.exactName.equals(it.productName, true)
                }?.let { return it }
            }
            if (target.nameFilter.isNotBlank()) {
                headsets.singleOrNull {
                    (it.address.isUnusableAddress() || target.address.isUnusableAddress()) &&
                        it.productName.contains(target.nameFilter, true)
                }?.let { return it }
            }
            if (target.address.isUnusableAddress() && target.automotiveAddresses.isNotEmpty()) {
                headsets.singleOrNull { addr ->
                    target.automotiveAddresses.any { it.equals(addr.address, true) }
                }?.let { return it }
            }
            if (target.address.isUnusableAddress() && target.automotiveNames.isNotEmpty()) {
                headsets.singleOrNull { candidate ->
                    candidate.address.isUnusableAddress() &&
                        target.automotiveNames.any { it.equals(candidate.productName, true) }
                }?.let { return it }
            }
            return null
        }
    }
}
