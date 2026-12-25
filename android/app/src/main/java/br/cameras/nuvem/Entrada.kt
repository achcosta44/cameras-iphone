// Entrada na conta Yoosee, adaptada de github.com/bukta-attila/ha-yoosee (licenca MIT, ver LICENCAS.md)
package br.cameras.nuvem

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Codigos que identificam o aplicativo Yoosee (nao sao dados do usuario). Sao baixados na montagem. */
class ChavesApp(val app: String, val video: String, val token: String) {
    constructor(j: JSONObject) : this(j.getString("app_id"), j.getString("iot_video_app_id"), j.getString("app_token"))
}

/** `senha` so existe nas cameras de 8 digitos. */
class AparelhoNuvem(val id: String, val nome: String, val senha: String?)

class SessaoNuvem(private val campos: Map<String, String>, val aparelhos: List<AparelhoNuvem>) {
    private fun inteiro(k: String): UInt = (campo(k).toIntOrNull() ?: 0).toUInt()
    fun campo(k: String): String = campos[k] ?: ""

    val contaGwell get() = ClienteGwell.Conta(inteiro("userId") or 0x80000000u,
        le32(inteiro("vcode1")) + le32(inteiro("vcode2")), le32(inteiro("sessionId")) + le32(inteiro("sessionId2")))

    val usuarioAntigo: String get() = campo("userId").let { u -> u.toIntOrNull()?.let { "0${it and 0x7FFFFFFF}" } ?: u }

    /** Cria a ligacao certa para o tipo da camera; null se faltar a senha dela. */
    fun cliente(id: String, senha: String?, hd: Boolean, fila: Fila): ClienteNuvem? {
        val n = id.toULongOrNull() ?: return null
        if (n > 1uL shl 32) return ClienteIoT(campo("accessId"), Cifra.deHex(campo("accessToken").take(128)) ?: Bytes(0), n, fila)
        return ClienteGwell(contaGwell, n, senha ?: return null, hd, fila)
    }

    fun json(): String = JSONObject().apply {
        put("campos", JSONObject(campos))
        put("aparelhos", JSONArray().also { l ->
            aparelhos.forEach { a -> l.put(JSONObject().put("id", a.id).put("nome", a.nome).put("senha", a.senha ?: "")) }
        })
    }.toString()

    companion object {
        val CAMPOS = listOf("userId", "sessionId", "sessionId2", "vcode1", "vcode2", "accessId", "accessToken", "area", "regRegion")

        fun de(texto: String): SessaoNuvem? = try {
            val j = JSONObject(texto)
            val c = j.getJSONObject("campos")
            val l = j.getJSONArray("aparelhos")
            SessaoNuvem(CAMPOS.associateWith { c.optString(it) }, (0 until l.length()).map { i ->
                l.getJSONObject(i).run { AparelhoNuvem(getString("id"), getString("nome"), getString("senha").ifEmpty { null }) }
            })
        } catch (_: JSONException) {
            null
        }
    }
}

object Entrada {
    private const val HOST = "openapi-iot.cloudlinks.cn"
    private const val VERSAO = "3016239"

    // Pedidos

    class Pedido(val cabecalho: Map<String, String>, val corpo: Bytes)

    fun identificacao(semente: String): String {
        val s = Cifra.hex(be64(semente.hashCode().toLong().toULong()) + be64((-905_839_116L).toULong()))
        return listOf(0 to 8, 8 to 12, 12 to 16, 16 to 20, 20 to 32).joinToString("-") { s.substring(it.first, it.second) }
    }

