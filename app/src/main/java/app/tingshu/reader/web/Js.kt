package app.tingshu.reader.web

import android.util.Base64
import android.util.Log
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.select.Elements
import org.json.JSONArray
import org.json.JSONObject
import org.mozilla.javascript.*
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 运行书源里的 JS。书源来自网上，脚本不可信：只能碰到 [JavaBridge] 里列出的方法，
 * 不能访问其他 Java 类，也不能读写手机上的文件；运行时间有上限。
 */
class Js(private val lib: String?, private val send: (Request, Boolean) -> Response, private val headers: Map<String, String>) {
    private var scope: ScriptableObject? = null

    @Synchronized fun eval(code: String, input: Any?, rules: Rules): Any? {
        val cx = factory.enterContext()
        try {
            // 规则里的脚本会互相嵌套调用，时限从最外层算起
            if (cx.getThreadLocal(DEADLINE) == null) cx.putThreadLocal(DEADLINE, System.currentTimeMillis() + limit)
            val root = scope ?: cx.initSafeStandardObjects().also { s ->
                if (!lib.isNullOrBlank() && !lib.trimStart().startsWith("{")) cx.evaluateString(s, lib, "jsLib", 1, null)
                scope = s
                cx.evaluateString(s, PRELUDE, "prelude", 1, null)
            }
            // 每次运行用新的作用域，变量不会互相影响
            val s = cx.newObject(root).apply { prototype = root; parentScope = null }
            fun put(k: String, v: Any?) = ScriptableObject.putProperty(s, k, toJs(cx, s, v))
            for ((k, v) in rules.scope.bindings) put(k, v)
            put("cookie", CookieBridge)
            put("cache", CacheBridge)
            val jsoup = cx.newObject(s).also { o -> ScriptableObject.putProperty(o, "jsoup", cx.newObject(s).also { ScriptableObject.putProperty(it, "Jsoup", Context.javaToJS(JsoupBridge, s)) }) }
            put("org", jsoup)
            put("Packages", cx.newObject(s).also { ScriptableObject.putProperty(it, "org", jsoup) })
            put("result", input)
            put("baseUrl", rules.baseUrl)
            ScriptableObject.putProperty(s, "java", Context.javaToJS(JavaBridge(rules, input, send, headers, s), s))
            for (k in listOf("book", "chapter")) (ScriptableObject.getProperty(s, k) as? NativeObject)?.let { ScriptableObject.callMethod(cx, root, "__variables", arrayOf(it, ScriptableObject.getProperty(s, "java"))) }
            val out = try { cx.evaluateString(s, code, "rule", 1, null) } catch (e: EvaluatorException) {
                // 有的规则直接写 return
                if (!RETURN.containsMatchIn(code) || "return" !in e.message.orEmpty()) throw e
                cx.evaluateString(s, "(function(){$code\n}).call(this)", "rule", 1, null)
            }
            return fromJs(cx, s, out)
        } catch (e: WrappedException) {
            throw e.wrappedException
        } catch (e: RhinoException) {
            throw RuleException("书源脚本出错：${e.message?.take(120)}")
        } catch (e: TimeUp) {
            throw RuleException("书源脚本运行太久")
        } catch (e: StackOverflowError) {
            throw RuleException("书源脚本出错")
        } catch (e: OutOfMemoryError) {
            throw RuleException("书源脚本占用内存太多")
        } finally { Context.exit() }
    }

    private fun toJs(cx: Context, s: Scriptable, v: Any?): Any? = when (v) {
        null -> null
        is Scriptable -> v
        is String, is Number, is Boolean -> v
        is JSONObject, is JSONArray -> NativeJSON.parse(cx, s, v.toString()) { _, _, _, a -> a[1] }
        is Map<*, *> -> cx.newObject(s).also { o -> for ((k, x) in v) ScriptableObject.putProperty(o, k.toString(), toJs(cx, s, x)) }
        is List<*> -> if (v.isNotEmpty() && v.all { it is Element }) Context.javaToJS(Elements(v.filterIsInstance<Element>()), s)
            else cx.newArray(s, v.map { toJs(cx, s, it) }.toTypedArray())
        is Groups -> cx.newArray(s, v.values.toTypedArray<Any>())
        else -> Context.javaToJS(v, s)
    }

