package dev.suanniao

import dev.suanniao.MainActivity.Companion.KEY_GUIDE_SEEN
import dev.suanniao.MainActivity.Companion.KEY_LIVE_TYPING
import dev.suanniao.MainActivity.Companion.KEY_PENDING_TEXT
import dev.suanniao.MainActivity.Companion.MIN_PC_VERSION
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

// ───────── 没发出去的话：存在手机上，连上后问发不发 ─────────

internal fun MainActivity.pendingText(): String = prefs.getString(KEY_PENDING_TEXT, "").orEmpty()

internal fun MainActivity.count(text: String) = text.codePointCount(0, text.length)

/** 语音没发出去的字，接在之前没发的后面存起来 */
internal fun MainActivity.stash(text: String) {
    if (text.isEmpty()) return
    val old = pendingText()
    val joined = when {
        old.isEmpty() -> text
        old.last().code < 128 && old.last().isLetterOrDigit() && text.first().code < 128 && text.first().isLetterOrDigit() -> "$old $text"
        else -> old + text
    }
    prefs.edit().putString(KEY_PENDING_TEXT, joined).apply()
    pendingFresh = true
    updateBanner()
    menuSheet?.refresh()
    pendingSheet?.refresh()
    if (!connected) say("未连接电脑 · 说的 ${count(joined)} 字存在手机上了，连上后可以发")
}

internal fun MainActivity.clearPending() {
    prefs.edit().remove(KEY_PENDING_TEXT).apply()
    pendingFresh = false
    updateBanner()
    menuSheet?.refresh()
}

/** 连上了、说完了：有没发出去的话就弹面板问（force = 刚连上，不管之前问没问过） */
internal fun MainActivity.maybeOfferPending(force: Boolean) {
    if (!connected || pendingText().isEmpty()) return
    if (!force && !pendingFresh) return
    if (!resumed || editor != null || overlays.isOpen || anyVoiceBusy()) return
    showPendingSheet()
}

internal fun MainActivity.showPendingSheet() {
    pendingSheet?.takeIf { !it.closed }?.let { it.refresh(); return }
    pendingFresh = false
    discardArmed = false
    lateinit var sheet: Overlays.Sheet
    sheet = overlays.sheet build@{
        val text = pendingText()
        if (text.isEmpty()) {
            header("没有没发出去的话")
            return@build
        }
        header(
            "刚才说的 ${count(text)} 字没发出去",
            if (connected) "打在电脑当前的窗口里" else "连上后才能发送，可以先复制",
        )
        view(overlays.text(text, 15f, 650, palette.fg).apply {
            setLineSpacing(dp(3).toFloat(), 1f)
            maxLines = 10
            ellipsize = TextUtils.TruncateAt.END
            background = Ui.round(palette.bg, dp(16).toFloat())
            setPadding(dp(16), dp(14), dp(16), dp(14))
            setTextIsSelectable(true)
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { setMargins(dp(20), dp(4), dp(20), dp(4)) })
        buttons(
            Btn(if (discardArmed) "确定丢弃？" else "丢弃", Style.DANGER) {
                if (discardArmed) {
                    clearPending()
                    sheet.dismiss()
                    flash("已丢弃", 1600)
                } else {
                    discardArmed = true
                    sheet.refresh()
                    main.postDelayed({
                        if (discardArmed && !sheet.closed) {
                            discardArmed = false
                            sheet.refresh()
                        }
                    }, 3000)
                }
            },
            Btn("复制") {
                getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("蒜鸟", text))
                flash("已复制 ${count(text)} 字", 1600)
            },
            Btn(if (connected) "发送" else "未连接", Style.PRIMARY, enabled = connected) { sendPending(sheet) },
        )
    }
    sheet.onDismiss = { if (pendingSheet === sheet) pendingSheet = null }
    pendingSheet = sheet
}

internal fun MainActivity.sendPending(sheet: Overlays.Sheet) {
    val text = pendingText()
    if (text.isEmpty()) return sheet.dismiss()
    if (link?.send(JSONObject().put("t", "text").put("s", text)) == true) {
        clearPending()
        sheet.dismiss()
        Ui.buzz(root, Ui.Buzz.CONFIRM)
        flash("已发送 ${count(text)} 字", 1800)
    } else {
        Ui.buzz(root, Ui.Buzz.REJECT)
        say("没发出去：未连接电脑")
        sheet.refresh()
    }
}

// ───────── ⋯ 菜单（自绘的底部面板） ─────────

