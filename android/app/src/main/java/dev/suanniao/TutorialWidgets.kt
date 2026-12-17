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

// ───────── 翻页 ─────────

/** 左右翻页：跟手拖，松手按速度和位置决定翻不翻；两头拉过了有阻尼 */
@SuppressLint("ViewConstructor")
internal class Pager(private val owner: Tutorial, ctx: Context) : FrameLayout(ctx) {
    /** 现在停在第几页（翻页途中是小数） */
    var pos = 0f
        private set
    private var anim: ValueAnimator? = null
    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
    private var tracker: VelocityTracker? = null
    private var downX = 0f
    private var downY = 0f
    private var dragging = false
    private var dragX = 0f
    private var dragPos = 0f
    private var dragPage = 0

    init {
        clipChildren = false // 每页的画会画到页外（视差），整个翻页区在 dispatchDraw 里裁
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val h = View.MeasureSpec.getSize(heightMeasureSpec)
        owner.allPages.forEach { it.fitScene(h) }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        layoutPages()
    }

    override fun dispatchDraw(canvas: Canvas) {
        canvas.save()
        canvas.clipRect(0, 0, width, height)
        super.dispatchDraw(canvas)
        canvas.restore()
    }

    fun jump(page: Int) {
        anim?.cancel()
        pos = page.toFloat()
        layoutPages()
    }

    fun layoutPages() {
        val w = width.toFloat()
        owner.allPages.forEach { p ->
            val i = owner.pages.indexOf(p)
            if (i < 0) { // 没走的那条路
                p.visibility = View.INVISIBLE
                p.onScroll(9f, false)
                return@forEach
            }
            val d = i - pos
            val near = abs(d) < 1f
            p.visibility = if (near) View.VISIBLE else View.INVISIBLE
            p.translationX = d * w
            p.onScroll(d, near)
        }
        owner.moved(pos)
    }

    fun settle(target: Int, velocity: Float? = null) {
        val to = target.coerceIn(0, owner.last).let { if (it > owner.current && owner.blocked(owner.current)) owner.current else it }
        anim?.cancel()
        owner.select(to)
        val from = pos
        val dist = abs(to - from)
        if (dist < 0.001f) {
            pos = to.toFloat()
            layoutPages()
            return
        }
        val w = width.coerceAtLeast(1)
        val ms = if (velocity != null) (4000f * dist * w / abs(velocity)).toLong().coerceIn(220L, 460L)
        else (260f + 220f * dist).toLong().coerceAtMost(480L)
        anim = ValueAnimator.ofFloat(from, to.toFloat()).apply {
            duration = ms
            interpolator = Ui.EASE
            addUpdateListener {
                pos = it.animatedValue as Float
                layoutPages()
            }
            start()
        }
    }

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x
                downY = e.y
                dragging = false
                tracker?.recycle()
                tracker = VelocityTracker.obtain().apply { addMovement(e) }
                // 正在翻页时按住：直接接着拖，不用等滑够距离
                if (anim?.isRunning == true) {
                    anim?.cancel()
                    beginDrag(e.x)
                }
            }
            MotionEvent.ACTION_MOVE -> if (!dragging) {
                tracker?.addMovement(e)
                val dx = abs(e.x - downX)
                val dy = abs(e.y - downY)
                if (dx > slop && dx > dy * 1.2f) beginDrag(e.x)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (!dragging) {
                tracker?.recycle()
                tracker = null
            }
        }
        return dragging
    }

    private fun beginDrag(x: Float) {
        dragging = true
        dragX = x
        dragPos = pos
        dragPage = owner.current
        parent?.requestDisallowInterceptTouchEvent(true)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                tracker?.addMovement(e)
                if (!dragging) {
                    val dx = abs(e.x - downX)
                    val dy = abs(e.y - downY)
                    if (dx > slop && dx > dy * 1.2f) beginDrag(e.x)
                }
                if (dragging) drag(e.x)
            }
            MotionEvent.ACTION_UP -> {
                tracker?.addMovement(e)
                if (dragging) release()
                endTouch()
            }
            MotionEvent.ACTION_CANCEL -> {
                if (dragging) settle(pos.roundToInt())
                endTouch()
            }
        }
        return true
    }

    private fun endTouch() {
        dragging = false
        tracker?.recycle()
        tracker = null
    }

    private fun drag(x: Float) {
        var p = dragPos - (x - dragX) / width.coerceAtLeast(1)
        // 两头拉过了：越拉越费劲
        val max = if (owner.blocked(dragPage)) dragPage else owner.last // 选择页还没选：往后拉不动
        if (p < 0f) p = -band(-p) else if (p > max) p = max + band(p - max)
        pos = p
        layoutPages()
    }

    private fun band(x: Float) = x * 0.33f / (1f + x * 0.9f)

    private fun release() {
        val v = tracker?.run {
            computeCurrentVelocity(1000)
            xVelocity
        } ?: 0f
        val fling = owner.dpf(400f)
        val target = when {
            v < -fling -> floor(pos).toInt() + 1
            v > fling -> ceil(pos).toInt() - 1
            else -> pos.roundToInt()
        }.coerceIn(dragPage - 1, if (owner.blocked(dragPage)) dragPage else dragPage + 1)
        settle(target, if (abs(v) > fling) v else null)
    }
}

