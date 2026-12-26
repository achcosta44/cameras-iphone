package br.cameras

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/** Avisa quando ha versao nova, baixa e abre a instalacao. O Android so aceita se a assinatura for a mesma. */
class Atualizacao(private val a: Activity) {
    private val tela = Handler(Looper.getMainLooper())
    private val gostos = a.getSharedPreferences("gostos", Context.MODE_PRIVATE)
    private val aviso = a.packageName + ".INSTALACAO"
    private var conferida = 0L
    private var aberta: AlertDialog? = null

    private val resposta = object : BroadcastReceiver() {
        @Suppress("DEPRECATION")
        override fun onReceive(c: Context, i: Intent) {
            when (i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    aberta?.dismiss()
                    i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)?.let { a.startActivity(it) }
                }
                PackageInstaller.STATUS_SUCCESS, PackageInstaller.STATUS_FAILURE_ABORTED -> aberta?.dismiss()
                else -> falhou()
            }
        }
    }

    init {
        val f = IntentFilter(aviso)
        if (Build.VERSION.SDK_INT >= 33) a.registerReceiver(resposta, f, Context.RECEIVER_NOT_EXPORTED) else a.registerReceiver(resposta, f)
    }

    fun encerra() {
        a.unregisterReceiver(resposta)
        aberta?.dismiss()
    }

    private fun <T> busca(arquivo: String, usa: (InputStream) -> T): T {
        val c = URL((Simulacao.origem ?: ORIGEM) + arquivo).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 30000
        c.useCaches = false
        try { return c.inputStream.use(usa) } finally { c.disconnect() }
    }

    /** Chamar ao abrir o app; confere no maximo uma vez por hora. */
    fun confere() {
        val agora = System.currentTimeMillis()
        if (agora - conferida < 3_600_000) return
        conferida = agora
        thread(isDaemon = true) {
            // sem internet ou sem resposta: tenta na proxima vez
            val n = try { busca("versao.txt") { String(it.readBytes()).trim().toInt() } } catch (_: Exception) { 0 }
            if (n > BuildConfig.VERSION_CODE) tela.post { oferece() }
        }
    }

    private fun oferece() {
        val hoje = System.currentTimeMillis()
        if (a.isFinishing || a.isDestroyed || aberta?.isShowing == true || hoje - gostos.getLong("adiado", 0) < 86_400_000) return
        aberta = AlertDialog.Builder(a).setTitle("Tem versão nova")
            .setMessage("Atualize o app Câmeras. A conta continua conectada. Ao terminar, abra o app de novo.")
            .setPositiveButton("Baixar e instalar") { _, _ -> instala() }
            .setNegativeButton("Agora não") { _, _ -> gostos.edit().putLong("adiado", hoje).apply() }
            .show()
    }

    private fun instala() {
        aberta = AlertDialog.Builder(a).setMessage("Baixando a versão nova…").setCancelable(false).show()
        thread(isDaemon = true) {
            try {
                val p = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                p.setAppPackageName(a.packageName)
                val instalador = a.packageManager.packageInstaller
                instalador.openSession(instalador.createSession(p)).use { s ->
                    s.openWrite("Cameras.apk", 0, -1).use { saida ->
                        busca("Cameras.apk") { it.copyTo(saida) }
                        s.fsync(saida)
                    }
                    val tipo = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                    s.commit(PendingIntent.getBroadcast(a, 0, Intent(aviso).setPackage(a.packageName), tipo).intentSender)
                }
            } catch (e: Exception) {
                e.printStackTrace()
                tela.post { falhou() }
            }
        }
    }

    private fun falhou() {
        aberta?.dismiss()
        if (a.isFinishing || a.isDestroyed) return
        aberta = AlertDialog.Builder(a).setMessage("Não consegui atualizar agora. O app continua funcionando; tente mais tarde.")
            .setPositiveButton("Entendi", null).show()
    }

    private companion object {
        const val ORIGEM = "https://github.com/achcosta44/cameras-iphone/releases/download/android/"
    }
}
