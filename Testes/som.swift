// Confere, no simulador do iPhone, se o app abre o som das duas cameras.
import AVFoundation

@_silgen_name("Encoder_Interface_init") private func codificador(_ dtx: Int32) -> UnsafeMutableRawPointer?
@_silgen_name("Encoder_Interface_Encode")
private func codifica(_ e: UnsafeMutableRawPointer?, _ modo: Int32, _ fala: UnsafePointer<Int16>,
                      _ saida: UnsafeMutablePointer<UInt8>, _ forca: Int32) -> Int32

@main
enum TesteDeSom {
    /// Quantas vezes o som cruza o zero por segundo, dividido por 2: a nota de um som puro.
    static func nota(_ a: ArraySlice<Float>, _ taxa: Double) -> Double {
        let v = Array(a)
        let cruzamentos = zip(v, v.dropFirst()).filter { ($0 < 0) != ($1 < 0) }.count
        return Double(cruzamentos) / 2 / (Double(v.count) / taxa)
    }

    static func confere(_ nome: String, _ ok: Bool, _ detalhe: String) {
        print("\(ok ? "ok" : "FALHOU") som \(nome): \(detalhe)")
        if !ok { exit(1) }
    }

    static func main() {
        let e = codificador(0)
        let quadros: [[UInt8]] = (0..<50).map { q in
            let fala = (0..<160).map { Int16(12000 * sin(2 * Double.pi * 440 * Double(q * 160 + $0) / 8000)) }
            var b = [UInt8](repeating: 0, count: 64)
            let n = codifica(e, 7, fala, &b, 0)
            return Array(b.prefix(Int(n)))
        }
        guard let amr = SomComprimido(aac: false, primeiro: quadros[0]) else { return confere("AMR", false, "nao abre") }
        let a = amr.abre(quadros)
        let n = nota(a.dropFirst(1600), amr.taxa), volume = a.dropFirst(1600).map(abs).max() ?? 0
        confere("AMR", quadros[0].count == 32 && a.count == 8000 && abs(n - 440) < 10 && volume > 0.2 && volume < 0.6,
                "\(a.count) amostras, nota \(n) Hz, volume \(volume)")
        confere("AMR com quadro cortado", amr.abre([Array(quadros[3].prefix(9)), []]).isEmpty, "ignorado")

        guard CommandLine.arguments.count > 1, let d = FileManager.default.contents(atPath: CommandLine.arguments[1]) else {
            return confere("AAC", false, "sem arquivo")
        }
        let partes = SomComprimido.quadrosAAC([UInt8](d))
        guard let aac = SomComprimido(aac: true, primeiro: [UInt8](d)) else { return confere("AAC", false, "nao abre") }
        let b = aac.abre(partes)
        confere("AAC", aac.taxa == 16000 && b.count > partes.count * 900 && (b.map(abs).max() ?? 0) > 0.05,
                "\(partes.count) quadros, \(b.count) amostras")
    }
}
