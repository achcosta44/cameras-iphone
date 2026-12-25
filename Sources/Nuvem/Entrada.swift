// Entrada na conta Yoosee, adaptada de github.com/bukta-attila/ha-yoosee (licenca MIT, ver LICENCAS.md)
import CryptoKit
import Foundation

/// Codigos que identificam o aplicativo Yoosee (nao sao dados do usuario). Sao baixados na montagem.
struct ChavesApp: Codable {
    var app_id: String
    var iot_video_app_id: String
    var app_token: String
}

struct AparelhoNuvem: Codable, Equatable, Identifiable {
    var id: String
    var nome: String
    /// So existe nas cameras de 8 digitos.
    var senha: String?
}

struct SessaoNuvem: Codable, Equatable {
    var usuario = ""
    var sessao1 = "", sessao2 = "", codigo1 = "", codigo2 = ""
    var acesso = "", ficha = "", area = "", regiao = ""
    var aparelhos: [AparelhoNuvem] = []

    private static func inteiro(_ s: String) -> UInt32 { UInt32(bitPattern: Int32(s) ?? 0) }

    var contaGwell: ClienteGwell.Conta {
        .init(usuario: Self.inteiro(usuario) | 0x8000_0000,
              codigos: le(Self.inteiro(codigo1)) + le(Self.inteiro(codigo2)),
              sessao: le(Self.inteiro(sessao1)) + le(Self.inteiro(sessao2)))
    }

    var usuarioAntigo: String { Int32(usuario).map { "0\(UInt32(bitPattern: $0) & 0x7FFF_FFFF)" } ?? usuario }

    /// Cria a ligacao certa para o tipo da camera.
    func cliente(para id: String, hd: Bool, fila: DispatchQueue) -> ClienteNuvem? {
        guard let n = UInt64(id) else { return nil }
        if n > 1 << 32 {
            guard let f = Cifra.deHex(String(ficha.prefix(128))) else { return nil }
            return ClienteIoT(acesso: acesso, ficha: f, aparelho: n, fila: fila)
        }
        guard let senha = aparelhos.first(where: { $0.id == id })?.senha else { return nil }
        return ClienteGwell(conta: contaGwell, aparelho: n, senha: senha, hd: hd, fila: fila)
    }
}

enum Entrada {
    static let host = "openapi-iot.cloudlinks.cn"
    static let versao = "3016239"

    // MARK: Pedidos

    static func identificacao(_ semente: String) -> String {
        var h: Int32 = 0
        for u in semente.utf16 { h = h &* 31 &+ Int32(u) }
        let s = Array(Cifra.hex(be(Int64(h)) + be(Int64(-905_839_116))))
        return [0..<8, 8..<12, 12..<16, 16..<20, 20..<32].map { String(s[$0]) }.joined(separator: "-")
    }

    static func acessoAnonimo(_ marca: String, segundos: UInt64, sorteio: UInt64) -> (String, String) {
        var h: UInt32 = 0
        for b in marca.utf8 { h = h &* 131 &+ UInt32(b) }
        var v: UInt64 = 0xE0 << 56
        v |= UInt64(h & 0xFF_FFFF) << 32
        v |= (((segundos & 0xFFFF_FFFF) / 60) << 5 | (sorteio & 0x1F)) & 0xFFFF_FFFF
        var b = le(v)
        for i in 0..<6 { b[1 + i] ^= b[1 + (i + 1) % 6] }
        let id = b.u64(0)

        let letras = Array("0123456789ABCDEFGHJKMNPQRSTVWXYZ")
        let x = id ^ 0x7E18_FC2D_035A_4B69
        var texto = ""
        for giro in stride(from: 60, through: 0, by: -5) {
            let d = Int((x >> UInt64(giro)) & 0x1F)
            if d != 0 || !texto.isEmpty { texto.append(letras[d]) }
        }
        return (String(id), Cifra.hex(Cifra.hmacMD5(Bytes(marca.utf8), Bytes(texto.utf8))))
    }

