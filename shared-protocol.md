# Watch-iOS Bridge BLE Protocol Specification

Version: `1.0`

## 1. Architecture Overview

| Role | Wear OS (`watch-app`) | iOS (`ios-app`) |
| --- | --- | --- |
| Custom Bridge Service | BLE Peripheral (GATT Server) | BLE Central (`CBCentralManager`) |
| ANCS Notification Service | BLE Central (GATT Client) | iOS System ANCS Provider |
| Background Execution | Foreground Service (`connectedDevice`) | `bluetooth-central`, `bluetooth-peripheral` |

### Connection Flow
1. `watch-app` starts a BLE GATT Server hosting the Custom Bridge Service and advertises the Bridge Service UUID.
2. `ios-app` scans for the Bridge Service UUID using `CBCentralManager` (with state restoration enabled), connects to the watch, discovers characteristics, and enables notifications on the `TX` characteristic.
3. Once connected and bonded (encrypted link), `watch-app` opens a `BluetoothGatt` client session to the connected iPhone, discovers the iOS ANCS service, subscribes to `Notification Source` and `Data Source`, and queries `Control Point` for full notification attributes.

---

## 2. BLE UUID Definitions

### 2.1 Custom Bridge Service

| Entity | UUID | Direction | Properties |
| --- | --- | --- | --- |
| Bridge Service | `7A4C0001-8F2E-4D1B-9C3A-6E5F1A2B3C4D` | - | Primary Service |
| RX Characteristic | `7A4C0002-8F2E-4D1B-9C3A-6E5F1A2B3C4D` | iOS -> Watch | Write, Write Without Response |
| TX Characteristic | `7A4C0003-8F2E-4D1B-9C3A-6E5F1A2B3C4D` | Watch -> iOS | Notify, Read |
| CCCD Descriptor | `00002902-0000-1000-8000-00805F9B34FB` | iOS -> Watch | Read, Write |

### 2.2 Apple Notification Center Service (ANCS)

| Entity | UUID | Direction | Properties |
| --- | --- | --- | --- |
| ANCS Service | `7905F431-B5CE-4E99-A40F-4B1E122D00D0` | - | Primary Service (iOS System) |
| Notification Source | `9FBF120D-6301-42D9-8C58-25E699A21DBD` | iOS -> Watch | Notify |
| Control Point | `69D1D8F3-45E1-49A8-9821-9BBDFDAAD9D9` | Watch -> iOS | Write |
| Data Source | `22EAC6E9-24D6-4BB5-BE44-B36ACE7C7BFB` | iOS -> Watch | Notify |

### 2.3 Apple Media Service (AMS)

| Entity | UUID | Direction | Properties |
| --- | --- | --- | --- |
| AMS Service | `89D3502B-0F36-433A-8EF4-C502AD55F8DC` | - | Primary Service (iOS System) |
| Remote Command | `9B3C81D8-57B1-4A8A-B8DF-0E56F7CA51C2` | Watch -> iOS | Write, Notify |
| Entity Update | `2F7CABCE-808D-411F-9A0C-BB92BA96C102` | Bidirectional | Write, Notify |
| Entity Attribute | `C6B2F38C-23AB-46D8-A6AB-A3A870BBD5D7` | Bidirectional | Read, Write |

---

## 3. Framing & Chunking

- Encoding: UTF-8 JSON string terminated by a newline byte (`0x0A`, `\n`).
- Maximum Payload Size: 4096 bytes per logical packet.
- Chunking:
  - Sender requests or reads the active BLE ATT MTU (`maxWriteLength = mtu - 3`, minimum 20 bytes).
  - Sender splits the `\n`-terminated UTF-8 byte array into sequential chunks of size `<= maxWriteLength`.
  - Receiver appends incoming chunks into a reassembly buffer and dispatches complete JSON messages split on `0x0A`.

---

## 4. JSON Packet Format

### 4.1 Common Envelope

```json
{
  "v": 1,
  "id": "550e8400-e29b-41d4-a716-446655440000",
  "type": "ping",
  "ts": 1734378000000,
  "payload": {}
}
```

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `v` | `integer` | Yes | Protocol version (`1`) |
| `id` | `string` | Yes | UUID v4 unique message identifier |
| `type` | `string` | Yes | Packet type identifier |
| `ts` | `integer` | Yes | Unix timestamp in milliseconds |
| `payload` | `object` | Yes | Type-specific JSON object |

