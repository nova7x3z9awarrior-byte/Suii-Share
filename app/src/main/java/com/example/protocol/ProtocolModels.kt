package com.example.protocol

import androidx.compose.runtime.Immutable

object ProtocolConstants {
    const val PROTOCOL_VERSION = 1
    const val DEFAULT_PORT = 45458
    const val DEFAULT_CHUNK_SIZE = 512 * 1024 // 512 KB high-throughput bounded streaming buffer
    const val SOCKET_BUFFER_SIZE = 2 * 1024 * 1024 // 2 MB TCP kernel window for direct Wi-Fi links
    const val MAX_CONTROL_FRAME_BYTES = 1024 * 1024 // 1 MB hard cap
    const val MAX_DATA_FRAME_BYTES = 1024 * 1024 + 128 // 1 MB + GCM tag cap
    const val SOCKET_CONNECT_TIMEOUT_MS = 10_000
    const val SOCKET_READ_TIMEOUT_MS = 20_000
    const val MAX_RETRY_ATTEMPTS = 3
    const val MAX_AUTO_RECONNECT_ATTEMPTS = 3
    const val PARALLEL_MAX_WORKERS = 3
    const val PARALLEL_SMALL_FILE_THRESHOLD_BYTES = 10L * 1024 * 1024 // 10 MB
    const val UI_PROGRESS_INTERVAL_MS = 120L
    const val NOTIFICATION_PROGRESS_INTERVAL_MS = 450L
    const val RECEIVED_SUBDIR = "SUiiShare"
    const val PARTIAL_SUFFIX = ".suii.part"

    // Frame types
    const val FRAME_HELLO: Byte = 1
    const val FRAME_HELLO_ACK: Byte = 2
    const val FRAME_MANIFEST: Byte = 3
    const val FRAME_MANIFEST_ACCEPT: Byte = 4
    const val FRAME_MANIFEST_REJECT: Byte = 5
    const val FRAME_FILE_START: Byte = 6
    const val FRAME_FILE_RESUME: Byte = 7
    const val FRAME_FILE_CHUNK: Byte = 8
    const val FRAME_FILE_DONE: Byte = 9
    const val FRAME_FILE_ACK: Byte = 10
    const val FRAME_SESSION_DONE: Byte = 11
    const val FRAME_PAUSE: Byte = 12
    const val FRAME_RESUME: Byte = 13
    const val FRAME_CANCEL: Byte = 14
    const val FRAME_ERROR: Byte = 15
    const val FRAME_SESSION_KEEPALIVE: Byte = 16
    const val FRAME_REVERSE_REQUEST: Byte = 17
    const val FRAME_SESSION_CLOSE: Byte = 18
    const val FRAME_WORKER_HELLO: Byte = 19
    const val FRAME_WORKER_ACK: Byte = 20
}

enum class TransportType(val wireValue: String, val label: String) {
    WIFI_DIRECT("wifi_direct", "Wi-Fi Direct"),
    LOCAL_HOTSPOT("local_hotspot", "Local-Only Hotspot");

    companion object {
        fun fromWire(value: String): TransportType =
            entries.firstOrNull { it.wireValue == value } ?: WIFI_DIRECT
    }
}

@Immutable
data class QrPairingPayload(
    val version: Int = ProtocolConstants.PROTOCOL_VERSION,
    val transport: TransportType,
    val deviceId: String,
    val deviceName: String,
    val avatarId: String,
    val sessionId: String,
    val pairingToken: String,
    val hostIp: String,
    val port: Int = ProtocolConstants.DEFAULT_PORT,
    val hotspotSsid: String? = null,
    val hotspotPassphrase: String? = null,
)

@Immutable
data class PeerDevice(
    val id: String,
    val name: String,
    val deviceAddress: String,
    val transport: TransportType,
    val isConnected: Boolean = false,
    val avatarId: String = "pilot",
    val isDirectReady: Boolean = true,
)

@Immutable
data class ManifestFileItem(
    val id: String,
    val name: String,
    val sizeBytes: Long,
    val mimeType: String,
    val sha256: String,
    val relativeCategory: String,
    val sourceUri: String? = null,
    val localPath: String? = null,
)

@Immutable
data class TransferManifest(
    val protocolVersion: Int = ProtocolConstants.PROTOCOL_VERSION,
    val sessionId: String,
    val senderDeviceId: String,
    val senderName: String,
    val senderAvatarId: String,
    val files: List<ManifestFileItem>,
    val streamHash: Boolean = false,
) {
    val totalBytes: Long get() = files.sumOf { it.sizeBytes }
}

sealed interface ConnectionUiState {
    data object Idle : ConnectionUiState
    data class Discovering(val transport: TransportType, val statusText: String) : ConnectionUiState
    data class WaitingForPeer(
        val transport: TransportType,
        val qrPayload: QrPairingPayload,
        val statusText: String,
    ) : ConnectionUiState
    data class Connecting(val peerName: String, val transport: TransportType, val statusText: String) : ConnectionUiState
    data class Connected(
        val peerName: String,
        val peerAvatarId: String,
        val transport: TransportType,
        val hostIp: String,
        val port: Int,
        val isServer: Boolean,
        val sessionId: String,
        val pairingToken: String,
    ) : ConnectionUiState
    data class Failed(val message: String, val fallbackHint: String? = null) : ConnectionUiState
}

enum class TransferDirection { SEND, RECEIVE }

enum class TransferStatus {
    IDLE,
    HANDSHAKING,
    AWAITING_ACCEPT,
    TRANSFERRING,
    PAUSED,
    VERIFYING,
    COMPLETED,
    FAILED,
    CANCELLED,
}

@Immutable
data class TransferFileStatus(
    val fileId: String,
    val name: String,
    val sizeBytes: Long,
    val bytesTransferred: Long,
    val status: TransferStatus,
    val verifiedSha256: Boolean = false,
    val savedPath: String? = null,
    val error: String? = null,
)

@Immutable
data class TransferSnapshot(
    val direction: TransferDirection = TransferDirection.SEND,
    val status: TransferStatus = TransferStatus.IDLE,
    val peerName: String = "",
    val peerAvatarId: String = "pilot",
    val transport: TransportType = TransportType.WIFI_DIRECT,
    val files: List<TransferFileStatus> = emptyList(),
    val currentFileIndex: Int = 0,
    val totalBytes: Long = 0L,
    val transferredBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val etaSeconds: Long = 0L,
    val message: String? = null,
    val pendingIncomingManifest: TransferManifest? = null,
    val canSendBack: Boolean = false,
    val parallelWorkersActive: Int = 1,
) {
    val remainingBytes: Long get() = (totalBytes - transferredBytes).coerceAtLeast(0L)
    val progressFraction: Float
        get() = if (totalBytes <= 0L) 0f else (transferredBytes.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
    val currentFile: TransferFileStatus?
        get() = files.getOrNull(currentFileIndex)
}