    private fun fromJs(cx: Context, s: Scriptable, v: Any?): Any? = when (v) {
        null, is Undefined, UniqueTag.NOT_FOUND -> null
        is CharSequence -> v.toString()
        is Wrapper -> fromJs(cx, s, v.unwrap())
        is NativeArray -> v.map { fromJs(cx, s, it) }
        is org.mozilla.javascript.Function -> null
        is Scriptable -> NativeJSON.stringify(cx, s, v, null, null).let { j -> runCatching { JSONObject(j.toString()) }.getOrElse { Context.toString(v) } }
        else -> v
    }

    private class TimeUp : Error()

    companion object {
        @Volatile private var limit = 40_000L
        private const val DEADLINE = "deadline"
        private val factory = object : ContextFactory() {
            override fun makeContext(): Context = super.makeContext().apply {
                optimizationLevel = -1 // Android 上不能生成字节码
                languageVersion = Context.VERSION_ES6
                setClassShutter(shutter)
                wrapFactory.isJavaPrimitiveWrap = false
                instructionObserverThreshold = 20_000
                maximumInterpreterStackDepth = 3_000 // 解释模式下递归占的是堆内存，不限制会把内存吃光
            }
            override fun observeInstructionCount(cx: Context, n: Int) { if (System.currentTimeMillis() > (cx.getThreadLocal(DEADLINE) as? Long ?: Long.MAX_VALUE)) throw TimeUp() }
        }
        /** book、chapter 的 getVariable / putVariable 和 java.get / java.put 存在同一处 */
        private val RETURN = Regex("\\breturn\\b")
        private const val PRELUDE = "[['size', function () { return this.length }], ['get', function (i) { return this[i] }], ['toArray', function () { return this }], ['isEmpty', function () { return this.length == 0 }]]" +
            ".forEach(function (p) { Object.defineProperty(Array.prototype, p[0], { value: p[1], enumerable: false }) });" +
            "function __variables(o, java) { o.getVariable = function (k) { return k == null ? '' : java.get(String(k)) }; o.putVariable = function (k, v) { return java.put(String(k), v) } }"
        private val open = listOf(JavaBridge::class, ScriptResponse::class, SourceBridge::class, CookieBridge::class, CacheBridge::class, JsoupBridge::class).mapTo(HashSet()) { it.java.name }
        private val shutter = ClassShutter { n -> n in open || n == "java.lang.Object" || n.startsWith("org.jsoup.nodes.") || n.startsWith("org.jsoup.select.") }
    }
}

/** 脚本里 java.get / java.post / java.connect 的返回值 */
@Suppress("unused")
class ScriptResponse(private val r: Response) {
    fun body(): String = r.body()
    fun url(): String = r.url
    fun code(): Int = r.code
    fun statusCode(): Int = r.code
    fun header(name: String): String? = r.header(name)
    fun headers(name: String): String? = r.header(name)
    fun cookie(name: String): String? = Http.cookie(r.url, name)
    fun raw() = this
    fun request() = this
    override fun toString() = r.body()
}

/** 脚本里的 java 对象，方法名沿用 Legado 书源的约定 */
@Suppress("unused", "FunctionName")
class JavaBridge internal constructor(private var rules: Rules, private var content: Any?, private val send: (Request, Boolean) -> Response, private val headers: Map<String, String>, private val scope: Scriptable) {
    private fun request(url: Any?) = Request.parse(Rules.resolve(rules.baseUrl, Rules.text(url)), headers)
    private fun map(h: Any?): Map<String, String> = (h as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value.toString() } ?: emptyMap()

    fun ajax(url: Any?): String = send(request((url as? List<*>)?.firstOrNull() ?: url), true).body()
    fun connect(url: String) = ScriptResponse(send(request(url), true))
    fun get(url: String, h: Any?) = ScriptResponse(send(Request(Request.encode(url, null), headers = headers + map(h)), false))
    fun post(url: String, body: String, h: Any?) = ScriptResponse(send(Request(Request.encode(url, null), "POST", headers + map(h), body), false))