internal fun MainActivity.showMenu() {
    if (overlays.isOpen) return
    lateinit var sheet: Overlays.Sheet
    sheet = overlays.sheet(menuBody) { buildMenu(this) }
    menuBody = sheet.body
    sheet.onDismiss = { if (menuSheet === sheet) menuSheet = null }
    menuSheet = sheet
}

internal fun MainActivity.buildMenu(s: Overlays.Sheet) = with(s) {
    header("蒜鸟", if (connected) "已连接 · ${pcName() ?: "电脑"}" + (status.via?.let { " · $it" } ?: "") else baseText())
    val pending = pendingText()
    if (pending.isNotEmpty()) {
        row("刚才没发出去的 ${count(pending)} 字", if (connected) "发送、复制或丢弃" else "连上后发送，或先复制") {
            s.dismiss()
            showPendingSheet()
        }
    }
    row("调整布局", "拖动模块、改大小") {
        s.dismiss()
        startEditing()
    }
    val pend = link?.pendingEnabled
    toggle(
        "暂停按键",
        when {
            pend != null -> if (pend) "正在恢复…" else "正在暂停…"
            !connected -> "连上电脑后才能用"
            mappingPaused -> "已暂停 · 触控板和语音照常"
            else -> "触控板和语音照常"
        },
        checked = if (pend != null) !pend else mappingPaused,
        enabled = connected && pend == null,
    ) { on -> requestEnabled(!on) }
    row("发文件到电脑", if (connected) "照片、文档，相册里分享也行" else "连上电脑后才能用", enabled = connected) {
        s.dismiss()
        pickFiles()
    }

    section("语音识别")
    val engine = VoiceEngine.get(this@buildMenu)
    val models = LocalAsr.models(this@buildMenu)
    val model = chosenModel()
    radio("豆包识别 · 最准", if (models.isNotEmpty()) "联网 · 没网自动用本地" else "联网 · 录音发到豆包", engine == VoiceEngine.DOUBAO) {
        prefs.edit().putBoolean(VoiceEngine.KEY_TOLD, true).apply()
        chooseAsr(VoiceEngine.DOUBAO)
        s.refresh()
    }
    models.forEach { m ->
        radio(modelTitle(m), modelSubtitle(m), VoiceEngine.isLocal(engine) && m == model) {
            chooseAsr(m.name)
            s.refresh()
        }
    }
    // 本地模型（快）还没下：点这一行 = 选它并开始下；点「下载」= 只下（还用豆包，没网时退回它）
    val spec = runCatching { ModelStore.spec(this@buildMenu) }.getOrNull()
    if (spec != null && models.none { it.name == spec.name }) {
        val busy = ModelStore.downloading
        val err = ModelStore.error
        radio(
            "本地识别 · 快",
            when {
                busy -> ModelStore.progressText(this@buildMenu)
                err != null -> "没下成：$err"
                else -> "没下载 · ${ModelStore.sizeText(this@buildMenu)}"
            },
            engine == spec.name,
            action = if (busy) "取消" else if (err != null) "重试" else "下载",
            onAction = {
                if (ModelStore.downloading) ModelStore.cancel(this@buildMenu) else startModelDownload()
                s.refresh()
            },
            progress = if (busy) ModelStore.percent(this@buildMenu) / 100f else null,
        ) {
            chooseAsr(spec.name)
            startModelDownload()
            s.refresh()
        }
    }
    radio("系统引擎（联网，无标点）", "手机自带，一句一句出字", engine == VoiceEngine.SYSTEM) {
        chooseAsr(VoiceEngine.SYSTEM)
        s.refresh()
    }
    toggle("边说边打字", "说一段打一段，关掉就整句发", prefs.getBoolean(KEY_LIVE_TYPING, true)) { on ->
        prefs.edit().putBoolean(KEY_LIVE_TYPING, on).apply()
        applyVoiceSettings()
    }

    divider()
    val pcs = Computers.load(this@buildMenu).list.size
    row("切换电脑", if (pcs == 0) "还没有电脑" else (savedName() ?: "没在用") + " · 共 $pcs 台") {
        s.dismiss()
        showComputers()
    }
    if (lanBound() && BackgroundGuide.worthOpening(this@buildMenu)) {
        row("后台保持局域网", "息屏也不断开") {
            s.dismiss()
            openBatterySettings()
        }
    }
    row("使用教程", "怎么连电脑、怎么用") {
        s.dismiss()
        setup.showTutorial()
    }
    row("手势说明", "触控板怎么点、滚、拖") {
        s.dismiss()
        showGestureGuide()
    }
    // 点了马上查一次：有新版本就关掉菜单弹更新面板，没有就只改这行的小字
    row("检查更新", updater.menuLine(), trailing = null) { updater.menuTapped() }
    toggle("自动检查更新", "打开 App 时查一下", updater.autoCheck) { on -> updater.autoCheck = on }
    row("关于", aboutLine(), trailing = null) {
        aboutOpen = !aboutOpen
        s.refresh()
    }
    if (aboutOpen) {
        aboutDetails().forEach { line ->
            view(overlays.text(line, 13f, 650, palette.sub).apply {
                setLineSpacing(dp(2).toFloat(), 1f)
                setPadding(dp(24), dp(2), dp(24), dp(6))
            })
        }
        row("开源许可", "开源软件、语音模型和字体") {
            s.dismiss()
            showLicenses()
        }
    }
    row("调试", if (debugOpen) "给开发看的" else "测延迟、电脑后台内存", trailing = null) {
        debugOpen = !debugOpen
        s.refresh()
    }
    if (debugOpen) {
        row("测延迟", latencyText ?: "连发 100 次看来回多久", trailing = null) { latencyTest() }
        row("电脑后台内存", memText ?: "看看占了多少", trailing = null) { askMemory() }
    }
    if (status.phase != Phase.OFF) {
        divider()
        row("断开连接", "下次打开 App 再连", trailing = null) {
            s.dismiss()
            disconnect()
        }
    }
}

