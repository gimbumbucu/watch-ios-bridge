import AudioToolbox
import CoreBluetooth
import Foundation
import UIKit

struct DiscoveredWatch: Identifiable, Equatable {
    let id: UUID
    let peripheral: CBPeripheral
    let name: String
    let rssi: Int

    static func == (lhs: DiscoveredWatch, rhs: DiscoveredWatch) -> Bool {
        lhs.id == rhs.id && lhs.name == rhs.name && lhs.rssi == rhs.rssi
    }
}

final class WatchBridgeManager: NSObject, ObservableObject {
    @Published private(set) var bluetoothStateText: String = "Initializing"
    @Published private(set) var isScanning: Bool = false
    @Published private(set) var isConnected: Bool = false
    @Published private(set) var connectedWatchName: String?
    @Published private(set) var watchBatteryLevel: Int?
    @Published private(set) var discoveredWatches: [DiscoveredWatch] = []
    @Published private(set) var logs: [String] = []

    private var centralManager: CBCentralManager!
    private var connectedPeripheral: CBPeripheral?
    private var rxCharacteristic: CBCharacteristic?
    private var txCharacteristic: CBCharacteristic?
    private let framer = PacketFramer()

    private let restoreIdentifier = "com.watchiosbridge.ios.central"
    private let lastPeripheralKey = "com.watchiosbridge.ios.lastPeripheralUUID"

    override init() {
        super.init()
        UIDevice.current.isBatteryMonitoringEnabled = true
        centralManager = CBCentralManager(
            delegate: self,
            queue: .main,
            options: [
                CBCentralManagerOptionRestoreIdentifierKey: restoreIdentifier,
                CBCentralManagerOptionShowPowerAlertKey: true
            ]
        )
    }

    func startScan() {
        guard centralManager.state == .poweredOn else {
            appendLog("Bluetooth is not powered on")
            return
        }
        discoveredWatches.removeAll()
        centralManager.scanForPeripherals(
            withServices: [BridgeUUIDs.bridgeService],
            options: [CBCentralManagerScanOptionAllowDuplicatesKey: false]
        )
        isScanning = true
        appendLog("Scanning for Wear OS watch")
    }

    func stopScan() {
        centralManager.stopScan()
        isScanning = false
    }

    func connect(to watch: DiscoveredWatch) {
        stopScan()
        connectedPeripheral = watch.peripheral
        watch.peripheral.delegate = self
        centralManager.connect(
            watch.peripheral,
            options: [
                CBConnectPeripheralOptionNotifyOnConnectionKey: true,
                CBConnectPeripheralOptionNotifyOnDisconnectionKey: true,
                CBConnectPeripheralOptionNotifyOnNotificationKey: true
            ]
        )
        appendLog("Connecting to \(watch.name)")
    }

    func disconnect() {
        guard let peripheral = connectedPeripheral else { return }
        UserDefaults.standard.removeObject(forKey: lastPeripheralKey)
        centralManager.cancelPeripheralConnection(peripheral)
    }

    func sendPing() {
        let packet = BridgePacket(
            type: .ping,
            payload: ["sender": .string("ios")]
        )
        if sendPacket(packet) {
            appendLog("TX: ping")
        }
    }

    func sendDeviceStatus() {
        let rawLevel = UIDevice.current.batteryLevel
        let batteryLevel = rawLevel >= 0 ? Int(rawLevel * 100) : 0
        let charging = UIDevice.current.batteryState == .charging || UIDevice.current.batteryState == .full
        let packet = BridgePacket(
            type: .deviceStatus,
            payload: [
                "deviceName": .string(UIDevice.current.name),
                "batteryLevel": .int(batteryLevel),
                "isCharging": .bool(charging),
                "platform": .string("ios")
            ]
        )
        if sendPacket(packet) {
            appendLog("TX: device_status (\(batteryLevel)%)")
        }
    }

    func sendFindWatch() {
        let packet = BridgePacket(
            type: .findDevice,
            payload: ["active": .bool(true)]
        )
        if sendPacket(packet) {
            appendLog("TX: find_device")
        }
    }

