package app.tingshu.reader.web

import com.github.eprendre.tingshu.sources.AudioUrlExtraHeaders
import com.github.eprendre.tingshu.sources.TingShu
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * “我的听书”的源是程序包，不是规则：一个 JSON 说明指向一个 jar，里面是作者写的代码，由它去搜索、取目录和音频网址。
 *
 * 包里的代码和应用在同一个进程里运行，所以：导入前要用户确认；内容按指纹固定，作者改了下载地址里的文件也不会自动换掉；
 * 只让它看到联网、解析网页需要的类（[Gate]）。这能挡住随手写的越界代码，但不是真正的沙箱，界面上要照实说。
 */
object Plugins {
    /** 说明文件里写的 */
    class Offer(val entry: String, val url: String, val note: String)

    private const val MAX = 8 shl 20
    private const val ROOT = "com.github.eprendre."
    private val NAME = Regex("[A-Za-z_]\\w*(?:\\.[A-Za-z_]\\w*)*")
    private var dir: File? = null
    private val loaded = ConcurrentHashMap<String, Map<String, TingShu>>()

    /** 测试时换掉，电脑上不能加载手机的程序包 */
    @Volatile internal var open: (File, ClassLoader) -> ClassLoader = { f, parent -> dalvik.system.DexClassLoader(f.path, null, null, parent) }

    fun init(context: android.content.Context) { File(context.filesDir, "plugins").let { if (it != dir) { dir = it; loaded.clear() } } }

    /** 是程序包的说明就返回它的内容，不是就返回 null */
    fun offer(text: String): Offer? {
        val o = runCatching { JSONTokener(text.trim().removePrefix("\uFEFF")).nextValue() }.getOrNull() as? JSONObject ?: return null
        val entry = o.optString("entry_package").trim(); val url = o.optString("download_url").trim()
        if (entry.isEmpty() || url.isEmpty()) return null
        if (!NAME.matches(entry)) throw IOException("程序包的说明写错了")
        val u = runCatching { URI(url) }.getOrNull()
        // 程序在路上被人换掉很危险，所以必须是加密连接
        if (u?.host == null || !u.scheme.equals("https", true) && u.host != "127.0.0.1") throw IOException("程序包的下载地址不是 https，不安全，没有导入")
        return Offer(entry, url, o.optString("update_msg").trim())
    }

    /** 下载并保存程序包，返回里面的每个网站 */
    fun install(offer: Offer, fetch: (String) -> ByteArray): List<BookSource> {
        val b = fetch(offer.url)
        if (b.size > MAX) throw IOException("程序包太大")
        if (b.size < 4 || b[0] != 'P'.code.toByte() || b[1] != 'K'.code.toByte()) throw IOException("下载到的不是程序包")
        val id = sha(b)
        val f = file(id)
        if (!f.exists()) {
            f.parentFile!!.mkdirs()
            val t = File(f.parentFile, "$id.tmp")
            t.writeBytes(b)
            if (!t.renameTo(f)) { t.delete(); throw IOException("保存失败") }
        }
        val all = try { load(id, offer.entry) } catch (e: Throwable) { if (loaded.keys.none { it.startsWith(id) }) f.delete(); throw e }
        // 同一个包再导入一次，时间不变，算重复；换了新包，时间更晚，会替换旧的
        val time = f.lastModified()
        return all.map { (key, s) -> guard { describe(s, key, id, offer.entry, time) } }
    }

    private fun describe(s: TingShu, key: String, id: String, entry: String, time: Long): BookSource {
        val site = s.getUrl().trim().trimEnd('/')
        return BookSource(JSONObject().put("bookSourceName", s.getName().trim()).put("bookSourceGroup", "有声，程序包").put("bookSourceType", Kind.AUDIO.code)
            .put("bookSourceUrl", "$site#$key").put("lastUpdateTime", time).put("bookSourceComment", guardText { s.getDesc() })
            .put("plugin", JSONObject().put("file", id).put("entry", entry).put("id", key).put("search", s.isSearchable())))
    }

    /** 书源对应的网站程序 */
    fun of(s: BookSource): TingShu? {
        val p = s.json.optJSONObject("plugin") ?: return null
        return load(p.optString("file"), p.optString("entry"))[p.optString("id")] ?: throw RuleException("程序包里没有这个网站了")
    }

    private fun load(id: String, entry: String): Map<String, TingShu> = loaded["$id/$entry"] ?: synchronized(this) {
        loaded["$id/$entry"] ?: run {
            if (!Regex("[0-9a-f]{64}").matches(id) || !NAME.matches(entry)) throw RuleException("程序包的记录不对")
            val f = file(id)
            if (!f.exists()) throw RuleException("程序包不在了，请重新导入")
            if (sha(f.readBytes()) != id) throw RuleException("程序包被改动过，没有运行，请重新导入")
            f.setReadOnly() // 安卓 14 起，能改写的文件不允许当程序加载
            guard {
                val c = open(f, Gate(Plugins::class.java.classLoader!!)).loadClass("$ROOT$entry.SourceEntry")
                val m = c.getMethod("getSources")
                val on = if (java.lang.reflect.Modifier.isStatic(m.modifiers)) null else c.getField("INSTANCE").get(null)
                val list = (m.invoke(on) as? List<*>).orEmpty().filterIsInstance<TingShu>()
                if (list.isEmpty()) throw RuleException("程序包里没有网站")
                list.associateBy { it.getSourceId() }
            }
        }.also { loaded["$id/$entry"] = it }
    }

