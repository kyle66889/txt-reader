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
class Js internal constructor(private val lib: String?, private val send: (Request, Boolean) -> Response, private val headers: () -> Map<String, String>, private val owner: String, private val session: LoginSession? = null) {
    private var scope: ScriptableObject? = null

    @Synchronized fun eval(code: String, input: Any?, rules: Rules): Any? {
        val cx = factory.enterContext()
        try {
            // 规则里的脚本会互相嵌套调用，时限从最外层算起
            if (cx.getThreadLocal(DEADLINE) == null) cx.putThreadLocal(DEADLINE, System.currentTimeMillis() + limit)
            val root = scope ?: cx.initSafeStandardObjects().also { s ->
                packages(cx, s)
                cx.evaluateString(s, PRELUDE, "prelude", 1, null)
                libraries().forEach { cx.evaluateString(s, it, "jsLib", 1, null) }
                scope = s
            }
            // 每次运行用新的作用域，变量不会互相影响
            val s = cx.newObject(root).apply { prototype = root; parentScope = null }
            fun put(k: String, v: Any?) = ScriptableObject.putProperty(s, k, toJs(cx, s, v))
            for ((k, v) in rules.scope.bindings) put(k, v)
            put("cookie", CookieBridge(owner, session))
            put("cache", CacheBridge(owner, session != null))
            put("result", if (input is Map<*, *>) map(input, s) else input)
            put("baseUrl", rules.baseUrl)
            ScriptableObject.putProperty(s, "java", Context.javaToJS(JavaBridge(rules, input, send, headers, s, owner, session), s))
            for (k in listOf("book", "chapter")) (ScriptableObject.getProperty(s, k) as? NativeObject)?.let { ScriptableObject.callMethod(cx, root, "__variables", arrayOf(it, ScriptableObject.getProperty(s, "java"))) }
            val out = try { cx.evaluateString(s, code, "rule", 1, null) } catch (e: EvaluatorException) {
                // 有的规则直接写 return，放进函数里再试；还是不行就报原来的错
                if (!RETURN.containsMatchIn(code)) throw e
                try { cx.evaluateString(s, "(function(){$code\n}).call(this)", "rule", 1, null) } catch (again: EvaluatorException) { throw e }
            }
            return fromJs(cx, s, out)
        } catch (e: WrappedException) {
            throw e.wrappedException
        } catch (e: JavaScriptException) {
            // 书源作者写给用户看的话，例如“请先填写账号”
            val v = e.value
            throw ScriptMessage(Context.toString(if (v is Scriptable) ScriptableObject.getProperty(v, "message").takeIf { it is CharSequence } ?: v else v).take(300))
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

    /** jsLib 可以是脚本，也可以是 {"名字": "网址"}，后一种要先下载公共库 */
    private fun libraries(): List<String> {
        val t = lib?.trim().orEmpty()
        if (t.isEmpty()) return emptyList()
        val o = (if (t.startsWith("{")) runCatching { JSONObject(t) }.getOrNull() else null) ?: return listOf(t)
        return o.keys().asSequence().map { o.optString(it) }.filter { it.startsWith("http", true) }.map { u -> downloaded[u] ?: send(Request(u), true).body().also { if (!it.trimStart().startsWith("<")) downloaded[u] = it } }.toList()
    }

    /** Packages.… 和 JavaImporter 能用到的类：只有 [CLASSES] 里这些计算用的，没有文件、网络、反射、线程 */
    private fun packages(cx: Context, root: ScriptableObject) {
        val top = cx.newObject(root)
        for ((name, target) in CLASSES) {
            val path = name.split(".")
            var at = top
            for (p in path.dropLast(1)) at = ScriptableObject.getProperty(at, p) as? Scriptable ?: cx.newObject(root).also { ScriptableObject.putProperty(at, p, it) }
            ScriptableObject.putProperty(at, path.last(), if (target is Class<*>) NativeJavaClass(root, target) else Context.javaToJS(target, root))
        }
        ScriptableObject.putProperty(root, "Packages", top)
        ScriptableObject.putProperty(root, "org", ScriptableObject.getProperty(top, "org"))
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
        private val downloaded = ConcurrentHashMap<String, String>()
        internal fun extend(ms: Long) { Context.getCurrentContext()?.let { cx -> (cx.getThreadLocal(DEADLINE) as? Long)?.let { cx.putThreadLocal(DEADLINE, it + ms) } } }
        private val factory = object : ContextFactory() {
            override fun makeContext(): Context = super.makeContext().apply {
                optimizationLevel = -1 // Android 上不能生成字节码
                languageVersion = Context.VERSION_ES6
                setClassShutter(shutter)
                wrapFactory.isJavaPrimitiveWrap = false
                instructionObserverThreshold = 20_000
                maximumInterpreterStackDepth = 3_000 // 解释模式下递归占的是堆内存，不限制会把内存吃光
            }
            override fun observeInstructionCount(cx: Context, n: Int) { if (Thread.currentThread().isInterrupted || System.currentTimeMillis() > (cx.getThreadLocal(DEADLINE) as? Long ?: Long.MAX_VALUE)) throw TimeUp() }
        }
        private val RETURN = Regex("\\breturn\\b")
        /** book、chapter 的 getVariable / putVariable 和 java.get / java.put 存在同一处 */
        /** 脚本里既能写 map.get("账号")，也能写 map["账号"] */
        internal fun map(m: Map<*, *>, top: Scriptable = ScriptRuntime.getTopCallScope(Context.getCurrentContext())): Any {
            val cx = Context.getCurrentContext()
            val o = cx.newObject(top)
            for ((k, v) in m) ScriptableObject.putProperty(o, k.toString(), v?.toString())
            return ScriptableObject.callMethod(cx, top, "__map", arrayOf(o))
        }
        private const val PRELUDE = "function __map(o) { function def(k, f) { Object.defineProperty(o, k, { value: f, enumerable: false, writable: true, configurable: true }) }" +
            "def('get', function (k) { return Object.prototype.hasOwnProperty.call(this, k) ? this[k] : null }); def('put', function (k, v) { this[k] = v }); def('remove', function (k) { delete this[k] });" +
            "def('containsKey', function (k) { return Object.prototype.hasOwnProperty.call(this, k) }); def('size', function () { return Object.keys(this).length }); def('isEmpty', function () { return Object.keys(this).length == 0 });" +
            "def('toString', function () { var t = this; return '{' + Object.keys(t).map(function (k) { return k + '=' + t[k] }).join(', ') + '}' });" +
            "def(Symbol.iterator, function () { var t = this; return Object.keys(t).map(function (k) { return [k, t[k]] })[Symbol.iterator]() }); return o }" +
            "[['size', function () { return this.length }], ['get', function (i) { return this[i] }], ['toArray', function () { return this }], ['isEmpty', function () { return this.length == 0 }]]" +
            ".forEach(function (p) { Object.defineProperty(Array.prototype, p[0], { value: p[1], enumerable: false }) });" +
            "function JavaImporter() { var o = {}; o.importPackage = function () { for (var i = 0; i < arguments.length; i++) for (var k in arguments[i]) o[k] = arguments[i][k] };" +
            "o.importClass = function () { for (var i = 0; i < arguments.length; i++) o[__name(arguments[i], Packages)] = arguments[i] };" +
            "for (var i = 0; i < arguments.length; i++) if (arguments[i]) __name(arguments[i], Packages) ? o.importClass(arguments[i]) : o.importPackage(arguments[i]); return o }" +
            "function __name(c, p) { for (var k in p) { if (p[k] === c) return /^[A-Z]/.test(k) ? k : null; if (!/^[A-Z]/.test(k)) { var n = __name(c, p[k]); if (n) return n } } return null }" +
            "function __variables(o, java) { o.getVariable = function (k) { return k == null ? '' : java.get(String(k)) }; o.putVariable = function (k, v) { return java.put(String(k), v) } }"
        private val open = listOf(JavaBridge::class, ScriptResponse::class, SourceBridge::class, CookieBridge::class, CacheBridge::class, JsoupBridge::class, SymmetricCrypto::class, ThreadBridge::class, DigestBridge::class, DigestBridge.Companion::class, ZipBridge::class, TextBridge::class, KeyBridge::class, KeyBridge.Companion::class).mapTo(HashSet()) { it.java.name }
        private val CLASSES: Map<String, Any> = mapOf(
            "org.jsoup.Jsoup" to JsoupBridge, "org.jsoup.nodes.Document" to Document::class.java, "org.jsoup.nodes.Element" to Element::class.java, "org.jsoup.nodes.TextNode" to org.jsoup.nodes.TextNode::class.java,
            "org.jsoup.select.Elements" to Elements::class.java, "org.jsoup.parser.Parser" to TextBridge,
            "java.lang.String" to String::class.java as Any, "java.lang.StringBuilder" to StringBuilder::class.java, "java.lang.Integer" to Class.forName("java.lang.Integer"), "java.lang.Long" to Class.forName("java.lang.Long"), "java.lang.Thread" to ThreadBridge,
            "java.util.Arrays" to java.util.Arrays::class.java, "java.util.ArrayList" to java.util.ArrayList::class.java, "java.util.HashMap" to java.util.HashMap::class.java,
            "java.util.Base64" to java.util.Base64::class.java, "java.util.UUID" to UUID::class.java, "java.math.BigInteger" to java.math.BigInteger::class.java,
            "java.net.URLEncoder" to URLEncoder::class.java, "java.net.URLDecoder" to java.net.URLDecoder::class.java, "java.nio.charset.Charset" to TextBridge,
            "java.io.ByteArrayOutputStream" to java.io.ByteArrayOutputStream::class.java, "java.io.ByteArrayInputStream" to java.io.ByteArrayInputStream::class.java,
            "java.util.zip.GZIPInputStream" to java.util.zip.GZIPInputStream::class.java, "java.util.zip.Inflater" to java.util.zip.Inflater::class.java,
            "java.security.MessageDigest" to DigestBridge.Companion, "android.util.Base64" to Base64::class.java, "android.text.TextUtils" to TextBridge,
            "javax.crypto.Cipher" to javax.crypto.Cipher::class.java, "javax.crypto.spec.SecretKeySpec" to javax.crypto.spec.SecretKeySpec::class.java,
            "javax.crypto.SecretKeyFactory" to KeyBridge.Companion, "javax.crypto.spec.DESKeySpec" to javax.crypto.spec.DESKeySpec::class.java, "javax.crypto.spec.DESedeKeySpec" to javax.crypto.spec.DESedeKeySpec::class.java,
            "javax.crypto.spec.IvParameterSpec" to javax.crypto.spec.IvParameterSpec::class.java, "javax.crypto.spec.GCMParameterSpec" to javax.crypto.spec.GCMParameterSpec::class.java,
            "cn.hutool.core.util.ZipUtil" to ZipBridge, "io.legado.app.help.http.StrResponse" to ScriptResponse::class.java, "cn.hutool.crypto.digest.DigestUtil" to DigestBridge.Companion,
        )
        private val plain = CLASSES.values.mapNotNullTo(HashSet()) { (it as? Class<*>)?.name } + listOf("java.util.Base64\$Encoder", "java.util.Base64\$Decoder", "java.util.Arrays\$ArrayList")
        private val shutter = ClassShutter { n -> n in open || n in plain || n == "java.lang.Object" || n.startsWith("org.jsoup.nodes.") || n.startsWith("org.jsoup.select.") }
    }
}

/** 脚本里 java.get / java.post / java.connect 的返回值 */
@Suppress("unused")
class ScriptResponse internal constructor(internal val r: Response, private val owner: String, private val ms: Long = 0) {
    constructor(url: String?, body: String?) : this(Response(url.orEmpty(), 200, emptyMap(), body.orEmpty()), "")
    /** 这个网站现在的 cookie */
    fun cookies(): Any = Js.map(if (Browser.locked(r.url, owner)) emptyMap<String, String>() else Http.siteCookies(r.url) + r.newCookies)
    fun callTime(): Int = ms.toInt()
    fun body(): String = r.body()
    fun url(): String = r.url
    fun code(): Int = r.code
    fun statusCode(): Int = r.code
    fun header(name: String): String? = r.header(name)
    fun headers(name: String): String? = r.header(name)
    fun cookie(name: String): String? = if (Browser.locked(r.url, owner)) null else Http.cookie(r.url, name)
    fun headers(): Any = Context.getCurrentContext().let { cx -> cx.newObject(ScriptRuntime.getTopCallScope(cx)).also { o -> for ((k, v) in r.headers) for (n in setOf(k, k.lowercase())) ScriptableObject.putProperty(o, n, v) } }
    fun raw() = this
    fun request() = this
    override fun toString() = r.body()
}

/** 脚本里的 java 对象，方法名沿用 Legado 书源的约定 */
@Suppress("unused", "FunctionName")
class JavaBridge internal constructor(private var rules: Rules, private var content: Any?, private val send: (Request, Boolean) -> Response, private val headers: () -> Map<String, String>, private val scope: Scriptable, private val owner: String, private val session: LoginSession?) {
    private fun request(url: Any?) = Request.parse(Rules.resolve(rules.baseUrl, Rules.text(url)), headers())
    private fun map(h: Any?): Map<String, String> = (h as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value.toString() } ?: emptyMap()

    fun ajax(url: Any?): String = send(request((url as? List<*>)?.firstOrNull() ?: url), true).body()
    fun connect(url: String) = ScriptResponse(send(request(url), true), owner)
    fun get(url: String, h: Any?) = ScriptResponse(send(Request(Request.encode(url, null), headers = map(h)), false), owner)
    fun post(url: String, body: String, h: Any?) = ScriptResponse(send(Request(Request.encode(url, null), "POST", map(h), body), false), owner)
    fun get(url: String, h: Any?, timeout: Any?) = get(url, h)
    fun post(url: String, body: String, h: Any?, timeout: Any?) = post(url, body, h)
    fun connect(url: String, h: Any?) = ScriptResponse(send(request(url).with(map(h as? Map<*, *> ?: Request.headers(text(h)))), true), owner)
    fun connect(url: String, h: Any?, timeout: Any?) = connect(url, h)

    /** 登录表单里存的东西，以后搜索、阅读的规则也要读得到 */
    fun get(key: String): String = (if (session == null) rules.scope.vars[key] else null) ?: source.get(key)
    fun put(key: String, value: Any?): String = if (session != null) source.put(key, value) else Rules.text(value).also { rules.scope.vars[key] = it }
    private val source get() = rules.scope.bindings["source"] as? SourceBridge ?: throw RuleException("没有书源")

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
    fun base64Decode(s: String): String = String(Crypto.unbase64(s))
    fun md5Encode(s: String): String = MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
    fun md5Encode16(s: String): String = md5Encode(s).substring(8, 24)
    fun encodeURI(s: String): String = URLEncoder.encode(s, "UTF-8")
    fun encodeURI(s: String, enc: String): String = URLEncoder.encode(s, enc)
    fun base64Decode(s: String, charset: String): String = String(Crypto.unbase64(s), charset(charset))
    fun base64Decode(s: String, flags: Int): String = String(Base64.decode(s, flags))
    fun timeFormat(ms: Double): String = SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.CHINA).format(Date(ms.toLong()))
    fun htmlFormat(s: String): String = WebText.plain(s)
    fun timeFormatUTC(ms: Double, format: String, offset: Int): String = SimpleDateFormat(format, Locale.CHINA).apply { timeZone = java.util.SimpleTimeZone(offset, "UTC") }.format(Date(ms.toLong()))
    fun hexDecodeToString(s: String): String = String(Crypto.unhex(s))
    fun hexDecodeToByteArray(s: String): ByteArray = Crypto.unhex(s)
    fun hexEncodeToString(s: String): String = Crypto.hex(s.toByteArray())
    fun base64DecodeToByteArray(s: String): ByteArray = Crypto.unbase64(s)
    fun base64DecodeToByteArray(s: String, flags: Int): ByteArray = Base64.decode(s, flags)
    fun strToBytes(s: String): ByteArray = s.toByteArray()
    fun strToBytes(s: String, charset: String): ByteArray = s.toByteArray(charset(charset))
    fun bytesToStr(b: Any?): String = String(Crypto.bytes(b))
    fun bytesToStr(b: Any?, charset: String): String = String(Crypto.bytes(b), charset(charset))

    fun createSymmetricCrypto(transformation: String, key: Any?, iv: Any?) = SymmetricCrypto(transformation, Crypto.bytes(key), iv?.let { Crypto.bytes(it) })
    fun createSymmetricCrypto(transformation: String, key: Any?) = createSymmetricCrypto(transformation, key, null)
    fun aesDecodeToString(s: String, key: String, t: String, iv: String): String = createSymmetricCrypto(t, key, iv).decryptStr(s)
    fun aesDecodeToByteArray(s: String, key: String, t: String, iv: String): ByteArray = createSymmetricCrypto(t, key, iv).decrypt(s)
    fun aesBase64DecodeToString(s: String, key: String, t: String, iv: String): String = createSymmetricCrypto(t, key, iv).decryptStr(Crypto.unbase64(s))
    fun aesBase64DecodeToByteArray(s: String, key: String, t: String, iv: String): ByteArray = createSymmetricCrypto(t, key, iv).decrypt(Crypto.unbase64(s))
    fun aesEncodeToString(s: String, key: String, t: String, iv: String): String = String(createSymmetricCrypto(t, key, iv).encrypt(s))
    fun aesEncodeToBase64String(s: String, key: String, t: String, iv: String): String = createSymmetricCrypto(t, key, iv).encryptBase64(s)
    fun desDecodeToString(s: String, key: String, t: String, iv: String): String = aesDecodeToString(s, key, t, iv)
    fun desBase64DecodeToString(s: String, key: String, t: String, iv: String): String = aesBase64DecodeToString(s, key, t, iv)
    fun desEncodeToBase64String(s: String, key: String, t: String, iv: String): String = aesEncodeToBase64String(s, key, t, iv)
    fun tripleDESEncodeBase64Str(s: String, key: String, mode: String, padding: String, iv: String): String = createSymmetricCrypto("DESede/$mode/$padding", key, iv).encryptBase64(s)
    fun tripleDESDecodeStr(s: String, key: String, mode: String, padding: String, iv: String): String = createSymmetricCrypto("DESede/$mode/$padding", key, iv).decryptStr(s)
    fun digestHex(s: String, algorithm: String): String = Crypto.hex(Crypto.digest(s, algorithm))
    fun digestBase64Str(s: String, algorithm: String): String = Crypto.base64(Crypto.digest(s, algorithm))
    fun HMacHex(s: String, algorithm: String, key: String): String = Crypto.hex(Crypto.hmac(s, algorithm, key))
    fun HMacBase64(s: String, algorithm: String, key: String): String = Crypto.base64(Crypto.hmac(s, algorithm, key))

    fun toURL(url: String): Any = toURL(url, null)
    fun toURL(url: String, base: String?): Any = java.net.URL(Rules.resolve(base ?: rules.baseUrl, url)).let { u ->
        val cx = Context.getCurrentContext()
        cx.newObject(scope).also { o ->
            fun set(k: String, v: Any?) = ScriptableObject.putProperty(o, k, v)
            set("href", u.toString()); set("protocol", u.protocol + ":"); set("host", u.authority); set("hostname", u.host); set("origin", "${u.protocol}://${u.authority}"); set("pathname", u.path); set("search", u.query?.let { "?$it" }.orEmpty())
            set("searchParams", cx.newObject(scope).also { q -> u.query?.split("&")?.forEach { p -> ScriptableObject.putProperty(q, p.substringBefore("="), java.net.URLDecoder.decode(p.substringAfter("=", ""), "UTF-8")) } })
        }
    }
    fun getCookie(url: String): String = CookieBridge(owner).getCookie(url)
    fun getCookie(url: String, key: String?): String = if (key == null) getCookie(url) else CookieBridge(owner).getKey(url, key)
    fun urlEncode(s: String): String = encodeURI(s)
    fun toNumChapter(s: String?): String? = s?.let { ChineseNumber.inTitle(it) }
    fun t2s(s: String): String = convert("Traditional-Simplified", s)
    fun s2t(s: String): String = convert("Simplified-Traditional", s)
    private fun convert(id: String, s: String) = if (android.os.Build.VERSION.SDK_INT >= 29) android.icu.text.Transliterator.getInstance(id).transliterate(s) else s
    fun ajaxAll(urls: Any?): Any = Context.getCurrentContext().newArray(scope, (urls as? List<*>).orEmpty().map { Context.javaToJS(connect(Rules.text(it)), scope) }.toTypedArray())
    fun ajaxAll(urls: Any?, skip: Any?): Any = ajaxAll(urls)
    /** 测速：连不上的也要有结果，不能让整个脚本停下 */
    fun ajaxTestAll(urls: Any?, timeout: Any?): Any = Context.getCurrentContext().newArray(scope, (urls as? List<*>).orEmpty().map { u ->
        val t = System.currentTimeMillis()
        val r = try { send(request(u), true) } catch (e: HttpException) { Response(Rules.text(u), e.code, emptyMap(), "") } catch (e: Exception) { null }
        Context.javaToJS(ScriptResponse(r ?: Response(Rules.text(u), 0, emptyMap(), e(t)), owner, if (r == null) -1 else System.currentTimeMillis() - t), scope)
    }.toTypedArray())
    fun ajaxTestAll(urls: Any?, timeout: Any?, skip: Any?): Any = ajaxTestAll(urls, timeout)
    private fun e(t: Long) = "连不上（${System.currentTimeMillis() - t} 毫秒）"
    fun head(url: String, h: Any?) = ScriptResponse(send(Request(Request.encode(url, null), "HEAD", map(h)), false), owner)
    fun getWebViewUA(): String = Http.AGENT
    fun getSource(): Any? = rules.scope.bindings["source"]
    fun webView(html: Any?, url: Any?, js: Any?): String = browse(html, url, js, null)
    fun webView(html: Any?, url: Any?, js: Any?, cache: Boolean): String = browse(html, url, js, null)
    fun webViewGetSource(html: Any?, url: Any?, js: Any?, regex: String): String = browse(html, url, js, regex)
    private fun text(v: Any?) = unwrap(v)?.takeIf { it !is Undefined }?.toString()?.takeIf { it.isNotBlank() }
    private fun browse(html: Any?, url: Any?, js: Any?, regex: String?): String {
        val q = text(url)?.let { request(it) } ?: Request(rules.baseUrl.substringBefore(","), headers = headers())
        val start = System.currentTimeMillis()
        // 等网页打开的时间不算在脚本的运行时限里
        q.owner = owner
        try { return Browser.load(q, text(html), text(js), regex?.let { Regex(it) }).html } finally { Js.extend(System.currentTimeMillis() - start) }
    }
    /** 验证和登录只能由用户自己做：先停下来提示，用户打开网站完成后再重试 */
    fun startBrowser(url: Any?, title: Any?): Any? = browse(url, title, false)
    fun startBrowser(url: Any?, title: Any?, html: Any?): Any? = browse(url, title, false)
    fun startBrowserAwait(url: Any?, title: Any?): Any? = startBrowserAwait(url, title, true)
    fun startBrowserAwait(url: Any?, title: Any?, refetch: Any?): Any? {
        val u = browse(url, title, true)
        return ScriptResponse(if (refetch == false) Response(u, 200, emptyMap(), "") else runCatching { send(request(u), true) }.getOrElse { Response(u, 200, emptyMap(), "") }, owner)
    }
    private fun browse(url: Any?, title: Any?, wait: Boolean): String {
        val u = text(url)?.let { Rules.resolve(rules.baseUrl, it) } ?: rules.baseUrl
        val s = session?.screen ?: throw VerifyException(u)
        if (!paused { s.browse(u, text(title).orEmpty(), wait) } && wait) throw ScriptMessage("网页里没有点“完成”，登录没有保存")
        return u
    }
    /** 等用户操作的时间不算在脚本的运行时限里 */
    private fun <T> paused(f: () -> T): T { val t = System.currentTimeMillis(); try { return f() } finally { Js.extend(System.currentTimeMillis() - t) } }
    fun getVerificationCode(url: Any?): String {
        val s = session?.screen ?: throw VerifyException(rules.baseUrl)
        val u = text(url).orEmpty()
        val image = (if (u.startsWith("data:", true)) runCatching { Crypto.unbase64(u.substringAfter(",")) }.getOrNull() else send(request(u).also { it.binary = true }, true).raw) ?: throw ScriptMessage("没有取到验证码图片")
        return paused { s.captcha(image) }?.trim()?.ifEmpty { null } ?: throw ScriptMessage("没有填验证码")
    }

    // ---- 只在登录表单里有用的 ----
    fun reLoginView(): Any? { session?.screen?.reload(); return null }
    fun reLoginView(v: Any?): Any? = reLoginView()
    fun reUiView(): Any? = reLoginView()
    fun reUiView(v: Any?): Any? = reLoginView()
    fun upLoginData() = Unit
    fun upLoginData(v: Any?) { (v as? Map<*, *>)?.let { m -> val add = m.entries.associate { it.key.toString() to Rules.text(it.value) }; source.merge(add) } }
    fun copyText(v: Any?) { session?.screen?.copy(Rules.text(v)) }
    fun openUrl(url: Any?): Any? { val u = text(url) ?: return null; session?.screen?.run { if (u.startsWith("http", true)) browse(u, "", false) else open(u) }; return null }
    fun openUrl(url: Any?, type: Any?): Any? = openUrl(url)
    fun openVideoPlayer(url: Any?, title: Any?) = toast("这个应用不能放视频")
    fun openVideoPlayer(url: Any?, title: Any?, full: Any?) = openVideoPlayer(url, title)
    fun refreshExplore() = Unit
    fun refreshBookInfo() = Unit
    fun refreshBookToc() = Unit
    fun refreshContent() = Unit
    fun getVariable(): String = source.getVariable()
    fun setVariable(v: Any?) = source.setVariable(v)
    fun putVariable(v: Any?) = source.setVariable(v)
    fun getKey(): String = source.getKey()
    fun getLoginInfo(): String? = source.getLoginInfo()
    fun getLoginInfoMap(): Any? = source.getLoginInfoMap()
    fun putLoginInfo(v: Any?) = source.putLoginInfo(v)
    fun getLoginHeader(): String? = source.getLoginHeader()
    fun putLoginHeader(v: Any?) = source.putLoginHeader(v)
    fun removeLoginHeader() = source.removeLoginHeader()
    fun getUserAgent(): String = Browser.agent(headers())
    fun removeCookie(url: String) = CookieBridge(owner, session).removeCookie(url)
    fun clearCookie(url: String) = removeCookie(url)

    // ---- loginCheckJs 里用的：刚才请求的网址，以及再请求一次 ----
    fun getRuleUrl(): String = Rules.text(rules.scope.bindings["ruleUrl"]).ifEmpty { rules.baseUrl }
    fun getUrl(): String = getRuleUrl()
    fun getHeaderMap(): Any = Js.map(headers())
    fun initUrl() = Unit
    fun getStrResponse(): Any = connect(getRuleUrl())
    fun getStrResponse(a: Any?, b: Any?): Any = getStrResponse()
    fun getStrResponse(a: Any?, b: Any?, c: Any?): Any = getStrResponse()
    fun getResponse(): Any = getStrResponse()
    fun randomUUID(): String = UUID.randomUUID().toString()
    fun log(v: Any?): Any? { Log.d("TingshuSource", Rules.text(v).take(300)); return v }
    fun toast(v: Any?) { log(v); session?.screen?.say(Rules.text(v)) }
    fun longToast(v: Any?) = toast(v)
}

/** 脚本里的 source 对象。应用不支持登录，和登录有关的一律返回空 */
@Suppress("unused")
class SourceBridge internal constructor(s: BookSource, private val headers: () -> Map<String, String> = { emptyMap() }) {
    @JvmField val bookSourceUrl: String = s.url
    @JvmField val bookSourceName: String = s.name
    @JvmField val bookSourceGroup: String = s.group
    @JvmField val bookSourceComment: String = s.string("bookSourceComment").orEmpty()
    @JvmField val header: String? = s.string("header")
    @JvmField val searchUrl: String = s.searchUrl
    @JvmField val lastUpdateTime: Double = s.updated.toDouble()
    @JvmField val variableComment: String = s.string("variableComment").orEmpty()
    @JvmField val loginUrl: String? = s.string("loginUrl")
    @JvmField val loginUi: String? = s.string("loginUi")
    private val data = SourceData.of(s.key)

