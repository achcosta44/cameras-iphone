// Protocolo da nuvem Yoosee/Gwell, adaptado de github.com/bukta-attila/ha-yoosee (licenca MIT, ver LICENCAS.md)
import Foundation

/// Cameras com identificacao de 8 digitos.
final class ClienteGwell: ClienteNuvem {
    struct Conta {
        var usuario: UInt32
        var codigos: Bytes // 8 bytes
        var sessao: Bytes  // 8 bytes
    }

    private struct Quadro {
        var tipo: UInt8
        var id: UInt32
        var opcoes: UInt8
        var avisos: UInt16
        var resposta: UInt32
        var corpo: Bytes
        var claro: Bytes
        var confirma: Bool { opcoes & 0x10 != 0 }
        var responde: Bool { opcoes & 0x20 != 0 }
        var pedeConfirmacao: Bool {
            let proc = (opcoes >> 2) & 3
            return !confirma && (responde ? proc != 0 : proc & 1 != 0)
        }
    }

    private struct Chave: Hashable { var tipo: UInt8; var id: UInt32; var ack: Bool }

    static let hosts = ["p2p1.cloudlinks.cn", "p2p2.cloudlinks.cn", "p2p3.cloud-links.net", "p2p4.cloud-links.net",
                        "p2p5.cloudlinks.cn", "p2p6.cloudlinks.cn", "p2p7.cloudlinks.cn", "p2p8.cloudlinks.cn",
                        "p2p9.cloudlinks.cn", "p2p10.cloudlinks.cn"]

    private let conta: Conta, aparelho: UInt64, senha: UInt32, definicao: UInt32
    private let hosts: [String], porta: UInt16
    private var servidor: Endereco?
    private var etiqueta: Bytes = [0, 0]
    private var chave: RC5?
    private var proximoId = UInt32.random(in: 0...0x3FFF_FFFF)
    private let inicio = Date()
    private var esperando: [Chave: (Quadro?) -> Void] = [:]

    // ligacao com a camera
    private let link = aleatorio32()
    private var direto: Endereco?
    private var pontes: [Endereco] = []
    private var diretoOk = false
    private var ponteOk: Endereco?
    private var rodada: UInt32 = 0
    private var controle: KCP!
    private var midia: KCP!
    private let fluxo = aleatorio32()
    private var aceito = false
    private let separador = SeparadorGwell()

    init(conta: Conta, aparelho: UInt64, senha: String, hd: Bool, fila: DispatchQueue,
         hosts: [String] = ClienteGwell.hosts, porta: UInt16 = 51701) {
        self.conta = conta
        self.aparelho = aparelho
        self.senha = Cifra.embaralhaSenha(Cifra.numeroDaSenha(senha))
        definicao = hd ? 1 : 2
        self.hosts = hosts
        self.porta = porta
        super.init(fila: fila)
    }

    // MARK: Quadros do servidor

    private static func soma(_ f: Bytes) -> UInt32 {
        [0, 4, 8, 12, 20].reduce(UInt32(0)) { $0 &+ f.u32($1) }
    }

    private func cripto(_ quadro: Bytes, cifrar: Bool) -> Bytes? {
        var f = quadro
        let c: RC5
        switch f[0x14] & 3 {
        case 0: return f
        case 1: c = RC5(f.parte(0, 4) + f.parte(0x14, 0x18))
        case 2:
            guard let chave else { return nil }
            c = chave
        default: return nil
        }
        let blocos = (min(Int(f.u16(2)), f.count) - 24) / 8
        if cifrar {
            Cifra.base.cifra(&f, 4, blocos: 1)
            c.cifra(&f, 12, blocos: 1)
            c.cifra(&f, 24, blocos: blocos)
        } else {
            Cifra.base.decifra(&f, 4, blocos: 1)
            c.decifra(&f, 12, blocos: 1)
            c.decifra(&f, 24, blocos: blocos)
        }
        return f
    }

    private func novoId() -> UInt32 {
        proximoId &+= 1
        return proximoId
    }

