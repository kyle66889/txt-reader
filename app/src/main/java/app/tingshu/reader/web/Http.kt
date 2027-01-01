package app.tingshu.reader.web

import app.tingshu.reader.core.TextDecoder
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.CookieManager
import java.net.CookiePolicy
import java.net.HttpCookie
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.charset.Charset

/** 一次请求的内容：Legado 的“网址,{选项}”写法解析后的结果 */
class Request(val url: String, val method: String = "GET", val headers: Map<String, String> = emptyMap(), val body: String? = null, val charset: String? = null,
    /** 要用浏览器打开；[js] 是网页打开后执行的脚本 */
    val browser: Boolean = false, val js: String? = null) {
    /** 发出请求的书源，决定能不能用上用户的登录状态 */
    internal var owner = ""
    /** 要图片等原始内容，不只是文字 */
    internal var binary = false
    internal fun with(h: Map<String, String>) = Request(url, method, headers + h, body, charset, browser, js)
    companion object {
        fun parse(raw: String, base: Map<String, String> = emptyMap()): Request {
            val m = Rules.OPTIONS.find(raw)
            val o = m?.let { runCatching { JSONObject(raw.substring(it.range.last + 1)) }.getOrNull() }
            val url = (if (o != null) raw.substring(0, m!!.range.first) else raw).trim()
            if (o == null) return Request(encode(url, null), headers = base)
            val cs = o.optString("charset").takeIf { it.isNotBlank() }
            val h = LinkedHashMap(base)
            headers(o.opt("headers")).let { h.putAll(it) }
            val body = o.opt("body")?.takeIf { it != JSONObject.NULL }?.toString()
            return Request(encode(url, cs), if (o.optString("method").equals("POST", true)) "POST" else "GET", h, body, cs, truthy(o.opt("webView")), o.optString("webJs").takeIf { it.isNotBlank() && it != "null" })
        }

        private fun truthy(v: Any?) = v != null && v != JSONObject.NULL && v != false && v.toString().let { it.isNotEmpty() && it != "false" && it != "0" }

        /** 请求头：JSON 对象或 JSON 字符串 */
        fun headers(v: Any?): Map<String, String> {
            val o = v as? JSONObject ?: (v as? String)?.let { s -> runCatching { JSONObject(s) }.getOrNull() } ?: return emptyMap()
            return o.keys().asSequence().associateWith { o.optString(it) }
        }

        private fun charset(name: String?): Charset = name?.takeIf { it != "escape" }?.let { runCatching { Charset.forName(it) }.getOrNull() } ?: Charsets.UTF_8

        /** 只编码不能直接出现在网址里的字符，已经编码过的保持原样 */
        fun encode(s: String, cs: String?): String {
            val sb = StringBuilder(s.length + 16)
            var i = 0
            while (i < s.length) {
                val n = if (Character.isHighSurrogate(s[i]) && i + 1 < s.length) 2 else 1
                val c = s[i]
                if (n == 1 && c.code in 33..126 && c !in "\"<>\\^`{|}") sb.append(c)
                else if (cs == "escape") s.substring(i, i + n).forEach { sb.append("%u%04X".format(it.code)) }
                else s.substring(i, i + n).toByteArray(charset(cs)).forEach { sb.append("%%%02X".format(it.toInt() and 255)) }
                i += n
            }
            return sb.toString()
        }
    }

    fun bodyBytes(): ByteArray? {
        val b = body ?: return null
        val t = b.trimStart()
        if (t.startsWith("{") || t.startsWith("[") || t.startsWith("<")) return b.toByteArray(charset(charset))
        return encode(b.replace(" ", "+"), charset).toByteArray(Charsets.US_ASCII)
    }

    fun contentType() = body?.trimStart()?.let { if (it.startsWith("{") || it.startsWith("[")) "application/json; charset=UTF-8" else "application/x-www-form-urlencoded" }
}

/** 服务器有响应但不是成功状态，和“连不上”区分开 */
class HttpException(val code: Int) : IOException("网站返回错误 $code")

class Response(val url: String, val code: Int, private val head: Map<String, List<String>>, private val text: String, internal val raw: ByteArray? = null) {
    fun body() = text
    internal val newCookies: Map<String, String> get() = head.entries.filter { (it.key as String?).equals("Set-Cookie", true) }.flatMap { it.value }.associate { it.substringBefore("=").trim() to it.substringBefore(";").substringAfter("=", "").trim() }.filterValues { it.isNotEmpty() }
    internal val headers: Map<String, String> get() = head.entries.filter { it.key as String? != null && it.value.isNotEmpty() }.associate { it.key to it.value.last() }
    fun header(name: String): String? = head.entries.firstOrNull { it.key.equals(name, true) }?.value?.lastOrNull()
}

