package app.tingshu.reader.core

import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/** 识别 TXT 编码（UTF-8 / UTF-16 / GB18030 / Big5）并统一换行。 */
object TextDecoder {
    private const val SAMPLE = 128 * 1024
    private const val COMMON =
        "的一是不了在人有我他她你这那来到说道就也着上下大小中里个们么什没好看去出会要手心" +
        "這來說個們麼沒會過時後對為"

    fun decode(bytes: ByteArray): String {
        val charset = detect(bytes)
        val chars = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
            .decode(ByteBuffer.wrap(bytes))
        val a = if (chars.hasArray()) chars.array() else CharArray(chars.remaining()).also { chars.duplicate().get(it) }
        val from = if (chars.hasArray()) chars.arrayOffset() + chars.position() else 0
        val to = from + chars.remaining()
        var w = 0
        var r = from
        while (r < to) {
            val c = a[r++]
            when (c) {
                '\r' -> {
                    if (r < to && a[r] == '\n') r++
                    a[w++] = '\n'
                }
                '\u2028', '\u2029', '\u0085' -> a[w++] = '\n'
                '\u0000', '\uFEFF' -> Unit
                else -> a[w++] = c
            }
        }
        return String(a, 0, w)
    }

    fun detect(b: ByteArray): Charset {
        fun at(i: Int) = if (i < b.size) b[i].toInt() and 0xFF else -1
        if (at(0) == 0xEF && at(1) == 0xBB && at(2) == 0xBF) return Charsets.UTF_8
        if (at(0) == 0xFF && at(1) == 0xFE) return Charsets.UTF_16LE
        if (at(0) == 0xFE && at(1) == 0xFF) return Charsets.UTF_16BE

        // 没有 BOM 的 UTF-16：正常的 UTF-8 / GBK 文本里不会出现 0 字节
        var evenZero = 0
        var oddZero = 0
        for (i in 0 until minOf(b.size, SAMPLE)) if (b[i].toInt() == 0) { if (i % 2 == 0) evenZero++ else oddZero++ }
        if (evenZero + oddZero > 0) return if (oddZero >= evenZero) Charsets.UTF_16LE else Charsets.UTF_16BE

        if (looksUtf8(b)) return Charsets.UTF_8
        val gb = Charset.forName("GB18030")
        val big5 = Charset.forName("Big5")
        return if (score(b, big5) > score(b, gb)) big5 else gb
    }

    /** 允许极少量坏字节：网上的 TXT 常有个别损坏的字符。 */
    private fun looksUtf8(b: ByteArray): Boolean {
        var good = 0
        var bad = 0
        var i = 0
        while (i < b.size) {
            val c = b[i].toInt() and 0xFF
            val n = when {
                c < 0x80 -> 0
                c in 0xC2..0xDF -> 1
                c in 0xE0..0xEF -> 2
                c in 0xF0..0xF4 -> 3
                else -> -1
            }
            if (n == 0) { i++; continue }
            if (n < 0) { bad++; i++; continue }
            var ok = true
            for (k in 1..n) {
                if (i + k >= b.size) return bad == 0 || good > bad * 20 // 文件在字符中间被截断
                if (b[i + k].toInt() and 0xC0 != 0x80) { ok = false; break }
            }
            if (ok) { good++; i += n + 1 } else { bad++; i++ }
        }
        return bad == 0 || good > bad * 20
    }

    private fun score(b: ByteArray, cs: Charset): Int {
        val s = String(b, 0, minOf(b.size, SAMPLE), cs)
        var n = 0
        for (c in s) if (c == '\uFFFD') n -= 5 else if (COMMON.indexOf(c) >= 0) n += 2
        return n
    }

    /** 挡住误选的压缩包、PDF、图片等。 */
    fun looksBinary(b: ByteArray): Boolean {
        fun starts(vararg m: Int) = b.size >= m.size && m.indices.all { b[it].toInt() and 0xFF == m[it] }
        if (starts(0x50, 0x4B, 0x03, 0x04) || starts(0x25, 0x50, 0x44, 0x46) || starts(0x52, 0x61, 0x72, 0x21) ||
            starts(0x89, 0x50, 0x4E, 0x47) || starts(0xFF, 0xD8, 0xFF) || starts(0x1F, 0x8B) || starts(0xD0, 0xCF, 0x11, 0xE0)
        ) return true
        val n = minOf(b.size, 4096)
        val ctrl = (0 until n).count { val c = b[it].toInt() and 0xFF; c in 1..8 || c in 14..26 }
        // UTF-16 文本里高低字节可能落在控制字符区间，因此只在没有 BOM 时按比例判断
        val bom = starts(0xFF, 0xFE) || starts(0xFE, 0xFF)
        return !bom && n > 0 && ctrl * 5 > n
    }
}