### 4.2 Packet Types

#### `ping` / `pong`
Bidirectional keep-alive and round-trip latency verification.

```json
{
  "v": 1,
  "id": "11111111-1111-4111-8111-111111111111",
  "type": "ping",
  "ts": 1734378000000,
  "payload": {
    "sender": "ios"
  }
}
```

#### `device_status`
Reports battery and device telemetry.

```json
{
  "v": 1,
  "id": "22222222-2222-4222-8222-222222222222",
  "type": "device_status",
  "ts": 1734378001000,
  "payload": {
    "deviceName": "Galaxy Watch",
    "batteryLevel": 85,
    "isCharging": false,
    "platform": "wearos"
  }
}
```

#### `notification_event`
Optional custom notification sync payload over the Bridge Service.

```json
{
  "v": 1,
  "id": "33333333-3333-4333-8333-333333333333",
  "type": "notification_event",
  "ts": 1734378002000,
  "payload": {
    "uid": 1024,
    "appId": "com.apple.MobileSMS",
    "title": "Messages",
    "message": "Hello from iPhone",
    "category": "social"
  }
}
```

#### `notification_action`
Watch -> iOS action triggered on a notification.

```json
{
  "v": 1,
  "id": "44444444-4444-4444-8444-444444444444",
  "type": "notification_action",
  "ts": 1734378003000,
  "payload": {
    "uid": 1024,
    "action": "dismiss"
  }
}
```

Allowed `action` values: `positive`, `negative`, `dismiss`.

#### `find_device`
Triggers sound or haptic alert on the receiving device.

```json
{
  "v": 1,
  "id": "55555555-5555-4555-8555-555555555555",
  "type": "find_device",
  "ts": 1734378004000,
  "payload": {
    "active": true
  }
}
```

#### `media_control`
Watch -> iOS media playback command.

```json
{
  "v": 1,
  "id": "66666666-6666-4666-8666-666666666666",
  "type": "media_control",
  "ts": 1734378005000,
  "payload": {
    "command": "play_pause"
  }
}
```

Allowed `command` values: `play_pause`, `next`, `previous`, `volume_up`, `volume_down`.

#### `ack`
Acknowledgement for reliable packet delivery.

```json
{
  "v": 1,
  "id": "77777777-7777-4777-8777-777777777777",
  "type": "ack",
  "ts": 1734378006000,
  "payload": {
    "refId": "44444444-4444-4444-8444-444444444444",
    "status": "ok",
    "errorMessage": ""
  }
}
```

---

## 5. ANCS Binary Protocol Reference

### 5.1 Notification Source Packet (8 bytes)

| Byte Offset | Length | Field | Values |
| --- | --- | --- | --- |
| 0 | 1 | `EventID` | `0`: Added, `1`: Modified, `2`: Removed |
| 1 | 1 | `EventFlags` | Bitmask (`0x01` Silent, `0x02` Important, `0x04` PreExisting, `0x08` PositiveAction, `0x10` NegativeAction) |
| 2 | 1 | `CategoryID` | `0` Other, `1` IncomingCall, `2` MissedCall, `3` Voicemail, `4` Social, `5` Schedule, `6` Email, `7` News, `8` HealthAndFitness, `9` BusinessAndFinance, `10` Location, `11` Entertainment |
| 3 | 1 | `CategoryCount` | Active notification count in category |
| 4 | 4 | `NotificationUID` | Little-endian `uint32` |

### 5.2 Control Point: Get Notification Attributes (`CommandID = 0x00`)

Request format:
- Byte `0`: `0x00` (`CommandIDGetNotificationAttributes`)
- Bytes `1..4`: `NotificationUID` (little-endian `uint32`)
- Attribute entries:
  - `0x00` (`AppIdentifier`): no max-length parameter
  - `0x01` (`Title`): followed by 2-byte little-endian max length (e.g., `64`)
  - `0x02` (`Subtitle`): followed by 2-byte little-endian max length (e.g., `64`)
  - `0x03` (`Message`): followed by 2-byte little-endian max length (e.g., `256`)

### 5.3 Control Point: Perform Notification Action (`CommandID = 0x02`)

Request format:
- Byte `0`: `0x02` (`CommandIDPerformNotificationAction`)
- Bytes `1..4`: `NotificationUID` (little-endian `uint32`)
- Byte `5`: `ActionID` (`0x00`: Positive, `0x01`: Negative)