object Http {
    const val AGENT = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
    private const val MAX = 12 shl 20
    private val cookies = CookieManager(null, CookiePolicy.ACCEPT_ALL)
    private val META = Regex("<meta[^>]+charset\\s*=\\s*[\"']?\\s*([\\w-]+)", RegexOption.IGNORE_CASE)

    fun cookies(url: String): List<HttpCookie> = runCatching { cookies.cookieStore.get(uri(url)) }.getOrDefault(emptyList())
    fun cookie(url: String, name: String): String? = cookies(url).firstOrNull { it.name == name }?.value
    fun clearCookies(url: String) { cookies(url).forEach { c -> runCatching { cookies.cookieStore.remove(uri(url), c) } } }
    fun clearAllCookies() { cookies.cookieStore.removeAll() }
    fun setCookies(url: String, list: String) = pairs(list).forEach { (name, value) ->
        cookies(url).filter { it.name == name }.forEach { c -> runCatching { cookies.cookieStore.remove(uri(url), c) } }
        runCatching { cookies.cookieStore.add(uri(url), HttpCookie(name, value).apply { path = "/"; version = 0 }) }
    }
    private fun pairs(list: String): Map<String, String> = list.split(";").filter { '=' in it }.associate { it.substringBefore("=").trim() to it.substringAfter("=").trim() }.filterKeys { it.isNotEmpty() }

    /** 书源脚本读写 cookie 时按整个网站算：在 www 上登录的，写 "example.com" 也要读得到 */
    private fun hosts(url: String): List<URI> = uri(url).let { u -> cookies.cookieStore.urIs.filter { it.host != u.host && Browser.same(it.toString(), u.toString()) } + u }
    fun siteCookies(url: String): Map<String, String> = runCatching { hosts(url).flatMap { cookies.cookieStore.get(it) + cookies.cookieStore.get(URI("https://${it.host}/")) }.associate { it.name to it.value } }.getOrDefault(emptyMap())
    fun clearSiteCookies(url: String, names: Set<String>? = null) { runCatching { for (u in hosts(url)) for (c in cookies.cookieStore.get(u) + cookies.cookieStore.get(URI("https://${u.host}/"))) if (names == null || c.name in names) cookies.cookieStore.remove(u, c) } }
    fun setSiteCookies(url: String, list: String) {
        val p = pairs(list)
        clearSiteCookies(url, p.keys)
        val site = Browser.site(uri(url).toString())
        for ((name, value) in p) runCatching { cookies.cookieStore.add(uri(url), HttpCookie(name, value).apply { path = "/"; version = 0; if (site.any { it.isLetter() } && '.' in site) domain = ".$site" }) }
    }
    private fun uri(url: String) = URI(url.substringBefore(",").trim().let { if (it.startsWith("http", true)) it else "http://$it" })

    /** 给用户看的原因 */
    fun reason(e: Throwable): String = when (e) {
        is RuleException, is HttpException -> e.message.orEmpty()
        is java.net.UnknownHostException -> "网站打不开，可能已经关闭，也可能是手机没有网"
        is java.net.SocketTimeoutException -> "网站太久没有响应"
        is javax.net.ssl.SSLException -> "网站的安全证书有问题"
        is java.net.SocketException -> "连接被断开"
        // 我们自己写的提示是中文，系统的是英文
        is IOException -> e.message?.takeIf { m -> m.any { it in '\u4e00'..'\u9fff' } } ?: "网络出错"
        else -> "出错了"
    }

    /** 让系统播放器带上和我们自己请求时一样的请求头 */
    fun playerHeaders(r: Request): Map<String, String> {
        val h = LinkedHashMap<String, String>()
        h["User-Agent"] = AGENT
        for ((k, v) in r.headers) if (!k.equals("Cookie", true) && !k.equals("Accept-Encoding", true) && !k.equals("proxy", true) && !k.equals("Host", true)) { h.keys.removeAll { it.equals(k, true) }; h[k] = v }
        val own = if (Browser.locked(r.url, r.owner)) emptyMap() else runCatching { cookies(r.url).associate { it.name to it.value } }.getOrDefault(emptyMap())
        (own + pairs(r.headers.entries.firstOrNull { it.key.equals("Cookie", true) }?.value.orEmpty())).let { if (it.isNotEmpty()) h["Cookie"] = it.entries.joinToString("; ") { (k, v) -> "$k=$v" } }
        return h
    }

