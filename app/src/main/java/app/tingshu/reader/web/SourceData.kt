package app.tingshu.reader.web

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.File
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 书源脚本自己存的设置（选了哪条线路等），以及用户在登录表单里填的内容。
 * 每个书源只能读写自己的；登录内容加密后保存；整个文件放在不参与系统备份的目录里。
 */
class SourceData private constructor(private val owner: String) {
    private val map: ConcurrentHashMap<String, String> by lazy { ConcurrentHashMap<String, String>().also { m -> db?.load(owner)?.forEach { (k, v) -> (if (k in SECRET) Vault.open(v) else v)?.let { m[k] = it } } } }

    operator fun get(k: String): String? = map[k]
    operator fun set(k: String, v: String?) {
        if (v.isNullOrEmpty()) { if (map.remove(k) != null) db?.save(owner, k, null); return }
        if (map.size >= 500 && !map.containsKey(k) || map.put(k, v) == v) return
        // 太大的、没法加密的只在这次运行里有效，不写到手机里
        db?.save(owner, k, v.takeIf { it.length <= 200_000 }?.let { if (k in SECRET) Vault.seal(it) else it })
    }

    private class Db(c: Context) : SQLiteOpenHelper(c, File(c.noBackupFilesDir, "sourcedata.db").path, null, 1) {
        init { setWriteAheadLoggingEnabled(true) } // 搜索时几十个脚本会同时写
        override fun onCreate(db: SQLiteDatabase) { db.execSQL("CREATE TABLE data (owner TEXT, name TEXT, value TEXT, PRIMARY KEY (owner, name))") }
        override fun onUpgrade(db: SQLiteDatabase, a: Int, b: Int) = Unit
        fun load(owner: String) = readableDatabase.rawQuery("SELECT name, value FROM data WHERE owner = ?", arrayOf(owner)).use { c -> ArrayList<Pair<String, String>>().also { while (c.moveToNext()) it.add(c.getString(0) to c.getString(1)) } }
        @Synchronized fun save(owner: String, name: String, value: String?) {
            if (value == null) writableDatabase.delete("data", "owner = ? AND name = ?", arrayOf(owner, name))
            else writableDatabase.insertWithOnConflict("data", null, ContentValues().apply { put("owner", owner); put("name", name); put("value", value) }, SQLiteDatabase.CONFLICT_REPLACE)
        }
        @Synchronized fun forget(names: Set<String>) { names.forEach { writableDatabase.delete("data", "name = ?", arrayOf(it)) } }
        fun any(names: Set<String>) = names.any { n -> readableDatabase.rawQuery("SELECT 1 FROM data WHERE name = ? LIMIT 1", arrayOf(n)).use { it.moveToFirst() } }
    }

    companion object {
        const val VARIABLE = "variable"
        /** 表单里填的账号、密码等 */
        const val ACCOUNT = "account"
        /** 登录之后要带在请求里的凭据 */
        const val HEADER = "header"
        private val SECRET = setOf(ACCOUNT, HEADER)
        private val all = ConcurrentHashMap<String, SourceData>()
        private var db: Db? = null

        internal fun init(c: Context) { db = Db(c.applicationContext); all.clear() }
        fun of(owner: String): SourceData = all.computeIfAbsent(owner) { SourceData(it) }

        val hasLogins get() = all.values.any { d -> SECRET.any { d[it] != null } } || db?.any(SECRET) == true
        fun clearLogins() { all.values.forEach { d -> SECRET.forEach { d[it] = null } }; db?.forget(SECRET) }
    }
}

/** 用系统密钥库里的密钥加密，密钥取不出手机。手机不支持时返回 null */
internal object Vault {
    private const val NAME = "source-login"
    internal var key: () -> SecretKey = {
        val s = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        s.getKey(NAME, null) as SecretKey? ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(NAME, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
        }.generateKey()
    }

    @Synchronized fun seal(s: String): String? = runCatching {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        Base64.encodeToString(c.iv + c.doFinal(s.toByteArray()), Base64.NO_WRAP)
    }.getOrNull()

    @Synchronized fun open(s: String): String? = runCatching {
        val b = Base64.decode(s, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, b, 0, 12)) }
        String(c.doFinal(b, 12, b.size - 12))
    }.getOrNull()
}
