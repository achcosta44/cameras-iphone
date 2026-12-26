package br.cameras

import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import br.cameras.nuvem.ClienteNuvem
import br.cameras.nuvem.Fila
import br.cameras.nuvem.NuvemErro
import br.cameras.nuvem.Unidade
import kotlin.concurrent.thread

sealed class Estado {
    object Parada : Estado()
    object Ligando : Estado()
    object AoVivo : Estado()
    class Esperando(val motivo: String) : Estado()
    /** A camera nao informou a senha dela. */
    object SemSenha : Estado()
    class Recusada(val motivo: String) : Estado()
}

/** Uma camera: liga, desliga, troca SD/HD e reconecta sozinha se cair. */
class Fluxo(val id: String, val nome: String, private val conta: Conta) {
    // Usados so na tela
    private val tela = Handler(Looper.getMainLooper())
    var estado: Estado = Estado.Parada
        private set
    var hd = false
        private set
    var aoMudar: (() -> Unit)? = null
    var aoAvisar: ((String) -> Unit)? = null
    /** Tamanho da imagem; muda quando troca a qualidade. */
    @Volatile var largura = 1280
        private set
    @Volatile var altura = 720
        private set
    /** Numero da ultima ordem da tela; avisos de ordens antigas sao ignorados. */
    private var ordem = 0

    /** Onde desenhar; null enquanto a tela nao estiver pronta. */
    @Volatile var superficie: Surface? = null

    // Usados so na fila da camera
    private val fila = Fila("camera-$id")
    private var nuvem: ClienteNuvem? = null
    private var vencida: String? = null
    private var video: Video? = null
    private var som: Som? = null
    private var comSom = false
    private var tentativa = 0
    private var ordemAtiva = 0
    private var falhas = 0
    @Volatile private var ultimaImagem = 0L
    private var comecou = 0L

    private fun agora() = System.nanoTime() / 1_000_000

    // Comandos da tela

    fun liga(hd: Boolean) {
        this.hd = hd
        // a camera de 10 digitos so tem uma qualidade: nao vale reconectar
        if (estado == Estado.AoVivo && id.length > 9) {
            aoMudar?.invoke()
            return
        }
        estado = Estado.Ligando
        aoMudar?.invoke()
        val n = ++ordem
        fila.ja {
            ordemAtiva = n
            falhas = 0
            conecta(hd)
        }
    }

    fun desliga() {
        estado = Estado.Parada
        val n = ++ordem
        fila.ja {
            ordemAtiva = n
            tentativa++
            solta()
        }
    }

    /** Desliga e nao volta mais. */
    fun encerra() {
        desliga()
        fila.ja { fila.encerra() }
    }

    fun som(ligado: Boolean) = fila.ja {
        comSom = ligado
        if (!ligado) calaSom()
    }

    /** Um passo da camera. Ela nao confirma o movimento. */
    fun gira(opcao: Int) {
        // nas cameras de 8 digitos (Portao), esquerda e direita chegam trocadas
        val certa = if (id.length < 10 && opcao < 2) 1 - opcao else opcao
        fila.ja { nuvem?.gira(certa) }
    }

    // Conexao

    private fun calaSom() {
        som?.para()
        som = null
    }

    private fun solta() {
        nuvem?.para()
        nuvem = null
        video?.para()
        video = null
        calaSom()
        ultimaImagem = 0
    }

    private fun conecta(hd: Boolean) {
        val atual = ++tentativa
        solta()
        comecou = agora()
        vigia(hd, atual)
        val velha = vencida
        thread(isDaemon = true) {
            try {
                val s = Simulacao.sessao ?: conta.sessao(velha)
                // depois de duas falhas, tenta uma vez na outra qualidade
                val c = Simulacao.cliente(id, fila)
                    ?: s.cliente(id, conta.senhaDaCamera(id) ?: s.aparelhos.firstOrNull { it.id == id }?.senha, hd || falhas % 2 == 1, fila)
                fila.ja {
                    if (atual == tentativa) {
                        if (c == null) {
                            tentativa++
                            avisa(Estado.SemSenha)
                        } else {
                            comeca(c, s.json(), hd, atual)
                        }
                    }
                }
            } catch (e: NuvemErro) {
                fila.ja {
                    if (atual == tentativa) {
                        if (e.contaRecusada) {
                            tentativa++
                            avisa(Estado.Recusada(e.texto))
                        } else {
                            tentaDeNovo(hd, e.texto)
                        }
                    }
                }
            }
        }
    }

    private fun comeca(c: ClienteNuvem, sessao: String, hd: Boolean, atual: Int) {
        c.aoReceber = { u -> if (atual == tentativa) recebe(u, hd, atual) }
        c.aoFalhar = { e ->
            if (atual == tentativa) {
                if (e.sessaoVencida) vencida = sessao
                tentaDeNovo(hd, e.texto)
            }
        }
        c.aoAvisar = { t -> tela.post { aoAvisar?.invoke(t) } }
        nuvem = c
        c.comeca()
    }

    private fun recebe(u: Unidade, hd: Boolean, atual: Int) {
        when (u) {
            is Unidade.Video -> {
                var v = video
                if (v == null || v.hevc != u.hevc) {
                    val onde = superficie ?: return
                    v?.para()
                    v = Video(onde, u.hevc, { l, a -> mostrou(l, a, atual) },
                        { fila.ja { if (atual == tentativa) tentaDeNovo(hd, "este celular não conseguiu abrir o vídeo") } })
                    video = v
                }
                v.poe(u.dados)
            }
            is Unidade.Som -> if (comSom) (som ?: Som(u.codec).also { som = it }).poe(u.quadros)
        }
    }

    private fun mostrou(l: Int, a: Int, atual: Int) {
        val primeira = ultimaImagem == 0L
        ultimaImagem = agora()
        if (primeira || l != largura || a != altura) {
            largura = l
            altura = a
            fila.ja {
                if (atual == tentativa) {
                    falhas = 0
                    avisa(Estado.AoVivo)
                    if (BuildConfig.DEBUG) Log.i("Cameras", "$nome ao vivo ${l}x$a em ${agora() - comecou} ms")
                }
            }
        }
    }

    /** Confere de 2 em 2 segundos se a imagem continua chegando. */
    private fun vigia(hd: Boolean, atual: Int) {
        fila.depois(2.0) {
            if (atual == tentativa) {
                val parado = agora() - (if (ultimaImagem == 0L) comecou else ultimaImagem)
                if (parado > (if (ultimaImagem == 0L) 45000 else 8000)) tentaDeNovo(hd, "sem imagem") else vigia(hd, atual)
            }
        }
    }

    /** Espera cada vez mais entre as tentativas, para nao travar a camera. */
    private fun tentaDeNovo(hd: Boolean, motivo: String) {
        falhas++
        val atual = ++tentativa
        solta()
        avisa(Estado.Esperando(motivo))
        fila.depois(minOf(30, 1 shl minOf(falhas, 5)).toDouble()) { if (atual == tentativa) conecta(hd) }
    }

    private fun avisa(novo: Estado) {
        val n = ordemAtiva
        tela.post {
            if (n == ordem && estado != Estado.Parada) {
                estado = novo
                aoMudar?.invoke()
            }
        }
    }
}
