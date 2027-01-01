package app.tingshu.reader.data

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Typeface
import android.net.Uri
import java.io.File

class ReadTheme(val name: String, val bg: Int, val fg: Int, val dim: Int, val panel: Int, val accent: Int, val highlight: Int, val dark: Boolean = false)

class VoiceChoice internal constructor(private val p: SharedPreferences, private val tail: String, val english: Boolean) {
    /** 空串表示跟随系统默认引擎 / 默认声音 */
    var engine: String
        get() = p.getString("engine$tail", "")!!
        set(v) = p.edit().putString("engine$tail", v).putString("voice$tail", "").putBoolean("anyLang$tail", false).apply()
    var voice: String
        get() = p.getString("voice$tail", "")!!
        set(v) = p.edit().putString("voice$tail", v).apply()
    /** 离线语音包里上次选的声音 */
    fun speaker(pack: String): String = p.getString("speaker.$pack$tail", "")!!
    fun setSpeaker(pack: String, id: String) = p.edit().putString("speaker.$pack$tail", id).apply()
    /** 用户确认过：引擎声称不支持这种语言也照样朗读 */
    var anyLanguage: Boolean
        get() = p.getBoolean("anyLang$tail", false)
        set(v) = p.edit().putBoolean("anyLang$tail", v).apply()
}

class Prefs private constructor(private val context: Context) {
    private val p: SharedPreferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var fontSize: Int
        get() = p.getInt("fontSize", 20)
        set(v) = p.edit().putInt("fontSize", v.coerceIn(12, 40)).apply()
    /** 行距，单位 0.1 倍 */
    var lineSpacing: Int
        get() = p.getInt("lineSpacing", 16)
        set(v) = p.edit().putInt("lineSpacing", v.coerceIn(11, 26)).apply()
    /** 页面左右边距 dp */
    var margin: Int
        get() = p.getInt("margin", 22)
        set(v) = p.edit().putInt("margin", v.coerceIn(8, 48)).apply()
    var pageAnim: Int
        get() = p.getInt("pageAnim", ANIM_COVER)
        set(v) = p.edit().putInt("pageAnim", v).apply()
    var dayTheme: Int
        get() = p.getInt("dayTheme", 0).coerceIn(THEMES.indices)
        set(v) = p.edit().putInt("dayTheme", v).apply()
    var night: Boolean
        get() = p.getBoolean("night", false)
        set(v) = p.edit().putBoolean("night", v).apply()
    val theme: ReadTheme get() = if (night) NIGHT else THEMES[dayTheme]

    var font: String
        get() = p.getString("font", FONT_SYSTEM)!!
        set(v) = p.edit().putString("font", v).apply()

    var rate: Float
        get() = p.getFloat("rate", 1f)
        set(v) = p.edit().putFloat("rate", v).apply()
    var pitch: Float
        get() = p.getFloat("pitch", 1f)
        set(v) = p.edit().putFloat("pitch", v).apply()
    /** 漫画：怎么翻，和调暗几档 */
    var comicMode: Int
        get() = p.getInt("comicMode", 0).coerceIn(0, 2)
        set(v) = p.edit().putInt("comicMode", v).apply()
    var comicDim: Int
        get() = p.getInt("comicDim", 0).coerceIn(0, 2)
        set(v) = p.edit().putInt("comicDim", v).apply()
    /** 有声书的速度 */
    var audioSpeed: Float
        get() = p.getFloat("audioSpeed", 1f).coerceIn(0.5f, 3f)
        set(v) = p.edit().putFloat("audioSpeed", v).apply()
    /** 上次停在哪个书架 */
    var shelf: Int
        get() = p.getInt("shelf", 0)
        set(v) = p.edit().putInt("shelf", v).apply()

    /** 中文书和英文书各用各的引擎和声音 */
    val zh = VoiceChoice(p, "", false)
    val en = VoiceChoice(p, ".en", true)
    fun voices(english: Boolean) = if (english) en else zh

    /** 繁体书显示、朗读成简体 */
    var simplified: Boolean
        get() = p.getBoolean("simplified", true)
        set(v) = p.edit().putBoolean("simplified", v).apply()

    private val fontDir = File(context.filesDir, "fonts")
    fun customFonts(): List<String> = fontDir.list().orEmpty().sorted()

    fun typeface(): Typeface = when (val f = font) {
        FONT_SYSTEM -> Typeface.DEFAULT
        FONT_SERIF -> Typeface.SERIF
        else -> runCatching { Typeface.createFromFile(File(fontDir, f)) }.getOrDefault(Typeface.DEFAULT)
    }

    /** 复制字体文件并确认能加载；失败返回 false。 */
    fun importFont(uri: Uri): Boolean {
        val raw = BookStore.displayName(context.contentResolver, uri).replace('/', '_')
        val name = if (raw.contains('.')) raw else "$raw.ttf"
        fontDir.mkdirs()
        val tmp = File(context.cacheDir, "font.tmp")
        val ok = runCatching {
            context.contentResolver.openInputStream(uri)!!.use { i -> tmp.outputStream().use { i.copyTo(it) } }
            val magic = tmp.inputStream().use { s -> ByteArray(4).also { s.read(it) } }
            val valid = magic.contentEquals(byteArrayOf(0, 1, 0, 0)) || String(magic, Charsets.ISO_8859_1) in listOf("OTTO", "ttcf", "true")
            valid && Typeface.Builder(tmp).build() != null && tmp.copyTo(File(fontDir, name), true).exists()
        }.getOrDefault(false)
        tmp.delete()
        if (ok) font = name
        return ok
    }

    fun deleteFont(name: String) {
        File(fontDir, name).delete()
        if (font == name) font = FONT_SYSTEM
    }

    companion object {
        const val FONT_SYSTEM = ":system"
        const val FONT_SERIF = ":serif"
        const val ANIM_COVER = 0
        const val ANIM_SLIDE = 1
        const val ANIM_NONE = 2

        private fun c(v: Long) = v.toInt()
        private val RED = c(0xFFD5423A)
        val THEMES = listOf(
            ReadTheme("羊皮纸", c(0xFFF3E9D2), c(0xFF33291B), c(0xFF94856A), c(0xFFFAF3E3), RED, c(0xFFEBCF9B)),
            ReadTheme("白色", c(0xFFFFFFFF), c(0xFF222222), c(0xFF8C8C8C), c(0xFFF7F7F7), RED, c(0xFFFFE3A8)),
            ReadTheme("护眼绿", c(0xFFD5E8CF), c(0xFF22301F), c(0xFF6B8066), c(0xFFE4F1E0), c(0xFF2F7D45), c(0xFFA9D29C)),
            ReadTheme("淡蓝", c(0xFFDCE7EF), c(0xFF1F2A33), c(0xFF6E8290), c(0xFFEAF1F6), c(0xFF2A6E9E), c(0xFFAACDE4)),
            ReadTheme("浅粉", c(0xFFF7E3E1), c(0xFF37251F), c(0xFF967C78), c(0xFFFCEFED), RED, c(0xFFF0BDB6))
        )
        val NIGHT = ReadTheme("夜间", c(0xFF16171A), c(0xFF8F9296), c(0xFF5D6166), c(0xFF22242A), c(0xFFC4605A), c(0xFF3B3527), true)

        @Volatile private var instance: Prefs? = null
        fun get(context: Context) = instance ?: synchronized(this) { instance ?: Prefs(context.applicationContext).also { instance = it } }
    }
}
