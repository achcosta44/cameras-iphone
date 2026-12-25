package br.cameras

import android.app.Activity
import android.content.res.AssetManager
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.util.Log
import br.cameras.nuvem.AparelhoNuvem
import br.cameras.nuvem.ClienteNuvem
import br.cameras.nuvem.Fila
import br.cameras.nuvem.SeparadorGwell
import br.cameras.nuvem.SeparadorIoT
import br.cameras.nuvem.SessaoNuvem
import br.cameras.nuvem.SomCodec
import br.cameras.nuvem.Unidade
import kotlin.math.PI
import kotlin.math.sin

/** Versao de teste: troca as cameras por videos gravados na montagem (ver testes/videos.py). */
object Simulacao {
    var sessao: SessaoNuvem? = null
        private set
    private lateinit var arquivos: AssetManager
    /** O Android sabe criar AMR; assim o teste nao precisa trazer um arquivo pronto. */
    private val amr by lazy { criaAMR() }

    fun prepara(a: Activity) {
        val cofre = Cofre(a)
        cofre.guarda("teste", "segredo/ção")
        Log.i("Cameras", "cofre " + (if (cofre.le("teste") == "segredo/ção") "ok" else "ERRADO"))
        cofre.guarda("teste", "")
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

    private fun criaAMR(): List<ByteArray> {
        val f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AMR_NB, 8000, 1)
        f.setInteger(MediaFormat.KEY_BIT_RATE, 12200)
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 320)
        val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AMR_NB)
        c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        c.start()
        val saida = ArrayList<ByteArray>()
        val info = MediaCodec.BufferInfo()
        var n = 0
        val fim = System.nanoTime() + 5_000_000_000
        while (saida.size < 100 && System.nanoTime() < fim) {
            val e = c.dequeueInputBuffer(5000)
            if (e >= 0) {
                val b = c.getInputBuffer(e)!!
                b.clear()
                repeat(160) {
                    val v = (12000 * sin(2 * PI * 440 * n++ / 8000)).toInt()
                    b.put(v.toByte())
                    b.put((v shr 8).toByte())
                }
                c.queueInputBuffer(e, 0, 320, n * 125L, 0)
            }
            val s = c.dequeueOutputBuffer(info, 5000)
            if (s >= 0) {
                val d = ByteArray(info.size)
                c.getOutputBuffer(s)!!.apply { position(info.offset) }.get(d)
                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) d.toList().chunked(32).filter { it.size == 32 }.forEach { saida += it.toByteArray() }
                c.releaseOutputBuffer(s, false)
            }
        }
        c.release()
        return saida
    }
}
