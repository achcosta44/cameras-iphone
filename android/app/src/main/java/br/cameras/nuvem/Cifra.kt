// Protocolo da nuvem Yoosee/Gwell, adaptado de github.com/bukta-attila/ha-yoosee (licenca MIT, ver LICENCAS.md)
package br.cameras.nuvem

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

typealias Bytes = ByteArray

class NuvemErro(
    val texto: String,
    /** O servidor recusou a sessao guardada: vale entrar de novo na conta. */
    val sessaoVencida: Boolean = false,
    /** E-mail ou senha errados: nao adianta insistir. */
    val contaRecusada: Boolean = false
) : Exception(texto)

val sorteador = SecureRandom()

fun by(vararg v: Int): Bytes = ByteArray(v.size) { v[it].toByte() }
fun le16(v: Int): Bytes = by(v, v shr 8)
fun be16(v: Int): Bytes = by(v shr 8, v)
fun le32(v: UInt): Bytes = ByteArray(4) { (v shr (8 * it)).toByte() }
fun be32(v: UInt): Bytes = le32(v).reversedArray()
fun le64(v: ULong): Bytes = ByteArray(8) { (v shr (8 * it)).toByte() }
fun be64(v: ULong): Bytes = le64(v).reversedArray()
fun zeros(n: Int): Bytes = ByteArray(n)
fun aleatorio(n: Int): Bytes = ByteArray(n).also { sorteador.nextBytes(it) }
fun aleatorio32(): UInt = sorteador.nextInt().toUInt() or 1u
fun agoraMs(): ULong = System.currentTimeMillis().toULong()

fun Bytes.u8(o: Int): Int = this[o].toInt() and 255
fun Bytes.u16(o: Int): Int = u8(o) or (u8(o + 1) shl 8)
fun Bytes.b16(o: Int): Int = (u8(o) shl 8) or u8(o + 1)
fun Bytes.u32(o: Int): UInt = u16(o).toUInt() or (u16(o + 2).toUInt() shl 16)
fun Bytes.b32(o: Int): UInt = (b16(o).toUInt() shl 16) or b16(o + 2).toUInt()
fun Bytes.u64(o: Int): ULong = u32(o).toULong() or (u32(o + 4).toULong() shl 32)
fun Bytes.parte(a: Int, b: Int): Bytes = copyOfRange(a, b)
fun Bytes.grava(dados: Bytes, o: Int) { dados.copyInto(this, o) }

/** RC5 de 32 bits com 6 voltas. */
class RC5(chave: Bytes) {
    private val s: UIntArray

    init {
        val t = 2 * (VOLTAS + 1)
        val c = maxOf(1, (chave.size + 3) / 4)
        val l = UIntArray(c)
        for (i in chave.size - 1 downTo 0) l[i / 4] = (l[i / 4] shl 8) + chave.u8(i).toUInt()
        s = UIntArray(t)
        s[0] = 0xB7E15163u
        for (i in 1 until t) s[i] = s[i - 1] + 0x9E3779B9u
        var i = 0
        var j = 0
        var a = 0u
        var b = 0u
        repeat(3 * maxOf(t, c)) {
            a = (s[i] + a + b).rotateLeft(3)
            s[i] = a
            b = (l[j] + a + b).rotateLeft(((a + b) and 31u).toInt())
            l[j] = b
            i = (i + 1) % t
            j = (j + 1) % c
        }
    }

    fun cifra(d: Bytes, inicio: Int, blocos: Int) {
        for (k in 0 until blocos) {
            val o = inicio + 8 * k
            var a = d.u32(o) + s[0]
            var b = d.u32(o + 4) + s[1]
            for (i in 1..VOLTAS) {
                a = (a xor b).rotateLeft((b and 31u).toInt()) + s[2 * i]
                b = (b xor a).rotateLeft((a and 31u).toInt()) + s[2 * i + 1]
            }
            poe(a, b, d, o)
        }
    }

    fun decifra(d: Bytes, inicio: Int, blocos: Int) {
        for (k in 0 until blocos) {
            val o = inicio + 8 * k
            var a = d.u32(o)
            var b = d.u32(o + 4)
            for (i in VOLTAS downTo 1) {
                b = (b - s[2 * i + 1]).rotateRight((a and 31u).toInt()) xor a
                a = (a - s[2 * i]).rotateRight((b and 31u).toInt()) xor b
            }
            poe(a - s[0], b - s[1], d, o)
        }
    }

    private fun poe(a: UInt, b: UInt, d: Bytes, o: Int) {
        for (i in 0 until 4) {
            d[o + i] = (a shr (8 * i)).toByte()
            d[o + 4 + i] = (b shr (8 * i)).toByte()
        }
    }

    fun cifrado(d: Bytes): Bytes = d.copyOf().also { cifra(it, 0, d.size / 8) }
    fun decifrado(d: Bytes): Bytes = d.copyOf().also { decifra(it, 0, d.size / 8) }

    companion object {
        private const val VOLTAS = 6

        /** Variante de 64 bits, usada so na entrada das cameras de 10 digitos. */
        fun cifra64(chave: Bytes, dados: Bytes): Bytes {
            fun rot(x: ULong, n: ULong) = x.rotateLeft((n and 63uL).toInt())
            val t = 2 * (VOLTAS + 1)
            val w = ULongArray(chave.size / 8) { chave.u64(8 * it) }
            val s = ULongArray(t) { 0xB7E151628AED2A6BuL + it.toULong() * 0x9E3779B97F4A7C15uL }
            var i = 0
            var j = 0
            var a = 0uL
            var b = 0uL
            repeat(3 * maxOf(t, w.size)) {
                a = rot(s[i] + a + b, 3uL)
                s[i] = a
                b = rot(w[j] + a + b, a + b)
                w[j] = b
                i = (i + 1) % t
                j = (j + 1) % w.size
            }
            var saida = Bytes(0)
            for (o in dados.indices step 16) {
                var x = dados.u64(o) + s[0]
                var y = dados.u64(o + 8) + s[1]
                for (r in 1..VOLTAS) {
                    x = rot(x xor y, y) + s[2 * r]
                    y = rot(y xor x, x) + s[2 * r + 1]
                }
                saida += le64(x) + le64(y)
            }
            return saida
        }
    }
}

