package br.cameras

import android.app.Activity
import android.content.res.AssetManager
import android.util.Log
import br.cameras.nuvem.AparelhoNuvem
import br.cameras.nuvem.ClienteNuvem
import br.cameras.nuvem.Fila
import br.cameras.nuvem.SeparadorGwell
import br.cameras.nuvem.SeparadorIoT
import br.cameras.nuvem.SessaoNuvem
import br.cameras.nuvem.SomCodec
import br.cameras.nuvem.Unidade

/** Versao de teste: troca as cameras por videos gravados na montagem (ver testes/videos.py). */
object Simulacao {
    var sessao: SessaoNuvem? = null
        private set
    /** De onde vem a versao nova, no teste da atualizacao. */
    var origem: String? = null
        private set
    private lateinit var arquivos: AssetManager
    private val amr by lazy { arquivos.open("amr.bin").use { it.readBytes() }.toList().chunked(32).map { it.toByteArray() } }

    fun prepara(a: Activity) {
        val cofre = Cofre(a)
        cofre.guarda("teste", "segredo/ção")
        Log.i("Cameras", "cofre " + (if (cofre.le("teste") == "segredo/ção") "ok" else "ERRADO"))
        cofre.guarda("teste", "")
        origem = a.intent.getStringExtra("origem")
        if (!a.intent.getBooleanExtra("simulado", false)) return
        arquivos = a.assets
        sessao = SessaoNuvem(emptyMap(), listOf(AparelhoNuvem("4300000001", "Porta da Rua", null), AparelhoNuvem("10000001", "Portão", "x")))
    }

    fun cliente(id: String, fila: Fila): ClienteNuvem? = if (sessao == null) null else Gravada(id, fila)

    private class Gravada(private val id: String, fila: Fila) : ClienteNuvem(fila) {
        private var unidades: List<Unidade> = emptyList()
        private var i = 0
        private var quadro = 0
        private val inicio = System.nanoTime()

        override fun comeca() {
            val iot = id.length > 9
            val sep = if (iot) SeparadorIoT() else SeparadorGwell()
            unidades = arquivos.open(if (iot) "rua.bin" else "portao.bin").use { it.readBytes() }.toList().chunked(100_000)
                .flatMap { sep.alimenta(it.toByteArray()) }
            passaUm()
        }

        private fun passaUm() {
            while (true) {
                val u = unidades[i++ % unidades.size]
                aoReceber?.invoke(u)
                if (u is Unidade.Video) break
            }
            if (id.length < 10 && quadro % 3 == 0) {
                aoReceber?.invoke(Unidade.Som((0 until 10).map { amr[(quadro / 3 * 10 + it) % amr.size] }, SomCodec.AMR))
            }
            quadro++
            depois(maxOf(0.0, quadro / 15.0 - (System.nanoTime() - inicio) / 1e9)) { passaUm() }
        }

        override fun gira(opcao: Int) { Log.i("Cameras", "$id giro $opcao") }
    }
}