    /** [into] 不为空时，成功的内容交给它边收边存，不放进内存 */
    fun fetch(r: Request, timeout: Int = 15_000, follow: Boolean = true, into: ((java.io.InputStream, String) -> Unit)? = null): Response {
        var url = r.url
        var method = r.method
        var body = r.bodyBytes()
        repeat(10) {
            if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) throw IOException("网址不正确：${url.take(80)}")
            val uri = runCatching { URI(url) }.getOrElse { throw IOException("网址不正确：${url.take(80)}") }
            if (uri.host.isNullOrEmpty()) throw IOException("网址不正确：${url.take(80)}")
            Browser.seed(url)
            val locked = Browser.locked(url, r.owner)
            val c = URL(url).openConnection() as HttpURLConnection
            try {
                c.connectTimeout = timeout; c.readTimeout = timeout
                c.instanceFollowRedirects = false // 自己跟随，才能跨 http/https 并保留 cookie
                c.requestMethod = method
                c.setRequestProperty("User-Agent", AGENT)
                c.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9")
                val own = if (locked) emptyList() else cookies.get(uri, emptyMap())["Cookie"].orEmpty()
                val set = r.headers.entries.firstOrNull { it.key.equals("Cookie", true) }?.value
                // 跳到别的网站时不能把登录凭据也带过去
                val away = !Browser.same(url, r.url)
                for ((k, v) in r.headers) if (!(away && k.equals("Authorization", true)) && !k.equals("Cookie", true) && !k.equals("Accept-Encoding", true) && !k.equals("proxy", true) && !k.equals("Host", true)) c.setRequestProperty(k, v)
                pairs((own + listOfNotNull(set.takeIf { !away })).joinToString(";")).let { if (it.isNotEmpty()) c.setRequestProperty("Cookie", it.entries.joinToString("; ") { (k, v) -> "$k=$v" }) }
                if (method == "POST") {
                    c.doOutput = true
                    if (r.headers.keys.none { it.equals("Content-Type", true) }) c.setRequestProperty("Content-Type", r.contentType() ?: "application/x-www-form-urlencoded")
                    c.outputStream.use { it.write(body ?: ByteArray(0)) }
                }
                val code = c.responseCode
                @Suppress("UNCHECKED_CAST") val head = c.headerFields.filterKeys { it != null } as Map<String, List<String>>
                if (!locked) runCatching { cookies.put(uri, head) }
                val to = c.getHeaderField("Location")
                if (follow && code in 300..399 && to != null) {
                    url = Request.encode(URL(URL(url), to).toString(), null)
                    if (code != 307 && code != 308) { method = "GET"; body = null }
                    return@repeat
                }
                if (into != null && code < 400) { c.inputStream.use { into(it, c.contentType.orEmpty()) }; return Response(url, code, head, "") }
                val bytes = (if (code >= 400) c.errorStream else c.inputStream)?.use { s ->
                    val out = ByteArrayOutputStream(); val buf = ByteArray(1 shl 14)
                    while (true) { val n = s.read(buf); if (n < 0) break; out.write(buf, 0, n); if (out.size() > MAX) throw IOException("网页太大") }
                    out.toByteArray()
                } ?: ByteArray(0)
                if (code >= 400) {
                    if (code == 403 || code == 503 || code == 429) if (c.getHeaderField("cf-mitigated") == "challenge" || Browser.challenge(String(bytes, Charsets.UTF_8))) throw VerifyException(url)
                    throw HttpException(code)
                }
                return if (r.binary) Response(url, code, head, "", bytes) else Response(url, code, head, decode(bytes, c.contentType, r.charset))
            } finally { c.disconnect() }
        }
        throw IOException("网站重定向次数太多")
    }

    private fun decode(b: ByteArray, type: String?, asked: String?): String {
        val name = asked?.takeIf { it != "escape" }
            ?: type?.let { Regex("charset=\"?([\\w-]+)", RegexOption.IGNORE_CASE).find(it)?.groupValues?.get(1) }
            ?: META.find(String(b, 0, minOf(b.size, 4096), Charsets.ISO_8859_1))?.groupValues?.get(1)
        // 国内网站写 gb2312 的，实际常含 GBK 字符
        val cs = name?.let { if (it.equals("gb2312", true) || it.equals("gbk", true)) "GB18030" else it }?.let { runCatching { Charset.forName(it) }.getOrNull() }
        return if (cs != null) String(b, cs).removePrefix("\uFEFF") else if (b.isEmpty()) "" else TextDecoder.decode(b)
    }
}
