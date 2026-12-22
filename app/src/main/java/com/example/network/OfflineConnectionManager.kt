package com.example.network

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.example.protocol.ConnectionUiState
import com.example.protocol.CryptoHelper
import com.example.protocol.PeerDevice
import com.example.protocol.ProtocolCodec
import com.example.protocol.ProtocolConstants
import com.example.protocol.QrPairingPayload
import com.example.protocol.TransportType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicReference

/**
 * OfflineConnectionManager — Direct device-to-device wireless transport selector.
 * Priority:
 *   1. Wi-Fi Direct (WifiP2pManager) — router-free, zero internet.
 *   2. Temporary Local-Only Hotspot (WifiManager.startLocalOnlyHotspot) fallback.
 *
 * Safeguards:
 * - Single-start guard per session prevents duplicate ServerSocket resets mid-transfer.
 * - Transport-scoped interface lookup avoids advertising a router wlan0 IP in QR codes.
 * - Session secrets are wiped in stopAll().
 */
class OfflineConnectionManager(private val context: Context) {

    private val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val connectivityManager = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private val p2pManager = context.applicationContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private var p2pChannel: WifiP2pManager.Channel? = null
    private var p2pReceiver: BroadcastReceiver? = null
    private var localOnlyHotspotReservation: WifiManager.LocalOnlyHotspotReservation? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _connectionState = MutableStateFlow<ConnectionUiState>(ConnectionUiState.Idle)
    val connectionState: StateFlow<ConnectionUiState> = _connectionState.asStateFlow()

    private val _discoveredPeers = MutableStateFlow<List<PeerDevice>>(emptyList())
    val discoveredPeers: StateFlow<List<PeerDevice>> = _discoveredPeers.asStateFlow()

    private val _activeTransport = MutableStateFlow(TransportType.WIFI_DIRECT)
    val activeTransport: StateFlow<TransportType> = _activeTransport.asStateFlow()

    private val bleDiscovery = BleDiscoveryHelper(context.applicationContext)
    val blePeers: StateFlow<List<BlePeerHint>> = bleDiscovery.blePeers
    val isBleSupported: Boolean get() = bleDiscovery.isSupported

