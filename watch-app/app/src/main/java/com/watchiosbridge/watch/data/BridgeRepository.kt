package com.watchiosbridge.watch.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class ConnectionStatus {
    STOPPED,
    ADVERTISING,
    CONNECTED
}

data class AncsNotification(
    val uid: Long,
    val categoryId: Int,
    val appId: String,
    val title: String,
    val subtitle: String,
    val message: String,
    val hasPositiveAction: Boolean,
    val hasNegativeAction: Boolean,
    val isSilent: Boolean = false,
    val isPreExisting: Boolean = false,
    val receivedAt: Long = System.currentTimeMillis()
) {
    val isIncomingCall: Boolean
        get() = categoryId == 1
}

data class MediaInfo(
    val playerName: String = "",
    val trackTitle: String = "",
    val artist: String = "",
    val isPlaying: Boolean = false,
    val volume: Float = 0f
)

data class BridgeUiState(
    val connectionStatus: ConnectionStatus = ConnectionStatus.STOPPED,
    val connectedDeviceName: String? = null,
    val ancsSubscribed: Boolean = false,
    val amsSubscribed: Boolean = false,
    val remoteBatteryLevel: Int? = null,
    val activeIncomingCall: AncsNotification? = null,
    val mediaInfo: MediaInfo = MediaInfo(),
    val notifications: List<AncsNotification> = emptyList(),
    val logs: List<String> = emptyList()
)

object BridgeRepository {
    private val _uiState = MutableStateFlow(BridgeUiState())
    val uiState: StateFlow<BridgeUiState> = _uiState.asStateFlow()

    fun updateConnection(status: ConnectionStatus, deviceName: String? = null) {
        _uiState.update {
            it.copy(
                connectionStatus = status,
                connectedDeviceName = deviceName,
                ancsSubscribed = if (status == ConnectionStatus.CONNECTED) it.ancsSubscribed else false,
                amsSubscribed = if (status == ConnectionStatus.CONNECTED) it.amsSubscribed else false,
                activeIncomingCall = if (status == ConnectionStatus.CONNECTED) it.activeIncomingCall else null
            )
        }
    }

    fun updateAncsSubscribed(subscribed: Boolean) {
        _uiState.update { it.copy(ancsSubscribed = subscribed) }
    }

    fun updateAmsSubscribed(subscribed: Boolean) {
        _uiState.update {
            it.copy(
                amsSubscribed = subscribed,
                mediaInfo = if (subscribed) it.mediaInfo else MediaInfo()
            )
        }
    }

    fun updateRemoteBattery(level: Int) {
        _uiState.update { it.copy(remoteBatteryLevel = level) }
    }

    fun setIncomingCall(call: AncsNotification?) {
        _uiState.update { it.copy(activeIncomingCall = call) }
    }

    fun clearIncomingCallIfMatches(uid: Long) {
        _uiState.update { state ->
            if (state.activeIncomingCall?.uid == uid) {
                state.copy(activeIncomingCall = null)
            } else {
                state
            }
        }
    }

    fun updateMediaInfo(transform: (MediaInfo) -> MediaInfo) {
        _uiState.update { it.copy(mediaInfo = transform(it.mediaInfo)) }
    }

    fun upsertNotification(notification: AncsNotification) {
        _uiState.update { state ->
            val filtered = state.notifications.filterNot { it.uid == notification.uid }
            state.copy(notifications = (listOf(notification) + filtered).take(30))
        }
    }

    fun removeNotification(uid: Long) {
        _uiState.update { state ->
            state.copy(
                notifications = state.notifications.filterNot { it.uid == uid },
                activeIncomingCall = if (state.activeIncomingCall?.uid == uid) null else state.activeIncomingCall
            )
        }
    }

    fun appendLog(entry: String) {
        _uiState.update { state ->
            state.copy(logs = (listOf(entry) + state.logs).take(20))
        }
    }
}