    func sendTestNotification(title: String, message: String) {
        let packet = BridgePacket(
            type: .notificationEvent,
            payload: [
                "uid": .int(Int.random(in: 1000...999999)),
                "appId": .string("com.watchiosbridge.ios"),
                "title": .string(title),
                "message": .string(message),
                "category": .string("social")
            ]
        )
        if sendPacket(packet) {
            appendLog("TX: notification_event")
        }
    }

    @discardableResult
    private func sendPacket(_ packet: BridgePacket) -> Bool {
        guard let peripheral = connectedPeripheral,
              let rx = rxCharacteristic else {
            return false
        }
        let writeType: CBCharacteristicWriteType = rx.properties.contains(.writeWithoutResponse)
            ? .withoutResponse
            : .withResponse
        let maxLen = peripheral.maximumWriteValueLength(for: writeType)
        let chunks = framer.encode(packet, maxChunkSize: maxLen)
        for chunk in chunks {
            peripheral.writeValue(chunk, for: rx, type: writeType)
        }
        return !chunks.isEmpty
    }

    private func attemptAutoReconnect() {
        guard let uuidString = UserDefaults.standard.string(forKey: lastPeripheralKey),
              let uuid = UUID(uuidString: uuidString) else {
            return
        }
        let retrieved = centralManager.retrievePeripherals(withIdentifiers: [uuid])
        guard let peripheral = retrieved.first else { return }
        connectedPeripheral = peripheral
        peripheral.delegate = self
        centralManager.connect(
            peripheral,
            options: [
                CBConnectPeripheralOptionNotifyOnConnectionKey: true,
                CBConnectPeripheralOptionNotifyOnDisconnectionKey: true
            ]
        )
        appendLog("Reconnecting to saved watch")
    }

    private func handleIncomingPacket(_ packet: BridgePacket) {
        appendLog("RX: \(packet.type)")
        switch packet.type {
        case PacketType.ping.rawValue:
            let pong = BridgePacket(
                type: .pong,
                payload: [
                    "refId": .string(packet.id),
                    "sender": .string("ios")
                ]
            )
            sendPacket(pong)
        case PacketType.deviceStatus.rawValue:
            if let level = packet.payload["batteryLevel"]?.intValue {
                watchBatteryLevel = level
            }
            if let name = packet.payload["deviceName"]?.stringValue {
                connectedWatchName = name
            }
        case PacketType.findDevice.rawValue:
            if packet.payload["active"]?.boolValue == true {
                triggerLocalAlert()
            }
        case PacketType.notificationAction.rawValue:
            let action = packet.payload["action"]?.stringValue ?? "unknown"
            appendLog("Watch notification action: \(action)")
        case PacketType.mediaControl.rawValue:
            let command = packet.payload["command"]?.stringValue ?? "unknown"
            appendLog("Watch media command: \(command)")
        default:
            break
        }
    }

    private func triggerLocalAlert() {
        AudioServicesPlayAlertSound(SystemSoundID(1005))
        let generator = UINotificationFeedbackGenerator()
        generator.notificationOccurred(.warning)
    }

    private func appendLog(_ message: String) {
        let formatter = DateFormatter()
        formatter.dateFormat = "HH:mm:ss"
        let stamped = "[\(formatter.string(from: Date()))] \(message)"
        logs.insert(stamped, at: 0)
        if logs.count > 40 {
            logs.removeLast(logs.count - 40)
        }
    }

    private func stateDescription(_ state: CBManagerState) -> String {
        switch state {
        case .poweredOn: return "Powered On"
        case .poweredOff: return "Powered Off"
        case .unauthorized: return "Unauthorized"
        case .unsupported: return "Unsupported"
        case .resetting: return "Resetting"
        case .unknown: return "Unknown"
        @unknown default: return "Unknown"
        }
    }
}

