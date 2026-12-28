package br.cameras.pc

import br.cameras.nuvem.Cifra
import br.cameras.nuvem.NuvemErro
import br.cameras.nuvem.SessaoNuvem
import br.cameras.nuvem.aleatorio
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.io.IOException
import java.io.PrintStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.system.exitProcess
import org.json.JSONArray
import org.json.JSONObject

private object Aqui
fun recurso(nome: String): ByteArray = Aqui::class.java.getResourceAsStream("/$nome")!!.use { it.readBytes() }

/** Leva os dados ate a janela aberta. Cada pedaco: tamanho (4), tipo (1), camera (1), dados. */
private class Janela {
    private val fila = LinkedBlockingQueue<ByteArray>()
    private val guardados = AtomicInteger()
    @Volatile var aberta = true

    fun manda(tipo: Int, camera: Int, dados: ByteArray) {
        if (!aberta) return
        // janela travada: fecha, e ela liga de novo sozinha
        if (guardados.addAndGet(dados.size) > 12_000_000) { aberta = false; return }
        fila.offer(ByteBuffer.allocate(dados.size + 6).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(dados.size).put(tipo.toByte()).put(camera.toByte()).put(dados).array())
    }

    fun manda(j: JSONObject) = manda(0, 0, j.toString().toByteArray())

    /** So volta quando a janela fechar. */
    fun serve(x: HttpExchange) {
        try {
            x.responseHeaders["Content-Type"] = "application/octet-stream"
            x.sendResponseHeaders(200, 0)
            val saida = x.responseBody
            while (aberta || fila.isNotEmpty()) {
                val d = fila.poll(1, TimeUnit.SECONDS)
                if (d == null) {
                    saida.write(ByteArray(6).also { it[4] = 9 }) // so para saber se a janela ainda existe
                } else {
                    guardados.addAndGet(6 - d.size)
                    saida.write(d)
                }
                if (fila.isEmpty()) saida.flush()
            }
        } catch (_: IOException) {
        } finally {
            aberta = false
            try { x.close() } catch (_: Exception) { }
        }
    }
}

private class Servidor(private val dados: File, private val simulada: Simulacao?) {
    val chave = Cifra.hex(aleatorio(16))
    private val conta = Conta(dados)
    private var fluxos: List<Fluxo> = emptyList()
    private var janela: Janela? = null
    @Volatile private var semJanelaDesde = System.nanoTime()
    @Volatile private var jaAbriu = false
    private lateinit var http: HttpServer
    val porta get() = http.address.port
    val endereco get() = "http://127.0.0.1:$porta/#$chave"

    private val fotos = if (simulada != null) File(dados, "fotos") else File(System.getProperty("user.home"), "Pictures/Cameras")

