package com.example.network

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.ParcelUuid
import androidx.compose.runtime.Immutable
import com.example.protocol.ProtocolCodec
import com.example.util.PermissionHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

@Immutable
data class BlePeerHint(
    val address: String,
    val displayName: String,
    val avatarId: String,
    val rssi: Int,
    val lastSeenMs: Long,
)

/**
 * Optional Bluetooth Low Energy discovery assistant for SUii Share.
 * - Broadcasts SUii Share service UUID + sanitized friendly name/avatar on the receiver.
 * - Scans strictly filtered by the SUii Share UUID on the sender to surface friendly receiver names
 *   and RSSI proximity hints alongside Wi-Fi Direct peer discovery.
 * - Fails silently and safely when Bluetooth is off, unsupported, or permission is denied.
 */
class BleDiscoveryHelper(private val context: Context) {

    companion object {
        val SUII_SERVICE_UUID: ParcelUuid =
            ParcelUuid(UUID.fromString("5e1154a0-0001-4c9a-9b2a-554949534841"))
        private val ALLOWED_AVATARS = setOf("pilot", "spark", "wave")
        private const val MAX_BLE_NAME_BYTES = 16
        private const val STALE_PEER_MS = 20_000L
    }

    private val bluetoothManager =
        context.applicationContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val adapter get() = bluetoothManager?.adapter

    private val _blePeers = MutableStateFlow<List<BlePeerHint>>(emptyList())
    val blePeers: StateFlow<List<BlePeerHint>> = _blePeers.asStateFlow()

    private val _isBleActive = MutableStateFlow(false)
    val isBleActive: StateFlow<Boolean> = _isBleActive.asStateFlow()

    private var advertiser: BluetoothLeAdvertiser? = null
    private var advertiseCallback: AdvertiseCallback? = null
    private var scanner: BluetoothLeScanner? = null
    private var scanCallback: ScanCallback? = null
    private val seenMap = LinkedHashMap<String, BlePeerHint>()

    val isSupported: Boolean
        get() = context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE) &&
            adapter != null

    @SuppressLint("MissingPermission")
    fun startAdvertising(displayName: String, avatarId: String) {
        stopAdvertising()
        if (!isSupported || !PermissionHelper.hasBleDiscoveryAccess(context)) return
        val btAdapter = adapter ?: return
        if (!runCatching { btAdapter.isEnabled }.getOrDefault(false)) return
        val adv = runCatching { btAdapter.bluetoothLeAdvertiser }.getOrNull() ?: return

        val safeAvatar = if (avatarId in ALLOWED_AVATARS) avatarId else "pilot"
        val avatarCode = when (safeAvatar) {
            "spark" -> "s"
            "wave" -> "w"
            else -> "p"
        }
        val cleanName = ProtocolCodec.sanitizeDisplayText(displayName, MAX_BLE_NAME_BYTES)
        val payloadBytes = "$avatarCode|$cleanName".toByteArray(Charsets.UTF_8).let {
            if (it.size > 20) it.copyOfRange(0, 20) else it
        }

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(false)
            .build()

        val advData = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(SUII_SERVICE_UUID)
            .build()

        // Put compact friendly name + avatar in scan response so both fit cleanly within 31-byte BLE frames
        val scanResponse = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceData(SUII_SERVICE_UUID, payloadBytes)
            .build()

        val cb = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                _isBleActive.value = true
            }

            override fun onStartFailure(errorCode: Int) {
                _isBleActive.value = false
            }
        }
        advertiser = adv
        advertiseCallback = cb
        runCatching { adv.startAdvertising(settings, advData, scanResponse, cb) }
    }

    @SuppressLint("MissingPermission")
    fun startScanning() {
        stopScanning()
        if (!isSupported || !PermissionHelper.hasBleDiscoveryAccess(context)) return
        val btAdapter = adapter ?: return
        if (!runCatching { btAdapter.isEnabled }.getOrDefault(false)) return
        val sc = runCatching { btAdapter.bluetoothLeScanner }.getOrNull() ?: return

        val filter = ScanFilter.Builder()
            .setServiceUuid(SUII_SERVICE_UUID)
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult?) {
                if (result == null) return
                handleScanResult(result)
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>?) {
                results?.forEach { handleScanResult(it) }
            }

            override fun onScanFailed(errorCode: Int) {
                _isBleActive.value = false
            }
        }
        scanner = sc
        scanCallback = cb
        synchronized(seenMap) { seenMap.clear() }
        _blePeers.value = emptyList()
        runCatching {
            sc.startScan(listOf(filter), settings, cb)
            _isBleActive.value = true
        }
    }

    private fun handleScanResult(result: ScanResult) {
        val address = result.device?.address ?: return
        val rawData = result.scanRecord?.getServiceData(SUII_SERVICE_UUID) ?: return
        val text = String(rawData, Charsets.UTF_8)
        val avatarId = when {
            text.startsWith("s|") -> "spark"
            text.startsWith("w|") -> "wave"
            else -> "pilot"
        }
        val rawName = if (text.length > 2 && text[1] == '|') text.substring(2) else text
        val cleanName = ProtocolCodec.sanitizeDisplayText(rawName, 24)
        val now = System.currentTimeMillis()
        synchronized(seenMap) {
            seenMap[address] = BlePeerHint(
                address = address,
                displayName = cleanName,
                avatarId = avatarId,
                rssi = result.rssi,
                lastSeenMs = now,
            )
            // Evict stale beacons so offline devices disappear quickly
            val it = seenMap.entries.iterator()
            while (it.hasNext()) {
                if (now - it.next().value.lastSeenMs > STALE_PEER_MS) it.remove()
            }
            _blePeers.value = seenMap.values.sortedByDescending { it.rssi }
        }
    }

    @SuppressLint("MissingPermission")
    fun stopAdvertising() {
        val cb = advertiseCallback ?: return
        runCatching { advertiser?.stopAdvertising(cb) }
        advertiseCallback = null
        advertiser = null
        _isBleActive.value = false
    }

    @SuppressLint("MissingPermission")
    fun stopScanning() {
        val cb = scanCallback ?: return
        runCatching { scanner?.stopScan(cb) }
        scanCallback = null
        scanner = null
        _isBleActive.value = false
    }

    fun stopAll() {
        stopAdvertising()
        stopScanning()
        synchronized(seenMap) { seenMap.clear() }
        _blePeers.value = emptyList()
    }
}
