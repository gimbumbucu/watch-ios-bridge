package com.watchiosbridge.watch.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.material.Button
import androidx.wear.compose.material.Card
import androidx.wear.compose.material.Chip
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Scaffold
import androidx.wear.compose.material.Text
import androidx.wear.compose.material.TimeText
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
                    onDismissNotification = { uid ->
                        val intent = Intent(this, BridgeForegroundService::class.java).apply {
                            action = BridgeForegroundService.ACTION_DISMISS_NOTIFICATION
                            putExtra(BridgeForegroundService.EXTRA_NOTIFICATION_UID, uid)
                        }
                        startService(intent)
                    }
                )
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
}

@Composable
private fun BridgeWatchScreen(
    state: BridgeUiState,
    onToggleService: () -> Unit,
    onSendPing: () -> Unit,
    onSyncStatus: () -> Unit,
    onFindPhone: () -> Unit,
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
                    Text(
                        text = if (state.ancsSubscribed) "ANCS: Active" else "ANCS: Idle",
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
                        Text(
                            text = item.title.ifBlank { item.appId },
                            style = MaterialTheme.typography.title3,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = item.message,
                            style = MaterialTheme.typography.body2,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            if (state.logs.isNotEmpty()) {
                item {
                    Button(onClick = {}, enabled = false) {
                        Text(
                            text = state.logs.first(),
                            style = MaterialTheme.typography.caption3,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}
