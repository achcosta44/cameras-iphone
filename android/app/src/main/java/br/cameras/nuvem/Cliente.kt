package br.cameras.nuvem

import java.io.IOException
import java.util.Collections
import kotlin.concurrent.thread

/** Base das ligacoes pela nuvem. Tudo roda na fila da camera. */
abstract class ClienteNuvem(val fila: Fila) {
    var aoReceber: ((Unidade) -> Unit)? = null
    var aoFalhar: ((NuvemErro) -> Unit)? = null
    /** Recado para a pessoa sobre as setas. */
    var aoAvisar: ((String) -> Unit)? = null
    protected var udp: SocketUDP? = null
    var vivo = true
        private set
    /** Etapa atual da ligacao; mudar de etapa encerra as repeticoes da anterior. */
    protected var passo = 0

    abstract fun comeca()
    protected open fun despede() {}
    /** 0 esquerda, 1 direita, 2 cima, 3 baixo. Um passo curto por comando. */
    abstract fun gira(opcao: Int)

    fun para() {
        if (!vivo) return
        despede()
        vivo = false
        udp?.fecha()
        udp = null
    }

    protected fun falha(texto: String, vencida: Boolean = false) {
        if (!vivo) return
        para()
        aoFalhar?.invoke(NuvemErro(texto, sessaoVencida = vencida))
    }

    protected fun depois(segundos: Double, acao: () -> Unit) = fila.depois(segundos) { if (vivo) acao() }

    /** Repete a acao ate a etapa mudar; se nao mudar, a ligacao falha. */
    protected fun insiste(cada: Double, vezes: Int, erro: String, acao: () -> Unit) {
        val etapa = passo
        fun tenta(n: Int) {
            if (passo != etapa) return
            if (n == vezes) return falha(erro)
            acao()
            depois(cada) { tenta(n + 1) }
        }
        tenta(0)
    }

    /** Repete para sempre, enquanto a ligacao existir. */
    protected fun sempre(cada: () -> Double, acao: () -> Unit) {
        depois(cada()) {
            acao()
            sempre(cada, acao)
        }
    }

    protected fun abreSocket(receber: (Bytes, Endereco) -> Unit): Boolean {
        try {
            udp = SocketUDP(fila, receber)
        } catch (_: IOException) {
            falha("sem rede")
        }
        return udp != null
    }

    protected fun resolve(hosts: List<String>, porta: Int, pronto: (List<Endereco>) -> Unit) {
        thread(isDaemon = true) {
            val achados = Collections.synchronizedSet(LinkedHashSet<Endereco>())
            hosts.map { h -> thread(isDaemon = true) { achados += Endereco.resolve(h, porta) } }.forEach { it.join(8000) }
            val todos = synchronized(achados) { achados.toList() }
            fila.ja {
                if (vivo) { if (todos.isEmpty()) falha("sem internet") else pronto(todos) }
            }
        }
    }

    companion object {
        /** Bloco de "dados do usuario": e por ele que vai o comando das setas. */
        fun blocoDeGiro(opcao: Int): Bytes = by(0xFF, 0xFF, 0xFF, 0x88, 0, 2, 0, opcao) + zeros(20)
    }
}