    fun get(key: String): String = rules.scope.vars[key].orEmpty()
    fun put(key: String, value: Any?): String = Rules.text(value).also { rules.scope.vars[key] = it }

    fun setContent(c: Any?) { content = unwrap(c); rules = rules.on(content ?: "") }
    fun setContent(c: Any?, base: String?) { content = unwrap(c); rules = Rules(content, base ?: rules.baseUrl, rules.scope) }
    private fun unwrap(c: Any?) = if (c is Wrapper) c.unwrap() else if (c is CharSequence) c.toString() else c
    fun getString(rule: String): String = rules.on(content ?: "").string(rule)
    // 第二个参数是 true / false 时表示“是不是网址”，不是内容
    fun getString(rule: String, c: Any?): String = if (c is Boolean) (if (c) rules.on(content ?: "").url(rule) else getString(rule)) else rules.on(unwrap(c) ?: content ?: "").string(rule)
    fun getString(rule: String, c: Any?, url: Boolean): String = rules.on(unwrap(c) ?: content ?: "").let { if (url) it.url(rule) else it.string(rule) }
    fun getStringList(rule: String): Any = jsList(rules.on(content ?: "").strings(rule))
    fun getStringList(rule: String, c: Any?): Any = if (c is Boolean) (if (c) jsList(rules.on(content ?: "").urls(rule)) else getStringList(rule)) else jsList(rules.on(unwrap(c) ?: content ?: "").strings(rule))
    fun getElements(rule: String): Any = rules.on(content ?: "").list(rule).let { l -> if (l.all { it is Element }) Elements(l.filterIsInstance<Element>()) else jsList(l.map { Rules.text(it) }) }
    fun getElement(rule: String): Any = getElements(rule)
    private fun jsList(l: List<String>): Any = Context.getCurrentContext().newArray(scope, l.toTypedArray<Any>())

    fun base64Encode(s: String): String = Base64.encodeToString(s.toByteArray(), Base64.NO_WRAP)
    fun base64Decode(s: String): String = String(Base64.decode(s, Base64.DEFAULT))
    fun md5Encode(s: String): String = MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
    fun md5Encode16(s: String): String = md5Encode(s).substring(8, 24)
    fun encodeURI(s: String): String = URLEncoder.encode(s, "UTF-8")
    fun encodeURI(s: String, enc: String): String = URLEncoder.encode(s, enc)
    fun timeFormat(ms: Double): String = SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.CHINA).format(Date(ms.toLong()))
    fun htmlFormat(s: String): String = WebText.plain(s)
    fun timeFormatUTC(ms: Double, format: String, offset: Int): String = SimpleDateFormat(format, Locale.CHINA).apply { timeZone = java.util.SimpleTimeZone(offset, "UTC") }.format(Date(ms.toLong()))
    fun hexDecodeToString(s: String): String = String(ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() })
    fun toNumChapter(s: String?): String? = s?.let { t -> NUMBER.replace(t) { m -> m.groupValues[1] + (number(m.groupValues[2]) ?: m.groupValues[2]) + m.groupValues[3] } }
    fun t2s(s: String): String = convert("Traditional-Simplified", s)
    fun s2t(s: String): String = convert("Simplified-Traditional", s)
    private fun convert(id: String, s: String) = if (android.os.Build.VERSION.SDK_INT >= 29) android.icu.text.Transliterator.getInstance(id).transliterate(s) else s
    fun ajaxAll(urls: Any?): Any = Context.getCurrentContext().newArray(scope, (urls as? List<*>).orEmpty().map { Context.javaToJS(connect(Rules.text(it)), scope) }.toTypedArray())
    fun head(url: String, h: Any?) = ScriptResponse(send(Request(Request.encode(url, null), "HEAD", headers + map(h)), false))
    fun getWebViewUA(): String = Http.AGENT
    fun getSource(): Any? = rules.scope.bindings["source"]
    fun webView(html: Any?, url: Any?, js: Any?): String = throw RuleException("这个书源要用浏览器打开网页，暂不支持")
    fun startBrowser(url: Any?, title: Any?): Any? = throw RuleException("这个网站要先在浏览器里验证，暂不支持")
    fun startBrowserAwait(url: Any?, title: Any?): Any? = startBrowser(url, title)
    fun randomUUID(): String = UUID.randomUUID().toString()
    fun log(v: Any?): Any? { Log.d("TingshuSource", Rules.text(v).take(300)); return v }
    fun toast(v: Any?) { log(v) }
    fun longToast(v: Any?) { log(v) }

    private companion object {
        val NUMBER = Regex("(第\\s*)([零〇一二两三四五六七八九十百千万]+)(\\s*[章节回卷])")
        fun number(s: String): Int? {
            var total = 0; var part = 0; var digit = 0
            for (c in s) when (c) {
                '十', '百', '千' -> { part += (if (digit == 0) 1 else digit) * when (c) { '十' -> 10; '百' -> 100; else -> 1000 }; digit = 0 }
                '万' -> { total += (part + digit) * 10_000; part = 0; digit = 0 }
                else -> digit = digit * (if (part == 0) 10 else 1) + when (c) { '零', '〇' -> 0; '两' -> 2; else -> "一二三四五六七八九".indexOf(c) + 1 }
            }
            return (total + part + digit).takeIf { it > 0 }
        }
    }
}

