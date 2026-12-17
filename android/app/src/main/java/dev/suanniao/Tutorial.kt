package dev.suanniao

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.TypefaceSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewTreeObserver
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.suanniao.Overlays.Btn
import dev.suanniao.Overlays.Style
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 使用教程：整屏，左右滑或点下面的按钮翻页。每页上面一幅会动的小画，下面几句大白话。
 * 页：欢迎 · 在电脑上打开蒜鸟 · 选连接方式 · （蓝牙：配对 · 选电脑｜局域网：扫码） · 触控板 · 按键 · 语音 · 语音识别用哪个 ·
 * 换电脑 · ⋯ 菜单 · 准备好了
 * 只走选中的那条路：没走的页不显示、不算圆点（还没选时按蓝牙那条算）；没选之前翻不过选择页
 * - 第一次打开时自动出来（firstRun）：连电脑那几步就在这里做，做完的打上勾；「跳过」「开始使用」都进主界面
 * - ⋯ 菜单里能再看：右上角是「关闭」，最后一页是「完成」
 * 小画按 300×240 的设计尺寸画，等比缩放放在正中；关了系统动画时停在有代表性的一帧
 */
class Tutorial(private val host: Setup.Host, internal val overlays: Overlays, private val setup: Setup) {
    internal val context get() = host.context
    internal val palette = overlays.palette
    internal val density = context.resources.displayMetrics.density
    internal fun dp(v: Float) = (v * density).toInt()
    internal fun dpf(v: Float) = v * density
    private val prefs get() = context.getSharedPreferences(LinkService.PREFS, Context.MODE_PRIVATE)

    private var screen: Overlays.Screen? = null

    /** 第一次打开时自动出来的那次（不是从 ⋯ 菜单打开的） */
    var firstRun = false
        private set
    val isOpen get() = screen?.closed == false

    /** 看过（或跳过）了，以后不再自动出来 */
    val seen get() = prefs.getBoolean(KEY_SEEN, false)

    internal var current = 0

    /** 翻到过触控板那页：回到主界面就不用再弹手势说明 */
    private var reachedPad = false

    internal val birdImage: Bitmap by lazy {
        BitmapFactory.decodeResource(context.resources, R.drawable.tutorial_bird).apply { setHasMipMap(true) }
    }

    private lateinit var root: FrameLayout
    private lateinit var column: LinearLayout
    internal lateinit var topBar: FrameLayout
    private lateinit var dots: Dots
    internal lateinit var corner: TextView
    private lateinit var pager: Pager
    private lateinit var nav: NavBar
    /** 所有页（搭一次） */
    internal val allPages = ArrayList<PageView>()
    /** 现在要走的页（按选的连接方式），翻页、圆点都按它 */
    internal val pages = ArrayList<PageView>()
    internal val last get() = pages.size - 1

    /** 选的连接方式：null 还没选 */
    internal enum class Mode { BT, LAN }
    internal var mode: Mode? = null
    private lateinit var choicePage: PageView
    private lateinit var pairPage: PageView
    private lateinit var pickPage: PageView
    private lateinit var lanPage: PageView
    /** 蓝牙那条路的主路：扫码配对（配对 + 选电脑一步做完）；btManual 时换成原来的配对、选电脑两页 */
    private lateinit var btScanPage: PageView
    private var btManual = false
    private lateinit var padPage: PageView
    private lateinit var btOption: OptionCard
    private lateinit var lanOption: OptionCard
    private lateinit var nextLine: TextView
    private lateinit var pathNote: TextView
    // 「语音识别用哪个」那页：豆包（默认）还是本地模型，选本地就开始下模型
    internal lateinit var voiceChoicePage: PageView
    private lateinit var doubaoCard: VoiceCard
    private lateinit var localCard: VoiceCard
    private val modelListener = ModelStore.Listener { if (isOpen) updateVoice() }
    /** 画里用的状态（updateVoice 时记下，画的时候不再每帧去查文件） */
    internal var voiceNow: String? = null
    internal var modelHave = false
    internal var modelBusy = false
    internal var modelPct = 0
    private lateinit var batteryHolder: FrameLayout
    private var batteryKey: String? = null
    internal val limeBg get() = if (palette.dark) 0xFF33441A.toInt() else 0xFFDCF7A1.toInt()
    internal val limeInk get() = if (palette.dark) 0xFFB9EC6A.toInt() else 0xFF3D5C0E.toInt()