    private static func assina(_ pares: [String: String], _ chave: Bytes) -> String {
        let texto = pares.keys.sorted().map { "\($0):\(pares[$0] ?? "")" }.joined(separator: "\n")
        return Data(Cifra.hmacSHA1(chave, Bytes(texto.utf8))).base64EncodedString()
    }

    private static func json(_ d: [String: Any]) -> Data {
        (try? JSONSerialization.data(withJSONObject: d, options: [.sortedKeys, .withoutEscapingSlashes])) ?? Data()
    }

    private static func sha256(_ d: Data) -> String { Cifra.hex(Bytes(SHA256.hash(data: d))) }

    static func pedidoDeEntrada(_ chaves: ChavesApp, email: String, senha: String, unico: String, regiao: String,
                                agora: UInt64, numero: Int, sorteio: UInt64) -> ([String: String], Data) {
        let (acesso, segredo) = acessoAnonimo(chaves.iot_video_app_id + versao, segundos: agora / 1000, sorteio: sorteio)
        let corpo = json([
            "email": email, "pwd": Cifra.hex(Cifra.md5(Bytes(senha.utf8))), "uniqueId": unico, "loginRegion": regiao,
            "loginMode": "email", "language": "en", "terminalOS": 3, "pkgName": "com.yoosee", "appName": "Yoosee",
            "appId": chaves.app_id, "appToken": chaves.app_token, "apiVersion": 2, "platform": 1, "channel": "google",
            "region": regiao, "regRegion": "", "accessId": Int64(acesso) ?? 0, "appVersion": versao, "funcSupport": 1
        ] as [String: Any])
        var pares = [
            "x-iotvideo-accessid": acesso, "x-iotvideo-nonce": String(numero),
            "x-iotvideo-timestamp": String((agora + 999) / 1000), "x-iotvideo-appid": chaves.iot_video_app_id,
            "x-iotvideo-appver": versao
        ]
        var cabecalho = pares
        pares["host"] = host
        pares["payload"] = sha256(corpo)
        cabecalho["Content-Type"] = "application/json"
        cabecalho["Accept"] = "application/json"
        cabecalho["x-iotvideo-anonymous"] = "anonymous"
        cabecalho["x-iotvideo-area"] = regiao
        cabecalho["x-iotvideo-uniqueid"] = unico
        cabecalho["x-iotvideo-accesstoken"] = ""
        cabecalho["x-iotvideo-signature"] = assina(pares, Bytes(segredo.utf8))
        return (cabecalho, corpo)
    }

    static func pedidoDaLista(_ chaves: ChavesApp, _ s: SessaoNuvem, unico: String, regiao: String,
                              agora: UInt64, numero: Int) -> ([String: String], Data)? {
        guard let ficha = Cifra.deHex(String(s.ficha.prefix(128))), ficha.count == 64 else { return nil }
        var dados: [String: Any] = [
            "region": regiao, "lastDeviceId": 0, "language": "en", "terminalOS": 3, "pkgName": "com.yoosee",
            "appVersion": versao, "appName": "Yoosee", "appId": chaves.app_id, "appToken": chaves.app_token,
            "apiVersion": 2, "platform": 1, "channel": "googleplay", "accessId": Int64(s.acesso) ?? 0, "funcSupport": 7
        ]
        if !s.regiao.isEmpty { dados["regRegion"] = s.regiao }
        let corpo = json(dados)
        var pares = [
            "x-iotvideo-accessid": s.acesso, "x-iotvideo-nonce": String(numero),
            "x-iotvideo-timestamp": String(agora / 1000)
        ]
        var cabecalho = pares
        pares["host"] = host
        pares["payload"] = sha256(corpo)
        cabecalho["Content-Type"] = "application/json"
        cabecalho["Accept"] = "application/json"
        cabecalho["x-iotvideo-area"] = s.area
        cabecalho["x-iotvideo-accesstoken"] = s.ficha
        cabecalho["x-iotvideo-appver"] = versao
        cabecalho["x-iotvideo-appid"] = chaves.iot_video_app_id
        cabecalho["x-iotvideo-uniqueid"] = unico
        cabecalho["x-iotvideo-signature"] = assina(pares, ficha.parte(48, 64))
        return (cabecalho, corpo)
    }

