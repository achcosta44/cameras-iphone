package br.cameras

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import br.cameras.nuvem.SomCodec
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Toca o som da camera em destaque (AAC, AMR ou A-law). */
class Som(private val tipo: SomCodec) {
    private class Pedaco(val dados: ByteArray, val ms: Int)

    private val fila = LinkedBlockingQueue<Pedaco>()
    @Volatile private var fim = false
    private var codec: MediaCodec? = null
    private var trilha: AudioTrack? = null
    private var taxa = 8000
    private var canais = 1
    private val info = MediaCodec.BufferInfo()
    private val linha = Thread(::roda, "som").apply { start() }

    fun poe(quadros: List<ByteArray>) {
        // se acumular atraso, pula um pedaco para o som acompanhar a imagem
        if (fila.sumOf { it.ms } > 600) return
        for (q in quadros) {
            when (tipo) {
                SomCodec.ALAW -> fila.offer(Pedaco(q, q.size / 8))
                SomCodec.AMR -> if (amrInteiro(q)) fila.offer(Pedaco(q, 20))
                SomCodec.AAC -> aac(q)
                SomCodec.OUTRO -> return
            }
        }
    }

    fun para() {
        fim = true
        linha.interrupt()
    }

    private fun amrInteiro(q: ByteArray): Boolean {
        val tamanhos = intArrayOf(13, 14, 16, 18, 20, 21, 27, 32)
        if (q.isEmpty()) return false
        return q.size >= tamanhos.getOrElse((q[0].toInt() shr 3) and 15) { return false }
    }

    /** Tira o cabecalho ADTS e separa os quadros que vierem colados. */
    private fun aac(d: ByteArray) {
        fun u(i: Int) = d[i].toInt() and 255
        var p = 0
        while (p + 7 < d.size && u(p) == 0xFF) {
            val n = ((u(p + 3) and 3) shl 11) or (u(p + 4) shl 3) or (u(p + 5) shr 5)
            val cabeca = if (u(p + 1) and 1 != 0) 7 else 9
            if (n <= cabeca || p + n > d.size) return
            fila.offer(Pedaco(d.copyOfRange(p, p + n), 64))
            p += n
        }
    }

    private fun roda() {
        try {
            while (!fim) {
                val q = fila.poll(10, TimeUnit.MILLISECONDS)
                if (q != null) {
                    if (tipo == SomCodec.ALAW) toca(ShortArray(q.dados.size) { ALAW[q.dados[it].toInt() and 255] }) else abre(q.dados)
                }
                codec?.let(::colhe)
            }
        } catch (_: InterruptedException) {
        } catch (e: Exception) {
            if (!fim) e.printStackTrace()
        }
        try { codec?.release() } catch (_: Exception) { }
        try { trilha?.release() } catch (_: Exception) { }
    }

    private fun comeca(d: ByteArray): MediaCodec {
        val f: MediaFormat
        if (tipo == SomCodec.AMR) {
            f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AMR_NB, 8000, 1)
        } else {
            val i = (d[2].toInt() shr 2) and 15
            taxa = TAXAS.getOrElse(i) { 16000 }
            canais = maxOf(1, ((d[2].toInt() and 1) shl 2) or ((d[3].toInt() shr 6) and 3))
            f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, taxa, canais)
            val c = (2 shl 11) or (i shl 7) or (canais shl 3)
            f.setByteBuffer("csd-0", ByteBuffer.wrap(byteArrayOf((c shr 8).toByte(), c.toByte())))
        }
        val c = MediaCodec.createDecoderByType(f.getString(MediaFormat.KEY_MIME)!!)
        codec = c
        c.configure(f, null, null, 0)
        c.start()
        return c
    }

    private fun abre(d: ByteArray) {
        val c = codec ?: comeca(d)
        val i = c.dequeueInputBuffer(50_000)
        if (i < 0) return
        val pula = if (tipo == SomCodec.AMR) 0 else if (d[1].toInt() and 1 != 0) 7 else 9
        c.getInputBuffer(i)!!.apply { clear(); put(d, pula, d.size - pula) }
        c.queueInputBuffer(i, 0, d.size - pula, System.nanoTime() / 1000, 0)
    }

    private fun colhe(c: MediaCodec) {
        while (true) {
            val i = c.dequeueOutputBuffer(info, 0)
            if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                taxa = c.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                canais = c.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                trilha?.release()
                trilha = null
            } else if (i >= 0) {
                val b = c.getOutputBuffer(i)!!
                b.position(info.offset)
                b.limit(info.offset + info.size)
                val s = ShortArray(info.size / 2)
                b.order(ByteOrder.nativeOrder()).asShortBuffer().get(s)
                c.releaseOutputBuffer(i, false)
                toca(s)
            } else if (i == MediaCodec.INFO_TRY_AGAIN_LATER) {
                return
            }
        }
    }

    private fun toca(s: ShortArray) {
        if (s.isEmpty()) return
        val t = trilha ?: abreTrilha()
        t.write(s, 0, s.size)
        if (BuildConfig.DEBUG) mede(s)
    }

    private fun abreTrilha(): AudioTrack {
        val saida = if (canais == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val pcm = AudioFormat.ENCODING_PCM_16BIT
        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(taxa).setChannelMask(saida).setEncoding(pcm).build())
            .setBufferSizeInBytes(maxOf(AudioTrack.getMinBufferSize(taxa, saida, pcm), taxa * canais * 2 * 3 / 10))
            .build()
        t.play()
        trilha = t
        return t
    }

    // so na versao de teste: mostra no registro qual nota esta tocando
    private var amostras = 0
    private var voltas = 0
    private var ultimo: Short = 0

    private fun mede(s: ShortArray) {
        for (i in s.indices step canais) {
            if (ultimo < 0 && s[i] >= 0) voltas++
            ultimo = s[i]
        }
        amostras += s.size / canais
        if (amostras >= 2 * taxa) {
            Log.i("Cameras", "som $tipo ${voltas * taxa / amostras} Hz, taxa $taxa")
            amostras = 0
            voltas = 0
        }
    }

    private companion object {
        val TAXAS = listOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)
        val ALAW = ShortArray(256) { v ->
            val a = v xor 0x55
            val base = (a and 15) shl 4
            val parte = (a and 0x70) shr 4
            val t = when (parte) { 0 -> base + 8; 1 -> base + 0x108; else -> (base + 0x108) shl (parte - 1) }
            (if (a and 0x80 != 0) t else -t).toShort()
        }
    }
}