    // 连电脑那几页里跟着状态变的部分
    private lateinit var phoneStep: TextView
    private lateinit var pairHolder: FrameLayout
    private lateinit var pickHolder: FrameLayout
    private lateinit var lanHolder: FrameLayout
    private lateinit var btScanHolder: FrameLayout
    private var btScanKey: String? = null
    private lateinit var doneNote: View
    private lateinit var pairScene: PairScene
    private lateinit var pickScene: PickScene
    private var pairKey: String? = null
    private var pickKey: String? = null
    private var lanKey: String? = null

    // ───────── 打开、关上 ─────────

    fun show(firstRun: Boolean, page: Int = 0) {
        if (isOpen) {
            pager.settle(page.coerceIn(0, last))
            return
        }
        this.firstRun = firstRun
        btManual = false
        // 从菜单打开：按现在在用的方式先选好
        mode = if (firstRun) null else when {
            host.lanName() != null && (host.savedAddress() == null || host.lanConnected()) -> Mode.LAN
            host.savedAddress() != null -> Mode.BT
            else -> null
        }
        build()
        ModelStore.addListener(modelListener)
        updateVoice()
        val target = page.coerceIn(0, last)
        current = target
        reachedPad = target >= pages.indexOf(padPage)
        if (pages.getOrNull(target) === voiceChoicePage) prefs.edit().putBoolean(VoiceEngine.KEY_TOLD, true).apply()
        update(animate = false)
        screen = overlays.screen(root).apply {
            onBack = { back() }
            onDismiss = { closed() }
        }
        pager.jump(target)
        nav.setLabel(labelFor(target), animate = false)
        intro()
    }

    fun close() {
        screen?.dismiss()
        screen = null
    }

    /** 权限、配对、选好的电脑可能变了：连电脑那几页跟着变 */
    fun refresh() {
        if (isOpen) update(animate = true)
    }

    private fun closed() {
        val edit = prefs.edit().putBoolean(KEY_SEEN, true)
        if (reachedPad) edit.putBoolean(KEY_GUIDE_SEEN, true)
        edit.apply()
        ModelStore.removeListener(modelListener)
        screen = null
    }

    /** 返回键：往前翻一页。第一页上：第一次打开时退到后台（还没进过主界面），从菜单打开的就关掉 */
    internal fun back() {
        when {
            current > 0 -> pager.settle(current - 1)
            firstRun -> (context as? Activity)?.moveTaskToBack(true)
            else -> close()
        }
    }

    /** 「跳过」「开始使用」「关闭」「完成」 */
    private fun finish() {
        if (firstRun) host.finishOnboarding() else close()
    }

    internal fun primary() {
        when {
            blocked(current) -> Ui.buzz(root, Ui.Buzz.TICK)
            current < last -> pager.settle(current + 1)
            else -> finish()
        }
    }

    /** 选择页还没选：翻不过去 */
    internal fun blocked(i: Int) = mode == null && pages.getOrNull(i) === choicePage

    /** 选了连接方式：换要走的页、圆点、按钮、选择页上的卡片 */
    internal fun choose(m: Mode) {
        if (mode == m) return
        mode = m
        Ui.buzz(root, Ui.Buzz.TAP)
        reroute()
    }

    /** 扫码配对那页底下「改用系统蓝牙配对」/ 配对页底下「改回扫码配对」：原地换成另一套页，停在同一个位置 */
    private fun useManual(on: Boolean) {
        if (btManual == on) return
        btManual = on
        Ui.buzz(root, Ui.Buzz.TAP)
        reroute()
    }

    private fun reroute() {
        route()
        pager.layoutPages()
        nav.setLabel(labelFor(current), animate = true)
        nav.dimTo(blocked(current))
        update(animate = true)
    }

    /** 按选的方式排出要走的页 */
    private fun route() {
        pages.clear()
        allPages.filterTo(pages) {
            when (it) {
                btScanPage -> mode != Mode.LAN && !btManual
                pairPage, pickPage -> mode != Mode.LAN && btManual
                lanPage -> mode == Mode.LAN
                else -> true
            }
        }
        if (::dots.isInitialized) dots.requestLayout()
        btOption.chosen = mode == Mode.BT
        lanOption.chosen = mode == Mode.LAN
        nextLine.text = rich(
            when (mode) {
                Mode.BT -> if (btManual) "**接下来：蓝牙配对 → 选电脑**" else "**接下来：扫一下电脑上的二维码，配上蓝牙**"
                Mode.LAN -> "**接下来：扫一下电脑上的二维码**"
                null -> ""
            },
        )
        nextLine.visibility = if (mode == null) View.GONE else View.VISIBLE
        pathNote.text = rich(
            when (mode) {
                Mode.BT -> "想更快、传文件更方便：点顶上的电脑名 → **扫码连接电脑**，走局域网。"
                Mode.LAN -> "没有网也想用：点顶上的电脑名 → **扫码连接电脑**，蓝牙顺便配上。"
                null -> ""
            },
        )
        pathNote.visibility = if (mode == null) View.GONE else View.VISIBLE
    }

