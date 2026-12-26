package br.cameras

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Outline
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Switch
import android.widget.TextView

object Cor {
    val fundo = Color.rgb(15, 17, 19)
    val cartao = Color.rgb(28, 30, 34)
    val destaque = Color.rgb(59, 130, 246)
    val apagado = Color.rgb(154, 160, 170)
    val verde = Color.rgb(52, 199, 89)
    val vermelho = Color.rgb(200, 70, 65)
}

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

fun fundoRedondo(cor: Int, raio: Int, toque: Boolean = false) = GradientDrawable().run {
    setColor(cor)
    cornerRadius = raio.toFloat()
    if (toque) RippleDrawable(ColorStateList.valueOf(Color.argb(70, 255, 255, 255)), this,
        GradientDrawable().also { it.setColor(Color.WHITE); it.cornerRadius = raio.toFloat() }) else this
}

fun View.arredonda(raio: Int) {
    outlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(v: View, o: Outline) = o.setRoundRect(0, 0, v.width, v.height, raio.toFloat())
    }
    clipToOutline = true
}

fun Context.texto(tamanho: Float, cor: Int = Color.WHITE, negrito: Boolean = false) = TextView(this).apply {
    textSize = tamanho
    setTextColor(cor)
    if (negrito) typeface = Typeface.DEFAULT_BOLD
}

fun Context.botaoIcone(icone: Int, rotulo: String, acao: () -> Unit) = ImageButton(this).apply {
    setImageResource(icone)
    contentDescription = rotulo
    scaleType = ImageView.ScaleType.FIT_CENTER
    setOnClickListener { acao() }
}

private fun View.mede(l: Int, a: Int) = measure(
    View.MeasureSpec.makeMeasureSpec(maxOf(0, l), View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(maxOf(0, a), View.MeasureSpec.EXACTLY))

private fun View.poe(x: Int, y: Int, l: Int, a: Int) {
    mede(l, a)
    layout(x, y, x + l, y + a)
}

/** Uma camera na tela: barra com nome e qualidade, imagem e avisos. */
class Cartao(c: Context, val fluxo: Fluxo, aoTocar: () -> Unit, aoTrocarHD: (Boolean) -> Unit, aoResolver: () -> Unit) : ViewGroup(c) {
    var principal = false
    /** Na tela deitada, so aparece a imagem. */
    var comBarra = true

    private val bola = View(c)
    private val nome = c.texto(16f, negrito = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END; text = fluxo.nome }
    private val sd = c.texto(12f).apply { text = "SD" }
    private val hd = c.texto(12f).apply { text = "HD" }
    private val chave = Switch(c).apply {
        contentDescription = "Alta definição"
        thumbTintList = ColorStateList.valueOf(Color.WHITE)
        trackTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(Cor.destaque, Color.GRAY))
    }
    private val barra = LinearLayout(c).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(c.dp(10), 0, c.dp(6), 0)
        addView(bola, LinearLayout.LayoutParams(c.dp(9), c.dp(9)).apply { marginEnd = c.dp(7) })
        addView(nome, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        addView(sd)
        addView(chave)
        addView(hd)
    }
    private val imagem = TextureView(c).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
    private val toque = View(c).apply { setOnClickListener { aoTocar() } }
    private val troca = ImageView(c).apply {
        setImageResource(R.drawable.troca)
        background = fundoRedondo(Color.argb(150, 0, 0, 0), c.dp(7))
        setPadding(c.dp(5), c.dp(5), c.dp(5), c.dp(5))
    }
    private val roda = ProgressBar(c).apply { indeterminateTintList = ColorStateList.valueOf(Color.WHITE) }
    private val recado = c.texto(12f).apply {
        gravity = Gravity.CENTER
        setPadding(c.dp(8), c.dp(6), c.dp(8), c.dp(6))
        background = fundoRedondo(Color.argb(170, 0, 0, 0), c.dp(8))
    }
    private val avisos = LinearLayout(c).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        addView(roda, LinearLayout.LayoutParams(c.dp(30), c.dp(30)).apply { bottomMargin = c.dp(6) })
        addView(recado, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }
    private val clarao = View(c).apply { setBackgroundColor(Color.WHITE); alpha = 0f }

    init {
        for (v in listOf(barra, imagem, toque, troca, avisos, clarao)) addView(v)
        setBackgroundColor(Cor.cartao)
        chave.setOnCheckedChangeListener { _, ligado -> if (ligado != fluxo.hd) aoTrocarHD(ligado) }
        recado.setOnClickListener { if (fluxo.estado is Estado.SemSenha || fluxo.estado is Estado.Recusada) aoResolver() else aoTocar() }
        imagem.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(s: SurfaceTexture, l: Int, a: Int) { fluxo.superficie = Surface(s) }
            override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, l: Int, a: Int) {}
            override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
            override fun onSurfaceTextureDestroyed(s: SurfaceTexture): Boolean {
                fluxo.superficie = null
                return true
            }
        }
    }

    fun atualiza() {
        val e = fluxo.estado
        bola.background = fundoRedondo(if (e == Estado.AoVivo) Cor.verde else Cor.vermelho, context.dp(5))
        nome.textSize = if (principal) 16f else 13f
        sd.visibility = if (principal) View.VISIBLE else View.GONE
        sd.setTextColor(if (fluxo.hd) Cor.apagado else Color.WHITE)
        hd.setTextColor(if (fluxo.hd) Color.WHITE else Cor.apagado)
        chave.isChecked = fluxo.hd
        chave.scaleX = if (principal) 1f else 0.8f
        chave.scaleY = chave.scaleX
        troca.visibility = if (principal) View.GONE else View.VISIBLE
        toque.contentDescription = if (principal) fluxo.nome else "Destacar ${fluxo.nome}"
        val frase = when (e) {
            is Estado.Esperando -> "Reconectando: ${e.motivo}"
            is Estado.SemSenha -> "Toque para digitar a senha da câmera"
            is Estado.Recusada -> "${e.motivo}. Toque para entrar de novo"
            else -> ""
        }
        roda.visibility = if (e == Estado.Ligando || e is Estado.Esperando) View.VISIBLE else View.GONE
        recado.text = frase
        recado.visibility = if (frase.isEmpty()) View.GONE else View.VISIBLE
        requestLayout()
    }

    fun foto() = if (fluxo.estado == Estado.AoVivo && imagem.isAvailable) imagem.getBitmap(fluxo.largura, fluxo.altura) else null

    fun pisca() {
        clarao.alpha = 0.85f
        clarao.animate().alpha(0f).setDuration(400).start()
    }

    override fun onMeasure(l: Int, a: Int) = setMeasuredDimension(MeasureSpec.getSize(l), MeasureSpec.getSize(a))

    override fun onLayout(mudou: Boolean, x0: Int, y0: Int, x1: Int, y1: Int) {
        val l = x1 - x0
        val a = y1 - y0
        val topo = if (comBarra) context.dp(BARRA) else 0
        barra.poe(0, 0, l, topo)
        val alto = a - topo
        // mantem a proporcao da camera
        val w = minOf(l, alto * fluxo.largura / maxOf(1, fluxo.altura))
        val h = minOf(alto, l * fluxo.altura / maxOf(1, fluxo.largura))
        imagem.poe((l - w) / 2, topo + (alto - h) / 2, w, h)
        toque.poe(0, topo, l, alto)
        avisos.poe(0, topo, l, alto)
        clarao.poe(0, topo, l, alto)
        val t = context.dp(28)
        troca.poe(l - t - context.dp(6), a - t - context.dp(6), t, t)
    }

    companion object { const val BARRA = 42 }
}