/** 一页：上面的画，下面的字。字多、屏幕矮时可以上下滑 */
@SuppressLint("ViewConstructor")
internal class PageView(private val owner: Tutorial, ctx: Context, val scene: TutorialScene, private val share: Float, private val center: Boolean) : ScrollView(ctx) {
    val texts = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        clipChildren = false
        setPadding(owner.dp(28f), owner.dp(6f), owner.dp(28f), owner.dp(20f))
    }

    init {
        isFillViewport = true
        isVerticalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        clipChildren = false
        clipToPadding = false
        addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            addView(scene, LinearLayout.LayoutParams(MATCH_PARENT, owner.dp(240f)))
            addView(texts, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        })
    }

    /** 画占翻页区高度的 share，太矮、太高都不好看 */
    fun fitScene(pagerHeight: Int) {
        val h = (pagerHeight * share).toInt().coerceIn(owner.dp(190f), owner.dp(380f))
        val lp = scene.layoutParams
        if (lp.height != h) lp.height = h
    }

    /** d：这页离当前位置差几页（-1～1）。画慢一点移、淡出、缩一点；字跟着页走、淡得快一点 */
    fun onScroll(d: Float, near: Boolean) {
        val w = width.toFloat()
        val a = abs(d)
        scene.translationX = -d * w * 0.7f
        scene.alpha = (1f - a / 0.6f).coerceIn(0f, 1f)
        val s = 1f - 0.08f * min(a, 1f)
        scene.scaleX = s
        scene.scaleY = s
        scene.shown = near && a < 0.6f
        texts.translationX = d * w * 0.12f
        texts.alpha = (1f - 1.3f * a).coerceIn(0f, 1f)
    }

    private fun add(v: View, top: Float, wrap: Boolean = false): View {
        texts.addView(v, LinearLayout.LayoutParams(if (wrap) WRAP_CONTENT else MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = owner.dp(top)
            if (wrap && center) gravity = Gravity.CENTER_HORIZONTAL
        })
        return v
    }

    /** 标题上面的小标签：「连接电脑 · 第 1 步」 */
    fun eyebrow(s: String) {
        add(owner.overlays.text(s, 12.5f, 850, owner.palette.sub).apply {
            background = Ui.round(owner.palette.tile, owner.dpf(12f))
            setPadding(owner.dp(10f), owner.dp(5f), owner.dp(10f), owner.dp(5f))
        }, 0f, wrap = true)
    }

    fun title(s: String) {
        add(owner.overlays.text(s, if (center) 30f else 25f, 900, owner.palette.fg).apply {
            setLineSpacing(owner.dpf(3f), 1f)
            if (center) gravity = Gravity.CENTER_HORIZONTAL
        }, if (texts.childCount > 0) 12f else 0f)
    }

    fun para(s: String, top: Float = 10f): TextView = add(owner.overlays.text("", 15f, 650, owner.palette.sub).apply {
        text = owner.rich(s)
        setLineSpacing(owner.dpf(5f), 1f)
        if (center) gravity = Gravity.CENTER_HORIZONTAL
    }, top) as TextView

    /** 灰底的小提示 */
    fun tip(s: String, top: Float = 16f): TextView = add(owner.overlays.text("", 13f, 650, owner.palette.sub).apply {
        text = owner.rich(s)
        setLineSpacing(owner.dpf(3f), 1f)
        background = Ui.round(owner.palette.tile, owner.dpf(16f))
        setPadding(owner.dp(14f), owner.dp(12f), owner.dp(14f), owner.dp(12f))
    }, top) as TextView

    /** 带圆圈序号的一步；返回那段字，好随时改 */
    fun step(n: Int, s: String, top: Float = 12f): TextView {
        val body = owner.overlays.text("", 14.5f, 650, owner.palette.sub).apply {
            text = owner.rich(s)
            setLineSpacing(owner.dpf(4f), 1f)
        }
        add(LinearLayout(owner.context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(owner.overlays.text("$n", 12f, 900, owner.palette.fg).apply {
                gravity = Gravity.CENTER
                background = Ui.round(owner.palette.tile, owner.dpf(11f), Ui.hairline(owner.context).toInt(), owner.palette.line)
            }, LinearLayout.LayoutParams(owner.dp(22f), owner.dp(22f)))
            addView(body, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                marginStart = owner.dp(12f)
                topMargin = owner.dp(1f)
            })
        }, top)
        return body
    }

    /** 放随状态换的卡片 */
    fun holder(top: Float = 18f): FrameLayout = add(FrameLayout(owner.context), top) as FrameLayout

    /** 页底一行能点的小字：「扫不了码？**改用系统蓝牙配对 ›**」 */
    fun link(s: String, onClick: () -> Unit) {
        add(owner.overlays.text("", 13f, 650, owner.palette.sub).apply {
            text = owner.rich(s)
            setPadding(0, owner.dp(6f), 0, owner.dp(6f))
            setOnClickListener { onClick() }
        }, 8f, wrap = true)
    }

    fun extra(v: View, top: Float = 16f) {
        add(v, top)
    }
}

