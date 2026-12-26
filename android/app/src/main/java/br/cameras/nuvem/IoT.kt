// Protocolo da nuvem Yoosee/Gwell, adaptado de github.com/bukta-attila/ha-yoosee; setas adaptadas de
// github.com/lucas-fsousa/CommunityCamGuard (licencas MIT, ver LICENCAS.md)
package br.cameras.nuvem

/** Cameras com identificacao de 10 digitos. `ficha` sao os 64 bytes da chave de acesso da conta. */
class ClienteIoT(
    acesso: String, private val ficha: Bytes, private val aparelho: ULong, fila: Fila,
    private val host: String = HOST, private val porta: Int = 51701
) : ClienteNuvem(fila) {
    private class Quadro(val sessao: Boolean, val tipo: Int, val id: ULong, val seq: UInt, val ref: UInt, val opcoes: UInt, val corpo: Bytes)
    private class Pedido(val seq: UInt, val soAck: Boolean, val fim: (Quadro, Endereco) -> Unit)

    private val eu: ULong = acesso.toULongOrNull() ?: (acesso.toLongOrNull() ?: 0L).toULong()
    private var seq = aleatorio32()
    private val pedidos = HashMap<Int, Pedido>()
    private var servidor: Endereco? = null
    private var chave: RC5? = null
    private var sessao = 0uL
    private var meuIP = 0u
    private var minhaPorta = 0
    private var contador = 0u
    private var intervalo = 50.0

    // ligacao com a camera
    private val link = (1 + sorteador.nextInt(0xFFFFFF)).toUInt()
    private val fluxo = aleatorio32()
    private val chaveMidia = aleatorio(8)
    private val cifraMidia = RC5(chaveMidia)
    private val parametro = zeros(32).also { it[0] = 2; it.grava(le16(0x36DB), 23) }
    /** Endereco e se e uma ponte (servidor no meio do caminho). */
    private val candidatos = ArrayList<Pair<Endereco, Boolean>>()
    private var caminho: Pair<Endereco, Boolean>? = null
    private var rodada = 0u
    private lateinit var dados: KCP
    private lateinit var controle: KCP
    private var restoDados = Bytes(0)
    private var restoControle = Bytes(0)
    private var aceito = false
    private var chegouVideo = false
    private val separador = SeparadorIoT()

    // setas: "apertou" comeca a girar e "soltou" para
    private var girando = -1
    private var toque = 0
    /** Ultimo "soltou" ainda sem confirmacao. */
    private var soltando: UInt? = null

    // Quadros

    private fun selados(f: Bytes): Int {
        val op = f.u32(0x14)
        return f.u16(2) - 24 - (if (op and PROVA != 0u) 80 else 0) - (if (op and HORA != 0u) 16 else 0)
    }

    private fun soma(f: Bytes): UInt {
        var v = f.u32(20) and 0xFFFFFFu
        for (o in 0..12 step 4) v = v xor f.u32(o)
        val fim = 24 + selados(f) / 4 * 4
        for (o in 24..fim - 4 step 4) v = v xor f.u32(o)
        return v
    }

    private fun chaveDo(f: Bytes): RC5? =
        if (f.u8(0x16) and 3 == 1) RC5(f.parte(0, 4) + f.parte(0x14, 0x17) + by(0)) else chave

    private fun cruza(f: Bytes) {
        for (i in 0 until 8) f[4 + i] = (f.u8(4 + i) xor f.u8(12 + i)).toByte()
    }

    private fun proximo(): UInt = ++seq

    private fun claro(sessao: Boolean, tipo: Int, id: ULong, seq: UInt, op: UInt, corpo: Bytes): Bytes {
        val f = by(if (sessao) 0x7E else 0x7F, tipo) + le16(24 + corpo.size) + le64(id) + le32(seq) + zeros(4) + le32(op) + corpo
        f.grava(le32(soma(f)), 0x10)
        return f
    }

    private fun sela(claro: Bytes): Bytes {
        val f = claro.copyOf()
        val c = chaveDo(f) ?: return f
        c.cifra(f, 12, 1)
        c.cifra(f, 24, selados(f) / 8)
        Cifra.base.cifra(f, 4, 1)
        cruza(f)
        return f
    }

    private fun decodifica(d: Bytes): Quadro? {
        if (d.size < 24 || d.u8(0) !in 0x7E..0x7F || d.u16(2) != d.size || selados(d) < 0) return null
        val f = d.copyOf()
        if (f.u8(0x16) and 3 != 0) {
            val c = chaveDo(f) ?: return null
            cruza(f)
            Cifra.base.decifra(f, 4, 1)
            c.decifra(f, 12, 1)
            c.decifra(f, 24, selados(f) / 8)
        }
        val op = f.u32(0x14)
        if (op and RESPOSTA == 0u && f.u32(0x10) != soma(f)) return null
        // so listas compridas vem compactadas, e o app nao usa nenhuma
        val compactado = op and 1u != 0u && op and (ACK or PEDE_ACK or RESPOSTA) == PEDE_ACK
        return Quadro(f.u8(0) == 0x7E, f.u8(1), f.u64(4), f.u32(12), f.u32(0x10), op, if (compactado) Bytes(0) else f.parte(24, f.size))
    }

    private fun sal(): UInt = sorteador.nextInt(0x8000).toUInt() shl 1

    /** Mensagem comum depois da entrada. */
    private fun mensagem(tipo: Int, corpo: Bytes, seq: UInt, op: UInt): Bytes =
        sela(claro(true, tipo, sessao, seq, SESSAO or op or sal(), corpo))

    private fun pede(tipo: Int, quadro: Bytes, seq: UInt, para: List<Endereco>, cada: Double = 0.6, vezes: Int,
                     soAck: Boolean = false, erro: String, fim: (Quadro, Endereco) -> Unit) {
        pedidos[tipo] = Pedido(seq, soAck, fim)
        fun tenta(n: Int) {
            if (pedidos[tipo]?.seq != seq) return
            if (n == vezes) return falha(erro)
            for (e in para) udp?.envia(quadro, e)
            depois(cada) { tenta(n + 1) }
        }
        tenta(0)
    }

    // Entrada

    override fun comeca() {
        if (ficha.size < 64) return falha("chave da conta inválida", vencida = true)
        if (!abreSocket(::chegou)) return
        resolve(listOf(host), porta) { enderecos ->
            val s = proximo()
            val q = sela(claro(false, 0x15, eu, s, FIXO, by(1) + zeros(15)))
            pede(0x15, q, s, enderecos, vezes = 9, erro = "a nuvem não respondeu") { r, _ -> escolheServidor(r.corpo) }
        }
    }

    private fun escolheServidor(b: Bytes) {
        if (b.size < 8 || b.u8(6) == 0 || b.size < 8 + b.u8(6) * 36) return falha("a nuvem não indicou servidor")
        val lista = (0 until b.u8(6)).map { Endereco(b, 8 + 36 * it, b.b16(8 + 36 * it + 24)) }
        val s = proximo()
        val q = sela(claro(false, 0x01, eu, s, FIXO, le16(2) + le16(0) + le64(agoraMs()) + zeros(32)))
        pede(0x01, q, s, lista, vezes = 9, erro = "nenhum servidor da nuvem respondeu") { _, de ->
            servidor = de
            certifica(de)
        }
    }

    private fun chaveDoSorteio(n: Bytes): Bytes {
        var a = 0u
        var c = 0x1505u
        var d = 0u
        for (i in n.indices) {
            val b = n.u8(i).toUInt()
            a = a * 0x83u + b
            c = c * 0x21u + b
            d = d * 0x1003Fu + b
        }
        return le32(a) + le32(Cifra.resumo(n)) + le32(c) + le32(d)
    }

    private fun prova(claro: Bytes): Bytes {
        val publica = ficha.parte(0, 48)
        val sorteio = aleatorio(12)
        val tudo = sorteio + publica
        val total = (0 until 60 step 2).sumOf { tudo.u16(it) } and 0xFFFF
        val cabeca = by(1, 1) + le16(total) + sorteio
        val mac = Cifra.hmacMD5(ficha.parte(48, 64), claro.parte(12, 20) + cabeca + publica)
        return cabeca + Cifra.aesCBC(chaveDoSorteio(sorteio), "iotVideo".toByteArray() + zeros(8), publica) + mac
    }

    private fun certifica(de: Endereco) {
        val material = aleatorio(32)
        val s = proximo()
        val corpo = le16(1) + le16(0) + le32(Cifra.resumo(material)) + RC5.cifra64(ficha.parte(48, 64), material) +
            le32(0x408u) + le64(agoraMs()) + zeros(8 + 80)
        val f = claro(false, 0x0C, eu, s, FIXO or PEDE_ACK or PEDE_RESPOSTA or PROVA or HORA or sal(), corpo)
        f.grava(prova(f), f.size - 80)
        pede(0x0C, sela(f), s, listOf(de), vezes = 16, erro = "a nuvem não respondeu à entrada") { r, _ ->
            if (r.corpo.size < 12 || r.corpo.u16(2) != 0) {
                falha("sessão vencida", vencida = true)
            } else {
                sessao = r.corpo.u64(4)
                chave = RC5(material)
                meuIP = SocketUDP.meuEndereco(de)
                minhaPorta = udp?.portaLocal ?: 0
                apresenta(de)
            }
        }
    }

    private fun apresenta(de: Endereco) {
        val s = proximo()
        val corpo = le16(0x3E) + by(0, 2) + le32(0x002E062Fu) + le32(0x28100000u) + zeros(20) + by(1, 0, 0, 0, 0x80, 0x08)
        val q = mensagem(0xA6, corpo, s, PEDE_ACK or PEDE_RESPOSTA)
        pede(0xA6, q, s, listOf(de), vezes = 30, erro = "a nuvem não completou a entrada") { r, _ ->
            if (r.corpo.size < 4 || r.corpo.u16(2) != 0) {
                falha("a nuvem recusou a entrada")
            } else {
                batimento()
                sempre({ intervalo }) { batimento() }
                liga()
            }
        }
    }

    private fun batimento() {
        val para = servidor ?: return
        contador++
        val s = proximo()
        val corpo = le16(2) + be16(minhaPorta) + le32(meuIP) + by(0, 4) + zeros(10) + le32(contador)
        pede(0xA0, mensagem(0xA0, corpo, s, PEDE_RESPOSTA), s, listOf(para), cada = 2.0, vezes = 10,
            erro = "a nuvem parou de responder") { r, _ ->
            if (r.corpo.size > 9 && r.corpo.u8(9) in 10..60) intervalo = r.corpo.u8(9).toDouble()
        }
    }

    // Ligacao com a camera

    private fun liga() {
        val para = servidor ?: return
        passo = 1
        val s = proximo()
        var corpo = le16(0x0581) + le16(0) + le32(link) + le64(eu) + le64(aparelho)
        for (v in intArrayOf(0, 1, 0, minhaPorta, 0, 0)) corpo += le16(v)
        corpo += zeros(4) + le32(meuIP) + zeros(16 + 36) + chaveMidia
        corpo += le32(0u) + le32(fluxo) + le32(1u) + le32(1u) + parametro + by(2)
        val q = mensagem(0xA4, corpo, s, PEDE_ACK)
        pede(0xA4, q, s, listOf(para), vezes = 10, soAck = true, erro = "a nuvem não aceitou a chamada") { _, _ ->
            depois(9.0) { if (passo == 1) falha("a câmera não atendeu") }
        }
    }

    private fun recebeuCaminhos(b: Bytes) {
        if (passo != 1 || b.size < 0x62 || b.u32(4) != link) return
        val n = minOf(b.u8(0x60), 16)
        if (b.size < 0x62 + 16 * n) return
        val casa = Endereco(b, 0x4C, b.u16(0x42))
        if (casa.porta != 0 && casa.ip != 0u) candidatos += casa to false
        for (i in 0 until n) {
            val o = 0x62 + 16 * i
            val soTCP = b.u16(o + 8) and 4 != 0
            for (p in if (soTCP) listOf(b.u16(o + 10)) else listOf(b.b16(o + 10), b.u16(o + 10))) {
                val e = Endereco(b, o + 12, p) to true
                if (p != 0 && e !in candidatos) candidatos += e
            }
        }
        if (candidatos.isEmpty()) return falha("sem caminho até a câmera")
        dados = KCP(link, 888, 256, ::manda)
        controle = KCP(link or 0x80000000u, 888, 256, ::manda)
        passo = 2
        mede()
        depois(8.0) { if (passo == 2) falha("sem caminho até a câmera") }
    }

    private fun pacote(dados: Bytes, tipo: Int, para: ULong?): Bytes {
        val dentro = if (para != null) le64(para) + dados else dados
        val n = 6 + dentro.size
        val tamanho = (n and 7) or ((n shr 3) shl 8)
        var x = 0
        for (i in 0 until minOf(12, dentro.size / 2)) {
            val v = dentro.u16(2 * i)
            x = x xor (((v shl i) or (v shr (16 - i))) and 0xFFFF)
        }
        return by(0xC0, tipo) + le16(tamanho) + le16(x xor tamanho) + dentro
    }

    private fun envia(d: Bytes, tipo: Int, e: Endereco, ponte: Boolean) {
        udp?.envia(pacote(d, tipo or (if (ponte) 0x20 else 0x10), if (ponte) aparelho else null), e)
    }

    private fun manda(d: Bytes) { caminho?.let { envia(d, 0, it.first, it.second) } }

    private fun medida(tipo: Int, link: UInt, op: UInt, de: ULong, para: ULong, rodada: UInt, hora: ULong,
                       rota: UInt, tamanho: UInt, vivo: Int, fluxo: UInt): Bytes =
        by(0, tipo, 0x44, 0) + le32(link) + le32(op) + le64(de) + le64(para) + le32(rodada) + le64(hora) + zeros(8) +
            le32(rota) + le32(tamanho) + zeros(8) + by(2, vivo, 0, 0) + le32(fluxo)

    /** Testa os caminhos ate a camera e, depois, mantem o escolhido aberto. */
    private fun mede() {
        rodada++
        val ativo = caminho
        for ((e, ponte) in if (ativo != null) listOf(ativo) else candidatos.toList()) {
            val m = medida(1, link, 8u, eu, aparelho, rodada, agoraMs(), if (ponte) 0u else 4u, 72u, if (ativo != null) 2 else 1, fluxo)
            envia(m, 0x80, e, ponte)
        }
        depois(if (ativo != null) 2.0 else if (rodada < 4u) 0.1 else 0.3) { mede() }
    }

    private fun daCamera(d: Bytes, de: Endereco) {
        if (passo < 2 || d.size < 6) return
        val n = (d.u8(2) and 7) or (d.u8(3) shl 3)
        val ponte = d.u8(1) and 0x60 != 0
        val comeco = if (ponte) 14 else 6
        if (comeco + 24 > n || n > d.size) return
        val p = d.parte(comeco, n)
        if (d.u8(1) and 0x80 == 0) {
            if (p.u32(0) and 0x7FFFFFFFu != link) return
            controle.entrada(p)
            dados.entrada(p)
            escoa()
            return
        }
        if (p.u32(4) and 0x7FFFFFFFu != link) return
        if (p.u8(1) == 1) {
            val m = p + zeros(maxOf(0, 72 - p.size))
            val tamanho = minOf(maxOf(m.u32(52).toLong(), 0x44L), p.size.toLong()).toInt()
            val r = medida(2, m.u32(4), 0u, m.u64(20), m.u64(12), m.u32(28), m.u64(32), m.u32(48), tamanho.toUInt(), 0, 0u)
            envia(r.copyOf(tamanho), 0x80, de, ponte)
        } else if (p.u8(1) == 2 && caminho == null && (!ponte || (de to true) in candidatos)) {
            caminho = de to ponte
            pedeVideo()
        }
    }

    // Video

    private fun comando(c: UInt): Bytes =
        by(3, if (c == 1u) 2 else 0, 76, 0) + le32(fluxo) + le32(c) + le32(0u) + le32(1u) + le32(1u) + parametro + zeros(6) +
            le16(0) + le16(1) + le16(0) + zeros(8)

    private fun pedeVideo() {
        passo = 3
        sempre({ 0.01 }) {
            dados.atualiza()
            controle.atualiza()
            escoa()
            if (dados.morto || controle.morto) falha("a ligação caiu")
        }
        insiste(0.5, 24, "a câmera não liberou o vídeo") { controle.envia(comando(1u)) }
    }

    private fun escoa() {
        for (m in controle.recebidos()) {
            val (lista, resto) = registros(restoControle + m)
            restoControle = resto
            lista.forEach { registro(it.first, it.second) }
        }
        for (m in dados.recebidos()) {
            val (lista, resto) = registros(restoDados + m)
            restoDados = resto
            for ((tipo, corpo) in lista) {
                registro(tipo, corpo)
                if (!vivo) return
            }
        }
    }

    private fun registros(b: Bytes): Pair<List<Pair<Int, Bytes>>, Bytes> {
        val saida = ArrayList<Pair<Int, Bytes>>()
        var p = 0
        while (b.size - p >= 4) {
            val n = b.u16(p + 2)
            if (n < 4) {
                falha("dados ilegíveis da câmera")
                return emptyList<Pair<Int, Bytes>>() to Bytes(0)
            }
            if (b.size - p < n) break
            val corpo = b.parte(p + 4, p + n)
            val tipo = b.u8(p)
            saida += tipo to (if (tipo == 2 || tipo == 4) cifraMidia.decifrado(corpo) else corpo)
            p += n
        }
        return saida to b.parte(p, b.size)
    }

    private fun registro(tipo: Int, corpo: Bytes) {
        if (!vivo) return
        if (tipo == 4) {
            for (u in separador.alimenta(corpo)) {
                if (u is Unidade.Video) chegouVideo = true
                aoReceber?.invoke(u)
                if (!vivo) return
            }
        } else if (tipo == 3 && corpo.size >= 12 && corpo.u32(0) == fluxo) {
            when (corpo.u32(4)) {
                2u -> if (!aceito) {
                    aceito = true
                    passo = 4
                    dados.envia(comando(6u))
                    depois(2.0) { if (!chegouVideo) dados.envia(by(4, 2, 32, 0) + cifraMidia.cifrado(zeros(28))) }
                }
                3u -> falha("a câmera recusou o vídeo")
                4u -> falha("a câmera encerrou o vídeo")
            }
        }
    }

    override fun gira(opcao: Int) {
        if (!vivo || !aceito) return
        if (girando != opcao) {
            solta()
            soltando = null
            girando = opcao
            seta(opcao, false)
        }
        // com a seta segurada, novos pedidos chegam antes deste prazo e o giro continua
        val n = ++toque
        depois(0.35) { if (n == toque) solta() }
    }

    private fun seta(opcao: Int, soltou: Boolean): Pair<Bytes, UInt> {
        val texto = "{\"type\":2,\"data\":{\"dir\":$opcao,\"touchType\":${if (soltou) 1 else 0}}}".toByteArray()
        val recado = by(1, 0xFF, 0, 0) + aleatorio(4) + texto
        val corpo = le32(2u) + le64(aparelho) + le64(eu) + le32(aleatorio32() and 0x7FFFFFFFu) + le16(recado.size) + zeros(2) + recado
        val s = proximo()
        val q = mensagem(0xB9, corpo, s, PEDE_ACK)
        servidor?.let { udp?.envia(q, it) }
        return q to s
    }

    private fun solta() {
        if (girando < 0) return
        val (q, s) = seta(girando, true)
        girando = -1
        soltando = s
        // a camera so para quando recebe: repete ate confirmar
        depois(0.3) { if (soltando == s) reenvia(q, s, 1) }
    }

    private fun reenvia(q: Bytes, s: UInt, n: Int) {
        if (n > 5) {
            soltando = null
            aoAvisar?.invoke("A câmera não respondeu às setas")
            return
        }
        servidor?.let { udp?.envia(q, it) }
        depois(0.3) { if (soltando == s) reenvia(q, s, n + 1) }
    }

    private fun respostaDaSeta(b: Bytes) {
        if (b.size < 36 || b.u64(12) != aparelho || b.u8(28) != 1) return
        val erro = Regex("\"err\"\\s*:\\s*(-?\\d+)").find(String(b.parte(36, b.size)))?.groupValues?.get(1) ?: return
        val para = servidor ?: return
        udp?.envia(mensagem(0xBA, zeros(4) + b.parte(12, 20) + b.parte(4, 12) + b.parte(20, 24) + zeros(4), proximo(), PEDE_ACK), para)
        if (erro != "0") aoAvisar?.invoke("A câmera recusou girar (código $erro)")
    }

    override fun despede() {
        pedidos.clear()
        val para = servidor
        if (passo < 1 || para == null) return
        solta()
        val corpo = le32(1u) + le64(aparelho) + le64(eu) + aleatorio(4) + zeros(4) + le32(0u) + le32(link) + le32(link) +
            le32(0x4E22u) + zeros(8)
        udp?.envia(mensagem(0xB9, corpo, proximo(), PEDE_ACK), para)
    }

    // Entrada de dados

    private fun chegou(d: Bytes, de: Endereco) {
        if (!vivo || d.isEmpty()) return
        if (d.u8(0) == 0xC0) return daCamera(d, de)
        val q = decodifica(d) ?: return
        if (if (q.sessao) q.id != sessao else q.tipo == 0x0A && q.id != eu) return

        val ack = q.opcoes and ACK != 0u
        if (!ack && q.opcoes and PEDE_ACK != 0u) {
            val modo = if ((q.opcoes shr 16) and 3u == 1u) FIXO else SESSAO
            udp?.envia(sela(claro(q.sessao, q.tipo, if (q.sessao) q.id else eu, q.seq, ACK or modo, le16(4) + zeros(6))), de)
        }
        if (q.tipo == 0x0A) return falha("outro aparelho entrou na mesma conta")

        val b = q.corpo
        if (!ack && q.tipo == 0xA3) return recebeuCaminhos(b)
        if (!ack && q.tipo == 0xA5) {
            if (b.size < 0x1E || b.u64(0x10) != aparelho) return
            when (val codigo = b.u16(0x1C)) {
                0, 8050 -> return
                8000 -> return falha("a câmera está desligada ou sem internet")
                else -> return falha("a câmera recusou a chamada ($codigo)")
            }
        }
        if (ack && q.tipo == 0xB9) {
            if (q.seq == soltando) soltando = null
            if (b.size >= 4 && b.u16(2) != 0) aoAvisar?.invoke("A nuvem recusou girar (código ${b.u16(2)})")
            return
        }
        if (!ack && q.tipo == 0xB9) {
            if (b.size >= 4 && b.u32(0) == 2u) return respostaDaSeta(b)
            if (b.size >= 0x2C && b.u8(0) and 1 != 0 && b.u8(0x1C) in listOf(0, 2, 3, 4, 9) && b.u32(0x20) == link) {
                falha("a câmera encerrou a chamada")
            }
            return
        }

        val tipo = if (ack) q.tipo else (q.tipo - 1) and 255
        val pedido = pedidos[tipo] ?: return
        if (ack) {
            if (q.seq != pedido.seq || b.size < 4) return
            val codigo = b.u16(2)
            if (codigo != 0) return falha("a nuvem recusou ($codigo)", vencida = tipo == 0x0C && (codigo == 1 || codigo == 4))
            if (!pedido.soAck) return
        } else if (q.opcoes and RESPOSTA != 0u && q.ref != pedido.seq) {
            return
        }
        pedidos.remove(tipo)
        pedido.fim(q, de)
    }

    companion object {
        const val HOST = "list.iotvideo.cloudlinks.cn"
        private const val FIXO = 0x10000u
        private const val SESSAO = 0x20000u
        private const val PEDE_ACK = 0x40000u
        private const val PEDE_RESPOSTA = 0x80000u
        private const val ACK = 0x100000u
        private const val RESPOSTA = 0x200000u
        private const val PROVA = 0x400000u
        private const val HORA = 0x1000000u
    }
}