    /// proc: 0 nada, 1 pede confirmacao, 2 pede resposta, 3 os dois
    private func monta(_ tipo: UInt8, _ corpo: Bytes, proc: UInt8, avisos: UInt16 = 0, fixo: Bool = false, id: UInt32,
                       comCodigo: Bool? = nil, b15: UInt8? = nil) -> Bytes {
        let modo: UInt8 = fixo || chave == nil ? 1 : 2
        let codigo = comCodigo ?? (modo == 1 && tipo != 0x03)
        let dados = codigo ? corpo + conta.codigos : corpo
        let extra: UInt8 = b15 ?? ((UInt8.random(in: 0...63) << 2) | (codigo ? 1 : 0))
        var f: Bytes = [0x7F, tipo]
        f += le(UInt16(24 + dados.count))
        f += le(conta.usuario)
        f += zeros(4)
        f += le(id)
        f += zeros(4)
        f.append(modo | (proc << 2))
        f.append(extra)
        f += le(avisos)
        f += dados
        f.grava(le(Self.soma(f)), em: 0x10)
        return cripto(f, cifrar: true) ?? f
    }

    private func decodifica(_ d: Bytes) -> Quadro? {
        guard d.count >= 24, let f = cripto(d, cifrar: false) else { return nil }
        let n = Int(f.u16(2))
        guard n >= 24, n <= f.count, f[0x14] & 0x20 != 0 || f.u32(0x10) == Self.soma(f) else { return nil }
        return Quadro(tipo: f[1], id: f.u32(12), opcoes: f[0x14], avisos: f.u16(0x16), resposta: f.u32(0x10),
                      corpo: f.parte(24, n), claro: f)
    }

    private func confirmacao(_ q: Quadro) -> Bytes {
        let modo: UInt8 = q.opcoes & 3 == 1 || chave == nil ? 1 : 2
        var p: Bytes = [0x7F, q.tipo, 24, 0]
        p += q.claro.parte(4, 16)
        p += zeros(4)
        p += [modo | 0x10, 0, 0, 0] as Bytes
        p.grava(le(Self.soma(p)), em: 0x10)
        return cripto(p, cifrar: true) ?? p
    }

    /// Manda e repete ate chegar a resposta (ou a confirmacao, quando nao ha resposta).
    private func pede(_ tipo: UInt8, _ quadro: Bytes, id: UInt32, resposta: UInt8?, vezes: Int = 5,
                      _ fim: @escaping (Quadro?) -> Void) {
        let c = Chave(tipo: resposta ?? tipo, id: id, ack: resposta == nil)
        esperando[c] = fim
        func tenta(_ n: Int) {
            guard self.esperando[c] != nil else { return }
            if n == vezes {
                let aviso = self.esperando.removeValue(forKey: c)
                aviso?(nil)
                return
            }
            if let servidor = self.servidor { self.udp?.envia(quadro, servidor) }
            self.depois(1) { tenta(n + 1) }
        }
        tenta(0)
    }

    // MARK: Entrada

    override func comeca() {
        guard abreSocket({ [weak self] d, de in self?.chegou(d, de) }) else { return }
        resolve(hosts, porta: porta) { [weak self] enderecos in
            guard let self else { return }
            self.passo = 1
            let q = self.monta(0x2B, zeros(12), proc: 0, fixo: true, id: 0, comCodigo: false, b15: 0)
            self.insiste(cada: 2, vezes: 3, erro: "a nuvem não respondeu") { [weak self] in
                for e in enderecos { self?.udp?.envia(q, e) }
            }
        }
    }

    private func escolheServidor(_ b: Bytes) {
        guard passo == 1, b.count >= 12 else { return }
        etiqueta = b.parte(0, 2)
        var lista: [Endereco] = []
        for i in 0..<Int(b[6]) {
            let o = 12 + 12 * i
            if o + 8 <= b.count { lista.append(Endereco(b, o, porta: b.be16(o + 4))) }
        }
        guard !lista.isEmpty else { return falha("a nuvem não indicou servidor") }
        passo = 2
        insiste(cada: 2, vezes: 3, erro: "nenhum servidor da nuvem respondeu") { [weak self] in
            guard let self else { return }
            let q = self.monta(0x01, le(agoraMs()), proc: 0, fixo: true, id: self.novoId(), comCodigo: true, b15: 0)
            for e in lista { self.udp?.envia(q, e) }
        }
    }