/** 顶上的页码点：当前页拉长成一小段 */
@SuppressLint("ViewConstructor")
internal class Dots(private val owner: Tutorial, ctx: Context) : View(ctx) {
    var pos = 0f
        set(v) {
            if (field != v) {
                field = v
                invalidate()
            }
        }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val box = RectF()
    private val dot = owner.dpf(6f)
    private val wide = owner.dpf(20f)
    private val gap = owner.dpf(6f)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val n = owner.pages.size.coerceAtLeast(1)
        setMeasuredDimension(ceil(dot * (n - 1) + wide + gap * (n - 1)).toInt(), ceil(dot).toInt())
    }

    override fun onDraw(canvas: Canvas) {
        var x = 0f
        for (i in 0 until owner.pages.size) {
            val k = (1f - abs(i - pos)).coerceIn(0f, 1f)
            val w = dot + (wide - dot) * k
            paint.color = Ui.blend(Ui.alpha(owner.palette.fg, 0.18f), owner.palette.fg, k)
            box.set(x, 0f, x + w, dot)
            canvas.drawRoundRect(box, dot / 2f, dot / 2f, paint)
            x += w + gap
        }
    }
}

/**
 * 底下的按钮：第一页只有一个大按钮；往后翻，左边滑出一个圆的「返回」，大按钮让出位置。
 * 字换的时候旧的往上淡出、新的从下面浮上来
 */
