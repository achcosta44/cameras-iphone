package br.cameras.pc

import br.cameras.nuvem.AparelhoNuvem
import br.cameras.nuvem.ClienteNuvem
import br.cameras.nuvem.Fila
import br.cameras.nuvem.SeparadorGwell
import br.cameras.nuvem.SeparadorIoT
import br.cameras.nuvem.SessaoNuvem
import br.cameras.nuvem.SomCodec
import br.cameras.nuvem.Unidade
import java.io.File

/** Para testes (--simulado): troca as cameras por videos gravados por android/testes/videos.py. */
class Simulacao(private val pasta: File) {
    val sessao = SessaoNuvem(emptyMap(), listOf(AparelhoNuvem("4300000001", "Porta da Rua", null), AparelhoNuvem("10000001", "Portão", "x")))

    fun cliente(id: String, fila: Fila): ClienteNuvem = Gravada(id, fila)

    private fun fatias(d: ByteArray, n: Int) = (d.indices step n).map { d.copyOfRange(it, minOf(d.size, it + n)) }

    private inner class Gravada(private val id: String, fila: Fila) : ClienteNuvem(fila) {
        private val amr = fatias(File(pasta, "amr.bin").readBytes(), 32)
        private var unidades: List<Unidade> = emptyList()
        private var i = 0
        private var quadro = 0
        private val inicio = System.nanoTime()

        override fun comeca() {
            val iot = id.length > 9
            val sep = if (iot) SeparadorIoT() else SeparadorGwell()
            unidades = fatias(File(pasta, if (iot) "rua.bin" else "portao.bin").readBytes(), 100_000).flatMap { sep.alimenta(it) }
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

        override fun gira(opcao: Int) = println("$id giro $opcao")
    }
}
