// SPDX-License-Identifier: MPL-2.0
import SwiftUI
@main
struct OpenSAABApp: App {
    @StateObject private var model = EmulatorModel()
    @Environment(\.scenePhase) private var scenePhase
    var body: some Scene {
        WindowGroup { SessionView(model: model).preferredColorScheme(.dark)
            .onChange(of: scenePhase) { _, phase in model.sceneActive(phase == .active) }
        }
    }
}
