package app.tingshu.reader.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Build
import app.tingshu.reader.web.Downloads
import app.tingshu.reader.web.Kind
import app.tingshu.reader.web.WebBook

/** “下载到本地”：选下载多少，看进度，删除下载的。[at] 是现在读到、听到的那一章 */
fun Activity.downloadMenu(book: WebBook, at: Int) {
    val kind = book.meta.kind; val unit = kind.unit
    Downloads.of(book.meta.id)?.let { j ->
        fun text() = "已处理 ${j.label} $unit" + (if (j.bad > 0) "，${j.bad} $unit 失败" else "") + "\n\n离开应用、关掉屏幕也会继续下载。"
        val d = AlertDialog.Builder(this).setTitle("正在下载").setMessage(text()).setPositiveButton("好", null).setNegativeButton("停止下载") { _, _ -> Downloads.stop(book.meta.id) }.create()
        val l = Downloads.Listener { if (Downloads.of(book.meta.id) === j) d.setMessage(text()) else d.dismiss() }
        d.setOnDismissListener { Downloads.remove(l) }
        Downloads.add(l); d.show()
        return
    }
    val kept = book.kept(); val all = book.chapters.indices; val some = if (kind == Kind.NOVEL) 100 else 20
    val items = ArrayList<Pair<String, () -> Unit>>()
    fun offer(label: String, range: IntRange) { items.add(label to { begin(book, range.filter { it !in kept }) }) }
    if (kind != Kind.NOVEL) offer("这一$unit" + if (at in kept) "（已下载）" else "", at..at)
    if (all.last - at + 1 > 1) offer("从这一${unit}起的 ${minOf(some, all.last - at + 1)} $unit", at..minOf(at + some - 1, all.last))
    offer("全部 ${all.count()} $unit" + if (kept.isNotEmpty()) "（已下载 ${kept.size} $unit）" else "", all)
    val size = book.keptSize()
    if (kind != Kind.NOVEL && size > 0) items.add("删除已下载的（${if (size >= 1 shl 20) "${size shr 20} MB" else "不到 1 MB"}）" to {
        AlertDialog.Builder(this).setTitle("删除已下载的？").setMessage("书和进度还在，以后${kind.verb}要用网络。").setNegativeButton("取消", null).setPositiveButton("删除") { _, _ -> book.dropKept(); toast("已删除"); Downloads.changed() }.show()
    })
    AlertDialog.Builder(this).setTitle("下载到本地").setItems(items.map { it.first }.toTypedArray()) { _, i -> items[i].second() }.setNegativeButton("取消", null).show()
}

private fun Activity.begin(book: WebBook, chapters: List<Int>) {
    if (chapters.isEmpty()) { toast("已经下载好了"); return }
    fun go() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1) // 拒绝也能下载，只是通知栏没有进度
        Downloads.start(this, book.meta, chapters)
        toast("开始下载 ${chapters.size} ${book.meta.kind.unit}，可以离开这里")
    }
    val mobile = book.meta.kind != Kind.NOVEL && runCatching { getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered }.getOrDefault(false)
    if (!mobile) return go()
    AlertDialog.Builder(this).setTitle("现在用的是手机流量").setMessage("要下载 ${chapters.size} ${book.meta.kind.unit}，可能用掉很多流量。建议连上 Wi-Fi 再下载。").setNegativeButton("取消", null).setPositiveButton("继续下载") { _, _ -> go() }.show()
}
