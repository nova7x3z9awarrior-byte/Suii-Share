package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Verified
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.protocol.TransferDirection
import com.example.protocol.TransferSnapshot
import com.example.protocol.TransferStatus
import com.example.ui.components.OfflinePill
import com.example.ui.components.SuiiTopBar
import com.example.ui.components.UserAvatarImage
import com.example.util.FormatUtils
import com.example.util.ShareHelper

@Composable
fun TransferScreen(
    snapshot: TransferSnapshot,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancel: () -> Unit,
    onSendBack: () -> Unit = {},
    onAcceptIncoming: (Boolean) -> Unit = {},
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val isActive = snapshot.status == TransferStatus.TRANSFERRING ||
        snapshot.status == TransferStatus.PAUSED ||
        snapshot.status == TransferStatus.HANDSHAKING ||
        snapshot.status == TransferStatus.VERIFYING ||
        snapshot.status == TransferStatus.AWAITING_ACCEPT

    BackHandler { if (isActive) onCancel() else onDone() }

    Column(modifier = modifier.fillMaxSize()) {
        SuiiTopBar(
            title = if (snapshot.direction == TransferDirection.SEND) "Sending Files" else "Receiving Files",
            subtitle = snapshot.transport.label,
            onBack = { if (isActive) onCancel() else onDone() },
        )

        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "peer_summary") {
                Surface(
                    shape = RoundedCornerShape(22.dp),
                    color = MaterialTheme.colorScheme.surface,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        UserAvatarImage(avatarId = snapshot.peerAvatarId, size = 58.dp)
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = snapshot.peerName.ifBlank { "Offline Peer" },
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        OfflinePill(
                            text = if (snapshot.parallelWorkersActive > 1) {
                                "${snapshot.parallelWorkersActive}× Parallel • AES-256-GCM"
                            } else {
                                "AES-256-GCM • SHA-256"
                            }
                        )
                        Spacer(modifier = Modifier.height(16.dp))

                        Text(
                            text = "${(snapshot.progressFraction * 100).toInt()}%",
                            style = MaterialTheme.typography.displayLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        LinearProgressIndicator(
                            progress = { snapshot.progressFraction },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(10.dp)
                                .clip(RoundedCornerShape(50)),
                        )
                        Spacer(modifier = Modifier.height(14.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            StatColumn("Speed", if (snapshot.speedBytesPerSec > 0) FormatUtils.formatSpeed(snapshot.speedBytesPerSec) else "—")
                            StatColumn("Remaining", FormatUtils.formatBytes(snapshot.remainingBytes))
                            StatColumn("ETA", FormatUtils.formatEta(snapshot.etaSeconds))
                        }

                        if (!snapshot.message.isNullOrBlank()) {
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = snapshot.message,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            item(key = "files_header") {
                Text(
                    text = "Files (${snapshot.files.size})",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }

            items(snapshot.files, key = { it.fileId }) { file ->
                val pct = if (file.sizeBytes <= 0L) 0f else (file.bytesTransferred.toDouble() / file.sizeBytes).toFloat().coerceIn(0f, 1f)
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surface,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = file.name,
                                    style = MaterialTheme.typography.titleSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "${FormatUtils.formatBytes(file.bytesTransferred)} / ${FormatUtils.formatBytes(file.sizeBytes)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            when {
                                file.verifiedSha256 -> Icon(
                                    imageVector = Icons.Rounded.Verified,
                                    contentDescription = "SHA-256 verified",
                                    tint = MaterialTheme.colorScheme.tertiary,
                                )
                                file.status == TransferStatus.COMPLETED -> Icon(
                                    imageVector = Icons.Rounded.CheckCircle,
                                    contentDescription = "Completed",
                                    tint = MaterialTheme.colorScheme.tertiary,
                                )
                                file.status == TransferStatus.FAILED -> Icon(
                                    imageVector = Icons.Rounded.ErrorOutline,
                                    contentDescription = "Failed",
                                    tint = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        LinearProgressIndicator(
                            progress = { pct },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(5.dp)
                                .clip(RoundedCornerShape(50)),
                        )
                        if (file.status == TransferStatus.COMPLETED && !file.savedPath.isNullOrBlank()) {
                            val isApk = file.name.endsWith(".apk", ignoreCase = true)
                            val mime = if (isApk) "application/vnd.android.package-archive" else "*/*"
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 6.dp),
                                horizontalArrangement = Arrangement.End,
                            ) {
                                TextButton(
                                    onClick = { ShareHelper.openFile(context, file.savedPath, mime) },
                                    modifier = Modifier.testTag("open_file_${file.fileId}"),
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(if (isApk) "Install APK" else "Open")
                                }
                            }
                        }
                    }
                }
            }
        }

        Surface(
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 3.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (isActive) {
                    if (snapshot.status == TransferStatus.PAUSED) {
                        Button(
                            onClick = onResume,
                            modifier = Modifier.weight(1f).height(48.dp).testTag("transfer_resume_button"),
                        ) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = null)
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.action_resume))
                        }
                    } else {
                        OutlinedButton(
                            onClick = onPause,
                            modifier = Modifier.weight(1f).height(48.dp).testTag("transfer_pause_button"),
                        ) {
                            Icon(Icons.Rounded.Pause, contentDescription = null)
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.action_pause))
                        }
                    }
                    Button(
                        onClick = onCancel,
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                        modifier = Modifier.weight(1f).height(48.dp).testTag("transfer_cancel_button"),
                    ) {
                        Icon(Icons.Rounded.Close, contentDescription = null)
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(stringResource(R.string.action_cancel))
                    }
                } else if (snapshot.canSendBack) {
                    OutlinedButton(
                        onClick = onSendBack,
                        modifier = Modifier
                            .weight(1f)
                            .height(50.dp)
                            .testTag("transfer_send_back_button"),
                        shape = RoundedCornerShape(14.dp),
                    ) {
                        Icon(Icons.Rounded.SwapHoriz, contentDescription = null)
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Send Back")
                    }
                    Button(
                        onClick = onDone,
                        modifier = Modifier
                            .weight(1f)
                            .height(50.dp)
                            .testTag("transfer_done_button"),
                        shape = RoundedCornerShape(14.dp),
                    ) {
                        Text(stringResource(R.string.action_done), fontWeight = FontWeight.Bold)
                    }
                } else {
                    Button(
                        onClick = onDone,
                        modifier = Modifier.fillMaxWidth().height(50.dp).testTag("transfer_done_button"),
                        shape = RoundedCornerShape(14.dp),
                    ) {
                        Text(stringResource(R.string.action_done), fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }

    // Incoming Send Back accept/reject dialog on the same active session
    val pending = snapshot.pendingIncomingManifest
    if (snapshot.status == TransferStatus.AWAITING_ACCEPT &&
        snapshot.direction == TransferDirection.RECEIVE &&
        pending != null
    ) {
        AlertDialog(
            onDismissRequest = { onAcceptIncoming(false) },
            title = { Text("Accept files from ${pending.senderName}?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "${pending.files.size} file(s) • ${FormatUtils.formatBytes(pending.totalBytes)}",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    pending.files.take(5).forEach { f ->
                        Text("• ${f.name} (${FormatUtils.formatBytes(f.sizeBytes)})", style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { onAcceptIncoming(false) }) { Text(stringResource(R.string.action_reject)) }
            },
            confirmButton = {
                Button(onClick = { onAcceptIncoming(true) }) { Text(stringResource(R.string.action_accept)) }
            },
        )
    }
}

@Composable
private fun StatColumn(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(text = value, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
        Box(modifier = Modifier.height(2.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
