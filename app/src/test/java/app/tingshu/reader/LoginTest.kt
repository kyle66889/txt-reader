package app.tingshu.reader

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import app.tingshu.reader.ui.*
import app.tingshu.reader.web.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowAlertDialog
import java.io.File
import javax.crypto.spec.SecretKeySpec

/** 书源自带的登录、设置表单 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w400dp-h860dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class LoginTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val main get() = shadowOf(Looper.getMainLooper())
    private val site = MockSite()
    private val sources get() = SourceStore.get(app)
    private val realKey = Vault.key

    @Before fun setUp() {
        SourceStore::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        Vault.key = { SecretKeySpec(ByteArray(32) { 7 }, "AES") }
        restart()
    }
    @After fun tearDown() { Browser.clearLogins(); site.close(); Vault.key = realKey }

    /** 相当于应用重新启动：内存里的都没了 */
    private fun restart() { Browser::class.java.getDeclaredField("app").apply { isAccessible = true }.set(null, null); Http.clearAllCookies(); Browser.init(app) }

    private class Screen(val code: String? = "7k2p", val done: Boolean = true) : LoginScreen {
        val said = ArrayList<String>(); var reloads = 0; var filled: Map<String, String>? = null; val pages = ArrayList<String>()
        override fun say(text: String) { said.add(text) }
        override fun browse(url: String, title: String, wait: Boolean) = done.also { pages.add(url) }
        override fun captcha(image: ByteArray): String? { assertEquals("PNG", String(image, 1, 3)); return code }
        override fun reload() { reloads++ }
        override fun fill(values: Map<String, String>) { filled = values }
        override fun copy(text: String) { said.add("复制$text") }
        override fun open(url: String) { said.add("打开$url") }
    }

    private val login = """
        function login() {
            var info = source.getLoginInfoMap();
            if (!info.get('账号') || !info['密码']) throw new Error('请先填写账号和密码');
            var code = java.getVerificationCode('/code.png');
            var r = java.post(source.key + '/login', 'user=' + info.账号 + '&psw=' + info.密码 + '&code=' + code, {});
            if (r.body().indexOf('ok') < 0) throw '密码错误';
            if (r.cookies().token != 'secret' || String(r.cookies()).indexOf('token=secret') < 0) throw '没有 cookie';
            java.toast('登录成功');
        }
        function line(n) { source.setVariable(n); java.put('line', n); java.toast('已选线路' + n); java.reLoginView() }
        function out() { source.removeLoginInfo(); cookie.removeCookie(source.getKey()); java.toast('已退出') }""".trimIndent()
    private val ui = """[{name: '账号', type: 'text', hint: '手机号或邮箱'}, {"name": "密码", "type": "password"},
        {name: "线路", type: "select", chars: ["一", "二"], default: "二"},
        {name: 'now', type: 'label', viewName: "'当前线路：' + (source.getVariable() || '默认')"},
        {name: "线路1", type: "button", action: "line(1)", viewName: "(source.getVariable() == '1' ? '▶ ' : '') + '线路1'"}, {name: "线路2", type: "button", action: "line(2)", viewName: "这不是脚本"},
        {name: "🔍 检查一下现在有没有登录，以及线路能不能用", type: "button", action: "java.longToast('没问题')"},
        {name: "退出登录", type: "button", action: "out()", style: {layout_flexBasisPercent: 0.4}}, {name: "注册", type: "button", action: "https://example.com/reg", style: {layout_flexBasisPercent: 0.4}},
        {name: "QQ群", type: "button", action: "java.openUrl('mqqapi://card?x=1')"}]"""
    private fun member(name: String = "要登录", id: String = "", change: JSONObject.() -> Unit = {}) = site.source(name, "/member?q={{key}}", id) { put("loginUi", ui); put("loginUrl", login); change() }
    private val filled = mapOf("账号" to "山中", "密码" to "right", "线路" to "一")
    private fun count(j: JSONObject) = SourceClient(BookSource(j)).search("书").size

    @Test fun readsForm() {
        val f = LoginForm(BookSource(member()), Screen())
        val l = f.load()
        assertEquals(listOf("账号", "密码", "线路", "当前线路：默认", "线路1", "线路2"), l.take(6).map { it.label })
        assertEquals("TEXT PASSWORD SELECT LABEL BUTTON", l.take(5).joinToString(" ") { it.type.name })
        assertEquals("手机号或邮箱", l[0].hint); assertEquals(listOf("一", "二"), l[2].options); assertEquals(mapOf("账号" to "", "密码" to "", "线路" to "二"), f.values())
        // 用脚本生成的表单，和整个写在 <js> 里的登录脚本
        val g = LoginForm(BookSource(member { put("loginUi", "@js:\nvar a = []; a.push({name: title(), type: 'button', action: 'login()'}); result = JSON.stringify(a);"); put("loginUrl", "<js>function title() { return '点我' }\nlogin = () => { java.toast('好') }</js>") }), Screen())
        assertEquals("点我", g.load().single().label)
        assertFalse(BookSource(member { put("loginUi", "https://x.com") }).hasForm); assertFalse(BookSource(site.source("x")).hasForm)
        assertTrue(runCatching { LoginForm(BookSource(member { put("loginUi", "[oops") }), Screen()).load() }.exceptionOrNull() is RuleException)
    }

    @Test fun logsInAndStaysLoggedIn() {
        val a = member("甲", "/a"); val b = member("乙", "/b")
        a.put("loginUrl", login.replace("source.key + '/login'", "'${site.base}/login'")); b.put("loginUrl", a.getString("loginUrl"))
        val s = Screen(); val f = LoginForm(BookSource(a), s).also { it.load() }
        fun why(v: Map<String, String>, x: LoginForm = f) = runCatching { x.submit(v) }.exceptionOrNull()?.message
        assertEquals("请先填写账号和密码", why(filled + ("密码" to "")))
        assertEquals("密码错误", why(filled + ("密码" to "wrong")))
        assertEquals("没有填验证码", why(filled, LoginForm(BookSource(a), Screen(null)).also { it.load() }))
        assertEquals(0, count(a))
        assertNull(why(filled)); assertEquals(listOf("登录成功"), s.said)
        assertEquals(1, count(a))
        assertEquals("别的书源用不到", 0, count(b))
        // 重新启动后还在；手机里存的是加密的
        restart()
        assertEquals(1, count(a)); assertEquals(0, count(b))
        assertEquals("right", LoginForm(BookSource(a), s).also { it.load() }.values()["密码"])
        assertEquals("", LoginForm(BookSource(b), s).also { it.load() }.values()["密码"])
        val files = app.noBackupFilesDir.walk().filter { it.isFile }.toList(); assertTrue(files.isNotEmpty())
        assertTrue(files.none { it.readBytes().toString(Charsets.ISO_8859_1).let { t -> "right" in t || "山中".toByteArray().toString(Charsets.ISO_8859_1) in t } })
        // 在表单里退出
        LoginForm(BookSource(a), s).run { press(load().first { it.label == "退出登录" }, filled) }
        assertEquals(mapOf("账号" to "", "密码" to "", "线路" to "二"), s.filled); assertEquals(0, count(a)); restart(); assertEquals(0, count(a))
    }

    @Test fun keepsSettingsAndHeader() {
        val a = member { put("loginUrl", login + "\nfunction token() { source.putLoginHeader(JSON.stringify({'X-Token': 't1', 'Authorization': 'Bearer z', 'Cookie': 'k=v'})); cache.put('uid', 9) }"); put("loginUi", JSONArray(ui).put(JSONObject().put("name", "令牌").put("type", "button").put("action", "token()")).toString()) }
        val s = Screen(); var f = LoginForm(BookSource(a), s); f.load()
        fun press(n: String, v: Map<String, String> = f.values()) = f.press(f.fields.first { n in it.label }, v)
        press("线路1"); assertEquals(1, s.reloads); assertEquals("▶ 线路1", f.load().first { it.name == "线路1" }.label)
        press("注册"); assertEquals(listOf("https://example.com/reg"), s.pages); press("QQ"); assertEquals("打开mqqapi://card?x=1", s.said.last())
        assertEquals(0, count(a)); press("令牌"); assertEquals(1, count(a)); restart(); assertEquals(1, count(a))
        fun rule(j: JSONObject, js: String) = SourceClient(BookSource(j)).let { Rules("", site.base, it.scope()) }.string("@js:$js")
        assertEquals("1 1 9 t1", rule(a, "[source.getVariable(), java.get('line'), cache.get('uid'), source.getLoginHeaderMap().get('X-Token')].join(' ')"))
        assertEquals("别的书源读不到", "|||true", rule(member(id = "/z"), "[source.getVariable(), java.get('line'), cache.get('uid') || '', source.getLoginHeader() == null].join('|')"))
        // 凭据会带上，但跳到别的网站时不带
        rule(a, "java.ajax('/echo')").let { assertTrue(it, "Bearer z" in it && "k=v" in it) }
        rule(a, "java.ajax('/away')").let { assertTrue(it, "localhost" in it && "Bearer z" !in it && "k=v" !in it) }
        f = LoginForm(BookSource(a), s); f.load()
        f.forget(); assertEquals(0, count(a)); assertEquals("设置还在", "1", rule(a, "source.getVariable()"))
        press("令牌"); assertTrue(Browser.hasLogins); Browser.clearLogins(); assertFalse(Browser.hasLogins); assertEquals(0, count(a))
    }

    @Test fun loginPageMustBeFinished() {
        val a = member { put("loginUrl", "function login() { var r = java.startBrowserAwait('/login', '登录'); java.toast(r.url()) }") }
        val s = Screen(); LoginForm(BookSource(a), s).run { load(); submit(emptyMap()) }
        assertEquals(listOf(site.base + "/login"), s.pages); assertEquals(s.pages, s.said)
        assertEquals("网页里没有点“完成”，登录没有保存", runCatching { LoginForm(BookSource(a), Screen(done = false)).run { load(); submit(emptyMap()) } }.exceptionOrNull()?.message)
    }

    /** 同一个网址换了规则，新脚本不能拿到以前填的密码 */
    @Test fun newRulesCannotReadPassword() {
        fun parse(j: JSONObject) = BookSource.parse(JSONArray().put(j).toString()) { "" }
        sources.import(parse(member())); val key = sources.list().single().also { assertTrue(it.form) }.key
        LoginForm(sources.get(key)!!, Screen()).run { load(); submit(filled) }
        assertEquals(0, sources.import(parse(member())).relogin); assertNotNull(SourceData.of(key)[SourceData.ACCOUNT])
        assertEquals(1, sources.import(parse(member { put("lastUpdateTime", 200L) })).relogin); assertNull(SourceData.of(key)[SourceData.ACCOUNT])
        LoginForm(sources.get(key)!!, Screen()).run { load(); submit(filled) }
        sources.delete(listOf(key)); assertNull(SourceData.of(key)[SourceData.ACCOUNT])
    }

    @Test fun checksLoginAfterEachPage() {
        fun s(js: String) = site.source("检查") { put("loginCheckJs", js) }
        assertEquals("换过的来信", SourceClient(BookSource(s("Packages.io.legado.app.help.http.StrResponse(result.url(), result.body().replace('山', key == '山' ? '换过的' : '?'))"))).search("山").first().name)
        assertEquals("山来信", SourceClient(BookSource(s("noSuchThing(result)"))).search("山").first().name)
        assertEquals("搜索太快了", runCatching { SourceClient(BookSource(s("throw new Error('搜索太快了')"))).search("山") }.exceptionOrNull()?.message)
        assertTrue(runCatching { SourceClient(BookSource(s("java.startBrowserAwait(java.ruleUrl, '验证')"))).search("山") }.exceptionOrNull() is VerifyException)
    }

    // ---- 界面 ----

    private fun settle(cond: () -> Boolean) { val end = System.currentTimeMillis() + 20_000; do { main.idle(); Thread.sleep(15); main.idle() } while (!cond() && System.currentTimeMillis() < end); assertTrue("等待超时", cond()) }
    private fun shot(a: Activity, name: String) {
        val dir = System.getProperty("shots").orEmpty().ifEmpty { return }; val v = a.window.decorView
        val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888); v.draw(Canvas(b)); File(dir).mkdirs()
        File(dir, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
    private fun all(v: View): List<View> = listOf(v) + if (v is ViewGroup) (0 until v.childCount).flatMap { all(v.getChildAt(it)) } else emptyList()
    private fun dialog() = ShadowAlertDialog.getLatestAlertDialog() as android.app.AlertDialog

    @Test fun logsInOnScreen() {
        sources.import(BookSource.parse(JSONArray().put(member()).put(site.source("普通", id = "/n")).toString()) { "" })
        val list = Robolectric.buildActivity(SourcesActivity::class.java).setup().get(); main.idle(); shot(list, "login0")
        list.findViewById<View>(R.id.filter).performClick(); shadowOf(dialog()).clickOnItem(SourceState.entries.size + 1); main.idle()
        assertEquals("筛选：可以登录 ▾", list.findViewById<TextView>(R.id.filter).text.toString())
        val rows = list.findViewById<android.widget.ListView>(R.id.list); assertEquals(1, rows.adapter.count)
        rows.adapter.getView(0, null, rows).findViewById<View>(R.id.login).performClick()
        val c = Robolectric.buildActivity(LoginActivity::class.java, shadowOf(list).nextStartedActivity).setup(); val a = c.get()
        fun views() = all(a.findViewById(R.id.form)).filterIsInstance<TextView>()
        fun message() = a.findViewById<TextView>(R.id.message).text.toString()
        settle { views().isNotEmpty() }
        assertEquals("登录", a.findViewById<TextView>(R.id.submit).text.toString())
        val (user, psw) = views().filterIsInstance<EditText>()
        user.setText("山中"); psw.setText("wrong"); shot(a, "login1")
        fun go() { a.findViewById<View>(R.id.submit).performClick(); val old = ShadowAlertDialog.getLatestAlertDialog(); settle { ShadowAlertDialog.getLatestAlertDialog().let { it !== old && it.isShowing } }; all(dialog().window!!.decorView).filterIsInstance<EditText>().single().setText("7k2p"); dialog().getButton(-1).performClick(); settle { message().isNotEmpty() } }
        go(); assertEquals("密码错误", message())
        psw.setText("right"); go(); assertEquals("登录成功", message()); main.idle(); shot(a, "login2")
        settle { a.findViewById<View>(R.id.submit).isEnabled }; assertEquals(1, SourceClient(sources.get(sources.list()[0].key)!!).search("书").size)
        // 选线路后按钮上的文字跟着变，填的内容还在
        views().first { it.text == "线路1" }.performClick(); settle { views().any { it.text == "▶ 线路1" } && a.findViewById<View>(R.id.submit).isEnabled }
        assertEquals("right", views().filterIsInstance<EditText>()[1].text.toString()); assertEquals("已选线路1", message())
        views().first { it.text == "QQ群" }.performClick(); settle { shadowOf(dialog()).title == "打开别的应用？" }; assertNull(shadowOf(a).nextStartedActivity)
        dialog().dismiss(); settle { a.findViewById<View>(R.id.submit).isEnabled }; val before = dialog(); a.open("intent://x#Intent;component=app.tingshu.reader/.ui.X;end"); main.idle(); assertSame(before, dialog())
        a.findViewById<View>(R.id.forget).performClick(); dialog().getButton(-1).performClick(); settle { message().endsWith("已经清除") }
        assertEquals("", views().filterIsInstance<EditText>()[1].text.toString())
        // 键盘弹出时，登录按钮要在键盘上面
        a.findViewById<View>(android.R.id.content).dispatchApplyWindowInsets(android.view.WindowInsets.Builder().setInsets(android.view.WindowInsets.Type.ime(), android.graphics.Insets.of(0, 0, 0, 600)).build())
        assertEquals(600, a.findViewById<View>(R.id.bottom).paddingBottom)
        // 脚本等着填验证码时关掉界面，不会卡住
        views().filterIsInstance<EditText>().forEach { it.setText("x") }; val old = dialog(); a.findViewById<View>(R.id.submit).performClick(); settle { dialog() !== old }
        c.pause().stop().destroy(); main.idle()
    }
}
