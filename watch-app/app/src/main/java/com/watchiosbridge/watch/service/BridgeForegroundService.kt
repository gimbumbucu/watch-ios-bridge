package com.watchiosbridge.watch.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import com.watchiosbridge.watch.ble.AncsClientManager
import com.watchiosbridge.watch.ble.BridgeGattServer
import com.watchiosbridge.watch.data.AncsNotification
import com.watchiosbridge.watch.data.BridgeRepository
import com.watchiosbridge.watch.data.ConnectionStatus
import com.watchiosbridge.watch.protocol.BridgePacket
import com.watchiosbridge.watch.protocol.PacketType
import com.watchiosbridge.watch.ui.MainActivity
import org.json.JSONObject

class BridgeForegroundService : Service(), BridgeGattServer.Listener, AncsClientManager.Listener {
    private lateinit var gattServer: BridgeGattServer
    private lateinit var ancsClient: AncsClientManager
    private lateinit var notificationManager: NotificationManager

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createNotificationChannels()
        gattServer = BridgeGattServer(this, this)
        ancsClient = AncsClientManager(this, this)
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopVibration()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_SEND_PING -> {
                sendPing()
                return START_STICKY
            }
            ACTION_SYNC_STATUS -> {
                sendDeviceStatus()
                return START_STICKY
            }
            ACTION_FIND_PHONE -> {
                sendFindDevice(true)
                return START_STICKY
            }
            ACTION_ANSWER_CALL -> {
                val uid = intent.getLongExtra(EXTRA_NOTIFICATION_UID, -1L)
                if (uid >= 0L) {
                    handleCallAction(uid, accept = true)
                }
                return START_STICKY
            }
            ACTION_DECLINE_CALL -> {
                val uid = intent.getLongExtra(EXTRA_NOTIFICATION_UID, -1L)
                if (uid >= 0L) {
                    handleCallAction(uid, accept = false)
                }
                return START_STICKY
            }
            ACTION_DISMISS_NOTIFICATION -> {
                val uid = intent.getLongExtra(EXTRA_NOTIFICATION_UID, -1L)
                if (uid >= 0L) {
                    dismissAncsNotification(uid)
                }
                return START_STICKY
            }
            ACTION_MEDIA_COMMAND -> {
                val cmd = intent.getByteExtra(EXTRA_MEDIA_COMMAND, -1)
                if (cmd >= 0) {
                    sendMediaCommand(cmd)
                }
                return START_STICKY
            }
            else -> {
                startAsForeground()
                gattServer.start()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        instance = null
        stopVibration()
        ancsClient.disconnect()
        gattServer.stop()
        BridgeRepository.updateConnection(ConnectionStatus.STOPPED, null)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onAdvertisingStarted() {
        BridgeRepository.updateConnection(ConnectionStatus.ADVERTISING, null)
        BridgeRepository.appendLog("BLE advertising started")
    }

    override fun onAdvertisingFailed(errorCode: Int) {
        BridgeRepository.updateConnection(ConnectionStatus.STOPPED, null)
        BridgeRepository.appendLog("BLE advertise failed: $errorCode")
    }

    @SuppressLint("MissingPermission")
    override fun onDeviceConnected(device: BluetoothDevice) {
        val name = device.name ?: device.address
        BridgeRepository.updateConnection(ConnectionStatus.CONNECTED, name)
        BridgeRepository.appendLog("Connected: $name")
        ancsClient.connect(device)
    }

    override fun onDeviceDisconnected(device: BluetoothDevice) {
        stopVibration()
        ancsClient.disconnect()
        BridgeRepository.updateConnection(ConnectionStatus.ADVERTISING, null)
        BridgeRepository.appendLog("Disconnected: ${device.address}")
    }

    override fun onPacketReceived(device: BluetoothDevice, packet: BridgePacket) {
        BridgeRepository.appendLog("RX: ${packet.type}")
        when (packet.type) {
            PacketType.PING -> {
                val pong = BridgePacket(
                    type = PacketType.PONG,
                    payload = JSONObject().put("refId", packet.id).put("sender", "wearos")
                )
                gattServer.sendPacket(pong)
            }
            PacketType.DEVICE_STATUS -> {
                val level = packet.payload.optInt("batteryLevel", -1)
                if (level in 0..100) {
                    BridgeRepository.updateRemoteBattery(level)
                }
            }
            PacketType.FIND_DEVICE -> {
                if (packet.payload.optBoolean("active", false)) {
                    vibrateAlert()
                }
            }
            PacketType.NOTIFICATION_EVENT -> {
                val uid = packet.payload.optLong("uid", System.currentTimeMillis())
                val title = packet.payload.optString("title", "iPhone")
                val message = packet.payload.optString("message", "")
                val appId = packet.payload.optString("appId", "custom")
                val item = AncsNotification(
                    uid = uid,
                    categoryId = 0,
                    appId = appId,
                    title = title,
                    subtitle = "",
                    message = message,
                    hasPositiveAction = false,
                    hasNegativeAction = true
                )
                BridgeRepository.upsertNotification(item)
                vibrateNotification()
                postMirrorNotification(item)
            }
        }
    }

    override fun onAncsReady() {
        BridgeRepository.updateAncsSubscribed(true)
        BridgeRepository.appendLog("ANCS subscribed")
    }

    override fun onAmsReady() {
        BridgeRepository.updateAmsSubscribed(true)
        BridgeRepository.appendLog("AMS media ready")
    }

    override fun onAncsDisconnected() {
        stopVibration()
        BridgeRepository.updateAncsSubscribed(false)
        BridgeRepository.updateAmsSubscribed(false)
        BridgeRepository.setIncomingCall(null)
        BridgeRepository.appendLog("ANCS disconnected")
    }

    override fun onIncomingCallStarted(call: AncsNotification) {
        BridgeRepository.setIncomingCall(call)
        BridgeRepository.appendLog("Incoming call")
        startRingVibration()
        bringActivityToFront()
    }

    override fun onNotificationReceived(notification: AncsNotification) {
        if (notification.isIncomingCall && !notification.isPreExisting) {
            BridgeRepository.setIncomingCall(notification)
            BridgeRepository.appendLog("Call: ${notification.title}")
            postCallNotification(notification)
            bringActivityToFront()
            return
        }

        BridgeRepository.upsertNotification(notification)
        BridgeRepository.appendLog("ANCS: ${notification.title}")
        if (!notification.isPreExisting && !notification.isSilent) {
            vibrateNotification()
        }
        if (!notification.isPreExisting) {
            postMirrorNotification(notification)
        }
    }

    override fun onNotificationRemoved(uid: Long) {
        val wasActiveCall = BridgeRepository.uiState.value.activeIncomingCall?.uid == uid
        if (wasActiveCall) {
            stopVibration()
        }
        BridgeRepository.removeNotification(uid)
        notificationManager.cancel(uid.toInt())
    }

    override fun onMediaEntityUpdated(entityId: Int, attributeId: Int, value: String) {
        BridgeRepository.updateMediaInfo { current ->
            when (entityId) {
                AncsClientManager.AMS_ENTITY_PLAYER.toInt() -> when (attributeId) {
                    AncsClientManager.AMS_PLAYER_ATTR_NAME.toInt() -> current.copy(playerName = value)
                    AncsClientManager.AMS_PLAYER_ATTR_PLAYBACK_INFO.toInt() -> {
                        val parts = value.split(",")
                        val playing = parts.firstOrNull()?.trim() == "1"
                        current.copy(isPlaying = playing)
                    }
                    AncsClientManager.AMS_PLAYER_ATTR_VOLUME.toInt() -> {
                        current.copy(volume = value.toFloatOrNull() ?: current.volume)
                    }
                    else -> current
                }
                AncsClientManager.AMS_ENTITY_TRACK.toInt() -> when (attributeId) {
                    AncsClientManager.AMS_TRACK_ATTR_ARTIST.toInt() -> current.copy(artist = value)
                    AncsClientManager.AMS_TRACK_ATTR_TITLE.toInt() -> current.copy(trackTitle = value)
                    else -> current
                }
                else -> current
            }
        }
    }

    private fun handleCallAction(uid: Long, accept: Boolean) {
        stopVibration()
        ancsClient.performNotificationAction(uid, positive = accept)
        val packet = BridgePacket(
            type = PacketType.NOTIFICATION_ACTION,
            payload = JSONObject()
                .put("uid", uid)
                .put("action", if (accept) "positive" else "negative")
        )
        gattServer.sendPacket(packet)
        BridgeRepository.clearIncomingCallIfMatches(uid)
        notificationManager.cancel(uid.toInt())
        BridgeRepository.appendLog(if (accept) "Call accepted" else "Call declined")
    }

    private fun sendMediaCommand(commandId: Byte) {
        if (ancsClient.sendMediaCommand(commandId)) {
            BridgeRepository.appendLog("AMS cmd: $commandId")
        }
    }

    private fun sendPing() {
        val packet = BridgePacket(
            type = PacketType.PING,
            payload = JSONObject().put("sender", "wearos")
        )
        if (gattServer.sendPacket(packet)) {
            BridgeRepository.appendLog("TX: ping")
        }
    }

    private fun sendDeviceStatus() {
        val batteryManager = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val level = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val charging = batteryManager.isCharging
        val packet = BridgePacket(
            type = PacketType.DEVICE_STATUS,
            payload = JSONObject()
                .put("deviceName", Build.MODEL)
                .put("batteryLevel", level)
                .put("isCharging", charging)
                .put("platform", "wearos")
        )
        if (gattServer.sendPacket(packet)) {
            BridgeRepository.appendLog("TX: device_status ($level%)")
        }
    }

    private fun sendFindDevice(active: Boolean) {
        val packet = BridgePacket(
            type = PacketType.FIND_DEVICE,
            payload = JSONObject().put("active", active)
        )
        if (gattServer.sendPacket(packet)) {
            BridgeRepository.appendLog("TX: find_device")
        }
    }

    private fun dismissAncsNotification(uid: Long) {
        ancsClient.performNotificationAction(uid, positive = false)
        val packet = BridgePacket(
            type = PacketType.NOTIFICATION_ACTION,
            payload = JSONObject()
                .put("uid", uid)
                .put("action", "dismiss")
        )
        gattServer.sendPacket(packet)
        BridgeRepository.removeNotification(uid)
        notificationManager.cancel(uid.toInt())
    }

    private fun bringActivityToFront() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        runCatching { startActivity(intent) }
    }

