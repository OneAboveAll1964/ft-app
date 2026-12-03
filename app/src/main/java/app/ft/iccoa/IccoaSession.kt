package app.ft.iccoa

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.MacAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import app.ft.R
import app.ft.core.DiagLog
import app.ft.core.Lang
import app.ft.core.Prefs
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.security.MessageDigest
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * One independently owned ICCOA connection: GATT bootstrap, AP join, PIN SignIn and UCAR lanes.
 * Current AP credentials and agreement keys are never persisted. If owner chooses
 * automatic remembered-car reconnect, only the verified OEM car public key is kept
 * encrypted under a non-exportable AndroidKeyStore key; never logged.
 * Status/PIN/closed/ready callbacks run on main; messages run on network workers.
 * [onReady] must synchronously open media listeners before returning (before AuthConfirm).
 */
@SuppressLint("MissingPermission")
class IccoaSession(
    private val context: Context,
    private val onStatus: (String) -> Unit,
    private val onPinRequired: () -> Unit,
    private val onReady: (Network, String) -> Unit,
    private val onMessage: (Int, Int, ByteArray) -> Unit,
    private val onClosed: (String, IccoaCloseReason) -> Unit,
    private val onControlReady: () -> Unit = {},
    private val trustedCarName: String = "",
    private val tryRememberedPin: Boolean = false,
    private val forceCurrentPin: Boolean = false,
    private val vehicleProfileId: String = Prefs(context).profileId
) {
    private val localizedContext get() = Lang.wrap(context)
    private val main = Handler(Looper.getMainLooper())
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val trustedPin by lazy { IccoaTrustedPin(context, vehicleProfileId) }
    private val trustedCarKey by lazy { IccoaTrustedCarKey(context, vehicleProfileId) }
    @Volatile private var current: Attempt? = null
    /** Active session key for encrypting/decrypting ICCOA control and UIBC payloads, if authenticated. */
    val cipher: IccoaControl.Cipher? get() = current?.cipher

    /** Isolated state, threads, and Android resources for a single connection attempt. */
    private class Attempt(val profile: IccoaClientProfile) {
        val clientId get() = profile.id
        val resources = mutableListOf<Closeable>()
        val workers = Executors.newCachedThreadPool { Thread(it, "ICCOA-session") }
        // Single-threaded bounded writers preserve frame ordering and prevent unbounded buffering.
        val controlSender = sender("ICCOA-control-send", 32)
        val audioSender = sender("ICCOA-audio-send", 8)
        val sequence = AtomicInteger(1000)
        val serverInfo = ByteArrayOutputStream()
        @Volatile var closed = false
        @Volatile var cipher: IccoaControl.Cipher? = null
        @Volatile var control: Socket? = null
        @Volatile var audio: Socket? = null
        @Volatile var controlWritingAt = 0L
        @Volatile var audioWritingAt = 0L
        var firstHeartbeatWritten = false // Accessed only by the control sender.
        var gatt: BluetoothGatt? = null
        var networkCallback: ConnectivityManager.NetworkCallback? = null
        var network: Network? = null
        val networkGate = IccoaNetworkCallbackGate<Network>()
        var servicesRequested = false
        var servicesHandled = false
        var pinReady = false
        var pin: String? = null
        var pinAttempt = 0
        var quickMode = false
        var pinnedCarIdentity: ByteArray? = null
        var pendingTrustedCarIdentity: ByteArray? = null
        val trustedCommitGate = IccoaTrustedCommitGate()
        var wifiRequested = false
        var authStarted = false
        var authenticatedNetwork: Network? = null // Main looper only; never reuse committed lanes.
        var hasWifiAddress = false
        var gatewayRetryScheduled = false

        companion object {
            private fun sender(name: String, capacity: Int) = ThreadPoolExecutor(
                1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(capacity),
                { task -> Thread(task, name) }, ThreadPoolExecutor.AbortPolicy()
            )
        }
    }

    /** Begins a new GATT -> Wi-Fi AP -> TCP auth connection attempt to the BLE peer at [address]. */
    @Synchronized fun start(address: String) {
        stop()
        val attempt = Attempt(IccoaClientProfile.load(context))
        current = attempt
        post(attempt) {
            wifiReadinessIssue()?.let {
                terminate(attempt, it, IccoaCloseReason.FAILED)
                return@post
            }
            try {
                status(attempt, localizedContext.getString(R.string.iccoa_msg_connecting_bluetooth))
                val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
                require(adapter?.isEnabled == true) { "Bluetooth disabled" }
                synchronized(attempt) {
                    if (!active(attempt)) return@post
                    attempt.gatt = adapter.getRemoteDevice(address).connectGatt(
                        context, false, bluetoothCallback(attempt), BluetoothDevice.TRANSPORT_LE
                    ) ?: error("GATT unavailable")
                }
                later(attempt, 20_000) {
                    // pinReady becomes false again while a submitted PIN is in flight.
                    // The initial Bluetooth watchdog must stop once bootstrap is ready.
                    if (!attempt.servicesHandled && !attempt.wifiRequested) fail(attempt, localizedContext.getString(R.string.iccoa_msg_bluetooth_timeout), closeReason = IccoaCloseReason.TRANSPORT_FAILURE)
                }
            } catch (e: Exception) { fail(attempt, localizedContext.getString(R.string.iccoa_msg_bluetooth_connect_failed, e.javaClass.simpleName), closeReason = IccoaCloseReason.TRANSPORT_FAILURE) }
        }
    }

    /** OEM Quick does not send a previous PIN over GATT. */
    private fun submitQuick(attempt: Attempt, pinned: ByteArray) = post(attempt) {
        if (!attempt.pinReady || attempt.wifiRequested || pinned.size != 64) return@post
        try {
            val gatt = attempt.gatt ?: error("Bluetooth unavailable")
            val characteristic = gatt.getService(SERVICE)?.getCharacteristic(CLIENT_INFO)
                ?: error("ICCOA characteristic unavailable")
            val payload = attempt.profile.clientInfoQuick(Build.MODEL, IccoaClientProfile.channel(context))
            require(payload.size <= 512)
            attempt.pinReady = false
            attempt.quickMode = true
            attempt.pinnedCarIdentity = pinned.copyOf()
            val revision = ++attempt.pinAttempt
            attempt.serverInfo.reset()
            status(attempt, localizedContext.getString(R.string.iccoa_msg_quick_checking))
            val queued = if (Build.VERSION.SDK_INT >= 33) {
                gatt.writeCharacteristic(characteristic, payload, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                characteristic.value = payload
                characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                @Suppress("DEPRECATION")
                gatt.writeCharacteristic(characteristic)
            }
            payload.fill(0)
            if (!queued) {
                fail(attempt, localizedContext.getString(R.string.iccoa_msg_quick_queue_error))
                return@post
            }
            later(attempt, 12_000) {
                if (!attempt.wifiRequested && revision == attempt.pinAttempt) {
                    // An absent BLE response is ambiguous, not a revocation of trust.
                    requestPin(attempt, localizedContext.getString(R.string.iccoa_msg_quick_not_confirmed))
                }
            }
        } catch (e: Exception) {
            fail(attempt, localizedContext.getString(R.string.iccoa_msg_quick_bluetooth_error, e.javaClass.simpleName))
        }
    }

    /** Submits a 6-digit car-displayed [pin] over GATT CLIENT_INFO to perform NORMAL pairing. */
    fun submitPin(pin: String) {
        val attempt = current ?: return
        post(attempt) {
            if (!pin.matches(Regex("[0-9]{6}"))) {
                status(attempt, localizedContext.getString(R.string.iccoa_msg_enter_code))
                onPinRequired()
                return@post
            }
            if (!attempt.pinReady || attempt.wifiRequested) return@post
            try {
                val gatt = attempt.gatt ?: error("GATT unavailable")
                val characteristic = gatt.getService(SERVICE)?.getCharacteristic(CLIENT_INFO)
                    ?: error("Missing client characteristic")
                val payload = attempt.profile.clientInfo(pin, Build.MODEL, IccoaClientProfile.channel(context))
                require(payload.size <= 512) { "Client info too large" }
                attempt.pinReady = false
                attempt.pin = pin
                attempt.quickMode = false
                attempt.pinnedCarIdentity = null
                val revision = ++attempt.pinAttempt
                attempt.serverInfo.reset()
                status(attempt, localizedContext.getString(R.string.iccoa_msg_checking_code))
                val accepted = if (Build.VERSION.SDK_INT >= 33) {
                    gatt.writeCharacteristic(characteristic, payload, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    characteristic.value = payload
                    characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    @Suppress("DEPRECATION")
                    gatt.writeCharacteristic(characteristic)
                }
                payload.fill(0)
                if (!accepted) {
                    requestPin(attempt, localizedContext.getString(R.string.iccoa_msg_code_send_failed))
                    return@post
                }
                later(attempt, 12_000) {
                    if (!attempt.wifiRequested && revision == attempt.pinAttempt) {
                        // A silent BLE response is ambiguous: no automatic replay or key removal.
                        requestPin(attempt, localizedContext.getString(R.string.iccoa_msg_car_no_answer))
                    }
                }
            } catch (e: Exception) { fail(attempt, localizedContext.getString(R.string.iccoa_msg_code_send_error, e.javaClass.simpleName),
                closeReason = IccoaFailurePolicy.channel(e)) }
        }
    }

    /** Explicit stop is silent; terminal transport failures invoke onClosed exactly once. */
    @Synchronized fun stop() {
        val attempt = current ?: return
        current = null
        close(attempt)
    }

    /** Decrypts an encrypted UIBC input event payload using the session cipher. */
    fun decryptInput(body: ByteArray): ByteArray =
        (cipher ?: error("ICCOA authentication is not complete")).decryptUibc(body)

    /** Queues an encrypted protobuf control message on category 1. */
    fun sendControl(method: Int, body: ByteArray): Boolean = current?.let { send(it, 1, method, body, 1) } ?: false
    /** Queues an encrypted audio message on category 4 (drops silently under queue saturation). */
    fun sendAudio(method: Int, body: ByteArray): Boolean = current?.let { send(it, 4, method, body, 0) } ?: false

    private fun send(attempt: Attempt, category: Int, method: Int, body: ByteArray, format: Int): Boolean {
        if (!active(attempt)) return false
        val socket = (if (category == 4) attempt.audio else attempt.control) ?: return false
        val key = attempt.cipher ?: return false
        if (body.size > IccoaControl.MAX_FRAME_SIZE - 56) return false
        val copy = body.copyOf()
        try {
            (if (category == 4) attempt.audioSender else attempt.controlSender).execute {
                try {
                    if (!active(attempt)) return@execute
                    val frame = IccoaControl.frame(category, method, 0, key.encrypt(copy), attempt.sequence.getAndIncrement(), format)
                    if (category == 4) attempt.audioWritingAt = System.nanoTime() else attempt.controlWritingAt = System.nanoTime()
                    socket.getOutputStream().run { write(frame); flush() }
                    if (category == 1 && method == 1 && !attempt.firstHeartbeatWritten) {
                        attempt.firstHeartbeatWritten = true
                        DiagLog.i("ICCOA", "Sent first control-channel heartbeat to car | category=$category method=$method")
                    } else if (category == 1 && method != 1) {
                        val methodName = controlMethodName(method)
                        val text = "Sent control message ($methodName) to car | method=$method ($methodName) bytes=${copy.size}"
                        if (method == 27) DiagLog.d("ICCOA", text) else DiagLog.i("ICCOA", text)
                    }
                } catch (e: Exception) {
                    val lane = when (category) {
                        1 -> "control"
                        4 -> "audio"
                        else -> "unknown"
                    }
                    if (active(attempt)) DiagLog.w("ICCOA", "Failed to send $lane message to car, closing session | category=$category ($lane) method=$method ${IccoaTransportError.describe(e)}")
                    fail(attempt, localizedContext.getString(R.string.iccoa_msg_channel_closed, category, e.javaClass.simpleName), closeReason = IccoaFailurePolicy.channel(e))
                } finally {
                    copy.fill(0)
                    if (category == 4) attempt.audioWritingAt = 0 else attempt.controlWritingAt = 0
                }
            }
            return true
        } catch (_: RejectedExecutionException) {
            copy.fill(0)
            // Audio backpressure drops one packet; control messages must not disappear silently.
            if (category != 4 && active(attempt)) fail(attempt, localizedContext.getString(R.string.iccoa_msg_control_queue_full))
            return false
        }
    }

    private fun bluetoothCallback(attempt: Attempt) = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) = post(attempt) {
            if (gatt !== attempt.gatt) return@post
            val statusName = gattStatusName(status)
            val stateName = gattStateName(newState)
            if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                DiagLog.i("ICCOA", "Bluetooth GATT connected, requesting MTU and service discovery | status=$status ($statusName) state=$newState ($stateName)")
                if (!gatt.requestMtu(512)) discover(attempt, gatt)
                later(attempt, 2_000) { discover(attempt, gatt) }
            } else if (!attempt.wifiRequested && (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED)) {
                DiagLog.i("ICCOA", "Bluetooth GATT disconnected or failed before Wi-Fi handoff, closing session | status=$status ($statusName) state=$newState ($stateName)")
                fail(attempt, localizedContext.getString(R.string.iccoa_msg_bluetooth_closed, status), closeReason = IccoaCloseReason.TRANSPORT_FAILURE)
            } else {
                DiagLog.i("ICCOA", "Bluetooth GATT state changed after Wi-Fi handoff | status=$status ($statusName) state=$newState ($stateName)")
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) = post(attempt) {
            if (gatt !== attempt.gatt) return@post
            DiagLog.i("ICCOA", "Negotiated Bluetooth GATT MTU, starting service discovery | mtu=$mtu status=$status (${gattStatusName(status)})")
            discover(attempt, gatt)
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) = post(attempt) {
            if (gatt !== attempt.gatt || attempt.servicesHandled) return@post
            DiagLog.i("ICCOA", "Bluetooth GATT service discovery completed | status=$status (${gattStatusName(status)})")
            try {
                require(status == BluetoothGatt.GATT_SUCCESS)
                val service = gatt.getService(SERVICE) ?: error("ICCOA service missing")
                val incoming = service.getCharacteristic(SERVER_INFO) ?: error("Server info missing")
                require(service.getCharacteristic(CLIENT_INFO) != null)
                require(gatt.setCharacteristicNotification(incoming, true))
                attempt.servicesHandled = true
                // The observed Carlink bootstrap enables local notification routing and
                // proceeds directly to CLIENT_INFO. XA60 stalls on the extra CCCD write;
                // do not introduce an ATT operation absent from that exchange.
                DiagLog.i("ICCOA", "ICCOA GATT channel ready, checking for remembered-car credentials")
                val pinned = if (tryRememberedPin && !forceCurrentPin && trustedCarName.isNotBlank())
                    trustedCarKey.load(attempt.profile.id, trustedCarName) else null
                if (pinned != null) {
                    attempt.pinReady = true
                    DiagLog.i("ICCOA", "Found pinned car identity, starting pinless Quick Auth over Bluetooth")
                    submitQuick(attempt, pinned)
                } else requestPin(attempt)
            } catch (e: Exception) { fail(attempt, localizedContext.getString(R.string.iccoa_msg_no_channel, e.javaClass.simpleName)) }
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) = post(attempt) {
            if (gatt !== attempt.gatt) return@post
            DiagLog.i("ICCOA", "Completed Bluetooth GATT characteristic write | uuid=${characteristic.uuid} status=$status (${gattStatusName(status)})")
            if (gatt === attempt.gatt && characteristic.uuid == CLIENT_INFO && status != BluetoothGatt.GATT_SUCCESS && !attempt.wifiRequested) {
                if (attempt.quickMode) {
                    requestPin(attempt, localizedContext.getString(R.string.iccoa_msg_quick_not_confirmed))
                } else {
                    requestPin(attempt, localizedContext.getString(R.string.iccoa_msg_code_rejected, status))
                }
            }
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            if (characteristic.uuid == SERVER_INFO) receiveBootstrap(attempt, gatt, value.copyOf())
        }

        @Deprecated("Pre-Android 13 callback")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val value = characteristic.value ?: return
            if (characteristic.uuid == SERVER_INFO) receiveBootstrap(attempt, gatt, value.copyOf())
        }
    }

    private fun discover(attempt: Attempt, gatt: BluetoothGatt) {
        if (gatt !== attempt.gatt || attempt.servicesRequested) return
        attempt.servicesRequested = true
        try {
            if (!gatt.discoverServices()) fail(attempt, localizedContext.getString(R.string.iccoa_msg_services_request_failed))
        } catch (e: Exception) { fail(attempt, localizedContext.getString(R.string.iccoa_msg_services_error, e.javaClass.simpleName)) }
    }

    private fun requestPin(attempt: Attempt, message: String = localizedContext.getString(R.string.iccoa_msg_enter_code)) {
        attempt.pin = null
        attempt.quickMode = false
        attempt.pinnedCarIdentity = null
        attempt.pinReady = true
        status(attempt, message)
        onPinRequired()
    }

    /** Reassembles UTF-8 JSON AP credentials from SERVER_INFO notifications and requests Wi-Fi join. */
    private fun receiveBootstrap(attempt: Attempt, gatt: BluetoothGatt, fragment: ByteArray) = post(attempt) {
        try {
            if (gatt !== attempt.gatt || attempt.wifiRequested ||
                (attempt.pin == null && !attempt.quickMode)) return@post
            DiagLog.i("ICCOA", "Received Wi-Fi bootstrap fragment from car over GATT | bytes=${fragment.size}")
            if (fragment.firstOrNull() == '{'.code.toByte()) attempt.serverInfo.reset()
            require(attempt.serverInfo.size() + fragment.size <= 4096)
            attempt.serverInfo.write(fragment)
            if (fragment.toString(Charsets.UTF_8).trimEnd().lastOrNull() != '}') return@post
            val raw = attempt.serverInfo.toByteArray()
            val info = try { JSONObject(raw.toString(Charsets.UTF_8)) } finally { raw.fill(0); attempt.serverInfo.reset() }
            require(info.optInt("type", 1001) == 1002) {
                "P2P_UNSUPPORTED"
            }
            joinWifi(attempt, info)
        } catch (e: Exception) {
            fail(attempt, if (e.message == "P2P_UNSUPPORTED")
                localizedContext.getString(R.string.iccoa_msg_wifi_direct_unsupported)
            else localizedContext.getString(R.string.iccoa_msg_wifi_params_invalid, e.javaClass.simpleName))
        } finally { fragment.fill(0) }
    }

    private fun wifiReadinessIssue(): String? =
        when (context.getSystemService(WifiManager::class.java)?.wifiState) {
            WifiManager.WIFI_STATE_DISABLED, WifiManager.WIFI_STATE_DISABLING ->
                localizedContext.getString(R.string.connection_wifi_off)
            WifiManager.WIFI_STATE_ENABLING -> localizedContext.getString(R.string.iccoa_wifi_enabling)
            else -> null
        }

    /** Requests an ephemeral Android Wi-Fi connection to the HU's SoftAP via [WifiNetworkSpecifier]. */
    private fun joinWifi(attempt: Attempt, info: JSONObject) {
        wifiReadinessIssue()?.let { return fail(attempt, it) }
        val specifier = WifiNetworkSpecifier.Builder().setSsid(info.getString("ssid"))
            .setWpa2Passphrase(info.getString("psk")).apply {
                val mac = info.optString("mac")
                if (mac.isNotBlank()) setBssid(MacAddress.fromString(mac))
            }.build()
        val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).setNetworkSpecifier(specifier).build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = post(attempt) {
                if (!selectNetwork(attempt, network)) return@post
                connectivity.getLinkProperties(network)?.let { networkReady(attempt, network, it) }
            }
            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = post(attempt) {
                if (attempt.networkGate.isCurrent(network)) networkReady(attempt, network, properties)
            }
            override fun onUnavailable() {
                val reason = wifiReadinessIssue() ?: localizedContext.getString(R.string.iccoa_msg_wifi_unavailable)
                fail(attempt, reason)
            }
            override fun onLost(network: Network) = post(attempt) {
                if (attempt.networkGate.onLost(network))
                    fail(attempt, localizedContext.getString(R.string.iccoa_msg_wifi_lost),
                        closeReason = IccoaCloseReason.TRANSPORT_FAILURE,
                        shouldFail = { attempt.networkGate.isUnreplacedLoss(network) })
            }
        }
        attempt.wifiRequested = true
        attempt.networkCallback = callback
        status(attempt, localizedContext.getString(R.string.iccoa_msg_wifi_connecting))
        try {
            connectivity.requestNetwork(request, callback, 60_000)
        } catch (e: SecurityException) {
            fail(attempt, localizedContext.getString(R.string.iccoa_msg_wifi_denied, "SecurityException"))
            return
        } catch (e: Exception) {
            fail(attempt, localizedContext.getString(R.string.iccoa_msg_wifi_request_failed, e.javaClass.simpleName), closeReason = IccoaCloseReason.TRANSPORT_FAILURE)
            return
        }
        later(attempt, 65_000) {
            if (!attempt.authStarted) fail(attempt, if (attempt.hasWifiAddress)
                localizedContext.getString(R.string.iccoa_msg_wifi_no_gateway)
            else localizedContext.getString(R.string.iccoa_msg_wifi_no_ipv4), closeReason = IccoaCloseReason.TRANSPORT_FAILURE)
        }
    }

    private fun networkReady(attempt: Attempt, network: Network, properties: LinkProperties) {
        if (!attempt.networkGate.isCurrent(network) || attempt.authStarted) return
        val link = properties.linkAddresses.firstOrNull { it.address is Inet4Address } ?: return
        val address = link.address as Inet4Address
        val local = address.hostAddress ?: return
        attempt.hasWifiAddress = true
        val routed = properties.routes.firstOrNull { it.hasGateway() && it.gateway is Inet4Address }?.gateway
        // On concurrent Wi-Fi Android returns this requesting app's specifier connection.
        // Still reject a stale DHCP snapshot unless its local address/subnet match this Network.
        @Suppress("DEPRECATION")
        val fallback = if (routed == null) runCatching {
            context.getSystemService(WifiManager::class.java)?.dhcpInfo?.let {
                IccoaWifiGateway.fromDhcp(address, link.prefixLength, it.ipAddress, it.gateway)
            }
        }.getOrNull() else null
        val peer = (routed ?: fallback)?.hostAddress
        if (peer == null) {
            if (!attempt.gatewayRetryScheduled) {
                attempt.gatewayRetryScheduled = true
                status(attempt, localizedContext.getString(R.string.iccoa_msg_wifi_waiting_gateway))
                later(attempt, 1_000) {
                    attempt.gatewayRetryScheduled = false
                    post(attempt) {
                        connectivity.getLinkProperties(network)?.let { networkReady(attempt, network, it) }
                    }
                }
            }
            return
        }
        DiagLog.i("ICCOA", "Resolved car Wi-Fi gateway, starting TCP authentication | gatewaySource=${if (routed != null) "routes" else "validated-dhcp"}")
        val pin = attempt.pin
        val pinned = attempt.pinnedCarIdentity?.copyOf()
        if (pin == null && pinned == null)
            return fail(attempt, localizedContext.getString(R.string.iccoa_msg_no_auth_method))
        attempt.authStarted = true
        attempt.network = network
        // Retain the fresh PIN only within this attempt until signed auth succeeds;
        // a replacement Network may need to repeat the same in-flight handshake.
        status(attempt, localizedContext.getString(R.string.iccoa_msg_authenticating))
        worker(attempt) { authenticate(attempt, network, local, peer, pin, pinned) }
    }

    private fun authenticate(attempt: Attempt, network: Network, local: String, peer: String,
                             pin: String?, pinned: ByteArray?) {
        var authSocket: Socket? = null
        var stage = "tcp-network-create"
        fun progress(value: String) {
            stage = value
            if (active(attempt)) DiagLog.i("ICCOA", formatAuthProgress(value))
        }
        try {
            // Android Network.socketFactory pins routing at creation. Some Android builds
            // reject Network.bindSocket() on a plain Socket() before connect.
            val socket = attempt.networkGate.createIfCurrent(network) {
                network.socketFactory.createSocket()
            } ?: return
            authSocket = socket
            if (!track(attempt, socket)) return
            progress("tcp-connect")
            socket.connect(InetSocketAddress(peer, 57209), 8_000)
            if (!attempt.networkGate.isCurrent(network)) {
                socket.close()
                return // Never send auth bytes over a superseded Wi-Fi Network.
            }
            socket.tcpNoDelay = true
            socket.soTimeout = 15_000
            progress("build-request")
            val auth = IccoaAuth(pin, attempt.clientId, Build.MODEL, IccoaClientIdentity.load(), pinned)
            progress("send-request")
            socket.getOutputStream().run { write(IccoaControl.frame(3, 1, 1, auth.request(), 1)); flush() }
            progress("read-response")
            val response = IccoaControl.read(socket.getInputStream()) { header ->
                if (active(attempt)) DiagLog.i("ICCOA", "Received authentication response frame header from car | $header")
            }
            // The reference accepts the first auth-lane response without specifying method/type.
            // Its protobuf transcript is still authenticated below before any listener is exposed.
            if (response.category != 3 || response.format != 1) throw IccoaHandshakeException(IccoaHandshakeException.Reason.RESPONSE_LANE)
            val key = auth.accept(response.body, ::progress)
            val verifiedCarIdentity = auth.verifiedCarIdentity
                ?: throw IccoaHandshakeException(IccoaHandshakeException.Reason.IDENTITY_LENGTH)
            // A Normal response must not silently overwrite an existing trusted car key.
            if (pinned == null && trustedCarName.isNotBlank()) {
                val oldKey = trustedCarKey.load(attempt.clientId, trustedCarName)
                if (oldKey != null && !MessageDigest.isEqual(oldKey, verifiedCarIdentity))
                    throw IccoaHandshakeException(IccoaHandshakeException.Reason.TRUSTED_IDENTITY_MISMATCH)
            }
            // Serialize the key commit and listener publication with Android Network callbacks.
            // Only local port binding runs on main; handshake reads/writes stay on this worker.
            progress("open-listeners")
            val activation = FutureTask {
                activateNetwork(attempt, network, key, local, peer)
            }
            if (!main.post(activation) || !activation.get()) return
            if (!active(attempt) || !attempt.networkGate.isCurrent(network)) return
            progress("send-confirm")
            socket.getOutputStream().run { write(IccoaControl.frame(3, 3, 0, auth.confirm(key, local), 2)); flush() }
            if (pinned == null) synchronized(attempt) {
                attempt.pendingTrustedCarIdentity = verifiedCarIdentity.copyOf()
            }
            if (attempt.trustedCommitGate.onConfirmSent()) confirmTrustedCarAfterControl(attempt)
            status(attempt, localizedContext.getString(R.string.iccoa_msg_auth_done))
            later(attempt, 25_000) {
                if (attempt.control == null) fail(attempt, localizedContext.getString(R.string.iccoa_msg_no_control_channel), closeReason = IccoaCloseReason.TRANSPORT_FAILURE)
            }
            watchWrites(attempt)
            // Auth is a bootstrap lane: receivers may close it after confirmation.
            socket.soTimeout = 0
            try { while (active(attempt)) IccoaControl.read(socket.getInputStream()) } catch (_: Exception) { }
            socket.close()
        } catch (failure: Exception) {
            val e = (failure as? ExecutionException)?.cause as? Exception ?: failure
            // A stale worker must not terminate the replacement Network's auth.
            if (!active(attempt) || !attempt.networkGate.isCurrent(network)) return
            // Exception messages may contain peer data. Log only our fixed codes and stack locations.
            val reason = (e as? IccoaHandshakeException)?.diagnostic ?: e.javaClass.simpleName
            val location = e.stackTrace.firstOrNull { it.className.startsWith("app.ft.iccoa.") }
                ?.let { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }.orEmpty()
            DiagLog.w("ICCOA", "ICCOA authentication failed | stage=$stage reason=$reason at=$location")
            val hint = when ((e as? IccoaHandshakeException)?.reason) {
                IccoaHandshakeException.Reason.PIN_MAC -> localizedContext.getString(R.string.iccoa_msg_hint_pin_mac)
                IccoaHandshakeException.Reason.RESPONSE_RESULT -> when (e.result) {
                    1L -> localizedContext.getString(R.string.iccoa_msg_hint_new_pin)
                    2L -> localizedContext.getString(R.string.iccoa_msg_hint_confirm_on_car)
                    3L -> localizedContext.getString(R.string.iccoa_msg_hint_car_error)
                    4L -> localizedContext.getString(R.string.iccoa_msg_hint_mode_rejected)
                    else -> localizedContext.getString(R.string.iccoa_msg_hint_rejected)
                }
                else -> localizedContext.getString(R.string.iccoa_msg_hint_send_report)
            }
            fail(attempt, localizedContext.getString(R.string.iccoa_msg_auth_failed, stage, reason, hint),
                closeReason = IccoaFailurePolicy.authentication(
                    if (stage == "tcp-network-create") "tcp-bind" else stage, pinned != null, e),
                shouldFail = { attempt.networkGate.isCurrent(network) })
        } finally {
            authSocket?.let { socket ->
                runCatching { socket.close() }
                synchronized(attempt) { attempt.resources.remove(socket) }
            }
        }
    }

    /** Called on main, like activation, so a replacement cannot interleave listener publication. */
    private fun selectNetwork(attempt: Attempt, network: Network): Boolean {
        if (!active(attempt)) return false
        val changed = attempt.networkGate.onAvailable(network)
        if (changed && attempt.authenticatedNetwork != null) {
            // Committed channels/cipher belong to one Network. Rebuild the whole session instead
            // of reusing listeners, or replaying a Normal PIN that has already been discarded.
            terminate(attempt, localizedContext.getString(R.string.iccoa_msg_wifi_changed),
                IccoaCloseReason.TRANSPORT_FAILURE)
            return false
        }
        if (changed) attempt.authStarted = false
        attempt.network = network
        return true
    }

    /** Main looper only; no session/gate locks may be held across the owner's callback. */
    private fun activateNetwork(attempt: Attempt, network: Network, key: IccoaControl.Cipher,
                                local: String, peer: String): Boolean {
        if (!active(attempt) || !attempt.networkGate.isCurrent(network)) return false
        check(attempt.authenticatedNetwork == null) { "Network already authenticated" }
        synchronized(attempt) {
            if (!active(attempt)) return false
            attempt.cipher = key
            attempt.pin = null
            attempt.authenticatedNetwork = network
        }
        for (port in intArrayOf(57219, 57229, 57239, 57249, 57259)) listen(attempt, local, peer, port)
        if (!active(attempt)) return false
        onReady(network, peer)
        return active(attempt)
    }

    /** Persist the pinned car identity only after authenticated CONTROL follows AuthConfirm. */
    private fun confirmTrustedCarAfterControl(attempt: Attempt): Unit = post(attempt) {
        // Trust writes and owner stop/forget actions run on the same main looper.
        // A queued write from a cancelled attempt is discarded by post().
        if (attempt.quickMode) {
            DiagLog.i("ICCOA", "Pinless Quick Auth confirmed by signed response and authenticated control channel")
            return@post
        }
        val carKey = synchronized(attempt) {
            val pending = attempt.pendingTrustedCarIdentity
            attempt.pendingTrustedCarIdentity = null
            pending
        }
        if (carKey != null) {
            if (trustedCarName.isNotBlank()) {
                val stored = trustedCarKey.saveIfAbsent(attempt.clientId, trustedCarName, carKey)
                DiagLog.i("ICCOA", if (stored) "Verified car public identity after control channel authentication" else "Could not pin car public identity after control channel authentication")
            }
            carKey.fill(0)
        }
        trustedPin.clear() // A rotating NORMAL PIN must never be replayed.
    }

    private fun listen(attempt: Attempt, local: String, peer: String, port: Int) {
        val lane = IccoaLaneServer(port, InetSocketAddress(local, port), InetAddress.getByName(peer),
            onConnected = { socket ->
                synchronized(attempt) {
                    if (active(attempt)) {
                        if (port == IccoaLaneServer.CONTROL_PORT) {
                            attempt.control = socket
                            val heartbeat = IccoaHeartbeat(
                                send = { body -> send(attempt, 1, 1, body, 1) },
                                schedule = { delay, action -> later(attempt, delay, action) })
                            attempt.resources += heartbeat
                            DiagLog.i("ICCOA", "Car connected to control channel, starting heartbeat timer | port=$port")
                            heartbeat.start()
                        }
                        if (port == IccoaLaneServer.AUDIO_PORT) attempt.audio = socket
                    }
                }
                if (port == IccoaLaneServer.CONTROL_PORT && active(attempt)) {
                    onControlReady()
                }
            },
            onDisconnected = { socket ->
                synchronized(attempt) {
                    if (attempt.control === socket) {
                        attempt.control = null
                    }
                    if (attempt.audio === socket) attempt.audio = null
                }
            },
            onFrame = { frame -> handleFrame(attempt, port, frame) },
            log = { message -> if (active(attempt)) DiagLog.i("ICCOA", message) })
        if (!track(attempt, lane)) return
        worker(attempt) {
            try {
                lane.run()
            } catch (e: Exception) { fail(attempt, localizedContext.getString(R.string.iccoa_msg_channel_closed, port, e.javaClass.simpleName), closeReason = IccoaFailurePolicy.channel(e)) }
        }
    }

    private fun handleFrame(attempt: Attempt, port: Int, frame: IccoaControl.Frame) {
        if (!active(attempt)) return
        val key = attempt.cipher ?: error("Session key unavailable")
        // Empty/plain protocol messages exist in the reference; encrypted envelopes fail closed.
        val decoded = IccoaInboundFrame.decode(port, frame, key)
        val body = decoded.body
        if (!active(attempt)) return
        if (frame.category == 1 && frame.method == 23) {
            fail(attempt, localizedContext.getString(R.string.iccoa_msg_car_ended), closeReason = IccoaCloseReason.TRANSPORT_FAILURE)
            return
        }
        if (decoded.authenticatedControl && attempt.trustedCommitGate.onAuthenticatedControl())
            confirmTrustedCarAfterControl(attempt)
        if (frame.category != 1 || frame.method != 1) onMessage(frame.category, frame.method, body)
    }

    private fun watchWrites(attempt: Attempt): Unit = post(attempt) {
        val now = System.nanoTime()
        if (listOf(attempt.controlWritingAt, attempt.audioWritingAt).any { it > 0 && now - it > TimeUnit.SECONDS.toNanos(5) }) {
            fail(attempt, localizedContext.getString(R.string.iccoa_msg_send_timeout), closeReason = IccoaCloseReason.TRANSPORT_FAILURE)
        } else {
            later(attempt, 2_000) { watchWrites(attempt) }
        }
    }

    private fun active(attempt: Attempt) = current === attempt && !attempt.closed
    private fun post(attempt: Attempt, action: () -> Unit) {
        main.post {
            if (active(attempt)) try { action() } catch (e: Exception) {
                fail(attempt, localizedContext.getString(R.string.iccoa_msg_connection_error, e.javaClass.simpleName))
            }
        }
    }
    private fun later(attempt: Attempt, delay: Long, action: () -> Unit) {
        main.postAtTime({ if (active(attempt)) action() }, attempt, android.os.SystemClock.uptimeMillis() + delay)
    }
    private fun status(attempt: Attempt, message: String) = post(attempt) {
        DiagLog.i("ICCOA", message)
        onStatus(message)
    }
    private fun worker(attempt: Attempt, action: () -> Unit) {
        try { attempt.workers.execute { if (active(attempt)) action() } } catch (_: RejectedExecutionException) { }
    }
    private fun track(attempt: Attempt, resource: Closeable): Boolean = synchronized(attempt) {
        if (!active(attempt)) { runCatching { resource.close() }; false }
        else { attempt.resources += resource; true }
    }

    private fun fail(attempt: Attempt, message: String, closeReason: IccoaCloseReason = IccoaCloseReason.FAILED,
                     shouldFail: () -> Boolean = { true }) = post(attempt) {
        // Recheck a queued Network loss immediately before closing the session.
        if (!shouldFail()) return@post
        terminate(attempt, message, closeReason)
    }

    private fun terminate(attempt: Attempt, message: String, closeReason: IccoaCloseReason) {
        synchronized(this) {
            if (!active(attempt)) return
            current = null
            close(attempt)
        }
        onClosed(message, closeReason)
    }

    private fun close(attempt: Attempt) {
        synchronized(attempt) {
            attempt.closed = true
            attempt.cipher = null
            attempt.pin = null
            attempt.quickMode = false
            attempt.pinnedCarIdentity = null
            attempt.pendingTrustedCarIdentity = null
            attempt.trustedCommitGate.cancel()
            attempt.resources.forEach { runCatching { it.close() } }
            attempt.resources.clear()
            attempt.control = null
            attempt.audio = null
        }
        // Release the gate outside the attempt monitor (socket binding also owns the gate).
        attempt.networkGate.clear()
        main.removeCallbacksAndMessages(attempt)
        attempt.workers.shutdownNow()
        attempt.controlSender.shutdownNow()
        attempt.audioSender.shutdownNow()
        val releaseAndroidResources = {
            runCatching { attempt.gatt?.disconnect() }
            runCatching { attempt.gatt?.close() }
            attempt.gatt = null
            attempt.networkCallback?.let { runCatching { connectivity.unregisterNetworkCallback(it) } }
            attempt.networkCallback = null
            attempt.network = null
            attempt.serverInfo.reset()
            DiagLog.i("ICCOA", "Released ICCOA session resources (Bluetooth GATT, Wi-Fi request, and sockets)")
        }
        // Main-thread callers must release Android handles before a new scan/attempt starts.
        if (Looper.myLooper() == main.looper) releaseAndroidResources()
        else main.post { releaseAndroidResources() }
    }

    companion object {
        private fun gattStatusName(status: Int): String = when (status) {
            BluetoothGatt.GATT_SUCCESS -> "success"
            8 -> "conn-timeout"
            19 -> "peer-terminated"
            22 -> "local-terminated"
            62 -> "failed-to-establish"
            133 -> "gatt-error"
            else -> "status-$status"
        }

        private fun gattStateName(state: Int): String = when (state) {
            BluetoothProfile.STATE_DISCONNECTED -> "disconnected"
            BluetoothProfile.STATE_CONNECTING -> "connecting"
            BluetoothProfile.STATE_CONNECTED -> "connected"
            BluetoothProfile.STATE_DISCONNECTING -> "disconnecting"
            else -> "state-$state"
        }

        private fun controlMethodName(method: Int): String = when (method) {
            1 -> "heartbeat"
            3 -> "port-response"
            6 -> "microphone-config"
            8 -> "audio-player-state"
            9 -> "phone-voice-state"
            11 -> "navigation-sensor-hint"
            24 -> "car-config-request"
            27 -> "keepalive-ack"
            else -> "unknown"
        }

        private fun formatAuthProgress(value: String): String = when {
            value == "tcp-connect" -> "Connecting to car authentication port | stage=$value"
            value == "build-request" -> "Building ICCOA authentication request | stage=$value"
            value == "send-request" -> "Sending authentication request to car | stage=$value"
            value == "read-response" -> "Waiting for car authentication response | stage=$value"
            value == "parse-response" -> "Parsing car authentication response | stage=$value"
            value == "verify-pin-mac" -> "Verifying PIN authentication code | stage=$value"
            value == "verify-agreement-signature" -> "Verifying car signature | stage=$value"
            value == "derive-session-key" -> "Deriving session encryption key | stage=$value"
            value == "open-listeners" -> "Opening media and control channel listeners | stage=$value"
            value == "send-confirm" -> "Sending authentication confirmation to car | stage=$value"
            value.startsWith("response-fields ") ->
                "Parsed car authentication response fields | fields=${value.removePrefix("response-fields ")}"
            value.startsWith("receiver-result=") -> {
                val raw = value.removePrefix("receiver-result=")
                val meaning = when (raw.toLongOrNull()) {
                    0L -> "accepted"
                    1L -> "new-pin-required"
                    2L -> "confirm-on-car"
                    3L -> "car-error"
                    4L -> "mode-rejected"
                    else -> "rejected"
                }
                "Car returned authentication result ($meaning) | result=$raw ($meaning)"
            }
            else -> "ICCOA authentication step | stage=$value"
        }

        private val SERVICE = UUID.fromString("2abcc850-9935-4f8a-ba84-123456789100")
        private val CLIENT_INFO = UUID.fromString("2abcc850-9935-4f8a-ba84-123456789101")
        private val SERVER_INFO = UUID.fromString("2abcc850-9935-4f8a-ba84-123456789102")
    }
}
