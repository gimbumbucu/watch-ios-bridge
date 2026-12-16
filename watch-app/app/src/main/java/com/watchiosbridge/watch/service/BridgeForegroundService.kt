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
            ACTION_DISMISS_NOTIFICATION -> {
                val uid = intent.getLongExtra(EXTRA_NOTIFICATION_UID, -1L)
                if (uid >= 0L) {
                    dismissAncsNotification(uid)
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
                postMirrorNotification(item)
            }
        }
    }

    override fun onAncsReady() {
        BridgeRepository.updateAncsSubscribed(true)
        BridgeRepository.appendLog("ANCS subscribed")
    }

    override fun onAncsDisconnected() {
        BridgeRepository.updateAncsSubscribed(false)
        BridgeRepository.appendLog("ANCS disconnected")
    }

    override fun onNotificationReceived(notification: AncsNotification) {
        BridgeRepository.upsertNotification(notification)
        BridgeRepository.appendLog("ANCS: ${notification.title}")
        postMirrorNotification(notification)
    }

    override fun onNotificationRemoved(uid: Long) {
        BridgeRepository.removeNotification(uid)
        notificationManager.cancel(uid.toInt())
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

    private fun postMirrorNotification(item: AncsNotification) {
        val contentTitle = item.title.ifBlank { item.appId.ifBlank { "iPhone Notification" } }
        val notification = NotificationCompat.Builder(this, CHANNEL_ANCS_ID)
            .setContentTitle(contentTitle)
            .setContentText(item.message)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .build()
        notificationManager.notify(item.uid.toInt(), notification)
    }

    private fun vibrateAlert() {
        val effect = VibrationEffect.createWaveform(longArrayOf(0, 300, 150, 300), -1)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val manager = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            manager.defaultVibrator.vibrate(effect)
        } else {
            @Suppress("DEPRECATION")
            val vibrator = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            vibrator.vibrate(effect)
        }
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
        notificationManager.createNotificationChannel(serviceChannel)
        notificationManager.createNotificationChannel(ancsChannel)
    }

    companion object {
        const val ACTION_START = "com.watchiosbridge.watch.action.START"
        const val ACTION_STOP = "com.watchiosbridge.watch.action.STOP"
        const val ACTION_SEND_PING = "com.watchiosbridge.watch.action.SEND_PING"
        const val ACTION_SYNC_STATUS = "com.watchiosbridge.watch.action.SYNC_STATUS"
        const val ACTION_FIND_PHONE = "com.watchiosbridge.watch.action.FIND_PHONE"
        const val ACTION_DISMISS_NOTIFICATION = "com.watchiosbridge.watch.action.DISMISS_NOTIFICATION"
        const val EXTRA_NOTIFICATION_UID = "extra_notification_uid"

        private const val CHANNEL_SERVICE_ID = "bridge_service_channel"
        private const val CHANNEL_ANCS_ID = "ancs_notification_channel"
        private const val FOREGROUND_NOTIFICATION_ID = 1001

        @Volatile
        var instance: BridgeForegroundService? = null
            private set
    }
}
