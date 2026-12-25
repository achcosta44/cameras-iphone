import Photos
import SwiftUI

@MainActor
final class AppModel: ObservableObject {
    let streams: [CameraStream]
    @Published private(set) var mainID: String
    @Published private(set) var soundOn: Bool
    @Published private(set) var message: String?
    @Published private(set) var flash = false
    @Published private(set) var moving = false
    @Published var showSettings = false

    private var running = false
    private var messageNumber = 0

    init() {
        let cameras = CameraSettings.load()
        let saved = UserDefaults.standard.string(forKey: "main")
        streams = cameras.map { CameraStream(settings: $0, view: DisplayView()) }
        mainID = cameras.first { $0.id == saved }?.id ?? cameras[0].id
        soundOn = UserDefaults.standard.object(forKey: "som") as? Bool ?? true
        showSettings = missingPassword
    }

    var main: CameraStream { streams.first { $0.id == mainID } ?? streams[0] }

    private var missingPassword: Bool {
        streams.contains { !$0.settings.withoutPassword && $0.settings.nuvemID == nil && Keychain.password(for: $0.id).isEmpty }
    }

    // MARK: Ligar e desligar

    func resume() {
        guard !running else { return }
        running = true
        UIApplication.shared.isIdleTimerDisabled = true
        for stream in streams { stream.start(hd: stream.id == mainID) }
        updateSound()
    }

    func pause() {
        running = false
        UIApplication.shared.isIdleTimerDisabled = false
        streams.forEach { $0.stop() }
    }

    private func updateSound() {
        for stream in streams { stream.setSound(soundOn && stream.id == mainID) }
    }

    // MARK: Botoes

    func select(_ id: String) {
        guard id != mainID else { return }
        mainID = id
        UserDefaults.standard.set(id, forKey: "main")
        updateSound()
        guard running else { return }
        for stream in streams {
            let wantHD = stream.id == mainID
            if stream.hd != wantHD { stream.start(hd: wantHD) }
        }
    }

    func setHD(_ on: Bool, for stream: CameraStream) {
        guard running, stream.hd != on else { return }
        stream.start(hd: on)
    }

    func toggleSound() {
        soundOn.toggle()
        UserDefaults.standard.set(soundOn, forKey: "som")
        updateSound()
    }

    func move(_ direction: PTZ.Direction) {
        guard !moving else { return }
        moving = true
        let stream = main
        let host = stream.settings.host
        if stream.porNuvem {
            stream.gira(direction.nuvem)
            Task {
                try? await Task.sleep(nanoseconds: 1_300_000_000)
                moving = false
            }
            return
        }
        Task {
            let ok = await PTZ.move(host: host, direction)
            moving = false
            if !ok { say("A câmera não respondeu, tente de novo") }
        }
    }

    func takePhoto() {
        let stream = main
        Task {
            guard let data = await stream.snapshot() else {
                say("Ainda sem imagem para fotografar")
                return
            }
            flash = true
            try? await Task.sleep(nanoseconds: 60_000_000)
            withAnimation(.easeOut(duration: 0.35)) { flash = false }
            let access = await PHPhotoLibrary.requestAuthorization(for: .addOnly)
            guard access == .authorized || access == .limited else {
                say("Permita o acesso às Fotos em Ajustes > Câmeras")
                return
            }
            do {
                try await Self.saveToGallery(data)
                say("Foto salva na galeria ✓")
            } catch {
                say("Não consegui salvar a foto")
            }
        }
    }

    private nonisolated static func saveToGallery(_ data: Data) async throws {
        try await PHPhotoLibrary.shared().performChanges {
            PHAssetCreationRequest.forAsset().addResource(with: .photo, data: data, options: nil)
        }
    }

    func saveSettings(_ list: [CameraSettings], passwords: [String: String]) {
        CameraSettings.save(list)
        for item in list {
            Keychain.set(passwords[item.id] ?? "", for: item.id)
            streams.first { $0.id == item.id }?.apply(item)
        }
        showSettings = false
        pause()
        resume()
    }

    private func say(_ text: String) {
        messageNumber += 1
        let number = messageNumber
        message = text
        Task {
            try? await Task.sleep(nanoseconds: 3_000_000_000)
            if number == messageNumber { message = nil }
        }
    }
}
