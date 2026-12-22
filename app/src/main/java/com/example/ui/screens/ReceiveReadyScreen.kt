package com.example.ui.screens

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.WifiTethering
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.local.UserProfile
import com.example.network.QrCodeUtils
import com.example.protocol.ConnectionUiState
import com.example.protocol.ProtocolCodec
import com.example.protocol.TransferSnapshot
import com.example.protocol.TransferStatus
import com.example.protocol.TransportType
import com.example.ui.components.OfflinePill
import com.example.ui.components.SuiiTopBar
import com.example.ui.components.UserAvatarImage
import com.example.util.FormatUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun ReceiveReadyScreen(
    profile: UserProfile,
    connectionState: ConnectionUiState,
    transferSnapshot: TransferSnapshot,
    onStartReceiving: (preferHotspotFallback: Boolean) -> Unit,
    onAcceptIncoming: (Boolean) -> Unit,
    onNavigateToTransfer: () -> Unit,
    onStopAndBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onStopAndBack)

    LaunchedEffect(Unit) {
        onStartReceiving(false)
    }

    LaunchedEffect(transferSnapshot.status) {
        if (transferSnapshot.status == TransferStatus.TRANSFERRING || transferSnapshot.status == TransferStatus.VERIFYING) {
            onNavigateToTransfer()
        }
    }

    DisposableEffect(Unit) {
        onDispose { }
    }

    val qrPayload = (connectionState as? ConnectionUiState.WaitingForPeer)?.qrPayload
    var qrBitmap by remember { mutableStateOf<Bitmap?>(null) }

    LaunchedEffect(qrPayload) {
        qrBitmap = if (qrPayload != null) {
            withContext(Dispatchers.Default) {
                runCatching {
                    QrCodeUtils.generateQrBitmap(ProtocolCodec.encodeQrPayload(qrPayload), 512)
                }.getOrNull()
            }
        } else null
    }

    Column(modifier = modifier.fillMaxSize()) {
        SuiiTopBar(
            title = "Ready to Receive",
            subtitle = "Zero internet required",
            onBack = onStopAndBack,
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            UserAvatarImage(avatarId = profile.avatarId, size = 72.dp)
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = profile.displayName,
                style = MaterialTheme.typography.headlineMedium,
            )
            Spacer(modifier = Modifier.height(6.dp))
            OfflinePill(
                text = when (connectionState) {
                    is ConnectionUiState.WaitingForPeer -> connectionState.transport.label
                    is ConnectionUiState.Discovering -> "Starting ${connectionState.transport.label}…"
                    is ConnectionUiState.Failed -> "Transport unavailable"
                    else -> "Preparing offline link"
                }
            )

            Spacer(modifier = Modifier.height(22.dp))

            // QR pairing card
            Surface(
                shape = RoundedCornerShape(26.dp),
                color = Color.White,
                tonalElevation = 2.dp,
                modifier = Modifier.size(264.dp),
            ) {
                Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(16.dp)) {
                    val bmp = qrBitmap
                    when {
                        bmp != null -> {
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = stringResource(R.string.cd_qr_code),
                                modifier = Modifier
                                    .fillMaxSize()
                                    .clip(RoundedCornerShape(14.dp))
                                    .testTag("receive_qr_image"),
                            )
                        }
                        connectionState is ConnectionUiState.Failed -> {
                            Text(
                                text = connectionState.message,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                textAlign = TextAlign.Center,
                            )
                        }
                        else -> {
                            CircularProgressIndicator()
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            Text(
                text = when (connectionState) {
                    is ConnectionUiState.WaitingForPeer -> connectionState.statusText
                    is ConnectionUiState.Discovering -> connectionState.statusText
                    is ConnectionUiState.Failed -> connectionState.fallbackHint ?: connectionState.message
                    else -> "Scan this QR code from the sender's phone to pair directly."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )

            Spacer(modifier = Modifier.height(18.dp))

            // Transport switch button for real device compatibility testing
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(
                    onClick = { onStartReceiving(false) },
                    modifier = Modifier.testTag("receive_retry_p2p_button"),
                ) {
                    Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Wi-Fi Direct")
                }
                OutlinedButton(
                    onClick = { onStartReceiving(true) },
                    modifier = Modifier.testTag("receive_hotspot_fallback_button"),
                ) {
                    Icon(Icons.Rounded.WifiTethering, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Hotspot Mode")
                }
            }

            if (qrPayload != null && qrPayload.transport == TransportType.LOCAL_HOTSPOT && !qrPayload.hotspotSsid.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(14.dp))
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            text = "Temporary Local-Only Hotspot",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = "Network: ${qrPayload.hotspotSsid}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }

    // Incoming sender accept/reject dialog
    val pending = transferSnapshot.pendingIncomingManifest
    if (transferSnapshot.status == TransferStatus.AWAITING_ACCEPT && pending != null) {
        AlertDialog(
            onDismissRequest = { onAcceptIncoming(false) },
            title = { Text("Accept files from ${pending.senderName}?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "${pending.files.size} file(s) • ${FormatUtils.formatBytes(pending.totalBytes)}",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    pending.files.take(5).forEach { file ->
                        Text(
                            "• ${file.name} (${FormatUtils.formatBytes(file.sizeBytes)})",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    if (pending.files.size > 5) {
                        Text("• +${pending.files.size - 5} more file(s)", style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { onAcceptIncoming(false) },
                    modifier = Modifier.testTag("incoming_reject_button"),
                ) {
                    Text(stringResource(R.string.action_reject))
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onAcceptIncoming(true)
                        onNavigateToTransfer()
                    },
                    modifier = Modifier.testTag("incoming_accept_button"),
                ) {
                    Text(stringResource(R.string.action_accept))
                }
            },
        )
    }
}
