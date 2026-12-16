package com.watchiosbridge.watch.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.material.Button
import androidx.wear.compose.material.ButtonDefaults
import androidx.wear.compose.material.Card
import androidx.wear.compose.material.Chip
import androidx.wear.compose.material.CompactButton
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Scaffold
import androidx.wear.compose.material.Text
import androidx.wear.compose.material.TimeText
import com.watchiosbridge.watch.ble.AncsClientManager
import com.watchiosbridge.watch.data.AncsNotification
import com.watchiosbridge.watch.data.BridgeRepository
import com.watchiosbridge.watch.data.BridgeUiState
import com.watchiosbridge.watch.data.ConnectionStatus
import com.watchiosbridge.watch.service.BridgeForegroundService

class MainActivity : ComponentActivity() {
    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results.values.all { it }) {
            dispatchServiceAction(BridgeForegroundService.ACTION_START)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val uiState by BridgeRepository.uiState.collectAsStateWithLifecycle()
            MaterialTheme {
                val activeCall = uiState.activeIncomingCall
                if (activeCall != null) {
                    IncomingCallScreen(
                        call = activeCall,
                        onAnswer = {
                            dispatchUidAction(BridgeForegroundService.ACTION_ANSWER_CALL, activeCall.uid)
                        },
                        onDecline = {
                            dispatchUidAction(BridgeForegroundService.ACTION_DECLINE_CALL, activeCall.uid)
                        }
                    )
                } else {
                    BridgeWatchScreen(
                        state = uiState,
                        onToggleService = {
                            if (uiState.connectionStatus == ConnectionStatus.STOPPED) {
                                ensurePermissionsAndStart()
                            } else {
                                dispatchServiceAction(BridgeForegroundService.ACTION_STOP)
                            }
                        },
                        onSendPing = { dispatchServiceAction(BridgeForegroundService.ACTION_SEND_PING) },
                        onSyncStatus = { dispatchServiceAction(BridgeForegroundService.ACTION_SYNC_STATUS) },
                        onFindPhone = { dispatchServiceAction(BridgeForegroundService.ACTION_FIND_PHONE) },
                        onMediaCommand = { cmd -> dispatchMediaCommand(cmd) },
                        onDismissNotification = { uid ->
                            dispatchUidAction(BridgeForegroundService.ACTION_DISMISS_NOTIFICATION, uid)
                        }
                    )
                }
            }
        }
    }

    private fun ensurePermissionsAndStart() {
        val required = buildList {
            add(Manifest.permission.BLUETOOTH_ADVERTISE)
            add(Manifest.permission.BLUETOOTH_CONNECT)
            add(Manifest.permission.BLUETOOTH_SCAN)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        val missing = required.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            dispatchServiceAction(BridgeForegroundService.ACTION_START)
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun dispatchServiceAction(action: String) {
        val intent = Intent(this, BridgeForegroundService::class.java).apply {
            this.action = action
        }
        if (action == BridgeForegroundService.ACTION_START) {
            ContextCompat.startForegroundService(this, intent)
        } else {
            startService(intent)
        }
    }

    private fun dispatchUidAction(action: String, uid: Long) {
        val intent = Intent(this, BridgeForegroundService::class.java).apply {
            this.action = action
            putExtra(BridgeForegroundService.EXTRA_NOTIFICATION_UID, uid)
        }
        startService(intent)
    }

    private fun dispatchMediaCommand(commandId: Byte) {
        val intent = Intent(this, BridgeForegroundService::class.java).apply {
            this.action = BridgeForegroundService.ACTION_MEDIA_COMMAND
            putExtra(BridgeForegroundService.EXTRA_MEDIA_COMMAND, commandId)
        }
        startService(intent)
    }
}

@Composable
private fun IncomingCallScreen(
    call: AncsNotification,
    onAnswer: () -> Unit,
    onDecline: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .padding(horizontal = 16.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = "수신 전화",
            style = MaterialTheme.typography.caption1,
            color = Color(0xFF4CAF50)
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = call.title.ifBlank { call.subtitle.ifBlank { "알 수 없음" } },
            style = MaterialTheme.typography.title2,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        if (call.subtitle.isNotBlank() && call.subtitle != call.title) {
            Text(
                text = call.subtitle,
                style = MaterialTheme.typography.caption2,
                color = Color.LightGray,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(modifier = Modifier.height(16.dp))
        Row(
            horizontalArrangement = Arrangement.spacedBy(20.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Button(
                onClick = onDecline,
                colors = ButtonDefaults.buttonColors(backgroundColor = Color(0xFFD32F2F))
            ) {
                Text(text = "거절")
            }
            Button(
                onClick = onAnswer,
                colors = ButtonDefaults.buttonColors(backgroundColor = Color(0xFF2E7D32))
            ) {
                Text(text = "받기")
            }
        }
    }
}

@Composable
private fun BridgeWatchScreen(
    state: BridgeUiState,
    onToggleService: () -> Unit,
    onSendPing: () -> Unit,
    onSyncStatus: () -> Unit,
    onFindPhone: () -> Unit,
    onMediaCommand: (Byte) -> Unit,
    onDismissNotification: (Long) -> Unit
) {
    Scaffold(timeText = { TimeText() }) {
        ScalingLazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 28.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            item {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = state.connectionStatus.name,
                        style = MaterialTheme.typography.title3
                    )
                    Text(
                        text = state.connectedDeviceName ?: "No iPhone",
                        style = MaterialTheme.typography.caption2,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    val batterySuffix = state.remoteBatteryLevel?.let { " · iPhone $it%" } ?: ""
                    Text(
                        text = "ANCS: ${if (state.ancsSubscribed) "Active" else "Idle"}$batterySuffix",
                        style = MaterialTheme.typography.caption2
                    )
                }
            }

            item {
                Chip(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onToggleService,
                    label = {
                        Text(
                            if (state.connectionStatus == ConnectionStatus.STOPPED) {
                                "Start Bridge"
                            } else {
                                "Stop Bridge"
                            }
                        )
                    }
                )
            }

            if (state.amsSubscribed) {
                item {
                    Card(
                        onClick = { onMediaCommand(AncsClientManager.AMS_CMD_TOGGLE_PLAY_PAUSE) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = state.mediaInfo.trackTitle.ifBlank { "iPhone Media" },
                            style = MaterialTheme.typography.title3,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (state.mediaInfo.artist.isNotBlank()) {
                            Text(
                                text = state.mediaInfo.artist,
                                style = MaterialTheme.typography.caption2,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceEvenly
                        ) {
                            CompactButton(onClick = { onMediaCommand(AncsClientManager.AMS_CMD_PREVIOUS_TRACK) }) {
                                Text("<<")
                            }
                            CompactButton(onClick = { onMediaCommand(AncsClientManager.AMS_CMD_TOGGLE_PLAY_PAUSE) }) {
                                Text(if (state.mediaInfo.isPlaying) "||" else ">")
                            }
                            CompactButton(onClick = { onMediaCommand(AncsClientManager.AMS_CMD_NEXT_TRACK) }) {
                                Text(">>")
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceEvenly
                        ) {
                            CompactButton(onClick = { onMediaCommand(AncsClientManager.AMS_CMD_VOLUME_DOWN) }) {
                                Text("V-")
                            }
                            CompactButton(onClick = { onMediaCommand(AncsClientManager.AMS_CMD_VOLUME_UP) }) {
                                Text("V+")
                            }
                        }
                    }
                }
            }

            if (state.connectionStatus == ConnectionStatus.CONNECTED) {
                item {
                    Chip(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onSendPing,
                        label = { Text("Ping iPhone") }
                    )
                }
                item {
                    Chip(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onSyncStatus,
                        label = { Text("Sync Battery") }
                    )
                }
                item {
                    Chip(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onFindPhone,
                        label = { Text("Find iPhone") }
                    )
                }
            }

            if (state.notifications.isNotEmpty()) {
                item {
                    Text(
                        text = "Notifications",
                        style = MaterialTheme.typography.caption1,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
                items(state.notifications, key = { it.uid }) { item ->
                    Card(
                        onClick = { onDismissNotification(item.uid) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        val appLabel = BridgeForegroundService.resolveAppName(item.appId)
                        if (appLabel.isNotBlank()) {
                            Text(
                                text = appLabel,
                                style = MaterialTheme.typography.caption3,
                                color = Color(0xFF90CAF9),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Text(
                            text = item.title.ifBlank { appLabel },
                            style = MaterialTheme.typography.title3,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (item.message.isNotBlank()) {
                            Text(
                                text = item.message,
                                style = MaterialTheme.typography.body2,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}
