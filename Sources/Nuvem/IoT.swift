// Protocolo da nuvem Yoosee/Gwell, adaptado de github.com/bukta-attila/ha-yoosee (licenca MIT, ver LICENCAS.md)
import Foundation

/// Cameras com identificacao de 10 digitos.
final class ClienteIoT: ClienteNuvem {
    private struct Quadro {
        var sessao: Bool
        var tipo: UInt8
        var id: UInt64
        var seq: UInt32
        var ref: UInt32
        var opcoes: UInt32
        var corpo: Bytes
    }

    private struct Pedido {
        var seq: UInt32
        var soAck: Bool
        var fim: (Quadro, Endereco) -> Void
    }

    private enum Op {
        static let fixo: UInt32 = 1 << 16, sessao: UInt32 = 2 << 16
        static let pedeAck: UInt32 = 1 << 18, pedeResposta: UInt32 = 2 << 18
        static let ack: UInt32 = 1 << 20, resposta: UInt32 = 1 << 21
        static let prova: UInt32 = 1 << 22, hora: UInt32 = 1 << 24
    }

    static let host = "list.iotvideo.cloudlinks.cn"

    private let eu: UInt64, ficha: Bytes, aparelho: UInt64
    private let host: String, porta: UInt16
    private var seq = aleatorio32()
    private var pedidos: [UInt8: Pedido] = [:]
    private var servidor: Endereco?
    private var chave: RC5?
    private var sessao: UInt64 = 0
    private var meuIP: UInt32 = 0, minhaPorta: UInt16 = 0
    private var contador: UInt32 = 0
    private var intervalo = 50.0

    // ligacao com a camera
    private let link = UInt32.random(in: 1...0xFF_FFFF)
    private let fluxo = aleatorio32()
    private let chaveMidia = aleatorio(8)
    private let cifraMidia: RC5
    private let parametro: Bytes
    private var candidatos: [(Endereco, Bool)] = []
    private var caminho: (Endereco, Bool)?
    private var rodada: UInt32 = 0
    private var dados: KCP!
    private var controle: KCP!
    private var restoDados = Bytes(), restoControle = Bytes()
    private var aceito = false, chegouVideo = false
    // setas: "apertou" comeca a girar e "soltou" para
    private var girando: UInt8?
    private var toque = 0
    private var soltando: UInt32?
    private let separador = SeparadorIoT()

    /// `ficha` sao os 64 bytes da chave de acesso da conta.
    init?(acesso: String, ficha: Bytes, aparelho: UInt64, fila: DispatchQueue,
          host: String = ClienteIoT.host, porta: UInt16 = 51701) {
        guard ficha.count >= 64 else { return nil }
        if let n = UInt64(acesso) { eu = n } else if let n = Int64(acesso) { eu = UInt64(bitPattern: n) } else { return nil }
        self.ficha = ficha
        self.aparelho = aparelho
        self.host = host
        self.porta = porta
        cifraMidia = RC5(chaveMidia)
        var p = zeros(32)
        p[0] = 2
        p.grava(le(UInt16(0x36DB)), em: 23)
        parametro = p
        super.init(fila: fila)
    }

    // MARK: Quadros

    private static func selados(_ f: Bytes) -> Int {
        let op = f.u32(0x14)
        return Int(f.u16(2)) - 24 - (op & Op.prova != 0 ? 80 : 0) - (op & Op.hora != 0 ? 16 : 0)
    }

    private static func soma(_ f: Bytes) -> UInt32 {
        var v = f.u32(20) & 0xFF_FFFF
        for o in [0, 4, 8, 12] { v ^= f.u32(o) }
        var o = 24
        let fim = 24 + selados(f) / 4 * 4
        while o + 4 <= fim {
            v ^= f.u32(o)
            o += 4
        }
        return v
    }

    private func chaveDo(_ f: Bytes) -> RC5? {
        f[0x16] & 3 == 1 ? RC5(f.parte(0, 4) + f.parte(0x14, 0x17) + [0]) : chave
    }