@SuppressLint("ViewConstructor")
internal class NavBar(private val owner: Tutorial, ctx: Context) : View(ctx) {
    /** 0：第一页（没有返回键）；1：后面几页 */
    var t = 0f
        set(v) {
            if (field != v) {
                field = v
                invalidate()
            }
        }
    private var label = ""
    /** 0～1：灰掉（选择页还没选） */
    private var dim = 0f
    private var dimAnim: ValueAnimator? = null
    private var oldLabel: String? = null
    private var swap = 1f
    private var swapAnim: ValueAnimator? = null
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Ui.hairline(ctx)
    }
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = owner.dpf(2f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val words = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        typeface = Ui.font(ctx, 850)
        textSize = Ui.sp(ctx, 16f)
        textAlign = Paint.Align.CENTER
    }
    private val box = RectF()
    private val path = Path()

    /** 返回、大按钮按下的程度（0～1）；松手弹回去时会略微冲过头 */
    private val press = floatArrayOf(0f, 0f)
    private val pressAnim = arrayOfNulls<ValueAnimator>(2)
    private var target = -1

    init {
        isFocusable = true
    }

    fun setLabel(s: String, animate: Boolean) {
        if (s == label) return
        contentDescription = s
        swapAnim?.cancel()
        if (!animate || label.isEmpty() || !ValueAnimator.areAnimatorsEnabled()) {
            label = s
            oldLabel = null
            swap = 1f
            invalidate()
            return
        }
        oldLabel = label
        label = s
        swap = 0f
        swapAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 340
            interpolator = Ui.EASE
            addUpdateListener {
                swap = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    fun dimTo(on: Boolean, animate: Boolean = true) {
        val to = if (on) 1f else 0f
        dimAnim?.cancel()
        if (!animate || !ValueAnimator.areAnimatorsEnabled()) {
            dim = to
            invalidate()
            return
        }
        dimAnim = ValueAnimator.ofFloat(dim, to).apply {
            duration = 260
            interpolator = Ui.EASE
            addUpdateListener {
                dim = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun mainLeft() = (height + owner.dpf(10f)) * t

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val r = h / 2f
        if (t > 0f) {
            val s = 1f - 0.05f * press[0]
            canvas.save()
            canvas.translate(r - owner.dpf(18f) * (1f - t), r)
            canvas.scale(s, s)
            fill.color = Ui.alpha(owner.palette.tile, t)
            canvas.drawCircle(0f, 0f, r, fill)
            ring.color = Ui.alpha(owner.palette.line, t)
            canvas.drawCircle(0f, 0f, r - ring.strokeWidth / 2f, ring)
            ink.color = Ui.alpha(owner.palette.fg, t)
            val k = owner.dpf(5.5f)
            path.reset()
            path.moveTo(k * 0.45f, -k)
            path.lineTo(-k * 0.55f, 0f)
            path.lineTo(k * 0.45f, k)
            canvas.drawPath(path, ink)
            canvas.restore()
        }
        val left = mainLeft()
        val s = 1f - 0.05f * press[1]
        canvas.save()
        canvas.scale(s, s, (left + w) / 2f, r)
        fill.color = Ui.blend(owner.palette.fg, owner.palette.line, dim)
        box.set(left, 0f, w, h)
        canvas.drawRoundRect(box, r, r, fill)
        canvas.clipRect(box)
        val cx = (left + w) / 2f
        val base = r - (words.descent() + words.ascent()) / 2f
        val shift = owner.dpf(12f)
        oldLabel?.let {
            words.color = Ui.alpha(Ui.blend(owner.palette.tile, owner.palette.sub, dim), 1f - swap)
            canvas.drawText(it, cx, base - shift * swap, words)
        }
        words.color = Ui.alpha(Ui.blend(owner.palette.tile, owner.palette.sub, dim), swap)
        canvas.drawText(label, cx, base + shift * (1f - swap), words)
        canvas.restore()
    }

    private fun inside(which: Int, x: Float, y: Float, pad: Float): Boolean {
        val h = height.toFloat()
        if (y < -pad || y > h + pad) return false
        return if (which == 0) t > 0.5f && x >= -pad && x <= h + pad else x >= mainLeft() - pad && x <= width + pad
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                target = when {
                    inside(1, e.x, e.y, 0f) -> 1
                    inside(0, e.x, e.y, 0f) -> 0
                    else -> -1
                }
                if (target < 0) return false
                pressTo(target, true)
            }
            MotionEvent.ACTION_MOVE -> if (target >= 0 && !inside(target, e.x, e.y, owner.dpf(16f))) {
                pressTo(target, false)
                target = -1
            }
            MotionEvent.ACTION_UP -> if (target >= 0) {
                val which = target
                pressTo(which, false)
                target = -1
                if (which == 0) owner.back() else performClick()
            }
            MotionEvent.ACTION_CANCEL -> if (target >= 0) {
                pressTo(target, false)
                target = -1
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        owner.primary()
        return true
    }

    private fun pressTo(which: Int, down: Boolean) {
        pressAnim[which]?.cancel()
        pressAnim[which] = ValueAnimator.ofFloat(press[which], if (down) 1f else 0f).apply {
            duration = if (down) 90L else 380L
            interpolator = if (down) Ui.EASE else Ui.SOFT_SPRING
            addUpdateListener {
                press[which] = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }
}

/**
 * 「语音识别用哪个」页上的一种：图标、名字和一个标签、两行说明、右边一个单选圈。选中了是黑框、图标反白。
 * 豆包那张选中时下面多一行「同时下载本地模型」的勾选框；在下模型时小字下面一条进度条
 */
@SuppressLint("ViewConstructor")
internal class VoiceCard(private val owner: Tutorial, ctx: Context, private val cloud: Boolean) : LinearLayout(ctx) {
    private val icon = VoiceIcon(owner, ctx, cloud)
    private val radio = Radio(owner, ctx)
    private val line1 = owner.overlays.text("", 13f, 650, owner.palette.fg).apply { setPadding(0, owner.dp(4f), 0, 0) }
    private val line2 = owner.overlays.text("", 13f, 650, owner.palette.sub).apply { setPadding(0, owner.dp(1f), 0, 0) }
    private val bar = Ui.ProgressLine(ctx, owner.palette)
    private val box = CheckBox(owner, ctx)
    private val backupText = owner.overlays.text("", 12f, 650, owner.palette.sub)
    private val backupRow = LinearLayout(ctx).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, owner.dp(10f), 0, owner.dp(2f))
        addView(box, LayoutParams(owner.dp(20f), owner.dp(20f)))
        addView(LinearLayout(ctx).apply {
            orientation = VERTICAL
            addView(owner.overlays.text("同时下载本地模型", 13.5f, 800, owner.palette.fg))
            addView(backupText.apply { setPadding(0, owner.dp(2f), 0, 0) })
        }, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = owner.dp(10f) })
        setOnClickListener { owner.toggleBackup() }
    }
    private val divider = View(ctx).apply { setBackgroundColor(owner.palette.line) }
    private var chosen = false

    init {
        orientation = VERTICAL
        setPadding(owner.dp(14f), owner.dp(14f), owner.dp(14f), owner.dp(14f))
        addView(LinearLayout(ctx).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(icon, LayoutParams(owner.dp(42f), owner.dp(42f)))
            addView(LinearLayout(ctx).apply {
                orientation = VERTICAL
                addView(LinearLayout(ctx).apply {
                    orientation = HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(owner.overlays.text(if (cloud) "豆包识别" else "本地识别", 16f, 900, owner.palette.fg))
                    addView(owner.overlays.text(if (cloud) "最准" else "不上传", 11.5f, 850, if (cloud) owner.limeInk else owner.palette.sub).apply {
                        background = Ui.round(if (cloud) owner.limeBg else owner.palette.bg, owner.dpf(9f))
                        setPadding(owner.dp(7f), owner.dp(2f), owner.dp(7f), owner.dp(2f))
                    }, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = owner.dp(8f) })
                })
                addView(line1)
                addView(line2)
                addView(bar, LayoutParams(MATCH_PARENT, owner.dp(3f)).apply { topMargin = owner.dp(8f) })
            }, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = owner.dp(12f) })
            addView(radio, LayoutParams(owner.dp(22f), owner.dp(22f)).apply { marginStart = owner.dp(8f) })
        })
        if (cloud) {
            addView(divider, LayoutParams(MATCH_PARENT, Ui.hairline(ctx).toInt().coerceAtLeast(1)).apply {
                topMargin = owner.dp(12f)
                marginStart = owner.dp(54f)
            })
            addView(backupRow, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { marginStart = owner.dp(54f) })
        }
        Ui.springy(this, 0.98f)
        setOnClickListener { owner.chooseVoice(cloud) }
        paint()
    }

    fun set(chosen: Boolean, line1: String, line2: String, backup: String?, backupOn: Boolean, progress: Float?) {
        this.chosen = chosen
        if (this.line1.text.toString() != line1) this.line1.text = line1
        if (this.line2.text.toString() != line2) this.line2.text = line2
        bar.visibility = if (progress != null) View.VISIBLE else View.GONE
        if (progress != null) bar.fraction = progress
        if (cloud) {
            val show = if (chosen) View.VISIBLE else View.GONE
            divider.visibility = show
            backupRow.visibility = show
            box.on = backupOn
            if (backup != null && backupText.text.toString() != backup) backupText.text = backup
        }
        paint()
    }

    private fun paint() {
        background = if (chosen) Ui.round(owner.palette.tile, owner.dpf(20f), owner.dp(2f), owner.palette.fg)
        else Ui.round(owner.palette.tile, owner.dpf(20f), Ui.hairline(owner.context).toInt(), owner.palette.line)
        icon.on = chosen
        radio.on = chosen
        contentDescription = (if (cloud) "豆包识别" else "本地识别") + if (chosen) "，已选" else ""
    }
}

