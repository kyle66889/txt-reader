package app.tingshu.reader.web

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** 书源脚本在登录表单里能让界面做的事。都在后台线程里调用 */
interface LoginScreen {
    fun say(text: String)
    /** 在应用内打开网页。[wait] 时等用户回来，返回用户是否点了“完成” */
    fun browse(url: String, title: String, wait: Boolean): Boolean
    /** 让用户看图填验证码；用户取消时返回 null */
    fun captcha(image: ByteArray): String?
    fun reload()
    fun fill(values: Map<String, String>)
    fun copy(text: String)
    /** 用别的应用打开，要先问过用户 */
    fun open(url: String)
}

/** 一次打开的登录表单，记下脚本访问过哪些网站 */
internal class LoginSession(val screen: LoginScreen) { val sites: MutableSet<String> = java.util.Collections.synchronizedSet(LinkedHashSet()) }

/** 表单里的一行：输入框、选项、按钮或说明 */
class LoginField(val name: String, val type: Type, val label: String, val hint: String, val initial: String, val options: List<String>, val action: String, val variable: String, /** 占一行的几分之几；0 表示没有写 */ val basis: Float, val wrap: Boolean) {
    enum class Type { TEXT, PASSWORD, SELECT, BUTTON, LABEL }
    val input get() = type != Type.BUTTON && type != Type.LABEL
}

/** 书源自带的登录（或设置）表单：界面由 loginUi 描述，按钮和“登录”执行 loginUrl 里的脚本 */
class LoginForm internal constructor(val source: BookSource, private val screen: LoginScreen, fetch: (Request, Int, Boolean) -> Response) {
    constructor(source: BookSource, screen: LoginScreen) : this(source, screen, Http::fetch)

    private val session = LoginSession(screen)
    private val client = SourceClient(source, 15_000, session, fetch)
    private val data = SourceData.of(source.key)
    private val script = source.string("loginUrl").orEmpty().trim().let { if (it.startsWith("http", true) && !it.contains('\n')) "" else unwrap(it) }
    var fields: List<LoginField> = emptyList()
        private set

    /** 用户填过的内容；没填过的用书源写的默认值 */
    fun values(): Map<String, String> = saved().let { s -> fields.filter { it.input }.associate { it.name to (s[it.name] ?: it.initial) } }
    private fun saved(): Map<String, String> = data[SourceData.ACCOUNT]?.let { Request.headers(it) }.orEmpty()

    /** 生成表单。有的书源用脚本生成，可能要联网 */
    fun load(): List<LoginField> {
        val ui = source.string("loginUi").orEmpty().trim()
        val text = if (ui.startsWith("@js:", true) || ui.startsWith("<js>", true)) Rules.text(run(unwrap(ui), saved())) else ui
        val rows = array(text) ?: array(Rules.text(run("JSON.stringify($text)", saved()))) ?: throw RuleException("这个书源的登录表单写得不对")
        val list = (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }.filter { it.optString("name").isNotBlank() || it.optString("viewName").isNotBlank() }.take(200)
        val labels = labels(list.map { it.optString("viewName") })
        fields = list.mapIndexed { i, o ->
            val name = o.optString("name")
            val style = o.optJSONObject("style")
            LoginField(name, when (o.optString("type").lowercase()) {
                "password" -> LoginField.Type.PASSWORD
                "button" -> LoginField.Type.BUTTON
                "select", "toggle" -> LoginField.Type.SELECT
                "label", "title" -> LoginField.Type.LABEL
                else -> LoginField.Type.TEXT
            }, labels[i] ?: name.trim(), o.optString("hint").ifEmpty { o.optString("placeholder") }, o.optString("default").ifEmpty { o.optString("value") },
                o.optJSONArray("chars")?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty(), o.optString("action").trim(), o.optString("variable"),
                style?.optDouble("layout_flexBasisPercent", 0.0)?.toFloat()?.takeIf { it > 0 } ?: 0f, style?.optBoolean("layout_wrapBefore") == true)
        }
        return fields
    }

