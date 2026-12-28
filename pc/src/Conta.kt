package br.cameras.pc

import br.cameras.nuvem.ChavesApp
import br.cameras.nuvem.Entrada
import br.cameras.nuvem.NuvemErro
import br.cameras.nuvem.SessaoNuvem
import br.cameras.nuvem.aleatorio
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONException
import org.json.JSONObject

/** Guarda textos cifrados. A chave fica protegida pelo Windows e so abre neste usuario deste computador. */
class Cofre(pasta: File) {
    private val arquivo = File(pasta, "cofre.json")
    private val arquivoChave = File(pasta, "chave.txt")
    private var aberta: SecretKeySpec? = null
    private val dados = try { JSONObject(arquivo.readText()) } catch (_: IOException) { JSONObject() } catch (_: JSONException) { JSONObject() }

    /** O PowerShell usa a protecao do proprio Windows (DPAPI). O segredo vai pela entrada, nao pela linha de comando. */
    private fun windows(comando: String, entrada: String): String {
        val p = ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-Command", "\$input | ForEach-Object { $comando }")
            .redirectErrorStream(true).start()
        p.outputStream.use { it.write((entrada + "\r\n").toByteArray()) }
        val r = p.inputStream.use { String(it.readBytes()) }.trim()
        if (!p.waitFor(20, TimeUnit.SECONDS) || p.exitValue() != 0 || r.isEmpty() || r.any { it.isWhitespace() }) throw IOException("cofre do Windows")
        return r
    }

    private fun chave(cria: Boolean): SecretKeySpec? {
        aberta?.let { return it }
        var b: ByteArray? = null
        if (arquivoChave.exists()) {
            b = try {
                Base64.getDecoder().decode(windows(
                    "(New-Object Management.Automation.PSCredential 'x',(ConvertTo-SecureString \$_)).GetNetworkCredential().Password", arquivoChave.readText().trim()))
            } catch (_: Exception) {
                null
            }
        }
        if (b == null) {
            if (!cria) return null
            b = aleatorio(16)
            arquivoChave.writeText(windows("ConvertTo-SecureString \$_ -AsPlainText -Force | ConvertFrom-SecureString", Base64.getEncoder().encodeToString(b)))
        }
        return SecretKeySpec(b, "AES").also { aberta = it }
    }

    @Synchronized
    fun guarda(nome: String, valor: String) {
        if (valor.isEmpty()) {
            dados.remove(nome)
        } else {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            val iv = aleatorio(12)
            c.init(Cipher.ENCRYPT_MODE, chave(true), GCMParameterSpec(128, iv))
            dados.put(nome, Base64.getEncoder().encodeToString(iv + c.doFinal(valor.toByteArray())))
        }
        arquivo.writeText(dados.toString())
    }

    @Synchronized
    fun le(nome: String): String {
        val texto = dados.optString(nome)
        if (texto.isEmpty()) return ""
        return try {
            val d = Base64.getDecoder().decode(texto)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, chave(false) ?: return "", GCMParameterSpec(128, d, 0, 12))
            String(c.doFinal(d, 12, d.size - 12))
        } catch (_: Exception) {
            "" // outro usuario ou outro computador: e so entrar de novo
        }
    }
}

/** Conta Yoosee. As funcoes que falam com a internet demoram. */
class Conta(pasta: File) {
    private val cofre = Cofre(pasta)

    val email get() = cofre.le("email")
    val salva: SessaoNuvem? get() = SessaoNuvem.de(cofre.le("sessao"))

    private fun chaves() = ChavesApp(JSONObject(String(recurso("app_keys.json"))))

    fun entra(email: String, senha: String): SessaoNuvem {
        val s = Entrada.entra(chaves(), email, senha)
        try {
            cofre.guarda("email", email)
            cofre.guarda("senha", senha)
            cofre.guarda("sessao", s.json())
        } catch (e: IOException) {
            e.printStackTrace()
            throw NuvemErro("Entrou, mas não consegui guardar a conta neste computador")
        }
        return s
    }

    /** Sessao guardada. Se ela venceu, entra de novo uma vez so, mesmo que as duas cameras pecam juntas. */
    @Synchronized
    fun sessao(vencida: String?): SessaoNuvem {
        val s = salva
        if (s != null && s.json() != vencida) return s
        val senha = cofre.le("senha")
        if (email.isEmpty() || senha.isEmpty()) throw NuvemErro("Entre na conta Yoosee", contaRecusada = true)
        val nova = Entrada.entra(chaves(), email, senha)
        // se a pessoa saiu da conta no meio do caminho, nao guarda de volta
        if (email.isNotEmpty()) cofre.guarda("sessao", nova.json())
        return nova
    }

    fun senhaDaCamera(id: String): String? = cofre.le("camera-$id").ifEmpty { null }
    fun guardaSenha(id: String, senha: String) = cofre.guarda("camera-$id", senha)

    fun sai() {
        salva?.aparelhos?.forEach { guardaSenha(it.id, "") }
        for (n in listOf("email", "senha", "sessao")) cofre.guarda(n, "")
    }
}