/** 语音识别卡片上的图标：圆里一朵云（豆包）或一部手机（本地）；选中了黑底白标 */
@SuppressLint("ViewConstructor")
internal class VoiceIcon(private val owner: Tutorial, ctx: Context, private val cloud: Boolean) : View(ctx) {
    var on = false
        set(v) {
            if (field != v) {
                field = v
                invalidate()
            }
        }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val box = RectF()

    override fun onDraw(canvas: Canvas) {
        val r = min(width, height) / 2f
        canvas.save()
        canvas.translate(width / 2f, height / 2f)
        fill.color = if (on) owner.palette.fg else owner.palette.bg
        canvas.drawCircle(0f, 0f, r, fill)
        val u = r / 15f
        canvas.scale(u, u)
        ink.color = if (on) owner.palette.tile else owner.palette.fg
        ink.strokeWidth = 1.8f
        if (cloud) {
            ink.style = Paint.Style.FILL
            canvas.drawPath(cloudPath(0f, 1f, 0.24f), ink)
            ink.style = Paint.Style.STROKE
        } else {
            box.set(-4.6f, -8f, 4.6f, 8f)
            canvas.drawRoundRect(box, 2.2f, 2.2f, ink)
            canvas.drawLine(-1.2f, 5f, 1.2f, 5f, ink)
        }
        canvas.restore()
    }
}