extension WatchBridgeManager: CBCentralManagerDelegate {
    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        bluetoothStateText = stateDescription(central.state)
        appendLog("Bluetooth: \(bluetoothStateText)")
        if central.state == .poweredOn {
            if let peripheral = connectedPeripheral, peripheral.state == .connected {
                peripheral.delegate = self
                peripheral.discoverServices([BridgeUUIDs.bridgeService])
            } else {
                attemptAutoReconnect()
            }
        } else {
            isScanning = false
        }
    }

    func centralManager(_ central: CBCentralManager, willRestoreState dict: [String: Any]) {
        if let peripherals = dict[CBCentralManagerRestoredStatePeripheralsKey] as? [CBPeripheral],
           let peripheral = peripherals.first {
            connectedPeripheral = peripheral
            peripheral.delegate = self
            connectedWatchName = peripheral.name ?? "Galaxy Watch"
            isConnected = peripheral.state == .connected
            appendLog("Restored BLE peripheral state")
        }
    }

    func centralManager(
        _ central: CBCentralManager,
        didDiscover peripheral: CBPeripheral,
        advertisementData: [String: Any],
        rssi RSSI: NSNumber
    ) {
        let name = peripheral.name
            ?? (advertisementData[CBAdvertisementDataLocalNameKey] as? String)
            ?? "Wear OS Watch"
        let item = DiscoveredWatch(
            id: peripheral.identifier,
            peripheral: peripheral,
            name: name,
            rssi: RSSI.intValue
        )
        if let index = discoveredWatches.firstIndex(where: { $0.id == item.id }) {
            discoveredWatches[index] = item
        } else {
            discoveredWatches.append(item)
        }
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        isConnected = true
        connectedWatchName = peripheral.name ?? "Wear OS Watch"
        framer.reset()
        UserDefaults.standard.set(peripheral.identifier.uuidString, forKey: lastPeripheralKey)
        peripheral.delegate = self
        peripheral.discoverServices([BridgeUUIDs.bridgeService])
        appendLog("Connected to \(connectedWatchName ?? "Watch")")
    }

    func centralManager(
        _ central: CBCentralManager,
        didFailToConnect peripheral: CBPeripheral,
        error: Error?
    ) {
        isConnected = false
        appendLog("Connection failed: \(error?.localizedDescription ?? "Unknown")")
    }

    func centralManager(
        _ central: CBCentralManager,
        didDisconnectPeripheral peripheral: CBPeripheral,
        error: Error?
    ) {
        isConnected = false
        rxCharacteristic = nil
        txCharacteristic = nil
        watchBatteryLevel = nil
        framer.reset()
        appendLog("Disconnected from \(peripheral.name ?? "Watch")")
        if UserDefaults.standard.string(forKey: lastPeripheralKey) == peripheral.identifier.uuidString {
            central.connect(peripheral, options: nil)
        }
    }
}

extension WatchBridgeManager: CBPeripheralDelegate {
    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        if let error {
            appendLog("Service discovery error: \(error.localizedDescription)")
            return
        }
        guard let services = peripheral.services else { return }
        for service in services where service.uuid == BridgeUUIDs.bridgeService {
            peripheral.discoverCharacteristics(
                [BridgeUUIDs.rxCharacteristic, BridgeUUIDs.txCharacteristic],
                for: service
            )
        }
    }

    func peripheral(
        _ peripheral: CBPeripheral,
        didDiscoverCharacteristicsFor service: CBService,
        error: Error?
    ) {
        if let error {
            appendLog("Characteristic discovery error: \(error.localizedDescription)")
            return
        }
        guard let characteristics = service.characteristics else { return }
        for characteristic in characteristics {
            if characteristic.uuid == BridgeUUIDs.rxCharacteristic {
                rxCharacteristic = characteristic
            } else if characteristic.uuid == BridgeUUIDs.txCharacteristic {
                txCharacteristic = characteristic
                peripheral.setNotifyValue(true, for: characteristic)
            }
        }
    }

    func peripheral(
        _ peripheral: CBPeripheral,
        didUpdateNotificationStateFor characteristic: CBCharacteristic,
        error: Error?
    ) {
        if let error {
            appendLog("Notify subscription failed: \(error.localizedDescription)")
            return
        }
        if characteristic.uuid == BridgeUUIDs.txCharacteristic && characteristic.isNotifying {
            appendLog("Bridge channel ready")
            sendDeviceStatus()
        }
    }

    func peripheral(
        _ peripheral: CBPeripheral,
        didUpdateValueFor characteristic: CBCharacteristic,
        error: Error?
    ) {
        guard error == nil,
              characteristic.uuid == BridgeUUIDs.txCharacteristic,
              let data = characteristic.value else {
            return
        }
        let packets = framer.append(data)
        packets.forEach(handleIncomingPacket)
    }
}
