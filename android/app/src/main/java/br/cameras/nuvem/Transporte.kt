// Protocolo da nuvem Yoosee/Gwell, adaptado de github.com/bukta-attila/ha-yoosee (licenca MIT, ver LICENCAS.md)
package br.cameras.nuvem

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/** Tudo de uma camera roda aqui, uma coisa de cada vez. */
class Fila(nome: String) {
    private val ex = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, nome).apply { isDaemon = true } }

    fun ja(acao: () -> Unit) = depois(0.0, acao)

    fun depois(segundos: Double, acao: () -> Unit) {
        try {
            ex.schedule({ try { acao() } catch (e: Exception) { e.printStackTrace() } }, (segundos * 1e6).toLong(), TimeUnit.MICROSECONDS)
        } catch (_: RejectedExecutionException) {
        }
    }

    fun encerra() { ex.shutdown() }
}

/** `ip` guarda os 4 bytes na ordem da rede. */
data class Endereco(val ip: UInt, val porta: Int) {
    constructor(b: Bytes, o: Int, porta: Int) : this(b.u32(o), porta)

    val inet: InetAddress get() = InetAddress.getByAddress(le32(ip))

    companion object {
        fun resolve(host: String, porta: Int): List<Endereco> = try {
            InetAddress.getAllByName(host).filterIsInstance<Inet4Address>().map { Endereco(it.address, 0, porta) }.distinct()
        } catch (_: IOException) {
            emptyList()
        }
    }
}

/** Socket UDP que conversa com varios enderecos (servidores da nuvem e camera). */
class SocketUDP(fila: Fila, aoReceber: (Bytes, Endereco) -> Unit) {
    private val s = DatagramSocket().apply { receiveBufferSize = 1 shl 20 }
    val portaLocal: Int get() = s.localPort

    init {
        Thread({
            val p = DatagramPacket(ByteArray(4096), 4096)
            while (!s.isClosed) {
                try {
                    p.length = 4096
                    s.receive(p)
                } catch (_: IOException) {
                    if (s.isClosed) break
                    Thread.sleep(20)
                    continue
                }
                val ip = p.address as? Inet4Address ?: continue
                val dados = p.data.copyOf(p.length)
                val de = Endereco(ip.address, 0, p.port)
                fila.ja { aoReceber(dados, de) }
            }
        }, "rede").apply { isDaemon = true }.start()
    }

    fun envia(d: Bytes, para: Endereco) {
        if (para.porta !in 1..65535) return
        try { s.send(DatagramPacket(d, d.size, para.inet, para.porta)) } catch (_: IOException) { }
    }

    fun fecha() = s.close()

    companion object {
        /** Endereco deste aparelho visto na direcao do servidor. */
        fun meuEndereco(servidor: Endereco): UInt = try {
            DatagramSocket().use { s ->
                s.connect(servidor.inet, servidor.porta)
                (s.localAddress as? Inet4Address)?.address?.u32(0) ?: 0u
            }
        } catch (_: Exception) {
            0u
        }
    }
}

/** Entrega confiavel e em ordem por cima do UDP. */
class KCP(private val conv: UInt, private val mtu: Int = 1032, private val janela: Int = 64, private val saida: (Bytes) -> Unit) {
    private class Segmento(val sn: UInt, val dados: Bytes) {
        var reenvio = 0u
        var rto = 0u
        var pulado = 0
        var envios = 0
    }

    private var janelaRemota = 64
    private var sndUna = 0u
    private var sndNxt = 0u
    private var rcvNxt = 0u
    private val filaEnvio = ArrayDeque<Bytes>()
    private val enviados = ArrayList<Segmento>()
    private val fora = HashMap<UInt, Bytes>()
    private val prontos = ArrayList<Bytes>()
    private val acks = ArrayList<Pair<UInt, UInt>>()
    private var srtt = 0
    private var rttvar = 0
    private var rto = 200u
    private var agora = 0u
    private var proximo = 0u
    private var avisaJanela = false
    var morto = false
        private set

    private fun dif(a: UInt, b: UInt): Int = (a - b).toInt()

    fun envia(m: Bytes) { filaEnvio.addLast(m) }

    /** Mensagens completas, na ordem. */
    fun recebidos(): List<Bytes> {
        val tudo = ArrayList<Bytes>()
        while (prontos.isNotEmpty()) {
            if (prontos.size >= janela) avisaJanela = true
            tudo += prontos
            prontos.clear()
            junta()
        }
        return tudo
    }