/** 一朵云（几个圆并在一起）：中心 (cx, cy)，s = 1 时宽约 64、高约 42 */
internal fun cloudPath(cx: Float, cy: Float, s: Float): Path {
    val p = Path().apply { addCircle(cx - 16f * s, cy + 4f * s, 14f * s, Path.Direction.CW) }
    p.op(Path().apply { addCircle(cx + 2f * s, cy - 6f * s, 18f * s, Path.Direction.CW) }, Path.Op.UNION)
    p.op(Path().apply { addCircle(cx + 20f * s, cy + 5f * s, 13f * s, Path.Direction.CW) }, Path.Op.UNION)
    p.op(Path().apply { addRect(cx - 16f * s, cy + 4f * s, cx + 20f * s, cy + 18f * s, Path.Direction.CW) }, Path.Op.UNION)
    return p
}

/** 方的勾选框：勾上是黑底白勾 */
@SuppressLint("ViewConstructor")
internal class CheckBox(private val owner: Tutorial, ctx: Context) : View(ctx) {
    var on = false
        set(v) {
            if (field != v) {
                field = v
                invalidate()
            }
        }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val box = RectF()
    private val path = Path()

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val sw = owner.dpf(1.8f)
        if (on) {
            paint.style = Paint.Style.FILL
            paint.color = owner.palette.fg
            box.set(0f, 0f, w, w)
            canvas.drawRoundRect(box, w * 0.3f, w * 0.3f, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = owner.dpf(2.2f)
            paint.color = owner.palette.tile
            path.reset()
            path.moveTo(w * 0.26f, w * 0.52f)
            path.lineTo(w * 0.44f, w * 0.7f)
            path.lineTo(w * 0.76f, w * 0.34f)
            canvas.drawPath(path, paint)
        } else {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = sw
            paint.color = owner.palette.mut
            box.set(sw / 2f, sw / 2f, w - sw / 2f, w - sw / 2f)
            canvas.drawRoundRect(box, w * 0.3f, w * 0.3f, paint)
        }
    }
}