    // MARK: Conversa com o servidor

    private static func manda(_ caminho: String, _ pedido: ([String: String], Data)) async throws -> [String: Any] {
        guard let url = URL(string: "https://\(host)/openapi/\(caminho)") else { throw NuvemErro(texto: "endereço inválido") }
        var r = URLRequest(url: url, timeoutInterval: 20)
        r.httpMethod = "POST"
        r.httpBody = pedido.1
        for (k, v) in pedido.0 { r.setValue(v, forHTTPHeaderField: k) }
        do {
            let (d, _) = try await URLSession.shared.data(for: r)
            guard let j = try JSONSerialization.jsonObject(with: d) as? [String: Any] else {
                throw NuvemErro(texto: "a Yoosee respondeu algo inesperado")
            }
            return j
        } catch let e as NuvemErro {
            throw e
        } catch {
            throw NuvemErro(texto: "sem resposta da Yoosee, confira a internet")
        }
    }

    private static func texto(_ v: Any?) -> String {
        guard let v, !(v is NSNull) else { return "" }
        return "\(v)"
    }

    static func entra(_ chaves: ChavesApp, email: String, senha: String) async throws -> SessaoNuvem {
        let regiao = "BR"
        let unico = identificacao("cameras-iphone-" + email.lowercased())
        let r = try await manda("app/user/login/account", pedidoDeEntrada(
            chaves, email: email, senha: senha, unico: unico, regiao: regiao, agora: agoraMs(),
            numero: Int.random(in: 0..<0x7FFF_FFFF), sorteio: UInt64.random(in: 0...31)))
        guard let d = r["data"] as? [String: Any], !texto(d["userId"]).isEmpty else {
            let codigo = texto(r["code"])
            let motivo = codigo == "10902011" ? "E-mail ou senha da Yoosee incorretos" : "A Yoosee recusou a entrada (\(codigo))"
            throw NuvemErro(texto: motivo, contaRecusada: true)
        }
        var s = SessaoNuvem()
        s.usuario = texto(d["userId"])
        s.sessao1 = texto(d["sessionId"])
        s.sessao2 = texto(d["sessionId2"])
        s.codigo1 = texto(d["vcode1"])
        s.codigo2 = texto(d["vcode2"])
        s.acesso = texto(d["accessId"])
        s.ficha = texto(d["accessToken"])
        s.area = texto(d["area"])
        s.regiao = texto(d["regRegion"])

        guard let pedido = pedidoDaLista(chaves, s, unico: unico, regiao: regiao, agora: agoraMs(),
                                         numero: Int.random(in: 0..<0x7FFF_FFFF)) else {
            throw NuvemErro(texto: "a Yoosee não enviou a chave de acesso")
        }
        let l = try await manda("v2/user/device/list", pedido)
        guard let itens = (l["data"] as? [String: Any])?["deviceList"] as? [[String: Any]] else {
            throw NuvemErro(texto: "a Yoosee não enviou a lista de câmeras")
        }
        s.aparelhos = itens.compactMap { item in
            let id = texto(item["devId"])
            guard UInt64(id) != nil else { return nil }
            let nome = ["remarkName", "devName", "deviceName", "name"].map { texto(item[$0]) }.first { !$0.isEmpty } ?? id
            var senha: String?
            if let segredo = (item["gwell"] as? [String: Any])?["secretKey"] as? String {
                senha = [s.usuarioAntigo, "0517401"].lazy
                    .compactMap { Cifra.senhaDaCamera(usuario: $0, segredo: segredo) }
                    .first { !$0.isEmpty && $0 != "0" }
            }
            return AparelhoNuvem(id: id, nome: nome, senha: senha)
        }
        return s
    }
}