    /** 有的表单键名不加引号、用单引号，宽松地解析 */
    private fun array(s: String): JSONArray? = runCatching { JSONTokener(s).nextValue().let { it as? JSONArray ?: (it as? JSONObject)?.let { o -> JSONArray().put(o) } } }.getOrNull()?.takeIf { a -> (0 until a.length()).any { a.optJSONObject(it) != null } }

    /** viewName 是一段脚本，算出来的才是显示的名字；算不出来就用 name */
    private fun labels(codes: List<String>): List<String?> {
        if (codes.all { it.isBlank() }) return codes.map { null }
        val each = codes.joinToString(",") { c -> if (c.isBlank()) "null" else "(function () { try { var v = eval(${JSONObject.quote(c)}); return v == null ? null : String(v) } catch (e) { return null } }).call(this)" }
        val a = runCatching { JSONArray(Rules.text(run("JSON.stringify([$each])", saved()))) }.getOrNull()
        return codes.indices.map { i -> a?.takeIf { !it.isNull(i) }?.optString(i)?.trim()?.ifEmpty { null } }
    }

    /** 保存填的内容，再运行书源的登录脚本 */
    fun submit(values: Map<String, String>) {
        val before = values()
        act(values) {
            fields.filter { it.input && it.action.isNotEmpty() && values[it.name] != before[it.name] }.forEach { run(call(it, values), values) }
            val out = if (script.isEmpty()) null else run("if (typeof login == 'function') login.apply(this)", values)
            (out as? String)?.takeIf { s -> s.any { it > '\u2000' } }?.let { screen.say(it) }
        }
    }

    /** 按了某个按钮。填的内容先存好，脚本才读得到 */
    fun press(f: LoginField, values: Map<String, String>) {
        if (f.action.isEmpty()) return
        act(values) { if (f.action.startsWith("http", true)) screen.browse(f.action, f.label, false) else run(call(f, values), values) }
    }

    private fun call(f: LoginField, values: Map<String, String>) = (if (f.variable.matches(Regex("[A-Za-z_$][\\w$]*"))) "var ${f.variable} = ${JSONObject.quote(values[f.name].orEmpty())};\n" else "") + f.action

    private fun act(values: Map<String, String>, what: () -> Unit) {
        // 只选了线路之类的不算登录
        val filled = fields.any { (it.type == LoginField.Type.TEXT || it.type == LoginField.Type.PASSWORD) && !values[it.name].isNullOrBlank() }
        if (fields.any { it.input }) data[SourceData.ACCOUNT] = if (values.values.any { it.isNotBlank() }) JSONObject(values).toString() else null
        // 用户现在要用这个书源登录这个网站，即使以前是给别的书源登录的
        if (filled && Browser.locked(source.base, source.key)) Browser.keep(source.base, source.key)
        try { what() } finally {
            // 登录得到的 cookie 存下来，重启后还在；并且只给这个书源用
            if (filled) synchronized(session.sites) { session.sites.toList() }.forEach { Browser.adopt(it, source.key) }
        }
        // 脚本可能改了或清掉了保存的内容
        values().let { if (it != values) screen.fill(it) }
    }

    /** 清掉这个书源保存的账号和登录状态 */
    fun forget() {
        data[SourceData.ACCOUNT] = null; data[SourceData.HEADER] = null
        if (!Browser.locked(source.base, source.key)) Browser.forget(source.base)
    }

    private fun run(code: String, values: Map<String, String>): Any? = client.run("$script\n;$code", values)

    private fun unwrap(s: String) = if (s.startsWith("@js:", true)) s.drop(4) else if (s.startsWith("<js>", true)) s.drop(4).let { b -> b.lastIndexOf("</js>", ignoreCase = true).let { if (it >= 0) b.removeRange(it, minOf(it + 5, b.length)) else b } } else s
}