    fun comeca(preferida: Int) {
        val aqui = InetAddress.getByName("127.0.0.1")
        http = try {
            HttpServer.create(InetSocketAddress(aqui, preferida), 0)
        } catch (_: IOException) {
            HttpServer.create(InetSocketAddress(aqui, 0), 0)
        }
        http.executor = Executors.newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }
        http.createContext("/") { x -> atende(x) }
        abre(simulada?.sessao ?: conta.salva)
        http.start()
    }

    /** Fica aqui ate a janela ser fechada. */
    fun espera() {
        while (true) {
            Thread.sleep(500)
            val parada = (System.nanoTime() - semJanelaDesde) / 1e9
            if (janelaAberta() == null && parada > (if (jaAbriu) 8 else 120)) break
        }
        synchronized(this) { fluxos.forEach { it.encerra() } }
        Thread.sleep(500) // tempo de se despedir das cameras
    }

    @Synchronized private fun janelaAberta() = janela?.takeIf { it.aberta }

    // Cameras

    @Synchronized
    private fun abre(s: SessaoNuvem?) {
        fluxos.forEach { it.encerra() }
        // a camera de 8 digitos (Portao) vem primeiro
        fluxos = (s?.aparelhos ?: emptyList()).sortedBy { it.id.length }.take(2).mapIndexed { i, a ->
            Fluxo(i, a.id, a.nome, conta, simulada, { t, c, d -> janelaAberta()?.manda(t, c, d) }, { mostra() },
                { t -> janelaAberta()?.manda(JSONObject().put("tipo", "recado").put("texto", t)) })
        }
        dentro = s != null
        mostra()
    }

    private var dentro = false

    @Synchronized
    private fun mostra() {
        val j = janelaAberta() ?: return
        j.manda(JSONObject().put("tipo", "estado").put("dentro", dentro).put("cameras", JSONArray(fluxos.map { it.json() })))
    }

    @Synchronized private fun camera(j: JSONObject): Fluxo = fluxos.first { it.id == j.getString("id") }

    // Pedidos da janela

    private fun responde(x: HttpExchange, codigo: Int, tipo: String, corpo: ByteArray) {
        x.responseHeaders["Content-Type"] = tipo
        x.responseHeaders["Cache-Control"] = "no-store"
        x.responseHeaders["X-Content-Type-Options"] = "nosniff"
        x.sendResponseHeaders(codigo, if (corpo.isEmpty()) -1 else corpo.size.toLong())
        if (corpo.isNotEmpty()) x.responseBody.write(corpo)
    }

    private fun atende(x: HttpExchange) {
        val caminho = x.requestURI.path
        try {
            // so vale para a janela deste computador: outros sites nao conhecem a chave
            if (x.requestHeaders.getFirst("Host") != "127.0.0.1:$porta") return responde(x, 403, "text/plain", ByteArray(0))
            when (caminho) {
                "/" -> return responde(x, 200, "text/html; charset=utf-8", recurso("web/index.html"))
                "/amr.wasm" -> return responde(x, 200, "application/wasm", recurso("web/amr.wasm"))
                "/icone.png" -> return responde(x, 200, "image/png", recurso("web/icone.png"))
            }
            if (x.requestHeaders.getFirst("X-Chave") != chave) return responde(x, 403, "text/plain", ByteArray(0))
            if (caminho == "/api/fluxo") {
                val j = Janela()
                synchronized(this) {
                    janela?.let { it.manda(JSONObject().put("tipo", "outra")); it.aberta = false }
                    janela = j
                    jaAbriu = true
                    mostra()
                }
                j.serve(x)
                semJanelaDesde = System.nanoTime()
                return
            }
            val corpo = x.requestBody.readBytes()
            val r = try {
                if (caminho == "/api/foto") foto(x.requestURI.query ?: "", corpo)
                else acao(caminho.removePrefix("/api/"), JSONObject(if (corpo.isEmpty()) "{}" else String(corpo)))
            } catch (e: NuvemErro) {
                return responde(x, 400, "application/json", JSONObject().put("erro", e.texto).toString().toByteArray())
            }
            responde(x, 200, "application/json", (r ?: JSONObject()).toString().toByteArray())
        } catch (_: IOException) { // a janela fechou no meio
        } catch (e: Exception) {
            e.printStackTrace()
            try { responde(x, 500, "application/json", "{\"erro\":\"Não funcionou, tente de novo\"}".toByteArray()) } catch (_: IOException) { }
        } finally {
            x.close()
        }
    }

    private fun acao(nome: String, j: JSONObject): JSONObject? {
        when (nome) {
            "ola" -> return JSONObject().put("ola", true)
            "liga" -> camera(j).liga(j.getBoolean("hd"))
            "religa" -> camera(j).religa()
            "gira" -> camera(j).gira(j.getInt("dir").also { require(it in 0..3) })
            "email" -> return JSONObject().put("email", if (simulada == null) conta.email else "")
            "entra" -> abre(simulada?.sessao ?: conta.entra(j.getString("email").trim(), j.getString("senha")))
            "sai" -> {
                conta.sai()
                abre(null)
            }
            "senha" -> camera(j).let {
                conta.guardaSenha(it.id, j.getString("senha"))
                it.liga(j.getBoolean("hd"), forca = true)
            }
            "fotos" -> {
                fotos.mkdirs()
                ProcessBuilder("explorer.exe", fotos.path).start()
            }
            else -> throw NuvemErro("pedido desconhecido")
        }
        return null
    }

    private fun foto(id: String, corpo: ByteArray): JSONObject {
        if (corpo.size < 100 || corpo[0] != 0xFF.toByte() || corpo[1] != 0xD8.toByte()) throw NuvemErro("Ainda sem imagem para fotografar")
        val nome = Normalizer.normalize(synchronized(this) { fluxos.first { it.id == id }.nome }, Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "").replace(Regex("[^A-Za-z0-9]+"), "_")
        fotos.mkdirs()
        val f = File(fotos, nome + "_" + SimpleDateFormat("yyyy-MM-dd_HH-mm-ss-SSS").format(Date()) + ".jpg")
        try { f.writeBytes(corpo) } catch (_: IOException) { throw NuvemErro("Não consegui salvar a foto") }
        return JSONObject().put("arquivo", f.name)
    }
}

