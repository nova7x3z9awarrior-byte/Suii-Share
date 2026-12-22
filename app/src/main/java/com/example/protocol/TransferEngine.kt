package com.example.protocol

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import android.util.Base64
import com.example.protocol.CryptoHelper.toHex
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.Arrays
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class CompletedTransferRecord(
    val fileName: String,
    val sizeBytes: Long,
    val mimeType: String,
    val direction: TransferDirection,
    val peerName: String,
    val transport: TransportType,
    val sha256: String,
    val verified: Boolean,
    val savedPath: String?,
    val timestampMs: Long = System.currentTimeMillis(),
)

/**
 * High-speed bidirectional offline TCP file-transfer engine:
 * - Ephemeral ECDH (secp256r1) + pairing-token HMAC handshake + AES-256-GCM framing.
 * - Zero-allocation 512 KB chunk buffers + 2 MB TCP socket windows + single-pass in-flight SHA-256.
 * - Direct pending MediaStore.Downloads streaming on Android 10+ (zero post-transfer copy).
 * - Parallel batch transfer (up to 3 authenticated encrypted lanes for batches of <= 10 MB files).
 * - Auto-reconnect on transient drops with exact `.suii.part` offset resume.
 * - Same-session bidirectional "Send Back" without re-pairing or rescanning QR codes.
 */
