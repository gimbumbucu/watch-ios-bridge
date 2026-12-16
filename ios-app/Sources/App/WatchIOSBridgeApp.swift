import SwiftUI

@main
struct WatchIOSBridgeApp: App {
    @StateObject private var manager = WatchBridgeManager()

    var body: some Scene {
        WindowGroup {
            ContentView(manager: manager)
        }
    }
}
