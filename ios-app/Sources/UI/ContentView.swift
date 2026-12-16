import SwiftUI

struct ContentView: View {
    @ObservedObject var manager: WatchBridgeManager
    @State private var sampleTitle: String = "Bridge Test"
    @State private var sampleMessage: String = "Notification from iPhone"

    var body: some View {
        NavigationStack {
            List {
                Section("Connection") {
                    LabeledContent("Bluetooth", value: manager.bluetoothStateText)
                    LabeledContent("Status", value: manager.isConnected ? "Connected" : "Disconnected")
                    if let name = manager.connectedWatchName, manager.isConnected {
                        LabeledContent("Watch", value: name)
                    }
                    if let battery = manager.watchBatteryLevel, manager.isConnected {
                        LabeledContent("Watch Battery", value: "\(battery)%")
                    }

                    if manager.isConnected {
                        Button("Disconnect", role: .destructive) {
                            manager.disconnect()
                        }
                    } else {
                        Button(manager.isScanning ? "Stop Scan" : "Scan for Watch") {
                            if manager.isScanning {
                                manager.stopScan()
                            } else {
                                manager.startScan()
                            }
                        }
                    }
                }

                if !manager.isConnected && !manager.discoveredWatches.isEmpty {
                    Section("Discovered Watches") {
                        ForEach(manager.discoveredWatches) { watch in
                            Button {
                                manager.connect(to: watch)
                            } label: {
                                HStack {
                                    Text(watch.name)
                                    Spacer()
                                    Text("\(watch.rssi) dBm")
                                        .foregroundStyle(.secondary)
                                        .font(.caption)
                                }
                            }
                        }
                    }
                }

                if manager.isConnected {
                    Section("Actions") {
                        Button("Ping Watch") {
                            manager.sendPing()
                        }
                        Button("Sync iPhone Battery") {
                            manager.sendDeviceStatus()
                        }
                        Button("Find Watch") {
                            manager.sendFindWatch()
                        }
                    }

                    Section("Test Notification") {
                        TextField("Title", text: $sampleTitle)
                        TextField("Message", text: $sampleMessage)
                        Button("Send Notification") {
                            manager.sendTestNotification(title: sampleTitle, message: sampleMessage)
                        }
                    }
                }

                Section("Activity Log") {
                    if manager.logs.isEmpty {
                        Text("No events yet")
                            .foregroundStyle(.secondary)
                    } else {
                        ForEach(Array(manager.logs.enumerated()), id: \.offset) { _, entry in
                            Text(entry)
                                .font(.caption.monospaced())
                        }
                    }
                }
            }
            .navigationTitle("Watch iOS Bridge")
        }
    }
}
