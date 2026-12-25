// Protocolo da nuvem Yoosee/Gwell, adaptado de github.com/bukta-attila/ha-yoosee (licenca MIT, ver LICENCAS.md)
import Foundation

enum SomCodec { case amr, aac, alaw, outro }

enum Unidade {
    case video(Bytes, hevc: Bool)
    case som([Bytes], SomCodec)
}

private let marca: Bytes = [0xFF, 0xFF, 0xFF, 0x88]
private let maxQuadro = 4 << 20

private func temMarca(_ b: Bytes, _ p: Int) -> Bool {
    b[p] == 0xFF && b[p + 1] == 0xFF && b[p + 2] == 0xFF && b[p + 3] == 0x88
}

/// Separa os quadros de video e som que chegam juntos no mesmo fluxo.
protocol Separador: AnyObject {
    func alimenta(_ d: Bytes) -> [Unidade]
}

/// Cameras de 8 digitos.
final class SeparadorGwell: Separador {
    private var b = Bytes()

    func alimenta(_ d: Bytes) -> [Unidade] {
        b += d
        var saida: [Unidade] = []
        var p = 0
        while b.count - p >= 28 {
            guard temMarca(b, p) else { p += 1; continue }
            let versao = b[p + 4], tipo = b[p + 5], n = Int(b.u16(p + 6)), video = Int(b.u32(p + 8))
            if tipo == 1 || (tipo == 2 && n > 64) { p += 28; continue }
            guard n <= 64, video <= maxQuadro else { p += 4; continue }
            let tabela = p + 28, inicio = tabela + 2 * n * (versao & 1 == 1 ? 2 : 1)
            guard inicio <= b.count else { break }
            let tamanhos = (0..<n).map { Int(b.u16(tabela + 2 * $0)) }
            let fim = inicio + tamanhos.reduce(0, +) + video
            guard fim <= b.count else { break }
            var o = inicio
            var sons: [Bytes] = []
            for t in tamanhos { sons.append(b.parte(o, o + t)); o += t }
            if !sons.isEmpty { saida.append(.som(sons, .amr)) }
            if video > 0 { saida.append(.video(b.parte(o, fim), hevc: versao & 0x10 != 0)) }
            p = fim
        }
        b.removeFirst(p)
        return saida
    }
}

/// Cameras de 10 digitos (dois formatos possiveis).
final class SeparadorIoT: Separador {
    private var b = Bytes()
    private var versao = 0
    private var hevc = false
    private var som = SomCodec.outro
    private var pedacos: [UInt32: Bytes] = [:]

    func alimenta(_ d: Bytes) -> [Unidade] {
        b += d
        if versao == 0, b.count >= 4 { versao = temMarca(b, 0) ? 1 : 2 }
        var saida: [Unidade] = []
        var p = 0
        while b.count - p >= 8 {
            guard let n = versao == 1 ? v1(p, &saida) : v2(p, &saida) else { break }
            p += max(1, n)
        }
        b.removeFirst(p)
        return saida
    }

    private func formato(video: UInt8?, audio: UInt8?) {
        if let video { hevc = video == 5 }
        if let audio { som = audio == 4 ? .aac : audio == 5 ? .amr : audio == 1 ? .alaw : .outro }
    }

    /// nil = falta chegar mais; 0 = nao e um quadro
    private func v1(_ p: Int, _ saida: inout [Unidade]) -> Int? {
        let tipo = b[p + 5]
        guard temMarca(b, p), b[p + 4] <= 15, tipo <= 5 else { return 0 }
        let cabeca = tipo == 2 ? 8 : 28, resta = b.count - p
        guard resta >= cabeca else { return nil }
        let n = Int(b.u16(p + 6))
        if tipo == 1 || tipo == 5 {
            if tipo == 1 { formato(video: b[p + 18], audio: b[p + 8]) }
            return cabeca
        }
        if tipo >= 2 { return resta < cabeca + n ? nil : cabeca + n }
        let video = Int(b.u32(p + 8))
        guard video <= maxQuadro else { return 0 }
        guard resta >= cabeca + 2 * n else { return nil }
        let tamanhos = (0..<n).map { Int(b.u16(p + cabeca + 2 * $0)) }
        let total = cabeca + 2 * n + tamanhos.reduce(0, +) + video
        guard resta >= total else { return nil }
        var o = p + cabeca + 2 * n
        var sons: [Bytes] = []
        for t in tamanhos { sons.append(b.parte(o, o + t)); o += t }
        if !sons.isEmpty { saida.append(.som(sons, som)) }
        if video > 0 { saida.append(.video(b.parte(o, o + video), hevc: hevc)) }
        return total
    }

    private func v2(_ p: Int, _ saida: inout [Unidade]) -> Int? {
        let tipo = b[p], n = Int(b.u32(p + 4))
        guard b[p + 1] == 0, (0x80...0x83).contains(tipo) || (0xF0...0xF3).contains(tipo), n > 0, n <= maxQuadro else { return 0 }
        guard b.count - p >= 8 + n else { return nil }
        quadroV2(b.parte(p, p + 8 + n), &saida)
        return 8 + n
    }

    private func quadroV2(_ q: Bytes, _ saida: inout [Unidade]) {
        let tipo = q[0]
        if tipo >= 0xF0 {
            pedaco(tipo, q, &saida)
        } else if tipo == 0x81, q.count > 9 {
            var o = 10
            for _ in 0..<Int(q[9]) where o + 19 < q.count {
                if q[o + 2] <= 1 {
                    if q[o + 1] == 1 { formato(video: q[o + 12], audio: nil) }
                    if q[o + 1] == 2 { formato(video: nil, audio: q[o + 12]) }
                }
                o += 20
            }
        } else if tipo == 0x80, q.count >= 24, q[10] <= 1 {
            if q[8] & 1 != 0 {
                var o = 24
                for _ in 0..<Int(q[11] & 15) {
                    guard o + 8 <= q.count else { return }
                    let n = Int(q.u16(o))
                    guard o + 8 + n <= q.count else { return }
                    saida.append(.som([q.parte(o + 8, o + 8 + n)], som))
                    o += 8 + n
                }
            } else if q[8] & 2 != 0 {
                saida.append(.video(q.parte(24, q.count), hevc: hevc))
            }
        }
    }

    private func pedaco(_ tipo: UInt8, _ q: Bytes, _ saida: inout [Unidade]) {
        guard q.count >= 20 else { return }
        let id = q.u32(8), dados = q.parte(20, q.count)
        switch tipo {
        case 0xF0:
            if pedacos.count >= 8 { pedacos.removeAll() }
            pedacos[id] = dados
        case 0xF3:
            pedacos[id] = nil
        default:
            guard var tudo = pedacos[id] else { return }
            tudo += dados
            pedacos[id] = tipo == 0xF2 || tudo.count > maxQuadro ? nil : tudo
            if tipo == 0xF2, tudo.count > 8, tudo[0] < 0xF0, Int(tudo.u32(4)) == tudo.count - 8 { quadroV2(tudo, &saida) }
        }
    }
}
