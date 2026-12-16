package com.watchiosbridge.watch.protocol

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.UUID

object BridgeUuids {
    val BRIDGE_SERVICE: UUID = UUID.fromString("7A4C0001-8F2E-4D1B-9C3A-6E5F1A2B3C4D")
    val RX_CHARACTERISTIC: UUID = UUID.fromString("7A4C0002-8F2E-4D1B-9C3A-6E5F1A2B3C4D")
    val TX_CHARACTERISTIC: UUID = UUID.fromString("7A4C0003-8F2E-4D1B-9C3A-6E5F1A2B3C4D")
    val CCCD_DESCRIPTOR: UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")

    val ANCS_SERVICE: UUID = UUID.fromString("7905F431-B5CE-4E99-A40F-4B1E122D00D0")
    val ANCS_NOTIFICATION_SOURCE: UUID = UUID.fromString("9FBF120D-6301-42D9-8C58-25E699A21DBD")
    val ANCS_CONTROL_POINT: UUID = UUID.fromString("69D1D8F3-45E1-49A8-9821-9BBDFDAAD9D9")
    val ANCS_DATA_SOURCE: UUID = UUID.fromString("22EAC6E9-24D6-4BB5-BE44-B36ACE7C7BFB")

    val AMS_SERVICE: UUID = UUID.fromString("89D3502B-0F36-433A-8EF4-C502AD55F8DC")
    val AMS_REMOTE_COMMAND: UUID = UUID.fromString("9B3C81D8-57B1-4A8A-B8DF-0E56F7CA51C2")
    val AMS_ENTITY_UPDATE: UUID = UUID.fromString("2F7CABCE-808D-411F-9A0C-BB92BA96C102")
    val AMS_ENTITY_ATTRIBUTE: UUID = UUID.fromString("C6B2F38C-23AB-46D8-A6AB-A3A870BBD5D7")
}

object PacketType {
    const val PING = "ping"
    const val PONG = "pong"
    const val DEVICE_STATUS = "device_status"
    const val NOTIFICATION_EVENT = "notification_event"
    const val NOTIFICATION_ACTION = "notification_action"
    const val FIND_DEVICE = "find_device"
    const val MEDIA_CONTROL = "media_control"
    const val ACK = "ack"
}

data class BridgePacket(
    val version: Int = 1,
    val id: String = UUID.randomUUID().toString(),
    val type: String,
    val timestamp: Long = System.currentTimeMillis(),
    val payload: JSONObject = JSONObject()
) {
    fun toJsonString(): String {
        val root = JSONObject()
        root.put("v", version)
        root.put("id", id)
        root.put("type", type)
        root.put("ts", timestamp)
        root.put("payload", payload)
        return root.toString()
    }

    companion object {
        fun fromJsonString(raw: String): BridgePacket? {
            return runCatching {
                val root = JSONObject(raw)
                BridgePacket(
                    version = root.optInt("v", 1),
                    id = root.optString("id", UUID.randomUUID().toString()),
                    type = root.getString("type"),
                    timestamp = root.optLong("ts", System.currentTimeMillis()),
                    payload = root.optJSONObject("payload") ?: JSONObject()
                )
            }.getOrNull()
        }
    }
}

class PacketFramer(private val maxBufferBytes: Int = 4096) {
    private val buffer = ByteArrayOutputStream()

    fun encode(packet: BridgePacket, mtu: Int): List<ByteArray> {
        val data = (packet.toJsonString() + "\n").toByteArray(StandardCharsets.UTF_8)
        val chunkSize = (mtu - 3).coerceAtLeast(20)
        val chunks = mutableListOf<ByteArray>()
        var offset = 0
        while (offset < data.size) {
            val end = (offset + chunkSize).coerceAtMost(data.size)
            chunks.add(data.copyOfRange(offset, end))
            offset = end
        }
        return chunks
    }

    fun append(chunk: ByteArray): List<BridgePacket> {
        val packets = mutableListOf<BridgePacket>()
        for (byte in chunk) {
            if (byte == 0x0A.toByte()) {
                val raw = buffer.toString(StandardCharsets.UTF_8.name())
                buffer.reset()
                if (raw.isNotBlank()) {
                    BridgePacket.fromJsonString(raw)?.let(packets::add)
                }
            } else {
                if (buffer.size() >= maxBufferBytes) {
                    buffer.reset()
                }
                buffer.write(byte.toInt())
            }
        }
        return packets
    }

    fun reset() {
        buffer.reset()
    }
}
