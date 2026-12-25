package br.cameras

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.media.AudioManager
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import br.cameras.nuvem.NuvemErro
import br.cameras.nuvem.SessaoNuvem
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private lateinit var conta: Conta
    private lateinit var gostos: SharedPreferences
    private val tela = Handler(Looper.getMainLooper())
    private var cartoes: List<Cartao> = emptyList()
    private var controle: Controle? = null
    private var palco: Palco? = null
    private var botaoSom: ImageButton? = null
    private var ativa = false
    private var girando = false
    private var comSom = true

    override fun onCreate(salvo: Bundle?) {
        super.onCreate(salvo)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.decorView.setBackgroundColor(Cor.fundo)
        volumeControlStream = AudioManager.STREAM_MUSIC
        conta = Conta(this)
        gostos = getSharedPreferences("gostos", MODE_PRIVATE)
        comSom = gostos.getBoolean("som", true)
        Simulacao.prepara(this)
        abre(Simulacao.sessao ?: conta.salva)
        ajustaBarras(resources.configuration)
    }

    override fun onStart() {
        super.onStart()
        ativa = true
        liga()
    }

    override fun onStop() {
        ativa = false
        cartoes.forEach { it.fluxo.desliga() }
        super.onStop()
    }

    override fun onDestroy() {
        cartoes.forEach { it.fluxo.encerra() }
        super.onDestroy()
    }

    override fun onConfigurationChanged(c: Configuration) {
        super.onConfigurationChanged(c)
        ajustaBarras(c)
    }

    /** Deitado, a imagem ocupa a tela toda. */
    @Suppress("DEPRECATION")
    private fun ajustaBarras(c: Configuration) {
        window.decorView.systemUiVisibility = if (c.orientation != Configuration.ORIENTATION_LANDSCAPE || cartoes.isEmpty()) 0 else
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_FULLSCREEN
    }

    // Telas

    private fun limpa() {
        cartoes.forEach { it.fluxo.encerra() }
        cartoes = emptyList()
        controle = null
        palco = null
    }

    private fun abre(s: SessaoNuvem?) {
        limpa()
        if (s == null) return pedeConta()
        // a camera de 8 digitos (Portao) vem primeiro
        val aparelhos = s.aparelhos.sortedBy { it.id.length }.take(2)
        if (aparelhos.isEmpty()) return pedeConta("Nenhuma câmera nesta conta. Aceite o compartilhamento no app Yoosee e entre de novo.")

        val principal = gostos.getString("principal", null)
        cartoes = aparelhos.map { a ->
            val f = Fluxo(a.id, a.nome, conta)
            val k = Cartao(this, f, { destaca(f) }, { ligado -> f.liga(ligado) }, { resolve(f) })
            f.aoMudar = { k.atualiza() }
            k
        }
        (cartoes.firstOrNull { it.fluxo.id == principal } ?: cartoes[0]).principal = true
        val c = Controle(this, ::gira, ::tiraFoto)
        val p = Palco(this, cabecalho(), cartoes, c)
        controle = c
        palco = p
        setContentView(p)
        mostraNome()
        cartoes.forEach { it.atualiza() }
        if (ativa) liga()
    }

    /** Volta da tela de entrada para as cameras. */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val s = Simulacao.sessao ?: conta.salva
        if (palco == null && s != null && s.aparelhos.isNotEmpty()) abre(s) else finish()
    }

    private fun pedeConta(aviso: String? = null) {
        limpa()
        setContentView(telaDeEntrada(this, conta.email) { email, senha, errou ->
            thread {
                val r = try { conta.entra(email, senha) } catch (e: NuvemErro) { e }
                tela.post {
                    if (!isDestroyed) {
                        if (r is SessaoNuvem) abre(r) else errou((r as NuvemErro).texto)
                    }
                }
            }
        })
        if (aviso != null) AlertDialog.Builder(this).setMessage(aviso).setPositiveButton("Entendi", null).show()
    }

    private fun cabecalho() = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        addView(texto(20f, negrito = true).apply { text = "Câmeras" }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val medida = { LinearLayout.LayoutParams(dp(48), dp(42)).apply { marginStart = dp(10) } }
        val som = botaoIcone(R.drawable.som, "Som") {
            comSom = !comSom
            gostos.edit().putBoolean("som", comSom).apply()
            ajustaSom()
        }
        botaoSom = som
        val engrenagem = botaoIcone(R.drawable.ajustes, "Ajustes", ::ajustes).apply { background = fundoRedondo(Cor.cartao, dp(10), true) }
        for (b in listOf(som, engrenagem)) {
            b.setPadding(dp(10), dp(10), dp(10), dp(10))
            addView(b, medida())
        }
    }

    // Botoes

    private val grande get() = cartoes.first { it.principal }

    private fun liga() {
        cartoes.forEach { it.fluxo.liga(it.principal) }
        ajustaSom()
    }

    private fun ajustaSom() {
        botaoSom?.apply {
            setImageResource(if (comSom) R.drawable.som else R.drawable.mudo)
            contentDescription = if (comSom) "Desligar som" else "Ligar som"
            background = fundoRedondo(if (comSom) Cor.destaque else Cor.cartao, dp(10), true)
        }
        cartoes.forEach { it.fluxo.som(comSom && it.principal) }
    }

    private fun mostraNome() { controle?.titulo?.text = "Controlando: ${grande.fluxo.nome}" }

    private fun destaca(f: Fluxo) {
        if (grande.fluxo === f) return
        cartoes.forEach { it.principal = it.fluxo === f }
        gostos.edit().putString("principal", f.id).apply()
        mostraNome()
        ajustaSom()
        cartoes.forEach { if (it.fluxo.hd != it.principal) it.fluxo.liga(it.principal) }
        cartoes.forEach { it.atualiza() }
        palco?.requestLayout()
    }

    private fun gira(opcao: Int) {
        if (girando) return
        if (grande.fluxo.estado != Estado.AoVivo) return diz("Espere a imagem aparecer")
        girando = true
        controle?.setas?.forEach { it.alpha = 0.45f }
        grande.fluxo.gira(opcao)
        tela.postDelayed({
            girando = false
            controle?.setas?.forEach { it.alpha = 1f }
        }, 1300)
    }

    private val apagaRecado = Runnable { controle?.recado?.text = "" }

    private fun diz(t: String) {
        controle?.recado?.text = t
        tela.removeCallbacks(apagaRecado)
        tela.postDelayed(apagaRecado, 3000)
    }

    private fun tiraFoto() {
        if (Build.VERSION.SDK_INT < 29 && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            return requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 1)
        }
        val k = grande
        val b = k.foto() ?: return diz("Ainda sem imagem para fotografar")
        k.pisca()
        thread {
            val ok = try { guarda(b); true } catch (e: Exception) { e.printStackTrace(); false }
            tela.post { diz(if (ok) "Foto salva na galeria ✓" else "Não consegui salvar a foto") }
        }
    }

    override fun onRequestPermissionsResult(codigo: Int, quais: Array<String>, r: IntArray) {
        if (r.firstOrNull() == PackageManager.PERMISSION_GRANTED) tiraFoto() else diz("Permita o acesso às fotos para salvar")
    }

    @Suppress("DEPRECATION")
    private fun guarda(b: Bitmap) {
        val nome = "camera_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date()) + ".jpg"
        if (Build.VERSION.SDK_INT < 29) {
            val pasta = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "Cameras").apply { mkdirs() }
            val f = File(pasta, nome)
            f.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 95, it) }
            MediaScannerConnection.scanFile(this, arrayOf(f.path), arrayOf("image/jpeg"), null)
            return
        }
        val onde = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val v = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, nome)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Cameras")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(onde, v) ?: throw IOException("galeria indisponível")
        (contentResolver.openOutputStream(uri) ?: throw IOException("galeria indisponível")).use { b.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        contentResolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
    }

    // Ajustes

    private fun ajustes() {
        val senhas = cartoes.map { it.fluxo }.filter { it.id.length < 10 }
        val nomes = senhas.map { "Senha da câmera ${it.nome}" } + "Atualizar a lista de câmeras" + "Sair da conta"
        AlertDialog.Builder(this).setTitle("Ajustes").setItems(nomes.toTypedArray()) { _, i ->
            when {
                i < senhas.size -> pedeSenha(senhas[i])
                i == senhas.size -> pedeConta()
                else -> confirmaSaida()
            }
        }.setNegativeButton("Fechar", null).show()
    }

    private fun confirmaSaida() {
        AlertDialog.Builder(this).setMessage("Sair da conta Yoosee neste celular?")
            .setPositiveButton("Sair") { _, _ -> conta.sai(); abre(null) }.setNegativeButton("Cancelar", null).show()
    }

    /** Toque no aviso que cobre a imagem. */
    private fun resolve(f: Fluxo) = if (f.estado is Estado.SemSenha) pedeSenha(f) else pedeConta()

    private fun pedeSenha(f: Fluxo) {
        val campo = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = "Senha da câmera"
        }
        AlertDialog.Builder(this).setTitle(f.nome).setMessage("É a senha desta câmera no app Yoosee. Ela fica guardada só neste celular.")
            .setView(campo).setPositiveButton("Salvar") { _, _ ->
                conta.guardaSenha(f.id, campo.text.toString())
                f.liga(f.hd)
            }.setNegativeButton("Cancelar", null).show()
    }
}