    private static func cruza(_ f: inout Bytes) {
        for i in 0..<8 { f[4 + i] ^= f[12 + i] }
    }

    private func proximo() -> UInt32 {
        seq &+= 1
        return seq
    }

    private static func claro(sessao: Bool, _ tipo: UInt8, _ id: UInt64, _ seq: UInt32, _ op: UInt32, _ corpo: Bytes) -> Bytes {
        var f: Bytes = [sessao ? 0x7E : 0x7F, tipo]
        f += le(UInt16(24 + corpo.count))
        f += le(id)
        f += le(seq)
        f += zeros(4)
        f += le(op)
        f += corpo
        f.grava(le(soma(f)), em: 0x10)
        return f
    }

    private func sela(_ claro: Bytes) -> Bytes {
        var f = claro
        guard let c = chaveDo(f) else { return f }
        c.cifra(&f, 12, blocos: 1)
        c.cifra(&f, 24, blocos: Self.selados(f) / 8)
        Cifra.base.cifra(&f, 4, blocos: 1)
        Self.cruza(&f)
        return f
    }

    private func decodifica(_ d: Bytes) -> Quadro? {
        guard d.count >= 24, d[0] == 0x7F || d[0] == 0x7E, Int(d.u16(2)) == d.count, Self.selados(d) >= 0 else { return nil }
        var f = d
        if f[0x16] & 3 != 0 {
            guard let c = chaveDo(f) else { return nil }
            Self.cruza(&f)
            Cifra.base.decifra(&f, 4, blocos: 1)
            c.decifra(&f, 12, blocos: 1)
            c.decifra(&f, 24, blocos: Self.selados(f) / 8)
        }
        let op = f.u32(0x14)
        guard op & Op.resposta != 0 || f.u32(0x10) == Self.soma(f) else { return nil }
        // so listas compridas vem compactadas, e o app nao usa nenhuma
        let compactado = op & 1 != 0 && op & (Op.ack | Op.pedeAck | Op.resposta) == Op.pedeAck
        return Quadro(sessao: f[0] == 0x7E, tipo: f[1], id: f.u64(4), seq: f.u32(12), ref: f.u32(0x10), opcoes: op,
                      corpo: compactado ? [] : f.parte(24, f.count))
    }

    private static func sal() -> UInt32 { UInt32.random(in: 0...0x7FFF) << 1 }

    /// Mensagem comum depois da entrada.
    private func mensagem(_ tipo: UInt8, _ corpo: Bytes, seq: UInt32, op: UInt32) -> Bytes {
        sela(Self.claro(sessao: true, tipo, sessao, seq, Op.sessao | op | Self.sal(), corpo))
    }

    private func pede(_ tipo: UInt8, _ quadro: Bytes, seq: UInt32, para: [Endereco], cada: Double = 0.6, vezes: Int,
                      soAck: Bool = false, erro: String, _ fim: @escaping (Quadro, Endereco) -> Void) {
        pedidos[tipo] = Pedido(seq: seq, soAck: soAck, fim: fim)
        func tenta(_ n: Int) {
            guard self.pedidos[tipo]?.seq == seq else { return }
            if n == vezes {
                self.falha(erro)
                return
            }
            for e in para { self.udp?.envia(quadro, e) }
            self.depois(cada) { tenta(n + 1) }
        }
        tenta(0)
    }

    // MARK: Entrada

    override func comeca() {
        guard abreSocket({ [weak self] d, de in self?.chegou(d, de) }) else { return }
        resolve([host], porta: porta) { [weak self] enderecos in
            guard let self else { return }
            let s = self.proximo()
            let q = self.sela(Self.claro(sessao: false, 0x15, self.eu, s, Op.fixo, [1] + zeros(15)))
            self.pede(0x15, q, seq: s, para: enderecos, vezes: 9, erro: "a nuvem não respondeu") { [weak self] r, _ in
                self?.escolheServidor(r.corpo)
            }
        }
    }