    val isWifiDirectSupported: Boolean
        get() = p2pManager != null &&
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)

    val isWifiEnabled: Boolean
        get() = runCatching { wifiManager?.isWifiEnabled == true }.getOrDefault(false)

    private var activeSessionId: String = ""
    private var activePairingToken: String = ""
    private var activeRoleIsServer: Boolean = false
    private val serverStartedForSession = AtomicReference<String?>(null)
    private var onServerReadyListener: ((sessionId: String, token: String, transport: TransportType) -> Unit)? = null

    fun ensureInitialized() {
        if (p2pChannel == null && isWifiDirectSupported) {
            p2pChannel = runCatching {
                p2pManager?.initialize(context.applicationContext, Looper.getMainLooper()) {
                    _connectionState.value = ConnectionUiState.Failed(
                        message = "Wi-Fi Direct channel disconnected.",
                        fallbackHint = "Switch to Local-Only Hotspot fallback or retry.",
                    )
                }
            }.getOrNull()
        }
    }

    @SuppressLint("MissingPermission")
    fun startReceivingMode(
        ownDeviceId: String,
        ownDeviceName: String,
        ownAvatarId: String,
        preferHotspotFallback: Boolean = false,
        onServerReady: (sessionId: String, token: String, transport: TransportType) -> Unit,
    ) {
        stopAll()
        activeSessionId = CryptoHelper.generateSessionId()
        activePairingToken = CryptoHelper.generatePairingToken()
        activeRoleIsServer = true
        serverStartedForSession.set(null)
        onServerReadyListener = onServerReady
        bleDiscovery.startAdvertising(ownDeviceName, ownAvatarId)

        if (!preferHotspotFallback && isWifiDirectSupported) {
            ensureInitialized()
            registerP2pReceiver(ownDeviceId, ownDeviceName, ownAvatarId)
            _activeTransport.value = TransportType.WIFI_DIRECT
            val ch = p2pChannel
            if (ch != null && p2pManager != null) {
                _connectionState.value = ConnectionUiState.Discovering(
                    transport = TransportType.WIFI_DIRECT,
                    statusText = "Creating Wi-Fi Direct group…",
                )
                try {
                    p2pManager.createGroup(ch, object : WifiP2pManager.ActionListener {
                        override fun onSuccess() {
                            val ip = resolveLocalTransportIp(TransportType.WIFI_DIRECT) ?: "192.168.49.1"
                            emitWaitingAndStartServerOnce(
                                ownDeviceId = ownDeviceId,
                                ownDeviceName = ownDeviceName,
                                ownAvatarId = ownAvatarId,
                                hostIp = ip,
                                transport = TransportType.WIFI_DIRECT,
                                hotspotSsid = null,
                                hotspotPassphrase = null,
                                statusText = "Ready via Wi-Fi Direct. Show QR to sender.",
                            )
                        }

                        override fun onFailure(reason: Int) {
                            startLocalOnlyHotspotFallback(ownDeviceId, ownDeviceName, ownAvatarId, onServerReady)
                        }
                    })
                    return
                } catch (_: SecurityException) {
                    _connectionState.value = ConnectionUiState.Failed(
                        message = "Nearby Wi-Fi permission required for Wi-Fi Direct.",
                        fallbackHint = "Grant permission in Preparations screen.",
                    )
                    return
                }
            }
        }
        startLocalOnlyHotspotFallback(ownDeviceId, ownDeviceName, ownAvatarId, onServerReady)
    }

    @SuppressLint("MissingPermission")
    fun startLocalOnlyHotspotFallback(
        ownDeviceId: String,
        ownDeviceName: String,
        ownAvatarId: String,
        onServerReady: (sessionId: String, token: String, transport: TransportType) -> Unit,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || wifiManager == null) {
            _connectionState.value = ConnectionUiState.Failed(
                message = "Local-Only Hotspot requires Android 8.0 or newer.",
                fallbackHint = "Use Wi-Fi Direct on this device.",
            )
            return
        }
        onServerReadyListener = onServerReady
        if (activeSessionId.isBlank()) activeSessionId = CryptoHelper.generateSessionId()
        if (activePairingToken.isBlank()) activePairingToken = CryptoHelper.generatePairingToken()
        activeRoleIsServer = true
        _activeTransport.value = TransportType.LOCAL_HOTSPOT
        _connectionState.value = ConnectionUiState.Discovering(
            transport = TransportType.LOCAL_HOTSPOT,
            statusText = "Starting temporary Local-Only Hotspot…",
        )
        try {
            wifiManager.startLocalOnlyHotspot(
                object : WifiManager.LocalOnlyHotspotCallback() {
                    override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation?) {
                        localOnlyHotspotReservation = reservation
                        val ssid = when {
                            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                                reservation?.softApConfiguration?.wifiSsid?.let { ssidObj ->
                                    String(ssidObj.bytes, Charsets.UTF_8).trim('"')
                                }
                            }
                            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
                                @Suppress("DEPRECATION")
                                reservation?.softApConfiguration?.ssid
                            }
                            else -> {
                                @Suppress("DEPRECATION")
                                reservation?.wifiConfiguration?.SSID
                            }
                        }
                        val passphrase = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            reservation?.softApConfiguration?.passphrase
                        } else {
                            @Suppress("DEPRECATION")
                            reservation?.wifiConfiguration?.preSharedKey
                        }
                        val ip = resolveLocalTransportIp(TransportType.LOCAL_HOTSPOT) ?: "192.168.43.1"
                        emitWaitingAndStartServerOnce(
                            ownDeviceId = ownDeviceId,
                            ownDeviceName = ownDeviceName,
                            ownAvatarId = ownAvatarId,
                            hostIp = ip,
                            transport = TransportType.LOCAL_HOTSPOT,
                            hotspotSsid = ssid,
                            hotspotPassphrase = passphrase,
                            statusText = "Temporary offline hotspot active (${ssid ?: "SUii Share"}).",
                        )
                    }

                    override fun onFailed(reason: Int) {
                        _connectionState.value = ConnectionUiState.Failed(
                            message = "Could not start Local-Only Hotspot (error $reason).",
                            fallbackHint = "Turn on Wi-Fi and disable standard mobile hotspot before retrying.",
                        )
                    }

                    override fun onStopped() {
                        localOnlyHotspotReservation = null
                    }
                },
                mainHandler,
            )
        } catch (_: SecurityException) {
            _connectionState.value = ConnectionUiState.Failed(
                message = "Permission required to start Local-Only Hotspot.",
                fallbackHint = "Allow Nearby Wi-Fi / Location in Preparations.",
            )
        } catch (e: Exception) {
            _connectionState.value = ConnectionUiState.Failed(
                message = e.message ?: "Local-Only Hotspot unavailable on this device.",
                fallbackHint = "Ensure Wi-Fi is switched on.",
            )
        }
    }

    private fun emitWaitingAndStartServerOnce(
        ownDeviceId: String,
        ownDeviceName: String,
        ownAvatarId: String,
        hostIp: String,
        transport: TransportType,
        hotspotSsid: String?,
        hotspotPassphrase: String?,
        statusText: String,
    ) {
        val safeIp = if (ProtocolCodec.isPrivateLocalIpv4(hostIp)) hostIp else {
            if (transport == TransportType.WIFI_DIRECT) "192.168.49.1" else "192.168.43.1"
        }
        val payload = QrPairingPayload(
            transport = transport,
            deviceId = ownDeviceId,
            deviceName = ownDeviceName,
            avatarId = ownAvatarId,
            sessionId = activeSessionId,
            pairingToken = activePairingToken,
            hostIp = safeIp,
            port = ProtocolConstants.DEFAULT_PORT,
            hotspotSsid = hotspotSsid,
            hotspotPassphrase = hotspotPassphrase,
        )
        _connectionState.value = ConnectionUiState.WaitingForPeer(
            transport = transport,
            qrPayload = payload,
            statusText = statusText,
        )
        // Fire listener AT MOST ONCE per session so P2P state broadcasts never kill an active transfer socket
        if (serverStartedForSession.compareAndSet(null, activeSessionId)) {
            onServerReadyListener?.invoke(activeSessionId, activePairingToken, transport)
        }
    }

    @SuppressLint("MissingPermission")
    fun startPeerDiscovery(
        ownDeviceId: String,
        ownDeviceName: String,
        ownAvatarId: String,
    ) {
        activeRoleIsServer = false
        _discoveredPeers.value = emptyList()
        bleDiscovery.startScanning()
        if (!isWifiDirectSupported) {
            _connectionState.value = ConnectionUiState.Failed(
                message = "Wi-Fi Direct hardware is not available on this device.",
                fallbackHint = "Scan the receiver's QR code to join via Local-Only Hotspot.",
            )
            return
        }
        ensureInitialized()
        registerP2pReceiver(ownDeviceId, ownDeviceName, ownAvatarId)
        val ch = p2pChannel ?: return
        _activeTransport.value = TransportType.WIFI_DIRECT
        _connectionState.value = ConnectionUiState.Discovering(
            transport = TransportType.WIFI_DIRECT,
            statusText = "Searching for nearby SUii Share receivers via Wi-Fi Direct…",
        )
        try {
            p2pManager?.discoverPeers(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    // Real peer updates arrive via WIFI_P2P_PEERS_CHANGED_ACTION
                }

                override fun onFailure(reason: Int) {
                    val detail = when (reason) {
                        WifiP2pManager.P2P_UNSUPPORTED -> "Wi-Fi Direct unsupported on this device."
                        WifiP2pManager.BUSY -> "Wi-Fi framework is busy. Wait a moment and refresh."
                        else -> "Discovery failed (code $reason). Ensure Wi-Fi is enabled."
                    }
                    _connectionState.value = ConnectionUiState.Failed(
                        message = detail,
                        fallbackHint = "Scan the receiver's QR code directly.",
                    )
                }
            })
        } catch (_: SecurityException) {
            _connectionState.value = ConnectionUiState.Failed(
                message = "Grant Nearby Wi-Fi permission to discover nearby devices.",
            )
        }
    }

    /**
     * Initiates direct Wi-Fi Direct link negotiation to a discovered peer.
     * Actual file transfer still requires scanning the receiver's QR pairing token so
     * unauthenticated devices can never hijack or spoof an offline session.
     */
    @SuppressLint("MissingPermission")
    fun linkWifiDirectPeer(peer: PeerDevice) {
        val ch = p2pChannel ?: return
        val manager = p2pManager ?: return
        _connectionState.value = ConnectionUiState.Connecting(
            peerName = peer.name,
            transport = TransportType.WIFI_DIRECT,
            statusText = "Linking Wi-Fi Direct with ${peer.name}…",
        )
        val config = WifiP2pConfig().apply {
            deviceAddress = peer.deviceAddress
            groupOwnerIntent = 0 // Prefer receiver as Group Owner
        }
        try {
            manager.connect(ch, config, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    _connectionState.value = ConnectionUiState.Discovering(
                        transport = TransportType.WIFI_DIRECT,
                        statusText = "Linked with ${peer.name}. Scan receiver's QR code to start encrypted transfer.",
                    )
                }

                override fun onFailure(reason: Int) {
                    _connectionState.value = ConnectionUiState.Failed(
                        message = "Failed to link with ${peer.name} (code $reason).",
                        fallbackHint = "Try scanning the receiver's QR code directly.",
                    )
                }
            })
        } catch (_: SecurityException) {
            _connectionState.value = ConnectionUiState.Failed("Permission denied while connecting via Wi-Fi Direct.")
        }
    }

    fun connectViaQrPayload(
        payload: QrPairingPayload,
        onReadyToSend: (hostIp: String, port: Int, sessionId: String, token: String, peerName: String, peerAvatar: String, transport: TransportType) -> Unit,
    ) {
        if (!ProtocolCodec.isPrivateLocalIpv4(payload.hostIp)) {
            _connectionState.value = ConnectionUiState.Failed(
                message = "Blocked QR code with non-local IP address.",
                fallbackHint = "Only scan QR codes shown directly by SUii Share.",
            )
            return
        }
        activeSessionId = payload.sessionId
        activePairingToken = payload.pairingToken
        _activeTransport.value = payload.transport

        if (payload.transport == TransportType.LOCAL_HOTSPOT &&
            !payload.hotspotSsid.isNullOrBlank() &&
            !payload.hotspotPassphrase.isNullOrBlank() &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            connectivityManager != null
        ) {
            _connectionState.value = ConnectionUiState.Connecting(
                peerName = payload.deviceName,
                transport = TransportType.LOCAL_HOTSPOT,
                statusText = "Approve system dialog to join ${payload.hotspotSsid}…",
            )
            val specifier = WifiNetworkSpecifier.Builder()
                .setSsid(payload.hotspotSsid)
                .setWpa2Passphrase(payload.hotspotPassphrase)
                .build()
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(specifier)
                .build()

            releaseNetworkCallback()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    connectivityManager.bindProcessToNetwork(network)
                    _connectionState.value = ConnectionUiState.Connected(
                        peerName = payload.deviceName,
                        peerAvatarId = payload.avatarId,
                        transport = TransportType.LOCAL_HOTSPOT,
                        hostIp = payload.hostIp,
                        port = payload.port,
                        isServer = false,
                        sessionId = payload.sessionId,
                        pairingToken = payload.pairingToken,
                    )
                    onReadyToSend(
                        payload.hostIp,
                        payload.port,
                        payload.sessionId,
                        payload.pairingToken,
                        payload.deviceName,
                        payload.avatarId,
                        TransportType.LOCAL_HOTSPOT,
                    )
                }

                override fun onUnavailable() {
                    _connectionState.value = ConnectionUiState.Failed(
                        message = "Could not join receiver's offline hotspot.",
                        fallbackHint = "Verify receiver screen is open and retry QR scan.",
                    )
                }
            }
            networkCallback = cb
            connectivityManager.requestNetwork(request, cb)
            return
        }

        _connectionState.value = ConnectionUiState.Connected(
            peerName = payload.deviceName,
            peerAvatarId = payload.avatarId,
            transport = payload.transport,
            hostIp = payload.hostIp,
            port = payload.port,
            isServer = false,
            sessionId = payload.sessionId,
            pairingToken = payload.pairingToken,
        )
        onReadyToSend(
            payload.hostIp,
            payload.port,
            payload.sessionId,
            payload.pairingToken,
            payload.deviceName,
            payload.avatarId,
            payload.transport,
        )
    }

    @SuppressLint("MissingPermission")
    private fun registerP2pReceiver(ownDeviceId: String, ownDeviceName: String, ownAvatarId: String) {
        unregisterP2pReceiver()
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                when (intent?.action) {
                    WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                        val ch = p2pChannel ?: return
                        runCatching {
                            p2pManager?.requestPeers(ch) { peerList ->
                                _discoveredPeers.value = peerList.deviceList.map { it.toPeerDevice() }
                            }
                        }
                    }

                    WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                        val ch = p2pChannel ?: return
                        runCatching {
                            p2pManager?.requestConnectionInfo(ch) { info ->
                                if (info.groupFormed && activeRoleIsServer && info.isGroupOwner) {
                                    val hostIp = info.groupOwnerAddress?.hostAddress
                                        ?: resolveLocalTransportIp(TransportType.WIFI_DIRECT)
                                        ?: "192.168.49.1"
                                    emitWaitingAndStartServerOnce(
                                        ownDeviceId = ownDeviceId,
                                        ownDeviceName = ownDeviceName,
                                        ownAvatarId = ownAvatarId,
                                        hostIp = hostIp,
                                        transport = TransportType.WIFI_DIRECT,
                                        hotspotSsid = null,
                                        hotspotPassphrase = null,
                                        statusText = "Wi-Fi Direct ready ($hostIp). Waiting for sender…",
                                    )
                                } else if (info.groupFormed && !activeRoleIsServer) {
                                    _connectionState.value = ConnectionUiState.Discovering(
                                        transport = TransportType.WIFI_DIRECT,
                                        statusText = "Wi-Fi Direct linked. Now scan receiver's QR code to authenticate.",
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        p2pReceiver = receiver
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    private fun WifiP2pDevice.toPeerDevice(): PeerDevice {
        val label = ProtocolCodec.sanitizeDisplayText(
            deviceName?.takeIf { it.isNotBlank() } ?: "Android Device",
            32,
        )
        return PeerDevice(
            id = deviceAddress,
            name = label,
            deviceAddress = deviceAddress,
            transport = TransportType.WIFI_DIRECT,
            isConnected = status == WifiP2pDevice.CONNECTED,
        )
    }

    private fun resolveLocalTransportIp(transport: TransportType): String? {
        return runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            val preferredPrefixes = when (transport) {
                TransportType.WIFI_DIRECT -> listOf("p2p")
                TransportType.LOCAL_HOTSPOT -> listOf("swlan", "softap", "ap")
            }
            for (prefix in preferredPrefixes) {
                val match = interfaces.firstOrNull { it.name.orEmpty().lowercase().startsWith(prefix) }
                if (match != null) {
                    for (addr in match.inetAddresses) {
                        if (!addr.isLoopbackAddress && addr is Inet4Address) {
                            val ip = addr.hostAddress.orEmpty()
                            if (ProtocolCodec.isPrivateLocalIpv4(ip)) return ip
                        }
                    }
                }
            }
            null
        }.getOrNull()
    }

    private fun unregisterP2pReceiver() {
        p2pReceiver?.let {
            runCatching { context.unregisterReceiver(it) }
            p2pReceiver = null
        }
    }

    private fun releaseNetworkCallback() {
        networkCallback?.let { cb ->
            runCatching {
                connectivityManager?.bindProcessToNetwork(null)
                connectivityManager?.unregisterNetworkCallback(cb)
            }
            networkCallback = null
        }
    }

    fun stopAll() {
        bleDiscovery.stopAll()
        unregisterP2pReceiver()
        releaseNetworkCallback()
        runCatching { localOnlyHotspotReservation?.close() }
        localOnlyHotspotReservation = null
        p2pChannel?.let { ch ->
            runCatching { p2pManager?.stopPeerDiscovery(ch, null) }
            runCatching { p2pManager?.removeGroup(ch, null) }
        }
        onServerReadyListener = null
        serverStartedForSession.set(null)
        activeSessionId = ""
        activePairingToken = ""
        _discoveredPeers.value = emptyList()
        _connectionState.value = ConnectionUiState.Idle
    }
}
