import CoreBluetooth
import Foundation

enum BridgeUUIDs {
    static let bridgeService = CBUUID(string: "7A4C0001-8F2E-4D1B-9C3A-6E5F1A2B3C4D")
    static let rxCharacteristic = CBUUID(string: "7A4C0002-8F2E-4D1B-9C3A-6E5F1A2B3C4D")
    static let txCharacteristic = CBUUID(string: "7A4C0003-8F2E-4D1B-9C3A-6E5F1A2B3C4D")
}

enum PacketType: String, Codable {
    case ping
    case pong
    case deviceStatus = "device_status"
    case notificationEvent = "notification_event"
    case notificationAction = "notification_action"
    case findDevice = "find_device"
    case mediaControl = "media_control"
    case ack
}

enum JSONValue: Codable, Equatable {
    case string(String)
    case int(Int)
    case double(Double)
    case bool(Bool)
    case object([String: JSONValue])
    case array([JSONValue])
    case null

    init(from decoder: Decoder) throws {
        let container = try decoder.singleValueContainer()
        if container.decodeNil() {
            self = .null
        } else if let value = try? container.decode(Bool.self) {
            self = .bool(value)
        } else if let value = try? container.decode(Int.self) {
            self = .int(value)
        } else if let value = try? container.decode(Double.self) {
            self = .double(value)
        } else if let value = try? container.decode(String.self) {
            self = .string(value)
        } else if let value = try? container.decode([String: JSONValue].self) {
            self = .object(value)
        } else if let value = try? container.decode([JSONValue].self) {
            self = .array(value)
        } else {
            throw DecodingError.dataCorruptedError(in: container, debugDescription: "Unsupported JSON value")
        }
    }

    func encode(to encoder: Encoder) throws {
        var container = encoder.singleValueContainer()
        switch self {
        case .string(let value):
            try container.encode(value)
        case .int(let value):
            try container.encode(value)
        case .double(let value):
            try container.encode(value)
        case .bool(let value):
            try container.encode(value)
        case .object(let value):
            try container.encode(value)
        case .array(let value):
            try container.encode(value)
        case .null:
            try container.encodeNil()
        }
    }

    var stringValue: String? {
        if case .string(let value) = self { return value }
        return nil
    }

    var intValue: Int? {
        if case .int(let value) = self { return value }
        return nil
    }

    var boolValue: Bool? {
        if case .bool(let value) = self { return value }
        return nil
    }
}

struct BridgePacket: Codable {
    let v: Int
    let id: String
    let type: String
    let ts: Int64
    let payload: [String: JSONValue]

    init(
        v: Int = 1,
        id: String = UUID().uuidString,
        type: PacketType,
        ts: Int64 = Int64(Date().timeIntervalSince1970 * 1000),
        payload: [String: JSONValue] = [:]
    ) {
        self.v = v
        self.id = id
        self.type = type.rawValue
        self.ts = ts
        self.payload = payload
    }
}

final class PacketFramer {
    private let maxBufferBytes: Int
    private var buffer = Data()
    private let encoder = JSONEncoder()
    private let decoder = JSONDecoder()

    init(maxBufferBytes: Int = 4096) {
        self.maxBufferBytes = maxBufferBytes
    }

    func encode(_ packet: BridgePacket, maxChunkSize: Int) -> [Data] {
        guard var data = try? encoder.encode(packet) else {
            return []
        }
        data.append(0x0A)
        let chunkSize = max(maxChunkSize, 20)
        var chunks: [Data] = []
        var offset = 0
        while offset < data.count {
            let end = min(offset + chunkSize, data.count)
            chunks.append(data.subdata(in: offset..<end))
            offset = end
        }
        return chunks
    }

    func append(_ chunk: Data) -> [BridgePacket] {
        var packets: [BridgePacket] = []
        for byte in chunk {
            if byte == 0x0A {
                if !buffer.isEmpty, let packet = try? decoder.decode(BridgePacket.self, from: buffer) {
                    packets.append(packet)
                }
                buffer.removeAll(keepingCapacity: true)
            } else {
                if buffer.count >= maxBufferBytes {
                    buffer.removeAll(keepingCapacity: true)
                }
                buffer.append(byte)
            }
        }
        return packets
    }

    func reset() {
        buffer.removeAll(keepingCapacity: false)
    }
}
