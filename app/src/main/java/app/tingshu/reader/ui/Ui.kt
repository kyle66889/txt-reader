package app.tingshu.reader.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.os.Build
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.NumberPicker
import android.widget.Toast

class Bars(val top: Int, val bottom: Int, val side: Int)

/** 内容铺到状态栏和导航栏下面，由各界面自己留白。[keyboard] 时键盘弹出的高度也算在底部 */
fun Activity.edgeToEdge(keyboard: Boolean = false, onBars: (Bars) -> Unit) {
    window.statusBarColor = Color.TRANSPARENT
    window.navigationBarColor = Color.TRANSPARENT
    if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
    if (Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false)
    findViewById<View>(android.R.id.content).setOnApplyWindowInsetsListener { _, i ->
        if (Build.VERSION.SDK_INT >= 30) {
            val b = i.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or (if (keyboard) WindowInsets.Type.ime() else 0))
            onBars(Bars(b.top, b.bottom, maxOf(b.left, b.right)))
        } else @Suppress("DEPRECATION") onBars(Bars(i.systemWindowInsetTop, i.systemWindowInsetBottom, maxOf(i.systemWindowInsetLeft, i.systemWindowInsetRight)))
        i
    }
}

fun Activity.setDarkBars(dark: Boolean) {
    if (Build.VERSION.SDK_INT >= 30) {
        val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        // 窗口显示之前设置会被主题覆盖，所以等视图挂上之后再设一次
        val apply = Runnable { window.insetsController?.setSystemBarsAppearance(if (dark) 0 else mask, mask) }
        apply.run()
        window.decorView.post(apply)
    } else @Suppress("DEPRECATION") {
        val base = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        window.decorView.systemUiVisibility = if (dark) base else base or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
    }
}

/** 按类型用不同的界面打开 */
fun bookIntent(c: android.content.Context, id: String, kind: app.tingshu.reader.web.Kind): Intent = when (kind) {
    app.tingshu.reader.web.Kind.COMIC -> ComicActivity.intent(c, id)
    app.tingshu.reader.web.Kind.AUDIO -> AudioActivity.intent(c, id)
    else -> ReaderActivity.intent(c, id)
}

fun Activity.toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

/** 打开系统的“文字转语音”设置；个别厂商没有这个入口。 */
fun Activity.openTtsSettings() {
    try { startActivity(Intent("com.android.settings.TTS_SETTINGS")) } catch (e: ActivityNotFoundException) {
        Toast.makeText(this, "请在系统设置里搜索“文字转语音”", Toast.LENGTH_LONG).show()
    }
}

fun pill(fill: Int, stroke: Int, radius: Float, ripple: Int): RippleDrawable {
    val shape = GradientDrawable().apply { cornerRadius = radius; setColor(fill); if (stroke != 0) setStroke((radius / 16).toInt().coerceAtLeast(2), stroke) }
    val mask = GradientDrawable().apply { cornerRadius = radius; setColor(Color.WHITE) }
    return RippleDrawable(ColorStateList.valueOf(withAlpha(ripple, 40)), shape, mask)
}

fun withAlpha(c: Int, a: Int) = (c and 0xFFFFFF) or (a shl 24)
val transparent get() = ColorDrawable(Color.TRANSPARENT)

/** 自定义定时：几分钟后停 */
fun Activity.pickMinutes(set: (Int) -> Unit) {
    val pick = NumberPicker(this).apply { minValue = 1; maxValue = 300; value = 45; wrapSelectorWheel = false }
    AlertDialog.Builder(this).setTitle("多少分钟后停止").setView(FrameLayout(this).apply {
        addView(pick, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
    }).setNegativeButton("取消", null).setPositiveButton("确定") { _, _ -> pick.clearFocus(); set(pick.value) }.show()
}
