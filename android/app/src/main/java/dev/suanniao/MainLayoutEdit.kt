package dev.suanniao

import dev.suanniao.MainActivity.Companion.KEY_PENDING_LAYOUT
import dev.suanniao.MainActivity.Companion.KEY_PENDING_LAYOUT_PC
import android.Manifest
import android.animation.ValueAnimator
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.LayerDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.speech.RecognitionService
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.suanniao.LinkService.Phase
import dev.suanniao.Overlays.Btn
import dev.suanniao.Overlays.Style
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.sin

/**
 * 系统返回手势的排除区。设在根布局上（模块离屏幕边还有十几 dp，设在模块自己身上盖不到屏幕边），
 * 靠边的一直延伸到屏幕边。系统每条边最多让出 200dp：
 * - 平时：每个触控板护 200dp 高的一段，跟着最近一次按下的位置走（手常放在哪就护哪；还没按过时护最下面）
 * - 调整布局：选中的模块中间那一段（LayoutEditor.guardRect），没选中时整个网格
 */
internal fun MainActivity.updateGestureGuard() {
    if (Build.VERSION.SDK_INT < 29 || !gridReady || root.width == 0) return
    val gridAt = IntArray(2)
    val rootAt = IntArray(2)
    grid.getLocationInWindow(gridAt)
    root.getLocationInWindow(rootAt)
    val ox = gridAt[0] - rootAt[0]
    val oy = gridAt[1] - rootAt[1]
    val rects = mutableListOf<Rect>()
    val ed = editor
    if (ed != null) {
        rects += (ed.guardRect() ?: Rect(0, 0, grid.width, grid.height)).apply { offset(ox, oy) }
    } else {
        for (i in 0 until grid.childCount) {
            val pad = grid.getChildAt(i) as? TouchpadView ?: continue
            val band = minOf(pad.height, dp(200))
            val center = if (pad.lastDownY >= 0) pad.lastDownY.toInt() else pad.height - band / 2
            val top = (center - band / 2).coerceIn(0, maxOf(0, pad.height - band))
            rects += Rect(pad.left + ox, pad.top + top + oy, pad.right + ox, pad.top + top + band + oy)
        }
    }
    val edge = dp(48)
    rects.forEach { r ->
        if (r.left < edge) r.left = 0
        if (r.right > root.width - edge) r.right = root.width
    }
    if (rects == guardRects) return // 没变就不打扰系统（横幅动画、拖动时每帧都会排版）
    guardRects = rects
    root.systemGestureExclusionRects = rects
}



internal fun MainActivity.editHint() = when {
    saving -> "正在保存…"
    editChanged -> "调好了点「完成」"
    editor?.selectedId() != null -> "拖边角改大小"
    else -> "点一下选中模块"
}

/** 进入调整：当前页的每个模块显示虚线边框，按键、触控板、语音都暂停（触摸被网格拦下，不会发给电脑） */
internal fun MainActivity.startEditing() {
    if (editor != null) return
    val layout = config.optJSONObject("layout") ?: return
    editPageId = layout.optJSONArray("pages")?.optJSONObject(pageIndex)?.optString("id") ?: return
    // 正在说的话先收尾，按着的键松开，输入框收起键盘
    stopAllVoice()
    releaseKeys()
    currentFocus?.let { focused ->
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(focused.windowToken, 0)
        focused.clearFocus()
    }
    val ed = LayoutEditor(grid, layout.optDouble("snap", 0.25), layout.optDouble("minSize", 0.5), editListener)
    editor = ed
    editChanged = false
    saving = false
    grid.editor = ed
    ed.start()
    showEditBar(true)
    updateGestureGuard()
    Ui.buzz(root, Ui.Buzz.TAP)
}

/** 完成：没改就直接退出；改了就发给电脑，等它说存好了再退出；没连上就先存在手机上 */
internal fun MainActivity.saveEditing() {
    val ed = editor ?: return
    if (saving) return
    if (!ed.changed()) {
        endEditing()
        return
    }
    val modules = JSONArray()
    ed.result().forEach { (id, c) ->
        modules.put(JSONObject().put("id", id).put("x", c.x).put("y", c.y).put("w", c.w).put("h", c.h))
    }
    val msg = JSONObject().put("t", "layout").put("page", editPageId).put("modules", modules)
    if (!connected || link?.send(msg) != true) {
        pendingLayout = msg
        pendingLayoutPc = Computers.load(this).current
        prefs.edit().putString(KEY_PENDING_LAYOUT, msg.toString()).putString(KEY_PENDING_LAYOUT_PC, pendingLayoutPc).apply()
        endEditing()
        say("先存在手机上了，连上电脑后自动保存")
        Ui.buzz(root, Ui.Buzz.CONFIRM)
        return
    }
    saving = true
    updateEditBar()
    showBase(animate = true)
    main.postDelayed(saveTimeout, 5000)
}