    fun getKey(): String = bookSourceUrl
    fun getTag(): String = bookSourceName
    fun getVariable(): String = data[SourceData.VARIABLE].orEmpty()
    fun setVariable(v: Any?) { data[SourceData.VARIABLE] = Rules.text(v) }
    fun putVariable(v: Any?) = setVariable(v)
    fun get(k: String): String = data["v:$k"].orEmpty()
    fun put(k: String, v: Any?): String = Rules.text(v).also { data["v:$k"] = it }

    /** 用户在登录表单里填的内容 */
    fun getLoginInfo(): String? = data[SourceData.ACCOUNT]
    fun getLoginInfoMap(): Any? = Js.map(Request.headers(getLoginInfo()))
    fun putLoginInfo(v: Any?) { data[SourceData.ACCOUNT] = json(v) }
    fun putLoginInfoMap(v: Any?) = putLoginInfo(v)
    fun removeLoginInfo() { data[SourceData.ACCOUNT] = null }
    internal fun merge(m: Map<String, String>) = putLoginInfo(Request.headers(getLoginInfo()) + m)

    /** 登录之后要带在请求里的凭据 */
    fun getLoginHeader(): String? = data[SourceData.HEADER]
    fun getLoginHeaderMap(): Any? = Js.map(Request.headers(getLoginHeader()))
    fun putLoginHeader(v: Any?) { data[SourceData.HEADER] = json(v) }
    fun removeLoginHeader() { data[SourceData.HEADER] = null }
    private fun json(v: Any?) = (v as? Map<*, *>)?.let { m -> JSONObject(m.entries.associate { it.key.toString() to Rules.text(it.value) }).toString() } ?: Rules.text(v)