    private func escolheServidor(_ b: Bytes) {
        guard b.count >= 8, b.count >= 8 + Int(b[6]) * 36, b[6] > 0 else { return falha("a nuvem não indicou servidor") }
        let lista = (0..<Int(b[6])).map { i in Endereco(b, 8 + 36 * i, porta: b.be16(8 + 36 * i + 24)) }
        let s = proximo()
        var corpo = le(UInt16(2)) + le(UInt16(0))
        corpo += le(agoraMs())
        corpo += zeros(32)
        let q = sela(Self.claro(sessao: false, 0x01, eu, s, Op.fixo, corpo))
        pede(0x01, q, seq: s, para: lista, vezes: 9, erro: "nenhum servidor da nuvem respondeu") { [weak self] _, de in
            self?.servidor = de
            self?.certifica(de)
        }
    }

    private static func chaveDoSorteio(_ n: Bytes) -> Bytes {
        var a: UInt32 = 0, c: UInt32 = 0x1505, d: UInt32 = 0
        for b in n {
            a = a &* 0x83 &+ UInt32(b)
            c = c &* 0x21 &+ UInt32(b)
            d = d &* 0x1003F &+ UInt32(b)
        }
        return le(a) + le(Cifra.resumo(n)) + le(c) + le(d)
    }

    private func prova(_ claro: Bytes) -> Bytes {
        let publica = ficha.parte(0, 48), sorteio = aleatorio(12)
        let tudo = sorteio + publica
        var total: UInt16 = 0
        for o in stride(from: 0, to: 60, by: 2) { total = total &+ tudo.u16(o) }
        let cabeca = [1, 1] as Bytes + le(total) + sorteio
        let mac = Cifra.hmacMD5(ficha.parte(48, 64), claro.parte(12, 20) + cabeca + publica)
        let iv = Bytes("iotVideo".utf8) + zeros(8)
        return cabeca + Cifra.aesCBC(chave: Self.chaveDoSorteio(sorteio), iv: iv, publica) + mac
    }

    private func certifica(_ de: Endereco) {
        let material = aleatorio(32), s = proximo()
        var corpo = le(UInt16(1)) + le(UInt16(0))
        corpo += le(Cifra.resumo(material))
        corpo += RC5.cifra64(chave: ficha.parte(48, 64), material)
        corpo += le(UInt32(0x408))
        corpo += le(agoraMs())
        corpo += zeros(8 + 80)
        let op = Op.fixo | Op.pedeAck | Op.pedeResposta | Op.prova | Op.hora | Self.sal()
        var f = Self.claro(sessao: false, 0x0C, eu, s, op, corpo)
        f.grava(prova(f), em: f.count - 80)
        pede(0x0C, sela(f), seq: s, para: [de], vezes: 16, erro: "a nuvem não respondeu à entrada") { [weak self] r, _ in
            guard let self else { return }
            guard r.corpo.count >= 12, r.corpo.u16(2) == 0 else { return self.falha("sessão vencida", vencida: true) }
            self.sessao = r.corpo.u64(4)
            self.chave = RC5(material)
            self.meuIP = SocketUDP.meuEndereco(ate: de)
            self.minhaPorta = self.udp?.portaLocal ?? 0
            self.apresenta(de)
        }
    }

    private func apresenta(_ de: Endereco) {
        let s = proximo()
        var corpo = le(UInt16(0x3E))
        corpo += [0, 2] as Bytes
        corpo += le(UInt32(0x002E_062F))
        corpo += le(UInt32(0x2810_0000))
        corpo += zeros(20)
        corpo += [1, 0, 0, 0, 0x80, 0x08] as Bytes
        let q = mensagem(0xA6, corpo, seq: s, op: Op.pedeAck | Op.pedeResposta)
        pede(0xA6, q, seq: s, para: [de], vezes: 30, erro: "a nuvem não completou a entrada") { [weak self] r, _ in
            guard let self else { return }
            guard r.corpo.count >= 4, r.corpo.u16(2) == 0 else { return self.falha("a nuvem recusou a entrada") }
            self.batimento()
            self.sempre(cada: { [weak self] in self?.intervalo ?? 50 }) { [weak self] in self?.batimento() }
            self.liga()
        }
    }

