// Mostra se o iOS (simulador) sabe abrir o som das duas cameras.
import AVFoundation

@main
enum TesteDeSom {
    static func main() {
        // quadro AMR de 12,2 kbps e o comeco de um AAC ADTS mono de 16 kHz
        let amr: [UInt8] = [0x3C] + (0..<31).map { UInt8(truncatingIfNeeded: $0 * 37 + 11) }
        if let s = SomComprimido(aac: false, primeiro: amr) {
            let a = s.abre(Array(repeating: amr, count: 10))
            print("AMR: abre, \(a.count) amostras, volume \(a.map(abs).max() ?? 0)")
        } else {
            print("AMR: o sistema nao abre")
        }
        guard CommandLine.arguments.count > 1, let d = FileManager.default.contents(atPath: CommandLine.arguments[1]) else { return }
        let quadros = SomComprimido.quadrosAAC([UInt8](d))
        if let s = SomComprimido(aac: true, primeiro: [UInt8](d)) {
            let a = s.abre(quadros)
            print("AAC: abre, \(quadros.count) quadros, \(a.count) amostras a \(s.taxa), volume \(a.map(abs).max() ?? 0)")
        } else {
            print("AAC: o sistema nao abre")
        }
    }
}
