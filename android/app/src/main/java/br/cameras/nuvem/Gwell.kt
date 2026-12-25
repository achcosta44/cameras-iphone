// Protocolo da nuvem Yoosee/Gwell, adaptado de github.com/bukta-attila/ha-yoosee (licenca MIT, ver LICENCAS.md)
package br.cameras.nuvem

/** Cameras com identificacao de 8 digitos. */
class ClienteGwell(
    private val conta: Conta, private val aparelho: ULong, senha: String, hd: Boolean, fila: Fila,
    private val hosts: List<String> = HOSTS, private val porta: Int = 51701
) : ClienteNuvem(fila) {
    /** `codigos` e `sessao` tem 8 bytes cada. */
    class Conta(val usuario: UInt, val codigos: Bytes, val sessao: Bytes)

    private class Quadro(val tipo: Int, val id: UInt, val opcoes: Int, val avisos: Int, val resposta: UInt,
                         val corpo: Bytes, val claro: Bytes) {
        val confirma get() = opcoes and 0x10 != 0
        val responde get() = opcoes and 0x20 != 0
        val pedeConfirmacao: Boolean get() {
            val proc = (opcoes shr 2) and 3
            return !confirma && (if (responde) proc != 0 else proc and 1 != 0)
        }
    }

    private data class Chave(val tipo: Int, val id: UInt, val ack: Boolean)

    private val senha = Cifra.embaralhaSenha(Cifra.numeroDaSenha(senha))
    private val definicao = if (hd) 1u else 2u
    private var servidor: Endereco? = null
    private var etiqueta = zeros(2)
    private var chave: RC5? = null
    private var proximoId = sorteador.nextInt(0x40000000).toUInt()
    private val inicio = System.currentTimeMillis()
    private val esperando = HashMap<Chave, (Quadro?) -> Unit>()

    // ligacao com a camera
    private val link = aleatorio32()
    private var direto: Endereco? = null
    private var pontes: List<Endereco> = emptyList()
    private var diretoOk = false
    private var ponteOk: Endereco? = null
    private var rodada = 0u
    private lateinit var controle: KCP
    private lateinit var midia: KCP
    private val fluxo = aleatorio32()
    private var aceito = false
    private val separador = SeparadorGwell()

    // Quadros do servidor

    private fun soma(f: Bytes): UInt = f.u32(0) + f.u32(4) + f.u32(8) + f.u32(12) + f.u32(20)

    private fun cripto(quadro: Bytes, cifrar: Boolean): Bytes? {
        val f = quadro.copyOf()
        val c = when (f.u8(0x14) and 3) {
            0 -> return f
            1 -> RC5(f.parte(0, 4) + f.parte(0x14, 0x18))
            2 -> chave ?: return null
            else -> return null
        }
        val blocos = (minOf(f.u16(2), f.size) - 24) / 8
        if (cifrar) {
            Cifra.base.cifra(f, 4, 1)
            c.cifra(f, 12, 1)
            c.cifra(f, 24, blocos)
        } else {
            Cifra.base.decifra(f, 4, 1)
            c.decifra(f, 12, 1)
            c.decifra(f, 24, blocos)
        }
        return f
    }

    private fun novoId(): UInt = ++proximoId

    /** proc: 0 nada, 1 pede confirmacao, 2 pede resposta, 3 os dois */
    private fun monta(tipo: Int, corpo: Bytes, proc: Int, avisos: Int = 0, fixo: Boolean = false, id: UInt,
                      comCodigo: Boolean? = null, b15: Int? = null): Bytes {
        val modo = if (fixo || chave == null) 1 else 2
        val codigo = comCodigo ?: (modo == 1 && tipo != 0x03)
        val dados = if (codigo) corpo + conta.codigos else corpo
        val extra = b15 ?: ((sorteador.nextInt(64) shl 2) or (if (codigo) 1 else 0))
        val f = by(0x7F, tipo) + le16(24 + dados.size) + le32(conta.usuario) + zeros(4) + le32(id) + zeros(4) +
            by(modo or (proc shl 2), extra) + le16(avisos) + dados
        f.grava(le32(soma(f)), 0x10)
        return cripto(f, true) ?: f
    }

    private fun decodifica(d: Bytes): Quadro? {
        if (d.size < 24) return null
        val f = cripto(d, false) ?: return null
        val n = f.u16(2)
        if (n < 24 || n > f.size || (f.u8(0x14) and 0x20 == 0 && f.u32(0x10) != soma(f))) return null
        return Quadro(f.u8(1), f.u32(12), f.u8(0x14), f.u16(0x16), f.u32(0x10), f.parte(24, n), f)
    }

    private fun confirmacao(q: Quadro): Bytes {
        val modo = if (q.opcoes and 3 == 1 || chave == null) 1 else 2
        val p = by(0x7F, q.tipo, 24, 0) + q.claro.parte(4, 16) + zeros(4) + by(modo or 0x10, 0, 0, 0)
        p.grava(le32(soma(p)), 0x10)
        return cripto(p, true) ?: p
    }

    /** Manda e repete ate chegar a resposta (ou a confirmacao, quando nao ha resposta). */
    private fun pede(tipo: Int, quadro: Bytes, id: UInt, resposta: Int?, vezes: Int = 5, fim: (Quadro?) -> Unit) {
        val c = Chave(resposta ?: tipo, id, resposta == null)
        esperando[c] = fim
        fun tenta(n: Int) {
            if (c !in esperando) return
            if (n == vezes) {
                esperando.remove(c)?.invoke(null)
                return
            }
            servidor?.let { udp?.envia(quadro, it) }
            depois(1.0) { tenta(n + 1) }
        }
        tenta(0)
    }

    // Entrada

    override fun comeca() {
        if (!abreSocket(::chegou)) return
        resolve(hosts, porta) { enderecos ->
            passo = 1
            val q = monta(0x2B, zeros(12), 0, fixo = true, id = 0u, comCodigo = false, b15 = 0)
            insiste(2.0, 3, "a nuvem não respondeu") { for (e in enderecos) udp?.envia(q, e) }
        }
    }

    private fun escolheServidor(b: Bytes) {
        if (passo != 1 || b.size < 12) return
        etiqueta = b.parte(0, 2)
        val lista = (0 until b.u8(6)).map { 12 + 12 * it }.filter { it + 8 <= b.size }.map { Endereco(b, it, b.b16(it + 4)) }
        if (lista.isEmpty()) return falha("a nuvem não indicou servidor")
        passo = 2
        insiste(2.0, 3, "nenhum servidor da nuvem respondeu") {
            val q = monta(0x01, le64(agoraMs()), 0, fixo = true, id = novoId(), comCodigo = true, b15 = 0)
            for (e in lista) udp?.envia(q, e)
        }
    }

    private fun apresenta(de: Endereco) {
        if (passo != 2) return
        servidor = de
        passo = 3
        mandaInfo()
        batimento()
        certifica {
            sempre({ 50.0 }) { batimento() }
            liga()
        }
    }

    private fun mandaInfo() {
        val corpo = zeros(48)
        corpo.grava(by(0x2F, 0x06, 0x2E, 0x00, 0x01, 0x06, 0x03), 0)
        corpo[14] = 2
        corpo[16] = 3
        corpo[28] = 0x25
        servidor?.let { udp?.envia(monta(0x81, corpo, 0, id = novoId()), it) }
    }

    private fun batimento() {
        val id = novoId()
        val corpo = zeros(20)
        corpo.grava(etiqueta, 1)
        corpo[4] = 4
        pede(0x21, monta(0x21, corpo, 2, id = id), id, 0x22) { r ->
            if (r != null) {
                if (r.avisos and 8 != 0) certifica {}
                if (r.avisos and 4 != 0) mandaInfo()
            }
        }
    }

    private fun certifica(pronto: () -> Unit) {
        chave = null
        val id = novoId()
        val corpo = conta.codigos + conta.sessao + le32(0xD4D79C1Au)
        pede(0x03, monta(0x03, corpo, 3, avisos = 1, fixo = true, id = id), id, 0x04) { r ->
            val b = r?.corpo
            when {
                r == null || b == null -> falha("a nuvem não respondeu à entrada")
                r.avisos == 3 || r.avisos == 4 -> falha("sessão vencida", vencida = true)
                b.size < 8 || b.u16(4) == 0 || b.size < 8 + b.u16(4) -> falha("a nuvem recusou a entrada")
                else -> mandaChave(b.parte(0, 4), b.parte(8, 8 + b.u16(4)), pronto)
            }
        }
    }

    private fun mandaChave(ficha: Bytes, modulo: Bytes, pronto: () -> Unit) {
        val agora = (System.currentTimeMillis() / 1000).toUInt()
        val material = le32((inicio / 1000).toUInt()) + le32(agora / 7200u) + le32(conta.usuario) + zeros(4) + conta.codigos + zeros(8)
        val selado = Cifra.rsa(material, modulo) ?: return falha("chave da nuvem inválida")
        val corpo = ficha + le32(Cifra.resumo(material)) + le16(selado.size) + selado
        val id = novoId()
        pede(0x05, monta(0x05, corpo, 3, avisos = 1, fixo = true, id = id), id, 0x06) { r ->
            if (r == null || r.avisos != 0) {
                falha("a nuvem recusou a chave")
            } else {
                chave = RC5(material)
                pronto()
            }
        }
    }

    // Ligacao com a camera

    private fun liga() {
        val alvo = aparelho.toUInt()
        val busca = zeros(16)
        busca[6] = 1
        busca.grava(le32(alvo), 8)
        val idBusca = novoId()
        pede(0x2D, monta(0x2D, busca, 2, avisos = 1, id = idBusca), idBusca, 0x2E, vezes = 2) { }

        passo = 4
        val corpo = zeros(0x60)
        corpo.grava(le32(link), 0)
        corpo.grava(le64(conta.usuario.toULong()), 4)
        corpo.grava(le64(alvo.toULong()), 12)
        corpo[0x16] = (corpo.u8(0x16) or 1).toByte()
        corpo.grava(le32(senha), 0x50)
        val id = novoId()
        pede(0x25, monta(0x25, corpo, 1, avisos = 2, id = id), id, null, vezes = 3) { r ->
            if (passo == 4 && r == null) falha("a nuvem não aceitou a chamada")
        }
        depois(13.0) { if (passo == 4) falha("a câmera não atendeu") }
    }

    private fun recebeuCaminhos(b: Bytes) {
        if (passo != 4 || b.size < 0x50 || b.u32(0) != link) return
        val n = b.u16(0x4E)
        if (b.size < 0x50 + 16 * n) return
        direto = Endereco(b, 0x38, b.b16(0x34))
        pontes = (0 until n).map { val o = 0x50 + 16 * it; Endereco(b, o + 12, b.u16(o + 10)) }
        controle = KCP(link or 0x80000000u, saida = ::manda)
        midia = KCP(link and 0x7FFFFFFFu, saida = ::manda)
        passo = 5
        chama()
        depois(0.03) { chama() }
        depois(0.041) { chama() }
        sempre({ 2.0 }) { chama() }
        depois(9.0) { if (passo == 5) falha("sem caminho até a câmera") }
    }

    private fun pacote(tipo: Int, dados: Bytes, para: ULong? = null): Bytes {
        val f = zeros(4) + (if (para != null) le64(para) else Bytes(0)) + dados
        val n = f.size
        f[0] = ((tipo shl 3) or (n and 7)).toByte()
        f[1] = (n shr 3).toByte()
        var x = f.u16(0)
        for (j in 0 until 12) {
            val o = 4 + 2 * j
            val v = if (o + 2 <= n) f.u16(o) else if (o < n) f.u8(o) else 0
            x = x xor (((v shl j) or (v shr (16 - j))) and 0xFFFF)
        }
        f.grava(le16(x), 2)
        return f
    }

    private fun toque(direto: Boolean): Bytes =
        by(0, 1, 0x44, 0) + le32(link) + le32(1u) + le64(conta.usuario.toULong()) + le64(aparelho) + le32(rodada) +
            le64(agoraMs()) + zeros(8) + le32(if (direto) 3u else 0u) + le32(0x44u) + le16(0) + le16(0x05FB) +
            le32(inicio.toUInt()) + le32(2u)

    private fun chama() {
        rodada++
        direto?.let { udp?.envia(pacote(0x19, toque(true)), it) }
        val q = pacote(0x1A, toque(false), aparelho)
        for (e in pontes) udp?.envia(q, e)
    }

    private fun manda(d: Bytes) {
        val ponte = ponteOk
        val reto = direto
        if (diretoOk && reto != null) udp?.envia(pacote(0x11, d), reto)
        else if (ponte != null) udp?.envia(pacote(0x12, d, aparelho), ponte)
    }

    private fun daCamera(d: Bytes, de: Endereco) {
        if (passo < 5 || d.size < 4 || ((d.u8(1) shl 3) or (d.u8(0) and 7)) != d.size) return
        val viaPonte = d.u8(0) and 0x30 != 0
        val comeco = if (viaPonte) 12 else 4
        if (d.size < comeco) return
        val p = d.parte(comeco, d.size)
        if (d.u8(0) and 0x40 != 0) {
            if (p.size < 0x44 || p.u8(0) != 0 || p.u8(1) !in 1..2 || p.u16(2) != 0x44 || p.u32(4) != link) return
            if (p.u8(1) == 1) {
                val r = by(0, 2, 0x44, 0) + le32(link) + zeros(4) + le64(conta.usuario.toULong()) + p.parte(12, 20) +
                    p.parte(28, 40) + zeros(12) + le32(if (viaPonte) 0x44u else 0u) + zeros(12)
                udp?.envia(if (viaPonte) pacote(0x1A, r, aparelho) else pacote(0x19, r), de)
            } else if (viaPonte) {
                if (ponteOk == null) ponteOk = de
            } else if (!diretoOk) {
                direto = de
                diretoOk = true
            }
            if (passo == 5 && (diretoOk || ponteOk != null)) pedeVideo()
        } else if (d.u8(0) shr 3 == 0x11 || d.u8(0) shr 3 == 0x13) {
            controle.entrada(p)
            midia.entrada(p)
            escoa()
        }
    }

    // Video

    private fun comando(sub: UInt, senha: UInt): Bytes =
        by(3, 0, 52, 0) + le32(fluxo) + le32(sub) + zeros(4) + le32(1u) + le32(0x01010101u) + le32(definicao) + zeros(4) +
            le32(senha) + zeros(16)

    private fun pedeVideo() {
        passo = 6
        sempre({ 0.015 }) {
            controle.atualiza()
            midia.atualiza()
            escoa()
            if (controle.morto || midia.morto) falha("a ligação caiu")
        }
        insiste(0.12, 45, "a câmera não liberou o vídeo") { controle.envia(comando(1u, senha)) }
    }

    private fun abre(m: Bytes): Pair<Int, Bytes>? {
        if (m.size < 4) return null
        val n = m.u16(2)
        if (n < 4 || n > m.size) return null
        val r = m.parte(0, n)
        if (r.u8(1) and 1 != 0 && n >= 8) RC5(r.parte(0, 8)).decifra(r, 8, (n - 8) / 8)
        return r.u8(0) to r.parte(4, n)
    }

    private fun escoa() {
        for (m in controle.recebidos()) {
            val (tipo, corpo) = abre(m) ?: continue
            if (tipo != 3 || corpo.size != 48 || corpo.u32(0) != fluxo) continue
            if (corpo.u32(4) == 2u && !aceito) {
                aceito = true
                passo = 7
                midia.envia(comando(6u, 0u))
                controle.envia(comando(1u, senha))
            } else if (corpo.u32(4) == 4u) {
                return falha("a câmera encerrou o vídeo")
            }
        }
        for (m in midia.recebidos()) {
            val (tipo, corpo) = abre(m) ?: continue
            if (tipo != 4) continue
            for (u in separador.alimenta(corpo)) {
                aoReceber?.invoke(u)
                if (!vivo) return
            }
        }
    }

    override fun gira(opcao: Int) {
        if (!vivo || !aceito) return
        val r = by(4, (sorteador.nextInt(16) shl 4) or 1, 32, 0) + blocoDeGiro(opcao)
        RC5(r.parte(0, 8)).cifra(r, 8, 3)
        midia.envia(r)
    }

    override fun despede() {
        esperando.clear()
        if (passo < 6) return
        controle.envia(by(3, 0, 52, 0) + le32(fluxo) + le32(4u) + zeros(40))
        controle.descarrega()
    }

    // Entrada de dados

    private fun chegou(d: Bytes, de: Endereco) {
        if (!vivo || d.isEmpty()) return
        if (d.u8(0) != 0x7F) {
            if (d.u8(0) and 0x80 != 0) daCamera(d, de)
            return
        }
        if (d.size < 24) return
        if (d.u8(1) == 0x02) return apresenta(de)
        val q = decodifica(d) ?: return
        if (q.pedeConfirmacao) udp?.envia(confirmacao(q), de)
        if (q.confirma) esperando.remove(Chave(q.tipo, q.id, true))?.invoke(q)
        else if (q.responde) esperando.remove(Chave(q.tipo, q.resposta, false))?.invoke(q)
        else if (q.tipo == 0x2C) escolheServidor(q.corpo)
        else if (q.tipo == 0x24) recebeuCaminhos(q.corpo)
    }

    companion object {
        val HOSTS = listOf("p2p1.cloudlinks.cn", "p2p2.cloudlinks.cn", "p2p3.cloud-links.net", "p2p4.cloud-links.net",
            "p2p5.cloudlinks.cn", "p2p6.cloudlinks.cn", "p2p7.cloudlinks.cn", "p2p8.cloudlinks.cn",
            "p2p9.cloudlinks.cn", "p2p10.cloudlinks.cn")
    }
}
