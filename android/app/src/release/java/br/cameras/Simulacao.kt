package br.cameras

import android.app.Activity
import br.cameras.nuvem.ClienteNuvem
import br.cameras.nuvem.Fila
import br.cameras.nuvem.SessaoNuvem

/** Cameras simuladas: so existem na versao de teste. */
object Simulacao {
    val sessao: SessaoNuvem? = null
    val origem: String? = null
    fun prepara(@Suppress("UNUSED_PARAMETER") a: Activity) {}
    fun cliente(@Suppress("UNUSED_PARAMETER") id: String, @Suppress("UNUSED_PARAMETER") fila: Fila): ClienteNuvem? = null
}