    private func batimento() {
        guard let servidor else { return }
        contador += 1
        let s = proximo()
        var corpo = le(UInt16(2))
        corpo += be(minhaPorta)
        corpo += le(meuIP)
        corpo += [0, 4] as Bytes
        corpo += zeros(10)
        corpo += le(contador)
        let q = mensagem(0xA0, corpo, seq: s, op: Op.pedeResposta)
        pede(0xA0, q, seq: s, para: [servidor], cada: 2, vezes: 10, erro: "a nuvem parou de responder") { [weak self] r, _ in
            if r.corpo.count > 9, (10...60).contains(r.corpo[9]) { self?.intervalo = Double(r.corpo[9]) }
        }
    }

    // MARK: Ligacao com a camera

    private func liga() {
        guard let servidor else { return }
        passo = 1
        let s = proximo()
        var corpo = le(UInt16(0x0581)) + le(UInt16(0))
        corpo += le(link)
        corpo += le(eu)
        corpo += le(aparelho)
        for v in [0, 1, 0, minhaPorta, 0, 0] as [UInt16] { corpo += le(v) }
        corpo += zeros(4)
        corpo += le(meuIP)
        corpo += zeros(16 + 36)
        corpo += chaveMidia
        for v in [0, fluxo, 1, 1] as [UInt32] { corpo += le(v) }
        corpo += parametro
        corpo.append(2)
        let q = mensagem(0xA4, corpo, seq: s, op: Op.pedeAck)
        pede(0xA4, q, seq: s, para: [servidor], vezes: 10, soAck: true, erro: "a nuvem não aceitou a chamada") { [weak self] _, _ in
            self?.depois(9) { [weak self] in if self?.passo == 1 { self?.falha("a câmera não atendeu") } }
        }
    }

    private func recebeuCaminhos(_ b: Bytes) {
        guard passo == 1, b.count >= 0x62, b.u32(4) == link else { return }
        let n = min(Int(b[0x60]), 16)
        guard b.count >= 0x62 + 16 * n else { return }
        let casa = Endereco(b, 0x4C, porta: b.u16(0x42))
        if casa.porta != 0, casa.ip != 0 { candidatos.append((casa, false)) }
        for i in 0..<n {
            let o = 0x62 + 16 * i
            let soTCP = b.u16(o + 8) & 4 != 0
            let portas = soTCP ? [b.u16(o + 10)] : [b.be16(o + 10), b.u16(o + 10)]
            for p in portas where p != 0 {
                let e = Endereco(b, o + 12, porta: p)
                if !candidatos.contains(where: { $0.0 == e && $0.1 }) { candidatos.append((e, true)) }
            }
        }
        guard !candidatos.isEmpty else { return falha("sem caminho até a câmera") }
        dados = KCP(conv: link, mtu: 888, janela: 256) { [weak self] in self?.manda($0) }
        controle = KCP(conv: link | 0x8000_0000, mtu: 888, janela: 256) { [weak self] in self?.manda($0) }
        passo = 2
        mede()
        depois(8) { [weak self] in if self?.passo == 2 { self?.falha("sem caminho até a câmera") } }
    }

    private static func pacote(_ dados: Bytes, _ tipo: UInt8, para: UInt64?) -> Bytes {
        let dentro = para.map { le($0) + dados } ?? dados
        let n = 6 + dentro.count
        let tamanho = UInt16((n & 7) | ((n >> 3) << 8))
        var x: UInt16 = 0
        for i in 0..<min(12, dentro.count / 2) {
            let v = dentro.u16(2 * i)
            x ^= (v << UInt16(i)) | (v >> UInt16(16 - i))
        }
        return [0xC0, tipo] as Bytes + le(tamanho) + le(x ^ tamanho) + dentro
    }

