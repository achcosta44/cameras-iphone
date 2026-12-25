// Protocolo da nuvem Yoosee/Gwell, adaptado de github.com/bukta-attila/ha-yoosee (licenca MIT, ver LICENCAS.md)
import CommonCrypto
import CryptoKit
import Foundation

typealias Bytes = [UInt8]

struct NuvemErro: Error, Equatable {
    var texto: String
    /// O servidor recusou a sessao guardada: vale entrar de novo na conta.
    var sessaoVencida = false
    /// E-mail ou senha errados: nao adianta insistir.
    var contaRecusada = false
}

func le<T: FixedWidthInteger>(_ v: T) -> Bytes { withUnsafeBytes(of: v.littleEndian) { Bytes($0) } }
func be<T: FixedWidthInteger>(_ v: T) -> Bytes { withUnsafeBytes(of: v.bigEndian) { Bytes($0) } }
func zeros(_ n: Int) -> Bytes { Bytes(repeating: 0, count: n) }
func aleatorio(_ n: Int) -> Bytes { (0..<n).map { _ in UInt8.random(in: 0...255) } }
func aleatorio32() -> UInt32 { UInt32.random(in: 1...UInt32.max) }
func agoraMs() -> UInt64 { UInt64(Date().timeIntervalSince1970 * 1000) }

extension Array where Element == UInt8 {
    func u16(_ o: Int) -> UInt16 { UInt16(self[o]) | UInt16(self[o + 1]) << 8 }
    func be16(_ o: Int) -> UInt16 { UInt16(self[o]) << 8 | UInt16(self[o + 1]) }
    func u32(_ o: Int) -> UInt32 { UInt32(u16(o)) | UInt32(u16(o + 2)) << 16 }
    func u64(_ o: Int) -> UInt64 { UInt64(u32(o)) | UInt64(u32(o + 4)) << 32 }
    func parte(_ a: Int, _ b: Int) -> Bytes { Bytes(self[a..<b]) }
    mutating func grava(_ dados: Bytes, em o: Int) { replaceSubrange(o..<(o + dados.count), with: dados) }
}

/// RC5 de 32 bits com 6 voltas.
final class RC5 {
    private let s: [UInt32]
    private static let voltas = 6

    init(_ chave: Bytes) {
        let t = 2 * (Self.voltas + 1)
        let c = Swift.max(1, (chave.count + 3) / 4)
        var l = [UInt32](repeating: 0, count: c)
        for i in stride(from: chave.count - 1, through: 0, by: -1) { l[i / 4] = (l[i / 4] << 8) &+ UInt32(chave[i]) }
        var s = [UInt32](repeating: 0xB7E1_5163, count: t)
        for i in 1..<t { s[i] = s[i - 1] &+ 0x9E37_79B9 }
        var i = 0, j = 0
        var a: UInt32 = 0, b: UInt32 = 0
        for _ in 0..<(3 * Swift.max(t, c)) {
            a = Self.rotl(s[i] &+ a &+ b, 3)
            s[i] = a
            b = Self.rotl(l[j] &+ a &+ b, a &+ b)
            l[j] = b
            i = (i + 1) % t
            j = (j + 1) % c
        }
        self.s = s
    }

    private static func rotl(_ x: UInt32, _ n: UInt32) -> UInt32 { let k = n & 31; return x << k | x >> (32 - k) }
    private static func rotr(_ x: UInt32, _ n: UInt32) -> UInt32 { let k = n & 31; return x >> k | x << (32 - k) }

    func cifra(_ d: inout Bytes, _ inicio: Int, blocos: Int) {
        for k in 0..<Swift.max(0, blocos) {
            let o = inicio + 8 * k
            var a = d.u32(o) &+ s[0], b = d.u32(o + 4) &+ s[1]
            for i in 1...Self.voltas {
                a = Self.rotl(a ^ b, b) &+ s[2 * i]
                b = Self.rotl(b ^ a, a) &+ s[2 * i + 1]
            }
            Self.poe(a, b, &d, o)
        }
    }

    func decifra(_ d: inout Bytes, _ inicio: Int, blocos: Int) {
        for k in 0..<Swift.max(0, blocos) {
            let o = inicio + 8 * k
            var a = d.u32(o), b = d.u32(o + 4)
            for i in stride(from: Self.voltas, through: 1, by: -1) {
                b = Self.rotr(b &- s[2 * i + 1], a) ^ a
                a = Self.rotr(a &- s[2 * i], b) ^ b
            }
            Self.poe(a &- s[0], b &- s[1], &d, o)
        }
    }

    private static func poe(_ a: UInt32, _ b: UInt32, _ d: inout Bytes, _ o: Int) {
        for i in 0..<4 {
            d[o + i] = UInt8(truncatingIfNeeded: a >> (8 * UInt32(i)))
            d[o + 4 + i] = UInt8(truncatingIfNeeded: b >> (8 * UInt32(i)))
        }
    }

