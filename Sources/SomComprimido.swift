import AVFoundation

// O iOS nao abre AMR; estas funcoes vem do opencore-amr (ver amr.sh)
@_silgen_name("Decoder_Interface_init") private func amrComeca() -> UnsafeMutableRawPointer?
@_silgen_name("Decoder_Interface_exit") private func amrTermina(_ estado: UnsafeMutableRawPointer?)
@_silgen_name("Decoder_Interface_Decode")
private func amrAbre(_ estado: UnsafeMutableRawPointer?, _ quadro: UnsafePointer<UInt8>, _ saida: UnsafeMutablePointer<Int16>, _ ruim: Int32)

/// Abre o som comprimido que vem pela nuvem (AAC ou AMR).
final class SomComprimido {
    let taxa: Double
    private var aac: ConversorAAC?
    private var amr: UnsafeMutableRawPointer?

    /// Recebe o primeiro quadro, de onde sai a taxa do AAC.
    init?(aac usaAAC: Bool, primeiro: [UInt8]) {
        if usaAAC {
            guard let c = ConversorAAC(primeiro: primeiro) else { return nil }
            aac = c
            taxa = c.taxa
        } else {
            guard let estado = amrComeca() else { return nil }
            amr = estado
            taxa = 8000
        }
    }

    deinit { if let amr { amrTermina(amr) } }

    func abre(_ pacotes: [[UInt8]]) -> [Float] {
        if let aac { return pacotes.flatMap(aac.abre) }
        // tamanho de cada tipo de quadro AMR, com o cabecalho; 15 e silencio
        let tamanhos = [13, 14, 16, 18, 20, 21, 27, 32, 6]
        var tudo: [Float] = []
        for pacote in pacotes {
            guard let primeiro = pacote.first else { continue }
            let tipo = Int((primeiro >> 3) & 15)
            guard tipo == 15 || (tipo < tamanhos.count && pacote.count >= tamanhos[tipo]) else { continue }
            var amostras = [Int16](repeating: 0, count: 160)
            amrAbre(amr, pacote, &amostras, 0)
            tudo += amostras.map { Float($0) / 32768 }
        }
        return tudo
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
}

private final class ConversorAAC {
    let taxa: Double
    private let entrada: AVAudioFormat
    private let saida: AVAudioFormat
    private let conversor: AVAudioConverter

    init?(primeiro: [UInt8]) {
        let taxas: [Double] = [96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350]
        guard primeiro.count > 7, primeiro[0] == 0xFF, primeiro[1] & 0xF6 == 0xF0 else { return nil }
        let i = Int((primeiro[2] >> 2) & 15)
        guard i < taxas.count else { return nil }
        taxa = taxas[i]
        var d = AudioStreamBasicDescription()
        d.mFormatID = kAudioFormatMPEG4AAC
        d.mFormatFlags = AudioFormatFlags(MPEG4ObjectID.AAC_LC.rawValue)
        d.mSampleRate = taxas[i]
        d.mFramesPerPacket = 1024
        d.mChannelsPerFrame = 1
        guard let entrada = AVAudioFormat(streamDescription: &d),
              let saida = AVAudioFormat(standardFormatWithSampleRate: taxas[i], channels: 1),
              let conversor = AVAudioConverter(from: entrada, to: saida) else { return nil }
        self.entrada = entrada
        self.saida = saida
        self.conversor = conversor
    }

    func abre(_ pacote: [UInt8]) -> [Float] {
        guard !pacote.isEmpty, let aberto = AVAudioPCMBuffer(pcmFormat: saida, frameCapacity: 2048) else { return [] }
        let cheio = AVAudioCompressedBuffer(format: entrada, packetCapacity: 1, maximumPacketSize: pacote.count)
        cheio.data.copyMemory(from: pacote, byteCount: pacote.count)
        cheio.byteLength = UInt32(pacote.count)
        cheio.packetCount = 1
        cheio.packetDescriptions?.pointee = AudioStreamPacketDescription(
            mStartOffset: 0, mVariableFramesInPacket: 0, mDataByteSize: UInt32(pacote.count))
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
        guard let amostras = aberto.floatChannelData?[0] else { return [] }
        return Array(UnsafeBufferPointer(start: amostras, count: Int(aberto.frameLength)))
    }
}
