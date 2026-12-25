import SwiftUI

@main
struct CamerasApp: App {
    @StateObject private var model = AppModel()
    @Environment(\.scenePhase) private var phase

    var body: some Scene {
        WindowGroup {
            MainView()
                .environmentObject(model)
                .preferredColorScheme(.dark)
                .onAppear { model.resume() }
                .onChange(of: phase) { new in
                    switch new {
                    case .active: model.resume()
                    case .background: model.pause()
                    default: break
                    }
                }
        }
    }
}