/** Um toque faz uma vez; segurando, repete ate soltar. */
@SuppressLint("ClickableViewAccessibility") // o clique comum continua valendo para o leitor de tela
private fun View.repeteSegurando(acao: () -> Unit) {
    val repete = object : Runnable {
        override fun run() {
            acao()
            postDelayed(this, 250)
        }
    }
    setOnTouchListener { v, e ->
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                v.isPressed = true
                acao()
                postDelayed(repete, 450)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                v.isPressed = false
                removeCallbacks(repete)
            }
        }
        true
    }
}

/** Controle redondo: setas em volta e foto no centro. */
class Controle(c: Context, gira: (Int) -> Unit, foto: () -> Unit) : ViewGroup(c) {
    val titulo = c.texto(12f, Cor.apagado).apply { gravity = Gravity.CENTER; maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
    val recado = c.texto(12f).apply { gravity = Gravity.CENTER; maxLines = 2; accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
    private val disco = View(c).apply {
        background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Color.rgb(54, 57, 63), Color.rgb(27, 29, 33))).apply {
            shape = GradientDrawable.OVAL
            setStroke(c.dp(1), Color.argb(30, 255, 255, 255))
        }
    }
    // na ordem dos comandos da camera: esquerda, direita, cima, baixo
    private val setas = listOf("Mover para a esquerda" to 270f, "Mover para a direita" to 90f, "Mover para cima" to 0f, "Mover para baixo" to 180f)
        .mapIndexed { i, (rotulo, giro) ->
            c.botaoIcone(R.drawable.seta, rotulo) { gira(i) }.apply {
                rotation = giro
                background = fundoRedondo(0, 999, true)
                repeteSegurando { gira(i) }
            }
        }
    private val camera = c.botaoIcone(R.drawable.foto, "Tirar foto", foto).apply {
        background = RippleDrawable(ColorStateList.valueOf(Color.argb(90, 255, 255, 255)), GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.rgb(66, 70, 77))
            setStroke(c.dp(2), Color.argb(64, 255, 255, 255))
        }, null)
    }

    init { for (v in listOf(titulo, disco) + setas + listOf(camera, recado)) addView(v) }

    override fun onMeasure(l: Int, a: Int) = setMeasuredDimension(MeasureSpec.getSize(l), MeasureSpec.getSize(a))

    override fun onLayout(mudou: Boolean, x0: Int, y0: Int, x1: Int, y1: Int) {
        val l = x1 - x0
        val alto = context.dp(22)
        val d = minOf(l, y1 - y0 - 2 * alto - context.dp(14))
        titulo.poe(0, 0, l, alto)
        val cx = l / 2
        val cy = alto + context.dp(4) + d / 2
        disco.poe(cx - d / 2, cy - d / 2, d, d)
        val t = d * 32 / 100
        val r = d * 34 / 100
        listOf(-r to 0, r to 0, 0 to -r, 0 to r).forEachIndexed { i, (dx, dy) ->
            val m = t * 28 / 100
            setas[i].setPadding(m, m, m, m)
            setas[i].poe(cx + dx - t / 2, cy + dy - t / 2, t, t)
        }
        val f = d * 38 / 100
        camera.setPadding(f * 3 / 10, f * 3 / 10, f * 3 / 10, f * 3 / 10)
        camera.poe(cx - f / 2, cy - f / 2, f, f)
        recado.poe(0, cy + d / 2 + context.dp(8), l, y1 - y0 - (cy + d / 2 + context.dp(8)))
    }
}

