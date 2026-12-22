package com.example.ui.viewmodel

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.Immutable
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.local.ProfileStore
import com.example.data.local.SuiiDatabase
import com.example.data.local.TransferHistoryEntity
import com.example.data.local.UserProfile
import com.example.data.media.InstalledAppItem
import com.example.data.media.LocalMediaItem
import com.example.data.media.LocalMediaRepository
import com.example.data.media.SendCategory
import com.example.data.media.StorageBreakdown
import com.example.network.BlePeerHint
import com.example.network.OfflineConnectionManager
import com.example.protocol.ConnectionUiState
import com.example.protocol.ManifestFileItem
import com.example.protocol.PeerDevice
import com.example.protocol.ProtocolCodec
import com.example.protocol.ProtocolConstants
import com.example.protocol.QrPairingPayload
import com.example.protocol.TransferEngine
import com.example.protocol.TransferSnapshot
import com.example.protocol.TransportType
import com.example.service.TransferForegroundService
import com.example.util.FormatUtils
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@Immutable
data class MediaLibraryState(
    val isLoading: Boolean = false,
    val videos: List<LocalMediaItem> = emptyList(),
    val photos: List<LocalMediaItem> = emptyList(),
    val music: List<LocalMediaItem> = emptyList(),
    val files: List<LocalMediaItem> = emptyList(),
    val installedApps: List<InstalledAppItem> = emptyList(),
    val notInstalledApks: List<InstalledAppItem> = emptyList(),
    val storage: StorageBreakdown = StorageBreakdown(),
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val profileStore = ProfileStore(appContext)
    private val database = SuiiDatabase.getInstance(appContext)
    val mediaRepo = LocalMediaRepository(appContext)
    private val connectionManager = OfflineConnectionManager(appContext)

    private val transferEngine = TransferEngine(
        context = appContext,
        onRecordSaved = { record ->
            database.transferHistoryDao().insert(
                TransferHistoryEntity(
                    fileName = record.fileName,
                    sizeBytes = record.sizeBytes,
                    mimeType = record.mimeType,
                    direction = record.direction.name,
                    peerName = record.peerName,
                    transport = record.transport.label,
                    sha256 = record.sha256,
                    verified = record.verified,
                    savedPath = record.savedPath,
                    timestampMs = record.timestampMs,
                )
            )
        },
        onForegroundNeeded = { active, title, detail, progress ->
            if (active) {
                TransferForegroundService.update(appContext, title, detail, progress)
            } else if (shouldRunStandby()) {
                TransferForegroundService.startStandby(appContext)
            } else {
                TransferForegroundService.stop(appContext)
            }
        },
    )

    @Volatile
    private var userStoppedBackground = false

    val userProfile: StateFlow<UserProfile> = profileStore.profileFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = UserProfile(deviceId = "initializing", displayName = "SUii Device", avatarId = "pilot"),
        )

    val recentHistory: StateFlow<List<TransferHistoryEntity>> = database.transferHistoryDao().observeRecent()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val connectionState: StateFlow<ConnectionUiState> = connectionManager.connectionState
    val discoveredPeers: StateFlow<List<PeerDevice>> = connectionManager.discoveredPeers
    val blePeers: StateFlow<List<BlePeerHint>> = connectionManager.blePeers
    val activeTransport: StateFlow<TransportType> = connectionManager.activeTransport
    val transferSnapshot: StateFlow<TransferSnapshot> = transferEngine.snapshot

    private val _mediaState = MutableStateFlow(MediaLibraryState())
    val mediaState: StateFlow<MediaLibraryState> = _mediaState.asStateFlow()

    private val _selectedItems = MutableStateFlow<Map<String, ManifestFileItem>>(emptyMap())
    val selectedItems: StateFlow<Map<String, ManifestFileItem>> = _selectedItems.asStateFlow()

    private val _cleanupMessage = MutableStateFlow<String?>(null)
    val cleanupMessage: StateFlow<String?> = _cleanupMessage.asStateFlow()

    private val _qrError = MutableStateFlow<String?>(null)
    val qrError: StateFlow<String?> = _qrError.asStateFlow()

    private var mediaScanJob: Job? = null

    init {
        viewModelScope.launch {
            profileStore.ensureInitialized()
            profileStore.profileFlow.collect { profile ->
                if (profile.keepAliveInBackground && !userStoppedBackground) {
                    if (!transferEngine.isTransferActive()) {
                        TransferForegroundService.startStandby(appContext)
                    }
                } else if (!transferEngine.isTransferActive()) {
                    TransferForegroundService.stop(appContext)
                }
            }
        }
        viewModelScope.launch {
            TransferForegroundService.stopRequests.collect {
                userStoppedBackground = true
                transferEngine.closeSessionGracefully()
                connectionManager.stopAll()
            }
        }
        refreshStorageOnly()
    }

    private fun shouldRunStandby(): Boolean =
        userProfile.value.keepAliveInBackground && !userStoppedBackground

    fun updateDisplayName(name: String) {
        viewModelScope.launch { profileStore.updateDisplayName(name) }
    }

    fun updateAvatar(avatarId: String) {
        viewModelScope.launch { profileStore.updateAvatar(avatarId) }
    }

    fun updateKeepAlive(enabled: Boolean) {
        userStoppedBackground = !enabled
        viewModelScope.launch { profileStore.updateKeepAlive(enabled) }
        if (enabled) {
            if (!transferEngine.isTransferActive()) {
                TransferForegroundService.startStandby(appContext)
            }
        } else if (!transferEngine.isTransferActive()) {
            TransferForegroundService.stop(appContext)
        }
    }

    fun refreshMediaLibrary(forceApps: Boolean = false) {
        mediaScanJob?.cancel()
        mediaScanJob = viewModelScope.launch {
            _mediaState.value = _mediaState.value.copy(isLoading = true)
            val videos = mediaRepo.loadVideos()
            val photos = mediaRepo.loadPhotos()
            val music = mediaRepo.loadMusic()
            val files = mediaRepo.loadFiles()
            val installed = if (forceApps || _mediaState.value.installedApps.isEmpty()) {
                mediaRepo.loadInstalledApps()
            } else _mediaState.value.installedApps
            val apks = mediaRepo.loadNotInstalledApks(files)
            val storage = mediaRepo.loadStorageBreakdown(videos, photos, music, files)
            _mediaState.value = MediaLibraryState(
                isLoading = false,
                videos = videos,
                photos = photos,
                music = music,
                files = files,
                installedApps = installed,
                notInstalledApks = apks,
                storage = storage,
            )
        }
    }

    private fun refreshStorageOnly() {
        viewModelScope.launch {
            val current = _mediaState.value
            val storage = mediaRepo.loadStorageBreakdown(current.videos, current.photos, current.music, current.files)
            _mediaState.value = current.copy(storage = storage)
        }
    }

    fun toggleMediaSelection(item: LocalMediaItem) {
        val current = _selectedItems.value.toMutableMap()
        if (current.containsKey(item.id)) {
            current.remove(item.id)
        } else {
            current[item.id] = item.toManifestItem()
        }
        _selectedItems.value = current
    }

    fun toggleAppSelection(app: InstalledAppItem) {
        val manifestItems = app.toManifestItems()
        if (manifestItems.isEmpty()) return
        val current = _selectedItems.value.toMutableMap()
        val anySelected = manifestItems.any { current.containsKey(it.id) }
        if (anySelected) {
            manifestItems.forEach { current.remove(it.id) }
        } else {
            manifestItems.forEach { current[it.id] = it }
        }
        _selectedItems.value = current
    }

    fun toggleMediaBatch(items: List<LocalMediaItem>, selectAll: Boolean) {
        if (items.isEmpty()) return
        val current = _selectedItems.value.toMutableMap()
        if (selectAll) {
            items.forEach { current[it.id] = it.toManifestItem() }
        } else {
            items.forEach { current.remove(it.id) }
        }
        _selectedItems.value = current
    }

    fun toggleAppsBatch(apps: List<InstalledAppItem>, selectAll: Boolean) {
        if (apps.isEmpty()) return
        val current = _selectedItems.value.toMutableMap()
        apps.forEach { app ->
            val items = app.toManifestItems()
            if (selectAll) items.forEach { current[it.id] = it }
            else items.forEach { current.remove(it.id) }
        }
        _selectedItems.value = current
    }

    fun clearTransferHistory() {
        viewModelScope.launch { database.transferHistoryDao().clearAll() }
    }

    fun addPickedUris(uris: List<Uri>, defaultCategory: SendCategory) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            val current = _selectedItems.value.toMutableMap()
            for (uri in uris) {
                val resolved = mediaRepo.resolvePickedUri(uri, defaultCategory) ?: continue
                current[resolved.id] = resolved.toManifestItem()
            }
            _selectedItems.value = current
        }
    }

    fun clearSelection() {
        _selectedItems.value = emptyMap()
    }

    fun runCleanup() {
        if (transferEngine.isTransferActive()) {
            _cleanupMessage.value = "Finish or cancel the active transfer before running cleanup."
            return
        }
        viewModelScope.launch {
            val freed = mediaRepo.runCleanup()
            refreshMediaLibrary()
            _cleanupMessage.value = if (freed > 0L) {
                "Cleaned ${FormatUtils.formatBytes(freed)} of temp & cache files"
            } else {
                "Storage is already clean"
            }
        }
    }

    fun consumeCleanupMessage() {
        _cleanupMessage.value = null
    }

    fun consumeQrError() {
        _qrError.value = null
    }

    fun startSenderDiscovery() {
        viewModelScope.launch {
            val p = profileStore.getCurrentProfile()
            connectionManager.startPeerDiscovery(p.deviceId, p.displayName, p.avatarId)
        }
    }

    fun startReceivingMode(preferHotspotFallback: Boolean = false) {
        viewModelScope.launch {
            val p = profileStore.getCurrentProfile()
            connectionManager.startReceivingMode(
                ownDeviceId = p.deviceId,
                ownDeviceName = p.displayName,
                ownAvatarId = p.avatarId,
                preferHotspotFallback = preferHotspotFallback,
            ) { sessionId, token, transport ->
                viewModelScope.launch {
                    transferEngine.startReceiverServer(
                        port = ProtocolConstants.DEFAULT_PORT,
                        sessionId = sessionId,
                        pairingToken = token,
                        ownDeviceId = p.deviceId,
                        ownDeviceName = p.displayName,
                        ownAvatarId = p.avatarId,
                        transport = transport,
                    )
                }
            }
        }
    }

    fun linkDiscoveredPeer(peer: PeerDevice) {
        connectionManager.linkWifiDirectPeer(peer)
    }

    fun handleScannedQr(rawText: String, onNavigateToTransfer: () -> Unit): Boolean {
        val payload: QrPairingPayload = ProtocolCodec.decodeQrPayload(rawText) ?: run {
            _qrError.value = "Not a valid SUii Share pairing QR code"
            return false
        }
        val files = _selectedItems.value.values.toList()
        if (files.isEmpty()) {
            _qrError.value = "Select at least one file before connecting"
            return false
        }
        viewModelScope.launch {
            val p = profileStore.getCurrentProfile()
            connectionManager.connectViaQrPayload(payload) { hostIp, port, sessionId, token, peerName, peerAvatar, transport ->
                onNavigateToTransfer()
                viewModelScope.launch {
                    transferEngine.sendFiles(
                        hostIp = hostIp,
                        port = port,
                        sessionId = sessionId,
                        pairingToken = token,
                        ownDeviceId = p.deviceId,
                        ownDeviceName = p.displayName,
                        ownAvatarId = p.avatarId,
                        peerNameHint = peerName,
                        peerAvatarHint = peerAvatar,
                        transport = transport,
                        filesToSend = files,
                    )
                }
            }
        }
        return true
    }

    fun acceptIncomingTransfer(accept: Boolean) {
        transferEngine.acceptIncomingManifest(accept)
    }

    fun pauseTransfer() = transferEngine.pauseTransfer()
    fun resumeTransfer() = transferEngine.resumeTransfer()
    fun cancelTransfer() = transferEngine.cancelTransfer()

    fun hasActiveStandbySession(): Boolean = transferEngine.hasActiveStandbySession()

    fun sendBackOnActiveSession(): Boolean {
        val files = _selectedItems.value.values.toList()
        if (files.isEmpty()) return false
        val queued = transferEngine.requestSendBack(files)
        if (queued) clearSelection()
        return queued
    }

    fun stopOfflineSession() {
        transferEngine.closeSessionGracefully()
        connectionManager.stopAll()
        if (shouldRunStandby()) {
            TransferForegroundService.startStandby(appContext)
        } else {
            TransferForegroundService.stop(appContext)
        }
    }

    fun resetTransferState() {
        transferEngine.resetState()
    }

    override fun onCleared() {
        mediaScanJob?.cancel()
        transferEngine.destroy()
        connectionManager.stopAll()
        if (!shouldRunStandby()) {
            TransferForegroundService.stop(appContext)
        }
        super.onCleared()
    }
}
