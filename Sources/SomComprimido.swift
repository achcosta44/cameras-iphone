import AVFoundation

/// Abre o som comprimido que vem pela nuvem (AAC ou AMR).
final class SomComprimido {
    let taxa: Double
    private let entrada: AVAudioFormat
    private let saida: AVAudioFormat
    private let conversor: AVAudioConverter
    private let porPacote: Int

    /// Recebe o primeiro quadro, de onde sai a taxa do AAC. Falha se o iPhone nao souber abrir o formato.
    init?(aac: Bool, primeiro: [UInt8]) {
        var d = AudioStreamBasicDescription()
        d.mChannelsPerFrame = 1
        if aac {
            let taxas: [Double] = [96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350]
            guard primeiro.count > 7, primeiro[0] == 0xFF, primeiro[1] & 0xF6 == 0xF0 else { return nil }
            let i = Int((primeiro[2] >> 2) & 15)
            guard i < taxas.count else { return nil }
            taxa = taxas[i]
            porPacote = 1024
            d.mFormatID = kAudioFormatMPEG4AAC
            d.mFormatFlags = AudioFormatFlags(MPEG4ObjectID.AAC_LC.rawValue)
        } else {
            taxa = 8000
            porPacote = 160
            d.mFormatID = kAudioFormatAMR
        }
        d.mSampleRate = taxa
        d.mFramesPerPacket = UInt32(porPacote)
        guard let entrada = AVAudioFormat(streamDescription: &d),
              let saida = AVAudioFormat(standardFormatWithSampleRate: taxa, channels: 1),
              let conversor = AVAudioConverter(from: entrada, to: saida) else { return nil }
        self.entrada = entrada
        self.saida = saida
        self.conversor = conversor
    }

    /// Tira o cabecalho ADTS e separa os quadros que vierem colados.
    static func quadrosAAC(_ d: [UInt8]) -> [[UInt8]] {
        var saida: [[UInt8]] = []
        var p = 0
        while p + 7 < d.count, d[p] == 0xFF {
            let n = Int(d[p + 3] & 3) << 11 | Int(d[p + 4]) << 3 | Int(d[p + 5]) >> 5
            let cabeca = d[p + 1] & 1 != 0 ? 7 : 9
            guard n > cabeca, p + n <= d.count else { break }
            saida.append(Array(d[(p + cabeca)..<(p + n)]))
            p += n
        }
        return saida
    }

    func abre(_ pacotes: [[UInt8]]) -> [Float] {
        var tudo: [Float] = []
        for pacote in pacotes where !pacote.isEmpty {
            let cheio = AVAudioCompressedBuffer(format: entrada, packetCapacity: 1, maximumPacketSize: pacote.count)
            cheio.data.copyMemory(from: pacote, byteCount: pacote.count)
            cheio.byteLength = UInt32(pacote.count)
            cheio.packetCount = 1
            cheio.packetDescriptions?.pointee = AudioStreamPacketDescription(
                mStartOffset: 0, mVariableFramesInPacket: 0, mDataByteSize: UInt32(pacote.count))
            guard let aberto = AVAudioPCMBuffer(pcmFormat: saida, frameCapacity: AVAudioFrameCount(porPacote * 2)) else { continue }
            var usado = false
            var erro: NSError?
            conversor.convert(to: aberto, error: &erro) { _, estado in
                if usado {
                    estado.pointee = .noDataNow
                    return nil
                }
                usado = true
                estado.pointee = .haveData
                return cheio
            }
            if let amostras = aberto.floatChannelData?[0] {
                tudo += UnsafeBufferPointer(start: amostras, count: Int(aberto.frameLength))
            }
        }
        return tudo
    }
}