    private fun file(id: String) = File(dir ?: throw IOException("还没有准备好"), "$id.jar")
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    private inline fun guardText(f: () -> String) = runCatching(f).getOrDefault("")

    /** 别人的代码什么错都可能出，都变成看得懂的提示，不能让应用崩掉 */
    internal inline fun <T> guard(run: () -> T): T = try { run() } catch (e: Throwable) { throw explain(e) }

    internal fun explain(e: Throwable): Throwable = when (e) {
        is java.lang.reflect.InvocationTargetException, is ExceptionInInitializerError -> e.cause?.let(::explain) ?: RuleException("程序包出错")
        is org.jsoup.HttpStatusException -> HttpException(e.statusCode)
        is IOException, is RuleException, is InterruptedException, is OutOfMemoryError -> e
        is ClassNotFoundException, is LinkageError -> RuleException("程序包用到了这里没有的功能" + missing(e))
        else -> RuleException("程序包出错：${e.message?.lineSequence()?.firstOrNull()?.take(60) ?: e.javaClass.simpleName}")
    }

    /** 缺的是哪个类或方法，报错时好查 */
    private fun missing(e: Throwable): String = generateSequence(e) { it.cause }.take(5).last().message?.let { Regex("[\\w$]+(?:[./][\\w$]+)+").find(it) }?.value?.split('/', '.')?.last()?.take(40)?.let { "（$it）" }.orEmpty()

    /** 程序包只能看到这些：Kotlin、jsoup、JSON 和基本的 Java；看不到应用自己的代码、安卓接口、文件和反射 */
    internal class Gate(private val app: ClassLoader) : ClassLoader(null as ClassLoader?) {
        override fun loadClass(name: String, resolve: Boolean): Class<*> = if (allowed(name)) app.loadClass(name) else throw ClassNotFoundException(name)
        private fun allowed(n: String) = OPEN.any { n.startsWith(it) } && SHUT.none { if (it.endsWith(".")) n.startsWith(it) else n == it || n.startsWith("$it$") }
        private companion object {
            val OPEN = listOf("java.", "javax.crypto.", "javax.net.", "kotlin.", "org.jsoup.", "org.json.", "com.github.eprendre.tingshu.", "com.github.kittinunf.fuel.json.")
            val SHUT = listOf("java.io.File", "java.io.FileInputStream", "java.io.FileOutputStream", "java.io.FileReader", "java.io.FileWriter", "java.io.FileDescriptor", "java.io.RandomAccessFile", "java.nio.file.", "java.nio.channels.FileChannel", "java.lang.reflect.", "java.lang.invoke.", "java.lang.Runtime", "java.lang.ClassLoader",
                "java.lang.ProcessBuilder", "java.net.URLClassLoader", "kotlin.io.path.", "kotlin.reflect.jvm.", "java.util.zip.ZipFile", "java.util.jar.JarFile")
        }
    }
}

/** 取音频网址：源设置好怎么取（setUp），我们再让它去取（extract），结果放在这里 */
object Extract {
    /** 同一种取法是所有网站共用的，几个网站同时在取时不能互相覆盖，所以每个线程各记各的 */
    class Slot<T : Any> {
        private val own = ThreadLocal<T>()
        @Volatile private var last: T? = null
        var value: T?
            get() = own.get() ?: last
            set(v) { own.set(v); last = v }
    }

    private class Call(val owner: String) { var found: String? = null }
    private val call = ThreadLocal<Call>()

    internal fun run(s: TingShu, url: String, owner: String): String? {
        val c = Call(owner)
        call.set(c)
        try { s.getAudioUrlExtractor().extract(url, autoPlay = false, isCache = false, isDebug = false) } finally { call.remove() }
        val link = c.found?.trim()?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) } ?: return null
        val h = (s as? AudioUrlExtraHeaders)?.headers(link).orEmpty()
        return if (h.isEmpty()) link else link + "," + JSONObject().put("headers", JSONObject(h))
    }

    internal fun answer(url: String?) { call.get()?.found = url }

    private fun request(url: String, desktop: Boolean) = Request(url, headers = mapOf("User-Agent" to if (desktop) com.github.eprendre.tingshu.extensions.getDesktopUA() else Http.AGENT)).also { it.owner = call.get()?.owner.orEmpty() }
    internal fun sniff(url: String, desktop: Boolean): String? = Browser.load(request(url, desktop), null, Browser.LISTEN, null, 20_000).html.trim().takeIf { Media.isLink(it) }
    internal fun page(url: String, desktop: Boolean, script: String, parse: (String) -> String?): String? =
        // 取整个网页的脚本马上就有结果，那时网页还没准备好；不传脚本时会等它不再变化
        parse(Browser.load(request(url, desktop), null, script.takeIf { "innerHTML" !in it && "outerHTML" !in it }, null, 15_000).html)?.takeIf { it.isNotBlank() } ?: sniff(url, desktop)
}