    private func apresenta(_ de: Endereco) {
        guard passo == 2 else { return }
        servidor = de
        passo = 3
        mandaInfo()
        batimento()
        certifica { [weak self] in
            self?.sempre(cada: { 50 }) { [weak self] in self?.batimento() }
            self?.liga()
        }
    }

    private func mandaInfo() {
        var corpo = zeros(48)
        corpo.grava([0x2F, 0x06, 0x2E, 0x00, 0x01, 0x06, 0x03], em: 0)
        corpo[14] = 2
        corpo[16] = 3
        corpo[28] = 0x25
        if let servidor { udp?.envia(monta(0x81, corpo, proc: 0, id: novoId()), servidor) }
    }

    private func batimento() {
        let id = novoId()
        var corpo = zeros(20)
        corpo.grava(etiqueta, em: 1)
        corpo[4] = 4
        pede(0x21, monta(0x21, corpo, proc: 2, id: id), id: id, resposta: 0x22) { [weak self] r in
            guard let self, let r else { return }
            if r.avisos & 8 != 0 { self.certifica {} }
            if r.avisos & 4 != 0 { self.mandaInfo() }
        }
    }

    private func certifica(_ pronto: @escaping () -> Void) {
        chave = nil
        let id = novoId()
        let corpo = conta.codigos + conta.sessao + le(UInt32(0xD4D7_9C1A))
        let q = monta(0x03, corpo, proc: 3, avisos: 1, fixo: true, id: id)
        pede(0x03, q, id: id, resposta: 0x04) { [weak self] r in
            guard let self else { return }
            guard let r else { return self.falha("a nuvem não respondeu à entrada") }
            if r.avisos == 3 || r.avisos == 4 { return self.falha("sessão vencida", vencida: true) }
            let b = r.corpo
            guard b.count >= 8, b.u16(4) > 0, b.count >= 8 + Int(b.u16(4)) else {
                return self.falha("a nuvem recusou a entrada")
            }
            self.mandaChave(b.parte(0, 4), modulo: b.parte(8, 8 + Int(b.u16(4))), pronto)
        }
    }

    private func mandaChave(_ ficha: Bytes, modulo: Bytes, _ pronto: @escaping () -> Void) {
        let agora = UInt32(Date().timeIntervalSince1970)
        var material = le(UInt32(inicio.timeIntervalSince1970))
        material += le(agora / 7200)
        material += le(conta.usuario)
        material += zeros(4)
        material += conta.codigos
        material += zeros(8)
        guard let selado = Cifra.rsa(material, modulo: modulo) else { return falha("chave da nuvem inválida") }
        var corpo = ficha
        corpo += le(Cifra.resumo(material))
        corpo += le(UInt16(selado.count))
        corpo += selado
        let id = novoId()
        pede(0x05, monta(0x05, corpo, proc: 3, avisos: 1, fixo: true, id: id), id: id, resposta: 0x06) { [weak self] r in
            guard let self else { return }
            guard let r, r.avisos == 0 else { return self.falha("a nuvem recusou a chave") }
            self.chave = RC5(material)
            pronto()
        }
    }

    // MARK: Ligacao com a camera

    private func liga() {
        let alvo = UInt32(truncatingIfNeeded: aparelho)
        var busca = zeros(16)
        busca[6] = 1
        busca.grava(le(alvo), em: 8)
        let idBusca = novoId()
        pede(0x2D, monta(0x2D, busca, proc: 2, avisos: 1, id: idBusca), id: idBusca, resposta: 0x2E, vezes: 2) { _ in }

        passo = 4
        var corpo = zeros(0x60)
        corpo.grava(le(link), em: 0)
        corpo.grava(le(UInt64(conta.usuario)), em: 4)
        corpo.grava(le(UInt64(alvo)), em: 12)
        corpo[0x16] |= 1
        corpo.grava(le(senha), em: 0x50)
        let id = novoId()
        pede(0x25, monta(0x25, corpo, proc: 1, avisos: 2, id: id), id: id, resposta: nil, vezes: 3) { [weak self] r in
            guard let self, self.passo == 4, r == nil else { return }
            self.falha("a nuvem não aceitou a chamada")
        }
        depois(13) { [weak self] in if self?.passo == 4 { self?.falha("a câmera não atendeu") } }
    }