    private func envia(_ d: Bytes, _ tipo: UInt8, _ e: Endereco, ponte: Bool) {
        udp?.envia(Self.pacote(d, tipo | (ponte ? 0x20 : 0x10), para: ponte ? aparelho : nil), e)
    }

    private func manda(_ d: Bytes) {
        if let caminho { envia(d, 0, caminho.0, ponte: caminho.1) }
    }

    private static func medida(_ tipo: UInt8, link: UInt32, op: UInt32, de: UInt64, para: UInt64, rodada: UInt32, hora: UInt64,
                               rota: UInt32, tamanho: UInt32, vivo: UInt8, fluxo: UInt32) -> Bytes {
        var m: Bytes = [0, tipo, 0x44, 0]
        m += le(link)
        m += le(op)
        m += le(de)
        m += le(para)
        m += le(rodada)
        m += le(hora)
        m += zeros(8)
        m += le(rota)
        m += le(tamanho)
        m += zeros(8)
        m += [2, vivo, 0, 0] as Bytes
        m += le(fluxo)
        return m
    }

    /// Testa os caminhos ate a camera e, depois, mantem o escolhido aberto.
    private func mede() {
        rodada += 1
        let ativo = caminho != nil
        for (e, ponte) in caminho.map({ [$0] }) ?? candidatos {
            let m = Self.medida(1, link: link, op: 8, de: eu, para: aparelho, rodada: rodada, hora: agoraMs(),
                                rota: ponte ? 0 : 4, tamanho: 72, vivo: ativo ? 2 : 1, fluxo: fluxo)
            envia(m, 0x80, e, ponte: ponte)
        }
        depois(ativo ? 2 : rodada < 4 ? 0.1 : 0.3) { [weak self] in self?.mede() }
    }

    private func daCamera(_ d: Bytes, _ de: Endereco) {
        guard passo >= 2, d.count >= 6 else { return }
        let n = Int(d[2] & 7) | (Int(d[3]) << 3), ponte = d[1] & 0x60 != 0, inicio = ponte ? 14 : 6
        guard inicio + 24 <= n, n <= d.count else { return }
        let p = d.parte(inicio, n)
        guard d[1] & 0x80 != 0 else {
            guard p.u32(0) & 0x7FFF_FFFF == link else { return }
            controle.entrada(p)
            dados.entrada(p)
            escoa()
            return
        }
        guard p.u32(4) & 0x7FFF_FFFF == link else { return }
        if p[1] == 1 {
            let m = p + zeros(max(0, 72 - p.count))
            let tamanho = min(max(Int(m.u32(52)), 0x44), p.count)
            let r = Self.medida(2, link: m.u32(4), op: 0, de: m.u64(20), para: m.u64(12), rodada: m.u32(28), hora: m.u64(32),
                                rota: m.u32(48), tamanho: UInt32(tamanho), vivo: 0, fluxo: 0)
            envia(Bytes((r + zeros(max(0, tamanho - r.count))).prefix(tamanho)), 0x80, de, ponte: ponte)
        } else if p[1] == 2, caminho == nil, !ponte || candidatos.contains(where: { $0.0 == de && $0.1 }) {
            caminho = (de, ponte)
            pedeVideo()
        }
    }

    // MARK: Video

    private func comando(_ c: UInt32) -> Bytes {
        var r: Bytes = [3, c == 1 ? 2 : 0, 76, 0]
        for v in [fluxo, c, 0, 1, 1] as [UInt32] { r += le(v) }
        r += parametro
        r += zeros(6)
        for v in [0, 1, 0] as [UInt16] { r += le(v) }
        r += zeros(8)
        return r
    }