    fun getHeaderMap(): Any = Js.map(headers())
    fun getHeaderMap(login: Any?): Any = getHeaderMap()
    fun refreshJSLib() = Unit
    fun refreshExplore() = Unit
    fun getSource() = this
}

/** 脚本里的 cookie 对象，只管本应用搜书时收到的 cookie，退出应用就没了 */
@Suppress("unused")
class CookieBridge internal constructor(private val owner: String, private val session: LoginSession? = null) {
    private fun full(url: String) = if (url.startsWith("http", true)) url else "http://$url"
    private fun ok(url: String) = !Browser.locked(full(url), owner)
    fun getCookie(url: String): String = if (!ok(url)) "" else Http.siteCookies(url).entries.joinToString("; ") { "${it.key}=${it.value}" }
    fun getKey(url: String, key: String): String = if (ok(url)) Http.siteCookies(url)[key].orEmpty() else ""
    fun setCookie(url: String, cookie: String?) { if (ok(url)) { Http.setSiteCookies(url, cookie.orEmpty()); session?.sites?.add(full(url)) } }
    fun setWebCookie(url: String, cookie: String?) = setCookie(url, cookie)
    fun replaceCookie(url: String, cookie: String?) = setCookie(url, cookie)
    fun removeCookie(url: String) { if (ok(url)) if (session != null) Browser.forget(full(url)) else Http.clearSiteCookies(url) }
}
/** 每个书源各用各的。登录时存的（例如 token）要留到下次启动 */
class CacheBridge internal constructor(private val owner: String, private val keep: Boolean) {
    private val data = SourceData.of(owner)
    fun get(k: String): String? = synchronized(map) { map["$owner\n$k"] } ?: data["c:$k"]
    fun put(k: String, v: Any?) {
        val s = Rules.text(v).take(1 shl 20)
        synchronized(map) { map["$owner\n$k"] = s }
        if (keep || data["c:$k"] != null) data["c:$k"] = s
    }
    fun put(k: String, v: Any?, seconds: Any?) = put(k, v)
    fun delete(k: String) { synchronized(map) { map.remove("$owner\n$k") }; data["c:$k"] = null }
    fun getFromMemory(k: String) = get(k)
    fun putMemory(k: String, v: Any?) = put(k, v)
    fun deleteMemory(k: String) = delete(k)
    private companion object { val map = object : LinkedHashMap<String, String>(64, 0.75f, true) { override fun removeEldestEntry(e: Map.Entry<String, String>) = size > 200 } }
}

/** 脚本里的 org.jsoup.Jsoup，只提供解析，不能联网或读文件 */
@Suppress("unused")
object JsoupBridge {
    fun parse(html: String): Document = Jsoup.parse(html)
    fun parse(html: String, base: String): Document = Jsoup.parse(html, base)
    fun parseBodyFragment(html: String): Document = Jsoup.parseBodyFragment(html)
}

/** Packages 里不能直接放开的类，只提供其中安全的几个方法 */
@Suppress("unused")
object ThreadBridge { fun sleep(ms: Double) = Thread.sleep(ms.toLong().coerceIn(0, 5_000)) }

@Suppress("unused")
class DigestBridge private constructor(private val name: String) {
    private val out = java.io.ByteArrayOutputStream()
    fun update(v: Any?) = out.write(Crypto.bytes(v))
    fun digest(): ByteArray = Crypto.digest(out.toByteArray(), name).also { out.reset() }
    fun digest(v: Any?): ByteArray { update(v); return digest() }