    private fun startAsForeground() {
        val notification = NotificationCompat.Builder(this, CHANNEL_SERVICE_ID)
            .setContentTitle("Watch iOS Bridge")
            .setContentText("BLE bridge active")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                FOREGROUND_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(FOREGROUND_NOTIFICATION_ID, notification)
        }
    }

    private fun postCallNotification(item: AncsNotification) {
        val caller = item.title.ifBlank { item.subtitle.ifBlank { "Incoming Call" } }
        val notification = NotificationCompat.Builder(this, CHANNEL_CALL_ID)
            .setContentTitle(caller)
            .setContentText(item.message.ifBlank { "iPhone Incoming Call" })
            .setSmallIcon(android.R.drawable.sym_call_incoming)
            .setCategory(Notification.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setOngoing(true)
            .build()
        notificationManager.notify(item.uid.toInt(), notification)
    }

    private fun postMirrorNotification(item: AncsNotification) {
        val appLabel = resolveAppName(item.appId)
        val titleText = if (item.title.isNotBlank()) {
            if (appLabel.isNotBlank() && !item.title.equals(appLabel, ignoreCase = true)) {
                "$appLabel · ${item.title}"
            } else {
                item.title
            }
        } else {
            appLabel.ifBlank { "iPhone" }
        }
        val notification = NotificationCompat.Builder(this, CHANNEL_ANCS_ID)
            .setContentTitle(titleText)
            .setContentText(item.message)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .build()
        notificationManager.notify(item.uid.toInt(), notification)
    }

    private fun getVibrator(): Vibrator {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val manager = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            manager.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
    }

    private fun startRingVibration() {
        val effect = VibrationEffect.createWaveform(longArrayOf(0, 600, 400), 0)
        getVibrator().vibrate(effect)
    }

    private fun vibrateNotification() {
        val effect = VibrationEffect.createOneShot(180, VibrationEffect.DEFAULT_AMPLITUDE)
        getVibrator().vibrate(effect)
    }

    private fun vibrateAlert() {
        val effect = VibrationEffect.createWaveform(longArrayOf(0, 300, 150, 300), -1)
        getVibrator().vibrate(effect)
    }

    private fun stopVibration() {
        runCatching { getVibrator().cancel() }
    }

    private fun createNotificationChannels() {
        val serviceChannel = NotificationChannel(
            CHANNEL_SERVICE_ID,
            "BLE Bridge Service",
            NotificationManager.IMPORTANCE_LOW
        )
        val ancsChannel = NotificationChannel(
            CHANNEL_ANCS_ID,
            "iPhone Notifications",
            NotificationManager.IMPORTANCE_HIGH
        )
        val callChannel = NotificationChannel(
            CHANNEL_CALL_ID,
            "iPhone Incoming Calls",
            NotificationManager.IMPORTANCE_HIGH
        )
        notificationManager.createNotificationChannel(serviceChannel)
        notificationManager.createNotificationChannel(ancsChannel)
        notificationManager.createNotificationChannel(callChannel)
    }

    companion object {
        const val ACTION_START = "com.watchiosbridge.watch.action.START"
        const val ACTION_STOP = "com.watchiosbridge.watch.action.STOP"
        const val ACTION_SEND_PING = "com.watchiosbridge.watch.action.SEND_PING"
        const val ACTION_SYNC_STATUS = "com.watchiosbridge.watch.action.SYNC_STATUS"
        const val ACTION_FIND_PHONE = "com.watchiosbridge.watch.action.FIND_PHONE"
        const val ACTION_ANSWER_CALL = "com.watchiosbridge.watch.action.ANSWER_CALL"
        const val ACTION_DECLINE_CALL = "com.watchiosbridge.watch.action.DECLINE_CALL"
        const val ACTION_DISMISS_NOTIFICATION = "com.watchiosbridge.watch.action.DISMISS_NOTIFICATION"
        const val ACTION_MEDIA_COMMAND = "com.watchiosbridge.watch.action.MEDIA_COMMAND"

        const val EXTRA_NOTIFICATION_UID = "extra_notification_uid"
        const val EXTRA_MEDIA_COMMAND = "extra_media_command"

        private const val CHANNEL_SERVICE_ID = "bridge_service_channel"
        private const val CHANNEL_ANCS_ID = "ancs_notification_channel"
        private const val CHANNEL_CALL_ID = "ancs_call_channel"
        private const val FOREGROUND_NOTIFICATION_ID = 1001

        @Volatile
        var instance: BridgeForegroundService? = null
            private set

        fun resolveAppName(appId: String): String {
            return when (appId) {
                "com.iwilab.KakaoTalk" -> "카카오톡"
                "com.apple.MobileSMS" -> "메시지"
                "com.apple.mobilephone" -> "전화"
                "com.apple.mobilemail" -> "Mail"
                "com.burbn.instagram" -> "Instagram"
                "com.google.ios.youtube" -> "YouTube"
                "com.nhn.NaverSearch" -> "네이버"
                "com.toyopagroup.picaboo" -> "Snapchat"
                "com.atebits.Tweetie2" -> "X"
                "com.hammerandchisel.discord" -> "Discord"
                "ph.telegra.Telegraph" -> "Telegram"
                else -> appId.substringAfterLast('.')
            }
        }
    }
}