    fun acessoAnonimo(marca: String, segundos: ULong, sorteio: ULong): Pair<String, String> {
        val m = marca.toByteArray()
        var h = 0u
        for (i in m.indices) h = h * 131u + m.u8(i).toUInt()
        var v = 0xE0uL shl 56
        v = v or ((h and 0xFFFFFFu).toULong() shl 32)
        v = v or (((((segundos and 0xFFFFFFFFuL) / 60uL) shl 5) or (sorteio and 0x1FuL)) and 0xFFFFFFFFuL)
        val b = le64(v)
        for (i in 0 until 6) b[1 + i] = (b.u8(1 + i) xor b.u8(1 + (i + 1) % 6)).toByte()
        val id = b.u64(0)

        val letras = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
        val x = id xor 0x7E18FC2D035A4B69uL
        var texto = ""
        for (giro in 60 downTo 0 step 5) {
            val d = ((x shr giro) and 0x1FuL).toInt()
            if (d != 0 || texto.isNotEmpty()) texto += letras[d]
        }
        return id.toString() to Cifra.hex(Cifra.hmacMD5(m, texto.toByteArray()))
    }

    private fun assina(pares: Map<String, String>, chave: Bytes): String {
        val texto = pares.toSortedMap().entries.joinToString("\n") { "${it.key}:${it.value}" }
        return Base64.getEncoder().encodeToString(Cifra.hmacSHA1(chave, texto.toByteArray()))
    }

    private fun fecha(corpo: Bytes, pares: Map<String, String>, chave: Bytes, extras: Map<String, String>): Pedido {
        val assinados = pares + mapOf("host" to HOST, "payload" to Cifra.hex(Cifra.sha256(corpo)))
        return Pedido(pares + extras + mapOf("Content-Type" to "application/json", "Accept" to "application/json",
            "x-iotvideo-signature" to assina(assinados, chave)), corpo)
    }

    fun pedidoDeEntrada(c: ChavesApp, email: String, senha: String, unico: String, regiao: String,
                        agora: ULong, numero: Int, sorteio: ULong): Pedido {
        val (acesso, segredo) = acessoAnonimo(c.video + VERSAO, agora / 1000uL, sorteio)
        val corpo = JSONObject(mapOf(
            "email" to email, "pwd" to Cifra.hex(Cifra.md5(senha.toByteArray())), "uniqueId" to unico, "loginRegion" to regiao,
            "loginMode" to "email", "language" to "en", "terminalOS" to 3, "pkgName" to "com.yoosee", "appName" to "Yoosee",
            "appId" to c.app, "appToken" to c.token, "apiVersion" to 2, "platform" to 1, "channel" to "google",
            "region" to regiao, "regRegion" to "", "accessId" to (acesso.toLongOrNull() ?: 0L), "appVersion" to VERSAO, "funcSupport" to 1
        )).toString().toByteArray()
        return fecha(corpo, mapOf(
            "x-iotvideo-accessid" to acesso, "x-iotvideo-nonce" to "$numero",
            "x-iotvideo-timestamp" to "${(agora + 999uL) / 1000uL}", "x-iotvideo-appid" to c.video, "x-iotvideo-appver" to VERSAO
        ), segredo.toByteArray(), mapOf(
            "x-iotvideo-anonymous" to "anonymous", "x-iotvideo-area" to regiao, "x-iotvideo-uniqueid" to unico, "x-iotvideo-accesstoken" to ""
        ))
    }

    fun pedidoDaLista(c: ChavesApp, s: SessaoNuvem, unico: String, regiao: String, agora: ULong, numero: Int): Pedido? {
        val ficha = Cifra.deHex(s.campo("accessToken").take(128))
        if (ficha == null || ficha.size != 64) return null
        val dados = mutableMapOf<String, Any>(
            "region" to regiao, "lastDeviceId" to 0, "language" to "en", "terminalOS" to 3, "pkgName" to "com.yoosee",
            "appVersion" to VERSAO, "appName" to "Yoosee", "appId" to c.app, "appToken" to c.token, "apiVersion" to 2, "platform" to 1,
            "channel" to "googleplay", "accessId" to (s.campo("accessId").toLongOrNull() ?: 0L), "funcSupport" to 7
        )
        if (s.campo("regRegion").isNotEmpty()) dados["regRegion"] = s.campo("regRegion")
        return fecha(JSONObject(dados as Map<*, *>).toString().toByteArray(), mapOf(
            "x-iotvideo-accessid" to s.campo("accessId"), "x-iotvideo-nonce" to "$numero", "x-iotvideo-timestamp" to "${agora / 1000uL}"
        ), ficha.parte(48, 64), mapOf(
            "x-iotvideo-area" to s.campo("area"), "x-iotvideo-accesstoken" to s.campo("accessToken"), "x-iotvideo-appver" to VERSAO,
            "x-iotvideo-appid" to c.video, "x-iotvideo-uniqueid" to unico
        ))
    }

