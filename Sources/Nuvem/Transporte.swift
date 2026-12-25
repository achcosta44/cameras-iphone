// Protocolo da nuvem Yoosee/Gwell, adaptado de github.com/bukta-attila/ha-yoosee (licenca MIT, ver LICENCAS.md)
import Foundation

struct Endereco: Hashable {
    var ip: UInt32 // na ordem da rede
    var porta: UInt16

    init(ip: UInt32, porta: UInt16) { self.ip = ip; self.porta = porta }
    init(_ b: Bytes, _ o: Int, porta: UInt16) { ip = b.u32(o).littleEndian; self.porta = porta }
    var bytes: Bytes { le(ip) }

    static func resolve(_ host: String, porta: UInt16) -> [Endereco] {
        var dica = addrinfo()
        dica.ai_family = AF_INET
        dica.ai_socktype = SOCK_DGRAM
        var lista: UnsafeMutablePointer<addrinfo>?
        guard getaddrinfo(host, nil, &dica, &lista) == 0 else { return [] }
        defer { freeaddrinfo(lista) }
        var saida: [Endereco] = []
        var item = lista
        while let atual = item {
            if let sa = atual.pointee.ai_addr {
                let ip = sa.withMemoryRebound(to: sockaddr_in.self, capacity: 1) { $0.pointee.sin_addr.s_addr }
                let e = Endereco(ip: ip, porta: porta)
                if !saida.contains(e) { saida.append(e) }
            }
            item = atual.pointee.ai_next
        }
        return saida
    }
}

/// Socket UDP que conversa com varios enderecos (servidores da nuvem e camera).
final class SocketUDP {
    private let fd: Int32
    private var fonte: DispatchSourceRead?

    init?(fila: DispatchQueue, aoReceber: @escaping (Bytes, Endereco) -> Void) {
        let fd = socket(AF_INET, SOCK_DGRAM, 0)
        guard fd >= 0 else { return nil }
        self.fd = fd
        var tamanho: Int32 = 1 << 20
        setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &tamanho, socklen_t(MemoryLayout<Int32>.size))
        _ = fcntl(fd, F_SETFL, O_NONBLOCK)
        var local = Self.sockaddrDe(Endereco(ip: 0, porta: 0))
        let ok = withUnsafePointer(to: &local) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size)) }
        }
        guard ok == 0 else { close(fd); return nil }

        let fonte = DispatchSource.makeReadSource(fileDescriptor: fd, queue: fila)
        fonte.setEventHandler {
            var buffer = zeros(4096)
            while true {
                var de = sockaddr_in()
                var n = socklen_t(MemoryLayout<sockaddr_in>.size)
                let lidos = withUnsafeMutablePointer(to: &de) {
                    $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { recvfrom(fd, &buffer, 4096, 0, $0, &n) }
                }
                if lidos <= 0 { break }
                aoReceber(Bytes(buffer[0..<lidos]), Endereco(ip: de.sin_addr.s_addr, porta: UInt16(bigEndian: de.sin_port)))
            }
        }
        fonte.setCancelHandler { close(fd) }
        fonte.resume()
        self.fonte = fonte
    }

    private static func sockaddrDe(_ e: Endereco) -> sockaddr_in {
        var a = sockaddr_in()
        a.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        a.sin_family = sa_family_t(AF_INET)
        a.sin_port = e.porta.bigEndian
        a.sin_addr.s_addr = e.ip
        return a
    }

    func envia(_ d: Bytes, _ para: Endereco) {
        guard fonte != nil else { return }
        var a = Self.sockaddrDe(para)
        withUnsafePointer(to: &a) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                _ = sendto(fd, d, d.count, 0, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
    }

    var portaLocal: UInt16 { Self.nome(fd).porta }

    private static func nome(_ fd: Int32) -> Endereco {
        var a = sockaddr_in()
        var n = socklen_t(MemoryLayout<sockaddr_in>.size)
        withUnsafeMutablePointer(to: &a) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { _ = getsockname(fd, $0, &n) }
        }
        return Endereco(ip: a.sin_addr.s_addr, porta: UInt16(bigEndian: a.sin_port))
    }

    /// Endereco deste aparelho visto na direcao do servidor.
    static func meuEndereco(ate servidor: Endereco) -> UInt32 {
        let s = socket(AF_INET, SOCK_DGRAM, 0)
        guard s >= 0 else { return 0 }
        defer { close(s) }
        var a = sockaddrDe(servidor)
        withUnsafePointer(to: &a) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                _ = connect(s, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        return nome(s).ip
    }

    func fecha() {
        fonte?.cancel()
        fonte = nil
    }

    deinit { fecha() }
}

/// Entrega confiavel e em ordem por cima do UDP.
final class KCP {
    private struct Segmento {
        var sn: UInt32
        var dados: Bytes
        var reenvio: UInt32 = 0
        var rto: UInt32 = 0
        var pulado = 0
        var envios = 0
    }

    private static let cabecalho = 24, intervalo: UInt32 = 15
    private let conv: UInt32, mtu: Int, janela: Int
    private let saida: (Bytes) -> Void
    private var janelaRemota = 64
    private var sndUna: UInt32 = 0, sndNxt: UInt32 = 0, rcvNxt: UInt32 = 0
    private var filaEnvio: [Bytes] = []
    private var enviados: [Segmento] = []
    private var fora: [UInt32: Bytes] = [:]
    private var prontos: [Bytes] = []
    private var acks: [(UInt32, UInt32)] = []
    private var srtt = 0, rttvar = 0, rto: UInt32 = 200
    private var agora: UInt32 = 0, proximo: UInt32 = 0
    private var avisaJanela = false
    private(set) var morto = false