/** 选择页上的一种连接方式：图标、名字和一个绿标签、两行说明、右边一个单选圈。选中了是黑框、图标反白 */
@SuppressLint("ViewConstructor")
internal class OptionCard(private val owner: Tutorial, 
    ctx: Context, private val which: Tutorial.Mode, name: String, tag: String, line1: String, line2: String,
) : LinearLayout(ctx) {
    private val icon = ModeIcon(owner, ctx, which)
    private val radio = Radio(owner, ctx)
    var chosen = false
        set(v) {
            if (field == v) return
            field = v
            paint()
        }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(owner.dp(14f), owner.dp(14f), owner.dp(14f), owner.dp(14f))
        addView(icon, LayoutParams(owner.dp(42f), owner.dp(42f)))
        addView(LinearLayout(ctx).apply {
            orientation = VERTICAL
            addView(LinearLayout(ctx).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(owner.overlays.text(name, 16f, 900, owner.palette.fg))
                addView(owner.overlays.text(tag, 11.5f, 850, owner.limeInk).apply {
                    background = Ui.round(owner.limeBg, owner.dpf(9f))
                    setPadding(owner.dp(7f), owner.dp(2f), owner.dp(7f), owner.dp(2f))
                }, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = owner.dp(8f) })
            })
            addView(owner.overlays.text(line1, 13f, 650, owner.palette.sub).apply { setPadding(0, owner.dp(4f), 0, 0) })
            addView(owner.overlays.text(line2, 13f, 650, owner.palette.sub).apply { setPadding(0, owner.dp(1f), 0, 0) })
        }, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = owner.dp(12f) })
        addView(radio, LayoutParams(owner.dp(22f), owner.dp(22f)).apply { marginStart = owner.dp(8f) })
        Ui.springy(this, 0.97f)
        setOnClickListener { owner.choose(which) }
        paint()
    }

    private fun paint() {
        background = if (chosen) Ui.round(owner.palette.tile, owner.dpf(20f), owner.dp(2f), owner.palette.fg)
        else Ui.round(owner.palette.tile, owner.dpf(20f), Ui.hairline(owner.context).toInt(), owner.palette.line)
        icon.on = chosen
        radio.on = chosen
        contentDescription = if (chosen) "已选" else null
    }
}

/** 选择页卡片上的图标：圆里一个蓝牙或 Wi-Fi 标志；选中了黑底白标 */
@SuppressLint("ViewConstructor")
internal class ModeIcon(private val owner: Tutorial, ctx: Context, private val which: Tutorial.Mode) : View(ctx) {
    var on = false
        set(v) {
            if (field != v) {
                field = v
                invalidate()
            }
        }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()
    private val box = RectF()

    override fun onDraw(canvas: Canvas) {
        val r = min(width, height) / 2f
        canvas.save()
        canvas.translate(width / 2f, height / 2f)
        fill.color = if (on) owner.palette.fg else owner.palette.bg
        canvas.drawCircle(0f, 0f, r, fill)
        val u = r / 15f // 按半径 15 的圆画
        canvas.scale(u, u)
        ink.color = if (on) owner.palette.tile else owner.palette.fg
        fill.color = ink.color
        ink.strokeWidth = 1.8f
        if (which == Tutorial.Mode.BT) {
            path.reset()
            path.moveTo(-4.2f, -4.2f)
            path.lineTo(4.2f, 3.8f)
            path.lineTo(0f, 7.6f)
            path.lineTo(0f, -7.6f)
            path.lineTo(4.2f, -3.8f)
            path.lineTo(-4.2f, 4.2f)
            canvas.drawPath(path, ink)
        } else {
            for (rr in floatArrayOf(3.6f, 7f, 10.4f)) {
                box.set(-rr, 5f - rr, rr, 5f + rr)
                canvas.drawArc(box, 228f, 84f, false, ink)
            }
            canvas.drawCircle(0f, 5f, 1.4f, fill)
        }
        canvas.restore()
    }
}