    func cifrado(_ d: Bytes) -> Bytes { var x = d; cifra(&x, 0, blocos: d.count / 8); return x }
    func decifrado(_ d: Bytes) -> Bytes { var x = d; decifra(&x, 0, blocos: d.count / 8); return x }

    /// Variante de 64 bits, usada so na entrada das cameras de 10 digitos.
    static func cifra64(chave: Bytes, _ dados: Bytes) -> Bytes {
        func rot(_ x: UInt64, _ n: UInt64) -> UInt64 { let k = n & 63; return x << k | x >> (64 - k) }
        let t = 2 * (voltas + 1)
        var w = stride(from: 0, to: chave.count, by: 8).map { chave.u64($0) }
        var s = (0..<t).map { 0xB7E1_5162_8AED_2A6B &+ UInt64($0) &* 0x9E37_79B9_7F4A_7C15 }
        var i = 0, j = 0
        var a: UInt64 = 0, b: UInt64 = 0
        for _ in 0..<(3 * Swift.max(t, w.count)) {
            a = rot(s[i] &+ a &+ b, 3)
            s[i] = a
            b = rot(w[j] &+ a &+ b, a &+ b)
            w[j] = b
            i = (i + 1) % t
            j = (j + 1) % w.count
        }
        var saida = Bytes()
        for o in stride(from: 0, to: dados.count, by: 16) {
            var x = dados.u64(o) &+ s[0], y = dados.u64(o + 8) &+ s[1]
            for r in 1...voltas {
                x = rot(x ^ y, y) &+ s[2 * r]
                y = rot(y ^ x, x) &+ s[2 * r + 1]
            }
            saida += le(x) + le(y)
        }
        return saida
    }
}

enum Cifra {
    static let base = RC5(Bytes("www.gwell.cc".utf8))

    static func md5(_ d: Bytes) -> Bytes { Bytes(Insecure.MD5.hash(data: d)) }
    static func hex(_ d: Bytes) -> String { d.map { String(format: "%02x", $0) }.joined() }
    static func hmacMD5(_ chave: Bytes, _ d: Bytes) -> Bytes {
        Bytes(HMAC<Insecure.MD5>.authenticationCode(for: d, using: SymmetricKey(data: chave)))
    }
    static func hmacSHA1(_ chave: Bytes, _ d: Bytes) -> Bytes {
        Bytes(HMAC<Insecure.SHA1>.authenticationCode(for: d, using: SymmetricKey(data: chave)))
    }
    static func deHex(_ s: String) -> Bytes? {
        let c = Bytes(s.utf8)
        guard c.count % 2 == 0 else { return nil }
        var r = Bytes()
        for i in stride(from: 0, to: c.count, by: 2) {
            guard let b = UInt8(String(decoding: c[i..<(i + 2)], as: UTF8.self), radix: 16) else { return nil }
            r.append(b)
        }
        return r
    }

    static func resumo(_ d: Bytes) -> UInt32 {
        var h: UInt32 = 0x4E67_C6A7
        for b in d { h ^= h &* 32 &+ UInt32(b) &+ (h >> 2) }
        return h
    }

    private static func commonCrypto(_ alg: Int, _ opcoes: Int, _ chave: Bytes, _ iv: Bytes?, _ d: Bytes) -> Bytes {
        var saida = zeros(d.count + 16)
        let limite = saida.count
        var n = 0
        CCCrypt(CCOperation(kCCEncrypt), CCAlgorithm(alg), CCOptions(opcoes), chave, chave.count, iv, d, d.count, &saida, limite, &n)
        return Bytes(saida.prefix(n))
    }
    static func aesCBC(chave: Bytes, iv: Bytes, _ d: Bytes) -> Bytes { commonCrypto(kCCAlgorithmAES, 0, chave, iv, d) }

    /// Senha da camera, que vem embaralhada na lista de aparelhos da conta.
    static func senhaDaCamera(usuario: String, segredo: String) -> String? {
        guard let n = Int64(usuario), let d = Data(base64Encoded: segredo) else { return nil }
        let dados = Bytes(d)
        guard !dados.isEmpty, dados.count % 8 == 0 else { return nil }
        var semente = UInt32(truncatingIfNeeded: n) | 0x8000_0000
        for i in 0..<32 { semente = semente &* 0xDF7B_0817 &+ UInt32(i * 3 + 0x98E59) }
        var chave: Bytes = [0x8D, 0x0D, 0x0A, 0x37, 0x49, 0x7C, 0x9D, 0xCD]
        for i in 0..<2 {
            semente = semente &* 0x4408_7152 &+ UInt32(i * 2)
            chave.grava(le(chave.u32(i * 4) ^ semente), em: i * 4)
        }
        var claro = Bytes()
        for o in stride(from: 0, to: min(dados.count, 128), by: 8) {
            let bloco = (0..<8).map { dados[o + $0] ^ chave[$0] }
            claro += commonCrypto(kCCAlgorithmDES, kCCOptionECBMode, [0x8A, 0x0B, 0x05, 0x57, 0x39, 0x7E, 0x9A, 0xC1], nil, bloco)
        }
        if let fim = claro.firstIndex(of: 0) { claro = Bytes(claro[..<fim]) }
        guard claro.allSatisfy({ $0 < 128 }) else { return nil }
        return String(decoding: claro, as: UTF8.self).trimmingCharacters(in: .whitespacesAndNewlines)
    }

