// Programa usado pelo Testes/simular.py para testar o acesso pela nuvem sem celular e sem camera.
import br.cameras.nuvem.*
import kotlin.system.exitProcess
import org.json.JSONObject

fun contas() {
    val c = JSONObject(String(System.`in`.readBytes()))
    val chaves = ChavesApp("id-app", "id-video", "token-app")
    val email = "pessoa@exemplo.com"
    val unico = Entrada.identificacao("cameras-iphone-$email")
    val entrada = Entrada.pedidoDeEntrada(chaves, email, "segredo/ção", unico, "BR", 1_766_700_000_123uL, 12345, 17uL)
    val s = SessaoNuvem(mapOf("userId" to "-2101234567", "accessId" to c.getString("acesso"), "accessToken" to c.getString("ficha"),
        "area" to "area", "regRegion" to "BR"), listOf(AparelhoNuvem("1", "Portão", null), AparelhoNuvem("2", "Rua", "x")))
    val copia = SessaoNuvem.de(s.json())!!
    check(SessaoNuvem.CAMPOS.all { copia.campo(it) == s.campo(it) } && copia.aparelhos[0].senha == null && copia.aparelhos[0].nome == "Portão")
    val lista = Entrada.pedidoDaLista(chaves, copia, unico, "BR", 1_766_700_000_123uL, 777)!!
    fun mostra(p: Entrada.Pedido) = mapOf("cabecalho" to p.cabecalho, "corpo" to String(p.corpo))
    println(JSONObject(mapOf(
        "unico" to unico, "usuario_antigo" to s.usuarioAntigo,
        "senhas" to c.getJSONArray("senhas").map { Cifra.embaralhaSenha(Cifra.numeroDaSenha(it as String)).toLong() },
        "segredo" to (Cifra.senhaDaCamera(s.usuarioAntigo, c.getString("segredo")) ?: "-"),
        "entrada" to mostra(entrada), "lista" to mostra(lista)
    )))
}

fun main(args: Array<String>) {
    if (args[0] == "contas") return contas()
    val porta = args[1].toInt()
    val quantos = args[2].toInt()
    val fila = Fila("teste")
    val cliente = if (args[0] == "gwell") {
        ClienteGwell(ClienteGwell.Conta(0x81234567u, le32(11u) + le32(22u), le32(33u) + le32(44u)), 10_000_001uL, args[3], true, fila,
            listOf("127.0.0.1"), porta)
    } else {
        ClienteIoT(args[3], Cifra.deHex(args[4])!!, 4_300_000_001uL, fila, "127.0.0.1", porta)
    }
    val videos = ArrayList<String>()
    val sons = ArrayList<String>()
    var hevc = false
    var codec = ""
    var acabou = false
    fun termina(erro: String, vencida: Boolean = false) {
        if (acabou) return
        acabou = true
        cliente.para()
        println(JSONObject(mapOf("videos" to videos, "sons" to sons, "hevc" to hevc, "codec" to codec, "erro" to erro, "vencida" to vencida)))
        fila.depois(0.2) { exitProcess(0) }
    }
    cliente.aoFalhar = { termina(it.texto, it.sessaoVencida) }
    cliente.aoReceber = { u ->
        when (u) {
            is Unidade.Video -> {
                videos += Cifra.hex(Cifra.md5(u.dados))
                hevc = u.hevc
                if (videos.size == 5) (0..3).forEach { cliente.gira(it) }
                if (videos.size == quantos) fila.depois(1.0) { termina("") }
            }
            is Unidade.Som -> {
                sons += u.quadros.map { Cifra.hex(Cifra.md5(it)) }
                codec = u.codec.name.lowercase()
            }
        }
    }
    fila.ja { cliente.comeca() }
    Thread.sleep(25000)
    fila.ja { termina("demorou demais") }
    Thread.sleep(2000)
}