/** 脚本里的 source 对象。应用不支持登录，和登录有关的一律返回空 */
@Suppress("unused")
class SourceBridge internal constructor(s: BookSource) {
    @JvmField val bookSourceUrl: String = s.url
    @JvmField val bookSourceName: String = s.name
    @JvmField val bookSourceGroup: String = s.group
    @JvmField val bookSourceComment: String = s.string("bookSourceComment").orEmpty()
    @JvmField val header: String? = s.string("header")
    @JvmField val searchUrl: String = s.searchUrl
    @JvmField val lastUpdateTime: Double = s.updated.toDouble()
    private val memory = saved.getOrPut(s.key) { ConcurrentHashMap() }

    fun getKey(): String = bookSourceUrl
    fun getTag(): String = bookSourceName
    fun getVariable(): String = memory["\u0000"].orEmpty()
    fun setVariable(v: Any?) { memory["\u0000"] = Rules.text(v) }
    fun get(k: String): String = memory[k].orEmpty()
    fun put(k: String, v: Any?): String = Rules.text(v).also { memory[k] = it }
    fun getLoginHeader(): String? = null
    fun getLoginInfo(): String? = null

    private companion object { val saved = ConcurrentHashMap<String, ConcurrentHashMap<String, String>>() }
}

/** 脚本里的 cookie 对象，只管本应用搜书时收到的 cookie，退出应用就没了 */
@Suppress("unused")
object CookieBridge {
    fun getCookie(url: String): String = Http.cookies(url).joinToString("; ") { "${it.name}=${it.value}" }
    fun getKey(url: String, key: String): String = Http.cookie(url, key).orEmpty()
    fun setCookie(url: String, cookie: String?) = Http.setCookies(url, cookie.orEmpty())
    fun replaceCookie(url: String, cookie: String?) = setCookie(url, cookie)
    fun removeCookie(url: String) = Http.clearCookies(url)
}

/** 脚本里的 cache 对象，只存在内存里 */
@Suppress("unused")
object CacheBridge {
    private val map = object : LinkedHashMap<String, String>(64, 0.75f, true) { override fun removeEldestEntry(e: Map.Entry<String, String>) = size > 200 }
    fun get(k: String): String? = synchronized(map) { map[k] }
    fun put(k: String, v: Any?) { synchronized(map) { map[k] = Rules.text(v).take(1 shl 20) } }
    fun put(k: String, v: Any?, seconds: Int) = put(k, v)
    fun delete(k: String) { synchronized(map) { map.remove(k) } }
    fun getFromMemory(k: String) = get(k)
    fun putMemory(k: String, v: Any?) = put(k, v)
    fun deleteMemory(k: String) = delete(k)
}

/** 脚本里的 org.jsoup.Jsoup，只提供解析，不能联网或读文件 */
@Suppress("unused")
object JsoupBridge {
    fun parse(html: String): Document = Jsoup.parse(html)
    fun parse(html: String, base: String): Document = Jsoup.parse(html, base)
    fun parseBodyFragment(html: String): Document = Jsoup.parseBodyFragment(html)
}