/** Distribui cabecalho, cameras e controle, de pe ou deitado. */
class Palco(c: Context, private val cabecalho: View, private val cartoes: List<Cartao>, private val controle: Controle) : ViewGroup(c) {
    init {
        addView(cabecalho)
        cartoes.forEach { addView(it) }
        addView(controle)
    }

    override fun onMeasure(l: Int, a: Int) = setMeasuredDimension(MeasureSpec.getSize(l), MeasureSpec.getSize(a))

    override fun onLayout(mudou: Boolean, x0: Int, y0: Int, x1: Int, y1: Int) {
        val l = x1 - x0
        val a = y1 - y0
        val deitado = l > a
        val m = context.dp(14)
        val barra = context.dp(Cartao.BARRA)
        val grande = cartoes.first { it.principal }
        for (k in cartoes) {
            k.comBarra = !deitado
            k.arredonda(if (deitado) 0 else context.dp(12))
        }
        cabecalho.visibility = if (deitado) View.INVISIBLE else View.VISIBLE
        controle.visibility = cabecalho.visibility
        if (deitado) {
            grande.poe(0, 0, l, a)
            // a outra camera continua ligada, fora da vista
            cartoes.filter { it !== grande }.forEach { it.poe(l, 0, l / 2, a / 2) }
            return
        }
        cabecalho.poe(m, context.dp(4), l - 2 * m, context.dp(46))
        var y = context.dp(58)
        val w = l - 2 * m
        grande.poe(m, y, w, barra + w * 9 / 16)
        y += barra + w * 9 / 16 + m
        val meio = (l - 3 * m) / 2
        val outro = cartoes.firstOrNull { it !== grande }
        outro?.poe(m, y, meio, barra + meio * 9 / 16)
        controle.poe(if (outro == null) (l - meio) / 2 else 2 * m + meio, y, meio, minOf(meio + context.dp(70), maxOf(context.dp(120), a - y)))
    }
}

/** Entrada na conta Yoosee. */
fun telaDeEntrada(c: Context, email: String, entra: (String, String, (String) -> Unit) -> Unit): View {
    fun campo(dica: String, tipo: Int) = android.widget.EditText(c).apply {
        hint = dica
        inputType = tipo
        setTextColor(Color.WHITE)
        setHintTextColor(Cor.apagado)
        background = fundoRedondo(Cor.cartao, c.dp(10))
        setPadding(c.dp(14), c.dp(14), c.dp(14), c.dp(14))
        maxLines = 1
    }
    val texto = android.text.InputType.TYPE_CLASS_TEXT
    val login = campo("E-mail da Yoosee", texto or android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS).apply { setText(email) }
    val senha = campo("Senha da Yoosee", texto or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD)
    val erro = c.texto(14f, Color.rgb(245, 158, 158))
    val botao = android.widget.Button(c).apply {
        text = "Entrar"
        isAllCaps = false
        textSize = 16f
        setTextColor(Color.WHITE)
        background = fundoRedondo(Cor.destaque, c.dp(10), true)
        setOnClickListener {
            if (login.text.isBlank() || senha.text.isEmpty()) {
                erro.text = "Preencha o e-mail e a senha."
                return@setOnClickListener
            }
            isEnabled = false
            text = "Entrando…"
            erro.text = ""
            entra(login.text.toString().trim(), senha.text.toString()) { motivo ->
                isEnabled = true
                text = "Entrar"
                erro.text = motivo
            }
        }
    }
    val pilha = LinearLayout(c).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(c.dp(24), c.dp(64), c.dp(24), c.dp(24))
        fun poe(v: View) = addView(v, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { bottomMargin = c.dp(14) })
        poe(c.texto(26f, negrito = true).apply { text = "Câmeras" })
        poe(c.texto(14f, Cor.apagado).apply {
            text = "Entre com o mesmo e-mail e senha do app Yoosee. Eles ficam guardados só neste celular e são enviados apenas à Yoosee."
        })
        poe(login)
        poe(senha)
        poe(botao)
        poe(erro)
    }
    return android.widget.ScrollView(c).apply { addView(pilha, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT) }
}
