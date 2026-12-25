import Foundation

/// Base das ligacoes pela nuvem. Tudo roda na fila da camera.
class ClienteNuvem {
    let fila: DispatchQueue
    var aoReceber: ((Unidade) -> Void)?
    var aoFalhar: ((NuvemErro) -> Void)?
    var udp: SocketUDP?
    private(set) var vivo = true
    /// Etapa atual da ligacao; mudar de etapa encerra as repeticoes da anterior.
    var passo = 0

    init(fila: DispatchQueue) { self.fila = fila }

    func comeca() {}
    func despede() {}
    /// 0 esquerda, 1 direita, 2 cima, 3 baixo. Um passo curto por comando.
    func gira(_ opcao: UInt8) {}

    func para() {
        guard vivo else { return }
        despede()
        vivo = false
        udp?.fecha()
        udp = nil
    }

    func falha(_ texto: String, vencida: Bool = false) {
        guard vivo else { return }
        para()
        aoFalhar?(NuvemErro(texto: texto, sessaoVencida: vencida))
    }

    func depois(_ segundos: Double, _ acao: @escaping () -> Void) {
        fila.asyncAfter(deadline: .now() + segundos) { [weak self] in
            if let self, self.vivo { acao() }
        }
    }

    /// Repete a acao ate a etapa mudar; se nao mudar, a ligacao falha.
    func insiste(cada: Double, vezes: Int, erro: String, _ acao: @escaping () -> Void) {
        let etapa = passo
        func tenta(_ n: Int) {
            guard self.passo == etapa else { return }
            if n == vezes {
                self.falha(erro)
                return
            }
            acao()
            self.depois(cada) { tenta(n + 1) }
        }
        tenta(0)
    }

    /// Repete para sempre, enquanto a ligacao existir.
    func sempre(cada: @escaping () -> Double, _ acao: @escaping () -> Void) {
        depois(cada()) { [weak self] in
            acao()
            self?.sempre(cada: cada, acao)
        }
    }

    func abreSocket(_ receber: @escaping (Bytes, Endereco) -> Void) -> Bool {
        udp = SocketUDP(fila: fila, aoReceber: receber)
        if udp == nil { falha("sem rede") }
        return udp != nil
    }

    func resolve(_ hosts: [String], porta: UInt16, _ pronto: @escaping ([Endereco]) -> Void) {
        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            let trava = NSLock()
            var achados: [Endereco] = []
            DispatchQueue.concurrentPerform(iterations: hosts.count) { i in
                let lista = Endereco.resolve(hosts[i], porta: porta)
                trava.lock()
                for e in lista where !achados.contains(e) { achados.append(e) }
                trava.unlock()
            }
            let todos = achados
            self?.fila.async {
                guard let self, self.vivo else { return }
                if todos.isEmpty { self.falha("sem internet") } else { pronto(todos) }
            }
        }
    }

    /// Bloco de "dados do usuario": e por ele que vai o comando das setas.
    static func blocoDeGiro(_ opcao: UInt8) -> Bytes {
        let inicio: Bytes = [0xFF, 0xFF, 0xFF, 0x88, 0, 2, 0, opcao]
        return inicio + zeros(20)
    }
}