object Cifra {
    val base = RC5("www.gwell.cc".toByteArray())

    fun md5(d: Bytes): Bytes = MessageDigest.getInstance("MD5").digest(d)
    fun sha256(d: Bytes): Bytes = MessageDigest.getInstance("SHA-256").digest(d)
    fun hex(d: Bytes): String = d.joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun hmac(tipo: String, chave: Bytes, d: Bytes): Bytes =
        Mac.getInstance(tipo).run { init(SecretKeySpec(chave, tipo)); doFinal(d) }
    fun hmacMD5(chave: Bytes, d: Bytes) = hmac("HmacMD5", chave, d)
    fun hmacSHA1(chave: Bytes, d: Bytes) = hmac("HmacSHA1", chave, d)

    fun deHex(s: String): Bytes? {
        if (s.length % 2 != 0) return null
        return ByteArray(s.length / 2) { (s.substring(2 * it, 2 * it + 2).toIntOrNull(16) ?: return null).toByte() }
    }

    fun resumo(d: Bytes): UInt {
        var h = 0x4E67C6A7u
        for (i in d.indices) h = h xor (h * 32u + d.u8(i).toUInt() + (h shr 2))
        return h
    }

    fun aesCBC(chave: Bytes, iv: Bytes, d: Bytes): Bytes = Cipher.getInstance("AES/CBC/NoPadding").run {
        init(Cipher.ENCRYPT_MODE, SecretKeySpec(chave, "AES"), IvParameterSpec(iv))
        doFinal(d)
    }

    /** Senha da camera, que vem embaralhada na lista de aparelhos da conta. */
    fun senhaDaCamera(usuario: String, segredo: String): String? {
        val n = usuario.toLongOrNull() ?: return null
        val dados = try { Base64.getDecoder().decode(segredo.trim()) } catch (e: IllegalArgumentException) { return null }
        if (dados.isEmpty() || dados.size % 8 != 0) return null
        var semente = n.toUInt() or 0x80000000u
        for (i in 0 until 32) semente = semente * 0xDF7B0817u + (i * 3 + 0x98E59).toUInt()
        val chave = by(0x8D, 0x0D, 0x0A, 0x37, 0x49, 0x7C, 0x9D, 0xCD)
        for (i in 0 until 2) {
            semente = semente * 0x44087152u + (i * 2).toUInt()
            chave.grava(le32(chave.u32(i * 4) xor semente), i * 4)
        }
        val des = Cipher.getInstance("DES/ECB/NoPadding")
        des.init(Cipher.ENCRYPT_MODE, SecretKeySpec(by(0x8A, 0x0B, 0x05, 0x57, 0x39, 0x7E, 0x9A, 0xC1), "DES"))
        var claro = Bytes(0)
        for (o in 0 until minOf(dados.size, 128) step 8) {
            claro += des.doFinal(ByteArray(8) { (dados.u8(o + it) xor chave.u8(it)).toByte() })
        }
        val fim = claro.indexOf(0)
        if (fim >= 0) claro = claro.parte(0, fim)
        if (claro.any { it < 0 }) return null
        return String(claro, Charsets.US_ASCII).trim()
    }

    /** Transforma a senha da camera no numero que o protocolo usa. */
    fun numeroDaSenha(senha: String): UInt {
        val n = senha.codePointCount(0, senha.length)
        val soNumeros = senha.all { it in '0'..'9' }
        if (n < 6 || n > 30 || (soNumeros && n < 10)) return (senha.toLongOrNull() ?: 0L).toUInt()
        val h = md5(senha.toByteArray())
        var x = (h.b32(0) xor h.b32(4) xor h.b32(8) xor h.b32(12)) % 999_999_999u
        val tabela = uintArrayOf(0x177BCE1Fu, 0x4208ABFBu, 0xBF50695Eu, 0x5C04BB9Au, 0x13ECF425u,
            0x76C479ADu, 0x5B63C382u, 0xAC4217BEu, 0x8567656Au, 0x568CAAE0u)
        for (t in tabela) {
            if (!fraco(x % 999_999_999u)) break
            x = x xor t
        }
        return x % 999_999_999u
    }

    private fun fraco(v: UInt): Boolean {
        val s = v.toString()
        if (s.length < 6) return true
        val passo = s[0] - s[1]
        return (1 until s.length - 1).all { s[it] - s[it + 1] == passo }
    }

    fun embaralhaSenha(v: UInt): UInt {
        val fator = (-0x5D1C6027).toUInt()
        return (0 until 0x11).fold(v) { x, i -> x * fator + i.toUInt() }
    }

    /** RSA com expoente 3 e preenchimento PKCS#1. */
    fun rsa(dados: Bytes, modulo: Bytes): Bytes? {
        val k = modulo.size
        if (dados.size > k - 11 || modulo.all { it.toInt() == 0 }) return null
        val enchimento = ByteArray(k - 3 - dados.size) { (1 + sorteador.nextInt(255)).toByte() }
        val m = by(0, 2) + enchimento + by(0) + dados
        val c = BigInteger(1, m).modPow(BigInteger.valueOf(3), BigInteger(1, modulo)).toByteArray()
        return ByteArray(k) { val o = c.size - k + it; if (o >= 0) c[o] else 0 }
    }
}
