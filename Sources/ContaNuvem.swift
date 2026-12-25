import Foundation
import Network

/// Conta Yoosee usada fora de casa. E-mail, senha e sessao ficam no cofre do iPhone (Keychain).
actor ContaNuvem {
    static let unica = ContaNuvem()
    private var entrando: Task<SessaoNuvem, Error>?

    static var email: String { Keychain.password(for: "nuvem-email") }
    static var configurada: Bool { !Keychain.password(for: "nuvem-sessao").isEmpty }
    static var salva: SessaoNuvem? {
        try? JSONDecoder().decode(SessaoNuvem.self, from: Data(Keychain.password(for: "nuvem-sessao").utf8))
    }

    private static func chaves() throws -> ChavesApp {
        guard let url = Bundle.main.url(forResource: "app_keys", withExtension: "json"),
              let chaves = try? JSONDecoder().decode(ChavesApp.self, from: Data(contentsOf: url)) else {
            throw NuvemErro(texto: "app montado sem os códigos da nuvem")
        }
        return chaves
    }

    private static func guarda(_ s: SessaoNuvem) {
        if let d = try? JSONEncoder().encode(s) { Keychain.set(String(decoding: d, as: UTF8.self), for: "nuvem-sessao") }
    }

    /// Entra pela primeira vez, ou de novo, com o que foi digitado nos ajustes.
    func entra(email: String, senha: String) async throws -> SessaoNuvem {
        let s = try await Entrada.entra(Self.chaves(), email: email, senha: senha)
        Keychain.set(email, for: "nuvem-email")
        Keychain.set(senha, for: "nuvem-senha")
        Self.guarda(s)
        return s
    }

    /// Sessao guardada. Se ela venceu, entra de novo uma vez so, mesmo que as duas cameras peçam juntas.
    func sessao(vencida: SessaoNuvem?) async throws -> SessaoNuvem {
        if let s = Self.salva, s != vencida { return s }
        if let entrando { return try await entrando.value }
        let email = Self.email, senha = Keychain.password(for: "nuvem-senha")
        guard !email.isEmpty, !senha.isEmpty else {
            throw NuvemErro(texto: "Entre na conta Yoosee nos ajustes", contaRecusada: true)
        }
        let tarefa = Task { try await Entrada.entra(Self.chaves(), email: email, senha: senha) }
        entrando = tarefa
        defer { entrando = nil }
        let nova = try await tarefa.value
        Self.guarda(nova)
        return nova
    }

    static func sai() {
        for id in ["nuvem-email", "nuvem-senha", "nuvem-sessao"] { Keychain.set("", for: id) }
    }
}

/// Descobre se o iPhone alcanca a camera pela rede da casa.
/// Usa a porta das setas (5000), para nao ocupar a porta do video.
enum RedeDaCasa {
    static func alcanca(_ host: String, fila: DispatchQueue, _ fim: @escaping (Bool) -> Void) {
        let opcoes = NWParameters.tcp
        opcoes.prohibitedInterfaceTypes = [.cellular]
        let c = NWConnection(host: NWEndpoint.Host(host), port: 5000, using: opcoes)
        var acabou = false
        func termina(_ ok: Bool) {
            guard !acabou else { return }
            acabou = true
            c.stateUpdateHandler = nil
            c.cancel()
            fim(ok)
        }
        c.stateUpdateHandler = { estado in
            switch estado {
            case .ready: termina(true)
            case .failed, .waiting: termina(false)
            default: break
            }
        }
        c.start(queue: fila)
        fila.asyncAfter(deadline: .now() + 2) { termina(false) }
    }
}