internal fun MainActivity.modelTitle(m: LocalAsr.Model) = when {
    "480" in m.name -> "本地识别 · 快"
    "960" in m.name -> "本地识别 · 更准"
    else -> "本地识别 · ${m.name}"
}

internal fun MainActivity.modelSubtitle(m: LocalAsr.Model) = when {
    "480" in m.name -> "不用联网，带标点，出字快"
    "960" in m.name -> "出字慢一点，错字少一点"
    else -> "不用联网"
}

internal fun MainActivity.aboutLine(): String {
    val pc = link?.pcApp
    return "App ${BuildConfig.VERSION_NAME}" + if (pc != null) " · 电脑端 $pc" else ""
}

internal fun MainActivity.aboutDetails(): List<String> {
    val lines = mutableListOf("手机 App：${BuildConfig.VERSION_NAME}")
    val host = link?.pcHost
    val app = link?.pcApp
    lines += when {
        host != null || app != null -> "电脑：${host ?: pcName() ?: "未知"} · 蒜鸟 ${app ?: "未知版本"}"
        else -> "电脑：${pcName() ?: "还没连过"}"
    }
    if (app != null && older(app, MIN_PC_VERSION)) lines += "电脑端较旧，更新到 $MIN_PC_VERSION 才能暂停按键、确认同步"
    return lines
}

internal fun MainActivity.latencyTest() {
    val l = link
    if (l == null || !connected) {
        latencyText = "未连接电脑，测不了"
        menuSheet?.refresh()
        return
    }
    latencyText = "正在测…（大约 3 秒）"
    menuSheet?.refresh()
    l.latencyBurst(100)
    main.postDelayed({
        latencyText = l.rttSummary(100) ?: "没测到，可能断开了"
        menuSheet?.refresh()
    }, 100 * 20 + 1500L)
}

internal fun MainActivity.askMemory() {
    memText = if (link?.send(JSONObject().put("t", "mem")) == true) "正在问…" else "未连接电脑"
    menuSheet?.refresh()
}

internal fun MainActivity.showGestureGuide() {
    setup.showGestureGuide { prefs.edit().putBoolean(KEY_GUIDE_SEEN, true).apply() }
}

/** 开源软件、语音模型和字体的许可（licenses.txt 最后接 Nunito 字体自带的 OFL 全文） */
internal fun MainActivity.showLicenses() {
    val text = listOf("licenses.txt", "fonts/Nunito-OFL.txt").joinToString("\n\n") { name ->
        runCatching { assets.open(name).bufferedReader().use { it.readText().trim() } }.getOrDefault("")
    }
    overlays.sheet {
        header("开源许可")
        view(overlays.text(text, 12f, 600, palette.sub).apply {
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(dp(24), dp(4), dp(24), dp(16))
        })
    }
}

/** 第一次见到触控板时说明一次手势 */
internal fun MainActivity.maybeShowGestureGuide() {
    if (prefs.getBoolean(KEY_GUIDE_SEEN, false)) return
    if ((0 until grid.childCount).none { grid.getChildAt(it) is TouchpadView }) return
    main.postDelayed({
        if (!prefs.getBoolean(KEY_GUIDE_SEEN, false) && resumed && !overlays.isOpen && editor == null &&
            (0 until grid.childCount).any { grid.getChildAt(it) is TouchpadView }
        ) showGestureGuide()
    }, 900)
}