    private func recebeuCaminhos(_ b: Bytes) {
        guard passo == 4, b.count >= 0x50, b.u32(0) == link else { return }
        let n = Int(b.u16(0x4E))
        guard b.count >= 0x50 + 16 * n else { return }
        direto = Endereco(b, 0x38, porta: b.be16(0x34))
        pontes = (0..<n).map { i in
            let o = 0x50 + 16 * i
            return Endereco(b, o + 12, porta: b.u16(o + 10))
        }
        controle = KCP(conv: link | 0x8000_0000) { [weak self] in self?.manda($0) }
        midia = KCP(conv: link & 0x7FFF_FFFF) { [weak self] in self?.manda($0) }
        passo = 5
        chama()
        depois(0.03) { [weak self] in self?.chama() }
        depois(0.041) { [weak self] in self?.chama() }
        sempre(cada: { 2 }) { [weak self] in self?.chama() }
        depois(9) { [weak self] in if self?.passo == 5 { self?.falha("sem caminho até a câmera") } }
    }

    private static func pacote(_ tipo: UInt8, _ dados: Bytes, para: UInt64? = nil) -> Bytes {
        var f = zeros(4)
        if let para { f += le(para) }
        f += dados
        let n = f.count
        f[0] = (tipo << 3) | UInt8(n & 7)
        f[1] = UInt8(n >> 3)
        var x = f.u16(0)
        for j in 0..<12 {
            let o = 4 + 2 * j
            var v: UInt16 = 0
            if o + 2 <= n { v = f.u16(o) } else if o < n { v = UInt16(f[o]) }
            x ^= (v << UInt16(j)) | (v >> UInt16(16 - j))
        }
        f.grava(le(x), em: 2)
        return f
    }

    private func toque(direto: Bool) -> Bytes {
        var p: Bytes = [0, 1, 0x44, 0]
        p += le(link)
        p += le(UInt32(1))
        p += le(UInt64(conta.usuario))
        p += le(aparelho)
        p += le(rodada)
        p += le(agoraMs())
        p += zeros(8)
        p += le(UInt32(direto ? 3 : 0))
        p += le(UInt32(0x44))
        p += le(UInt16(0))
        p += le(UInt16(0x05FB))
        p += le(UInt32(truncatingIfNeeded: UInt64(inicio.timeIntervalSince1970 * 1000)))
        p += le(UInt32(2))
        return p
    }

    private func chama() {
        rodada += 1
        if let direto { udp?.envia(Self.pacote(0x19, toque(direto: true)), direto) }
        let q = Self.pacote(0x1A, toque(direto: false), para: aparelho)
        for e in pontes { udp?.envia(q, e) }
    }

    private func manda(_ d: Bytes) {
        if diretoOk, let direto {
            udp?.envia(Self.pacote(0x11, d), direto)
        } else if let ponteOk {
            udp?.envia(Self.pacote(0x12, d, para: aparelho), ponteOk)
        }
    }

    private func daCamera(_ d: Bytes, _ de: Endereco) {
        guard passo >= 5, d.count >= 4, (Int(d[1]) << 3) | Int(d[0] & 7) == d.count else { return }
        let viaPonte = d[0] & 0x30 != 0
        let inicio = viaPonte ? 12 : 4
        guard d.count >= inicio else { return }
        let p = d.parte(inicio, d.count)
        if d[0] & 0x40 != 0 {
            guard p.count >= 0x44, p[0] == 0, p[1] == 1 || p[1] == 2, p.u16(2) == 0x44, p.u32(4) == link else { return }
            if p[1] == 1 {
                var r: Bytes = [0, 2, 0x44, 0]
                r += le(link)
                r += zeros(4)
                r += le(UInt64(conta.usuario))
                r += p.parte(12, 20)
                r += p.parte(28, 40)
                r += zeros(12)
                r += le(UInt32(viaPonte ? 0x44 : 0))
                r += zeros(12)
                udp?.envia(viaPonte ? Self.pacote(0x1A, r, para: aparelho) : Self.pacote(0x19, r), de)
            } else if viaPonte {
                if ponteOk == nil { ponteOk = de }
            } else if !diretoOk {
                direto = de
                diretoOk = true
            }
            if passo == 5, diretoOk || ponteOk != nil { pedeVideo() }
        } else if d[0] >> 3 == 0x11 || d[0] >> 3 == 0x13 {
            controle.entrada(p)
            midia.entrada(p)
            escoa()
        }
    }

