package app.tingshu.reader.web

import android.util.Base64
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** 脚本里用到的编码和加解密工具 */
internal object Crypto {
    private val HEX = Regex("[0-9a-fA-F]+")

    fun bytes(v: Any?): ByteArray = when (v) {
        null -> ByteArray(0)
        is ByteArray -> v
        is List<*> -> ByteArray(v.size) { (v[it] as Number).toInt().toByte() }
        else -> v.toString().toByteArray()
    }
    /** 密文可能是字节、十六进制或 Base64 */
    fun cipherText(v: Any?): ByteArray = if (v is ByteArray || v is List<*>) bytes(v) else v.toString().trim().let { if (it.length % 2 == 0 && HEX.matches(it)) unhex(it) else unbase64(it) }

    fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    fun unhex(s: String): ByteArray = s.trim().let { t -> ByteArray(t.length / 2) { t.substring(it * 2, it * 2 + 2).toIntOrNull(16)?.toByte() ?: throw RuleException("不是十六进制内容") } }
    fun base64(b: ByteArray): String = Base64.encodeToString(b, Base64.NO_WRAP)
    fun unbase64(s: String): ByteArray = try { Base64.decode(s.trim(), if ('-' in s || '_' in s) Base64.URL_SAFE else Base64.DEFAULT) } catch (e: IllegalArgumentException) { throw RuleException("不是 Base64 内容") }
    fun digest(data: Any?, name: String): ByteArray = MessageDigest.getInstance(name.replace(Regex("^SHA(?=\\d)", RegexOption.IGNORE_CASE), "SHA-")).digest(bytes(data))
    fun hmac(data: Any?, name: String, key: Any?): ByteArray {
        val n = name.replace("-", "").let { if (it.startsWith("Hmac", true)) "Hmac" + it.substring(4).uppercase() else "Hmac" + it.uppercase() }
        return Mac.getInstance(n).run { init(SecretKeySpec(bytes(key), n)); doFinal(bytes(data)) }
    }
}

/** java.createSymmetricCrypto 的返回值 */
@Suppress("unused")
class SymmetricCrypto internal constructor(transformation: String, private val key: ByteArray, private var iv: ByteArray?) {
    private val parts = transformation.trim().split("/")
    private val algorithm = parts[0].let { if (it.equals("TripleDES", true) || it.equals("3DES", true)) "DESede" else it }
    private val mode = parts.getOrElse(1) { "ECB" }.uppercase()
    private val padding = parts.getOrElse(2) { "PKCS5Padding" }
    private val zero = padding.equals("ZeroPadding", true)

    fun setIv(v: Any?): SymmetricCrypto { iv = Crypto.bytes(v); return this }

    private fun run(op: Int, data: ByteArray): ByteArray = try {
        val real = if (zero || padding.equals("NoPadding", true)) "NoPadding" else if (padding.equals("PKCS7Padding", true) || padding.equals("PKCS5Padding", true)) "PKCS5Padding" else padding
        val c = Cipher.getInstance("$algorithm/$mode/$real")
        val k = SecretKeySpec(if (algorithm == "DESede" && key.size == 16) key + key.copyOf(8) else key, algorithm)
        val v = iv
        if (mode == "ECB" || v == null || v.isEmpty()) c.init(op, k) else c.init(op, k, if (mode == "GCM") GCMParameterSpec(128, v) else IvParameterSpec(v))
        val input = if (zero && op == Cipher.ENCRYPT_MODE && data.size % c.blockSize != 0) data.copyOf((data.size / c.blockSize + 1) * c.blockSize) else data
        c.doFinal(input).let { out -> if (zero && op == Cipher.DECRYPT_MODE) out.copyOf(out.indexOfLast { it != 0.toByte() } + 1) else out }
    } catch (e: java.security.GeneralSecurityException) { throw RuleException("内容解密失败，书源的规则可能过期了") }

    fun decrypt(v: Any?): ByteArray = run(Cipher.DECRYPT_MODE, Crypto.cipherText(v))
    fun decryptStr(v: Any?): String = String(decrypt(v))
    fun encrypt(v: Any?): ByteArray = run(Cipher.ENCRYPT_MODE, Crypto.bytes(v))
    fun encryptBase64(v: Any?): String = Crypto.base64(encrypt(v))
    fun encryptHex(v: Any?): String = Crypto.hex(encrypt(v))
}