    companion object {
        fun getInstance(name: String) = DigestBridge(name)
        fun md5Hex(v: Any?): String = Crypto.hex(Crypto.digest(v, "MD5"))
        fun sha256Hex(v: Any?): String = Crypto.hex(Crypto.digest(v, "SHA-256"))
        fun sha1Hex(v: Any?): String = Crypto.hex(Crypto.digest(v, "SHA-1"))
        fun md5(v: Any?): ByteArray = Crypto.digest(v, "MD5")
    }
}

@Suppress("unused")
class KeyBridge private constructor(private val name: String) {
    fun generateSecret(k: Any?) = javax.crypto.spec.SecretKeySpec(when (k) { is javax.crypto.spec.DESKeySpec -> k.key; is javax.crypto.spec.DESedeKeySpec -> k.key; is javax.crypto.spec.SecretKeySpec -> k.encoded; else -> throw RuleException("不认识的密钥") }, name)
    companion object { fun getInstance(name: String) = KeyBridge(name) }
}

@Suppress("unused")
object ZipBridge {
    fun unGzip(v: Any?): ByteArray = java.util.zip.GZIPInputStream(java.io.ByteArrayInputStream(Crypto.bytes(v))).use { i ->
        val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(8192)
        while (true) { val n = i.read(buf); if (n < 0) break; out.write(buf, 0, n); if (out.size() > 12 shl 20) throw RuleException("内容太大") }
        out.toByteArray()
    }
    fun unGzip(v: Any?, charset: String): String = String(unGzip(v), charset(charset))
}

@Suppress("unused")
object TextBridge {
    fun isEmpty(s: Any?): Boolean = s == null || s.toString().isEmpty()
    fun forName(name: String): String = name
    fun unescapeEntities(s: String, attribute: Boolean): String = org.jsoup.parser.Parser.unescapeEntities(s, attribute)
}
