// Programa usado pelo simular.py para testar o acesso pela nuvem sem iPhone e sem camera.
import Foundation

let args = CommandLine.arguments
setvbuf(stdout, nil, _IOLBF, 0)

func mostra(_ d: [String: Any]) {
    let j = try! JSONSerialization.data(withJSONObject: d, options: [.sortedKeys])
    print(String(decoding: j, as: UTF8.self))
}

if args[1] == "contas" {
    let c = try! JSONSerialization.jsonObject(with: FileHandle.standardInput.readDataToEndOfFile()) as! [String: Any]
    let chaves = ChavesApp(app_id: "id-app", iot_video_app_id: "id-video", app_token: "token-app")
    let email = "pessoa@exemplo.com", unico = Entrada.identificacao("cameras-iphone-" + email)
    let entrada = Entrada.pedidoDeEntrada(chaves, email: email, senha: "segredo/ção", unico: unico, regiao: "BR",
                                          agora: 1_766_700_000_123, numero: 12345, sorteio: 17)
    var s = SessaoNuvem()
    s.usuario = "-2101234567"
    s.acesso = c["acesso"] as! String
    s.ficha = c["ficha"] as! String
    s.area = "area"
    s.regiao = "BR"
    let lista = Entrada.pedidoDaLista(chaves, s, unico: unico, regiao: "BR", agora: 1_766_700_000_123, numero: 777)!
    mostra([
        "unico": unico, "usuario_antigo": s.usuarioAntigo,
        "senhas": (c["senhas"] as! [String]).map { Int(Cifra.embaralhaSenha(Cifra.numeroDaSenha($0))) },
        "segredo": Cifra.senhaDaCamera(usuario: s.usuarioAntigo, segredo: c["segredo"] as! String) ?? "-",
        "entrada": ["cabecalho": entrada.0, "corpo": String(decoding: entrada.1, as: UTF8.self)],
        "lista": ["cabecalho": lista.0, "corpo": String(decoding: lista.1, as: UTF8.self)]
    ])
    exit(0)
}

let porta = UInt16(args[2])!, quantos = Int(args[3])!
let fila = DispatchQueue(label: "teste")
let cliente: ClienteNuvem
if args[1] == "gwell" {
    cliente = ClienteGwell(conta: .init(usuario: 0x8123_4567, codigos: le(UInt32(11)) + le(UInt32(22)),
                                        sessao: le(UInt32(33)) + le(UInt32(44))),
                           aparelho: 10_000_001, senha: args[4], hd: true, fila: fila, hosts: ["127.0.0.1"], porta: porta)
} else {
    cliente = ClienteIoT(acesso: args[4], ficha: Cifra.deHex(args[5])!, aparelho: 4_300_000_001, fila: fila,
                         host: "127.0.0.1", porta: porta)!
}

var videos: [String] = [], sons: [String] = [], hevc = false, codec = ""
func termina(_ erro: String?, vencida: Bool = false) {
    cliente.para()
    mostra(["videos": videos, "sons": sons, "hevc": hevc, "codec": codec, "erro": erro ?? "", "vencida": vencida])
    // da tempo de a despedida sair
    fila.asyncAfter(deadline: .now() + 0.2) { exit(0) }
}
cliente.aoFalhar = { termina($0.texto, vencida: $0.sessaoVencida) }
cliente.aoReceber = { u in
    switch u {
    case .video(let d, let h):
        videos.append(Cifra.hex(Cifra.md5(d)))
        hevc = h
        if videos.count == 5 { (0..<4).forEach { cliente.gira(UInt8($0)) } }
        if videos.count == quantos { fila.asyncAfter(deadline: .now() + 1) { termina(nil) } }
    case .som(let q, let c):
        sons += q.map { Cifra.hex(Cifra.md5($0)) }
        codec = "\(c)"
    }
}
fila.async { cliente.comeca() }
fila.asyncAfter(deadline: .now() + 25) { termina("demorou demais") }
dispatchMain()