    private fun junta() {
        while (prontos.size < janela) {
            prontos += fora.remove(rcvNxt) ?: return
            rcvNxt++
        }
    }

    fun entrada(b: Bytes) {
        var p = 0
        while (p + CABECALHO <= b.size) {
            val c = b.u32(p)
            val cmd = b.u8(p + 4)
            val wnd = b.u16(p + 6)
            val ts = b.u32(p + 8)
            val sn = b.u32(p + 12)
            val una = b.u32(p + 16)
            val n = b.u32(p + 20).toLong()
            p += CABECALHO
            if (n > b.size - p || cmd !in 81..84) return
            val dados = b.parte(p, p + n.toInt())
            p += n.toInt()
            if (c != conv) continue
            janelaRemota = wnd
            enviados.removeAll { dif(una, it.sn) > 0 }
            encolhe()
            when (cmd) {
                82 -> {
                    val rtt = dif(agora, ts)
                    if (rtt >= 0) mede(rtt)
                    confirma(sn)
                }
                81 -> if (dif(sn, rcvNxt + janela.toUInt()) < 0) {
                    acks += sn to ts
                    if (dif(sn, rcvNxt) >= 0 && sn !in fora) {
                        fora[sn] = dados
                        junta()
                    }
                }
                83 -> avisaJanela = true
            }
        }
    }

    private fun encolhe() { sndUna = enviados.firstOrNull()?.sn ?: sndNxt }

    private fun confirma(sn: UInt) {
        if (dif(sn, sndUna) < 0 || dif(sn, sndNxt) >= 0) return
        for (i in enviados.indices) {
            if (enviados[i].sn == sn) {
                enviados.removeAt(i)
                break
            }
            if (dif(sn, enviados[i].sn) > 0) enviados[i].pulado++
        }
        encolhe()
    }

    private fun mede(rtt: Int) {
        if (srtt == 0) {
            srtt = rtt
            rttvar = rtt / 2
        } else {
            rttvar = (3 * rttvar + Math.abs(rtt - srtt)) / 4
            srtt = maxOf(1, (7 * srtt + rtt) / 8)
        }
        rto = (srtt + maxOf(INTERVALO.toInt(), 4 * rttvar)).coerceIn(30, 60000).toUInt()
    }

    fun descarrega() {
        var pacote = Bytes(0)
        val livre = maxOf(0, janela - prontos.size)
        fun poe(cmd: Int, ts: UInt, sn: UInt, dados: Bytes) {
            if (pacote.size + CABECALHO + dados.size > mtu && pacote.isNotEmpty()) {
                saida(pacote)
                pacote = Bytes(0)
            }
            pacote += le32(conv) + by(cmd, 0) + le16(livre) + le32(ts) + le32(sn) + le32(rcvNxt) + le32(dados.size.toUInt()) + dados
        }
        for ((sn, ts) in acks) poe(82, ts, sn, Bytes(0))
        acks.clear()
        if (avisaJanela) {
            poe(84, 0u, 0u, Bytes(0))
            avisaJanela = false
        }
        val cabe = minOf(janela, janelaRemota).toUInt()
        while (filaEnvio.isNotEmpty() && dif(sndNxt, sndUna + cabe) < 0) {
            enviados += Segmento(sndNxt, filaEnvio.removeFirst())
            sndNxt++
        }
        for (e in enviados) {
            if (e.envios == 0) {
                e.rto = rto
            } else if (dif(agora, e.reenvio) >= 0) {
                e.rto += rto / 2u
            } else if (e.pulado >= 2) {
                e.pulado = 0
            } else {
                continue
            }
            e.reenvio = agora + e.rto
            e.envios++
            poe(81, agora, e.sn, e.dados)
            if (e.envios >= 20) morto = true
        }
        if (pacote.isNotEmpty()) saida(pacote)
    }

    fun atualiza() {
        agora = (System.nanoTime() / 1_000_000).toUInt()
        val d = dif(agora, proximo)
        if (d >= 0 || d < -10000) {
            proximo = agora + INTERVALO
            descarrega()
        }
    }

    private companion object {
        const val CABECALHO = 24
        const val INTERVALO = 15u
    }
}
