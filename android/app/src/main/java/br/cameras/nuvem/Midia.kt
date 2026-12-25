// Protocolo da nuvem Yoosee/Gwell, adaptado de github.com/bukta-attila/ha-yoosee (licenca MIT, ver LICENCAS.md)
package br.cameras.nuvem

enum class SomCodec { AMR, AAC, ALAW, OUTRO }

sealed class Unidade {
    class Video(val dados: Bytes, val hevc: Boolean) : Unidade()
    class Som(val quadros: List<Bytes>, val codec: SomCodec) : Unidade()
}

private const val MAX_QUADRO = 4 shl 20

/** Separa os quadros de video e som que chegam juntos no mesmo fluxo. */
abstract class Separador {
    protected var b = ByteArray(1 shl 16)
    /** Quantos bytes de `b` valem. */
    protected var n = 0

    fun alimenta(d: Bytes): List<Unidade> {
        if (n + d.size > b.size) b = b.copyOf(maxOf(2 * b.size, n + d.size))
        d.copyInto(b, n)
        n += d.size
        val saida = ArrayList<Unidade>()
        val usados = separa(saida)
        b.copyInto(b, 0, usados, n)
        n -= usados
        return saida
    }

    /** Devolve quantos bytes ja foram usados. */
    protected abstract fun separa(saida: MutableList<Unidade>): Int

    protected fun temMarca(p: Int) = b.u32(p) == 0x88FFFFFFu

    protected fun fatias(inicio: Int, tamanhos: List<Int>): List<Bytes> {
        var o = inicio
        return tamanhos.map { t -> b.parte(o, o + t).also { o += t } }
    }
}

/** Cameras de 8 digitos. */
class SeparadorGwell : Separador() {
    override fun separa(saida: MutableList<Unidade>): Int {
        var p = 0
        while (n - p >= 28) {
            if (!temMarca(p)) { p++; continue }
            val versao = b.u8(p + 4)
            val tipo = b.u8(p + 5)
            val q = b.u16(p + 6)
            val video = b.u32(p + 8).toLong()
            if (tipo == 1 || (tipo == 2 && q > 64)) { p += 28; continue }
            if (q > 64 || video > MAX_QUADRO) { p += 4; continue }
            val tabela = p + 28
            val inicio = tabela + 2 * q * (if (versao and 1 == 1) 2 else 1)
            if (inicio > n) break
            val tamanhos = (0 until q).map { b.u16(tabela + 2 * it) }
            val fim = inicio + tamanhos.sum() + video.toInt()
            if (fim > n) break
            if (q > 0) saida += Unidade.Som(fatias(inicio, tamanhos), SomCodec.AMR)
            if (video > 0) saida += Unidade.Video(b.parte(fim - video.toInt(), fim), versao and 0x10 != 0)
            p = fim
        }
        return p
    }
}

/** Cameras de 10 digitos (dois formatos possiveis). */
class SeparadorIoT : Separador() {
    private var versao = 0
    private var hevc = false
    private var som = SomCodec.OUTRO
    private val pedacos = HashMap<UInt, Bytes>()

    override fun separa(saida: MutableList<Unidade>): Int {
        if (versao == 0 && n >= 4) versao = if (temMarca(0)) 1 else 2
        var p = 0
        while (n - p >= 8) {
            val usados = (if (versao == 1) v1(p, saida) else v2(p, saida)) ?: break
            p += maxOf(1, usados)
        }
        return p
    }

    private fun formatoVideo(v: Int) { hevc = v == 5 }
    private fun formatoSom(a: Int) {
        som = when (a) { 4 -> SomCodec.AAC; 5 -> SomCodec.AMR; 1 -> SomCodec.ALAW; else -> SomCodec.OUTRO }
    }

    /** null = falta chegar mais; 0 = nao e um quadro */
    private fun v1(p: Int, saida: MutableList<Unidade>): Int? {
        val tipo = b.u8(p + 5)
        if (!temMarca(p) || b.u8(p + 4) > 15 || tipo > 5) return 0
        val cabeca = if (tipo == 2) 8 else 28
        val resta = n - p
        if (resta < cabeca) return null
        val q = b.u16(p + 6)
        if (tipo == 1 || tipo == 5) {
            if (tipo == 1) { formatoVideo(b.u8(p + 18)); formatoSom(b.u8(p + 8)) }
            return cabeca
        }
        if (tipo >= 2) return if (resta < cabeca + q) null else cabeca + q
        val video = b.u32(p + 8).toLong()
        if (video > MAX_QUADRO) return 0
        if (resta < cabeca + 2 * q) return null
        val tamanhos = (0 until q).map { b.u16(p + cabeca + 2 * it) }
        val total = cabeca + 2 * q + tamanhos.sum() + video.toInt()
        if (resta < total) return null
        if (q > 0) saida += Unidade.Som(fatias(p + cabeca + 2 * q, tamanhos), som)
        if (video > 0) saida += Unidade.Video(b.parte(p + total - video.toInt(), p + total), hevc)
        return total
    }

    private fun v2(p: Int, saida: MutableList<Unidade>): Int? {
        val tipo = b.u8(p)
        val t = b.u32(p + 4).toLong()
        if (b.u8(p + 1) != 0 || (tipo !in 0x80..0x83 && tipo !in 0xF0..0xF3) || t <= 0 || t > MAX_QUADRO) return 0
        val total = 8 + t.toInt()
        if (n - p < total) return null
        quadroV2(b.parte(p, p + total), saida)
        return total
    }

    private fun quadroV2(q: Bytes, saida: MutableList<Unidade>) {
        val tipo = q.u8(0)
        if (tipo >= 0xF0) {
            pedaco(tipo, q, saida)
        } else if (tipo == 0x81 && q.size > 9) {
            var o = 10
            var falta = q.u8(9)
            while (falta-- > 0 && o + 19 < q.size) {
                if (q.u8(o + 2) <= 1) {
                    if (q.u8(o + 1) == 1) formatoVideo(q.u8(o + 12))
                    if (q.u8(o + 1) == 2) formatoSom(q.u8(o + 12))
                }
                o += 20
            }
        } else if (tipo == 0x80 && q.size >= 24 && q.u8(10) <= 1) {
            if (q.u8(8) and 1 != 0) {
                var o = 24
                repeat(q.u8(11) and 15) {
                    if (o + 8 > q.size) return
                    val t = q.u16(o)
                    if (o + 8 + t > q.size) return
                    saida += Unidade.Som(listOf(q.parte(o + 8, o + 8 + t)), som)
                    o += 8 + t
                }
            } else if (q.u8(8) and 2 != 0) {
                saida += Unidade.Video(q.parte(24, q.size), hevc)
            }
        }
    }

    private fun pedaco(tipo: Int, q: Bytes, saida: MutableList<Unidade>) {
        if (q.size < 20) return
        val id = q.u32(8)
        val dados = q.parte(20, q.size)
        when (tipo) {
            0xF0 -> {
                if (pedacos.size >= 8) pedacos.clear()
                pedacos[id] = dados
            }
            0xF3 -> pedacos.remove(id)
            else -> {
                val tudo = (pedacos[id] ?: return) + dados
                if (tipo == 0xF2 || tudo.size > MAX_QUADRO) pedacos.remove(id) else pedacos[id] = tudo
                if (tipo == 0xF2 && tudo.size > 8 && tudo.u8(0) < 0xF0 && tudo.u32(4).toLong() == tudo.size - 8L) quadroV2(tudo, saida)
            }
        }
    }
}