    private fun labelFor(i: Int) = when {
        i == 0 -> "开始"
        blocked(i) -> "先选一种"
        i < last -> "下一步"
        firstRun -> "开始使用"
        else -> "完成"
    }

    /** 翻到了第 i 页（翻页动画一开始就算） */
    internal fun select(i: Int) {
        if (i == current) return
        current = i
        if (i >= pages.indexOf(padPage)) reachedPad = true
        // 翻到过「语音识别用哪个」：说过录音会发到豆包了，第一次用豆包时不用再提醒
        if (pages.getOrNull(i) === voiceChoicePage) prefs.edit().putBoolean(VoiceEngine.KEY_TOLD, true).apply()
        nav.setLabel(labelFor(i), animate = true)
        nav.dimTo(blocked(i))
        Ui.buzz(root, Ui.Buzz.TICK)
    }

    /** 翻页位置变了：圆点、底下按钮、右上角跟着变（pos 是小数，翻到一半时两页各占一半） */
    internal fun moved(pos: Float) {
        dots.pos = pos
        nav.t = pos.coerceIn(0f, 1f)
        val a = (last - pos).coerceIn(0f, 1f)
        corner.alpha = a
        corner.isEnabled = a > 0.5f
        corner.visibility = if (a > 0f) View.VISIBLE else View.INVISIBLE
    }

    // ───────── 搭界面 ─────────