class TransferEngine(
    private val context: Context,
    private val onRecordSaved: suspend (CompletedTransferRecord) -> Unit,
    private val onForegroundNeeded: (active: Boolean, title: String, detail: String, progress: Int) -> Unit,
) {
    private val _snapshot = MutableStateFlow(TransferSnapshot())
    val snapshot: StateFlow<TransferSnapshot> = _snapshot.asStateFlow()

    private val isPaused = AtomicBoolean(false)
    private val isPeerPaused = AtomicBoolean(false)
    private val isCancelled = AtomicBoolean(false)
    private val inStandby = AtomicBoolean(false)

    @Volatile
    private var activeSocket: Socket? = null

    @Volatile
    private var activeOutput: DataOutputStream? = null

    @Volatile
    private var activeCipher: SessionCipher? = null

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var parallelServerSocket: ServerSocket? = null

    @Volatile
    private var incomingDecisionDeferred: CompletableDeferred<Boolean>? = null

    @Volatile
    private var reverseSendDeferred: CompletableDeferred<List<ManifestFileItem>?>? = null

    @Volatile
    private var lastSessionHostIp: String? = null

    private val controlExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "suii-ctrl").apply { isDaemon = true }
    }

    private val partialDir: File
        get() = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.cacheDir, "suii_partial")
            .apply { if (!exists()) mkdirs() }

    fun isTransferActive(): Boolean =
        _snapshot.value.status in setOf(
            TransferStatus.HANDSHAKING,
            TransferStatus.AWAITING_ACCEPT,
            TransferStatus.TRANSFERRING,
            TransferStatus.PAUSED,
            TransferStatus.VERIFYING,
        )

    fun hasActiveStandbySession(): Boolean = inStandby.get() && activeSocket?.isClosed == false

    fun pauseTransfer() {
        if (!isTransferActive()) return
        isPaused.set(true)
        _snapshot.value = _snapshot.value.copy(
            status = TransferStatus.PAUSED,
            speedBytesPerSec = 0L,
            etaSeconds = 0L,
            message = "Paused",
        )
        sendControlFrameAsync(ProtocolConstants.FRAME_PAUSE, "pause")
    }

    fun resumeTransfer() {
        isPaused.set(false)
        if (_snapshot.value.status == TransferStatus.PAUSED && !isPeerPaused.get()) {
            _snapshot.value = _snapshot.value.copy(
                status = TransferStatus.TRANSFERRING,
                message = "Resuming transfer…",
            )
        }
        sendControlFrameAsync(ProtocolConstants.FRAME_RESUME, "resume")
    }

    fun cancelTransfer() {
        isCancelled.set(true)
        isPaused.set(false)
        isPeerPaused.set(false)
        inStandby.set(false)
        incomingDecisionDeferred?.complete(false)
        reverseSendDeferred?.complete(null)
        sendControlFrameAsync(ProtocolConstants.FRAME_CANCEL, "cancel")
        closeQuietly()
        _snapshot.value = _snapshot.value.copy(
            status = TransferStatus.CANCELLED,
            speedBytesPerSec = 0L,
            etaSeconds = 0L,
            canSendBack = false,
            pendingIncomingManifest = null,
            message = "Transfer cancelled",
        )
        onForegroundNeeded(false, "", "", 0)
    }

    fun acceptIncomingManifest(accept: Boolean) {
        incomingDecisionDeferred?.complete(accept)
    }

    /** Queues files to send back over the already-open encrypted session socket. */
    fun requestSendBack(filesToSend: List<ManifestFileItem>): Boolean {
        if (filesToSend.isEmpty()) return false
        val deferred = reverseSendDeferred ?: return false
        if (!inStandby.get() || activeSocket?.isClosed != false) return false
        return deferred.complete(filesToSend)
    }

    fun closeSessionGracefully() {
        inStandby.set(false)
        reverseSendDeferred?.complete(null)
        sendControlFrameAsync(ProtocolConstants.FRAME_SESSION_CLOSE, "close")
        closeQuietly()
        _snapshot.value = _snapshot.value.copy(canSendBack = false)
    }

    fun resetState() {
        if (!isTransferActive()) {
            _snapshot.value = TransferSnapshot()
        }
    }

    fun closeQuietly() {
        inStandby.set(false)
        runCatching { parallelServerSocket?.close() }
        runCatching { activeSocket?.close() }
        runCatching { serverSocket?.close() }
        parallelServerSocket = null
        activeSocket = null
        activeOutput = null
        activeCipher = null
        serverSocket = null
    }

    fun destroy() {
        closeSessionGracefully()
        runCatching { controlExecutor.shutdownNow() }
    }

    private fun sendControlFrameAsync(type: Byte, label: String) {
        val out = activeOutput ?: return
        val cipher = activeCipher ?: return
        if (controlExecutor.isShutdown) return
        runCatching {
            controlExecutor.execute {
                runCatching {
                    synchronized(out) {
                        sendEncrypted(out, cipher, type, label.toByteArray(Charsets.UTF_8))
                    }
                }
            }
        }
    }

    suspend fun startReceiverServer(
        port: Int,
        sessionId: String,
        pairingToken: String,
        ownDeviceId: String,
        ownDeviceName: String,
        ownAvatarId: String,
        transport: TransportType,
    ) = withContext(Dispatchers.IO) {
        isCancelled.set(false)
        isPaused.set(false)
        isPeerPaused.set(false)
        inStandby.set(false)
        closeQuietly()

        _snapshot.value = TransferSnapshot(
            direction = TransferDirection.RECEIVE,
            status = TransferStatus.HANDSHAKING,
            transport = transport,
            message = "Waiting for sender connection…",
        )

        var reconnectAttempts = 0
        var sessionApprovedOnce = false
        val completedFileIds = ConcurrentHashMap.newKeySet<String>()
        var expectedTotalFiles = 0

        try {
            while (!isCancelled.get()) {
                val ss = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(port))
                    soTimeout = if (sessionApprovedOnce) 15_000 else 0
                }
                serverSocket = ss
                val socket = try {
                    ss.accept()
                } catch (e: SocketTimeoutException) {
                    runCatching { ss.close() }
                    serverSocket = null
                    if (sessionApprovedOnce && reconnectAttempts < ProtocolConstants.MAX_AUTO_RECONNECT_ATTEMPTS) {
                        reconnectAttempts++
                        continue
                    }
                    throw IOException("Connection lost and sender did not reconnect")
                }
                runCatching { ss.close() }
                serverSocket = null
                activeSocket = socket
                lastSessionHostIp = socket.inetAddress?.hostAddress
                configureSocket(socket)

                val input = DataInputStream(BufferedInputStream(socket.getInputStream(), ProtocolConstants.DEFAULT_CHUNK_SIZE))
                val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), ProtocolConstants.DEFAULT_CHUNK_SIZE))
                activeOutput = output

                try {
                    val (cipher, peerName, peerAvatar) = performServerHandshake(
                        input = input,
                        output = output,
                        sessionId = sessionId,
                        pairingToken = pairingToken,
                        ownDeviceId = ownDeviceId,
                        ownDeviceName = ownDeviceName,
                        ownAvatarId = ownAvatarId,
                        clientRole = "client",
                        serverRole = "server",
                    )
                    activeCipher = cipher

                    val approved = handleIncomingManifestAndReceive(
                        input = input,
                        output = output,
                        cipher = cipher,
                        sessionId = sessionId,
                        pairingToken = pairingToken,
                        ownDeviceId = ownDeviceId,
                        ownDeviceName = ownDeviceName,
                        ownAvatarId = ownAvatarId,
                        peerName = peerName,
                        peerAvatar = peerAvatar,
                        transport = transport,
                        autoApproveReconnect = sessionApprovedOnce,
                        completedFileIds = completedFileIds,
                        onExpectedCount = { count -> if (expectedTotalFiles == 0) expectedTotalFiles = count },
                    )
                    if (!approved) return@withContext
                    sessionApprovedOnce = true
                    reconnectAttempts = 0

                    // Enter same-session standby so either side can Send Back without re-pairing!
                    enterStandbyLoop(
                        input = input,
                        output = output,
                        cipher = cipher,
                        sessionId = sessionId,
                        pairingToken = pairingToken,
                        ownDeviceId = ownDeviceId,
                        ownDeviceName = ownDeviceName,
                        ownAvatarId = ownAvatarId,
                        peerName = peerName,
                        peerAvatar = peerAvatar,
                        transport = transport,
                        isServerRole = true,
                    )
                    return@withContext
                } catch (e: Exception) {
                    if (isCancelled.get() || e is CancellationException) throw e
                    runCatching { socket.close() }
                    runCatching { parallelServerSocket?.close() }
                    parallelServerSocket = null
                    val hasRemaining = sessionApprovedOnce && completedFileIds.size < expectedTotalFiles
                    if (hasRemaining && reconnectAttempts < ProtocolConstants.MAX_AUTO_RECONNECT_ATTEMPTS) {
                        reconnectAttempts++
                        _snapshot.value = _snapshot.value.copy(
                            status = TransferStatus.HANDSHAKING,
                            speedBytesPerSec = 0L,
                            message = "Connection dropped — auto-reconnecting ($reconnectAttempts/${ProtocolConstants.MAX_AUTO_RECONNECT_ATTEMPTS})…",
                        )
                        delay(700L * reconnectAttempts)
                        continue
                    }
                    throw e
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            if (!isCancelled.get()) {
                _snapshot.value = _snapshot.value.copy(
                    status = TransferStatus.FAILED,
                    speedBytesPerSec = 0L,
                    canSendBack = false,
                    pendingIncomingManifest = null,
                    message = e.message ?: "Offline receive interrupted",
                )
            }
        } finally {
            closeQuietly()
            onForegroundNeeded(false, "", "", 0)
        }
    }

    suspend fun sendFiles(
        hostIp: String,
        port: Int,
        sessionId: String,
        pairingToken: String,
        ownDeviceId: String,
        ownDeviceName: String,
        ownAvatarId: String,
        peerNameHint: String,
        peerAvatarHint: String,
        transport: TransportType,
        filesToSend: List<ManifestFileItem>,
    ) = withContext(Dispatchers.IO) {
        if (filesToSend.isEmpty()) return@withContext
        if (!ProtocolCodec.isPrivateLocalIpv4(hostIp)) {
            _snapshot.value = _snapshot.value.copy(
                status = TransferStatus.FAILED,
                message = "Blocked non-local IP address ($hostIp)",
            )
            return@withContext
        }
        isCancelled.set(false)
        isPaused.set(false)
        isPeerPaused.set(false)
        inStandby.set(false)
        closeQuietly()
        lastSessionHostIp = hostIp

        val initialStatuses = filesToSend.map {
            TransferFileStatus(it.id, it.name, it.sizeBytes, 0L, TransferStatus.HANDSHAKING)
        }
        val totalBytes = filesToSend.sumOf { it.sizeBytes }
        _snapshot.value = TransferSnapshot(
            direction = TransferDirection.SEND,
            status = TransferStatus.HANDSHAKING,
            peerName = peerNameHint,
            peerAvatarId = peerAvatarHint,
            transport = transport,
            files = initialStatuses,
            totalBytes = totalBytes,
            message = "Connecting directly to $peerNameHint…",
        )
        onForegroundNeeded(true, "SUii Share • Preparing", "Connecting to $peerNameHint", 0)

        val completedIds = ConcurrentHashMap.newKeySet<String>()
        var reconnectAttempts = 0

        try {
            while (!isCancelled.get()) {
                val remainingFiles = filesToSend.filter { it.id !in completedIds }
                if (remainingFiles.isEmpty()) break

                val socket = connectWithRetry(hostIp, port)
                activeSocket = socket
                configureSocket(socket)

                val input = DataInputStream(BufferedInputStream(socket.getInputStream(), ProtocolConstants.DEFAULT_CHUNK_SIZE))
                val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), ProtocolConstants.DEFAULT_CHUNK_SIZE))
                activeOutput = output

                try {
                    val (cipher, peerName, peerAvatar) = performClientHandshake(
                        input = input,
                        output = output,
                        sessionId = sessionId,
                        pairingToken = pairingToken,
                        ownDeviceId = ownDeviceId,
                        ownDeviceName = ownDeviceName,
                        ownAvatarId = ownAvatarId,
                        clientRole = "client",
                        serverRole = "server",
                    )
                    activeCipher = cipher

                    val accepted = sendManifestAndTransfer(
                        input = input,
                        output = output,
                        cipher = cipher,
                        hostIp = hostIp,
                        sessionId = sessionId,
                        pairingToken = pairingToken,
                        ownDeviceId = ownDeviceId,
                        ownDeviceName = ownDeviceName,
                        ownAvatarId = ownAvatarId,
                        peerName = peerName,
                        peerAvatar = peerAvatar,
                        transport = transport,
                        filesToSend = remainingFiles,
                        completedIds = completedIds,
                        isReconnect = reconnectAttempts > 0,
                    )
                    if (!accepted) return@withContext
                    reconnectAttempts = 0

                    // Keep encrypted link alive in standby so user can tap "Send More / Send Back"
                    enterStandbyLoop(
                        input = input,
                        output = output,
                        cipher = cipher,
                        sessionId = sessionId,
                        pairingToken = pairingToken,
                        ownDeviceId = ownDeviceId,
                        ownDeviceName = ownDeviceName,
                        ownAvatarId = ownAvatarId,
                        peerName = peerName,
                        peerAvatar = peerAvatar,
                        transport = transport,
                        isServerRole = false,
                    )
                    return@withContext
                } catch (e: Exception) {
                    if (isCancelled.get() || e is CancellationException) throw e
                    runCatching { socket.close() }
                    val stillLeft = filesToSend.any { it.id !in completedIds }
                    if (stillLeft && reconnectAttempts < ProtocolConstants.MAX_AUTO_RECONNECT_ATTEMPTS) {
                        reconnectAttempts++
                        _snapshot.value = _snapshot.value.copy(
                            status = TransferStatus.HANDSHAKING,
                            speedBytesPerSec = 0L,
                            message = "Connection dropped — auto-reconnecting ($reconnectAttempts/${ProtocolConstants.MAX_AUTO_RECONNECT_ATTEMPTS})…",
                        )
                        delay(700L * reconnectAttempts)
                        continue
                    }
                    throw e
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            if (!isCancelled.get()) {
                _snapshot.value = _snapshot.value.copy(
                    status = TransferStatus.FAILED,
                    speedBytesPerSec = 0L,
                    canSendBack = false,
                    message = e.message ?: "Transfer failed",
                )
            }
        } finally {
            closeQuietly()
            onForegroundNeeded(false, "", "", 0)
        }
    }

    private suspend fun enterStandbyLoop(
        input: DataInputStream,
        output: DataOutputStream,
        cipher: SessionCipher,
        sessionId: String,
        pairingToken: String,
        ownDeviceId: String,
        ownDeviceName: String,
        ownAvatarId: String,
        peerName: String,
        peerAvatar: String,
        transport: TransportType,
        isServerRole: Boolean,
    ) = coroutineScope {
        inStandby.set(true)
        var activeReverse = CompletableDeferred<List<ManifestFileItem>?>()
        reverseSendDeferred = activeReverse
        var lastPingMs = System.currentTimeMillis()
        _snapshot.value = _snapshot.value.copy(canSendBack = true)

        try {
            while (!isCancelled.get() && inStandby.get()) {
                // Check if local user requested "Send Back"
                if (activeReverse.isCompleted) {
                    val filesToSend = activeReverse.await() ?: break
                    inStandby.set(false)
                    reverseSendDeferred = null
                    _snapshot.value = _snapshot.value.copy(canSendBack = false)

                    synchronized(output) {
                        sendEncrypted(output, cipher, ProtocolConstants.FRAME_REVERSE_REQUEST, "swap".toByteArray())
                    }
                    val completedIds = ConcurrentHashMap.newKeySet<String>()
                    val totalBytes = filesToSend.sumOf { it.sizeBytes }
                    _snapshot.value = TransferSnapshot(
                        direction = TransferDirection.SEND,
                        status = TransferStatus.AWAITING_ACCEPT,
                        peerName = peerName,
                        peerAvatarId = peerAvatar,
                        transport = transport,
                        files = filesToSend.map { TransferFileStatus(it.id, it.name, it.sizeBytes, 0L, TransferStatus.AWAITING_ACCEPT) },
                        totalBytes = totalBytes,
                        message = "Sending back to $peerName…",
                    )
                    val ok = sendManifestAndTransfer(
                        input = input,
                        output = output,
                        cipher = cipher,
                        hostIp = lastSessionHostIp,
                        sessionId = sessionId,
                        pairingToken = pairingToken,
                        ownDeviceId = ownDeviceId,
                        ownDeviceName = ownDeviceName,
                        ownAvatarId = ownAvatarId,
                        peerName = peerName,
                        peerAvatar = peerAvatar,
                        transport = transport,
                        filesToSend = filesToSend,
                        completedIds = completedIds,
                        isReconnect = false,
                        allowParallel = false, // Main encrypted socket reuse on send-back
                    )
                    if (!ok) return@coroutineScope
                    activeReverse = CompletableDeferred()
                    reverseSendDeferred = activeReverse
                    lastPingMs = System.currentTimeMillis()
                    inStandby.set(true)
                    _snapshot.value = _snapshot.value.copy(canSendBack = true)
                    continue
                }

                // Poll incoming frames with short timeout so local Send Back stays responsive
                activeSocket?.soTimeout = 350
                val pair = try {
                    ProtocolCodec.readRawFrame(input)
                } catch (_: SocketTimeoutException) {
                    val now = System.currentTimeMillis()
                    if (now - lastPingMs >= 12_000L) {
                        lastPingMs = now
                        runCatching {
                            synchronized(output) {
                                sendEncrypted(output, cipher, ProtocolConstants.FRAME_SESSION_KEEPALIVE, "ping".toByteArray())
                            }
                        }
                    }
                    continue
                } catch (_: Exception) {
                    break
                }
                when (pair.first) {
                    ProtocolConstants.FRAME_SESSION_KEEPALIVE -> Unit
                    ProtocolConstants.FRAME_SESSION_CLOSE, ProtocolConstants.FRAME_CANCEL -> break
                    ProtocolConstants.FRAME_REVERSE_REQUEST -> {
                        activeSocket?.soTimeout = ProtocolConstants.SOCKET_READ_TIMEOUT_MS
                        inStandby.set(false)
                        reverseSendDeferred = null
                        _snapshot.value = _snapshot.value.copy(canSendBack = false)
                        val completedIds = ConcurrentHashMap.newKeySet<String>()
                        val ok = handleIncomingManifestAndReceive(
                            input = input,
                            output = output,
                            cipher = cipher,
                            sessionId = sessionId,
                            pairingToken = pairingToken,
                            ownDeviceId = ownDeviceId,
                            ownDeviceName = ownDeviceName,
                            ownAvatarId = ownAvatarId,
                            peerName = peerName,
                            peerAvatar = peerAvatar,
                            transport = transport,
                            autoApproveReconnect = false,
                            completedFileIds = completedIds,
                            onExpectedCount = {},
                            allowParallel = false,
                        )
                        if (!ok) return@coroutineScope
                        activeReverse = CompletableDeferred()
                        reverseSendDeferred = activeReverse
                        lastPingMs = System.currentTimeMillis()
                        inStandby.set(true)
                        _snapshot.value = _snapshot.value.copy(canSendBack = true)
                    }
                    else -> break
                }
            }
        } finally {
            inStandby.set(false)
            reverseSendDeferred = null
            _snapshot.value = _snapshot.value.copy(canSendBack = false)
        }
    }

    private suspend fun sendManifestAndTransfer(
        input: DataInputStream,
        output: DataOutputStream,
        cipher: SessionCipher,
        hostIp: String?,
        sessionId: String,
        pairingToken: String,
        ownDeviceId: String,
        ownDeviceName: String,
        ownAvatarId: String,
        peerName: String,
        peerAvatar: String,
        transport: TransportType,
        filesToSend: List<ManifestFileItem>,
        completedIds: MutableSet<String>,
        isReconnect: Boolean,
        allowParallel: Boolean = true,
    ): Boolean {
        val useStreamHash = filesToSend.any { !ProtocolCodec.isValidSha256(it.sha256) }
        val manifest = TransferManifest(
            sessionId = sessionId,
            senderDeviceId = ownDeviceId,
            senderName = ownDeviceName,
            senderAvatarId = ownAvatarId,
            files = filesToSend,
            streamHash = useStreamHash,
        )
        synchronized(output) {
            sendEncrypted(
                output,
                cipher,
                ProtocolConstants.FRAME_MANIFEST,
                ProtocolCodec.encodeManifest(manifest).toByteArray(Charsets.UTF_8),
            )
        }
        _snapshot.value = _snapshot.value.copy(
            peerName = peerName,
            peerAvatarId = peerAvatar,
            status = if (isReconnect) TransferStatus.TRANSFERRING else TransferStatus.AWAITING_ACCEPT,
            message = if (isReconnect) "Resuming transfer with $peerName…" else "Waiting for $peerName to accept…",
        )

        val (respType, respEnc) = readFrameWhileRespectingPause(input)
        if (respType != ProtocolConstants.FRAME_MANIFEST_ACCEPT) {
            _snapshot.value = _snapshot.value.copy(
                status = TransferStatus.CANCELLED,
                canSendBack = false,
                message = "$peerName declined the transfer",
            )
            return false
        }

        val respObj = runCatching { JSONObject(String(cipher.decrypt(respEnc), Charsets.UTF_8)) }.getOrNull()
        val parallelPort = respObj?.optInt("parallel_port", 0) ?: 0
        val parallelLanes = respObj?.optInt("parallel_lanes", 1) ?: 1

        val parallelHostIp = hostIp?.takeIf { it.isNotBlank() }
        val useParallel = allowParallel &&
            parallelHostIp != null &&
            parallelPort in 1024..65535 &&
            parallelLanes >= 2 &&
            filesToSend.size >= 2

        if (useParallel) {
            val parallelSucceeded = runParallelSendPool(
                hostIp = parallelHostIp,
                parallelPort = parallelPort,
                lanes = parallelLanes.coerceAtMost(ProtocolConstants.PARALLEL_MAX_WORKERS),
                sessionId = sessionId,
                pairingToken = pairingToken,
                ownDeviceId = ownDeviceId,
                ownDeviceName = ownDeviceName,
                ownAvatarId = ownAvatarId,
                peerName = peerName,
                transport = transport,
                files = filesToSend,
                completedIds = completedIds,
            )
            if (parallelSucceeded) {
                synchronized(output) {
                    sendEncrypted(output, cipher, ProtocolConstants.FRAME_SESSION_DONE, "done".toByteArray())
                }
                finalizeSendSnapshot(filesToSend, completedIds, parallelLanes)
                return true
            }
        }

        sendFilesLoop(input, output, cipher, filesToSend, peerName, transport, completedIds)
        return true
    }

    private suspend fun handleIncomingManifestAndReceive(
        input: DataInputStream,
        output: DataOutputStream,
        cipher: SessionCipher,
        sessionId: String,
        pairingToken: String,
        ownDeviceId: String,
        ownDeviceName: String,
        ownAvatarId: String,
        peerName: String,
        peerAvatar: String,
        transport: TransportType,
        autoApproveReconnect: Boolean,
        completedFileIds: MutableSet<String>,
        onExpectedCount: (Int) -> Unit,
        allowParallel: Boolean = true,
    ): Boolean {
        val (mType, mEnc) = ProtocolCodec.readRawFrame(input)
        if (mType != ProtocolConstants.FRAME_MANIFEST) {
            throw IOException("Expected manifest frame, got $mType")
        }
        val manifestRaw = String(cipher.decrypt(mEnc), Charsets.UTF_8)
        val manifest = ProtocolCodec.decodeManifest(manifestRaw, expectedSessionId = sessionId)
            ?: throw IOException("Invalid or unauthorized transfer manifest")

        onExpectedCount(manifest.files.size)

        val availableBytes = availableStorageBytes()
        if (availableBytes in 1 until manifest.totalBytes) {
            synchronized(output) {
                sendEncrypted(output, cipher, ProtocolConstants.FRAME_MANIFEST_REJECT, "low_storage".toByteArray())
            }
            throw IOException("Not enough storage space to receive these files")
        }

        if (!manifest.streamHash && manifest.files.any { !ProtocolCodec.isValidSha256(it.sha256) }) {
            synchronized(output) {
                sendEncrypted(output, cipher, ProtocolConstants.FRAME_MANIFEST_REJECT, "missing_hash".toByteArray())
            }
            throw IOException("Rejected manifest missing valid SHA-256 checksums")
        }

        if (!autoApproveReconnect) {
            val fileStatuses = manifest.files.map {
                TransferFileStatus(it.id, it.name, it.sizeBytes, 0L, TransferStatus.AWAITING_ACCEPT)
            }
            val decision = CompletableDeferred<Boolean>()
            incomingDecisionDeferred = decision
            _snapshot.value = TransferSnapshot(
                direction = TransferDirection.RECEIVE,
                status = TransferStatus.AWAITING_ACCEPT,
                peerName = peerName,
                peerAvatarId = peerAvatar,
                transport = transport,
                files = fileStatuses,
                totalBytes = manifest.totalBytes,
                pendingIncomingManifest = manifest,
                message = "Incoming transfer from $peerName",
            )
            val accepted = decision.await()
            incomingDecisionDeferred = null
            if (!accepted || isCancelled.get()) {
                synchronized(output) {
                    sendEncrypted(output, cipher, ProtocolConstants.FRAME_MANIFEST_REJECT, "rejected".toByteArray())
                }
                _snapshot.value = _snapshot.value.copy(
                    status = TransferStatus.CANCELLED,
                    canSendBack = false,
                    pendingIncomingManifest = null,
                    message = "Incoming transfer rejected",
                )
                return false
            }
        }

        val eligibleForParallel = allowParallel &&
            manifest.files.size >= 2 &&
            manifest.files.all { it.sizeBytes <= ProtocolConstants.PARALLEL_SMALL_FILE_THRESHOLD_BYTES }

        var parallelServer: ServerSocket? = null
        var parallelLanes = 1
        if (eligibleForParallel) {
            parallelServer = runCatching {
                ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(0))
                    soTimeout = 6_000
                }
            }.getOrNull()
            if (parallelServer != null) {
                parallelServerSocket = parallelServer
                parallelLanes = minOf(ProtocolConstants.PARALLEL_MAX_WORKERS, manifest.files.size)
            }
        }

        val acceptPayload = JSONObject().apply {
            put("ok", true)
            if (parallelServer != null && parallelLanes >= 2) {
                put("parallel_port", parallelServer.localPort)
                put("parallel_lanes", parallelLanes)
            }
        }.toString()
        synchronized(output) {
            sendEncrypted(output, cipher, ProtocolConstants.FRAME_MANIFEST_ACCEPT, acceptPayload.toByteArray(Charsets.UTF_8))
        }

        if (parallelServer != null && parallelLanes >= 2) {
            val parallelOk = runParallelReceivePool(
                server = parallelServer,
                lanes = parallelLanes,
                sessionId = sessionId,
                pairingToken = pairingToken,
                ownDeviceId = ownDeviceId,
                ownDeviceName = ownDeviceName,
                ownAvatarId = ownAvatarId,
                manifest = manifest,
                peerName = peerName,
                transport = transport,
                completedFileIds = completedFileIds,
            )
            runCatching { parallelServer.close() }
            parallelServerSocket = null
            if (parallelOk) {
                // Consume sender's FRAME_SESSION_DONE on main socket
                runCatching { readFrameWhileRespectingPause(input) }
                finalizeReceiveSnapshot(manifest, parallelLanes)
                return true
            }
        }

        receiveFilesLoop(input, output, cipher, manifest, peerName, transport, completedFileIds)
        return true
    }

    private suspend fun runParallelSendPool(
        hostIp: String,
        parallelPort: Int,
        lanes: Int,
        sessionId: String,
        pairingToken: String,
        ownDeviceId: String,
        ownDeviceName: String,
        ownAvatarId: String,
        peerName: String,
        transport: TransportType,
        files: List<ManifestFileItem>,
        completedIds: MutableSet<String>,
    ): Boolean = coroutineScope {
        val nextIndex = AtomicInteger(0)
        val totalBytes = files.sumOf { it.sizeBytes }
        val cumulativeBytes = AtomicLong(0L)
        val statusMap = ConcurrentHashMap<Int, TransferFileStatus>().apply {
            files.forEachIndexed { idx, f ->
                put(idx, TransferFileStatus(f.id, f.name, f.sizeBytes, 0L, TransferStatus.TRANSFERRING))
            }
        }
        val progressTracker = ProgressTracker(totalBytes, cumulativeBytes, statusMap, onForegroundNeeded, "Sending batch ($lanes×)")

        _snapshot.value = _snapshot.value.copy(
            status = TransferStatus.TRANSFERRING,
            parallelWorkersActive = lanes,
            files = statusMap.toSortedList(),
            message = "Parallel batch active ($lanes lanes)",
        )

        val results = (0 until lanes).map { lane ->
            async(Dispatchers.IO) {
                val socket = runCatching {
                    Socket().apply {
                        connect(InetSocketAddress(hostIp, parallelPort), 5_000)
                        configureSocket(this)
                    }
                }.getOrNull() ?: return@async false

                socket.use { s ->
                    val input = DataInputStream(BufferedInputStream(s.getInputStream(), ProtocolConstants.DEFAULT_CHUNK_SIZE))
                    val output = DataOutputStream(BufferedOutputStream(s.getOutputStream(), ProtocolConstants.DEFAULT_CHUNK_SIZE))
                    val (cipher, _, _) = performClientHandshake(
                        input = input,
                        output = output,
                        sessionId = sessionId,
                        pairingToken = pairingToken,
                        ownDeviceId = ownDeviceId,
                        ownDeviceName = ownDeviceName,
                        ownAvatarId = ownAvatarId,
                        clientRole = "worker_c_$lane",
                        serverRole = "worker_s_$lane",
                        helloFrameType = ProtocolConstants.FRAME_WORKER_HELLO,
                        ackFrameType = ProtocolConstants.FRAME_WORKER_ACK,
                    )
                    val plainBuf = ByteArray(ProtocolConstants.DEFAULT_CHUNK_SIZE)
                    val encBuf = ByteArray(ProtocolConstants.DEFAULT_CHUNK_SIZE + 64)
                    while (!isCancelled.get()) {
                        val idx = nextIndex.getAndIncrement()
                        if (idx >= files.size) break
                        val file = files[idx]
                        val verified = sendOneFile(
                            input = input,
                            output = output,
                            cipher = cipher,
                            file = file,
                            index = idx,
                            plainBuf = plainBuf,
                            encBuf = encBuf,
                            peerName = peerName,
                            transport = transport,
                            onBytesDelta = { delta, fileBytes ->
                                progressTracker.report(idx, fileBytes, delta, _snapshot)
                            },
                            onStatusUpdate = { st ->
                                statusMap[idx] = st
                                _snapshot.value = _snapshot.value.copy(files = statusMap.toSortedList())
                            },
                        )
                        if (verified) completedIds.add(file.id)
                    }
                    synchronized(output) {
                        sendEncrypted(output, cipher, ProtocolConstants.FRAME_SESSION_DONE, "done".toByteArray())
                    }
                    true
                }
            }
        }.awaitAll()

        results.all { it }
    }

    private suspend fun runParallelReceivePool(
        server: ServerSocket,
        lanes: Int,
        sessionId: String,
        pairingToken: String,
        ownDeviceId: String,
        ownDeviceName: String,
        ownAvatarId: String,
        manifest: TransferManifest,
        peerName: String,
        transport: TransportType,
        completedFileIds: MutableSet<String>,
    ): Boolean = coroutineScope {
        val fileById = manifest.files.withIndex().associate { (idx, f) -> f.id to (idx to f) }
        val totalBytes = manifest.totalBytes
        val cumulativeBytes = AtomicLong(0L)
        val statusMap = ConcurrentHashMap<Int, TransferFileStatus>().apply {
            manifest.files.forEachIndexed { idx, f ->
                put(idx, TransferFileStatus(f.id, f.name, f.sizeBytes, 0L, TransferStatus.TRANSFERRING))
            }
        }
        val progressTracker = ProgressTracker(totalBytes, cumulativeBytes, statusMap, onForegroundNeeded, "Receiving batch ($lanes×)")

        _snapshot.value = _snapshot.value.copy(
            status = TransferStatus.TRANSFERRING,
            pendingIncomingManifest = null,
            parallelWorkersActive = lanes,
            files = statusMap.toSortedList(),
            message = "Parallel receive active ($lanes lanes)",
        )

        val acceptedSockets = mutableListOf<Socket>()
        for (i in 0 until lanes) {
            val s = runCatching { server.accept() }.getOrNull() ?: break
            configureSocket(s)
            acceptedSockets.add(s)
        }
        runCatching { server.close() }
        if (acceptedSockets.isEmpty()) return@coroutineScope false

        val jobs = acceptedSockets.mapIndexed { lane, socket ->
            async(Dispatchers.IO) {
                socket.use { s ->
                    val input = DataInputStream(BufferedInputStream(s.getInputStream(), ProtocolConstants.DEFAULT_CHUNK_SIZE))
                    val output = DataOutputStream(BufferedOutputStream(s.getOutputStream(), ProtocolConstants.DEFAULT_CHUNK_SIZE))
                    val (cipher, _, _) = performServerHandshake(
                        input = input,
                        output = output,
                        sessionId = sessionId,
                        pairingToken = pairingToken,
                        ownDeviceId = ownDeviceId,
                        ownDeviceName = ownDeviceName,
                        ownAvatarId = ownAvatarId,
                        clientRole = "worker_c_$lane",
                        serverRole = "worker_s_$lane",
                        helloFrameType = ProtocolConstants.FRAME_WORKER_HELLO,
                        ackFrameType = ProtocolConstants.FRAME_WORKER_ACK,
                    )
                    val encBuf = ByteArray(ProtocolConstants.DEFAULT_CHUNK_SIZE + 128)
                    val plainBuf = ByteArray(ProtocolConstants.DEFAULT_CHUNK_SIZE + 128)
                    while (!isCancelled.get()) {
                        val (sType, sEnc) = readFrameWhileRespectingPause(input)
                        if (sType == ProtocolConstants.FRAME_SESSION_DONE) break
                        if (sType != ProtocolConstants.FRAME_FILE_START) {
                            throw IOException("Expected worker FILE_START, got $sType")
                        }
                        val meta = JSONObject(String(cipher.decrypt(sEnc), Charsets.UTF_8))
                        val entry = fileById[meta.optString("id")] ?: throw IOException("Unknown worker file ID")
                        val (idx, file) = entry
                        val verified = receiveOneFile(
                            input = input,
                            output = output,
                            cipher = cipher,
                            file = file,
                            encBuf = encBuf,
                            plainBuf = plainBuf,
                            peerName = peerName,
                            transport = transport,
                            onBytesDelta = { delta, fileBytes ->
                                progressTracker.report(idx, fileBytes, delta, _snapshot)
                            },
                            onStatusUpdate = { st ->
                                statusMap[idx] = st
                                _snapshot.value = _snapshot.value.copy(files = statusMap.toSortedList())
                            },
                        )
                        if (verified) completedFileIds.add(file.id)
                    }
                    true
                }
            }
        }
        jobs.awaitAll().all { it }
    }

    private suspend fun sendFilesLoop(
        input: DataInputStream,
        output: DataOutputStream,
        cipher: SessionCipher,
        files: List<ManifestFileItem>,
        peerName: String,
        transport: TransportType,
        completedIds: MutableSet<String>,
    ) {
        val plainBuf = ByteArray(ProtocolConstants.DEFAULT_CHUNK_SIZE)
        val encBuf = ByteArray(ProtocolConstants.DEFAULT_CHUNK_SIZE + 64)
        val totalBytes = files.sumOf { it.sizeBytes }
        val cumulativeBytes = AtomicLong(0L)
        val statusMap = ConcurrentHashMap<Int, TransferFileStatus>().apply {
            files.forEachIndexed { idx, f ->
                put(idx, TransferFileStatus(f.id, f.name, f.sizeBytes, 0L, TransferStatus.TRANSFERRING))
            }
        }
        val progressTracker = ProgressTracker(totalBytes, cumulativeBytes, statusMap, onForegroundNeeded, "Sending")

        _snapshot.value = _snapshot.value.copy(
            status = TransferStatus.TRANSFERRING,
            parallelWorkersActive = 1,
            files = statusMap.toSortedList(),
            message = "High-speed encrypted link active",
        )

        for ((index, file) in files.withIndex()) {
            checkCancelled()
            val verified = sendOneFile(
                input = input,
                output = output,
                cipher = cipher,
                file = file,
                index = index,
                plainBuf = plainBuf,
                encBuf = encBuf,
                peerName = peerName,
                transport = transport,
                onBytesDelta = { delta, fileBytes ->
                    progressTracker.report(index, fileBytes, delta, _snapshot)
                },
                onStatusUpdate = { st ->
                    statusMap[index] = st
                    _snapshot.value = _snapshot.value.copy(files = statusMap.toSortedList(), currentFileIndex = index)
                },
            )
            if (verified) completedIds.add(file.id)
        }

        synchronized(output) {
            sendEncrypted(output, cipher, ProtocolConstants.FRAME_SESSION_DONE, "done".toByteArray())
        }
        finalizeSendSnapshot(files, completedIds, 1)
    }

    private suspend fun sendOneFile(
        input: DataInputStream,
        output: DataOutputStream,
        cipher: SessionCipher,
        file: ManifestFileItem,
        index: Int,
        plainBuf: ByteArray,
        encBuf: ByteArray,
        peerName: String,
        transport: TransportType,
        onBytesDelta: (delta: Long, fileBytes: Long) -> Unit,
        onStatusUpdate: (TransferFileStatus) -> Unit,
    ): Boolean {
        val startJson = JSONObject().apply {
            put("id", file.id)
            put("name", file.name)
            put("size", file.sizeBytes)
        }.toString()
        synchronized(output) {
            sendEncrypted(output, cipher, ProtocolConstants.FRAME_FILE_START, startJson.toByteArray(Charsets.UTF_8))
        }

        val (resumeType, resumeEnc) = readFrameWhileRespectingPause(input)
        if (resumeType == ProtocolConstants.FRAME_CANCEL) {
            throw IOException("Cancelled by receiver")
        }
        val resumeOffset = if (resumeType == ProtocolConstants.FRAME_FILE_RESUME) {
            val obj = JSONObject(String(cipher.decrypt(resumeEnc), Charsets.UTF_8))
            obj.optLong("offset", 0L).coerceIn(0L, file.sizeBytes)
        } else 0L

        var fileSent = resumeOffset
        if (resumeOffset > 0L) onBytesDelta(resumeOffset, resumeOffset)

        val staticValidHash = ProtocolCodec.isValidSha256(file.sha256)
        val digest = if (!staticValidHash) MessageDigest.getInstance("SHA-256") else null

        openSourceStream(file).use { rawIn ->
            if (resumeOffset > 0L) {
                if (digest != null) hashPrefix(rawIn, resumeOffset, plainBuf, digest)
                else skipFully(rawIn, resumeOffset)
            }
            while (fileSent < file.sizeBytes) {
                checkCancelled()
                while (isPaused.get() || isPeerPaused.get()) {
                    checkCancelled()
                    delay(100)
                }
                val remainingForFile = file.sizeBytes - fileSent
                val maxRead = minOf(plainBuf.size.toLong(), remainingForFile).toInt()
                val read = rawIn.read(plainBuf, 0, maxRead)
                if (read <= 0) break
                digest?.update(plainBuf, 0, read)
                val encLen = cipher.encryptInto(plainBuf, 0, read, encBuf)
                synchronized(output) {
                    ProtocolCodec.writeRawFrameSlice(output, ProtocolConstants.FRAME_FILE_CHUNK, encBuf, 0, encLen)
                }
                fileSent += read
                onBytesDelta(read.toLong(), fileSent)
            }
        }

        val finalSha = if (digest != null) digest.digest().toHex() else file.sha256.lowercase()
        synchronized(output) {
            sendEncrypted(output, cipher, ProtocolConstants.FRAME_FILE_DONE, finalSha.toByteArray(Charsets.UTF_8))
        }
        onStatusUpdate(TransferFileStatus(file.id, file.name, file.sizeBytes, file.sizeBytes, TransferStatus.VERIFYING))

        val (ackType, ackEnc) = readFrameWhileRespectingPause(input)
        val verified = if (ackType == ProtocolConstants.FRAME_FILE_ACK) {
            val ackJson = JSONObject(String(cipher.decrypt(ackEnc), Charsets.UTF_8))
            ackJson.optBoolean("verified", false)
        } else false

        onStatusUpdate(
            TransferFileStatus(
                fileId = file.id,
                name = file.name,
                sizeBytes = file.sizeBytes,
                bytesTransferred = file.sizeBytes,
                status = if (verified) TransferStatus.COMPLETED else TransferStatus.FAILED,
                verifiedSha256 = verified,
                error = if (verified) null else "Integrity check failed",
            )
        )
        onRecordSaved(
            CompletedTransferRecord(
                fileName = file.name,
                sizeBytes = file.sizeBytes,
                mimeType = file.mimeType,
                direction = TransferDirection.SEND,
                peerName = peerName,
                transport = transport,
                sha256 = finalSha,
                verified = verified,
                savedPath = file.localPath ?: file.sourceUri,
            )
        )
        return verified
    }

    private suspend fun receiveFilesLoop(
        input: DataInputStream,
        output: DataOutputStream,
        cipher: SessionCipher,
        manifest: TransferManifest,
        peerName: String,
        transport: TransportType,
        completedFileIds: MutableSet<String>,
    ) {
        val encBuf = ByteArray(ProtocolConstants.DEFAULT_CHUNK_SIZE + 128)
        val plainBuf = ByteArray(ProtocolConstants.DEFAULT_CHUNK_SIZE + 128)
        val totalBytes = manifest.totalBytes
        val cumulativeBytes = AtomicLong(0L)
        val statusMap = ConcurrentHashMap<Int, TransferFileStatus>().apply {
            manifest.files.forEachIndexed { idx, f ->
                put(idx, TransferFileStatus(f.id, f.name, f.sizeBytes, 0L, TransferStatus.TRANSFERRING))
            }
        }
        val progressTracker = ProgressTracker(totalBytes, cumulativeBytes, statusMap, onForegroundNeeded, "Receiving")

        _snapshot.value = _snapshot.value.copy(
            status = TransferStatus.TRANSFERRING,
            pendingIncomingManifest = null,
            parallelWorkersActive = 1,
            files = statusMap.toSortedList(),
            message = "Receiving at full Wi-Fi speed…",
        )

        for ((index, file) in manifest.files.withIndex()) {
            checkCancelled()
            val (sType, _) = readFrameWhileRespectingPause(input)
            if (sType != ProtocolConstants.FRAME_FILE_START) {
                throw IOException("Expected FILE_START, got $sType")
            }
            val verified = receiveOneFile(
                input = input,
                output = output,
                cipher = cipher,
                file = file,
                encBuf = encBuf,
                plainBuf = plainBuf,
                peerName = peerName,
                transport = transport,
                onBytesDelta = { delta, fileBytes ->
                    progressTracker.report(index, fileBytes, delta, _snapshot)
                },
                onStatusUpdate = { st ->
                    statusMap[index] = st
                    _snapshot.value = _snapshot.value.copy(files = statusMap.toSortedList(), currentFileIndex = index)
                },
            )
            if (verified) completedFileIds.add(file.id)
        }

        finalizeReceiveSnapshot(manifest, 1)
    }

    private suspend fun receiveOneFile(
        input: DataInputStream,
        output: DataOutputStream,
        cipher: SessionCipher,
        file: ManifestFileItem,
        encBuf: ByteArray,
        plainBuf: ByteArray,
        peerName: String,
        transport: TransportType,
        onBytesDelta: (delta: Long, fileBytes: Long) -> Unit,
        onStatusUpdate: (TransferFileStatus) -> Unit,
    ): Boolean {
        val canonicalPartialRoot = partialDir.canonicalPath + File.separator
        val safeName = ProtocolCodec.sanitizeFileName(file.name)
        val hashKeySeed = if (ProtocolCodec.isValidSha256(file.sha256)) {
            file.sha256.take(16)
        } else {
            "${file.id}_${file.sizeBytes}"
        }
        val safeKey = ProtocolCodec.sanitizeIdentifier(hashKeySeed, 24)
        val partFile = File(partialDir, "${safeKey}_${safeName}${ProtocolConstants.PARTIAL_SUFFIX}")
        if (!partFile.canonicalPath.startsWith(canonicalPartialRoot)) {
            throw IOException("Rejected unsafe target file path")
        }

        val existingOffset = if (partFile.exists() && partFile.length() in 1 until file.sizeBytes) {
            partFile.length()
        } else {
            if (partFile.exists()) partFile.delete()
            0L
        }

        val resumePayload = JSONObject().apply { put("offset", existingOffset) }.toString()
        synchronized(output) {
            sendEncrypted(output, cipher, ProtocolConstants.FRAME_FILE_RESUME, resumePayload.toByteArray(Charsets.UTF_8))
        }

        var receivedForFile = existingOffset
        if (existingOffset > 0L) onBytesDelta(existingOffset, existingOffset)

        var expectedDoneSha = ""
        val digest = MessageDigest.getInstance("SHA-256")
        if (existingOffset > 0L) {
            FileInputStream(partFile).use { existingIn ->
                hashPrefix(existingIn, existingOffset, plainBuf, digest)
            }
        }

        // Stream fresh API 29+ files straight into pending MediaStore.Downloads (zero extra disk copy!)
        var directMediaUri: Uri? = null
        val rawOut: OutputStream = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && existingOffset == 0L) {
            val uniqueName = makeUniqueFileName(safeName)
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, uniqueName)
                put(MediaStore.Downloads.MIME_TYPE, file.mimeType.ifBlank { "application/octet-stream" })
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/${ProtocolConstants.RECEIVED_SUBDIR}")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = runCatching { resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) }.getOrNull()
            val os = uri?.let { runCatching { resolver.openOutputStream(it) }.getOrNull() }
            if (uri != null && os != null) {
                directMediaUri = uri
                os
            } else {
                if (uri != null) runCatching { resolver.delete(uri, null, null) }
                FileOutputStream(partFile, false)
            }
        } else {
            FileOutputStream(partFile, existingOffset > 0L)
        }

        var completedNormally = false
        try {
            BufferedOutputStream(rawOut, ProtocolConstants.DEFAULT_CHUNK_SIZE).use { bufOut ->
                while (true) {
                    checkCancelled()
                    val (fType, fLen) = readFrameIntoWhileRespectingPause(input, encBuf)
                    when (fType) {
                        ProtocolConstants.FRAME_PAUSE -> {
                            isPeerPaused.set(true)
                            _snapshot.value = _snapshot.value.copy(
                                status = TransferStatus.PAUSED,
                                speedBytesPerSec = 0L,
                                etaSeconds = 0L,
                                message = "Paused by $peerName",
                            )
                        }
                        ProtocolConstants.FRAME_RESUME -> {
                            isPeerPaused.set(false)
                            if (!isPaused.get()) {
                                _snapshot.value = _snapshot.value.copy(
                                    status = TransferStatus.TRANSFERRING,
                                    message = "Receiving at full Wi-Fi speed…",
                                )
                            }
                        }
                        ProtocolConstants.FRAME_FILE_CHUNK -> {
                            val plainLen = cipher.decryptInto(encBuf, 0, fLen, plainBuf)
                            if (receivedForFile + plainLen > file.sizeBytes) {
                                throw IOException("Sender exceeded declared file size limit")
                            }
                            bufOut.write(plainBuf, 0, plainLen)
                            digest.update(plainBuf, 0, plainLen)
                            receivedForFile += plainLen
                            onBytesDelta(plainLen.toLong(), receivedForFile)
                        }
                        ProtocolConstants.FRAME_FILE_DONE -> {
                            val donePlain = cipher.decryptInto(encBuf, 0, fLen, plainBuf)
                            expectedDoneSha = String(plainBuf, 0, donePlain, Charsets.UTF_8).trim().lowercase()
                            completedNormally = true
                            break
                        }
                        ProtocolConstants.FRAME_CANCEL -> {
                            throw IOException("Sender cancelled transfer")
                        }
                        else -> throw IOException("Unexpected frame type: $fType")
                    }
                }
                bufOut.flush()
            }
        } catch (e: Exception) {
            if (directMediaUri != null) {
                runCatching { context.contentResolver.delete(directMediaUri, null, null) }
            } else if (!completedNormally && e is IOException && e.message?.contains("exceeded") == true) {
                runCatching { partFile.delete() }
            }
            throw e
        }

        val actualSha = digest.digest().toHex()
        val manifestHashValid = !ProtocolCodec.isValidSha256(file.sha256) || actualSha == file.sha256.lowercase()
        val matches = receivedForFile == file.sizeBytes &&
            ProtocolCodec.isValidSha256(expectedDoneSha) &&
            actualSha == expectedDoneSha &&
            manifestHashValid

        val savedPath = if (matches) {
            if (directMediaUri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val publish = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                context.contentResolver.update(directMediaUri, publish, null, null)
                directMediaUri.toString()
            } else {
                finalizeReceivedFile(partFile, safeName, file.mimeType)
            }
        } else {
            if (directMediaUri != null) {
                runCatching { context.contentResolver.delete(directMediaUri, null, null) }
            } else {
                partFile.delete()
            }
            null
        }

        val ack = JSONObject().apply {
            put("verified", matches)
            put("sha256", actualSha)
        }.toString()
        synchronized(output) {
            sendEncrypted(output, cipher, ProtocolConstants.FRAME_FILE_ACK, ack.toByteArray(Charsets.UTF_8))
        }

        onStatusUpdate(
            TransferFileStatus(
                fileId = file.id,
                name = safeName,
                sizeBytes = file.sizeBytes,
                bytesTransferred = file.sizeBytes,
                status = if (matches) TransferStatus.COMPLETED else TransferStatus.FAILED,
                verifiedSha256 = matches,
                savedPath = savedPath,
                error = if (matches) null else "SHA-256 verification failed",
            )
        )
        onRecordSaved(
            CompletedTransferRecord(
                fileName = safeName,
                sizeBytes = file.sizeBytes,
                mimeType = file.mimeType,
                direction = TransferDirection.RECEIVE,
                peerName = peerName,
                transport = transport,
                sha256 = actualSha,
                verified = matches,
                savedPath = savedPath,
            )
        )
        return matches
    }

    private fun finalizeSendSnapshot(
        files: List<ManifestFileItem>,
        completedIds: Set<String>,
        lanes: Int,
    ) {
        val allVerified = files.all { it.id in completedIds }
        _snapshot.value = _snapshot.value.copy(
            status = if (allVerified) TransferStatus.COMPLETED else TransferStatus.FAILED,
            transferredBytes = _snapshot.value.totalBytes,
            speedBytesPerSec = 0L,
            etaSeconds = 0L,
            parallelWorkersActive = lanes,
            canSendBack = true,
            message = if (allVerified) {
                if (lanes > 1) "Sent in $lanes× parallel & SHA-256 verified" else "All files sent & SHA-256 verified"
            } else "Some files failed verification",
        )
    }

    private fun finalizeReceiveSnapshot(manifest: TransferManifest, lanes: Int) {
        val allOk = _snapshot.value.files.all { it.verifiedSha256 }
        _snapshot.value = _snapshot.value.copy(
            status = if (allOk) TransferStatus.COMPLETED else TransferStatus.FAILED,
            transferredBytes = manifest.totalBytes,
            speedBytesPerSec = 0L,
            etaSeconds = 0L,
            parallelWorkersActive = lanes,
            canSendBack = true,
            message = if (allOk) {
                if (lanes > 1) "Received in $lanes× parallel & verified" else "Saved to Downloads/SUiiShare & verified"
            } else "Verification failed for one or more files",
        )
    }

    private suspend fun readFrameWhileRespectingPause(input: DataInputStream): Pair<Byte, ByteArray> {
        while (true) {
            checkCancelled()
            try {
                return ProtocolCodec.readRawFrame(input)
            } catch (e: SocketTimeoutException) {
                if (isPaused.get() || isPeerPaused.get()) {
                    delay(100)
                    continue
                }
                throw e
            }
        }
    }

    private suspend fun readFrameIntoWhileRespectingPause(
        input: DataInputStream,
        reusableBuf: ByteArray,
    ): Pair<Byte, Int> {
        while (true) {
            checkCancelled()
            try {
                return ProtocolCodec.readRawFrameInto(input, reusableBuf)
            } catch (e: SocketTimeoutException) {
                if (isPaused.get() || isPeerPaused.get()) {
                    delay(100)
                    continue
                }
                throw e
            }
        }
    }

    private fun finalizeReceivedFile(partFile: File, safeName: String, mimeType: String): String {
        val uniqueName = makeUniqueFileName(safeName)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, uniqueName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType.ifBlank { "application/octet-stream" })
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/${ProtocolConstants.RECEIVED_SUBDIR}")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                try {
                    val outStream = resolver.openOutputStream(uri)
                        ?: throw IOException("MediaStore output stream unavailable")
                    outStream.use { out ->
                        FileInputStream(partFile).use { input ->
                            val buf = ByteArray(ProtocolConstants.DEFAULT_CHUNK_SIZE)
                            while (true) {
                                val r = input.read(buf)
                                if (r <= 0) break
                                out.write(buf, 0, r)
                            }
                        }
                    }
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                    partFile.delete()
                    return uri.toString()
                } catch (_: Exception) {
                    runCatching { resolver.delete(uri, null, null) }
                }
            }
        }
        val targetDir = File(
            context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir,
            ProtocolConstants.RECEIVED_SUBDIR,
        ).apply { if (!exists()) mkdirs() }
        val dest = File(targetDir, uniqueName)
        if (!dest.canonicalPath.startsWith(targetDir.canonicalPath + File.separator)) {
            throw IOException("Rejected unsafe destination path")
        }
        if (!partFile.renameTo(dest)) {
            partFile.copyTo(dest, overwrite = true)
            partFile.delete()
        }
        return dest.absolutePath
    }

    private fun makeUniqueFileName(baseName: String): String {
        val targetDir = File(
            context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir,
            ProtocolConstants.RECEIVED_SUBDIR,
        )
        val dot = baseName.lastIndexOf('.')
        val stem = if (dot > 0) baseName.substring(0, dot) else baseName
        val ext = if (dot > 0) baseName.substring(dot) else ""
        if (!File(targetDir, baseName).exists()) return baseName
        var attempt = 1
        while (attempt <= 999) {
            val candidate = "${stem}_$attempt$ext"
            if (!File(targetDir, candidate).exists()) return candidate
            attempt++
        }
        return "${stem}_${System.currentTimeMillis()}$ext"
    }

    private fun availableStorageBytes(): Long = runCatching {
        StatFs(Environment.getDataDirectory().path).availableBytes
    }.getOrDefault(0L)

    private fun performServerHandshake(
        input: DataInputStream,
        output: DataOutputStream,
        sessionId: String,
        pairingToken: String,
        ownDeviceId: String,
        ownDeviceName: String,
        ownAvatarId: String,
        clientRole: String,
        serverRole: String,
        helloFrameType: Byte = ProtocolConstants.FRAME_HELLO,
        ackFrameType: Byte = ProtocolConstants.FRAME_HELLO_ACK,
    ): Triple<SessionCipher, String, String> {
        val (type, raw) = ProtocolCodec.readRawFrame(input)
        if (type != helloFrameType) throw IOException("Protocol mismatch on handshake")
        val hello = JSONObject(String(raw, Charsets.UTF_8))
        if (hello.optInt("v") != ProtocolConstants.PROTOCOL_VERSION) throw IOException("Unsupported protocol version")
        if (hello.optString("sid") != sessionId) throw IOException("Unauthorized session ID")

        val peerPubBytes = decodeB64(hello.getString("pub"))
        val peerName = ProtocolCodec.sanitizeDisplayText(hello.optString("dn", "Sender"), 32)
        val peerAvatar = hello.optString("av", "pilot").takeIf { it in setOf("pilot", "spark", "wave") } ?: "pilot"
        val peerProof = decodeB64(hello.getString("proof"))

        val ownKp = CryptoHelper.generateEcdhKeyPair()
        val shared = CryptoHelper.deriveSharedSecret(ownKp, peerPubBytes)
        try {
            val expectedClientProof = CryptoHelper.computeAuthProof(pairingToken, sessionId, peerPubBytes, clientRole)
            if (!CryptoHelper.constantTimeEquals(peerProof, expectedClientProof)) {
                throw IOException("Unauthorized peer rejected")
            }

            val serverProof = CryptoHelper.computeAuthProof(pairingToken, sessionId, shared, serverRole)
            val ack = JSONObject().apply {
                put("v", ProtocolConstants.PROTOCOL_VERSION)
                put("sid", sessionId)
                put("did", ProtocolCodec.sanitizeIdentifier(ownDeviceId, 32))
                put("dn", ProtocolCodec.sanitizeDisplayText(ownDeviceName, 32))
                put("av", ownAvatarId)
                put("pub", encodeB64(ownKp.public.encoded))
                put("proof", encodeB64(serverProof))
            }.toString().toByteArray(Charsets.UTF_8)
            ProtocolCodec.writeRawFrame(output, ackFrameType, ack)

            val cipher = CryptoHelper.deriveSessionCipher(shared, pairingToken, sessionId, isInitiator = false)
            return Triple(cipher, peerName, peerAvatar)
        } finally {
            Arrays.fill(shared, 0.toByte())
        }
    }

    private fun performClientHandshake(
        input: DataInputStream,
        output: DataOutputStream,
        sessionId: String,
        pairingToken: String,
        ownDeviceId: String,
        ownDeviceName: String,
        ownAvatarId: String,
        clientRole: String,
        serverRole: String,
        helloFrameType: Byte = ProtocolConstants.FRAME_HELLO,
        ackFrameType: Byte = ProtocolConstants.FRAME_HELLO_ACK,
    ): Triple<SessionCipher, String, String> {
        val ownKp = CryptoHelper.generateEcdhKeyPair()
        val initProof = CryptoHelper.computeAuthProof(pairingToken, sessionId, ownKp.public.encoded, clientRole)
        val hello = JSONObject().apply {
            put("v", ProtocolConstants.PROTOCOL_VERSION)
            put("sid", sessionId)
            put("did", ProtocolCodec.sanitizeIdentifier(ownDeviceId, 32))
            put("dn", ProtocolCodec.sanitizeDisplayText(ownDeviceName, 32))
            put("av", ownAvatarId)
            put("pub", encodeB64(ownKp.public.encoded))
            put("proof", encodeB64(initProof))
        }.toString().toByteArray(Charsets.UTF_8)
        ProtocolCodec.writeRawFrame(output, helloFrameType, hello)

        val (ackType, ackRaw) = ProtocolCodec.readRawFrame(input)
        if (ackType != ackFrameType) {
            throw IOException("Receiver rejected handshake")
        }
        val ack = JSONObject(String(ackRaw, Charsets.UTF_8))
        val serverPubBytes = decodeB64(ack.getString("pub"))
        val serverProof = decodeB64(ack.getString("proof"))
        val shared = CryptoHelper.deriveSharedSecret(ownKp, serverPubBytes)
        try {
            val expectedServerProof = CryptoHelper.computeAuthProof(pairingToken, sessionId, shared, serverRole)
            if (!CryptoHelper.constantTimeEquals(serverProof, expectedServerProof)) {
                throw IOException("Receiver authentication failed")
            }
            val cipher = CryptoHelper.deriveSessionCipher(shared, pairingToken, sessionId, isInitiator = true)
            val peerName = ProtocolCodec.sanitizeDisplayText(ack.optString("dn", "Receiver"), 32)
            val peerAvatar = ack.optString("av", "pilot").takeIf { it in setOf("pilot", "spark", "wave") } ?: "pilot"
            return Triple(cipher, peerName, peerAvatar)
        } finally {
            Arrays.fill(shared, 0.toByte())
        }
    }

    private fun openSourceStream(item: ManifestFileItem): InputStream {
        item.localPath?.let { path ->
            val file = File(path)
            if (file.exists() && file.canRead()) return FileInputStream(file)
        }
        item.sourceUri?.let { uriStr ->
            val uri = Uri.parse(uriStr)
            if (uri.scheme == "content") {
                val stream = context.contentResolver.openInputStream(uri)
                if (stream != null) return stream
            }
        }
        throw IOException("Cannot read file: ${item.name}")
    }

    private suspend fun connectWithRetry(hostIp: String, port: Int): Socket {
        var lastError: Exception? = null
        repeat(ProtocolConstants.MAX_RETRY_ATTEMPTS) { attempt ->
            checkCancelled()
            try {
                val socket = Socket()
                socket.connect(InetSocketAddress(hostIp, port), ProtocolConstants.SOCKET_CONNECT_TIMEOUT_MS)
                return socket
            } catch (e: Exception) {
                lastError = e
                delay(450L * (attempt + 1))
            }
        }
        throw lastError ?: IOException("Unable to reach $hostIp:$port")
    }

    private fun configureSocket(socket: Socket) {
        socket.tcpNoDelay = true
        socket.soTimeout = ProtocolConstants.SOCKET_READ_TIMEOUT_MS
        runCatching {
            socket.sendBufferSize = ProtocolConstants.SOCKET_BUFFER_SIZE
            socket.receiveBufferSize = ProtocolConstants.SOCKET_BUFFER_SIZE
        }
    }

    private fun sendEncrypted(out: DataOutputStream, cipher: SessionCipher, type: Byte, plain: ByteArray) {
        ProtocolCodec.writeRawFrame(out, type, cipher.encrypt(plain))
    }

    private fun hashPrefix(stream: InputStream, bytesToHash: Long, scratch: ByteArray, digest: MessageDigest) {
        var remaining = bytesToHash
        while (remaining > 0L) {
            val maxRead = minOf(scratch.size.toLong(), remaining).toInt()
            val read = stream.read(scratch, 0, maxRead)
            if (read <= 0) break
            digest.update(scratch, 0, read)
            remaining -= read
        }
    }

    private fun skipFully(stream: InputStream, bytesToSkip: Long) {
        var remaining = bytesToSkip
        while (remaining > 0L) {
            val skipped = stream.skip(remaining)
            if (skipped > 0) {
                remaining -= skipped
            } else {
                if (stream.read() == -1) break
                remaining--
            }
        }
    }

    private fun checkCancelled() {
        if (isCancelled.get()) throw CancellationException("Transfer cancelled by user")
    }

    private fun encodeB64(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)
    private fun decodeB64(str: String): ByteArray = Base64.decode(str, Base64.NO_WRAP)

    private fun ConcurrentHashMap<Int, TransferFileStatus>.toSortedList(): List<TransferFileStatus> =
        entries.sortedBy { it.key }.map { it.value }

    private class ProgressTracker(
        private val totalBytes: Long,
        private val cumulativeBytes: AtomicLong,
        private val statusMap: ConcurrentHashMap<Int, TransferFileStatus>,
        private val onForegroundNeeded: (active: Boolean, title: String, detail: String, progress: Int) -> Unit,
        private val label: String,
    ) {
        private val lastEmitMs = AtomicLong(System.currentTimeMillis())
        private val lastNotifyMs = AtomicLong(0L)
        private val windowBytes = AtomicLong(0L)
        @Volatile
        private var smoothedSpeed = 0.0

        @Synchronized
        fun report(
            fileIndex: Int,
            fileBytes: Long,
            delta: Long,
            snapshotFlow: MutableStateFlow<TransferSnapshot>,
        ) {
            val total = cumulativeBytes.addAndGet(delta)
            windowBytes.addAndGet(delta)
            val current = statusMap[fileIndex]
            if (current != null) {
                statusMap[fileIndex] = current.copy(bytesTransferred = fileBytes)
            }
            val now = System.currentTimeMillis()
            val prevEmit = lastEmitMs.get()
            val elapsed = now - prevEmit
            if (elapsed >= ProtocolConstants.UI_PROGRESS_INTERVAL_MS || total >= totalBytes) {
                val wb = windowBytes.getAndSet(0L)
                val instant = if (elapsed > 0L) (wb * 1000.0) / elapsed else smoothedSpeed
                smoothedSpeed = if (smoothedSpeed == 0.0) instant else (smoothedSpeed * 0.65 + instant * 0.35)
                lastEmitMs.set(now)
                val speed = smoothedSpeed.toLong()
                val remaining = (totalBytes - total).coerceAtLeast(0L)
                val eta = if (speed > 0L) remaining / speed else 0L
                snapshotFlow.value = snapshotFlow.value.copy(
                    files = statusMap.entries.sortedBy { it.key }.map { it.value },
                    transferredBytes = total,
                    speedBytesPerSec = speed,
                    etaSeconds = eta,
                )
                if (now - lastNotifyMs.get() >= ProtocolConstants.NOTIFICATION_PROGRESS_INTERVAL_MS || total >= totalBytes) {
                    lastNotifyMs.set(now)
                    val pct = if (totalBytes > 0L) ((total * 100L) / totalBytes).toInt() else 100
                    onForegroundNeeded(true, "$label • $pct%", "${statusMap.size} file(s)", pct)
                }
            }
        }
    }
}
