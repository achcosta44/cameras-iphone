import AVFoundation
import CoreImage
import UIKit

/// Tela que recebe os quadros prontos.
final class DisplayView: UIView {
    override class var layerClass: AnyClass { AVSampleBufferDisplayLayer.self }
    private var display: AVSampleBufferDisplayLayer { layer as! AVSampleBufferDisplayLayer }

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = .black
        display.videoGravity = .resizeAspect
        isUserInteractionEnabled = false
    }

    required init?(coder: NSCoder) { fatalError("nao usado") }

    func show(_ image: CVPixelBuffer) {
        if display.status == .failed { display.flush() }
        var format: CMVideoFormatDescription?
        guard CMVideoFormatDescriptionCreateForImageBuffer(
            allocator: kCFAllocatorDefault, imageBuffer: image, formatDescriptionOut: &format) == noErr,
              let format else { return }
        var timing = CMSampleTimingInfo(duration: .invalid,
                                        presentationTimeStamp: CMClockGetTime(CMClockGetHostTimeClock()),
                                        decodeTimeStamp: .invalid)
        var sample: CMSampleBuffer?
        guard CMSampleBufferCreateReadyWithImageBuffer(
            allocator: kCFAllocatorDefault, imageBuffer: image, formatDescription: format,
            sampleTiming: &timing, sampleBufferOut: &sample) == noErr, let sample else { return }
        if let list = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: true),
           let first = (list as NSArray).firstObject as? NSMutableDictionary {
            first[kCMSampleAttachmentKey_DisplayImmediately as NSString] = true
        }
        display.enqueue(sample)
    }
}

/// Uma camera: liga, desliga, troca SD/HD e reconecta sozinha se cair.
final class CameraStream: ObservableObject, Identifiable {
    enum Status: Equatable {
        case stopped, connecting, live
        case waiting(String)
        case wrongPassword
    }

    let id: String
    @Published private(set) var settings: CameraSettings
    @Published private(set) var status = Status.stopped
    @Published private(set) var hd = false

    let view: DisplayView
    /// Numero da ultima ordem da tela; avisos de ordens antigas sao ignorados.
    private var order = 0

    // Tudo abaixo e usado so na fila da camera
    private let queue: DispatchQueue
    private let audio = AudioPlayer()
    private var client: RTSPClient?
    private var decoder: VideoDecoder?
    private var media = RTSPClient.MediaInfo()
    private var soundOn = false
    private var attempt = 0
    private var activeOrder = 0
    private var failures = 0
    private var releasedAt = Date.distantPast
    private var lastFrameAt: Date?
    private var startedAt = Date()
    private var lastImage: CVPixelBuffer?

    init(settings: CameraSettings, view: DisplayView) {
        id = settings.id
        self.view = view
        self.settings = settings
        queue = DispatchQueue(label: "camera." + settings.id, qos: .userInteractive)
    }

    // MARK: Comandos da tela (fila principal)

    func start(hd: Bool) {
        self.hd = hd
        status = .connecting
        order += 1
        let number = order
        let settings = self.settings
        queue.async {
            self.activeOrder = number
            self.failures = 0
            self.connect(settings, hd: hd)
        }
    }

    func stop() {
        status = .stopped
        order += 1
        let number = order
        queue.async {
            self.activeOrder = number
            self.attempt += 1
            self.disconnect()
        }
    }

    func apply(_ new: CameraSettings) { settings = new }

    func setSound(_ on: Bool) {
        queue.async {
            self.soundOn = on
            if !on { self.audio.stop() }
        }
    }

    /// Foto do quadro que esta na tela, na qualidade atual.
    func snapshot() async -> Data? {
        await withCheckedContinuation { continuation in
            queue.async {
                guard let image = self.lastImage else {
                    continuation.resume(returning: nil)
                    return
                }
                let source = CIImage(cvPixelBuffer: image)
                let space = CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB()
                continuation.resume(returning: CIContext().jpegRepresentation(of: source, colorSpace: space))
            }
        }
    }

    // MARK: Conexao (fila da camera)

    private func disconnect() {
        if let client {
            client.stop()
            releasedAt = Date()
        }
        client = nil
        decoder = nil
        lastImage = nil
        lastFrameAt = nil
        audio.stop()
    }

    private func connect(_ settings: CameraSettings, hd: Bool) {
        attempt += 1
        let current = attempt
        disconnect()
        // a Porta da Rua so aceita uma conexao por vez: espera a anterior ser liberada
        let wait = max(0, 1.5 - Date().timeIntervalSince(releasedAt))
        queue.asyncAfter(deadline: .now() + wait) {
            guard current == self.attempt else { return }
            self.open(settings, hd: hd, current: current)
        }
    }

    private func open(_ settings: CameraSettings, hd: Bool, current: Int) {
        let client = RTSPClient(config: .init(
            host: settings.host, path: hd ? "/onvif1" : "/onvif2", user: settings.user,
            password: settings.withoutPassword ? "" : Keychain.password(for: settings.id),
            skipDescribe: settings.withoutPassword, wantAudio: hd), queue: queue)

        client.onReady = { [weak self] media in
            guard let self, current == self.attempt else { return }
            self.media = media
            let decoder = VideoDecoder(hevc: media.hevc)
            decoder.onFrame = { [weak self] image in self?.received(image) }
            self.decoder = decoder
        }
        client.onVideoPacket = { [weak self] packet in
            guard let self, current == self.attempt else { return }
            self.decoder?.add(packet: packet)
        }
        client.onAudioPacket = { [weak self] packet in
            guard let self, current == self.attempt, self.soundOn else { return }
            self.audio.play(packet: packet, rate: self.media.audioRate)
        }
        client.onFailure = { [weak self] failure in
            guard let self, current == self.attempt else { return }
            switch failure {
            case .wrongPassword:
                self.attempt += 1
                self.disconnect()
                self.publish(.wrongPassword)
            case .network(let reason):
                self.retry(settings, hd: hd, reason: reason)
            }
        }
        self.client = client
        startedAt = Date()
        client.start()
        watch(settings, hd: hd, current: current)
    }

    /// Confere de 2 em 2 segundos se a imagem continua chegando.
    private func watch(_ settings: CameraSettings, hd: Bool, current: Int) {
        queue.asyncAfter(deadline: .now() + 2) { [weak self] in
            guard let self, current == self.attempt else { return }
            let limit: TimeInterval = self.lastFrameAt == nil ? 18 : 8
            if Date().timeIntervalSince(self.lastFrameAt ?? self.startedAt) > limit {
                self.retry(settings, hd: hd, reason: "sem imagem")
            } else {
                self.watch(settings, hd: hd, current: current)
            }
        }
    }

    /// Espera cada vez mais entre as tentativas, para nao travar a camera.
    private func retry(_ settings: CameraSettings, hd: Bool, reason: String) {
        failures += 1
        attempt += 1
        let current = attempt
        disconnect()
        publish(.waiting(reason))
        let delay = min(30, 2 * pow(2, Double(min(failures, 5) - 1)))
        queue.asyncAfter(deadline: .now() + delay) { [weak self] in
            guard let self, current == self.attempt else { return }
            self.connect(settings, hd: hd)
        }
    }

    private func received(_ image: CVPixelBuffer) {
        let first = lastFrameAt == nil
        lastFrameAt = Date()
        lastImage = image
        if first {
            failures = 0
            publish(.live)
        }
        DispatchQueue.main.async { self.view.show(image) }
    }

    private func publish(_ new: Status) {
        let sender = activeOrder
        DispatchQueue.main.async {
            guard sender == self.order, self.status != .stopped else { return }
            self.status = new
        }
    }
}
