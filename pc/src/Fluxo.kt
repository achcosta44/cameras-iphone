package br.cameras.pc

import br.cameras.nuvem.ClienteNuvem
import br.cameras.nuvem.Fila
import br.cameras.nuvem.NuvemErro
import br.cameras.nuvem.SessaoNuvem
import br.cameras.nuvem.SomCodec
import br.cameras.nuvem.Unidade
import java.io.ByteArrayOutputStream
import kotlin.concurrent.thread
import org.json.JSONObject

/** Uma camera: liga, desliga, troca SD/HD e reconecta sozinha se cair. Tudo roda na fila dela. */
class Fluxo(
    private val indice: Int, val id: String, val nome: String, private val conta: Conta, private val simulada: Simulacao?,
    /** Manda video e som para a janela: tipo, camera, dados. */
    private val manda: (Int, Int, ByteArray) -> Unit,
    private val aoMudar: () -> Unit,
    private val aoAvisar: (String) -> Unit
) {
    private val fila = Fila("camera-$id")
    private var nuvem: ClienteNuvem? = null
    private var vencida: String? = null
    /** Aumenta a cada conexao; avisos de conexoes antigas sao ignorados. */
    @Volatile private var tentativa = 0
    private var falhas = 0
    private var ultimaImagem = 0L
    private var comecou = 0L
    @Volatile private var hd = false
    @Volatile private var estado = "parada"
    @Volatile private var motivo = ""

    private fun agora() = System.nanoTime() / 1_000_000

    fun json(): JSONObject = JSONObject().put("id", id).put("nome", nome).put("hd", hd).put("estado", estado).put("motivo", motivo)
        .put("vez", tentativa).put("temSenha", id.length < 10)

    fun liga(novo: Boolean, forca: Boolean = false) = fila.ja {
        val ligada = estado == "ligando" || estado == "aovivo"
        // a camera de 10 digitos so tem uma qualidade: nao vale reconectar
        val mesma = novo == hd || id.length > 9
        hd = novo
        if (forca || !ligada || !mesma) {
            falhas = 0
            conecta()
        } else {
            aoMudar()
        }
    }

    /** A janela nao conseguiu abrir o video. */
    fun religa() = fila.ja { if (estado == "aovivo") tentaDeNovo("este computador não conseguiu abrir o vídeo") }

    /** Desliga e nao volta mais. */
    fun encerra() = fila.ja {
        tentativa++
        estado = "parada"
        solta()
        fila.encerra()
    }

    /** Um passo da camera. Ela nao confirma o movimento. */
    fun gira(opcao: Int) {
        // nas cameras de 8 digitos (Portao), esquerda e direita chegam trocadas
        val certa = if (id.length < 10 && opcao < 2) 1 - opcao else opcao
        fila.ja { nuvem?.gira(certa) }
    }

    private fun avisa(novo: String, porque: String = "") {
        estado = novo
        motivo = porque
        println("$nome: $novo $porque")
        aoMudar()
    }

    private fun solta() {
        nuvem?.para()
        nuvem = null
        ultimaImagem = 0
    }

    private fun conecta() {
        val atual = ++tentativa
        solta()
        avisa("ligando")
        comecou = agora()
        vigia(atual)
        val velha = vencida
        thread(isDaemon = true) {
            try {
                val s = simulada?.sessao ?: conta.sessao(velha)
                val c = simulada?.cliente(id, fila) ?: cria(s)
                fila.ja {
                    if (atual == tentativa) {
                        if (c != null) {
                            comeca(c, s.json(), atual)
                        } else {
                            tentativa++
                            avisa("semsenha")
                        }
                    }
                }
            } catch (e: Exception) {
                if (e !is NuvemErro) e.printStackTrace()
                fila.ja {
                    if (atual == tentativa) {
                        if (e is NuvemErro && e.contaRecusada) {
                            tentativa++
                            avisa("recusada", e.texto)
                        } else {
                            tentaDeNovo((e as? NuvemErro)?.texto ?: "erro neste computador")
                        }
                    }
                }
            }
        }
    }

    // depois de duas falhas, tenta uma vez na outra qualidade
    private fun cria(s: SessaoNuvem): ClienteNuvem? =
        s.cliente(id, conta.senhaDaCamera(id) ?: s.aparelhos.firstOrNull { it.id == id }?.senha, hd || falhas % 2 == 1, fila)

    private fun comeca(c: ClienteNuvem, sessao: String, atual: Int) {
        c.aoReceber = { u -> if (atual == tentativa) recebe(u) }
        c.aoFalhar = { e ->
            if (atual == tentativa) {
                if (e.sessaoVencida) vencida = sessao
                tentaDeNovo(e.texto)
            }
        }
        c.aoAvisar = aoAvisar
        nuvem = c
        c.comeca()
    }

    private fun recebe(u: Unidade) {
        when (u) {
            is Unidade.Video -> {
                if (ultimaImagem == 0L) {
                    falhas = 0
                    avisa("aovivo")
                    println("$nome: primeira imagem em ${agora() - comecou} ms")
                }
                ultimaImagem = agora()
                manda(if (u.hevc) HEVC else AVC, indice, u.dados)
            }
            is Unidade.Som -> {
                val tipo = when (u.codec) { SomCodec.AMR -> AMR; SomCodec.AAC -> AAC; SomCodec.ALAW -> ALAW; SomCodec.OUTRO -> return }
                val b = ByteArrayOutputStream()
                for (q in u.quadros) {
                    b.write(q.size)
                    b.write(q.size shr 8)
                    b.write(q)
                }
                manda(tipo, indice, b.toByteArray())
            }
        }
    }

    /** Confere de 2 em 2 segundos se a imagem continua chegando. */
    private fun vigia(atual: Int) {
        fila.depois(2.0) {
            if (atual == tentativa) {
                val parado = agora() - (if (ultimaImagem == 0L) comecou else ultimaImagem)
                if (parado > (if (ultimaImagem == 0L) 45000 else 8000)) tentaDeNovo("sem imagem") else vigia(atual)
            }
        }
    }

    /** Espera cada vez mais entre as tentativas, para nao travar a camera. */
    private fun tentaDeNovo(porque: String) {
        falhas++
        val atual = ++tentativa
        solta()
        avisa("esperando", porque)
        fila.depois(minOf(30, 1 shl minOf(falhas, 5)).toDouble()) { if (atual == tentativa) conecta() }
    }

    companion object {
        const val AVC = 1
        const val HEVC = 2
        const val AMR = 3
        const val AAC = 4
        const val ALAW = 5
    }
}
