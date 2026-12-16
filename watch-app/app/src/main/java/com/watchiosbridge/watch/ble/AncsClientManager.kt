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
        fun onAncsDisconnected()
        fun onNotificationReceived(notification: AncsNotification)
        fun onNotificationRemoved(uid: Long)
    }

    private data class NotificationHeader(
        val uid: Long,
        val categoryId: Int,
        val hasPositiveAction: Boolean,
        val hasNegativeAction: Boolean
    )

    private var bluetoothGatt: BluetoothGatt? = null
    private var notificationSourceChar: BluetoothGattCharacteristic? = null
    private var controlPointChar: BluetoothGattCharacteristic? = null
    private var dataSourceChar: BluetoothGattCharacteristic? = null

    private val pendingHeaders = ConcurrentHashMap<Long, NotificationHeader>()
    private val attributeQueue = ConcurrentLinkedQueue<Long>()
    private val dataBuffer = ByteArrayOutputStream()
    private var awaitingUid: Long? = null
    private var isSubscribingDataSource = false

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
            val ancsService = gatt.getService(BridgeUuids.ANCS_SERVICE) ?: return
            notificationSourceChar = ancsService.getCharacteristic(BridgeUuids.ANCS_NOTIFICATION_SOURCE)
            controlPointChar = ancsService.getCharacteristic(BridgeUuids.ANCS_CONTROL_POINT)
            dataSourceChar = ancsService.getCharacteristic(BridgeUuids.ANCS_DATA_SOURCE)

            val dataSource = dataSourceChar ?: return
            isSubscribingDataSource = true
            enableNotifications(gatt, dataSource)
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            if (status != BluetoothGatt.GATT_SUCCESS) return
            if (isSubscribingDataSource) {
                isSubscribingDataSource = false
                val notifSource = notificationSourceChar ?: return
                enableNotifications(gatt, notifSource)
            } else {
                listener.onAncsReady()
            }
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
        val gatt = bluetoothGatt ?: return false
        val cp = controlPointChar ?: return false
        val payload = ByteBuffer.allocate(6)
            .order(ByteOrder.LITTLE_ENDIAN)
            .put(COMMAND_PERFORM_NOTIFICATION_ACTION)
            .putInt(uid.toInt())
            .put(if (positive) ACTION_ID_POSITIVE else ACTION_ID_NEGATIVE)
            .array()
        return writeCharacteristic(gatt, cp, payload)
    }

    private fun handleCharacteristicData(
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray
    ) {
        when (characteristic.uuid) {
            BridgeUuids.ANCS_NOTIFICATION_SOURCE -> parseNotificationSource(value)
            BridgeUuids.ANCS_DATA_SOURCE -> parseDataSourceChunk(value)
        }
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
            pendingHeaders[uid] = NotificationHeader(
                uid = uid,
                categoryId = categoryId,
                hasPositiveAction = (eventFlags and FLAG_POSITIVE_ACTION) != 0,
                hasNegativeAction = (eventFlags and FLAG_NEGATIVE_ACTION) != 0
            )
            attributeQueue.offer(uid)
            processNextAttributeRequest()
        }
    }

    private fun processNextAttributeRequest() {
        if (awaitingUid != null) return
        val nextUid = attributeQueue.poll() ?: return
        val gatt = bluetoothGatt ?: return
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

        if (!writeCharacteristic(gatt, cp, command)) {
            awaitingUid = null
        }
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
            hasNegativeAction = header?.hasNegativeAction ?: false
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
    ) {
        gatt.setCharacteristicNotification(characteristic, true)
        val descriptor = characteristic.getDescriptor(BridgeUuids.CCCD_DESCRIPTOR) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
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
        pendingHeaders.clear()
        attributeQueue.clear()
        dataBuffer.reset()
        awaitingUid = null
        isSubscribingDataSource = false
    }

    companion object {
        private const val EVENT_ID_ADDED = 0
        private const val EVENT_ID_MODIFIED = 1
        private const val EVENT_ID_REMOVED = 2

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
