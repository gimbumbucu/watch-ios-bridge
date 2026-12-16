package com.watchiosbridge.watch.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import com.watchiosbridge.watch.data.AncsNotification
import com.watchiosbridge.watch.protocol.BridgeUuids
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

@SuppressLint("MissingPermission")
class AncsClientManager(
    private val context: Context,
    private val listener: Listener
) {
    interface Listener {
        fun onAncsReady()
        fun onAmsReady()
        fun onAncsDisconnected()
        fun onIncomingCallStarted(call: AncsNotification)
        fun onNotificationReceived(notification: AncsNotification)
        fun onNotificationRemoved(uid: Long)
        fun onMediaEntityUpdated(entityId: Int, attributeId: Int, value: String)
    }

    private data class NotificationHeader(
        val uid: Long,
        val categoryId: Int,
        val hasPositiveAction: Boolean,
        val hasNegativeAction: Boolean,
        val isSilent: Boolean,
        val isPreExisting: Boolean
    )

    private sealed class GattOperation {
        data class EnableNotify(
            val characteristic: BluetoothGattCharacteristic,
            val onComplete: (() -> Unit)? = null
        ) : GattOperation()

        data class WriteChar(
            val characteristic: BluetoothGattCharacteristic,
            val value: ByteArray,
            val onComplete: (() -> Unit)? = null
        ) : GattOperation()
    }

    private var bluetoothGatt: BluetoothGatt? = null
    private var notificationSourceChar: BluetoothGattCharacteristic? = null
    private var controlPointChar: BluetoothGattCharacteristic? = null
    private var dataSourceChar: BluetoothGattCharacteristic? = null

    private var amsRemoteCommandChar: BluetoothGattCharacteristic? = null
    private var amsEntityUpdateChar: BluetoothGattCharacteristic? = null

    private val opQueue = ConcurrentLinkedQueue<GattOperation>()
    @Volatile
    private var activeOp: GattOperation? = null

    private val pendingHeaders = ConcurrentHashMap<Long, NotificationHeader>()
    private val attributeQueue = ConcurrentLinkedQueue<Long>()
    private val dataBuffer = ByteArrayOutputStream()
    private var awaitingUid: Long? = null

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                gatt.requestMtu(512)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                clearState()
                listener.onAncsDisconnected()
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            gatt.discoverServices()
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) return

            val ancsService = gatt.getService(BridgeUuids.ANCS_SERVICE)
            if (ancsService != null) {
                notificationSourceChar = ancsService.getCharacteristic(BridgeUuids.ANCS_NOTIFICATION_SOURCE)
                controlPointChar = ancsService.getCharacteristic(BridgeUuids.ANCS_CONTROL_POINT)
                dataSourceChar = ancsService.getCharacteristic(BridgeUuids.ANCS_DATA_SOURCE)

                dataSourceChar?.let { enqueueOp(GattOperation.EnableNotify(it)) }
                notificationSourceChar?.let {
                    enqueueOp(GattOperation.EnableNotify(it) {
                        listener.onAncsReady()
                    })
                }
            }

            val amsService = gatt.getService(BridgeUuids.AMS_SERVICE)
            if (amsService != null) {
                amsRemoteCommandChar = amsService.getCharacteristic(BridgeUuids.AMS_REMOTE_COMMAND)
                amsEntityUpdateChar = amsService.getCharacteristic(BridgeUuids.AMS_ENTITY_UPDATE)

                amsEntityUpdateChar?.let { entityChar ->
                    enqueueOp(GattOperation.EnableNotify(entityChar))
                    enqueueOp(
                        GattOperation.WriteChar(
                            entityChar,
                            byteArrayOf(
                                AMS_ENTITY_PLAYER,
                                AMS_PLAYER_ATTR_NAME,
                                AMS_PLAYER_ATTR_PLAYBACK_INFO,
                                AMS_PLAYER_ATTR_VOLUME
                            )
                        )
                    )
                    enqueueOp(
                        GattOperation.WriteChar(
                            entityChar,
                            byteArrayOf(
                                AMS_ENTITY_TRACK,
                                AMS_TRACK_ATTR_ARTIST,
                                AMS_TRACK_ATTR_TITLE
                            )
                        ) {
                            listener.onAmsReady()
                        }
                    )
                }
            }
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            val completed = activeOp
            activeOp = null
            if (status == BluetoothGatt.GATT_SUCCESS && completed is GattOperation.EnableNotify) {
                completed.onComplete?.invoke()
            }
            drainOpQueue()
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            val completed = activeOp
            activeOp = null
            if (status == BluetoothGatt.GATT_SUCCESS && completed is GattOperation.WriteChar) {
                completed.onComplete?.invoke()
            }
            drainOpQueue()
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            handleCharacteristicData(characteristic, value)
        }

        @Deprecated("Deprecated in API 33")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                val value = characteristic.value ?: return
                handleCharacteristicData(characteristic, value)
            }
        }
    }

    fun connect(device: BluetoothDevice) {
        disconnect()
        if (device.bondState == BluetoothDevice.BOND_NONE) {
            device.createBond()
        }
        bluetoothGatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    fun disconnect() {
        runCatching { bluetoothGatt?.disconnect() }
        runCatching { bluetoothGatt?.close() }
        bluetoothGatt = null
        clearState()
    }

    fun performNotificationAction(uid: Long, positive: Boolean): Boolean {
        val cp = controlPointChar ?: return false
        val payload = ByteBuffer.allocate(6)
            .order(ByteOrder.LITTLE_ENDIAN)
            .put(COMMAND_PERFORM_NOTIFICATION_ACTION)
            .putInt(uid.toInt())
            .put(if (positive) ACTION_ID_POSITIVE else ACTION_ID_NEGATIVE)
            .array()
        enqueueOp(GattOperation.WriteChar(cp, payload))
        return true
    }

    fun sendMediaCommand(commandId: Byte): Boolean {
        val remote = amsRemoteCommandChar ?: return false
        enqueueOp(GattOperation.WriteChar(remote, byteArrayOf(commandId)))
        return true
    }

    private fun enqueueOp(op: GattOperation) {
        opQueue.offer(op)
        drainOpQueue()
    }

    @Synchronized
    private fun drainOpQueue() {
        if (activeOp != null) return
        val gatt = bluetoothGatt ?: return
        val next = opQueue.poll() ?: return
        activeOp = next

        val started = when (next) {
            is GattOperation.EnableNotify -> enableNotifications(gatt, next.characteristic)
            is GattOperation.WriteChar -> writeCharacteristic(gatt, next.characteristic, next.value)
        }

        if (!started) {
            activeOp = null
            drainOpQueue()
        }
    }

    private fun handleCharacteristicData(
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray
    ) {
        when (characteristic.uuid) {
            BridgeUuids.ANCS_NOTIFICATION_SOURCE -> parseNotificationSource(value)
            BridgeUuids.ANCS_DATA_SOURCE -> parseDataSourceChunk(value)
            BridgeUuids.AMS_ENTITY_UPDATE -> parseAmsEntityUpdate(value)
        }
    }

    private fun parseAmsEntityUpdate(bytes: ByteArray) {
        if (bytes.size < 3) return
        val entityId = bytes[0].toInt() and 0xFF
        val attributeId = bytes[1].toInt() and 0xFF
        val value = if (bytes.size > 3) {
            String(bytes, 3, bytes.size - 3, StandardCharsets.UTF_8)
        } else {
            ""
        }
        listener.onMediaEntityUpdated(entityId, attributeId, value)
    }

    private fun parseNotificationSource(bytes: ByteArray) {
        if (bytes.size < 8) return
        val eventId = bytes[0].toInt() and 0xFF
        val eventFlags = bytes[1].toInt() and 0xFF
        val categoryId = bytes[2].toInt() and 0xFF
        val uid = ByteBuffer.wrap(bytes, 4, 4)
            .order(ByteOrder.LITTLE_ENDIAN)
            .int
            .toLong() and 0xFFFFFFFFL

        if (eventId == EVENT_ID_REMOVED) {
            pendingHeaders.remove(uid)
            listener.onNotificationRemoved(uid)
            return
        }

        if (eventId == EVENT_ID_ADDED || eventId == EVENT_ID_MODIFIED) {
            val header = NotificationHeader(
                uid = uid,
                categoryId = categoryId,
                hasPositiveAction = (eventFlags and FLAG_POSITIVE_ACTION) != 0,
                hasNegativeAction = (eventFlags and FLAG_NEGATIVE_ACTION) != 0,
                isSilent = (eventFlags and FLAG_SILENT) != 0,
                isPreExisting = (eventFlags and FLAG_PRE_EXISTING) != 0
            )
            pendingHeaders[uid] = header

            if (categoryId == CATEGORY_INCOMING_CALL && !header.isPreExisting) {
                listener.onIncomingCallStarted(
                    AncsNotification(
                        uid = uid,
                        categoryId = categoryId,
                        appId = "com.apple.mobilephone",
                        title = "Incoming Call",
                        subtitle = "",
                        message = "",
                        hasPositiveAction = header.hasPositiveAction,
                        hasNegativeAction = header.hasNegativeAction,
                        isSilent = header.isSilent,
                        isPreExisting = false
                    )
                )
            }

            attributeQueue.offer(uid)
            processNextAttributeRequest()
        }
    }

    private fun processNextAttributeRequest() {
        if (awaitingUid != null) return
        val nextUid = attributeQueue.poll() ?: return
        val cp = controlPointChar ?: return

        awaitingUid = nextUid
        dataBuffer.reset()

        val command = ByteBuffer.allocate(15)
            .order(ByteOrder.LITTLE_ENDIAN)
            .put(COMMAND_GET_NOTIFICATION_ATTRIBUTES)
            .putInt(nextUid.toInt())
            .put(ATTR_APP_IDENTIFIER)
            .put(ATTR_TITLE)
            .putShort(64)
            .put(ATTR_SUBTITLE)
            .putShort(64)
            .put(ATTR_MESSAGE)
            .putShort(256)
            .array()

        enqueueOp(GattOperation.WriteChar(cp, command))
    }

    private fun parseDataSourceChunk(chunk: ByteArray) {
        dataBuffer.write(chunk)
        val bytes = dataBuffer.toByteArray()
        if (bytes.size < 5) return
        if (bytes[0] != COMMAND_GET_NOTIFICATION_ATTRIBUTES) {
            dataBuffer.reset()
            awaitingUid = null
            processNextAttributeRequest()
            return
        }

        val uid = ByteBuffer.wrap(bytes, 1, 4)
            .order(ByteOrder.LITTLE_ENDIAN)
            .int
            .toLong() and 0xFFFFFFFFL

        val parsed = mutableMapOf<Byte, String>()
        var offset = 5
        var expectedCount = 0

        while (offset < bytes.size && expectedCount < 4) {
            if (offset + 3 > bytes.size) return
            val attrId = bytes[offset]
            val length = ((bytes[offset + 1].toInt() and 0xFF) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 8))
            offset += 3
            if (offset + length > bytes.size) return
            val value = String(bytes, offset, length, StandardCharsets.UTF_8)
            parsed[attrId] = value
            offset += length
            expectedCount++
        }

        if (expectedCount < 4) return

        val header = pendingHeaders.remove(uid)
        val notification = AncsNotification(
            uid = uid,
            categoryId = header?.categoryId ?: 0,
            appId = parsed[ATTR_APP_IDENTIFIER].orEmpty(),
            title = parsed[ATTR_TITLE].orEmpty(),
            subtitle = parsed[ATTR_SUBTITLE].orEmpty(),
            message = parsed[ATTR_MESSAGE].orEmpty(),
            hasPositiveAction = header?.hasPositiveAction ?: false,
            hasNegativeAction = header?.hasNegativeAction ?: false,
            isSilent = header?.isSilent ?: false,
            isPreExisting = header?.isPreExisting ?: false
        )

        dataBuffer.reset()
        awaitingUid = null
        listener.onNotificationReceived(notification)
        processNextAttributeRequest()
    }

    @Suppress("DEPRECATION")
    private fun enableNotifications(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic
    ): Boolean {
        gatt.setCharacteristicNotification(characteristic, true)
        val descriptor = characteristic.getDescriptor(BridgeUuids.CCCD_DESCRIPTOR) ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ==
                BluetoothGatt.GATT_SUCCESS
        } else {
            descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            gatt.writeDescriptor(descriptor)
        }
    }

    @Suppress("DEPRECATION")
    private fun writeCharacteristic(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray
    ): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(
                characteristic,
                value,
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            ) == BluetoothGatt.GATT_SUCCESS
        } else {
            characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            characteristic.value = value
            gatt.writeCharacteristic(characteristic)
        }
    }

    private fun clearState() {
        notificationSourceChar = null
        controlPointChar = null
        dataSourceChar = null
        amsRemoteCommandChar = null
        amsEntityUpdateChar = null
        opQueue.clear()
        activeOp = null
        pendingHeaders.clear()
        attributeQueue.clear()
        dataBuffer.reset()
        awaitingUid = null
    }

    companion object {
        const val CATEGORY_INCOMING_CALL = 1

        const val AMS_CMD_PLAY: Byte = 0x00
        const val AMS_CMD_PAUSE: Byte = 0x01
        const val AMS_CMD_TOGGLE_PLAY_PAUSE: Byte = 0x02
        const val AMS_CMD_NEXT_TRACK: Byte = 0x03
        const val AMS_CMD_PREVIOUS_TRACK: Byte = 0x04
        const val AMS_CMD_VOLUME_UP: Byte = 0x05
        const val AMS_CMD_VOLUME_DOWN: Byte = 0x06

        const val AMS_ENTITY_PLAYER: Byte = 0x00
        const val AMS_ENTITY_TRACK: Byte = 0x02

        const val AMS_PLAYER_ATTR_NAME: Byte = 0x00
        const val AMS_PLAYER_ATTR_PLAYBACK_INFO: Byte = 0x01
        const val AMS_PLAYER_ATTR_VOLUME: Byte = 0x02

        const val AMS_TRACK_ATTR_ARTIST: Byte = 0x00
        const val AMS_TRACK_ATTR_TITLE: Byte = 0x02

        private const val EVENT_ID_ADDED = 0
        private const val EVENT_ID_MODIFIED = 1
        private const val EVENT_ID_REMOVED = 2

        private const val FLAG_SILENT = 0x01
        private const val FLAG_PRE_EXISTING = 0x04
        private const val FLAG_POSITIVE_ACTION = 0x08
        private const val FLAG_NEGATIVE_ACTION = 0x10

        private const val COMMAND_GET_NOTIFICATION_ATTRIBUTES: Byte = 0x00
        private const val COMMAND_PERFORM_NOTIFICATION_ACTION: Byte = 0x02

        private const val ATTR_APP_IDENTIFIER: Byte = 0x00
        private const val ATTR_TITLE: Byte = 0x01
        private const val ATTR_SUBTITLE: Byte = 0x02
        private const val ATTR_MESSAGE: Byte = 0x03

        private const val ACTION_ID_POSITIVE: Byte = 0x00
        private const val ACTION_ID_NEGATIVE: Byte = 0x01
    }
}
