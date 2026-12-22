package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.example.data.media.SendCategory
import com.example.ui.screens.FilesScreen
import com.example.ui.screens.HistoryScreen
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.MeScreen
import com.example.ui.screens.ReceivePrepScreen
import com.example.ui.screens.ReceiveReadyScreen
import com.example.ui.screens.SelectFilesScreen
import com.example.ui.screens.SendConnectScreen
import com.example.ui.screens.TransferScreen
import com.example.ui.theme.SuiiShareTheme
import com.example.ui.viewmodel.MainViewModel

object Routes {
    const val HOME = "home"
    const val ME = "me"
    const val SELECT_FILES = "select_files/{category}?filter={filter}&sendBack={sendBack}"
    const val SEND_CONNECT = "send_connect"
    const val RECEIVE_PREP = "receive_prep"
    const val RECEIVE_READY = "receive_ready"
    const val TRANSFER = "transfer"
    const val FILES = "files"
    const val HISTORY = "history"

    fun selectFiles(
        category: SendCategory = SendCategory.VIDEOS,
        fileFilter: String = "ALL",
        sendBack: Boolean = false,
    ): String = "select_files/${category.name}?filter=$fileFilter&sendBack=$sendBack"
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            SuiiShareTheme {
                SuiiShareRootApp()
            }
        }
    }
}

