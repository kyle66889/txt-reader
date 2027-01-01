package app.tingshu.reader.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.*
import app.tingshu.reader.R
import app.tingshu.reader.web.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/** 书源自带的登录、设置表单 */
class LoginActivity : Activity(), LoginScreen {
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private lateinit var form: LoginForm
    /** 每个输入框现在的内容和改内容的办法 */
    private val inputs = LinkedHashMap<String, Pair<() -> String, (String) -> Unit>>()
    private var running = false
    private var again = false
    @Volatile private var closed = false
    /** 脚本正在等网页关掉 */
    private var page: ((Boolean) -> Unit)? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.activity_login)
        edgeToEdge(keyboard = true) { b -> findViewById<View>(R.id.toolbar).setPadding(b.side, b.top, b.side, 0); findViewById<View>(R.id.scroll).setPadding(b.side, 0, b.side, 0); findViewById<View>(R.id.bottom).setPadding(b.side, 0, b.side, b.bottom) }
        setDarkBars(resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES)
        findViewById<View>(R.id.back).setOnClickListener { finish() }
        val key = intent.getStringExtra("source").orEmpty()
        val s = given[key] ?: SourceStore.get(this).get(key)
        if (s == null || !s.hasForm) { finish(); return }
        form = LoginForm(s, this)
        findViewById<TextView>(R.id.title).text = s.name
        findViewById<View>(R.id.submit).setOnClickListener { val v = values(); run { form.submit(v) } }
        findViewById<View>(R.id.forget).setOnClickListener {
            AlertDialog.Builder(this).setTitle("清除登录？").setMessage("会删掉这个书源保存的账号、密码和登录状态。").setNegativeButton("取消", null)
                .setPositiveButton("清除") { _, _ -> run("已经清除") { form.forget(); fill(form.values()) } }.show()
        }
        load()
    }

    override fun onDestroy() { closed = true; page?.invoke(false); io.shutdownNow(); super.onDestroy() }

    private fun load() {
        again = false
        busy(true)
        io.execute {
            val r = runCatching { form.load() }
            post {
                busy(false)
                r.onSuccess { build(it) }.onFailure { show("表单没有打开：${reason(it)}") }
            }
        }
    }

    private fun values() = inputs.mapValues { it.value.first() }

    /** 在后台运行脚本，期间不能再按别的 */
    private fun run(done: String = "已经保存", what: () -> Unit) {
        if (running) return
        currentFocus?.let { (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(it.windowToken, 0) }
        findViewById<TextView>(R.id.message).text = ""; findViewById<View>(R.id.output).visibility = View.GONE
        busy(true)
        io.execute {
            val e = runCatching { what() }.exceptionOrNull()
            post {
                busy(false)
                if (e != null) show(reason(e)) else if (findViewById<TextView>(R.id.message).text.isEmpty()) show(done)
                if (again) load()
            }
        }
    }

    private fun reason(e: Throwable) = when (e) { is RuleException, is HttpException -> e.message!!; is java.io.IOException -> "网站没有响应，请检查网络"; else -> "书源脚本出错" }

    private fun busy(on: Boolean) {
        running = on
        findViewById<View>(R.id.busy).visibility = if (on) View.VISIBLE else View.INVISIBLE
        findViewById<View>(R.id.form).alpha = if (on) 0.55f else 1f
        for (id in listOf(R.id.submit, R.id.forget)) findViewById<View>(id).run { isEnabled = !on; alpha = if (on) 0.55f else 1f }
    }

    private fun post(f: () -> Unit) { main.post { if (!closed && !isDestroyed) f() } }

    private fun show(s: String) {
        val t = findViewById<TextView>(R.id.message)
        if (t.text.endsWith(s.trim())) return // 有的脚本同一句话提示两遍
        t.text = (if (t.text.isEmpty()) s.trim() else "${t.text}\n${s.trim()}").takeLast(20_000)
        // 说明可能很长，最多占三分之一屏，可以滚动
        val out = findViewById<View>(R.id.output)
        out.visibility = View.VISIBLE
        t.measure(View.MeasureSpec.makeMeasureSpec(resources.displayMetrics.widthPixels, View.MeasureSpec.AT_MOST), View.MeasureSpec.UNSPECIFIED)
        out.layoutParams = out.layoutParams.apply { height = minOf(t.measuredHeight, resources.displayMetrics.heightPixels / 3) }
    }

    // ---- 表单 ----

    private val dp get() = resources.displayMetrics.density
    private fun px(v: Int) = (v * dp).toInt()

    private fun build(fields: List<LoginField>) {
        val old = values() // 重新生成时不丢掉正在填的
        inputs.clear()
        val box = findViewById<LinearLayout>(R.id.form)
        box.removeAllViews()
        val saved = form.values()
        var row: LinearLayout? = null
        var used = 0f
        for (f in fields) {
            if (f.type != LoginField.Type.BUTTON) { row = null; box.addView(if (f.input) input(f, old[f.name] ?: saved[f.name].orEmpty()) else label(f)); continue }
            val b = button(f)
            // 短按钮两个一排；书源写了宽度的照它的
            val w = (if (f.basis > 0) f.basis else if (b.paint.measureText(f.label) < (resources.displayMetrics.widthPixels - px(28)) / 2 - px(38)) 0.5f else 1f).coerceIn(0.25f, 1f)
            if (row == null || f.wrap || used + w > 1.01f) { row = LinearLayout(this).also { box.addView(it, LinearLayout.LayoutParams(-1, -2)) }; used = 0f }
            used += w
            row.addView(b, LinearLayout.LayoutParams(0, -1, w).apply { setMargins(px(4), px(5), px(4), px(5)) })
        }
        val login = fields.any { it.type == LoginField.Type.PASSWORD } && fields.none { it.type == LoginField.Type.BUTTON && LOGIN.matches(it.label.filter { c -> c.isLetter() }) }
        findViewById<TextView>(R.id.submit).run { visibility = if (inputs.isEmpty()) View.GONE else View.VISIBLE; text = if (login) "登录" else "保存" }
        findViewById<TextView>(R.id.notice).text = if (inputs.isEmpty()) "这些按钮由书源作者提供，点了会运行书源里的脚本。" else "填的内容会交给书源作者写的脚本去登录，请只在信得过的书源里填，不要用和其他地方相同的密码。内容加密保存在手机里，别的书源读不到。"
        if (fields.isEmpty()) show("这个书源的表单是空的")
    }

    private fun label(f: LoginField) = TextView(this).apply { text = f.label; textSize = 14f; setTextColor(getColor(R.color.dim)); setPadding(px(6), px(12), px(6), px(2)) }

    private fun button(f: LoginField) = TextView(this).apply {
        text = f.label; textSize = 15f; gravity = Gravity.CENTER; setTextColor(getColor(R.color.ink)); setBackgroundResource(R.drawable.btn_secondary)
        setPadding(px(14), px(11), px(14), px(11)); minHeight = px(46)
        setOnClickListener { val v = values(); run("已经运行") { form.press(f, v) } }
    }

    private fun input(f: LoginField, value: String): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        if (f.label.isNotEmpty()) addView(label(f))
        if (f.type == LoginField.Type.SELECT) {
            var now = value.ifEmpty { f.options.firstOrNull().orEmpty() }
            val t = TextView(context).apply { textSize = 16f; setTextColor(getColor(R.color.ink)); setBackgroundResource(R.drawable.btn_secondary); setPadding(px(16), px(11), px(16), px(11)) }
            fun set(s: String) { now = s; t.text = "$s ▾" }
            set(now)
            t.setOnClickListener { AlertDialog.Builder(context).setTitle(f.label).setItems(f.options.toTypedArray()) { _, i -> set(f.options[i]) }.show() }
            addView(t, LinearLayout.LayoutParams(-1, -2).apply { setMargins(px(4), px(4), px(4), px(4)) })
            inputs[f.name] = Pair({ now }, ::set)
        } else {
            val e = EditText(context).apply {
                hint = f.hint; textSize = 16f; isSingleLine = true
                inputType = InputType.TYPE_CLASS_TEXT or if (f.type == LoginField.Type.PASSWORD) InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                setText(value); contentDescription = f.label; isSaveEnabled = false
            }
            addView(e, LinearLayout.LayoutParams(-1, px(48)))
            inputs[f.name] = Pair({ e.text.toString() }, { s -> if (e.text.toString() != s) e.setText(s) })
        }
    }

    // ---- 脚本要界面做的事，都从后台线程调用 ----

    override fun say(text: String) { if (text.isNotBlank()) post { show(text) } }
    override fun reload() = post { again = true }
    override fun fill(values: Map<String, String>) = post { for ((k, v) in values) inputs[k]?.second?.invoke(v) }
    override fun copy(text: String) = post { (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("书源", text)) }

    /** 停下脚本，等用户操作完。界面关掉时当作取消 */
    private fun <T> ask(none: T, start: ((T) -> Unit) -> Unit): T {
        val done = CountDownLatch(1); var got = none
        if (closed) throw ScriptMessage("已经关闭")
        main.post { if (closed || isDestroyed) done.countDown() else start { got = it; done.countDown() } }
        done.await()
        if (closed) throw ScriptMessage("已经关闭")
        return got
    }

    @Suppress("DEPRECATION")
    override fun browse(url: String, title: String, wait: Boolean): Boolean {
        val i = BrowserActivity.intent(this, url, form.source, title)
        if (!wait) { post { startActivity(i) }; return true }
        return ask(false) { end -> page = { page = null; end(it) }; startActivityForResult(i, 1) }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(code: Int, result: Int, data: Intent?) { if (code == 1) page?.invoke(result == RESULT_OK) }

    override fun captcha(image: ByteArray): String? {
        val b = BitmapFactory.decodeByteArray(image, 0, image.size) ?: throw ScriptMessage("验证码图片打不开")
        return ask(null) { end ->
            val edit = EditText(this).apply { hint = "照图片填写"; isSingleLine = true; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS }
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; setPadding(px(22), px(14), px(22), 0)
                addView(ImageView(context).apply { setImageBitmap(b); scaleType = ImageView.ScaleType.FIT_CENTER; setBackgroundColor(-1); contentDescription = "验证码图片" }, LinearLayout.LayoutParams(-1, px(90)))
                addView(edit, LinearLayout.LayoutParams(-1, px(52)))
            }
            var text: String? = null
            AlertDialog.Builder(this).setTitle("填写验证码").setView(box).setNegativeButton("取消", null).setPositiveButton("确定") { _, _ -> text = edit.text.toString() }.setOnDismissListener { end(text) }.show()
        }
    }

    override fun open(url: String) = post {
        val u = Uri.parse(url)
        // 这几种可以绕开系统的检查，打开别的应用不对外开放的内容
        if (u.scheme.isNullOrEmpty() || u.scheme!!.lowercase() in setOf("intent", "android-app", "file", "content", "javascript", "data")) { show("这个链接不能打开"); return@post }
        AlertDialog.Builder(this).setTitle("打开别的应用？").setMessage("书源想打开：\n${url.take(200)}").setNegativeButton("取消", null).setPositiveButton("打开") { _, _ ->
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, u).addCategory(Intent.CATEGORY_BROWSABLE)) }.onFailure { toast("手机上没有能打开它的应用") }
        }.show()
    }

    companion object {
        private val LOGIN = Regex("(账号|帐号|一键|点我|点击|立即)?登[录陆入](账号|帐号|书源)?")
        /** 书架上的书自带一份书源，可能已经不在书源列表里 */
        private val given = ConcurrentHashMap<String, BookSource>()
        fun intent(c: Context, s: BookSource): Intent { given[s.key] = s; return Intent(c, LoginActivity::class.java).putExtra("source", s.key) }
    }
}