    /// Transforma a senha da camera no numero que o protocolo usa.
    static func numeroDaSenha(_ senha: String) -> UInt32 {
        let n = senha.count
        let soNumeros = senha.allSatisfy { $0.isASCII && $0.isNumber }
        guard n >= 6, n <= 30, !(soNumeros && n < 10) else { return UInt32(truncatingIfNeeded: Int64(senha) ?? 0) }
        let h = md5(Bytes(senha.utf8))
        var x = (h.beU32(0) ^ h.beU32(4) ^ h.beU32(8) ^ h.beU32(12)) % 999_999_999
        let tabela: [UInt32] = [0x177BCE1F, 0x4208ABFB, 0xBF50695E, 0x5C04BB9A, 0x13ECF425,
                                0x76C479AD, 0x5B63C382, 0xAC4217BE, 0x8567656A, 0x568CAAE0]
        for t in tabela {
            guard fraco(x % 999_999_999) else { break }
            x ^= t
        }
        return x % 999_999_999
    }

    private static func fraco(_ v: UInt32) -> Bool {
        let s = String(v).utf8.map { Int($0) }
        if s.count < 6 { return true }
        let passo = s[0] - s[1]
        return (1..<(s.count - 1)).allSatisfy { s[$0] - s[$0 + 1] == passo }
    }

    static func embaralhaSenha(_ v: UInt32) -> UInt32 {
        let fator = UInt32(bitPattern: -0x5D1C_6027)
        return (0..<0x11).reduce(v) { $0 &* fator &+ UInt32($1) }
    }

    /// RSA com expoente 3 e preenchimento PKCS#1. A chave do servidor e pequena demais para a funcao do iOS.
    static func rsa(_ dados: Bytes, modulo: Bytes) -> Bytes? {
        let k = modulo.count
        guard k % 4 == 0, dados.count <= k - 11, modulo.contains(where: { $0 != 0 }) else { return nil }
        let enchimento = (0..<(k - 3 - dados.count)).map { _ in UInt8.random(in: 1...255) }
        let n = palavras(modulo), m = palavras([0, 2] + enchimento + [0] + dados)
        let c = multiplica(multiplica(m, m, n), m, n)
        return c.reversed().flatMap { be($0) }
    }

    private static func palavras(_ b: Bytes) -> [UInt32] {
        stride(from: b.count - 4, through: 0, by: -4).map { b.beU32($0) }
    }
    private static func maiorOuIgual(_ a: [UInt32], _ b: [UInt32]) -> Bool {
        for i in stride(from: a.count - 1, through: 0, by: -1) where a[i] != b[i] { return a[i] > b[i] }
        return true
    }
    /// (a + b) mod n, com a e b menores que n
    private static func soma(_ a: [UInt32], _ b: [UInt32], _ n: [UInt32]) -> [UInt32] {
        var r = a
        var vai: UInt64 = 0
        for i in 0..<a.count {
            let t = UInt64(a[i]) + UInt64(b[i]) + vai
            r[i] = UInt32(truncatingIfNeeded: t)
            vai = t >> 32
        }
        if vai == 1 || maiorOuIgual(r, n) {
            var empresta: Int64 = 0
            for i in 0..<r.count {
                var t = Int64(r[i]) - Int64(n[i]) - empresta
                empresta = t < 0 ? 1 : 0
                if t < 0 { t += 1 << 32 }
                r[i] = UInt32(t)
            }
        }
        return r
    }
    private static func multiplica(_ a: [UInt32], _ b: [UInt32], _ n: [UInt32]) -> [UInt32] {
        var r = [UInt32](repeating: 0, count: n.count)
        for i in stride(from: a.count * 32 - 1, through: 0, by: -1) {
            r = soma(r, r, n)
            if a[i / 32] >> UInt32(i % 32) & 1 == 1 { r = soma(r, b, n) }
        }
        return r
    }
}

extension Array where Element == UInt8 {
    func beU32(_ o: Int) -> UInt32 { UInt32(be16(o)) << 16 | UInt32(be16(o + 2)) }
}
