package app.ft.carlife

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import app.ft.core.DiagLog
import app.ft.core.Prefs
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Manages Wi-Fi Direct (P2P) discovery, service discovery, group negotiation, and failure
 * recovery for wireless CarLife connections.
 *
 * State and callbacks are driven on the Main looper (matching [WifiP2pManager]'s callback thread).
 * Supports standard P2P peer joins, direct-SSID joins (when credentials arrive over Bluetooth),
 * temporary phone-owned groups (`carP2pPhoneGroup`), and automatic GO-intent role alternation
 * (`carP2pAutoRole`) across retries.
 */
@SuppressLint("MissingPermission")
class CarFinder(private val context: Context, private val prefs: Prefs, private val scope: CoroutineScope) {
    /** Snapshot of a discovered Wi-Fi Direct peer. */
    data class Peer(val name: String, val address: String, val status: Int, val groupOwner: Boolean)
    /** Active, verified Wi-Fi Direct group link details. */
    data class Link(val groupOwnerIp: String, val iface: String?, val weAreOwner: Boolean, val name: String, val frequencyMhz: Int = 0)
    private data class ServiceMatch(val address: String, val name: String, val expiresAt: Long)
    private class PhoneGroup(val peer: Peer, val name: String) {
        var invitationSent = false

        fun owns(group: WifiP2pGroup) = group.isGroupOwner && group.networkName == name
    }

    private val tag = "P2P"
    private val manager = context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private var channel: WifiP2pManager.Channel? = null
    private var receiver: BroadcastReceiver? = null
    private var loop: Job? = null
    @Volatile private var connecting: String? = null
    @Volatile private var attemptAt = 0L
    @Volatile private var searching = false
    @Volatile private var enabled = true
    @Volatile private var armed = false
    private var watchdog: Job? = null
    private var bluetoothCloseCheck: Job? = null
    private var recovery: Job? = null
    private var preparation: Job? = null
    private var ownerDiscovery: Job? = null
    private var freshPeersTimeout: Job? = null
    private var awaitingFreshPeers = false
    private var pendingServiceMatch: ServiceMatch? = null
    private val waitingForOwnerPeers get() = ownerDiscovery != null || awaitingFreshPeers
    internal val preparingRetry: Boolean get() = recovery != null || preparation?.isActive == true
    private var groupProbe: Job? = null
    private var busyProbe: Job? = null
    private var reopen: Job? = null
    private var lifecycle = 0L
    private var attempt = 0L
    private var peersVersion = 0L
    private var groupVersion = 0L
    private var stopDiagnostics: (() -> Unit)? = null
    private var failures = 0
    // Retry preference is local to this peer and connection sequence, never persisted.
    private var roleRetryAddress = ""
    private var retryOwnerIntent = defaultOwnerIntent()
    private var bluetoothGeneration = 0L
    private var joiningRoleGeneration: Long? = null
    private var joiningOwnerIntent = 0
    private var waitingForRoleClient = false
    private var phoneGroup: PhoneGroup? = null
    private var phoneGroupTriedFor = ""
    private var lastNoMatch = ""
    private var lastSnapshot = ""
    private var lastGroupSnapshot = ""
    private var announcedName = ""
    private var triedDirectSsid = ""
    private var awaitingRetryAnnouncement = false
    private var joiningAddress = ""
    private var bluetoothAddress = ""
    private var joiningBluetoothAddress = ""
    /** Monotonic counter bumped whenever the approved transport group or peer identity changes. */
    @Volatile var connectionGeneration = 0L
        private set
    private var groupOwnerAddress = ""
    /** Bluetooth MAC correlated with the currently joined Wi-Fi Direct peer, if known. */
    var connectedBluetoothAddress = ""
        private set
    /** P2P MAC address of the currently joined car peer, if matched. */
    var connectedPeerAddress = ""
        private set
    private val locked get() = prefs.carLifeVehicleAddress.orEmpty().isNotBlank()

    // An announcement accepted before the first pin can belong to another caller.
    // Recheck its owner whenever it is used, including after the vehicle is pinned.
    private val trustedAnnouncement: String
        get() {
            val bound = prefs.carLifeVehicleAddress.orEmpty()
            return if (bound.isBlank() || bluetoothAddress.equals(bound, true)) announcedName else ""
        }
    private val awaitingAnnouncement get() = bluetoothAddress.isNotBlank() && announcedName.isBlank()
    private val targetName: String
        get() = if (locked || bluetoothAddress.isNotBlank()) trustedAnnouncement else prefs.carP2pName

    private fun pick(ps: List<Peer>, want: String = targetName): Peer? =
        if (awaitingAnnouncement || awaitingRetryAnnouncement) null
        else if (locked) CarMatch.known(ps, trustedAnnouncement, prefs.carLifeWifiAddress.orEmpty())
        else CarMatch.pick(ps, want, prefs.carBtAddress)?.first

    private fun visible(p: Peer): Boolean = prefs.showOtherDevicesInLogs ||
        p.address.equals(joiningAddress, true) && joiningAddress.isNotBlank() ||
        p.address.equals(connectedPeerAddress, true) && connectedPeerAddress.isNotBlank() ||
        pick(_peers.value)?.address?.equals(p.address, true) == true

    /**
     * Restores a still-valid role-retry override from the process-wide [roleRetryByPrefs] cache
     * (surviving `stop()` and `CarFinder` recreation across service restarts within [ROLE_RETRY_TTL_MS]).
     */
    private fun restoreSavedRoleRetry(saved: PendingRoleRetry? = validSavedRoleRetry()) {
        if (saved != null) {
            roleRetryAddress = saved.peerAddress
            retryOwnerIntent = saved.ownerIntent
        } else {
            roleRetryAddress = ""
            retryOwnerIntent = defaultOwnerIntent()
        }
    }

    private fun validSavedRoleRetry(): PendingRoleRetry? {
        if (!prefs.carP2pAutoRole) {
            roleRetryByPrefs.remove(prefs)
            return null
        }
        val saved = roleRetryByPrefs[prefs] ?: return null
        if (SystemClock.elapsedRealtime() >= saved.expiresAt) {
            roleRetryByPrefs.remove(prefs)
            return null
        }
        return saved
    }

    /** A new RFCOMM caller must announce its own group; never reuse an earlier caller's name. */
    fun beginBluetoothExchange(address: String) {
        if (!bluetoothAddress.equals(address, true)) {
            val previousBt = bluetoothAddress
            val saved = validSavedRoleRetry()
            bluetoothGeneration++
            val sameCallerAcrossRestart = previousBt.isBlank() && saved != null &&
                (saved.bluetoothAddress.isBlank() || saved.bluetoothAddress.equals(address, true))
            if (sameCallerAcrossRestart) restoreSavedRoleRetry(saved)
            else resetRoleRetry(clearSaved = true)
            phoneGroupTriedFor = ""
        }
        if (waitingForOwnerPeers) {
            cancelOwnerDiscovery()
            peersVersion++
        }
        bluetoothAddress = address
        announcedName = ""
        triedDirectSsid = ""
        pendingServiceMatch = null
    }

    // Remembered names keep legacy discovery working, but are not proof that a new
    // Bluetooth caller owns an already active WiFi group.
    private fun bluetoothFor(address: String): String {
        if (bluetoothAddress.isBlank() || announcedName.isBlank()) return ""
        if (locked && !bluetoothAddress.equals(prefs.carLifeVehicleAddress, true)) return ""
        val fresh = CarMatch.known(_peers.value, announcedName, "")
        return if (fresh?.address?.equals(address, true) == true) bluetoothAddress else ""
    }

    @Volatile private var searchStartedAt = 0L
    @Volatile var busyStreak = 0
        private set
    @Volatile var myName = ""
        private set
    private var servicesChannel: WifiP2pManager.Channel? = null
    private val servicesSeen = HashSet<String>()
    private val peerDetails = HashMap<String, String>()
    private val SERVICES_AFTER_MS = 8_000L
    // Allow ~2 full-band discoverPeers() cycles before interleaving single-channel 5 GHz probes,
    // because discoverPeersOnSpecificFrequency() interrupts ongoing full-band P2P discovery.
    private val NARROW_AFTER_MS = 12_000L
    private val MAX_RECOVERY_WAIT_MS = 30_000L
    private val NARROW = listOf(5745, 5785, 5765, 5180, 5200, 5220, 5240, 5805, 5825)
    private var snapshotAt = 0L
    @Volatile private var namedAt = 0L
    private var notedMatch = ""
    private var narrowNoted = false
    private var narrowIndex = 0
    private val _peers = MutableStateFlow<List<Peer>>(emptyList())
    private val _link = MutableStateFlow<Link?>(null)
    internal val connectedFrequencyMhz get() = _link.value?.frequencyMhz ?: 0
    val joined: Boolean get() = _link.value != null
    var onJoined: ((Link) -> Unit)? = null
    var onVehicleIdentified: (() -> Unit)? = null
    var onLeft: (() -> Unit)? = null
    var onRetry: ((name: String, attempt: Int) -> Unit)? = null
    // Called after teardown, or with groupKept=true when retry can reuse a live group.
    var onRetryReady: (suspend (groupKept: Boolean) -> Boolean)? = null
    var onJoinTimeout: ((seconds: Int) -> Unit)? = null

    /**
     * Initializes [WifiP2pManager] channel, registers P2P state/peer/connection receivers,
     * starts the periodic discovery loop, and checks for an already-formed group.
     */
    fun start() {
        val m = manager
        if (m == null) {
            DiagLog.w(tag, "Wi-Fi Direct is unavailable on this device")
            return
        }
        if (channel != null || receiver != null) return
        restoreSavedRoleRetry()
        lifecycle++
        val life = lifecycle
        val ch = openChannel()
        if (ch == null) {
            DiagLog.w(tag, "Could not create Wi-Fi Direct channel")
            return
        }
        channel = ch
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (lifecycle == life && receiver === this) handle(i)
            }
        }
        receiver = r
        val f = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_DISCOVERY_CHANGED_ACTION)
        }
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(r, f, Context.RECEIVER_EXPORTED) else context.registerReceiver(r, f)
        stopDiagnostics = P2pDiagnostics.register(context, m, {
            "attempt=$attempt peer=${connecting ?: "none"} recovering=${recovery != null}" +
                if (connecting != null) " elapsed=${android.os.SystemClock.elapsedRealtime() - attemptAt}ms" else ""
        }) { reason ->
            if (current(ch, life)) onGroupCreationFailed(reason)
        }
        startDiscoveryLoop()
        checkExisting()
    }

    private fun startDiscoveryLoop(retry: Boolean = false) {
        loop?.cancel()
        val retryAttempt = attempt
        val caller = bluetoothAddress
        loop = scope.launch(Dispatchers.Main) {
            var tick = 0
            // Recovery starts a full scan immediately. Space the next four scans 5s apart.
            if (retry) delay(JoinWatch.DISCOVER_EVERY_MS)
            while (isActive) {
                if (searching && enabled && recovery == null && groupProbe == null && _link.value == null && connecting == null) {
                    val fast = retry && tick < 4 && attempt == retryAttempt && caller.equals(bluetoothAddress, true)
                    when {
                        fast && tick % 2 == 0 && canNarrow() -> {
                            val saved = if (caller.equals(prefs.carLifeVehicleAddress, true))
                                prefs.carLifeFrequencyMhz else 0
                            discoverOn(retryFrequency(saved, tick / 2))
                        }
                        fast -> discover()
                        narrowDue(tick) -> discoverOn(NARROW[narrowIndex++ % NARROW.size])
                        wantsServices() && tick % 2 == 1 -> discoverServices()
                        else -> discover()
                    }
                    tick++
                }
                delay(JoinWatch.DISCOVER_EVERY_MS)
            }
        }
    }

    private fun openChannel(): WifiP2pManager.Channel? {
        val m = manager ?: return null
        val life = lifecycle
        var made: WifiP2pManager.Channel? = null
        made = runCatching {
            m.initialize(context, Looper.getMainLooper()) {
                if (lifecycle != life || channel !== made) return@initialize
                DiagLog.w(tag, "Wi-Fi Direct channel was lost, reopening")
                cancelAttempt()
                _peers.value = emptyList()
                peersVersion++
                channel = null
                reopen?.cancel()
                reopen = scope.launch(Dispatchers.Main) {
                    delay(1000)
                    if (lifecycle == life && channel == null && receiver != null) {
                        channel = openChannel()
                        val pending = phoneGroup?.takeIf { _link.value == null }
                        if (pending != null) {
                            restart(pending.peer, "WiFi Direct channel was lost during temporary group setup")
                        } else {
                            checkExisting()
                            if (searching && enabled) discover()
                        }
                    }
                }
            }
        }.getOrNull()
        return made
    }

    private fun current(ch: WifiP2pManager.Channel, life: Long) =
        lifecycle == life && receiver != null && channel === ch

    // Always defer Group Owner role to the car on the first attempt: head units like
    // Toyota/DesaySV stall in INVITED or fail provision discovery if the phone forces
    // ownerIntent=15 upfront. When carP2pAutoRole is enabled, retries alternate to 15.
    private fun defaultOwnerIntent() = 0

    /**
     * Fails fast when Android 15+ reports an asynchronous P2P group creation failure
     * (e.g., provision discovery failed) instead of waiting for the full join timeout.
     */
    internal fun onGroupCreationFailed(reason: Int) {
        // Reason 0 (cancelled) is emitted by our own cancelConnect()/teardown; ignore it here.
        if (reason == 0) return
        if (receiver == null || channel == null || !enabled || recovery != null || groupProbe != null || _link.value != null) return
        if (phoneGroup != null) return
        val name = connecting ?: return
        val p = theCar(_peers.value) ?: Peer(name, joiningAddress, WifiP2pDevice.FAILED, false)
        val why = "group creation failed (reason=$reason: ${P2pDiagnostics.failureReasonName(reason)})"
        joiningRoleGeneration?.let { planRoleRetry(joiningAddress, joiningOwnerIntent, it, why) }
        restart(p, why)
    }

    internal fun onBluetoothClosed(address: String, generation: Long) {
        val m = manager ?: return
        val ch = channel ?: return
        val name = connecting ?: return
        val life = lifecycle
        val id = attempt
        fun pendingJoin() = current(ch, life) && enabled && attempt == id && connecting == name &&
            recovery == null && groupProbe == null && _link.value == null && phoneGroup == null &&
            address.isNotBlank() && address.equals(joiningBluetoothAddress, true) &&
            address.equals(bluetoothAddress, true)

        if (!pendingJoin() || bluetoothCloseCheck?.isActive == true) return
        DiagLog.i(tag, "Bluetooth closed during Wi-Fi Direct join | attempt=$id btGen=$generation; checking for a group")
        bluetoothCloseCheck = scope.launch(Dispatchers.Main) {
            // Some head units close RFCOMM before Android publishes the group.
            delay(1_500)
            if (!pendingJoin()) return@launch
            val group = groupVersion
            val info = try {
                withTimeoutOrNull(2_000) {
                    val result = CompletableDeferred<WifiP2pInfo?>()
                    try {
                        m.requestConnectionInfo(ch) { result.complete(it) }
                        result.await()
                    } finally {
                        result.cancel()
                    }
                }
            } catch (e: SecurityException) {
                null
            } catch (e: IllegalArgumentException) {
                null
            }
            if (!pendingJoin() || groupVersion != group) return@launch
            if (info?.groupFormed == true) {
                onGroup(info)
            } else {
                DiagLog.d(tag, "Wi-Fi Direct group not ready after Bluetooth close; keeping join active | attempt=$id btGen=$generation")
            }
        }
    }

    private fun intentName(intent: Int) = if (intent == 15) "phone_owner" else "car_owner"

    private fun resetRoleRetry(clearSaved: Boolean = false) {
        roleRetryAddress = ""
        retryOwnerIntent = defaultOwnerIntent()
        if (clearSaved) roleRetryByPrefs.remove(prefs)
    }

    private fun planRoleRetry(address: String, ownerIntent: Int, generation: Long, reason: String = "join timeout") {
        if (prefs.carP2pAutoRole && address.isNotBlank() && generation == bluetoothGeneration) {
            roleRetryAddress = address
            retryOwnerIntent = if (ownerIntent == 0) 15 else 0
            roleRetryByPrefs[prefs] = PendingRoleRetry(
                peerAddress = address,
                bluetoothAddress = bluetoothAddress,
                ownerIntent = retryOwnerIntent,
                expiresAt = SystemClock.elapsedRealtime() + ROLE_RETRY_TTL_MS
            )
            val roleHint = if (retryOwnerIntent == 15) "will try phone as group owner" else "will let car be group owner"
            DiagLog.i(tag, "Switching Wi-Fi Direct group owner preference for next retry ($roleHint) | prevIntent=$ownerIntent(${intentName(ownerIntent)}) nextIntent=$retryOwnerIntent(${intentName(retryOwnerIntent)}) reason=\"$reason\"")
        } else resetRoleRetry(clearSaved = true)
    }

    private fun cancelAttempt() {
        cancelOwnerDiscovery()
        resetRoleRetry(clearSaved = false)
        attempt++
        busyProbe?.cancel()
        busyProbe = null
        watchdog?.cancel()
        watchdog = null
        bluetoothCloseCheck?.cancel()
        bluetoothCloseCheck = null
        recovery?.cancel()
        recovery = null
        awaitingRetryAnnouncement = false
        preparation?.cancel()
        preparation = null
        cancelGroupProbe()
        connecting = null
        joiningAddress = ""
        joiningRoleGeneration = null
        connectedPeerAddress = ""
        connectedBluetoothAddress = ""
    }

    private fun cancelGroupProbe() {
        groupProbe?.cancel()
        groupProbe = null
        waitingForRoleClient = false
    }

    private fun cancelOwnerDiscovery() {
        ownerDiscovery?.cancel()
        ownerDiscovery = null
        finishOwnerPeerWait()
        pendingServiceMatch = null
    }

    private fun finishOwnerPeerWait() {
        freshPeersTimeout?.cancel()
        freshPeersTimeout = null
        awaitingFreshPeers = false
    }

    /** Begins periodic Wi-Fi Direct peer/service discovery if not already searching. */
    fun search() {
        if (searching) return
        searching = true
        searchStartedAt = android.os.SystemClock.elapsedRealtime()
        DiagLog.i(tag, "Started Wi-Fi Direct peer discovery")
        val life = lifecycle
        scope.launch(Dispatchers.Main) {
            if (lifecycle == life && receiver != null && recovery == null && groupProbe == null && _link.value == null && connecting == null) discover()
        }
    }

    /** Queries Android's current P2P connection state to adopt or re-verify an existing group. */
    fun checkExisting() {
        val m = manager ?: return
        val ch = channel ?: return
        val life = lifecycle
        val group = groupVersion
        runCatching {
            m.requestConnectionInfo(ch) { info ->
                if (current(ch, life) && enabled && groupVersion == group && recovery == null && info != null && info.groupFormed) {
                    onGroup(info)
                }
            }
        }
    }

    private fun narrowDue(tick: Int): Boolean {
        if (tick % 3 != 2) return false
        if (android.os.SystemClock.elapsedRealtime() - namedAt < NARROW_AFTER_MS) return false
        return canNarrow()
    }

    internal fun retryFrequency(saved: Int, index: Int): Int {
        val first = saved.takeIf { it in 2400..7125 } ?: NARROW.first()
        return if (index == 0) first else NARROW.first { it != first }
    }

    private fun canNarrow(): Boolean {
        if (Build.VERSION.SDK_INT < 33 || !armed || pick(_peers.value) != null) return false
        return runCatching { manager?.isChannelConstrainedDiscoverySupported == true }.getOrDefault(false)
    }

    @SuppressLint("NewApi")
    private fun discoverOn(mhz: Int) {
        val m = manager ?: return
        val ch = channel ?: return
        if (!enabled || recovery != null || groupProbe != null || connecting != null || _link.value != null) return
        if (!narrowNoted) {
            narrowNoted = true
            val label = targetName.trim().ifBlank { "the car" }
            DiagLog.i(tag, "'$label' has not appeared in full-band scan yet, also scanning common car 5 GHz channels | channelsMhz=${NARROW.joinToString(",")}")
        }
        runCatching {
            DiagLog.i(tag, "Scanning WiFi Direct | freqMhz=$mhz")
            m.discoverPeersOnSpecificFrequency(ch, mhz, object : WifiP2pManager.ActionListener {
                override fun onSuccess() = Unit
                override fun onFailure(reason: Int) { DiagLog.d(tag, "Single-channel Wi-Fi Direct scan failed | freqMhz=$mhz reason=$reason(${failureName(reason)})") }
            })
        }.onFailure { DiagLog.d(tag, "Single-channel Wi-Fi Direct scan unavailable | freqMhz=$mhz error=${it.message ?: it.javaClass.simpleName}") }
    }

    private fun wantsServices(): Boolean {
        val want = targetName.trim()
        if (want.startsWith("_")) return true
        if (!searching) return false
        val waited = android.os.SystemClock.elapsedRealtime() - searchStartedAt
        if (want.isEmpty()) return waited > SERVICES_AFTER_MS
        return busyStreak == 0 && waited > NARROW_AFTER_MS && pick(_peers.value) == null
    }

    private fun discoverServices() {
        val m = manager ?: return
        val ch = channel ?: return
        if (!enabled || recovery != null || groupProbe != null || connecting != null || _link.value != null) return
        val life = lifecycle
        if (servicesChannel !== ch) {
            runCatching {
                m.setDnsSdResponseListeners(ch,
                    { instance, type, device -> if (current(ch, life)) onService("dns-sd", instance.orEmpty(), type.orEmpty(), device) },
                    { domain, _, device ->
                        if (current(ch, life) && device != null && (prefs.showOtherDevicesInLogs ||
                                visible(Peer(device.deviceName.orEmpty(), device.deviceAddress.orEmpty(), device.status, device.isGroupOwner)))) {
                            val key = "txt|${device.deviceAddress}|$domain"
                            if (servicesSeen.add(key)) DiagLog.i(tag, "Received Wi-Fi Direct DNS-SD TXT record from peer | peer='${device.deviceName}' domain=$domain")
                        }
                    })
                m.setUpnpServiceResponseListener(ch) { names, device ->
                    if (current(ch, life)) onService("upnp", names.orEmpty().joinToString(), "", device)
                }
                m.clearServiceRequests(ch, null)
                m.addServiceRequest(ch, android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceRequest.newInstance(), null)
                m.addServiceRequest(ch, android.net.wifi.p2p.nsd.WifiP2pUpnpServiceRequest.newInstance(), null)
                servicesChannel = ch
                DiagLog.i(tag, "Enabled Wi-Fi Direct service discovery (DNS-SD and UPnP) alongside peer search")
            }.onFailure { DiagLog.w(tag, "Could not register Wi-Fi Direct service discovery | error=${it.message ?: it.javaClass.simpleName}") }
        }
        m.discoverServices(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() = Unit
            override fun onFailure(reason: Int) {
                DiagLog.d(tag, "Wi-Fi Direct service discovery request failed | reason=$reason(${failureName(reason)})")
                if (reason == WifiP2pManager.NO_SERVICE_REQUESTS) servicesChannel = null
            }
        })
    }

    private fun matchesService(base: String): Boolean {
        val want = targetName.trim()
        return want.isNotEmpty() && (base.equals(want, true) ||
            (!locked && base.isNotEmpty() && want.startsWith(base, true) && base.startsWith("_")))
    }

    private fun onService(kind: String, instance: String, type: String, device: WifiP2pDevice?) {
        val d = device ?: return
        val base = instance.substringBefore('.')
        val match = matchesService(base)
        val peer = Peer(d.deviceName.orEmpty(), d.deviceAddress.orEmpty(), d.status, d.isGroupOwner)
        val key = "${d.deviceAddress}|$instance"
        if ((match || visible(peer)) && servicesSeen.add(key)) DiagLog.i(tag, "Discovered Wi-Fi Direct service from peer | kind=$kind instance='$instance' type='$type' peer='${d.deviceName}' addr=${d.deviceAddress}")
        if (!armed || !enabled || recovery != null || groupProbe != null || _link.value != null || connecting != null || !match) return
        DiagLog.i(tag, "Peer offers matching CarLife service, connecting now | peer='${d.deviceName}' addr=${d.deviceAddress} service='$base'")
        connect(peer, serviceName = base)
    }

    private fun describe(d: WifiP2pDevice) {
        if (!visible(Peer(d.deviceName.orEmpty(), d.deviceAddress.orEmpty(), d.status, d.isGroupOwner))) return
        val sig = "${d.deviceName}|${d.status}|${d.isGroupOwner}"
        if (peerDetails[d.deviceAddress] == sig) return
        peerDetails[d.deviceAddress ?: return] = sig
        DiagLog.d(tag, "Wi-Fi Direct peer details updated | name='${d.deviceName}' addr=${d.deviceAddress} status=${d.status}(${statusName(d.status)}) owner=${d.isGroupOwner} type=${d.primaryDeviceType} " +
            "pbc=${d.wpsPbcSupported()} keypad=${d.wpsKeypadSupported()} display=${d.wpsDisplaySupported()} services=${d.isServiceDiscoveryCapable}" +
            if (Build.VERSION.SDK_INT >= 30) " wfd=${d.wfdInfo?.let { "on=${it.isEnabled},type=${it.deviceType}" } ?: "none"}" else "")
    }

    private fun discover() {
        val m = manager ?: return
        val ch = channel ?: return
        if (!enabled || recovery != null || groupProbe != null || connecting != null || _link.value != null) return
        val life = lifecycle
        m.discoverPeers(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                if (!current(ch, life)) return
                if (busyStreak > 0) DiagLog.i(tag, "Wi-Fi Direct peer discovery resumed after BUSY refusals | refusals=$busyStreak")
                busyStreak = 0
            }

            override fun onFailure(reason: Int) {
                if (!current(ch, life)) return
                if (reason == WifiP2pManager.BUSY) busyStreak++
                DiagLog.w(tag, "Wi-Fi Direct peer discovery failed" +
                    (if (reason == WifiP2pManager.BUSY && busyStreak == 3) ", checking for an unfinished negotiation (hotspot or casting can also keep P2P busy)" else "") +
                    " | reason=$reason(${failureName(reason)}) busyStreak=$busyStreak")
                if (reason == WifiP2pManager.BUSY && busyStreak >= 3) recoverBusyDiscovery()
            }
        })
    }

    @Suppress("DEPRECATION")
    private fun recoverBusyDiscovery() {
        val m = manager ?: return
        val ch = channel ?: return
        if (busyProbe?.isActive == true) return
        val life = lifecycle
        val id = attempt
        val group = groupVersion
        fun waiting() = current(ch, life) && enabled && armed && busyStreak >= 3 &&
            attempt == id && groupVersion == group && connecting == null &&
            recovery == null && groupProbe == null && _link.value == null
        if (!waiting()) return
        busyProbe = scope.launch(Dispatchers.Main) {
            val info = CompletableDeferred<WifiP2pInfo>()
            val network = CompletableDeferred<android.net.NetworkInfo?>()
            try {
                withTimeoutOrNull(2_000) {
                    m.requestConnectionInfo(ch) { if (it != null) info.complete(it) }
                    val existing = info.await()
                    if (!waiting()) return@withTimeoutOrNull
                    if (existing.groupFormed) {
                        onGroup(existing)
                        return@withTimeoutOrNull
                    }
                    m.requestNetworkInfo(ch) { network.complete(it) }
                    // A restarted service has no local attempt, but Android may
                    // still be negotiating the old invitation. BUSY by itself
                    // is not evidence: leave idle networks and live groups alone.
                    if (network.await()?.detailedState == android.net.NetworkInfo.DetailedState.CONNECTING && waiting()) {
                        restart(Peer(targetName, "", WifiP2pDevice.INVITED, false),
                            "Android is still negotiating an earlier WiFi Direct connection")
                    }
                }
            } catch (e: SecurityException) {
                DiagLog.w(tag, "Permission denied while checking busy Wi-Fi Direct state | error=${e.javaClass.simpleName}")
            } catch (e: IllegalArgumentException) {
                DiagLog.w(tag, "Unable to query busy Wi-Fi Direct state | error=${e.javaClass.simpleName}")
            } finally {
                info.cancel()
                network.cancel()
            }
        }
    }

    private fun failureName(reason: Int) = when (reason) {
        WifiP2pManager.ERROR -> "internal error"
        WifiP2pManager.P2P_UNSUPPORTED -> "not supported"
        WifiP2pManager.BUSY -> "busy"
        WifiP2pManager.NO_SERVICE_REQUESTS -> "no service requests"
        WifiP2pManager.NO_PERMISSION -> "permission denied"
        else -> "code $reason"
    }

    private fun handle(i: Intent) {
        val m = manager ?: return
        val ch = channel ?: return
        when (i.action) {
            WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                val on = i.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1) == WifiP2pManager.WIFI_P2P_STATE_ENABLED
                enabled = on
                if (on) servicesChannel = null
                DiagLog.i(tag, if (on) "WiFi Direct enabled" else "WiFi Direct disabled")
                if (!on) {
                    cancelAttempt()
                    phoneGroup = null
                    phoneGroupTriedFor = ""
                    if (prefs.carP2pPhoneGroup) failures = 0
                    groupVersion++
                    peersVersion++
                    _peers.value = emptyList()
                    if (_link.value != null) {
                        _link.value = null
                        onLeft?.invoke()
                    }
                } else if (searching) discover()
            }
            WifiP2pManager.WIFI_P2P_DISCOVERY_CHANGED_ACTION -> DiagLog.d(tag,
                "discovery state=${i.getIntExtra(WifiP2pManager.EXTRA_DISCOVERY_STATE, -1)} attempt=$attempt recovering=${recovery != null}")
            WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION -> {
                val me: WifiP2pDevice? = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_DEVICE, WifiP2pDevice::class.java)
                    else @Suppress("DEPRECATION") i.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_DEVICE)
                me?.deviceName?.takeIf { it.isNotBlank() }?.let { myName = it }
            }
            WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> refreshPeers()
            WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                val info: WifiP2pInfo? = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_INFO, WifiP2pInfo::class.java) else @Suppress("DEPRECATION") i.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_INFO)
                @Suppress("DEPRECATION")
                val network: android.net.NetworkInfo? = i.getParcelableExtra(WifiP2pManager.EXTRA_NETWORK_INFO)
                DiagLog.d(tag, "connection changed: formed=${info?.groupFormed} weAreOwner=${info?.isGroupOwner} " +
                    "network=${network?.detailedState} attempt=$attempt recovering=${recovery != null}")
                if (info != null && info.groupFormed) {
                    onGroup(info)
                } else {
                    groupVersion++
                    cancelGroupProbe()
                    if (_link.value != null) {
                        cancelAttempt()
                        phoneGroup = null
                        phoneGroupTriedFor = ""
                        peersVersion++
                        _peers.value = emptyList()
                        _link.value = null
                        DiagLog.w(tag, "left the car group")
                        onLeft?.invoke()
                    }
                }
            }
        }
    }

    private fun refreshPeers() {
        val m = manager ?: return
        val ch = channel ?: return
        val life = lifecycle
        val version = ++peersVersion
        m.requestPeers(ch) { list ->
            if (!current(ch, life) || version != peersVersion) return@requestPeers
            // The request at expiry supersedes every request sent during the window.
            val finalSnapshot = awaitingFreshPeers
            finishOwnerPeerWait()
            val ps = list.deviceList.map { Peer(it.deviceName ?: "", it.deviceAddress ?: "", it.status, it.isGroupOwner) }
            snapshotAt = SystemClock.elapsedRealtime()
            if (waitingForOwnerPeers || finalSnapshot) {
                val before = theCar(_peers.value)?.groupOwner
                val after = theCar(ps)?.groupOwner
                if (before != after) DiagLog.i(tag, "Car group owner changed | before=$before after=$after")
            }
            _peers.value = ps
            list.deviceList.forEach { describe(it) }
            val snapshot = ps.filter(::visible).joinToString { "${it.name}[${statusName(it.status)}${if (it.groupOwner) ", group up" else ""}]" }.ifBlank { "none" }
            if (snapshot != lastSnapshot) {
                lastSnapshot = snapshot
                DiagLog.d(tag, "car peers: $snapshot")
            }
            autoMatch(ps)
        }
    }

    /**
     * Reconciles a formed Wi-Fi Direct group ([info]) against expected peer/Bluetooth identity,
     * handling temporary phone-owned invitations, role-client wait checks, and group snapshots
     * before publishing a verified [Link] and bumping [connectionGeneration].
     */
    private fun onGroup(info: WifiP2pInfo) {
        val m = manager ?: return
        val ch = channel ?: return
        if (!enabled || recovery != null) return
        val life = lifecycle
        val id = attempt
        val group = groupVersion
        val temporary = phoneGroup
        if (temporary == null && _link.value == null && groupProbe == null) {
            // Group formation and its usable metadata arrive independently. Give
            // this group one bounded window, never extended by repeated broadcasts.
            val observedAt = android.os.SystemClock.elapsedRealtime()
            val startedAt = if (connecting != null) attemptAt else observedAt
            groupProbe = scope.launch(Dispatchers.Main) {
                while (isActive && current(ch, life) && groupVersion == group && attempt == id && recovery == null && _link.value == null) {
                    delay(500)
                    if (android.os.SystemClock.elapsedRealtime() - observedAt >= JoinWatch.GROUP_DETAILS_MS) {
                        val waited = android.os.SystemClock.elapsedRealtime() - startedAt
                        val why = if (waitingForRoleClient) "expected car did not join the phone-owned group" else "group metadata did not arrive"
                        DiagLog.w(tag, "$why after ${JoinWatch.GROUP_DETAILS_MS}ms")
                        if (waitingForRoleClient) joiningRoleGeneration?.let {
                            planRoleRetry(joiningAddress, joiningOwnerIntent, it)
                        }
                        onJoinTimeout?.invoke((waited / 1000).toInt())
                        restart(theCar(_peers.value) ?: Peer(connecting ?: targetName, "", WifiP2pDevice.CONNECTED, false), why)
                        return@launch
                    }
                    m.requestConnectionInfo(ch) { again ->
                        if (current(ch, life) && groupVersion == group && attempt == id && recovery == null && again != null && again.groupFormed) onGroup(again)
                    }
                }
            }
        }
        val ip = info.groupOwnerAddress?.hostAddress
        if (ip == null && temporary == null) {
            DiagLog.d(tag, "group formed without an owner address yet, asking again")
            return
        }
        m.requestGroupInfo(ch) { g ->
            if (!current(ch, life) || groupVersion != group || attempt != id || recovery != null) return@requestGroupInfo
            if (g == null) return@requestGroupInfo
            val devices = if (info.isGroupOwner) g.clientList.toList() else listOfNotNull(g.owner)
            // CONNECTED peers may precede our own connect()/INVITED path. Attribute an
            // existing group through the complete peer snapshot, not just the group owner.
            val selected = pick(_peers.value)
            val expected = temporary?.peer?.address ?: joiningAddress.ifBlank {
                selected?.address ?: if (locked) prefs.carLifeWifiAddress.orEmpty() else ""
            }
            val ownTemporaryGroup = temporary != null && info.isGroupOwner && temporary.owns(g)
            val matched = devices.firstOrNull {
                (temporary == null || ownTemporaryGroup) && expected.isNotBlank() && it.deviceAddress.equals(expected, true)
            }
            if (temporary != null && matched == null) {
                if (_link.value != null) {
                    connectionGeneration++
                    _link.value = null
                    DiagLog.w(tag, "car left the temporary WiFi Direct group")
                    restart(temporary.peer, "the car left the temporary group")
                    onLeft?.invoke()
                } else if (ownTemporaryGroup && !temporary.invitationSent) {
                    inviteToPhoneGroup(m, ch, temporary, life, id)
                }
                return@requestGroupInfo
            }
            if (ip == null) return@requestGroupInfo
            // Keep the owner's IP separate from its P2P device MAC. Report membership
            // before accepting a group, including an empty phone-owned group.
            val ownerAddress = g.owner?.deviceAddress.orEmpty()
            fun loggedAddress(address: String): String = when {
                address.isBlank() -> "unknown"
                prefs.showOtherDevicesInLogs || expected.isNotBlank() && address.equals(expected, true) -> address
                else -> "omitted"
            }
            val clients = g.clientList.map { loggedAddress(it.deviceAddress.orEmpty()) }.sorted()
            val snapshot = "group snapshot attempt=$id groupVersion=$group formed=${info.groupFormed} " +
                "phoneRole=${if (info.isGroupOwner) "GO" else "GC"} ownerIp=$ip " +
                "ownerMac=${loggedAddress(ownerAddress)} iface=${g.`interface`} " +
                "expectedPeer=${expected.ifBlank { "unknown" }} peerMatched=${matched != null} " +
                "peerPosition=${if (matched == null) "absent" else if (info.isGroupOwner) "client" else "owner"} " +
                "clientCount=${g.clientList.size} clients=$clients"
            if (snapshot != lastGroupSnapshot) {
                lastGroupSnapshot = snapshot
                DiagLog.i(tag, snapshot)
            }
            // A locally created group is not a car connection until the expected
            // client joins. Keep the bounded probe running for this experiment.
            waitingForRoleClient = info.isGroupOwner && joiningRoleGeneration != null &&
                joiningAddress.isNotBlank() && matched == null
            if (waitingForRoleClient) return@requestGroupInfo
            if (locked && matched == null) {
                // Android can replace a group without a disconnected broadcast.
                // The old interface must immediately stop being a trusted transport.
                cancelGroupProbe()
                if (_link.value != null) {
                    connectionGeneration++
                    connectedPeerAddress = ""
                    connectedBluetoothAddress = ""
                    groupOwnerAddress = ""
                    _link.value = null
                    onLeft?.invoke()
                }
                return@requestGroupInfo
            }
            val previous = _link.value
            val transportChanged = previous == null || previous.groupOwnerIp != ip ||
                previous.iface != g.`interface` || previous.weAreOwner != info.isGroupOwner ||
                (connectedPeerAddress.isNotBlank() &&
                    !connectedPeerAddress.equals(matched?.deviceAddress, true)) ||
                (groupOwnerAddress.isNotBlank() && ownerAddress.isNotBlank() &&
                    !groupOwnerAddress.equals(ownerAddress, true))
            if (transportChanged) {
                connectionGeneration++
                connectedBluetoothAddress = ""
            }
            groupOwnerAddress = ownerAddress
            val previousPeer = connectedPeerAddress
            val previousBluetooth = connectedBluetoothAddress
            connectedPeerAddress = matched?.deviceAddress.orEmpty()
            if (previousPeer != connectedPeerAddress) connectedBluetoothAddress = ""
            if (matched != null) {
                val caller = joiningBluetoothAddress.takeIf { joiningAddress.isNotBlank() }.orEmpty().ifBlank { bluetoothFor(matched.deviceAddress) }
                if (caller.isNotBlank()) connectedBluetoothAddress = caller
            } else connectedBluetoothAddress = ""
            val name = if (matched != null) g.networkName ?: connecting ?: "" else ""
            val l = Link(ip, g.`interface`, info.isGroupOwner, name, if (matched != null) g.frequency else 0)
            cancelOwnerDiscovery()
            connecting = null
            watchdog?.cancel()
            watchdog = null
            cancelGroupProbe()
            failures = 0
            joiningRoleGeneration = null
            resetRoleRetry(clearSaved = true)
            phoneGroupTriedFor = ""
            _link.value = l
            if (transportChanged) {
                val details = if (matched != null || prefs.showOtherDevicesInLogs) " network=${g.networkName} ${g.frequency} MHz" else ""
                DiagLog.i(tag, "joined group owner=$ip iface=${l.iface} weAreOwner=${l.weAreOwner}$details")
                onJoined?.invoke(l)
            }
            if (previousPeer != connectedPeerAddress || previousBluetooth != connectedBluetoothAddress) {
                onVehicleIdentified?.invoke()
            }
        }
    }

    private fun theCar(ps: List<Peer>, want: String = targetName): Peer? {
        if (locked) return pick(ps, want)
        if (awaitingAnnouncement) return null
        val hit = CarMatch.pick(ps, want, prefs.carBtAddress) ?: return null
        val (p, why) = hit
        if (why != CarMatch.Why.NAME && notedMatch != p.address) {
            notedMatch = p.address
            DiagLog.i(tag, when (why) {
                CarMatch.Why.ADDRESS -> "WiFi Direct: '${p.name}' (${p.address}) does not carry the car's name, but its address belongs to the car's bluetooth radio (${prefs.carBtAddress}), so it is the car"
                else -> "WiFi Direct: the car named itself '${want.trim()}' over bluetooth but its group (${p.address}) has no name; it is the only nameless group nearby, so it is taken as the car"
            })
        }
        return p
    }

    /** Matches discovered peers or cached DNS-SD/UPnP service announcements against the target car. */
    private fun autoMatch(ps: List<Peer>) {
        if (!enabled || recovery != null || groupProbe != null || _link.value != null || connecting != null) return
        val want = targetName.trim()
        val target = theCar(ps, want)
        val service = pendingServiceMatch?.takeIf { SystemClock.elapsedRealtime() < it.expiresAt && matchesService(it.name) }
        pendingServiceMatch = service
        if (service != null) {
            val peer = ps.singleOrNull { it.address.equals(service.address, true) && it.status == WifiP2pDevice.AVAILABLE }
            if (peer != null && (peer.groupOwner || (!waitingForOwnerPeers && target?.groupOwner != true))) {
                connect(peer, service.name)
                return
            }
        }
        if (target == null) {
            val nearby = if (prefs.showOtherDevicesInLogs) "; nearby: " + ps.joinToString { "'${it.name}'" }.ifBlank { "nothing" } else ""
            val sig = "$want|$nearby"
            if (sig != lastNoMatch) {
                lastNoMatch = sig
                DiagLog.i(tag, if (want.isEmpty()) "WiFi Direct: FT does not know the car's name yet (the car sends it over bluetooth) and is waiting for its Bluetooth exchange$nearby"
                    else "WiFi Direct: the car '$want' is not among the nearby devices yet$nearby")
            }
            return
        }
        when (target.status) {
            WifiP2pDevice.INVITED -> {
                // Discovery can still report INVITED after cleanup has finished.
                val saved = validSavedRoleRetry()
                if (saved != null) {
                    if (roleRetryAddress.isBlank()) restoreSavedRoleRetry(saved)
                } else if (roleRetryAddress.isNotBlank()) {
                    resetRoleRetry(clearSaved = true)
                }
                val retryRole = prefs.carP2pAutoRole && roleRetryAddress.equals(target.address, true)
                val retryPhoneGroupMode = prefs.carP2pPhoneGroup && failures > 0
                if (armed && (retryRole || retryPhoneGroupMode)) {
                    connect(target)
                    return
                }
                cancelOwnerDiscovery()
                attempt++
                connecting = target.name
                joiningAddress = target.address
                joiningRoleGeneration = null
                joiningBluetoothAddress = bluetoothFor(target.address)
                attemptAt = android.os.SystemClock.elapsedRealtime()
                val timeoutMs = prefs.carJoinTimeoutSeconds * 1_000L
                DiagLog.i(tag, "invitation pending for ${target.name}, allowing ${timeoutMs / 1000}s (INVITED does not identify who initiated it)")
                watch(target, timeoutMs)
            }
            WifiP2pDevice.CONNECTED -> checkExisting()
            else -> if (armed) connect(target)
        }
    }

    /** True if [name] is currently joined, being joined, or visible in the latest peer list. */
    fun inSight(name: String): Boolean =
        _link.value != null || connecting != null || theCar(_peers.value, name) != null

    /**
     * Records the P2P group [name] announced over Bluetooth and starts joining it—preferring
     * [directNetwork] credentials if provided and not yet tried, otherwise matching peers.
     */
    fun connectByName(name: String, directNetwork: CarWirelessSetup.P2pNetworkInfo? = null) {
        val fresh = announcedName != name || awaitingRetryAnnouncement
        announcedName = name
        awaitingRetryAnnouncement = false
        prefs.carP2pName = name
        armed = true
        val now = SystemClock.elapsedRealtime()
        if (fresh) namedAt = now
        else DiagLog.d(tag, "Repeated car name, keeping discovery timer | elapsedMs=${now - namedAt}")
        if (_link.value != null) {
            checkExisting()
            return
        }
        if (directNetwork != null && !directNetwork.ssid.equals(triedDirectSsid, true) &&
            connectDirect(name, directNetwork)) {
            return
        }
        if (bluetoothAddress.isNotBlank() && !prefs.carP2pPhoneGroup) {
            if (fresh && enabled && channel != null && recovery == null && groupProbe == null && connecting == null) {
                val cached = theCar(_peers.value, name)
                DiagLog.i(tag, "Bluetooth target | cachedAgeMs=${cached?.let { now - snapshotAt }} peerOwner=${cached?.groupOwner}")
                cancelOwnerDiscovery()
                if (cached == null || (cached.status == WifiP2pDevice.AVAILABLE && !cached.groupOwner)) {
                    waitForOwner(initial = true)
                }
            }
            autoMatch(_peers.value)
            return
        }
        val p = theCar(_peers.value, name) ?: return
        connect(p)
    }

    private fun connectDirect(name: String, net: CarWirelessSetup.P2pNetworkInfo): Boolean {
        if (locked && !bluetoothAddress.equals(prefs.carLifeVehicleAddress, true)) return false
        if (prefs.carP2pPhoneGroup || awaitingAnnouncement || awaitingRetryAnnouncement) return false
        val m = manager ?: return false
        val ch = channel ?: return false
        if (!enabled || recovery != null || groupProbe != null || _link.value != null || connecting != null) return false
        triedDirectSsid = net.ssid
        val cfg = runCatching {
            WifiP2pConfig.Builder()
                .setNetworkName(net.ssid)
                .setPassphrase(net.passphrase)
                .apply {
                    if (net.freqMhz != null && Build.VERSION.SDK_INT >= 33) setGroupOperatingFrequency(net.freqMhz)
                }
                .build()
        }.onFailure {
            DiagLog.d(tag, "direct P2P config failed (${it.javaClass.simpleName}); falling back to peer discovery")
        }.getOrNull() ?: return false
        cancelOwnerDiscovery()
        val life = lifecycle
        val id = ++attempt
        connecting = name
        joiningAddress = ""
        joiningBluetoothAddress = bluetoothAddress
        connectedPeerAddress = ""
        joiningOwnerIntent = 0
        joiningRoleGeneration = null
        val timeoutMs = prefs.carJoinTimeoutSeconds * 1_000L
        attemptAt = SystemClock.elapsedRealtime()
        DiagLog.i(tag, "connecting directly to $name by SSID (freq=${net.freqMhz ?: "auto"})")
        val fallbackPeer = Peer(name, "", WifiP2pDevice.AVAILABLE, true)
        watch(fallbackPeer, timeoutMs, 0)
        m.connect(ch, cfg, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                if (!current(ch, life) || attempt != id || connecting != name) return
                DiagLog.d(tag, "direct join attempt=$id accepted by Android; waiting for group formation")
            }

            override fun onFailure(reason: Int) {
                if (!current(ch, life) || attempt != id || connecting != name) return
                DiagLog.w(tag, "direct connect to $name failed reason=$reason (${failureName(reason)}); falling back to peer discovery")
                watchdog?.cancel()
                watchdog = null
                connecting = null
                joiningAddress = ""
                joiningBluetoothAddress = ""
                refreshPeers()
                discover()
            }
        })
        return true
    }

    /**
     * Triggers a manual retry: keeps an already-joined Wi-Fi Direct group if possible, or tears
     * down and restarts discovery/negotiation with role alternation when configured.
     */
    fun retry() {
        armed = true
        search()
        if (_link.value != null) {
            if (preparation?.isActive == true) return
            DiagLog.i(tag, "manual retry: keeping the connected WiFi Direct group")
            preparation = scope.launch(Dispatchers.Main) { onRetryReady?.invoke(true) }
            return
        }
        if (recovery != null) {
            DiagLog.i(tag, "manual retry: WiFi Direct cleanup is already in progress")
            return
        }
        // An interrupted join can try the other role. During discovery, retain
        // the role already planned for this peer until it comes back.
        joiningRoleGeneration?.let { planRoleRetry(joiningAddress, joiningOwnerIntent, it, "manual retry") }
        // A new Bluetooth exchange alone cannot replace an active invitation.
        // Invalidate old callbacks, cancel the join, then use fresh peers only.
        groupVersion++
        val p = theCar(_peers.value) ?: Peer(connecting ?: targetName, "", WifiP2pDevice.AVAILABLE, false)
        restart(p, "manual retry requested")
    }

    /** Initiates a Wi-Fi Direct join to [p] using peer-address config (or temporary phone group). */
    fun connect(p: Peer) = connect(p, serviceName = null)

    private fun connect(p: Peer, serviceName: String?) {
        if (locked && (if (serviceName != null) trustedAnnouncement.isBlank() else pick(listOf(p)) == null)) return
        if (awaitingAnnouncement || awaitingRetryAnnouncement) return
        val m = manager ?: return
        val ch = channel ?: return
        if (!enabled || recovery != null || groupProbe != null || _link.value != null || connecting != null) return
        if (waitingForOwnerPeers && !p.groupOwner && p.status == WifiP2pDevice.AVAILABLE) {
            if (serviceName != null) pendingServiceMatch = ServiceMatch(p.address, serviceName, SystemClock.elapsedRealtime() + 15_000)
            return
        }
        cancelOwnerDiscovery()
        val life = lifecycle
        val id = ++attempt
        connecting = p.name
        joiningAddress = p.address
        joiningBluetoothAddress = if (serviceName != null && trustedAnnouncement.isNotBlank()) bluetoothAddress else bluetoothFor(p.address)
        connectedPeerAddress = ""
        val timeoutMs = prefs.carJoinTimeoutSeconds * 1_000L
        attemptAt = SystemClock.elapsedRealtime()
        val readyForPhoneGroup = p.status == WifiP2pDevice.AVAILABLE || (p.status == WifiP2pDevice.INVITED && failures > 0)
        if (prefs.carP2pPhoneGroup && readyForPhoneGroup && p.address.isNotBlank() &&
            !phoneGroupTriedFor.equals(p.address, true)) {
            createPhoneGroup(m, ch, p, life, id, maxOf(timeoutMs, JoinWatch.GIVE_UP_MS))
            return
        }
        if (validSavedRoleRetry() == null && roleRetryAddress.isNotBlank()) resetRoleRetry(clearSaved = true)
        else if (roleRetryAddress.isBlank()) restoreSavedRoleRetry()
        if (!prefs.carP2pAutoRole || !roleRetryAddress.equals(p.address, true)) {
            resetRoleRetry(clearSaved = true)
            if (prefs.carP2pAutoRole && p.groupOwner) retryOwnerIntent = 0
        }
        val ownerIntent = retryOwnerIntent
        joiningOwnerIntent = ownerIntent
        joiningRoleGeneration = if (prefs.carP2pAutoRole) bluetoothGeneration else null
        val roleHint = if (ownerIntent == 0) "car preferred as owner" else "phone preferred as owner"
        DiagLog.i(tag, "connecting to ${p.name} (${p.address}), join timeout ${timeoutMs / 1000}s ownerIntent=$ownerIntent ($roleHint) autoRole=${prefs.carP2pAutoRole}")
        val cfg = peerConfig(p, ownerIntent, id)
        // Android can omit the action callback altogether. Bound the whole
        // request, including that wait, without extending it on a late success.
        watch(p, timeoutMs, ownerIntent)
        m.connect(ch, cfg, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                if (!current(ch, life) || attempt != id || connecting != p.name) return
                DiagLog.d(tag, "join attempt=$id accepted by Android; waiting for group formation")
            }

            override fun onFailure(reason: Int) {
                if (!current(ch, life) || attempt != id || connecting != p.name) return
                DiagLog.w(tag, "connect to ${p.name} failed reason=$reason (${failureName(reason)}) attempt=$id")
                restart(p, if (reason == WifiP2pManager.BUSY) "WiFi Direct was busy" else "the request failed ($reason)")
            }
        })
    }

    // Creates a non-persistent GO group on the phone and then invites the car peer into it.
    private fun createPhoneGroup(
        m: WifiP2pManager, ch: WifiP2pManager.Channel, p: Peer, life: Long, id: Long, timeoutMs: Long
    ) {
        val suffix = UUID.randomUUID().toString().replace("-", "").take(20)
        val trial = PhoneGroup(p, "DIRECT-FT-$suffix")
        phoneGroupTriedFor = p.address
        phoneGroup = trial
        joiningRoleGeneration = null
        DiagLog.i(tag, "phone group attempt=$id creating ${trial.name} for ${p.name} (${p.address}); timeout=${timeoutMs}ms")
        watchdog = scope.launch(Dispatchers.Main) {
            while (isActive && current(ch, life) && attempt == id && _link.value == null) {
                delay(500)
                if (SystemClock.elapsedRealtime() - attemptAt >= timeoutMs) {
                    val why = if (trial.invitationSent) "the car did not join the temporary group" else "the temporary group did not form"
                    onJoinTimeout?.invoke((timeoutMs / 1000).toInt())
                    restart(p, why)
                    return@launch
                }
                checkExisting()
            }
        }
        runCatching {
            val config = WifiP2pConfig.Builder()
                .setNetworkName(trial.name)
                .setPassphrase(UUID.randomUUID().toString())
                .enablePersistentMode(false)
                .build()
            m.createGroup(ch, config, phoneGroupAction(ch, life, id, trial, "create the temporary group"))
        }.onFailure { restart(p, "could not request a temporary group (${it.javaClass.simpleName})") }
    }

    private fun inviteToPhoneGroup(m: WifiP2pManager, ch: WifiP2pManager.Channel, trial: PhoneGroup, life: Long, id: Long) {
        trial.invitationSent = true
        DiagLog.i(tag, "phone group attempt=$id inviting ${trial.peer.name} (${trial.peer.address}) to ${trial.name}")
        runCatching {
            m.connect(ch, peerConfig(trial.peer, 15, id), phoneGroupAction(ch, life, id, trial, "invite the car"))
        }.onFailure { restart(trial.peer, "could not invite the car to the temporary group (${it.javaClass.simpleName})") }
    }

    private fun phoneGroupAction(ch: WifiP2pManager.Channel, life: Long, id: Long, trial: PhoneGroup, action: String) =
        object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                if (current(ch, life) && attempt == id && phoneGroup === trial && _link.value == null) {
                    DiagLog.d(tag, "phone group attempt=$id Android accepted the request to $action")
                    checkExisting()
                }
            }

            override fun onFailure(reason: Int) {
                if (current(ch, life) && attempt == id && phoneGroup === trial && _link.value == null) {
                    restart(trial.peer, "could not $action (${failureName(reason)})")
                }
            }
        }

    private fun peerConfig(p: Peer, ownerIntent: Int, id: Long): WifiP2pConfig {
        val fresh = runCatching {
            WifiP2pConfig.Builder()
                .setDeviceAddress(android.net.MacAddress.fromString(p.address))
                .enablePersistentMode(false)
                .build()
        }.onFailure {
            DiagLog.w(tag, "temporary P2P config builder failed (${it.javaClass.simpleName}); using legacy config")
        }.getOrNull()
        val cfg = (fresh ?: WifiP2pConfig()).apply {
            deviceAddress = p.address
            val pin = prefs.carWpsPin.trim()
            if (pin.isNotEmpty()) {
                wps.setup = WpsInfo.KEYPAD
                wps.pin = pin
            } else {
                wps.setup = WpsInfo.PBC
            }
            groupOwnerIntent = ownerIntent
        }
        val networkId = if (Build.VERSION.SDK_INT >= 30) cfg.networkId.toString() else "unavailable"
        DiagLog.d(tag, "join attempt=$id peerStatus=${statusName(p.status)} peerOwner=${p.groupOwner} " +
            "wps=${if (cfg.wps.setup == WpsInfo.PBC) "push-button" else "keypad"} ownerIntent=${cfg.groupOwnerIntent} " +
            "configSource=${if (fresh != null) "builder" else "legacy"} networkId=$networkId " +
            "persistentSave=${if (fresh != null) "false" else "default"}")
        return cfg
    }

    private fun watch(p: Peer, timeoutMs: Long, ownerIntent: Int = 0) {
        watchdog?.cancel()
        val id = attempt
        val roleGeneration = bluetoothGeneration
        watchdog = scope.launch(Dispatchers.Main) {
            val probeIntervalMs = prefs.carJoinPollSeconds * 1_000L
            var nextProbeMs = probeIntervalMs
            while (isActive && attempt == id && _link.value == null && connecting == p.name) {
                val waited = android.os.SystemClock.elapsedRealtime() - attemptAt
                val status = _peers.value.firstOrNull { it.address.equals(p.address, true) }?.status
                // AVAILABLE may still be the discovery snapshot from before connect().
                // Peer status alone does not establish that the car rejected this join.
                val interfaceUp = NetUtil.p2pGroupUp()
                // INVITED can persist throughout negotiation. Poll for a missed group
                // broadcast, but give the car the join timeout selected in its profile.
                if (waited >= nextProbeMs && waited < timeoutMs && groupProbe == null) {
                    nextProbeMs = waited + probeIntervalMs
                    try {
                        refreshPeers()
                    } catch (e: SecurityException) {
                        DiagLog.w(tag, "Unable to check Wi-Fi Direct invitation: ${e.javaClass.simpleName}")
                    }
                    checkExisting()
                }
                val decision = if (groupProbe != null) JoinWatch.Next.WAIT
                    else JoinWatch.next(waited, status == WifiP2pDevice.CONNECTED, interfaceUp, timeoutMs)
                when (decision) {
                    JoinWatch.Next.RETRY -> {
                        DiagLog.w(tag, "join attempt=$id timed out after ${waited}ms peerStatus=${status?.let(::statusName) ?: "not in latest list"} " +
                            "groupInterfaceUp=${NetUtil.p2pGroupUp()}")
                        planRoleRetry(p.address, ownerIntent, roleGeneration)
                        onJoinTimeout?.invoke((waited / 1000).toInt())
                        restart(p, "no answer after ${waited / 1000}s")
                        return@launch
                    }
                    JoinWatch.Next.WAIT -> Unit
                }
                delay(500)
            }
        }
    }

    /**
     * Tears down any half-formed P2P group/connection, optionally renews the P2P channel after
     * repeated failures, waits for the car's fresh Bluetooth Wi-Fi announcement, and restarts discovery.
     */
    private fun restart(p: Peer, why: String) {
        val m = manager ?: return
        val ch = channel ?: return
        val life = lifecycle
        val id = ++attempt
        val temporary = phoneGroup
        cancelOwnerDiscovery()
        busyProbe?.cancel()
        busyProbe = null
        watchdog?.cancel()
        watchdog = null
        bluetoothCloseCheck?.cancel()
        bluetoothCloseCheck = null
        recovery?.cancel()
        preparation?.cancel()
        preparation = null
        cancelGroupProbe()
        connecting = null
        joiningAddress = ""
        joiningRoleGeneration = null
        connectedPeerAddress = ""
        connectedBluetoothAddress = ""
        peersVersion++
        _peers.value = emptyList()
        failures++
        DiagLog.w(tag, "joining ${p.name}: $why; recovering before retry ${failures + 1}")
        onRetry?.invoke(p.name, failures + 1)
        recovery = scope.launch(Dispatchers.Main) {
            val recoveryJob = coroutineContext[Job]
            try {
            // A rejected connect (including BUSY) can also leave negotiation active.
            // Do not overlap discovery/new joins with an unfinished teardown.
            while (isActive && current(ch, life) && enabled && attempt == id) {
                val cleared = if (temporary == null) clearGroup(m, ch) else clearPhoneGroup(m, ch, temporary)
                if (cleared) break
                DiagLog.w(tag, "WiFi Direct cleanup not confirmed; waiting before trying cleanup again")
                delay(JoinWatch.DISCOVER_EVERY_MS)
            }
            if (!current(ch, life) || !enabled || attempt != id) return@launch
            phoneGroup = null
            if (JoinWatch.renewChannel(failures)) renewChannel()
            // Ask the head unit to prepare again even when its peer stayed visible.
            // Keep recovery active during the exchange and backoff: Bluetooth replies
            // must not start a join against the peer snapshot from before teardown.
            namedAt = SystemClock.elapsedRealtime()
            awaitingRetryAnnouncement = onRetryReady != null
            var waitedMs = 0L
            do {
                val ready = onRetryReady?.invoke(false) ?: true
                if (lifecycle != life || receiver == null || !enabled || attempt != id) return@launch
                val stepMs = JoinWatch.retryDelayMs(failures)
                delay(stepMs)
                waitedMs += stepMs
                if (lifecycle != life || receiver == null || !enabled || attempt != id) return@launch
                if (ready || !awaitingRetryAnnouncement) break
                if (waitedMs >= MAX_RECOVERY_WAIT_MS) {
                    DiagLog.w(tag, "no current Bluetooth target info after ${MAX_RECOVERY_WAIT_MS / 1000}s; resuming WiFi Direct discovery")
                    break
                }
                DiagLog.i(tag, "no current Bluetooth target info; repeating wireless preparation before a new join")
            } while (isActive)
            awaitingRetryAnnouncement = false
            if (lifecycle != life || receiver == null || !enabled || attempt != id) return@launch
            peersVersion++
            _peers.value = emptyList()
            recovery = null
            if (bluetoothAddress.isNotBlank() && canNarrow()) startDiscoveryLoop(retry = true)
            if (prefs.carP2pAutoRole) waitForOwner(initial = false)
            DiagLog.i(tag, "recovery complete; waiting for the car in a fresh WiFi Direct peer list")
            refreshPeers()
            discover()
            } finally {
                if (recovery === recoveryJob) recovery = null
            }
        }
    }

    private fun waitForOwner(initial: Boolean) {
        val life = lifecycle
        val id = attempt
        DiagLog.i(tag, "Waiting up to 3000ms for the car group | initial=$initial")
        ownerDiscovery = scope.launch(Dispatchers.Main) {
            if (initial) {
                repeat(5) {
                    delay(500)
                    refreshPeers()
                }
                delay(500)
            } else delay(3_000)
            DiagLog.i(tag, "Car group window expired, requesting current peers")
            ownerDiscovery = null
            awaitingFreshPeers = true
            freshPeersTimeout = scope.launch(Dispatchers.Main) peerWait@{
                delay(3_000)
                freshPeersTimeout = null
                awaitingFreshPeers = false
                if (lifecycle != life || receiver == null || !enabled || attempt != id) return@peerWait
                DiagLog.w(tag, "WiFi Direct peer query timed out after the car group window; restarting discovery")
                discover()
                refreshPeers()
            }
            refreshPeers()
        }
    }

    private suspend fun clearPhoneGroup(m: WifiP2pManager, ch: WifiP2pManager.Channel, trial: PhoneGroup): Boolean {
        return try {
            withTimeoutOrNull(5_000) {
                val group = groupInfo(m, ch)
                if (group != null && !trial.owns(group)) return@withTimeoutOrNull false
                val result = if (group == null) {
                    awaitAction("cancel temporary group setup") { m.cancelConnect(ch, it) }
                } else {
                    awaitAction("remove temporary group ${trial.name}") { m.removeGroup(ch, it) }
                }
                if (groupInfo(m, ch) != null) return@withTimeoutOrNull false
                result == -1 || idleNetwork(m, ch)
            } == true
        } catch (e: SecurityException) {
            DiagLog.w(tag, "temporary group cleanup permission denied: ${e.javaClass.simpleName}")
            false
        } catch (e: IllegalArgumentException) {
            DiagLog.w(tag, "temporary group cleanup unavailable: ${e.javaClass.simpleName}")
            false
        }
    }

    private suspend fun groupInfo(m: WifiP2pManager, ch: WifiP2pManager.Channel): WifiP2pGroup? {
        val result = CompletableDeferred<WifiP2pGroup?>()
        try {
            m.requestGroupInfo(ch) { result.complete(it) }
            return result.await()
        } finally {
            result.cancel()
        }
    }

    private suspend fun clearGroup(m: WifiP2pManager, ch: WifiP2pManager.Channel): Boolean {
        val cancelled = awaitAction("cancelConnect") { m.cancelConnect(ch, it) }
        val removed = if (cancelled == -1 || cancelled == WifiP2pManager.ERROR) {
            awaitAction("removeGroup") { m.removeGroup(ch, it) }
        } else null
        try {
            return withTimeoutOrNull(5_000) {
                while (true) {
                    val gone = CompletableDeferred<Boolean>()
                    try {
                        m.requestGroupInfo(ch) { group -> gone.complete(group == null) }
                        if (gone.await()) {
                            if (cancelled == -1 && removed == -1) break
                            if (!idleNetwork(m, ch)) return@withTimeoutOrNull false
                            DiagLog.d(tag, "WiFi Direct cleanup confirmed by idle network after an uncertain action result")
                            break
                        }
                    } finally {
                        gone.cancel()
                    }
                    delay(250)
                }
                DiagLog.d(tag, "WiFi Direct cleanup confirmed: no group")
                true
            } ?: false
        } catch (e: SecurityException) {
            DiagLog.w(tag, "group query permission denied: ${e.javaClass.simpleName}")
            return false
        } catch (e: IllegalArgumentException) {
            DiagLog.w(tag, "group query unavailable: ${e.javaClass.simpleName}")
            return false
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun idleNetwork(m: WifiP2pManager, ch: WifiP2pManager.Channel): Boolean {
        val idle = CompletableDeferred<Boolean>()
        try {
            m.requestNetworkInfo(ch) { network: android.net.NetworkInfo? ->
                idle.complete(network?.detailedState in setOf(
                    android.net.NetworkInfo.DetailedState.IDLE,
                    android.net.NetworkInfo.DetailedState.DISCONNECTED,
                    android.net.NetworkInfo.DetailedState.FAILED
                ))
            }
            return withTimeoutOrNull(2_000) { idle.await() } == true && !NetUtil.p2pGroupUp()
        } finally {
            idle.cancel()
        }
    }

    private suspend fun awaitAction(name: String, action: (WifiP2pManager.ActionListener) -> Unit): Int? {
        val result = CompletableDeferred<Int>()
        try {
            action(object : WifiP2pManager.ActionListener {
                override fun onSuccess() { result.complete(-1) }
                override fun onFailure(reason: Int) { result.complete(reason) }
            })
            val reason = withTimeoutOrNull(2_000) { result.await() }
            DiagLog.d(tag, "$name: " + when (reason) {
                null -> "callback timed out"
                -1 -> "completed"
                else -> "failed reason=$reason (${failureName(reason)})"
            })
            return reason
        } catch (e: SecurityException) {
            DiagLog.w(tag, "$name permission denied: ${e.javaClass.simpleName}")
            return null
        } catch (e: IllegalArgumentException) {
            DiagLog.w(tag, "$name unavailable: ${e.javaClass.simpleName}")
            return null
        } finally {
            result.cancel()
        }
    }

    private fun renewChannel() {
        val old = channel
        channel = openChannel()
        runCatching { old?.close() }
        DiagLog.i(tag, "WiFi Direct channel renewed after $failures failed joins")
    }

    /**
     * Stops P2P discovery, unregisters receivers/diagnostics, resets state, and closes the
     * [WifiP2pManager.Channel]—cancelling any pending join or tearing down a temporary phone group.
     */
    fun stop() {
        val pendingJoin = _link.value == null && (connecting != null || recovery != null)
        val temporary = phoneGroup
        phoneGroup = null
        phoneGroupTriedFor = ""
        lifecycle++
        loop?.cancel()
        loop = null
        cancelAttempt()
        reopen?.cancel()
        reopen = null
        stopDiagnostics?.invoke()
        stopDiagnostics = null
        failures = 0
        armed = false
        receiver?.let { runCatching { context.unregisterReceiver(it) } }
        receiver = null
        val m = manager
        val ch = channel
        channel = null
        // Closing the app's channel does not cancel Android's negotiation. Send
        // cancellation before closing it so the next service can discover peers.
        // An established group can be reused on the next start and is kept.
        if (m != null && ch != null && pendingJoin && temporary == null) {
            DiagLog.d(tag, "Cancelling pending Wi-Fi Direct join because the finder is stopping")
            runCatching { m.cancelConnect(ch, null) }
        }
        if (m != null && ch != null) runCatching { m.stopPeerDiscovery(ch, null) }
        if (m != null && ch != null && servicesChannel === ch) runCatching { m.clearServiceRequests(ch, null) }
        servicesChannel = null
        servicesSeen.clear()
        peerDetails.clear()
        peersVersion++
        _peers.value = emptyList()
        _link.value = null
        searching = false
        namedAt = 0L
        announcedName = ""
        bluetoothAddress = ""
        joiningBluetoothAddress = ""
        lastSnapshot = ""
        lastNoMatch = ""
        notedMatch = ""
        narrowNoted = false
        if (m != null && ch != null && temporary != null) closePhoneGroup(m, ch, temporary, pendingJoin)
        else runCatching { ch?.close() }
    }

    private fun closePhoneGroup(m: WifiP2pManager, ch: WifiP2pManager.Channel, trial: PhoneGroup, pendingJoin: Boolean) {
        val handler = Handler(Looper.getMainLooper())
        var closed = false
        val close = Runnable {
            if (!closed) {
                closed = true
                runCatching { ch.close() }
            }
        }
        handler.postDelayed(close, 2_000)
        if (pendingJoin) runCatching { m.cancelConnect(ch, null) }
        runCatching {
            m.requestGroupInfo(ch) { g ->
                if (closed) return@requestGroupInfo
                if (g != null && trial.owns(g)) runCatching { m.removeGroup(ch, null) }
                handler.removeCallbacks(close)
                close.run()
            }
        }.onFailure {
            handler.removeCallbacks(close)
            close.run()
        }
    }

    private fun statusName(s: Int) = when (s) {
        WifiP2pDevice.CONNECTED -> "connected"
        WifiP2pDevice.INVITED -> "invited"
        WifiP2pDevice.FAILED -> "failed"
        WifiP2pDevice.AVAILABLE -> "available"
        else -> "unavailable"
    }

    companion object {
        private const val ROLE_RETRY_TTL_MS = 120_000L

        private data class PendingRoleRetry(
            val peerAddress: String,
            val bluetoothAddress: String,
            val ownerIntent: Int,
            val expiresAt: Long
        )

        private val roleRetryByPrefs =
            java.util.Collections.synchronizedMap(java.util.WeakHashMap<Prefs, PendingRoleRetry>())
    }
}
