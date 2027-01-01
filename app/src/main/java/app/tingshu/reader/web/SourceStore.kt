package app.tingshu.reader.web

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** 书源的检测结果 */
enum class SourceState(val label: String) { UNKNOWN("未检测"), OK("正常"), EMPTY("搜不到书"), DEAD("打不开") }

class SourceRow(val key: String, val name: String, val group: String, val url: String, val state: SourceState, val note: String, val form: Boolean = false)

/** 用户导入的书源。应用本身不带任何书源 */
class SourceStore private constructor(context: Context) : SQLiteOpenHelper(context, "sources.db", null, 3) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE source (key TEXT PRIMARY KEY, print TEXT, name TEXT, grp TEXT, url TEXT, updated INTEGER, state INTEGER DEFAULT 0, note TEXT DEFAULT '', json TEXT, fails INTEGER DEFAULT 0, ms INTEGER DEFAULT 0, form INTEGER DEFAULT 0)")
        db.execSQL("CREATE INDEX print ON source(print)")
    }
    override fun onUpgrade(db: SQLiteDatabase, a: Int, b: Int) {
        if (a < 2) for (c in listOf("fails", "ms")) db.execSQL("ALTER TABLE source ADD COLUMN $c INTEGER DEFAULT 0")
        if (a < 3) {
            db.execSQL("ALTER TABLE source ADD COLUMN form INTEGER DEFAULT 0")
            val keys = db.rawQuery("SELECT key, json FROM source WHERE json LIKE '%\"loginUi\"%' AND json NOT LIKE '%\"loginUi\":\"\"%'", null).use { c -> ArrayList<String>().also { while (c.moveToNext()) if (runCatching { BookSource(JSONObject(c.getString(1))).hasForm }.getOrDefault(false)) it.add(c.getString(0)) } }
            keys.forEach { db.execSQL("UPDATE source SET form = 1 WHERE key = ?", arrayOf(it)) }
        }
    }

    class Imported(val added: Int, val updated: Int, val duplicates: Int, val skipped: Map<String, Int>, /** 规则换了，要重新登录的 */ val relogin: Int = 0)

    /** 网址相同，或同一网站、同样规则的，都算重复，不再添加；只有对方更新时间更晚时才用新规则替换旧的 */
    @Synchronized fun import(list: List<BookSource>): Imported {
        val db = writableDatabase
        val have = HashMap<String, Long>()
        val prints = HashSet<String>()
        db.rawQuery("SELECT key, updated, print FROM source", null).use { while (it.moveToNext()) { have[it.getString(0)] = it.getLong(1); prints.add(it.getString(2)) } }
        var same = 0
        val added = HashSet<String>(); val updated = HashSet<String>()
        val skipped = LinkedHashMap<String, Int>()
        db.beginTransaction()
        try {
            for (s in list) {
                val json = s.json.toString()
                val why = s.unsupported ?: if (json.length > 500_000) "内容太大" else null
                if (why != null) { skipped[why] = (skipped[why] ?: 0) + 1; continue }
                val old = have[s.key]
                if (old != null && s.updated <= old || old == null && s.fingerprint in prints) { same++; continue }
                db.insertWithOnConflict("source", null, ContentValues().apply {
                    put("key", s.key); put("print", s.fingerprint); put("name", s.name); put("grp", s.group); put("url", s.url); put("updated", s.updated); put("json", json); put("form", if (s.hasForm) 1 else 0)
                }, SQLiteDatabase.CONFLICT_REPLACE)
                // 同一批里重复的，留下最新的一份，仍然算重复
                if (old == null) added.add(s.key) else if (s.key in added || !updated.add(s.key)) same++
                have[s.key] = s.updated; prints.add(s.fingerprint)
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        // 新规则的脚本可能是别人写的，不能直接拿到以前填的账号密码
        val relogin = (added + updated).map { SourceData.of(it) }.filter { it[SourceData.ACCOUNT] != null || it[SourceData.HEADER] != null }.onEach { it[SourceData.ACCOUNT] = null; it[SourceData.HEADER] = null }
        return Imported(added.size, updated.size, same, skipped, relogin.size)
    }

    fun list(): List<SourceRow> = readableDatabase.rawQuery("SELECT key, name, grp, url, state, note, form FROM source ORDER BY rowid", null).use { c ->
        ArrayList<SourceRow>().also { while (c.moveToNext()) it.add(SourceRow(c.getString(0), c.getString(1), c.getString(2), c.getString(3), SourceState.entries[c.getInt(4)], c.getString(5).orEmpty(), c.getInt(6) == 1)) }
    }

    fun get(key: String): BookSource? = readableDatabase.rawQuery("SELECT json FROM source WHERE key = ?", arrayOf(key)).use { if (it.moveToFirst()) BookSource(JSONObject(it.getString(0))) else null }

    /** 搜索时用的书源：检测过打不开的不用；平时响应快的排前面，最近连不上的排最后 */
    fun searchable(): List<String> = readableDatabase.rawQuery("SELECT key FROM source WHERE state != ${SourceState.DEAD.ordinal} ORDER BY MIN(fails, 3), CASE state WHEN 1 THEN 0 WHEN 0 THEN 1 ELSE 2 END, CASE ms WHEN 0 THEN 3000 ELSE ms END, rowid", null)
        .use { c -> ArrayList<String>().also { while (c.moveToNext()) it.add(c.getString(0)) } }

    /** 连续两次以上连不上的 */
    fun flaky(): Set<String> = readableDatabase.rawQuery("SELECT key FROM source WHERE fails >= 2", null).use { c -> HashSet<String>().also { while (c.moveToNext()) it.add(c.getString(0)) } }

    /** 记下这次搜索里每个书源用了多久，-1 表示连不上 */
    @Synchronized fun record(times: Map<String, Long>) {
        if (times.values.none { it >= 0 }) return // 全都连不上，是手机没网
        val db = writableDatabase
        db.beginTransaction()
        try {
            for ((k, t) in times) if (t < 0) db.execSQL("UPDATE source SET fails = fails + 1 WHERE key = ?", arrayOf(k)) else db.execSQL("UPDATE source SET fails = 0, ms = ? WHERE key = ?", arrayOf<Any>(t.coerceAtLeast(1), k))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    @Synchronized fun delete(keys: Collection<String>) {
        val db = writableDatabase
        db.beginTransaction()
        try { keys.forEach { db.delete("source", "key = ?", arrayOf(it)) }; db.setTransactionSuccessful() } finally { db.endTransaction() }
        keys.forEach { SourceData.of(it)[SourceData.ACCOUNT] = null } // 书架上的书还要用登录状态，只删账号密码
    }

    @Synchronized private fun mark(results: Map<String, Pair<SourceState, String>>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            for ((k, r) in results) db.update("source", ContentValues().apply { put("state", r.first.ordinal); put("note", r.second) }, "key = ?", arrayOf(k))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    /**
     * 逐个试搜，把连不上的标出来。没连上的会用更长时间再试一次；
     * 如果一个都连不上，多半是手机自己没网，这时不改动任何标记，返回 false。
     */
    fun check(keys: List<String>, cancelled: () -> Boolean, progress: (done: Int, total: Int, again: Boolean) -> Unit): Boolean {
        val results = java.util.concurrent.ConcurrentHashMap<String, Pair<SourceState, String>>()
        fun run(list: List<String>, timeout: Int, again: Boolean) {
            if (list.isEmpty()) return
            val done = AtomicInteger()
            val pool = Executors.newFixedThreadPool(minOf(32, list.size))
            val slow = Executors.newFixedThreadPool(Browser.SLOTS)
            val left = java.util.concurrent.CountDownLatch(list.size)
            fun one(k: String, s: BookSource?) { if (!cancelled() && s != null) results[k] = runCatching { probe(s, timeout) }.getOrElse { SourceState.EMPTY to "规则出错" }; progress(done.incrementAndGet(), list.size, again); left.countDown() }
            for (k in list) pool.execute { val s = if (cancelled()) null else get(k); if (s?.browserSearch == true) runCatching { slow.execute { one(k, s) } } else one(k, s) }
            while (!left.await(300, TimeUnit.MILLISECONDS)) if (cancelled()) break
            if (cancelled()) { pool.shutdownNow(); slow.shutdownNow() } else { pool.shutdown(); slow.shutdown() }
        }
        run(keys, 8_000, false)
        if (!cancelled()) run(results.filterValues { it.first == SourceState.DEAD }.keys.toList(), 12_000, true)
        // 中途取消时可能是被打断才失败的，所以只保留确定连上了的结果
        val sure = if (cancelled()) results.filterValues { it.first != SourceState.DEAD } else results
        if (!cancelled() && sure.isNotEmpty() && sure.values.all { it.first == SourceState.DEAD }) return false
        mark(sure)
        return true
    }

    private fun probe(s: BookSource, timeout: Int): Pair<SourceState, String> {
        // 有的书源在这里写的是网址或说明，不能拿来搜
        val word = s.rules("ruleSearch")["checkKeyWord"]?.trim()?.takeIf { it.isNotEmpty() && it.length <= 20 && "http" !in it } ?: "我的"
        val error = try {
            val n = SourceClient(s, timeout).search(word).size
            if (n > 0) return SourceState.OK to ""
            null
        } catch (e: Throwable) { e }
        if (error is HttpException) return if (error.code in listOf(404, 410) || error.code >= 500) home(s, timeout, "搜索页返回错误 ${error.code}") else SourceState.EMPTY to error.message!!
        if (error is IOException) {
            // 搜索页和首页在同一个网站时，连不上就不必再等首页超时一次
            val url = runCatching { SourceClient(s, timeout).searchUrl(word) }.getOrNull()
            val unreachable = error is java.net.SocketException || error is java.net.SocketTimeoutException || error is java.net.UnknownHostException
            return if (unreachable && url != null && Rules.host(url) == Rules.host(s.base)) SourceState.DEAD to reason(error) else home(s, timeout, "搜索页连不上")
        }
        return SourceState.EMPTY to ((error as? RuleException)?.message ?: if (error == null) "试搜没有结果" else "规则出错")
    }

    /** 搜索不行时再看网站首页：首页也没有响应才算打不开 */
    private fun home(s: BookSource, timeout: Int, why: String): Pair<SourceState, String> = try {
        Http.fetch(Request.parse(s.base).also { it.owner = s.key }, timeout); SourceState.EMPTY to why
    } catch (e: HttpException) {
        if (e.code in listOf(404, 410) || e.code >= 500) SourceState.DEAD to e.message!! else SourceState.EMPTY to why
    } catch (e: VerifyException) { SourceState.EMPTY to e.message!! // 网站还在，只是要验证
    } catch (e: Exception) {
        SourceState.DEAD to reason(e)
    }

    private fun reason(e: Exception) = when (e) { is java.net.UnknownHostException -> "域名已失效"; is java.net.SocketTimeoutException -> "连接超时"; is javax.net.ssl.SSLException -> "安全证书有问题"; else -> "无法连接" }

    companion object {
        @Volatile private var instance: SourceStore? = null
        fun get(context: Context) = instance ?: synchronized(this) { instance ?: SourceStore(context.applicationContext).also { instance = it; Browser.init(context) } }
    }
}