/** 连上了：把离线时调好的布局发给电脑 */
internal fun MainActivity.sendPendingLayout() {
    val msg = pendingLayoutHere() ?: return
    if (layoutInFlight) return
    if (link?.send(msg) == true) {
        layoutInFlight = true
        main.removeCallbacks(pendingLayoutTimeout)
        main.postDelayed(pendingLayoutTimeout, 6000)
    }
}

/** 电脑回话：存好了就退出调整（新配置已经先推过来了）；没存上就留在调整里，说明原因 */
internal fun MainActivity.onLayoutSaved(msg: JSONObject) {
    val ok = msg.optBoolean("ok")
    val error = msg.optString("error").ifEmpty { "电脑没有收下" }
    if (layoutInFlight && !saving) {
        layoutInFlight = false
        main.removeCallbacks(pendingLayoutTimeout)
        pendingLayout = null
        pendingLayoutPc = null
        prefs.edit().remove(KEY_PENDING_LAYOUT).remove(KEY_PENDING_LAYOUT_PC).apply()
        if (ok) {
            flash("手机上调的布局已保存到电脑", 2200)
        } else {
            applyConfig(force = true)
            say("电脑没收下刚才在手机上调的布局：$error，已换回电脑上的布局")
        }
        return
    }
    if (!saving) return
    saving = false
    main.removeCallbacks(saveTimeout)
    if (ok) {
        endEditing()
        flash("布局已保存到电脑", 2000)
        Ui.buzz(root, Ui.Buzz.CONFIRM)
    } else {
        updateEditBar()
        showBase(animate = true)
        say("没保存：$error")
    }
}

internal fun MainActivity.cancelEditing() {
    val ed = editor ?: return
    ed.revert()
    endEditing()
}

internal fun MainActivity.confirmDiscardEditing() {
    overlays.dialog(
        "放弃这次调整？",
        "刚才的移动和改大小都会还原。",
        listOf(Btn("继续调整"), Btn("放弃", Style.DANGER) { cancelEditing() }),
    )
}

internal fun MainActivity.endEditing() {
    val ed = editor ?: return
    main.removeCallbacks(saveTimeout)
    ed.stop()
    editor = null
    saving = false
    showEditBar(false)
    // 调整期间电脑推来的新配置（包括刚存好的这份）现在用上并回执；模块已经在位置上了，不播入场动画
    pendingConfig?.let {
        config = it
        link?.ackConfig(it)
    }
    pendingConfig = null
    applyConfig(force = true, animate = false)
    updateBanner()
    updateGestureGuard()
}

internal fun MainActivity.toggleSnap() {
    val ed = editor ?: return
    ed.snap = !ed.snap
    updateEditBar()
    Ui.buzz(snapSwitch, Ui.Buzz.TAP)
    flash(if (ed.snap) "对齐到 1/4 格" else "自由：随意调大小和位置", 2000)
}

/** 顶栏在「平时」和「调整布局」之间切换：新出现的按钮从下面淡入 */
internal fun MainActivity.showEditBar(on: Boolean) {
    val appear = if (on) listOf(cancelButton, snapSwitch, doneButton) else listOf(brand, pcButton, menuButton)
    val vanish = if (on) listOf(brand, pcButton, menuButton, profileTag) else listOf(cancelButton, snapSwitch, doneButton)
    vanish.forEach { it.visibility = View.GONE }
    appear.forEach { v ->
        v.visibility = View.VISIBLE
        v.alpha = 0f
        v.translationY = dp(6).toFloat()
        v.animate().alpha(1f).translationY(0f).setStartDelay(0).setDuration(320).setInterpolator(Ui.SOFT_SPRING).start()
    }
    if (!on) updateProfile(config.optJSONObject("profile"))
    tabs.animate().alpha(if (on) 0.35f else 1f).setStartDelay(0).setDuration(200).start()
    updateEditBar()
    detailPinned = false
    main.removeCallbacks(clearDetail)
    showBase(animate = true)
}

internal fun MainActivity.updateEditBar() {
    val snapOn = editor?.snap != false
    snapSwitch.set(snapOn)
    cancelButton.setTextColor(palette.fg)
    cancelButton.background = Ui.round(palette.tile, dp(15).toFloat(), Ui.hairline(this).toInt() + 1, palette.line)
    doneButton.setTextColor(palette.tile)
    doneButton.background = Ui.round(palette.fg, dp(15).toFloat())
    doneButton.text = if (saving) "保存中…" else "完成"
    doneButton.alpha = if (saving) 0.55f else 1f
}