    private fun build() {
        pages.clear()
        allPages.clear()
        batteryKey = null
        pairKey = null
        pickKey = null
        lanKey = null
        btScanKey = null
        root = object : FrameLayout(context) {
            // 状态栏、导航条有多高，可能等教程出来以后才知道（刚启动、换深浅色重建界面时）：每次排版完对一下
            private val barsWatch = ViewTreeObserver.OnGlobalLayoutListener { fitBars() }

            override fun onAttachedToWindow() {
                super.onAttachedToWindow()
                viewTreeObserver.addOnGlobalLayoutListener(barsWatch)
            }

            override fun onDetachedFromWindow() {
                viewTreeObserver.removeOnGlobalLayoutListener(barsWatch)
                super.onDetachedFromWindow()
            }

            // 从蓝牙设置、权限框回来时窗口重新拿到焦点：刷新连电脑那几步
            override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
                super.onWindowFocusChanged(hasWindowFocus)
                if (hasWindowFocus) refresh()
            }
        }.apply {
            setBackgroundColor(palette.bg)
            isClickable = true
        }
        column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        fitBars()
        root.addView(column, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        topBar = FrameLayout(context)
        dots = Dots(this@Tutorial, context)
        topBar.addView(dots, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.START or Gravity.CENTER_VERTICAL).apply {
            marginStart = dp(28f)
        })
        corner = overlays.text(if (firstRun) "跳过" else "关闭", 14f, 850, palette.sub).apply {
            gravity = Gravity.CENTER
            background = Ui.round(palette.tile, dpf(18f))
            setPadding(dp(16f), dp(8f), dp(16f), dp(8f))
            Ui.springy(this)
            setOnClickListener { finish() }
        }
        topBar.addView(corner, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.END or Gravity.CENTER_VERTICAL).apply {
            marginEnd = dp(16f)
        })
        column.addView(topBar, LinearLayout.LayoutParams(MATCH_PARENT, dp(56f)))

        pager = Pager(this@Tutorial, context)
        buildPages()
        allPages.forEach { pager.addView(it, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)) }
        route()
        column.addView(pager, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        nav = NavBar(this@Tutorial, context)
        nav.dimTo(blocked(current), animate = false)
        column.addView(nav, LinearLayout.LayoutParams(MATCH_PARENT, dp(54f)).apply { setMargins(dp(20f), dp(8f), dp(20f), dp(16f)) })
    }

    /** 上下让出状态栏和导航条（MainActivity 收到 insets 时记在 overlays 里） */
    private fun fitBars() {
        if (column.paddingTop != overlays.insetTop || column.paddingBottom != overlays.insetBottom) {
            column.setPadding(0, overlays.insetTop, 0, overlays.insetBottom)
        }
    }

    private fun buildPages() {
        page(HelloScene(this@Tutorial, context, done = false), 0.56f, center = true) {
            title("欢迎使用蒜鸟")
            para("蒜鸟能把这部手机变成电脑的**触控板**、**快捷键**和**语音输入**。手机和电脑用蓝牙或同一个网络连在一起，不用数据线。", 14f)
            para("跟着往下看，一两分钟就能学会。")
        }
        page(PcScene(this@Tutorial, context), 0.5f) {
            eyebrow("连接电脑 · 第 1 步")
            title("先在电脑上打开蒜鸟")
            para("电脑上也要装好蒜鸟。打开以后，屏幕右下角的托盘里会出现这只小鸟（没看到就点一下托盘的「^」），说明它在等手机来连。")
            para("电脑上的窗口关掉也没关系，托盘里还有小鸟就行。")
        }
        choicePage = page(ChoiceScene(this@Tutorial, context), 0.34f) {
            eyebrow("连接电脑 · 第 2 步")
            title("选一种连接方式")
            para("两种都能用。先选一种连上，另一种以后也能加。")
            btOption = OptionCard(this@Tutorial, context, Mode.BT, "蓝牙", "稳定", "不用网络，在哪都能连", "传文件慢些，大照片会先压缩")
            extra(btOption, 16f)
            lanOption = OptionCard(this@Tutorial, context, Mode.LAN, "局域网", "更快", "手机和电脑连同一个 Wi-Fi 时用", "延迟更低，传文件快得多")
            extra(lanOption, 10f)
            nextLine = para("", 14f)
            para("拿不准就选蓝牙。电脑上的教程也选同一种。", 8f).textSize = 13f
        }
        btScanPage = page(BtScanScene(this@Tutorial, context), 0.36f) {
            eyebrow("连接电脑 · 第 3 步")
            title("扫码配对电脑")
            para("不用去蓝牙设置里搜。扫一次就行，配好自动选上这台电脑，以后打开蒜鸟就会自动连上。")
            step(1, "**电脑**：蒜鸟里点「扫码配对」或「显示二维码」。", 14f)
            step(2, "**手机**：点下面的「扫码」，对准二维码。")
            step(3, "手机弹出**「配对」**，点一下就好。")
            btScanHolder = holder()
            link("扫不了码？**改用系统蓝牙配对 ›**") { useManual(true) }
        }
        pairScene = PairScene(this@Tutorial, context)
        pairPage = page(pairScene, 0.4f) {
            eyebrow("连接电脑 · 第 3 步")
            title("让手机和电脑蓝牙配对")
            para("配对只要做一次，以后不用再配。")
            step(1, "**手机**：打开蓝牙设置页，停在那一页别退出，电脑才找得到这部手机。", 14f)
            phoneStep = step(2, "")
            step(3, "两边会弹出同一串数字，核对一样后两边都点确认（「配对」或「连接」）。")
            pairHolder = holder()
            link("想省事：**改回扫码配对 ›**") { useManual(false) }
        }
        pickScene = PickScene(this@Tutorial, context)
        pickPage = page(pickScene, 0.46f) {
            eyebrow("连接电脑 · 第 4 步")
            title("在手机上选你的电脑")
            para("从配对过的设备里点你的电脑。选好以后，只要两边都开着蒜鸟，就会自动连上。")
            pickHolder = holder()
        }
        lanPage = page(LanScene(this@Tutorial, context), 0.36f) {
            eyebrow("连接电脑 · 第 3 步")
            title("扫一下电脑上的二维码")
            para("扫一次就行，以后手机和电脑在**同一个网络**里，打开蒜鸟就会自动连上。")
            step(1, "**电脑**：「设置 → 扫码连接 → 显示二维码」。")
            step(2, "**手机**：点下面的「扫码」，对准电脑上的二维码。")
            lanHolder = holder()
            batteryHolder = holder(10f)
            para("连不上？看看是不是同一个 Wi-Fi，或者回上一步选蓝牙。", 12f).textSize = 13f
        }
        val grid = GestureGrid(this@Tutorial, context)
        padPage = page(PadScene(this@Tutorial, context) { grid.highlight(it) }, 0.44f) {
            eyebrow("怎么用 · 触控板")
            title("手指一滑，鼠标就跟着动")
            para("和笔记本电脑的触控板一样用：")
            extra(grid, 14f)
        }
        page(KeysScene(this@Tutorial, context), 0.5f) {
            eyebrow("怎么用 · 按键")
            title("一个键，就是一个快捷键")
            para("点「复制」，电脑就按下 **Ctrl + C**。键角写着「长按」「双击」的，长按、双击还能做另一件事；删除这类键按住不放，会一直删。")
            tip("刚装好时手机上只有语音和触控板。想加按键，在电脑上的蒜鸟里点「**添加按键**」，加好会自动出现在手机上。")
        }
        page(VoiceScene(this@Tutorial, context), 0.5f) {
            eyebrow("怎么用 · 语音输入")
            title("按住说话，字直接打到电脑上")
            para("按住语音键说话，说的话会变成文字，打在电脑上光标所在的地方。")
            para("要说很久，就按住往**上滑**锁定，之后可以松手，说完**点一下**结束。")
            tip("下一页选识别方式：**豆包**联网、最准；**本地**不上传。")
        }
        voiceChoicePage = page(VoiceChoiceScene(this@Tutorial, context), 0.34f) {
            eyebrow("怎么用 · 语音识别")
            title("语音识别用哪个")
            para("语音会**联网发到豆包**识别。\n不想上传，可以下载本地模型。")
            doubaoCard = VoiceCard(this@Tutorial, context, cloud = true)
            extra(doubaoCard, 16f)
            localCard = VoiceCard(this@Tutorial, context, cloud = false)
            extra(localCard, 10f)
            para("以后在「⋯ → 语音识别」里随时能换。", 12f).textSize = 13f
        }
        page(SwitchScene(this@Tutorial, context), 0.52f) {
            eyebrow("怎么用 · 换电脑")
            title("点电脑名，换一台电脑")
            para("「蒜鸟」旁边写着正在用哪台电脑。点它，选另一台，一两秒就连上。")
            tip("扫码连的新电脑会自动加进来；行尾「⋯」能改名、移除。")
        }
        page(MenuScene(this@Tutorial, context), 0.52f) {
            eyebrow("怎么用 · 更多")
            title("其他功能都在右上角的「⋯」里")
            para("调整按键的位置和大小、暂停按键、换一台电脑、再看一遍这个教程，都在这里。")
        }
        page(HelloScene(this@Tutorial, context, done = true), 0.56f, center = true) {
            title("准备好了！")
            para("以后只要电脑上开着蒜鸟，手机打开蒜鸟就会自动连上。", 14f)
            doneNote = tip("还没选电脑也没关系，可以先看看界面，之后点顶上的「＋ 添加电脑」。", 18f)
            pathNote = tip("", 10f)
        }
    }

    internal fun page(scene: TutorialScene, share: Float, center: Boolean = false, fill: PageView.() -> Unit): PageView =
        PageView(this@Tutorial, context, scene, share, center).apply(fill).also { allPages += it }

    /** 刚打开：字一行行浮上来，按钮最后到 */
    internal fun intro() {
        if (!ValueAnimator.areAnimatorsEnabled()) return
        val texts = pages[current].texts
        for (i in 0 until texts.childCount) {
            val v = texts.getChildAt(i)
            v.alpha = 0f
            v.translationY = dpf(16f)
            v.animate().alpha(1f).translationY(0f).setStartDelay(120L + 70L * i).setDuration(560).setInterpolator(Ui.EASE).start()
        }
        nav.alpha = 0f
        nav.translationY = dpf(16f)
        nav.animate().alpha(1f).translationY(0f).setStartDelay(300).setDuration(560).setInterpolator(Ui.EASE).start()
        topBar.alpha = 0f
        topBar.animate().alpha(1f).setStartDelay(180).setDuration(500).setInterpolator(Ui.EASE).start()
    }

    // ───────── 语音识别用哪个 ─────────

    /** 选了豆包（默认）还是本地；选了系统引擎（菜单里）两个都不勾 */
    private fun voiceChoice(): String? {
        val e = VoiceEngine.get(context)
        return when {
            e == VoiceEngine.DOUBAO -> VoiceEngine.DOUBAO
            VoiceEngine.isLocal(e) -> "local"
            else -> null
        }
    }

    internal fun chooseVoice(cloud: Boolean) {
        val now = voiceChoice()
        if (cloud) {
            if (now != VoiceEngine.DOUBAO) {
                VoiceEngine.set(context, VoiceEngine.DOUBAO)
                Ui.buzz(root, Ui.Buzz.TAP)
            }
        } else {
            if (now != "local") {
                VoiceEngine.set(context, ModelStore.spec(context).name)
                Ui.buzz(root, Ui.Buzz.TAP)
            }
            ModelStore.start(context) // 已经有了、正在下就什么都不做
        }
        host.voiceEngineChanged()
        updateVoice()
    }

    /** 豆包卡片里的「同时下载本地模型」：没下就开始下，正在下就取消；下好了不动 */
    internal fun toggleBackup() {
        when {
            ModelStore.installed(context) -> return
            ModelStore.downloading -> ModelStore.cancel(context)
            else -> ModelStore.start(context)
        }
        Ui.buzz(root, Ui.Buzz.TAP)
        updateVoice()
    }

    private fun updateVoice() {
        if (!::doubaoCard.isInitialized) return
        val choice = voiceChoice()
        val have = ModelStore.installed(context)
        val busy = ModelStore.downloading
        voiceNow = choice
        modelHave = have
        modelBusy = busy
        modelPct = ModelStore.percent(context)
        val err = ModelStore.error
        val pct = if (busy) ModelStore.percent(context) / 100f else null
        val size = ModelStore.sizeText(context)
        doubaoCard.set(
            chosen = choice == VoiceEngine.DOUBAO,
            line1 = "联网识别，录音发到豆包",
            line2 = "口音、方言、中英混说都认得",
            backup = when {
                have -> "已装好，没网时自动用它"
                busy -> ModelStore.progressText(context)
                err != null -> "没下成：$err"
                else -> "没网时自动用它 · $size"
            },
            backupOn = have || busy,
            progress = if (choice == VoiceEngine.DOUBAO) pct else null,
        )
        val local = choice == "local"
        localCard.set(
            chosen = local,
            line1 = when {
                have -> "已装好，不用联网"
                local && busy -> ModelStore.progressText(context)
                local && err != null -> "没下成：$err"
                else -> "下载模型$size，不联网"
            },
            line2 = when {
                have -> "错字比豆包多一些"
                local && busy -> "可以先往下看，装好自动用"
                local && err != null -> "点这里再试一次"
                else -> "错字多一些，建议连 Wi-Fi 下"
            },
            backup = null,
            backupOn = false,
            progress = if (local) pct else null,
        )
    }

    // ───────── 连电脑那几步的状态 ─────────

    private fun update(animate: Boolean) {
        val perm = host.hasBluetoothPermission()
        val paired = setup.pairedComputers().size
        val address = host.savedAddress()
        val name = host.savedName()
        val phone = setup.phoneName(perm) ?: "这部手机"
        phoneStep.text = rich("**电脑**：打开「设置 → 蓝牙和其他设备 → 添加设备 → 蓝牙」，在列表里点「**$phone**」。")
        pairScene.phoneName = phone
        pickScene.name = name

        val pairNow = when {
            !perm -> "perm"
            paired == 0 -> "none"
            else -> "done $paired"
        }
        if (pairNow != pairKey) {
            if (animate && pairNow.startsWith("done") && pairKey?.startsWith("done") == false) Ui.buzz(root, Ui.Buzz.CONFIRM)
            swap(pairHolder, pairCard(perm, paired), animate && pairKey != null)
            pairKey = pairNow
        }
        val pickNow = when {
            !perm -> "perm"
            address == null -> "none ${paired == 0}"
            else -> "done $address $name"
        }
        if (pickNow != pickKey) {
            if (animate && pickNow.startsWith("done") && pickKey?.startsWith("done") == false) Ui.buzz(root, Ui.Buzz.CONFIRM)
            swap(pickHolder, pickCard(perm, paired, address, name), animate && pickKey != null)
            pickKey = pickNow
        }
        // 扫码配对那页：选好的电脑配上了就打勾（连着蓝牙写「已用蓝牙连上」）；手机上弹着「配对」时转圈
        val bonded = address != null && setup.pairedComputers().any { it.address.equals(address, ignoreCase = true) }
        val btScanNow = when {
            !perm -> "perm"
            host.btPairing() -> "pairing"
            bonded && host.btConnected() -> "up $name"
            bonded -> "done $name"
            else -> "none"
        }
        if (btScanNow != btScanKey) {
            if (animate && (btScanNow.startsWith("up") || btScanNow.startsWith("done")) && btScanKey?.let { it == "none" || it == "pairing" } == true) {
                Ui.buzz(root, Ui.Buzz.CONFIRM)
            }
            swap(btScanHolder, btScanCard(btScanNow, name), animate && btScanKey != null)
            btScanKey = btScanNow
        }
        val lanName = host.lanName()
        val lanUp = lanName != null && host.lanConnected()
        val lanNow = if (lanName == null) "none" else "done $lanUp $lanName"
        if (lanNow != lanKey) {
            if (animate && lanName != null && lanKey == "none") Ui.buzz(root, Ui.Buzz.CONFIRM)
            swap(lanHolder, lanCard(lanName, lanUp), animate && lanKey != null)
            lanKey = lanNow
        }
        doneNote.visibility = if (address == null && lanName == null) View.VISIBLE else View.GONE
        // 后台还被限制着（小米：省电策略不是「无限制」）：息屏、切走一会儿局域网会被系统掐断
        val batteryNow = if (BackgroundGuide.worthOpening(context)) "ask" else "free"
        if (batteryNow != batteryKey) {
            batteryHolder.visibility = if (batteryNow == "free") View.GONE else View.VISIBLE
            if (batteryNow == "ask") {
                swap(batteryHolder, stepCard(false, "让局域网在后台也连着", BackgroundGuide.howTo(), Btn("去设置") { host.openBatterySettings() }), animate && batteryKey != null)
            }
            batteryKey = batteryNow
        }
    }

    /** 换卡片：旧的淡出，新的稍后从下面浮上来 */
    internal fun swap(holder: FrameLayout, next: View, animate: Boolean) {
        val old = List(holder.childCount) { holder.getChildAt(it) }
        holder.addView(next, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        if (!animate || !ValueAnimator.areAnimatorsEnabled()) {
            old.forEach(holder::removeView)
            return
        }
        old.forEach { v ->
            v.animate().alpha(0f).setStartDelay(0).setDuration(140).setInterpolator(Ui.EASE).withEndAction { holder.removeView(v) }.start()
        }
        next.alpha = 0f
        next.translationY = dpf(8f)
        next.animate().alpha(1f).translationY(0f).setStartDelay(90).setDuration(360).setInterpolator(Ui.EASE).start()
    }

    private fun pairCard(perm: Boolean, paired: Int): View = when {
        !perm -> permCard()
        paired == 0 -> action(Btn("打开手机蓝牙设置", Style.PRIMARY) { host.openBluetoothSettings() }, "配好以后回到这里，这一步会打上勾。")
        else -> doneCard("已和 $paired 台电脑配对", "可以下一步了", Btn("再配一台") { host.openBluetoothSettings() })
    }

    private fun pickCard(perm: Boolean, paired: Int, address: String?, name: String?): View = when {
        !perm -> permCard()
        address == null -> action(
            Btn("选择电脑", Style.PRIMARY) { pick() },
            if (paired == 0) "还没配对过电脑的话，先回上一步配对。" else "列表里只有配对过的电脑。",
        )
        else -> doneCard(if (name != null) "已选：$name" else "已选好电脑", "连上后通知栏会显示连接状态", Btn("换一台") { pick() })
    }

    /** 扫码那页：没扫过是空圈 +「扫码」；扫过了打勾，写着连没连上 */
    private fun lanCard(name: String?, up: Boolean): View = when {
        name == null -> stepCard(false, "还没扫码", "扫好了这里会打勾", Btn("扫码", Style.PRIMARY) { host.scanComputer(Setup.ScanFor.LAN) })
        up -> stepCard(true, "已用局域网连上", name, Btn("重扫") { host.scanComputer(Setup.ScanFor.LAN) })
        else -> stepCard(true, "已扫码绑定「$name」", "在同一个网络里会自动连上", Btn("重扫") { host.scanComputer(Setup.ScanFor.LAN) })
    }

    /** 扫码配对那页：没配是空圈 +「扫码」，等确认时转圈，配上了打勾、写连没连上 */
    private fun btScanCard(state: String, name: String?): View {
        val scan = { host.scanComputer(Setup.ScanFor.BT) }
        return when {
            state == "perm" -> permCard()
            state == "pairing" -> stepCard(false, "正在配对…", "在弹出的窗口里点「配对」", null, spinning = true)
            state.startsWith("up") -> stepCard(true, "已用蓝牙连上", name ?: "电脑", Btn("换一台") { scan() })
            state.startsWith("done") -> stepCard(true, if (name != null) "已配对「$name」" else "已配对", "两边都开着蒜鸟就会自动连上", Btn("换一台") { scan() })
            else -> stepCard(false, "还没配对", "配好了这里会打勾", Btn("扫码", Style.PRIMARY) { scan() })
        }
    }

    private fun pick() {
        setup.showPicker { address, name ->
            host.chooseComputer(address, name)
            refresh()
        }
    }

    /** 一个大按钮，下面一行小字 */
    private fun action(btn: Btn, note: String) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        addView(overlays.button(btn), LinearLayout.LayoutParams(MATCH_PARENT, dp(48f)))
        addView(overlays.text(note, 12.5f, 650, palette.sub).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setLineSpacing(dpf(2f), 1f)
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10f) })
    }

    internal fun card() = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = Ui.round(palette.tile, dpf(20f), Ui.hairline(context).toInt(), palette.line)
        setPadding(dp(16f), dp(14f), dp(16f), dp(14f))
    }

    /** 要权限前先说清楚拿来干什么 */
    private fun permCard() = card().apply {
        addView(overlays.text("先允许使用蓝牙", 15.5f, 850, palette.fg))
        addView(overlays.text("蒜鸟要用「附近的设备」权限，才能通过蓝牙连上你选的那台电脑；不会扫描、连接别的设备。", 13f, 650, palette.sub).apply {
            setLineSpacing(dpf(3f), 1f)
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6f) })
        addView(overlays.button(Btn("允许使用蓝牙", Style.PRIMARY) { host.askBluetoothPermission() }),
            LinearLayout.LayoutParams(MATCH_PARENT, dp(46f)).apply { topMargin = dp(14f) })
    }

    /** 这一步做完了：勾 + 一句话 + 一个小按钮（再来一次） */
    private fun doneCard(title: String, sub: String, btn: Btn): View = stepCard(true, title, sub, btn)

    /** 一步的卡片：做完了是勾，还没做是一个空圈，正在做是转圈（没有按钮） */
    private fun stepCard(done: Boolean, title: String, sub: String, btn: Btn?, spinning: Boolean = false): View = card().apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val badge = when {
            done -> DoneBadge(this@Tutorial, context)
            spinning -> SpinBadge(this@Tutorial, context)
            else -> View(context).apply { background = Ui.round(0, dpf(15f), dp(1.6f), palette.line) }
        }
        addView(badge, LinearLayout.LayoutParams(dp(30f), dp(30f)))
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(overlays.text(title, 15.5f, 850, palette.fg).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
            addView(overlays.text(sub, 12.5f, 650, palette.sub).apply { setPadding(0, dp(3f), 0, 0) })
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(12f) })
        if (btn != null) addView(overlays.button(btn).apply {
            textSize = 13.5f
            setPadding(dp(14f), 0, dp(14f), 0)
        }, LinearLayout.LayoutParams(WRAP_CONTENT, dp(36f)).apply { marginStart = dp(10f) })
    }

    /** **粗体** 的部分用黑字、粗一点 */
    internal fun rich(s: String): CharSequence {
        val out = SpannableStringBuilder()
        s.split("**").forEachIndexed { i, part ->
            val start = out.length
            out.append(if (i % 2 == 1) glue(part) else part)
            if (i % 2 == 1) {
                out.setSpan(ForegroundColorSpan(palette.fg), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                out.setSpan(TypefaceSpan(Ui.font(context, 850)), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        return out
    }

    /** 加粗的词别从中间断行（「语／音输入」）：空格换成不断行的，字和字之间夹上 WORD JOINER。带 emoji 的（手机名）不动 */
    private fun glue(s: String): String {
        if (s.any { it.isSurrogate() || it == '‍' }) return s
        return s.replace(' ', ' ').toList().joinToString("⁠")
    }



    internal companion object {
        const val KEY_SEEN = "tutorial_seen"

        /** 和 MainActivity 里的同名：看过触控板那页就不再弹手势说明 */
        const val KEY_GUIDE_SEEN = "gesture_guide_seen"


        /** 触控板每个手势演示多久 */
        const val G = 2700f

        const val CODE = "385 216"

        val GESTURES = listOf(
            Triple(GestureIcon.MOVE, "单指滑动", "移动鼠标"),
            Triple(GestureIcon.TAP, "单指轻点", "左键"),
            Triple(GestureIcon.SCROLL, "双指滑动", "滚动"),
            Triple(GestureIcon.RIGHT, "双指轻点", "右键"),
            Triple(GestureIcon.MIDDLE, "三指轻点", "中键"),
            Triple(GestureIcon.DRAG, "点一下再按住拖", "拖动"),
        )

        /** 换电脑那页：从哪台换到哪台 */
        const val SWITCH_FROM = "办公室电脑"
        const val SWITCH_TO = "家里的电脑"

        /** 选电脑那幅画里另外两台 */
        val OTHERS = arrayOf("客厅的电脑", "办公室电脑")

        /** 触控板那幅画里文档每行的长短、右键菜单每行的长短 */
        val DOC = floatArrayOf(52f, 92f, 84f, 96f, 60f, 88f, 94f, 72f, 90f, 80f, 96f, 66f, 86f, 78f, 92f, 70f)
        val MENU = floatArrayOf(34f, 28f, 38f, 24f)

        val SPARKS = floatArrayOf(96f, 30f, 212f, 212f, 30f, 150f, 270f, 132f)
        val BUBBLES = floatArrayOf(54f, 92f, 246f, 62f, 238f, 170f)

        /** 彩纸用 logo 里的颜色 */
        val CONFETTI = intArrayOf(0xFF9BE03A.toInt(), 0xFFC47BD6.toInt(), 0xFFFF8AA2.toInt(), 0xFFFFB84E.toInt(), 0xFF5DB4F0.toInt())
    }
}