/** 单选圈：没选是细圈，选了是黑圈里一个点（弹一下） */
@SuppressLint("ViewConstructor")
internal class Radio(private val owner: Tutorial, ctx: Context) : View(ctx) {
    private var k = 0f
    private var anim: ValueAnimator? = null
    var on = false
        set(v) {
            if (field == v) return
            field = v
            anim?.cancel()
            if (!isAttachedToWindow || !ValueAnimator.areAnimatorsEnabled()) {
                k = if (v) 1f else 0f
                invalidate()
                return
            }
            anim = ValueAnimator.ofFloat(k, if (v) 1f else 0f).apply {
                duration = if (v) 420L else 200L
                interpolator = if (v) Ui.SOFT_SPRING else Ui.EASE
                addUpdateListener {
                    k = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(canvas: Canvas) {
        val r = min(width, height) / 2f
        val cx = width / 2f
        val cy = height / 2f
        val kk = k.coerceIn(0f, 1f)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = owner.dpf(1.6f) + owner.dpf(0.4f) * kk
        paint.color = Ui.blend(owner.palette.line, owner.palette.fg, kk)
        canvas.drawCircle(cx, cy, r - paint.strokeWidth / 2f, paint)
        if (k > 0f) {
            paint.style = Paint.Style.FILL
            paint.color = owner.palette.fg
            canvas.drawCircle(cx, cy, r * 0.45f * k, paint)
        }
    }
}

/** 黑底白勾的小圆：出现时弹一下，勾一笔画出来 */
@SuppressLint("ViewConstructor")
internal class DoneBadge(private val owner: Tutorial, ctx: Context) : View(ctx) {
    private var k = 0f
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = owner.palette.fg }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = owner.palette.tile
    }
    private val path = Path()
    private val part = Path()
    private val measure = PathMeasure()

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        scaleX = 0.6f
        scaleY = 0.6f
        animate().scaleX(1f).scaleY(1f).setStartDelay(60).setDuration(420).setInterpolator(Ui.SPRING).start()
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 520
            startDelay = 160
            interpolator = Ui.EASE
            addUpdateListener {
                k = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val s = width.toFloat()
        canvas.drawCircle(s / 2f, s / 2f, s / 2f, fill)
        path.reset()
        path.moveTo(s * 0.29f, s * 0.52f)
        path.lineTo(s * 0.44f, s * 0.66f)
        path.lineTo(s * 0.72f, s * 0.37f)
        measure.setPath(path, false)
        part.reset()
        measure.getSegment(0f, measure.length * k, part, true)
        stroke.strokeWidth = s * 0.1f
        canvas.drawPath(part, stroke)
    }
}

/** 正在做的那一步：浅色的圈上一段黑弧一直转 */
@SuppressLint("ViewConstructor")
internal class SpinBadge(private val owner: Tutorial, ctx: Context) : View(ctx) {
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val box = RectF()
    private var spin: ValueAnimator? = null
    private var angle = 0f

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        spin = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 900
            repeatCount = ValueAnimator.INFINITE
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener {
                angle = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        spin?.cancel()
        spin = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val s = width.toFloat()
        val w = s * 0.09f
        stroke.strokeWidth = w
        box.set(w, w, s - w, s - w)
        stroke.color = owner.palette.line
        canvas.drawOval(box, stroke)
        stroke.color = owner.palette.fg
        canvas.drawArc(box, angle - 90f, 100f, false, stroke)
    }
}

/** 触控板那页的六个手势，2 列 3 行；上面的画演示到哪个，哪个就反色 */
@SuppressLint("ViewConstructor")
internal class GestureGrid(private val owner: Tutorial, ctx: Context) : LinearLayout(ctx) {
    private val cells = ArrayList<GestureCell>()
    private var lit = -1

    init {
        orientation = LinearLayout.VERTICAL
        Tutorial.GESTURES.chunked(2).forEachIndexed { r, two ->
            addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                two.forEachIndexed { i, (kind, title, sub) ->
                    val cell = GestureCell(owner, ctx, kind, title, sub)
                    cells += cell
                    addView(cell, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { if (i > 0) marginStart = owner.dp(8f) })
                }
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { if (r > 0) topMargin = owner.dp(6f) })
        }
    }

    fun highlight(i: Int) {
        if (i == lit) return
        cells.getOrNull(lit)?.light(false)
        lit = i
        cells.getOrNull(i)?.light(true)
    }
}

@SuppressLint("ViewConstructor")
internal class GestureCell(private val owner: Tutorial, ctx: Context, kind: Int, title: String, sub: String) : LinearLayout(ctx) {
    private val icon = GestureIcon(ctx, owner.palette, kind, owner.palette.tile)
    private val bg = Ui.round(owner.palette.tile, owner.dpf(16f))
    private var anim: ValueAnimator? = null
    private var k = 0f

    init {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(owner.dp(8f), owner.dp(8f), owner.dp(8f), owner.dp(8f))
        bg.alpha = 0
        background = bg
        addView(icon, LinearLayout.LayoutParams(owner.dp(40f), owner.dp(40f)))
        addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(owner.overlays.text(title, 12.5f, 850, owner.palette.fg).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
            addView(owner.overlays.text(sub, 11.5f, 650, owner.palette.sub).apply { setPadding(0, owner.dp(2f), 0, 0) })
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = owner.dp(10f) })
    }

    fun light(on: Boolean) {
        anim?.cancel()
        anim = ValueAnimator.ofFloat(k, if (on) 1f else 0f).apply {
            duration = 300
            interpolator = Ui.EASE
            addUpdateListener {
                k = it.animatedValue as Float
                icon.active = k
                bg.alpha = (k * 255).roundToInt()
            }
            start()
        }
    }
}