    init(conv: UInt32, mtu: Int = 1032, janela: Int = 64, saida: @escaping (Bytes) -> Void) {
        self.conv = conv
        self.mtu = mtu
        self.janela = janela
        self.saida = saida
    }

    private func dif(_ a: UInt32, _ b: UInt32) -> Int { Int(Int32(bitPattern: a &- b)) }

    func envia(_ m: Bytes) { filaEnvio.append(m) }

    /// Mensagens completas, na ordem.
    func recebidos() -> [Bytes] {
        var tudo: [Bytes] = []
        while !prontos.isEmpty {
            if prontos.count >= janela { avisaJanela = true }
            tudo += prontos
            prontos.removeAll(keepingCapacity: true)
            junta()
        }
        return tudo
    }

    private func junta() {
        while prontos.count < janela, let d = fora.removeValue(forKey: rcvNxt) {
            prontos.append(d)
            rcvNxt &+= 1
        }
    }

    func entrada(_ b: Bytes) {
        var p = 0
        while p + Self.cabecalho <= b.count {
            let c = b.u32(p), cmd = b[p + 4], wnd = Int(b.u16(p + 6)), ts = b.u32(p + 8)
            let sn = b.u32(p + 12), una = b.u32(p + 16), n = Int(b.u32(p + 20))
            p += Self.cabecalho
            guard n <= b.count - p, (81...84).contains(cmd) else { return }
            let dados = b.parte(p, p + n)
            p += n
            guard c == conv else { continue }
            janelaRemota = wnd
            enviados.removeAll { dif(una, $0.sn) > 0 }
            encolhe()
            switch cmd {
            case 82:
                let rtt = dif(agora, ts)
                if rtt >= 0 { mede(rtt) }
                confirma(sn)
            case 81:
                if dif(sn, rcvNxt &+ UInt32(janela)) < 0 {
                    acks.append((sn, ts))
                    if dif(sn, rcvNxt) >= 0, fora[sn] == nil {
                        fora[sn] = dados
                        junta()
                    }
                }
            case 83: avisaJanela = true
            default: break
            }
        }
    }

    private func encolhe() { sndUna = enviados.first?.sn ?? sndNxt }

    private func confirma(_ sn: UInt32) {
        guard dif(sn, sndUna) >= 0, dif(sn, sndNxt) < 0 else { return }
        for i in enviados.indices {
            if enviados[i].sn == sn { enviados.remove(at: i); break }
            if dif(sn, enviados[i].sn) > 0 { enviados[i].pulado += 1 }
        }
        encolhe()
    }

    private func mede(_ rtt: Int) {
        if srtt == 0 {
            srtt = rtt
            rttvar = rtt / 2
        } else {
            rttvar = (3 * rttvar + abs(rtt - srtt)) / 4
            srtt = max(1, (7 * srtt + rtt) / 8)
        }
        rto = UInt32(min(max(30, srtt + max(Int(Self.intervalo), 4 * rttvar)), 60000))
    }

    func descarrega() {
        var pacote = Bytes()
        let livre = UInt16(max(0, janela - prontos.count))
        func poe(_ cmd: UInt8, _ ts: UInt32, _ sn: UInt32, _ dados: Bytes) {
            if pacote.count + Self.cabecalho + dados.count > mtu, !pacote.isEmpty {
                saida(pacote)
                pacote = []
            }
            pacote += le(conv) + [cmd, 0] + le(livre) + le(ts) + le(sn)
            pacote += le(rcvNxt) + le(UInt32(dados.count)) + dados
        }
        for (sn, ts) in acks { poe(82, ts, sn, []) }
        acks.removeAll()
        if avisaJanela {
            poe(84, 0, 0, [])
            avisaJanela = false
        }
        let cabe = UInt32(min(janela, janelaRemota))
        while !filaEnvio.isEmpty, dif(sndNxt, sndUna &+ cabe) < 0 {
            enviados.append(Segmento(sn: sndNxt, dados: filaEnvio.removeFirst()))
            sndNxt &+= 1
        }
        for i in enviados.indices {
            if enviados[i].envios == 0 {
                enviados[i].rto = rto
            } else if dif(agora, enviados[i].reenvio) >= 0 {
                enviados[i].rto += rto / 2
            } else if enviados[i].pulado >= 2 {
                enviados[i].pulado = 0
            } else {
                continue
            }
            enviados[i].reenvio = agora &+ enviados[i].rto
            enviados[i].envios += 1
            poe(81, agora, enviados[i].sn, enviados[i].dados)
            if enviados[i].envios >= 20 { morto = true }
        }
        if !pacote.isEmpty { saida(pacote) }
    }

    func atualiza() {
        agora = UInt32(truncatingIfNeeded: DispatchTime.now().uptimeNanoseconds / 1_000_000)
        let d = dif(agora, proximo)
        if d >= 0 || d < -10000 {
            proximo = agora &+ Self.intervalo
            descarrega()
        }
    }
}