    // MARK: Video

    private func comando(_ sub: UInt32, senha: UInt32) -> Bytes {
        var r: Bytes = [3, 0, 52, 0]
        r += le(fluxo)
        r += le(sub)
        r += zeros(4)
        r += le(UInt32(1))
        r += le(UInt32(0x0101_0101))
        r += le(definicao)
        r += zeros(4)
        r += le(senha)
        r += zeros(16)
        return r
    }

    private func pedeVideo() {
        passo = 6
        sempre(cada: { 0.015 }) { [weak self] in
            guard let self else { return }
            self.controle.atualiza()
            self.midia.atualiza()
            self.escoa()
            if self.controle.morto || self.midia.morto { self.falha("a ligação caiu") }
        }
        insiste(cada: 0.12, vezes: 45, erro: "a câmera não liberou o vídeo") { [weak self] in
            guard let self else { return }
            self.controle.envia(self.comando(1, senha: self.senha))
        }
    }

    private static func abre(_ m: Bytes) -> (UInt8, Bytes)? {
        guard m.count >= 4 else { return nil }
        let n = Int(m.u16(2))
        guard n >= 4, n <= m.count else { return nil }
        var r = m.parte(0, n)
        if r[1] & 1 != 0, n >= 8 { RC5(r.parte(0, 8)).decifra(&r, 8, blocos: (n - 8) / 8) }
        return (r[0], r.parte(4, n))
    }

    private func escoa() {
        for m in controle.recebidos() {
            guard let (tipo, corpo) = Self.abre(m), tipo == 3, corpo.count == 48, corpo.u32(0) == fluxo else { continue }
            if corpo.u32(4) == 2, !aceito {
                aceito = true
                passo = 7
                midia.envia(comando(6, senha: 0))
                controle.envia(comando(1, senha: senha))
            } else if corpo.u32(4) == 4 {
                return falha("a câmera encerrou o vídeo")
            }
        }
        for m in midia.recebidos() {
            guard let (tipo, corpo) = Self.abre(m), tipo == 4 else { continue }
            for u in separador.alimenta(corpo) {
                aoReceber?(u)
                guard vivo else { return }
            }
        }
    }

    override func gira(_ opcao: UInt8) {
        guard vivo, aceito else { return }
        var r: Bytes = [4, (UInt8.random(in: 0...15) << 4) | 1, 32, 0]
        r += Self.blocoDeGiro(opcao)
        RC5(r.parte(0, 8)).cifra(&r, 8, blocos: 3)
        midia.envia(r)
    }

    override func despede() {
        esperando.removeAll()
        guard passo >= 6 else { return }
        var r: Bytes = [3, 0, 52, 0]
        r += le(fluxo)
        r += le(UInt32(4))
        r += zeros(40)
        controle.envia(r)
        controle.descarrega()
    }

    // MARK: Entrada de dados

    private func chegou(_ d: Bytes, _ de: Endereco) {
        guard vivo, let primeiro = d.first else { return }
        guard primeiro == 0x7F else {
            if primeiro & 0x80 != 0 { daCamera(d, de) }
            return
        }
        guard d.count >= 24 else { return }
        if d[1] == 0x02 { return apresenta(de) }
        guard let q = decodifica(d) else { return }
        if q.pedeConfirmacao { udp?.envia(confirmacao(q), de) }
        if q.confirma {
            let aviso = esperando.removeValue(forKey: Chave(tipo: q.tipo, id: q.id, ack: true))
            aviso?(q)
        } else if q.responde {
            let aviso = esperando.removeValue(forKey: Chave(tipo: q.tipo, id: q.resposta, ack: false))
            aviso?(q)
        } else if q.tipo == 0x2C {
            escolheServidor(q.corpo)
        } else if q.tipo == 0x24 {
            recebeuCaminhos(q.corpo)
        }
    }
}
