package br.cameras

import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Abre o video H.264/H.265 no chip do celular e desenha direto na tela. */
class Video(
    private val tela: Surface, val hevc: Boolean,
    /** Chamado a cada imagem desenhada, com largura e altura. */
    private val aoMostrar: (Int, Int) -> Unit,
    private val aoFalhar: () -> Unit
) {
    private val fila = LinkedBlockingQueue<ByteArray>()
    @Volatile private var fim = false
    private var codec: MediaCodec? = null
    private val ajustes = arrayOfNulls<ByteArray>(3) // vps, sps, pps
    private var esperaInteiro = true
    private var erros = 0
    private var largura = 0
    private var altura = 0
    private val info = MediaCodec.BufferInfo()
    private val linha = Thread(::roda, "video").apply { start() }

    fun poe(quadro: ByteArray) { fila.offer(quadro) }

    /** So volta depois de soltar a tela, para outro video poder usar. */
    fun para() {
        fim = true
        linha.interrupt()
        linha.join(1500)
    }

    private fun roda() {
        while (!fim) {
            try {
                val q = fila.poll(8, TimeUnit.MILLISECONDS)
                if (q != null) quadro(q)
                desenha()
            } catch (_: InterruptedException) {
                break
            } catch (e: Exception) { // o chip recusou algo: recomeca no proximo quadro inteiro
                if (fim) break
                e.printStackTrace()
                solta()
                if (++erros == 4) aoFalhar()
            }
        }
        solta()
    }

    private fun solta() {
        try { codec?.release() } catch (_: Exception) { }
        codec = null
        esperaInteiro = true
    }

    /** Separa as partes do quadro (elas vem divididas por 00 00 01). */
    private fun partes(d: ByteArray): List<ByteArray> {
        val saida = ArrayList<ByteArray>()
        var inicio = -1
        fun fecha(ate: Int) {
            if (inicio < 0) return
            var f = ate
            while (f > inicio && d[f - 1].toInt() == 0) f--
            if (f - inicio > 2) saida += d.copyOfRange(inicio, f)
        }
        var i = 0
        while (i + 2 < d.size) {
            val c = d[i + 2].toInt()
            if (c != 0 && c != 1) {
                i += 3
            } else if (c == 1 && d[i].toInt() == 0 && d[i + 1].toInt() == 0) {
                fecha(i)
                inicio = i + 3
                i += 3
            } else {
                i++
            }
        }
        fecha(d.size)
        return saida
    }

    private fun quadro(d: ByteArray) {
        // celular atrasado: pula para o proximo quadro inteiro
        if (fila.size > 45) esperaInteiro = true
        val imagem = ArrayList<ByteArray>()
        var inteiro = false
        for (p in partes(d)) {
            val tipo = if (hevc) (p[0].toInt() shr 1) and 63 else p[0].toInt() and 31
            val ajuste = if (hevc) tipo - 32 else tipo - 6
            if (ajuste in (if (hevc) 0..2 else 1..2)) {
                if (!p.contentEquals(ajustes[ajuste])) {
                    ajustes[ajuste] = p
                    solta() // mudou a resolucao ou a configuracao
                }
            } else if (tipo in (if (hevc) 0..31 else 1..5)) {
                imagem += p
                if (if (hevc) tipo in 16..21 else tipo == 5) inteiro = true
            }
        }
        if (imagem.isEmpty() || (esperaInteiro && !inteiro)) return
        val c = codec ?: comeca() ?: return
        esperaInteiro = !alimenta(c, junta(imagem))
    }

    private fun junta(partes: List<ByteArray>): ByteArray {
        val b = ByteBuffer.allocate(partes.sumOf { it.size + 4 })
        for (p in partes) b.putInt(1).put(p)
        return b.array()
    }

    private fun comeca(): MediaCodec? {
        val usados = if (hevc) ajustes.toList() else ajustes.drop(1)
        if (usados.any { it == null }) return null
        val lista = usados.filterNotNull()
        val tipo = if (hevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        val f = MediaFormat.createVideoFormat(tipo, 1920, 1080)
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 shl 20)
        if (hevc) {
            f.setByteBuffer("csd-0", ByteBuffer.wrap(junta(lista)))
        } else {
            f.setByteBuffer("csd-0", ByteBuffer.wrap(junta(lista.take(1))))
            f.setByteBuffer("csd-1", ByteBuffer.wrap(junta(lista.drop(1))))
        }
        val c = MediaCodec.createDecoderByType(tipo)
        codec = c
        c.configure(f, tela, null, 0)
        c.start()
        return c
    }

    private fun alimenta(c: MediaCodec, d: ByteArray): Boolean {
        repeat(40) {
            val i = c.dequeueInputBuffer(10_000)
            if (i >= 0) {
                val b = c.getInputBuffer(i) ?: return false
                val cabe = d.size <= b.capacity()
                if (cabe) { b.clear(); b.put(d) }
                c.queueInputBuffer(i, 0, if (cabe) d.size else 0, System.nanoTime() / 1000, 0)
                return cabe
            }
            desenha()
        }
        return false
    }

    private fun desenha() {
        val c = codec ?: return
        while (true) {
            val i = c.dequeueOutputBuffer(info, 0)
            if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val f = c.outputFormat
                fun n(k: String) = f.getInteger(k)
                val corte = f.containsKey("crop-right") && f.containsKey("crop-bottom")
                largura = if (corte) n("crop-right") - n("crop-left") + 1 else n(MediaFormat.KEY_WIDTH)
                altura = if (corte) n("crop-bottom") - n("crop-top") + 1 else n(MediaFormat.KEY_HEIGHT)
            } else if (i >= 0) {
                c.releaseOutputBuffer(i, true)
                erros = 0
                aoMostrar(largura, altura)
            } else if (i == MediaCodec.INFO_TRY_AGAIN_LATER) {
                return
            }
        }
    }
}
