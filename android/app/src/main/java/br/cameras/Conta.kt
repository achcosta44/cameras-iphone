package br.cameras

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import br.cameras.nuvem.ChavesApp
import br.cameras.nuvem.Entrada
import br.cameras.nuvem.NuvemErro
import br.cameras.nuvem.SessaoNuvem
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

/** Guarda textos com a chave que fica no cofre do Android e nunca sai do aparelho. */
class Cofre(c: Context) {
    private val p: SharedPreferences = c.getSharedPreferences("cofre", Context.MODE_PRIVATE)

    private fun chave(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey("cameras", null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder("cameras", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }

    @Synchronized
    fun guarda(nome: String, valor: String) {
        if (valor.isEmpty()) {
            p.edit().remove(nome).apply()
            return
        }
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, chave()) }
        p.edit().putString(nome, Base64.encodeToString(c.iv + c.doFinal(valor.toByteArray()), Base64.NO_WRAP)).apply()
    }

    @Synchronized
    fun le(nome: String): String {
        val d = Base64.decode(p.getString(nome, null) ?: return "", Base64.NO_WRAP)
        return try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, chave(), GCMParameterSpec(128, d, 0, 12))
            String(c.doFinal(d, 12, d.size - 12))
        } catch (_: Exception) {
            "" // a chave do aparelho mudou: e so entrar de novo
        }
    }
}

/** Conta Yoosee. As funcoes que falam com a internet demoram: usar fora da tela. */
class Conta(private val c: Context) {
    private val cofre = Cofre(c)

    val email get() = cofre.le("email")
    val salva: SessaoNuvem? get() = SessaoNuvem.de(cofre.le("sessao"))

    private fun chaves() = ChavesApp(JSONObject(c.assets.open("app_keys.json").use { String(it.readBytes()) }))

    fun entra(email: String, senha: String): SessaoNuvem {
        val s = Entrada.entra(chaves(), email, senha)
        cofre.guarda("email", email)
        cofre.guarda("senha", senha)
        cofre.guarda("sessao", s.json())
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