    private func pedeVideo() {
        passo = 3
        sempre(cada: { 0.01 }) { [weak self] in
            guard let self else { return }
            self.dados.atualiza()
            self.controle.atualiza()
            self.escoa()
            if self.dados.morto || self.controle.morto { self.falha("a ligação caiu") }
        }
        insiste(cada: 0.5, vezes: 24, erro: "a câmera não liberou o vídeo") { [weak self] in
            guard let self else { return }
            self.controle.envia(self.comando(1))
        }
    }

    private func escoa() {
        for m in controle.recebidos() {
            restoControle += m
            registros(&restoControle).forEach { registro($0.0, $0.1) }
        }
        for m in dados.recebidos() {
            restoDados += m
            for (tipo, corpo) in registros(&restoDados) {
                registro(tipo, corpo)
                guard vivo else { return }
            }
        }
    }

    private func registros(_ b: inout Bytes) -> [(UInt8, Bytes)] {
        var saida: [(UInt8, Bytes)] = []
        var p = 0
        while b.count - p >= 4 {
            let n = Int(b.u16(p + 2))
            guard n >= 4 else {
                falha("dados ilegíveis da câmera")
                return []
            }
            guard b.count - p >= n else { break }
            let corpo = b.parte(p + 4, p + n)
            saida.append((b[p], b[p] == 2 || b[p] == 4 ? cifraMidia.decifrado(corpo) : corpo))
            p += n
        }
        b.removeFirst(p)
        return saida
    }

    private func registro(_ tipo: UInt8, _ corpo: Bytes) {
        guard vivo else { return }
        if tipo == 4 {
            for u in separador.alimenta(corpo) {
                if case .video = u { chegouVideo = true }
                aoReceber?(u)
                guard vivo else { return }
            }
        } else if tipo == 3, corpo.count >= 12, corpo.u32(0) == fluxo {
            switch corpo.u32(4) {
            case 2 where !aceito:
                aceito = true
                passo = 4
                dados.envia(comando(6))
                depois(2) { [weak self] in
                    guard let self, !self.chegouVideo else { return }
                    let r: Bytes = [4, 2, 32, 0]
                    self.dados.envia(r + self.cifraMidia.cifrado(zeros(28)))
                }
            case 3: falha("a câmera recusou o vídeo")
            case 4: falha("a câmera encerrou o vídeo")
            default: break
            }
        }
    }

    override func gira(_ opcao: UInt8) {
        guard vivo, aceito else { return }
        if girando != opcao {
            solta()
            soltando = nil
            girando = opcao
            _ = seta(opcao, soltou: false)
        }
        // com a seta segurada, novos pedidos chegam antes deste prazo e o giro continua
        toque += 1
        let n = toque
        depois(0.35) { [weak self] in if let self, n == self.toque { self.solta() } }
    }

    // Setas adaptadas de github.com/lucas-fsousa/CommunityCamGuard (licenca MIT, ver LICENCAS.md)
    private func seta(_ opcao: UInt8, soltou: Bool) -> (Bytes, UInt32) {
        let texto = "{\"type\":2,\"data\":{\"dir\":\(opcao),\"touchType\":\(soltou ? 1 : 0)}}"
        var recado: Bytes = [1, 0xFF, 0, 0]
        recado += aleatorio(4)
        recado += Bytes(texto.utf8)
        var corpo = le(UInt32(2))
        corpo += le(aparelho)
        corpo += le(eu)
        corpo += le(UInt32.random(in: 0...0x7FFF_FFFF))
        corpo += le(UInt16(recado.count))
        corpo += zeros(2)
        corpo += recado
        let s = proximo()
        let q = mensagem(0xB9, corpo, seq: s, op: Op.pedeAck)
        if let servidor { udp?.envia(q, servidor) }
        return (q, s)
    }

