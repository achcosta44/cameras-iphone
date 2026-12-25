import AVFoundation

/// Toca o som da camera em destaque. Usar sempre na mesma fila.
final class AudioPlayer {
    private var engine: AVAudioEngine?
    private var node: AVAudioPlayerNode?
    private var format: AVAudioFormat?
    private let lock = NSLock()
    private var queued: Double = 0
    private var comprimido: SomComprimido?
    private var semFormato = false

    private static let table: [Float] = (0..<256).map { value in
        let a = UInt8(value) ^ 0x55
        var t = Int(a & 0x0F) << 4
        let segment = Int(a & 0x70) >> 4
        switch segment {
        case 0: t += 8
        case 1: t += 0x108
        default: t = (t + 0x108) << (segment - 1)
        }
        return Float(a & 0x80 != 0 ? t : -t) / 32768
    }

    func play(packet p: [UInt8], rate: Double) {
        guard p.count > 12 else { return }
        let start = 12 + Int(p[0] & 0x0F) * 4
        guard start < p.count else { return }
        play(samples: p[start...].map { Self.table[Int($0)] }, rate: rate)
    }

    /// Som que vem pela nuvem.
    func play(frames: [Bytes], codec: SomCodec) {
        if codec == .alaw { return play(samples: frames.joined().map { Self.table[Int($0)] }, rate: 8000) }
        guard codec != .outro, !semFormato, let first = frames.first else { return }
        if comprimido == nil {
            comprimido = SomComprimido(aac: codec == .aac, primeiro: first)
            semFormato = comprimido == nil
        }
        guard let comprimido else { return }
        let packets = codec == .aac ? frames.flatMap(SomComprimido.quadrosAAC) : frames
        play(samples: comprimido.abre(packets), rate: comprimido.taxa)
    }

    private func play(samples values: [Float], rate: Double) {
        guard !values.isEmpty, prepare(rate: rate), let node, let format else { return }
        let count = values.count
        let seconds = Double(count) / rate

        // se acumular atraso, pula um pedaco para o som acompanhar a imagem
        lock.lock()
        let late = queued > 0.5
        if !late { queued += seconds }
        lock.unlock()
        if late { return }

        guard let buffer = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(count)),
              let samples = buffer.floatChannelData?[0] else { return }
        buffer.frameLength = AVAudioFrameCount(count)
        for i in 0..<count { samples[i] = values[i] }
        node.scheduleBuffer(buffer) { [weak self] in
            guard let self else { return }
            self.lock.lock()
            self.queued = max(0, self.queued - seconds)
            self.lock.unlock()
        }
        if !node.isPlaying { node.play() }
    }

    private func prepare(rate: Double) -> Bool {
        if let engine, let format, format.sampleRate == rate, engine.isRunning { return true }
        stop()
        guard let format = AVAudioFormat(standardFormatWithSampleRate: rate, channels: 1) else { return false }
        do {
            let audio = AVAudioSession.sharedInstance()
            try audio.setCategory(.playback, mode: .default, options: [.mixWithOthers])
            try audio.setActive(true)
            let engine = AVAudioEngine()
            let node = AVAudioPlayerNode()
            engine.attach(node)
            engine.connect(node, to: engine.mainMixerNode, format: format)
            try engine.start()
            self.engine = engine
            self.node = node
            self.format = format
            return true
        } catch {
            return false
        }
    }

    /// Esquece o formato do som; usar ao trocar de ligacao.
    func reset() {
        stop()
        comprimido = nil
        semFormato = false
    }

    func stop() {
        node?.stop()
        engine?.stop()
        node = nil
        engine = nil
        format = nil
        lock.lock()
        queued = 0
        lock.unlock()
    }
}