    // Conversa com o servidor

    private fun manda(caminho: String, p: Pedido): JSONObject {
        try {
            val c = URL("https://$HOST/openapi/$caminho").openConnection() as HttpURLConnection
            try {
                c.connectTimeout = 20000
                c.readTimeout = 20000
                c.requestMethod = "POST"
                c.doOutput = true
                p.cabecalho.forEach { (k, v) -> c.setRequestProperty(k, v) }
                c.outputStream.use { it.write(p.corpo) }
                val fonte = if (c.responseCode < 400) c.inputStream else c.errorStream
                return JSONObject(fonte?.use { String(it.readBytes()) } ?: "")
            } finally {
                c.disconnect()
            }
        } catch (_: IOException) {
            throw NuvemErro("sem resposta da Yoosee, confira a internet")
        } catch (_: JSONException) {
            throw NuvemErro("a Yoosee respondeu algo inesperado")
        }
    }

    private fun texto(v: Any?): String = if (v == null || v == JSONObject.NULL) "" else v.toString()

    /** Demora: usar fora da tela. */
    fun entra(c: ChavesApp, email: String, senha: String): SessaoNuvem {
        val regiao = "BR"
        val unico = identificacao("cameras-android-" + email.lowercase())
        val r = manda("app/user/login/account", pedidoDeEntrada(c, email, senha, unico, regiao, agoraMs(),
            sorteador.nextInt(Int.MAX_VALUE), sorteador.nextInt(32).toULong()))
        val d = r.optJSONObject("data")
        if (d == null || texto(d.opt("userId")).isEmpty()) {
            val codigo = texto(r.opt("code"))
            throw NuvemErro(if (codigo == "10902011") "E-mail ou senha da Yoosee incorretos" else "A Yoosee recusou a entrada ($codigo)",
                contaRecusada = true)
        }
        val campos = SessaoNuvem.CAMPOS.associateWith { texto(d.opt(it)) }
        val s = SessaoNuvem(campos, emptyList())
        val pedido = pedidoDaLista(c, s, unico, regiao, agoraMs(), sorteador.nextInt(Int.MAX_VALUE))
            ?: throw NuvemErro("a Yoosee não enviou a chave de acesso")
        val itens = manda("v2/user/device/list", pedido).optJSONObject("data")?.optJSONArray("deviceList")
            ?: throw NuvemErro("a Yoosee não enviou a lista de câmeras")
        return SessaoNuvem(campos, (0 until itens.length()).mapNotNull { i ->
            val item = itens.optJSONObject(i) ?: return@mapNotNull null
            val id = texto(item.opt("devId"))
            if (id.toULongOrNull() == null) return@mapNotNull null
            val nome = listOf("remarkName", "devName", "deviceName", "name").map { texto(item.opt(it)) }.firstOrNull { it.isNotEmpty() } ?: id
            val segredo = texto(item.optJSONObject("gwell")?.opt("secretKey"))
            val achada = listOf(s.usuarioAntigo, "0517401").firstNotNullOfOrNull { u ->
                Cifra.senhaDaCamera(u, segredo)?.takeIf { it.isNotEmpty() && it != "0" }
            }
            AparelhoNuvem(id, nome, achada)
        })
    }
}