    private func solta() {
        guard let opcao = girando else { return }
        let (q, s) = seta(opcao, soltou: true)
        girando = nil
        soltando = s
        // a camera so para quando recebe: repete ate confirmar
        depois(0.3) { [weak self] in self?.reenvia(q, s, 1) }
    }

    private func reenvia(_ q: Bytes, _ s: UInt32, _ n: Int) {
        guard soltando == s, n <= 5, let servidor else { return }
        udp?.envia(q, servidor)
        depois(0.3) { [weak self] in self?.reenvia(q, s, n + 1) }
    }

    private func respostaDaSeta(_ b: Bytes) {
        guard b.count >= 36, b.u64(12) == aparelho, b[28] == 1, let servidor else { return }
        var corpo = zeros(4)
        corpo += b[12..<20]
        corpo += b[4..<12]
        corpo += b[20..<24]
        corpo += zeros(4)
        udp?.envia(mensagem(0xBA, corpo, seq: proximo(), op: Op.pedeAck), servidor)
    }

    override func despede() {
        pedidos.removeAll()
        guard passo >= 1, let servidor else { return }
        solta()
        var corpo = le(UInt32(1))
        corpo += le(aparelho)
        corpo += le(eu)
        corpo += aleatorio(4)
        corpo += zeros(4)
        for v in [0, link, link, 0x4E22] as [UInt32] { corpo += le(v) }
        corpo += zeros(8)
        udp?.envia(mensagem(0xB9, corpo, seq: proximo(), op: Op.pedeAck), servidor)
    }

    // MARK: Entrada de dados

    private func chegou(_ d: Bytes, _ de: Endereco) {
        guard vivo, let primeiro = d.first else { return }
        if primeiro == 0xC0 { return daCamera(d, de) }
        guard let q = decodifica(d) else { return }
        if q.sessao ? q.id != sessao : (q.tipo == 0x0A && q.id != eu) { return }

        let ack = q.opcoes & Op.ack != 0
        if !ack, q.opcoes & Op.pedeAck != 0 {
            let modo = (q.opcoes >> 16) & 3 == 1 ? Op.fixo : Op.sessao
            let corpo = le(UInt16(4)) + zeros(6)
            udp?.envia(sela(Self.claro(sessao: q.sessao, q.tipo, q.sessao ? q.id : eu, q.seq, Op.ack | modo, corpo)), de)
        }
        if q.tipo == 0x0A { return falha("outro aparelho entrou na mesma conta") }

        let b = q.corpo
        if !ack, q.tipo == 0xA3 { return recebeuCaminhos(b) }
        if !ack, q.tipo == 0xA5 {
            guard b.count >= 0x1E, b.u64(0x10) == aparelho else { return }
            switch b.u16(0x1C) {
            case 0, 8050: return
            case 8000: return falha("a câmera está desligada ou sem internet")
            case let codigo: return falha("a câmera recusou a chamada (\(codigo))")
            }
        }
        if ack, q.tipo == 0xB9 {
            if q.seq == soltando { soltando = nil }
            return
        }
        if !ack, q.tipo == 0xB9 {
            if b.count >= 4, b.u32(0) == 2 { return respostaDaSeta(b) }
            if b.count >= 0x2C, b[0] & 1 != 0, [0, 2, 3, 4, 9].contains(b[0x1C]), b.u32(0x20) == link {
                falha("a câmera encerrou a chamada")
            }
            return
        }

        let tipo = ack ? q.tipo : q.tipo &- 1
        guard let pedido = pedidos[tipo] else { return }
        if ack {
            guard q.seq == pedido.seq, b.count >= 4 else { return }
            let codigo = b.u16(2)
            if codigo != 0 {
                return falha("a nuvem recusou (\(codigo))", vencida: tipo == 0x0C && (codigo == 1 || codigo == 4))
            }
            guard pedido.soAck else { return }
        } else if q.opcoes & Op.resposta != 0, q.ref != pedido.seq {
            return
        }
        pedidos[tipo] = nil
        pedido.fim(q, de)
    }
}