@Composable
private fun SuiiShareRootApp(vm: MainViewModel = viewModel()) {
    val navController = rememberNavController()
    val backStack by navController.currentBackStackEntryAsState()
    val currentRoute = backStack?.destination?.route ?: Routes.HOME

    val profile by vm.userProfile.collectAsStateWithLifecycle()
    val history by vm.recentHistory.collectAsStateWithLifecycle()
    val mediaState by vm.mediaState.collectAsStateWithLifecycle()
    val selectedItems by vm.selectedItems.collectAsStateWithLifecycle()
    val connectionState by vm.connectionState.collectAsStateWithLifecycle()
    val discoveredPeers by vm.discoveredPeers.collectAsStateWithLifecycle()
    val blePeers by vm.blePeers.collectAsStateWithLifecycle()
    val transferSnapshot by vm.transferSnapshot.collectAsStateWithLifecycle()
    val cleanupMessage by vm.cleanupMessage.collectAsStateWithLifecycle()
    val qrError by vm.qrError.collectAsStateWithLifecycle()

    val showBottomBar = currentRoute == Routes.HOME || currentRoute == Routes.ME

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        bottomBar = {
            if (showBottomBar) {
                NavigationBar {
                    NavigationBarItem(
                        selected = currentRoute == Routes.HOME,
                        onClick = {
                            navController.navigate(Routes.HOME) {
                                popUpTo(Routes.HOME) { inclusive = true }
                                launchSingleTop = true
                            }
                        },
                        icon = {
                            Icon(
                                imageVector = if (currentRoute == Routes.HOME) Icons.Rounded.Home else Icons.Outlined.Home,
                                contentDescription = stringResource(R.string.nav_home),
                            )
                        },
                        label = { Text(stringResource(R.string.nav_home)) },
                        modifier = Modifier.testTag("nav_home_tab"),
                    )
                    NavigationBarItem(
                        selected = currentRoute == Routes.ME,
                        onClick = {
                            navController.navigate(Routes.ME) {
                                popUpTo(Routes.HOME) { saveState = true }
                                launchSingleTop = true
                                restoreState = true
                            }
                        },
                        icon = {
                            Icon(
                                imageVector = if (currentRoute == Routes.ME) Icons.Rounded.Person else Icons.Outlined.Person,
                                contentDescription = stringResource(R.string.nav_me),
                            )
                        },
                        label = { Text(stringResource(R.string.nav_me)) },
                        modifier = Modifier.testTag("nav_me_tab"),
                    )
                }
            }
        },
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = Routes.HOME,
            modifier = Modifier.padding(innerPadding),
        ) {
            composable(Routes.HOME) {
                HomeScreen(
                    profile = profile,
                    recentHistory = history,
                    onSendClick = { navController.navigate(Routes.selectFiles(SendCategory.VIDEOS)) },
                    onReceiveClick = { navController.navigate(Routes.RECEIVE_PREP) },
                    onFilesClick = { navController.navigate(Routes.FILES) },
                    onOpenHistory = { navController.navigate(Routes.HISTORY) },
                    onProfileClick = {
                        navController.navigate(Routes.ME) {
                            popUpTo(Routes.HOME) { saveState = true }
                            launchSingleTop = true
                        }
                    },
                )
            }

            composable(Routes.ME) {
                MeScreen(
                    profile = profile,
                    onUpdateName = vm::updateDisplayName,
                    onUpdateAvatar = vm::updateAvatar,
                    onToggleKeepAlive = vm::updateKeepAlive,
                )
            }

            composable(Routes.HISTORY) {
                HistoryScreen(
                    history = history,
                    onClearHistory = vm::clearTransferHistory,
                    onBack = { navController.popBackStack() },
                )
            }

            composable(Routes.SELECT_FILES) { entry ->
                val catName = entry.arguments?.getString("category")
                val fileFilter = entry.arguments?.getString("filter") ?: "ALL"
                val sendBackMode = entry.arguments?.getString("sendBack")?.toBooleanStrictOrNull() ?: false
                val initialCategory = SendCategory.entries.firstOrNull { it.name == catName } ?: SendCategory.VIDEOS
                SelectFilesScreen(
                    mediaState = mediaState,
                    mediaRepo = vm.mediaRepo,
                    selectedItems = selectedItems,
                    initialCategory = initialCategory,
                    initialFileFilter = fileFilter,
                    sendBackMode = sendBackMode && vm.hasActiveStandbySession(),
                    onRefresh = { vm.refreshMediaLibrary() },
                    onToggleMedia = vm::toggleMediaSelection,
                    onToggleApp = vm::toggleAppSelection,
                    onToggleMediaBatch = vm::toggleMediaBatch,
                    onToggleAppsBatch = vm::toggleAppsBatch,
                    onPickedUris = vm::addPickedUris,
                    onClearSelection = vm::clearSelection,
                    onProceedToConnect = {
                        if (sendBackMode && vm.sendBackOnActiveSession()) {
                            navController.popBackStack()
                        } else {
                            navController.navigate(Routes.SEND_CONNECT)
                        }
                    },
                    onBack = { navController.popBackStack() },
                )
            }

            composable(Routes.SEND_CONNECT) {
                SendConnectScreen(
                    selectedCount = selectedItems.size,
                    connectionState = connectionState,
                    discoveredPeers = discoveredPeers,
                    blePeers = blePeers,
                    qrError = qrError,
                    onStartDiscovery = vm::startSenderDiscovery,
                    onPeerSelected = { peer -> vm.linkDiscoveredPeer(peer) },
                    onQrDecoded = { raw ->
                        vm.handleScannedQr(raw) {
                            navController.navigate(Routes.TRANSFER) { launchSingleTop = true }
                        }
                    },
                    onConsumeQrError = vm::consumeQrError,
                    onBack = {
                        vm.stopOfflineSession()
                        navController.popBackStack()
                    },
                )
            }

            composable(Routes.RECEIVE_PREP) {
                ReceivePrepScreen(
                    onNext = { navController.navigate(Routes.RECEIVE_READY) },
                    onBack = { navController.popBackStack() },
                )
            }

            composable(Routes.RECEIVE_READY) {
                ReceiveReadyScreen(
                    profile = profile,
                    connectionState = connectionState,
                    transferSnapshot = transferSnapshot,
                    onStartReceiving = { fallback -> vm.startReceivingMode(fallback) },
                    onAcceptIncoming = vm::acceptIncomingTransfer,
                    onNavigateToTransfer = {
                        navController.navigate(Routes.TRANSFER) { launchSingleTop = true }
                    },
                    onStopAndBack = {
                        vm.stopOfflineSession()
                        navController.popBackStack(Routes.HOME, inclusive = false)
                    },
                )
            }

            composable(Routes.TRANSFER) {
                TransferScreen(
                    snapshot = transferSnapshot,
                    onPause = vm::pauseTransfer,
                    onResume = vm::resumeTransfer,
                    onCancel = {
                        vm.cancelTransfer()
                        vm.stopOfflineSession()
                        navController.popBackStack(Routes.HOME, inclusive = false)
                    },
                    onSendBack = {
                        vm.clearSelection()
                        navController.navigate(Routes.selectFiles(SendCategory.VIDEOS, sendBack = true))
                    },
                    onAcceptIncoming = vm::acceptIncomingTransfer,
                    onDone = {
                        vm.stopOfflineSession()
                        vm.resetTransferState()
                        vm.clearSelection()
                        navController.popBackStack(Routes.HOME, inclusive = false)
                    },
                )
            }

            composable(Routes.FILES) {
                FilesScreen(
                    mediaState = mediaState,
                    cleanupMessage = cleanupMessage,
                    onRefresh = { vm.refreshMediaLibrary() },
                    onOpenCategory = { cat, filter -> navController.navigate(Routes.selectFiles(cat, filter)) },
                    onRunCleanup = vm::runCleanup,
                    onConsumeCleanupMessage = vm::consumeCleanupMessage,
                    onBack = { navController.popBackStack() },
                )
            }
        }
    }
}