/** Abre a janela do app: Chrome ou Edge sem barra de endereco; sem eles, o navegador que houver. */
private fun abreJanela(endereco: String, dados: File) {
    val programa = listOf("Google\\Chrome\\Application\\chrome.exe", "Microsoft\\Edge\\Application\\msedge.exe").flatMap { p ->
        listOf("ProgramFiles", "ProgramFiles(x86)", "ProgramW6432", "LOCALAPPDATA").mapNotNull { v -> System.getenv(v)?.let { File(it, p) } }
    }.firstOrNull { it.exists() }
    if (programa == null) {
        ProcessBuilder("rundll32.exe", "url.dll,FileProtocolHandler", endereco).start()
        return
    }
    ProcessBuilder(programa.path, "--app=$endereco", "--user-data-dir=${File(dados, "janela").path}", "--no-first-run", "--no-default-browser-check",
        "--autoplay-policy=no-user-gesture-required", "--disable-sync", "--disable-extensions", "--disable-component-update",
        "--disable-features=Translate", "--window-size=1200,760").start()
}

/** O app ja esta aberto? Entao so mostra outra janela dele. */
private fun jaAberto(arquivo: File): String? {
    val endereco = try { arquivo.readText().trim() } catch (_: IOException) { return null }
    val (site, chave) = endereco.split("#").takeIf { it.size == 2 } ?: return null
    return try {
        val c = URL(site + "api/ola").openConnection() as HttpURLConnection
        c.connectTimeout = 1500
        c.readTimeout = 1500
        c.setRequestProperty("X-Chave", chave)
        endereco.takeIf { c.responseCode == 200 }
    } catch (_: Exception) {
        null
    }
}

/** Opcoes de teste: --simulado <videos>  --dados <pasta>  --sem-janela */
fun main(args: Array<String>) {
    System.setProperty("sun.net.httpserver.nodelay", "true")
    fun opcao(n: String) = args.indexOf(n).takeIf { it >= 0 }?.let { args.getOrNull(it + 1) }
    val dados = File(opcao("--dados") ?: File(System.getenv("LOCALAPPDATA") ?: System.getProperty("user.home"), "Cameras").path).absoluteFile
    dados.mkdirs()
    val aberto = File(dados, "aberto.txt")
    val mostra = "--sem-janela" !in args
    jaAberto(aberto)?.let { if (mostra) abreJanela(it, dados); return }

    val simulado = opcao("--simulado")
    // anotacoes da ultima vez, para descobrir problemas; nao tem senhas
    val registro = PrintStream(File(dados, "registro.txt").outputStream(), true, "UTF-8")
    System.setOut(registro)
    System.setErr(registro)

    val s = Servidor(dados, simulado?.let { Simulacao(File(it)) })
    s.comeca(47613)
    aberto.writeText(s.endereco)
    println("aberto na porta ${s.porta}")
    if (mostra) thread(isDaemon = true) { abreJanela(s.endereco, dados) }
    s.espera()
    aberto.delete()
    exitProcess(0)
}
