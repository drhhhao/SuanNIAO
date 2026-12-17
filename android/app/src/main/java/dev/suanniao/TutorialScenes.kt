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

// ───────── 小画 ─────────

/**
 * 每页上面那幅会动的画。按 300×240 的设计尺寸画，等比缩放后放在正中（一个单位最大 1.35dp）。
 * shown 时每帧重画，t 是出现以后过了多少毫秒；关了系统动画时 t 固定成 still，停在有代表性的一帧
 */
@SuppressLint("ViewConstructor")
internal abstract class TutorialScene(protected val owner: Tutorial, ctx: Context, private val still: Float) : View(ctx) {
    protected val palette get() = owner.palette
    protected fun dpf(v: Float) = owner.dpf(v)
    protected val birdImage get() = owner.birdImage
    protected val corner get() = owner.corner
    protected val topBar get() = owner.topBar
    protected val current get() = owner.current
    protected val mode get() = owner.mode
    protected val voiceNow get() = owner.voiceNow
    protected val modelHave get() = owner.modelHave
    protected val modelBusy get() = owner.modelBusy
    protected val modelPct get() = owner.modelPct
    protected val limeBg get() = owner.limeBg
    protected val limeInk get() = owner.limeInk
    protected fun card() = owner.card()
    protected fun intro() = owner.intro()
    protected fun back() = owner.back()
    /** 翻到这页了：从头开始动 */
    var shown = false
        set(v) {
            if (field == v) return
            field = v
            if (v) {
                born = SystemClock.uptimeMillis()
                restart()
                invalidate()
            }
        }
    private var born = 0L

    /** 出现以后过了多少毫秒 */
    protected var t = 0f
    protected lateinit var c: Canvas
    protected val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    protected val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    protected val path = Path()
    protected val box = RectF()
    private val words = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private val image = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val plate = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(0f, -9f, 0f, 9f, 0xFFCDEBFF.toInt(), 0xFF98CDF6.toInt(), Shader.TileMode.CLAMP)
    }
    private val measure = PathMeasure()
    private val part = Path()

    init {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onDraw(canvas: Canvas) {
        val moving = ValueAnimator.areAnimatorsEnabled()
        t = if (moving) (SystemClock.uptimeMillis() - born).toFloat() else still
        val u = min(width / 300f, height / 240f).coerceAtMost(dpf(1.35f))
        c = canvas
        canvas.save()
        canvas.translate((width - 300f * u) / 2f, (height - 240f * u) / 2f)
        canvas.scale(u, u)
        render()
        canvas.restore()
        if (shown && moving) postInvalidateOnAnimation()
    }

    protected abstract fun render()

    /** 重新出现时清掉上一轮的状态 */
    protected open fun restart() {}

    // 时间

    /** x 在 a 到 b 之间走到哪了（0～1） */
    protected fun seg(a: Float, b: Float, x: Float = t) = ((x - a) / (b - a)).coerceIn(0f, 1f)
    protected fun ease(k: Float) = Ui.EASE.getInterpolation(k)
    protected fun pop(k: Float) = Ui.SPRING.getInterpolation(k)
    protected fun smooth(k: Float) = k * k * (3f - 2f * k)
    protected fun lerp(a: Float, b: Float, k: Float) = a + (b - a) * k

    /** -1～1 的正弦，period 毫秒一圈 */
    protected fun wave(period: Float, phase: Float = 0f) = sin((t / period + phase) * 2f * PI.toFloat())

    /** 进场 intro 毫秒以后，每 length 毫秒循环一次：这一轮过了多久（进场时是 0） */
    protected fun loop(intro: Float, length: Float) = if (t < intro) 0f else (t - intro) % length

    /** 按下的程度：down 前 50ms 按下去，up 后 90ms 松开 */
    protected fun hold(x: Float, down: Float, up: Float) = seg(down - 50f, down, x) * (1f - seg(up, up + 90f, x))

    // 画

    protected fun rr(l: Float, top: Float, r: Float, b: Float, radius: Float, p: Paint) {
        box.set(l, top, r, b)
        c.drawRoundRect(box, radius, radius, p)
    }

    protected fun text(s: String, x: Float, y: Float, size: Float, weight: Int, color: Int, align: Paint.Align = Paint.Align.LEFT) {
        words.typeface = Ui.font(context, weight)
        words.textSize = size
        words.textAlign = align
        words.color = color
        c.drawText(s, x, y, words)
    }

    /** 竖直方向以 cy 为中线 */
    protected fun textMid(s: String, x: Float, cy: Float, size: Float, weight: Int, color: Int, align: Paint.Align = Paint.Align.CENTER) {
        words.typeface = Ui.font(context, weight)
        words.textSize = size
        words.textAlign = align
        words.color = color
        c.drawText(s, x, cy - (words.descent() + words.ascent()) / 2f, words)
    }

    protected fun textWidth(s: String, size: Float, weight: Int): Float {
        words.typeface = Ui.font(context, weight)
        words.textSize = size
        return words.measureText(s)
    }

    /** 放不下就截掉结尾加「…」 */
    protected fun fit(s: String, size: Float, weight: Int, max: Float): String {
        if (textWidth(s, size, weight) <= max) return s
        var end = s.length
        while (end > 1 && textWidth(s.substring(0, end) + "…", size, weight) > max) end--
        return s.substring(0, end) + "…"
    }

    /** 手指：一个半透明的圆点，按下去稍微变小变深；描一圈底色，按在黑色的键上也看得见 */
    protected fun finger(x: Float, y: Float, press: Float, a: Float, s: Float = 1f) {
        if (a <= 0f) return
        val r = (9f - 1.5f * press) * s
        fill.color = Ui.alpha(palette.fg, (0.08f + 0.08f * press) * a)
        c.drawCircle(x, y, r + 6f * s, fill)
        fill.color = Ui.alpha(palette.fg, (0.42f + 0.18f * press) * a)
        c.drawCircle(x, y, r, fill)
        line.color = Ui.alpha(palette.tile, 0.9f * a)
        line.strokeWidth = 1.4f * s
        c.drawCircle(x, y, r, line)
    }

    /** 点下去散开的一圈 */
    protected fun ripple(x: Float, y: Float, k: Float, r0: Float = 8f, r1: Float = 24f, a: Float = 1f) {
        if (k <= 0f || k >= 1f || a <= 0f) return
        line.color = Ui.alpha(palette.fg, 0.5f * (1f - k) * a)
        line.strokeWidth = 1.5f
        c.drawCircle(x, y, lerp(r0, r1, ease(k)), line)
    }

    /** 黑底白字的小气泡 */
    protected fun bubble(s: String, x: Float, y: Float, a: Float, align: Paint.Align = Paint.Align.CENTER, size: Float = 8f) {
        if (a <= 0f) return
        val w = textWidth(s, size, 850) + size * 1.5f
        val h = size + 8f
        val l = when (align) {
            Paint.Align.LEFT -> x
            Paint.Align.RIGHT -> x - w
            else -> x - w / 2f
        }
        fill.color = Ui.alpha(palette.fg, a)
        rr(l, y - h / 2f, l + w, y + h / 2f, h / 2f, fill)
        textMid(s, l + w / 2f, y, size, 850, Ui.alpha(palette.tile, a))
    }

    /** 一笔画出来的勾，k 是画到哪了；s 是整个勾的大小 */
    protected fun check(cx: Float, cy: Float, s: Float, k: Float, color: Int, width: Float) {
        if (k <= 0f) return
        path.reset()
        path.moveTo(cx - s * 0.36f, cy + s * 0.02f)
        path.lineTo(cx - s * 0.1f, cy + s * 0.26f)
        path.lineTo(cx + s * 0.38f, cy - s * 0.24f)
        measure.setPath(path, false)
        part.reset()
        measure.getSegment(0f, measure.length * k.coerceAtMost(1f), part, true)
        line.color = color
        line.strokeWidth = width
        c.drawPath(part, line)
    }

    /** 电脑上的鼠标箭头，尖在 (x, y) */
    protected fun cursor(x: Float, y: Float, a: Float, s: Float = 1f) {
        if (a <= 0f) return
        path.reset()
        path.moveTo(x, y)
        path.lineTo(x, y + 15f * s)
        path.lineTo(x + 3.8f * s, y + 11.6f * s)
        path.lineTo(x + 6.6f * s, y + 17.4f * s)
        path.lineTo(x + 9.2f * s, y + 16.2f * s)
        path.lineTo(x + 6.5f * s, y + 10.6f * s)
        path.lineTo(x + 11f * s, y + 10.6f * s)
        path.close()
        fill.color = Ui.alpha(palette.fg, a)
        c.drawPath(path, fill)
        line.color = Ui.alpha(palette.tile, a)
        line.strokeWidth = 1.1f * s
        c.drawPath(path, line)
    }

    /** 笔记本电脑：屏幕（l..r × top..b）+ 下面一条键盘底座 */
    protected fun laptop(l: Float, top: Float, r: Float, b: Float, a: Float, inset: Float = 6f) {
        if (a <= 0f) return
        fill.color = Ui.alpha(palette.tile, a)
        rr(l, top, r, b, 9f, fill)
        line.color = Ui.alpha(palette.fg, a)
        line.strokeWidth = 2f
        rr(l, top, r, b, 9f, line)
        fill.color = Ui.alpha(palette.bg, a)
        rr(l + inset, top + inset, r - inset, b - inset, 4f, fill)
        fill.color = Ui.alpha(palette.fg, a)
        rr(l - 14f, b + 1.5f, r + 14f, b + 8f, 3.5f, fill)
        fill.color = Ui.alpha(palette.tile, 0.45f * a)
        val m = (l + r) / 2f
        rr(m - 13f, b + 1.5f, m + 13f, b + 3.6f, 1.2f, fill)
    }

    protected fun phoneBody(l: Float, top: Float, r: Float, b: Float, radius: Float, a: Float, inset: Float = 4f) {
        if (a <= 0f) return
        fill.color = Ui.alpha(palette.tile, a)
        rr(l, top, r, b, radius, fill)
        line.color = Ui.alpha(palette.fg, a)
        line.strokeWidth = 2f
        rr(l, top, r, b, radius, line)
        fill.color = Ui.alpha(palette.bg, a)
        rr(l + inset, top + inset, r - inset, b - inset, radius - inset * 0.7f, fill)
    }

    protected fun bird(cx: Float, cy: Float, size: Float, a: Float = 1f) {
        if (a <= 0f) return
        image.alpha = (a.coerceIn(0f, 1f) * 255).roundToInt()
        box.set(cx - size / 2f, cy - size / 2f, cx + size / 2f, cy + size / 2f)
        c.drawBitmap(birdImage, null, box, image)
    }

    /** 蒜鸟的图标：浅蓝圆角方块上的小鸟（和桌面、托盘上的一样） */
    protected fun appIcon(cx: Float, cy: Float, size: Float, a: Float = 1f) {
        if (a <= 0f) return
        c.save()
        c.translate(cx, cy)
        c.scale(size / 18f, size / 18f)
        plate.alpha = (a.coerceIn(0f, 1f) * 255).roundToInt()
        rr(-9f, -9f, 9f, 9f, 4.2f, plate)
        bird(0f, 0.6f, 16f, a)
        c.restore()
    }

    protected fun mic(x: Float, y: Float, color: Int, s: Float = 1f) {
        fill.color = color
        rr(x - 3.4f * s, y - 9f * s, x + 3.4f * s, y + 2f * s, 3.4f * s, fill)
        line.color = color
        line.strokeWidth = 1.5f * s
        box.set(x - 6.5f * s, y - 6.5f * s, x + 6.5f * s, y + 5f * s)
        c.drawArc(box, 15f, 150f, false, line)
        c.drawLine(x, y + 5f * s, x, y + 8.5f * s, line)
    }

    protected fun chevron(x: Float, y: Float, a: Float) {
        if (a <= 0f) return
        line.color = Ui.alpha(palette.mut, a)
        line.strokeWidth = 1.3f
        path.reset()
        path.moveTo(x - 1.8f, y - 3.6f)
        path.lineTo(x + 1.8f, y)
        path.lineTo(x - 1.8f, y + 3.6f)
        c.drawPath(path, line)
    }

    /** 列表里的小电脑图标 */
    protected fun miniLaptop(cx: Float, cy: Float, a: Float, s: Float = 1f) {
        if (a <= 0f) return
        line.color = Ui.alpha(palette.fg, a)
        line.strokeWidth = 0.9f * s
        rr(cx - 4f * s, cy - 3.5f * s, cx + 4f * s, cy + 2f * s, 0.8f * s, line)
        c.drawLine(cx - 5.5f * s, cy + 3.6f * s, cx + 5.5f * s, cy + 3.6f * s, line)
    }

    /**
     * 使用页的顶栏：「蒜鸟」、电脑按钮（电脑图标 + 名字 + 上下箭头）、右边连接方式、最右「⋯」。
     * nameA：名字的透明度（换电脑时淡出淡入）；press：电脑按钮按下去。返回电脑按钮中间的 x（手指去点它）
     */
    protected fun topBar(l: Float, r: Float, cy: Float, name: String, status: String, a: Float, nameA: Float = a, press: Float = 0f): Float {
        if (a <= 0f) return l
        text("蒜鸟", l + 8f, cy + 3.2f, 9f, 900, Ui.alpha(palette.fg, a))
        val pl = l + 30f
        val pr = pl + textWidth(name, 5.4f, 800) + 21f
        fill.color = Ui.alpha(Ui.blend(palette.tile, palette.fg, 0.08f * press), a)
        rr(pl, cy - 6.5f, pr, cy + 6.5f, 6.5f, fill)
        line.color = Ui.alpha(palette.line, a)
        line.strokeWidth = 0.6f
        rr(pl, cy - 6.5f, pr, cy + 6.5f, 6.5f, line)
        line.color = Ui.alpha(palette.fg, a)
        line.strokeWidth = 0.7f
        rr(pl + 4.2f, cy - 2.4f, pl + 9.2f, cy + 1f, 0.5f, line)
        c.drawLine(pl + 3.4f, cy + 2.3f, pl + 10f, cy + 2.3f, line)
        textMid(name, pl + 12.5f, cy, 5.4f, 800, Ui.alpha(palette.fg, nameA), Paint.Align.LEFT)
        line.color = Ui.alpha(palette.mut, a)
        path.reset()
        path.moveTo(pr - 6.6f, cy - 1f)
        path.lineTo(pr - 5f, cy - 2.6f)
        path.lineTo(pr - 3.4f, cy - 1f)
        path.moveTo(pr - 6.6f, cy + 1f)
        path.lineTo(pr - 5f, cy + 2.6f)
        path.lineTo(pr - 3.4f, cy + 1f)
        c.drawPath(path, line)
        textMid(status, r - 15f, cy, 4.4f, 750, Ui.alpha(palette.sub, a), Paint.Align.RIGHT)
        fill.color = Ui.alpha(palette.fg, a)
        for (i in -1..1) c.drawCircle(r - 8f + 2.6f * i, cy, 0.9f, fill)
        return (pl + pr) / 2f
    }

    /** 输入框左上角压在边框上的小标签「电脑」 */
    protected fun legend(cx: Float, y: Float, a: Float) {
        if (a <= 0f) return
        val w = textWidth("电脑", 5.5f, 850) + 9f
        fill.color = Ui.alpha(palette.tile, a)
        rr(cx - w / 2f, y - 5f, cx + w / 2f, y + 5f, 5f, fill)
        line.color = Ui.alpha(palette.line, a)
        line.strokeWidth = 0.9f
        rr(cx - w / 2f, y - 5f, cx + w / 2f, y + 5f, 5f, line)
        textMid("电脑", cx, y, 5.5f, 850, Ui.alpha(palette.sub, a))
    }
}

/** 欢迎页、最后一页：蓝色圆盘上的蒜鸟，周围漂着三样本事（触控板、按键、麦克风）；最后一页换成撒彩纸、打勾 */
@SuppressLint("ViewConstructor")
internal class HelloScene(owner: Tutorial, ctx: Context, private val done: Boolean) : TutorialScene(owner, ctx, if (done) 1400f else 1700f) {
    private val disc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = if (palette.dark) {
            LinearGradient(0f, 36f, 0f, 188f, 0xFF2B4256.toInt(), 0xFF1A2A39.toInt(), Shader.TileMode.CLAMP)
        } else {
            LinearGradient(0f, 36f, 0f, 188f, 0xFFCDEBFF.toInt(), 0xFF98CDF6.toInt(), Shader.TileMode.CLAMP)
        }
    }
    private val confetti = if (done) Confetti(26) else null

    override fun render() {
        val cx = 150f
        val cy = 112f
        val kd = seg(0f, 760f)
        if (kd > 0f) {
            val s = lerp(0.62f, 1f, pop(kd))
            disc.alpha = (255 * seg(0f, 300f)).roundToInt()
            c.save()
            c.scale(s, s, cx, cy)
            c.drawCircle(cx, cy, 76f, disc)
            c.restore()
        }
        sparkles()
        confetti?.let { burst(it) }
        val kb = seg(140f, 900f)
        if (kb > 0f) {
            val s = lerp(0.55f, 1f, pop(kb))
            val bob = 3.2f * wave(2000f) * seg(800f, 1400f)
            c.save()
            c.translate(cx, cy + bob)
            c.scale(s, s)
            bird(0f, 0f, 124f, seg(140f, 360f))
            c.restore()
        }
        if (done) badge() else bubbles()
    }

    /** 四颗一闪一闪的小星 */
    private fun sparkles() {
        val a0 = seg(500f, 1100f)
        if (a0 <= 0f) return
        for (i in 0 until 4) {
            val x = Tutorial.SPARKS[i * 2]
            val y = Tutorial.SPARKS[i * 2 + 1]
            val tw = 0.5f + 0.5f * wave(1800f, i * 0.27f)
            val s = 3.5f + 3f * tw
            fill.color = Ui.alpha(palette.fg, a0 * (0.1f + 0.16f * tw))
            path.reset()
            path.moveTo(x, y - s)
            path.quadTo(x, y, x + s, y)
            path.quadTo(x, y, x, y + s)
            path.quadTo(x, y, x - s, y)
            path.quadTo(x, y, x, y - s)
            path.close()
            c.drawPath(path, fill)
        }
    }

    /** 欢迎页：三个小圆泡，依次弹出来，然后轻轻上下漂 */
    private fun bubbles() {
        for (i in 0 until 3) {
            val k = seg(520f + 140f * i, 1020f + 140f * i)
            if (k <= 0f) continue
            val a = seg(520f + 140f * i, 720f + 140f * i)
            val s = pop(k)
            c.save()
            c.translate(Tutorial.BUBBLES[i * 2], Tutorial.BUBBLES[i * 2 + 1] + 2.6f * wave(2600f, i * 0.33f) * seg(1000f, 1600f))
            c.scale(s, s)
            fill.color = Ui.alpha(palette.tile, a)
            c.drawCircle(0f, 0f, 22f, fill)
            line.color = Ui.alpha(palette.line, a)
            line.strokeWidth = 1.2f
            c.drawCircle(0f, 0f, 22f, line)
            val ink = Ui.alpha(palette.fg, a)
            line.color = ink
            line.strokeWidth = 1.7f
            when (i) {
                0 -> { // 触控板
                    rr(-10f, -7.5f, 10f, 7.5f, 3f, line)
                    fill.color = ink
                    c.drawCircle(1.5f, 0.5f, 2.3f, fill)
                }
                1 -> { // 按键
                    rr(-9f, -9f, 9f, 9f, 3.5f, line)
                    textMid("C", 0f, -0.3f, 9f, 900, ink)
                }
                else -> mic(0f, 1f, ink) // 语音
            }
            c.restore()
        }
    }

    /** 最后一页：鸟右下角弹出一个勾 */
    private fun badge() {
        val k = seg(650f, 1150f)
        if (k <= 0f) return
        val s = pop(k)
        c.save()
        c.translate(196f, 156f)
        c.scale(s, s)
        fill.color = palette.bg
        c.drawCircle(0f, 0f, 18.5f, fill)
        fill.color = palette.fg
        c.drawCircle(0f, 0f, 15f, fill)
        check(0f, 0f, 18f, seg(850f, 1300f), palette.tile, 2.6f)
        c.restore()
    }

    /** 彩纸从鸟身后炸开，往上飞、慢下来、飘落、淡掉；每 4.2 秒一次，单数次左右翻过来 */
    private fun burst(set: Confetti) {
        if (t < 380f) return
        val round = ((t - 380f) / 4200f).toInt()
        val ms = (t - 380f) % 4200f
        val a = 1f - seg(1500f, 2300f, ms)
        if (a <= 0f) return
        val s = ms / 1000f
        val e = (1f - exp(-2.6f * s)) / 2.6f
        val mirror = if (round % 2 == 1) -1f else 1f
        for (i in 0 until set.count) {
            c.save()
            c.translate(150f + mirror * set.vx[i] * e, 112f + set.vy[i] * e + 46f * s * s)
            c.rotate(set.turn[i] + set.spin[i] * s)
            c.scale(cos(s * set.flip[i]), 1f)
            fill.color = Ui.alpha(set.color[i], a)
            rr(-set.w[i] / 2f, -set.h[i] / 2f, set.w[i] / 2f, set.h[i] / 2f, 1f, fill)
            c.restore()
        }
    }
}

/** 彩纸：一把固定的种子，每次撒的样子一样 */
internal class Confetti(val count: Int) {
    val vx = FloatArray(count)
    val vy = FloatArray(count)
    val spin = FloatArray(count)
    val turn = FloatArray(count)
    val flip = FloatArray(count)
    val w = FloatArray(count)
    val h = FloatArray(count)
    val color = IntArray(count)

    init {
        val r = Random(7)
        for (i in 0 until count) {
            val ang = -PI / 2 + (r.nextDouble() - 0.5) * PI * 1.6
            val speed = 170.0 + 130.0 * r.nextDouble()
            vx[i] = (cos(ang) * speed).toFloat()
            vy[i] = (sin(ang) * speed).toFloat()
            spin[i] = (r.nextFloat() - 0.5f) * 540f
            turn[i] = r.nextFloat() * 360f
            flip[i] = 5f + 7f * r.nextFloat()
            w[i] = 3f + 2f * r.nextFloat()
            h[i] = 5f + 3f * r.nextFloat()
            color[i] = Tutorial.CONFETTI[i % Tutorial.CONFETTI.size]
        }
    }
}

/** 第 1 步：桌面上双击蒜鸟，窗口打开，托盘里出现小鸟；关掉窗口，小鸟还在（后台运行） */
@SuppressLint("ViewConstructor")
internal class PcScene(owner: Tutorial, ctx: Context) : TutorialScene(owner, ctx, 3520f) {
    private val desk = Path()

    override fun render() {
        val intro = ease(seg(0f, 520f))
        val tt = loop(520f, 6000f)
        c.save()
        c.translate(0f, 26f + 10f * (1f - intro)) // 下面这些按偏上的位置画的，整体挪到正中
        laptop(46f, 20f, 254f, 150f, intro)
        c.save()
        desk.reset()
        desk.addRoundRect(52f, 26f, 248f, 144f, 4f, 4f, Path.Direction.CW)
        c.clipPath(desk)
        // 任务栏：中间几个图标，右边时间
        fill.color = Ui.alpha(palette.fg, 0.07f * intro)
        c.drawRect(52f, 131f, 248f, 144f, fill)
        fill.color = Ui.alpha(palette.fg, 0.2f * intro)
        for (i in 0 until 4) rr(131f + 10f * i, 134.5f, 137f + 10f * i, 140.5f, 1.6f, fill)
        text("10:30", 244f, 139.6f, 5f, 750, Ui.alpha(palette.sub, intro), Paint.Align.RIGHT)
        // 桌面上的蒜鸟：双击时有一层选中的底
        val sel = seg(950f, 1000f, tt) * (1f - seg(1300f, 1500f, tt))
        if (sel > 0f) {
            fill.color = Ui.alpha(palette.fg, 0.08f * sel)
            rr(59f, 37f, 85f, 72f, 3f, fill)
        }
        appIcon(72f, 50f, 18f, intro)
        textMid("蒜鸟", 72f, 66f, 5.6f, 750, Ui.alpha(palette.fg, intro))
        // 托盘里的小鸟：窗口打开时出现，关了窗口也还在，一轮结束才淡掉
        if (tt >= 1500f && tt < 5850f) {
            val a = 1f - seg(5500f, 5850f, tt)
            if (tt > 1900f && tt < 5400f) ripple(213f, 137.5f, ((tt - 1900f) % 1400f) / 1400f, 5f, 12f, a * 0.8f)
            val s = pop(seg(1500f, 1900f, tt))
            c.save()
            c.scale(s, s, 213f, 137.5f)
            appIcon(213f, 137.5f, 9f, a)
            c.restore()
        }
        // 蒜鸟的窗口：从图标的位置长出来，点 × 缩一点淡掉
        val open = ease(seg(1250f, 1650f, tt))
        val gone = ease(seg(4100f, 4380f, tt))
        if (open > 0f && gone < 1f) {
            val l = lerp(63f, 98f, open)
            val r = lerp(81f, 218f, open)
            val b = lerp(59f, 119f, open)
            val s = 1f - 0.08f * gone
            c.save()
            c.scale(s, s, (l + r) / 2f, (41f + b) / 2f)
            window(l, 41f, r, b, seg(1250f, 1400f, tt) * (1f - gone), seg(0.55f, 1f, open))
            c.restore()
        }
        // 「后台运行中」指着托盘
        val tip = seg(4400f, 4600f, tt) * (1f - seg(5200f, 5400f, tt))
        if (tip > 0f) {
            val s = lerp(0.85f, 1f, pop(seg(4400f, 4700f, tt)))
            c.save()
            c.scale(s, s, 213f, 130f)
            fill.color = Ui.alpha(palette.fg, tip)
            path.reset()
            path.moveTo(209f, 127.5f)
            path.lineTo(217f, 127.5f)
            path.lineTo(213f, 131.5f)
            path.close()
            c.drawPath(path, fill)
            bubble("后台运行中", 207f, 120f, tip, size = 7f)
            c.restore()
        }
        // 鼠标：去双击图标 → 去点 × → 回到原处
        val px: Float
        val py: Float
        when {
            tt < 3500f -> {
                val k = ease(seg(0f, 900f, tt))
                px = lerp(204f, 75f, k)
                py = lerp(112f, 53f, k)
            }
            tt < 4300f -> {
                val k = ease(seg(3500f, 3950f, tt))
                px = lerp(75f, 210f, k)
                py = lerp(53f, 47f, k)
            }
            else -> {
                val k = ease(seg(4300f, 5300f, tt))
                px = lerp(210f, 204f, k)
                py = lerp(47f, 112f, k)
            }
        }
        ripple(75f, 53f, seg(950f, 1250f, tt), 2f, 10f)
        ripple(75f, 53f, seg(1110f, 1410f, tt), 2f, 10f)
        ripple(210f, 47f, seg(4000f, 4300f, tt), 2f, 10f)
        cursor(px, py, intro, 0.72f)
        c.restore()
        c.restore()
    }

    /** 蒜鸟电脑端的窗口，inner 是里面内容的显现程度（窗口还小时先不画） */
    private fun window(l: Float, top: Float, r: Float, b: Float, a: Float, inner: Float) {
        fill.color = Ui.alpha(palette.tile, a)
        rr(l, top, r, b, 4f, fill)
        line.color = Ui.alpha(palette.line, a)
        line.strokeWidth = 0.8f
        rr(l, top, r, b, 4f, line)
        val k = a * inner
        if (k <= 0f) return
        bird(l + 6.5f, top + 6f, 7f, k)
        text("蒜鸟", l + 11.5f, top + 8f, 4.6f, 850, Ui.alpha(palette.fg, k))
        line.color = Ui.alpha(palette.fg, k)
        line.strokeWidth = 0.9f
        c.drawLine(r - 10f, top + 4f, r - 6f, top + 8f, line)
        c.drawLine(r - 6f, top + 4f, r - 10f, top + 8f, line)
        fill.color = Ui.alpha(palette.fg, 0.045f * k)
        c.drawRect(l + 0.5f, top + 12f, l + 22f, b - 0.5f, fill)
        fill.color = Ui.alpha(palette.fg, 0.14f * k)
        for (i in 0 until 4) rr(l + 5f, top + 17f + 7f * i, l + 17f, top + 19.5f + 7f * i, 1.2f, fill)
        fill.color = Ui.alpha(palette.fg, 0.06f * k)
        rr(l + 28f, top + 16f, r - 7f, top + 38f, 3f, fill)
        rr(l + 28f, top + 43f, (l + r) / 2f + 10f, b - 7f, 3f, fill)
        rr((l + r) / 2f + 14f, top + 43f, r - 7f, b - 7f, 3f, fill)
    }
}

/** 第 2 步：手机停在蓝牙设置页，电脑「添加设备」里点这部手机，两边核对同一串数字，连上打勾 */
@SuppressLint("ViewConstructor")
internal class PairScene(owner: Tutorial, ctx: Context) : TutorialScene(owner, ctx, 4360f) {
    var phoneName = "这部手机"
        set(v) {
            if (field != v) {
                field = v
                shortName = null
            }
        }
    private var shortName: String? = null
    private val screenClip = Path()

    override fun render() {
        val intro = ease(seg(0f, 560f))
        val tt = loop(560f, 5600f)
        val back = 1f - seg(5000f, 5500f, tt) // 一轮末尾回到没配对的样子
        val linked = ease(seg(3100f, 3500f, tt)) * back
        link(tt, linked, intro, back)

        // 手机：蓝牙设置页
        c.save()
        c.translate(-14f * (1f - intro), 0f)
        phoneBody(40f, 56f, 102f, 180f, 10f, intro)
        screenClip.reset()
        screenClip.addRoundRect(44f, 60f, 98f, 176f, 7f, 7f, Path.Direction.CW)
        c.save()
        c.clipPath(screenClip)
        val ink = Ui.alpha(palette.fg, intro)
        val grey = Ui.alpha(palette.sub, intro)
        text("蓝牙", 49f, 74f, 7.5f, 900, ink)
        fill.color = ink
        rr(81f, 67.5f, 93f, 74f, 3.25f, fill)
        fill.color = Ui.alpha(palette.tile, intro)
        c.drawCircle(89.75f, 70.75f, 2.3f, fill)
        text("可被附近设备发现", 49f, 85f, 4.6f, 650, grey)
        text("已配对的设备", 49f, 97f, 4.3f, 750, grey)
        val row = seg(3300f, 3600f, tt) * back
        if (row > 0f) {
            fill.color = Ui.alpha(palette.tile, row * intro)
            rr(47f, 101f, 95f, 114f, 3f, fill)
            miniLaptop(53f, 107.2f, row * intro, 0.8f)
            text("我的电脑", 59f, 109.6f, 5f, 750, Ui.alpha(palette.fg, row * intro))
        }
        text("可用的设备", 49f, 126f, 4.3f, 750, grey)
        fill.color = Ui.alpha(palette.fg, 0.05f * intro)
        rr(47f, 130f, 95f, 141f, 3f, fill)
        rr(47f, 144f, 95f, 155f, 3f, fill)
        val ask = seg(1900f, 2100f, tt) * (1f - seg(2950f, 3150f, tt))
        if (ask > 0f) {
            fill.color = Ui.alpha(0xFF000000.toInt(), 0.22f * ask)
            c.drawRect(44f, 60f, 98f, 176f, fill)
            val s = lerp(0.9f, 1f, pop(seg(1900f, 2200f, tt)))
            c.save()
            c.scale(s, s, 71f, 123f)
            fill.color = Ui.alpha(palette.tile, ask)
            rr(47f, 98f, 95f, 148f, 6f, fill)
            textMid("蓝牙配对请求", 71f, 106.5f, 4.3f, 750, Ui.alpha(palette.sub, ask))
            textMid(Tutorial.CODE, 71f, 119f, 8.2f, 900, Ui.alpha(palette.fg, ask))
            val bs = 1f - 0.08f * hold(tt, 2700f, 2800f)
            c.save()
            c.scale(bs, bs, 71f, 136f)
            fill.color = Ui.alpha(palette.fg, ask)
            rr(54f, 130f, 88f, 142f, 6f, fill)
            textMid("配对", 71f, 136f, 5.2f, 850, Ui.alpha(palette.tile, ask))
            c.restore()
            c.restore()
        }
        c.restore()
        val fa = seg(2350f, 2550f, tt) * (1f - seg(2900f, 3100f, tt))
        if (fa > 0f) {
            val k = ease(seg(2350f, 2650f, tt))
            finger(lerp(96f, 74f, k), lerp(168f, 139f, k), hold(tt, 2700f, 2800f), fa, 0.75f)
        }
        c.restore()

        // 电脑：「添加设备」窗口
        c.save()
        c.translate(14f * (1f - intro), 0f)
        laptop(182f, 70f, 282f, 138f, intro, 5f)
        c.save()
        c.clipRect(187f, 75f, 277f, 133f)
        fill.color = Ui.alpha(palette.tile, intro)
        rr(193f, 80f, 271f, 128f, 3.5f, fill)
        line.color = Ui.alpha(palette.line, intro)
        line.strokeWidth = 0.7f
        rr(193f, 80f, 271f, 128f, 3.5f, line)
        text("添加设备", 198f, 89f, 5.4f, 900, ink)
        text("正在搜索…", 198f, 96.5f, 4f, 650, grey)
        val found = seg(600f, 850f, tt) * back * intro
        if (found > 0f) {
            val chosen = seg(1300f, 1360f, tt)
            val dy = 3f * (1f - found)
            fill.color = Ui.alpha(palette.fg, (0.05f + 0.07f * chosen) * found)
            rr(197f, 100f + dy, 267f, 112f + dy, 2.5f, fill)
            line.color = Ui.alpha(palette.fg, found)
            line.strokeWidth = 0.8f
            rr(201f, 102.5f + dy, 205f, 109.5f + dy, 1f, line)
            val label = shortName ?: fit(phoneName, 4.8f, 750, 54f).also { shortName = it }
            text(label, 208.5f, 108f + dy, 4.8f, 750, Ui.alpha(palette.fg, found))
        }
        if (ask > 0f) {
            val s = lerp(0.9f, 1f, pop(seg(1900f, 2200f, tt)))
            c.save()
            c.scale(s, s, 232f, 105f)
            fill.color = Ui.alpha(palette.tile, ask)
            rr(197f, 84f, 267f, 126f, 4f, fill)
            line.color = Ui.alpha(palette.line, ask)
            line.strokeWidth = 0.8f
            rr(197f, 84f, 267f, 126f, 4f, line)
            textMid(Tutorial.CODE, 232f, 98f, 8f, 900, Ui.alpha(palette.fg, ask))
            fill.color = Ui.alpha(palette.fg, ask)
            rr(216f, 109f, 248f, 120f, 5.5f, fill)
            textMid("连接", 232f, 114.5f, 5f, 850, Ui.alpha(palette.tile, ask))
            c.restore()
        }
        // 鼠标：点列表里的手机 → 点「连接」→ 回去
        val px: Float
        val py: Float
        when {
            tt < 2000f -> {
                val k = ease(seg(900f, 1250f, tt))
                px = lerp(262f, 232f, k)
                py = lerp(126f, 107f, k)
            }
            tt < 3150f -> {
                val k = ease(seg(2300f, 2650f, tt))
                px = 232f
                py = lerp(107f, 115f, k)
            }
            else -> {
                val k = ease(seg(3200f, 3700f, tt))
                px = lerp(232f, 262f, k)
                py = lerp(115f, 126f, k)
            }
        }
        ripple(232f, 107f, seg(1300f, 1550f, tt), 2f, 9f)
        ripple(232f, 115f, seg(2900f, 3150f, tt), 2f, 9f)
        cursor(px, py, intro, 0.55f)
        c.restore()
        c.restore()
    }

    /** 中间：没连上是一串虚点，亮点来回跑、蓝牙标志一圈圈往外扩；连上变实线、标志换成勾 */
    private fun link(tt: Float, linked: Float, a: Float, back: Float) {
        if (linked < 1f) {
            val hx = 106f + 70f * ((tt % 1400f) / 1400f)
            for (i in 0 until 5) {
                for (x in floatArrayOf(110f + 4f * i, 156f + 4f * i)) {
                    val glow = (1f - abs(x - hx) / 8f).coerceIn(0f, 1f)
                    fill.color = Ui.alpha(palette.fg, (0.22f + 0.5f * glow) * (1f - linked) * a)
                    c.drawCircle(x, 112f, 1.1f, fill)
                }
            }
        }
        if (linked > 0f) {
            line.color = Ui.alpha(palette.fg, a)
            line.strokeWidth = 1.6f
            c.drawLine(110f, 112f, lerp(110f, 172f, linked), 112f, line)
        }
        if (linked < 1f) ripple(141f, 112f, (tt % 1400f) / 1400f, 15f, 24f, (1f - linked) * a)
        val s = pop(seg(150f, 650f)) * (1f + 0.12f * sin(PI.toFloat() * seg(3100f, 3450f, tt)) * back)
        if (s <= 0f) return
        c.save()
        c.translate(141f, 112f)
        c.scale(s, s)
        fill.color = Ui.alpha(palette.fg, a)
        c.drawCircle(0f, 0f, 15f, fill)
        val done = seg(3100f, 3250f, tt) * back
        if (done < 1f) {
            line.color = Ui.alpha(palette.tile, (1f - done) * a)
            line.strokeWidth = 1.8f
            path.reset()
            path.moveTo(-4.2f, -4.2f)
            path.lineTo(4.2f, 3.8f)
            path.lineTo(0f, 7.6f)
            path.lineTo(0f, -7.6f)
            path.lineTo(4.2f, -3.8f)
            path.lineTo(-4.2f, 4.2f)
            c.drawPath(path, line)
        }
        if (done > 0f) check(0f, 0f, 17f, seg(3200f, 3550f, tt), Ui.alpha(palette.tile, done * a), 2.2f)
        c.restore()
    }
}

/**
 * 扫码那页（选了局域网才有）：电脑上出二维码，手机上蒜鸟的扫码界面对准、扫描线扫过，认出来打勾，
 * 手机换成蒜鸟、顶上写「局域网」；中间虚点变实线，Wi-Fi 标志外面一圈绿、下面挂「局域网」
 */
@SuppressLint("ViewConstructor")
internal class LanScene(owner: Tutorial, ctx: Context) : TutorialScene(owner, ctx, 4300f) {
    private val screenClip = Path()

    private val code = qrModules()
    private val lime = 0xFF9BE03A.toInt()

    override fun render() {
        val intro = ease(seg(0f, 560f))
        val tt = loop(560f, 5600f)
        val back = 1f - seg(5000f, 5500f, tt) // 一轮末尾回到还没扫的样子
        val aim = ease(seg(700f, 1200f, tt)) * back // 手机对准了，取景框里出现二维码
        val found = seg(2500f, 2650f, tt) * back // 认出来了
        val app = ease(seg(3100f, 3400f, tt)) * back // 手机换成蒜鸟
        val linked = ease(seg(3500f, 3900f, tt)) * back
        link(tt, linked, intro)

        // 手机：扫码界面 → 蒜鸟
        c.save()
        c.translate(-14f * (1f - intro), 0f)
        phoneBody(40f, 56f, 102f, 180f, 10f, intro)
        screenClip.reset()
        screenClip.addRoundRect(44f, 60f, 98f, 176f, 7f, 7f, Path.Direction.CW)
        c.save()
        c.clipPath(screenClip)
        val scan = intro * (1f - app)
        if (scan > 0f) {
            fill.color = Ui.alpha(0xFF262624.toInt(), scan)
            c.drawRect(44f, 60f, 98f, 176f, fill)
            textMid("扫码连接电脑", 71f, 70f, 5.4f, 850, Ui.alpha(0xFFFFFFFF.toInt(), scan))
            // 取景框 54..88 × 96..130
            if (aim > 0f) {
                c.save()
                val s = lerp(1.25f, 1f, aim)
                c.translate(lerp(8f, 0f, aim), lerp(-6f, 0f, aim))
                c.scale(s, s, 71f, 113f)
                qr(58f, 100f, 26f, aim * scan, 0xFF262624.toInt())
                c.restore()
            }
            val corner = if (found >= 0.5f) lime else 0xFFFFFFFF.toInt()
            line.color = Ui.alpha(corner, scan)
            line.strokeWidth = 1.5f
            val L = 7f
            for ((x, y, dx, dy) in listOf(
                floatArrayOf(54f, 96f, 1f, 1f), floatArrayOf(88f, 96f, -1f, 1f),
                floatArrayOf(54f, 130f, 1f, -1f), floatArrayOf(88f, 130f, -1f, -1f),
            )) {
                path.reset()
                path.moveTo(x, y + dy * L)
                path.lineTo(x, y)
                path.lineTo(x + dx * L, y)
                c.drawPath(path, line)
            }
            // 扫描线：对准以后从上往下扫两遍，认出来就停
            val sweep = seg(1200f, 2500f, tt)
            if (sweep > 0f && found < 1f) {
                val y = lerp(97f, 129f, (sweep * 2f) % 1f)
                val a = scan * (1f - found)
                for (k in 0 until 6) { // 扫描线上面一小段渐亮的光
                    fill.color = Ui.alpha(lime, 0.075f * (k + 1) * a)
                    c.drawRect(56f, y - 9f + 1.5f * k, 86f, y - 7.5f + 1.5f * k, fill)
                }
                fill.color = Ui.alpha(lime, a)
                rr(55f, y - 0.6f, 87f, y + 0.6f, 0.6f, fill)
            }
            if (found > 0f) {
                val s = pop(seg(2500f, 2850f, tt))
                fill.color = Ui.alpha(lime, scan)
                c.drawCircle(71f, 113f, 7.5f * s, fill)
                check(71f, 113f, 9f, seg(2600f, 2900f, tt), Ui.alpha(0xFF121212.toInt(), scan), 1.6f)
            }
            val hint = if (found > 0f) "认出来了" else "对准电脑上的二维码"
            textMid(hint, 71f, 160f, 4.2f, 650, Ui.alpha(0xFFCFCFCA.toInt(), scan))
        }
        if (app > 0f) {
            val a = app * intro
            val ink = Ui.alpha(palette.fg, a)
            text("蒜鸟", 50f, 74f, 6.6f, 900, ink)
            // 顶上的状态：连上前「正在连接」，连上后绿底「局域网」
            fill.color = Ui.alpha(if (linked > 0.5f) limeBg else palette.tile, a)
            rr(70f, 66.5f, 94f, 74.5f, 4f, fill)
            fill.color = Ui.alpha(if (linked > 0.5f) limeInk else palette.mut, a)
            c.drawCircle(74f, 70.5f, 1.3f, fill)
            textMid(if (linked > 0.5f) "局域网" else "连接中", 84f, 70.5f, 4f, 850, Ui.alpha(if (linked > 0.5f) limeInk else palette.sub, a))
            fill.color = Ui.alpha(palette.tile, a)
            rr(48f, 82f, 94f, 128f, 5f, fill)
            textMid("触控板", 71f, 105f, 4.2f, 650, Ui.alpha(palette.mut, a))
            for (i in 0 until 2) for (j in 0 until 3) {
                val l = 48f + j * 16f
                val top = 133f + i * 16f
                rr(l, top, l + 14f, top + 13f, 3f, fill)
            }
        }
        c.restore()
        c.restore()

        // 电脑：「扫码连接手机」窗口，二维码淡入；连上后二维码上打勾、写「已绑定」
        c.save()
        c.translate(14f * (1f - intro), 0f)
        laptop(182f, 70f, 282f, 138f, intro, 5f)
        c.save()
        c.clipRect(187f, 75f, 277f, 133f)
        fill.color = Ui.alpha(palette.tile, intro)
        rr(193f, 80f, 271f, 128f, 3.5f, fill)
        line.color = Ui.alpha(palette.line, intro)
        line.strokeWidth = 0.7f
        rr(193f, 80f, 271f, 128f, 3.5f, line)
        text("扫码连接手机", 198f, 89f, 5.2f, 900, Ui.alpha(palette.fg, intro))
        val shown = ease(seg(150f, 600f, tt)) * intro * lerp(0.4f, 1f, back)
        fill.color = Ui.alpha(0xFFFFFFFF.toInt(), shown)
        rr(197f, 92.5f, 227.5f, 123f, 1f, fill)
        qr(198.5f, 94f, 27.5f, shown, 0xFF121212.toInt())
        fill.color = Ui.alpha(palette.line, intro)
        rr(232f, 98f, 262f, 101f, 1.5f, fill)
        rr(232f, 105f, 262f, 108f, 1.5f, fill)
        rr(232f, 112f, 252f, 115f, 1.5f, fill)
        val bound = seg(3600f, 3800f, tt) * back * intro
        if (bound > 0f) {
            fill.color = Ui.alpha(0xFFFFFFFF.toInt(), 0.82f * bound)
            c.drawRect(197f, 92.5f, 227.5f, 123f, fill)
            fill.color = Ui.alpha(lime, bound)
            c.drawCircle(212.25f, 107.75f, 7.5f * pop(seg(3600f, 3950f, tt)), fill)
            check(212.25f, 107.75f, 9f, seg(3700f, 4000f, tt), Ui.alpha(0xFF121212.toInt(), bound), 1.6f)
            text("已绑定", 232f, 123f, 4.6f, 850, Ui.alpha(limeInk, bound))
        }
        c.restore()
        c.restore()
    }

    private fun qr(x: Float, y: Float, size: Float, a: Float, color: Int) {
        if (a <= 0f) return
        c.save()
        c.translate(x, y)
        c.scale(size / 25f, size / 25f)
        fill.color = Ui.alpha(color, a)
        c.drawPath(code, fill)
        c.restore()
    }

    /** 中间：没连上是一串虚点、亮点来回跑，Wi-Fi 标志一圈圈往外扩；连上变实线，外面一圈绿，下面挂「局域网」 */
    private fun link(tt: Float, linked: Float, a: Float) {
        if (linked < 1f) {
            val hx = 106f + 70f * ((tt % 1400f) / 1400f)
            for (i in 0 until 5) {
                for (x in floatArrayOf(110f + 4f * i, 156f + 4f * i)) {
                    val glow = (1f - abs(x - hx) / 8f).coerceIn(0f, 1f)
                    fill.color = Ui.alpha(palette.fg, (0.22f + 0.5f * glow) * (1f - linked) * a)
                    c.drawCircle(x, 112f, 1.1f, fill)
                }
            }
            ripple(141f, 112f, (tt % 1400f) / 1400f, 15f, 24f, (1f - linked) * a)
        }
        if (linked > 0f) {
            line.color = Ui.alpha(palette.fg, a)
            line.strokeWidth = 1.6f
            c.drawLine(110f, 112f, lerp(110f, 124f, linked), 112f, line)
            c.drawLine(158f, 112f, lerp(158f, 172f, linked), 112f, line)
            line.color = Ui.alpha(lime, linked * a)
            line.strokeWidth = 1.5f
            c.drawCircle(141f, 112f, lerp(15f, 18.5f, linked), line)
            val w = textWidth("局域网", 5f, 850) + 9f
            val y = 140f - 3f * (1f - linked)
            fill.color = Ui.alpha(limeBg, linked * a)
            rr(141f - w / 2f, y - 5.5f, 141f + w / 2f, y + 5.5f, 5.5f, fill)
            textMid("局域网", 141f, y, 5f, 850, Ui.alpha(limeInk, linked * a))
        }
        val s = pop(seg(150f, 650f)) * (1f + 0.12f * sin(PI.toFloat() * seg(3500f, 3850f, tt)))
        if (s <= 0f) return
        c.save()
        c.translate(141f, 112f)
        c.scale(s, s)
        fill.color = Ui.alpha(palette.fg, a)
        c.drawCircle(0f, 0f, 15f, fill)
        // Wi-Fi：三道弧 + 一个点
        line.color = Ui.alpha(palette.tile, a)
        line.strokeWidth = 1.8f
        for (r in floatArrayOf(3.6f, 7f, 10.4f)) {
            box.set(-r, 5f - r, r, 5f + r)
            c.drawArc(box, 228f, 84f, false, line)
        }
        fill.color = Ui.alpha(palette.tile, a)
        c.drawCircle(0f, 5f, 1.4f, fill)
        c.restore()
    }
}

/**
 * 扫码配对那页（选了蓝牙的主路）：电脑上出二维码，手机扫码界面对准、扫描线扫过；手机弹「蓝牙配对请求」，
 * 手指点「配对」，电脑上冒出「自动同意」；手机换成蒜鸟、顶上写「蓝牙」，中间虚点变实线、蓝牙标志外一圈绿、
 * 下面挂「蓝牙」，电脑上的二维码打勾、写「已用蓝牙配对」
 */
@SuppressLint("ViewConstructor")
internal class BtScanScene(owner: Tutorial, ctx: Context) : TutorialScene(owner, ctx, 4500f) {
    private val screenClip = Path()
    private val code = qrModules()
    private val lime = 0xFF9BE03A.toInt()

    override fun render() {
        val intro = ease(seg(0f, 560f))
        val tt = loop(560f, 6000f)
        val back = 1f - seg(5400f, 5900f, tt) // 一轮末尾回到还没扫的样子
        val aim = ease(seg(600f, 1100f, tt)) * back
        val found = seg(2100f, 2250f, tt) * back
        val ask = seg(2500f, 2700f, tt) * (1f - seg(3550f, 3750f, tt)) * back // 系统的配对框
        val agreed = seg(3350f, 3550f, tt) * back // 电脑上「自动同意」
        val app = ease(seg(3700f, 4000f, tt)) * back
        val linked = ease(seg(4000f, 4400f, tt)) * back
        link(tt, linked, intro)

        // 手机：扫码界面 → 配对框 → 蒜鸟
        c.save()
        c.translate(-14f * (1f - intro), 0f)
        phoneBody(40f, 56f, 102f, 180f, 10f, intro)
        screenClip.reset()
        screenClip.addRoundRect(44f, 60f, 98f, 176f, 7f, 7f, Path.Direction.CW)
        c.save()
        c.clipPath(screenClip)
        val scan = intro * (1f - app)
        if (scan > 0f) {
            fill.color = Ui.alpha(0xFF262624.toInt(), scan)
            c.drawRect(44f, 60f, 98f, 176f, fill)
            textMid("扫码配对", 71f, 70f, 5.4f, 850, Ui.alpha(0xFFFFFFFF.toInt(), scan))
            if (aim > 0f) {
                c.save()
                val s = lerp(1.25f, 1f, aim)
                c.translate(lerp(8f, 0f, aim), lerp(-6f, 0f, aim))
                c.scale(s, s, 71f, 113f)
                qr(58f, 100f, 26f, aim * scan, 0xFF262624.toInt())
                c.restore()
            }
            line.color = Ui.alpha(if (found >= 0.5f) lime else 0xFFFFFFFF.toInt(), scan)
            line.strokeWidth = 1.5f
            val L = 7f
            for ((x, y, dx, dy) in listOf(
                floatArrayOf(54f, 96f, 1f, 1f), floatArrayOf(88f, 96f, -1f, 1f),
                floatArrayOf(54f, 130f, 1f, -1f), floatArrayOf(88f, 130f, -1f, -1f),
            )) {
                path.reset()
                path.moveTo(x, y + dy * L)
                path.lineTo(x, y)
                path.lineTo(x + dx * L, y)
                c.drawPath(path, line)
            }
            val sweep = seg(1100f, 2100f, tt)
            if (sweep > 0f && found < 1f) {
                val y = lerp(97f, 129f, (sweep * 2f) % 1f)
                val a = scan * (1f - found)
                for (k in 0 until 6) {
                    fill.color = Ui.alpha(lime, 0.075f * (k + 1) * a)
                    c.drawRect(56f, y - 9f + 1.5f * k, 86f, y - 7.5f + 1.5f * k, fill)
                }
                fill.color = Ui.alpha(lime, a)
                rr(55f, y - 0.6f, 87f, y + 0.6f, 0.6f, fill)
            }
            textMid("对准电脑上的二维码", 71f, 160f, 4.2f, 650, Ui.alpha(0xFFCFCFCA.toInt(), scan * (1f - ask)))
            // 系统弹的「蓝牙配对请求」：从下面浮上来
            if (ask > 0f) {
                val rise = 10f * (1f - ease(seg(2500f, 2800f, tt)))
                fill.color = Ui.alpha(palette.tile, ask * scan)
                rr(47f, 128f + rise, 95f, 173f + rise, 6f, fill)
                textMid("蓝牙配对请求", 71f, 136f + rise, 4.3f, 750, Ui.alpha(palette.sub, ask * scan))
                textMid(Tutorial.CODE, 71f, 147f + rise, 7.6f, 900, Ui.alpha(palette.fg, ask * scan))
                val bs = 1f - 0.08f * hold(tt, 3250f, 3350f)
                c.save()
                c.scale(bs, bs, 71f, 162f + rise)
                fill.color = Ui.alpha(palette.fg, ask * scan)
                rr(54f, 156f + rise, 88f, 168f + rise, 6f, fill)
                textMid("配对", 71f, 162f + rise, 5.2f, 850, Ui.alpha(palette.tile, ask * scan))
                c.restore()
            }
        }
        if (app > 0f) {
            val a = app * intro
            text("蒜鸟", 50f, 74f, 6.6f, 900, Ui.alpha(palette.fg, a))
            fill.color = Ui.alpha(if (linked > 0.5f) limeBg else palette.tile, a)
            rr(70f, 66.5f, 94f, 74.5f, 4f, fill)
            fill.color = Ui.alpha(if (linked > 0.5f) limeInk else palette.mut, a)
            c.drawCircle(74f, 70.5f, 1.3f, fill)
            textMid(if (linked > 0.5f) "蓝牙" else "连接中", 84f, 70.5f, 4f, 850, Ui.alpha(if (linked > 0.5f) limeInk else palette.sub, a))
            fill.color = Ui.alpha(palette.tile, a)
            rr(48f, 82f, 94f, 128f, 5f, fill)
            textMid("触控板", 71f, 105f, 4.2f, 650, Ui.alpha(palette.mut, a))
            for (i in 0 until 2) for (j in 0 until 3) {
                val l = 48f + j * 16f
                val top = 133f + i * 16f
                rr(l, top, l + 14f, top + 13f, 3f, fill)
            }
        }
        c.restore()
        // 手指点「配对」
        val fa = seg(2850f, 3050f, tt) * (1f - seg(3450f, 3650f, tt)) * back
        if (fa > 0f) {
            val k = ease(seg(2850f, 3150f, tt))
            finger(lerp(96f, 74f, k), lerp(186f, 165f, k), hold(tt, 3250f, 3350f), fa, 0.75f)
        }
        c.restore()

        // 电脑：「扫码连接手机」窗口，二维码淡入；手机点了配对冒出「自动同意」，连上后二维码打勾
        c.save()
        c.translate(14f * (1f - intro), 0f)
        laptop(182f, 70f, 282f, 138f, intro, 5f)
        c.save()
        c.clipRect(187f, 75f, 277f, 133f)
        fill.color = Ui.alpha(palette.tile, intro)
        rr(193f, 80f, 271f, 128f, 3.5f, fill)
        line.color = Ui.alpha(palette.line, intro)
        line.strokeWidth = 0.7f
        rr(193f, 80f, 271f, 128f, 3.5f, line)
        text("扫码连接手机", 198f, 89f, 5.2f, 900, Ui.alpha(palette.fg, intro))
        val shown = ease(seg(150f, 600f, tt)) * intro * lerp(0.4f, 1f, back)
        fill.color = Ui.alpha(0xFFFFFFFF.toInt(), shown)
        rr(197f, 92.5f, 227.5f, 123f, 1f, fill)
        qr(198.5f, 94f, 27.5f, shown, 0xFF121212.toInt())
        val bound = seg(4100f, 4300f, tt) * back * intro
        // 二维码右边的几行字，冒出「自动同意」时让位
        fill.color = Ui.alpha(palette.line, intro)
        if (agreed <= 0f) {
            rr(232f, 98f, 262f, 101f, 1.5f, fill)
            rr(232f, 105f, 262f, 108f, 1.5f, fill)
            rr(232f, 112f, 252f, 115f, 1.5f, fill)
        }
        // 「✓ 自动同意」小标
        val tag = agreed * (1f - seg(3850f, 4050f, tt)) * intro // 「已用蓝牙配对」出来前就收起
        if (tag > 0f) {
            val s = pop(seg(3350f, 3650f, tt))
            c.save()
            c.scale(s, s, 248f, 108f)
            fill.color = Ui.alpha(limeBg, tag)
            rr(232f, 102f, 266f, 114f, 6f, fill)
            check(238.5f, 108f, 6f, seg(3400f, 3650f, tt), Ui.alpha(limeInk, tag), 1.2f)
            text("自动同意", 242.5f, 110f, 4.4f, 850, Ui.alpha(limeInk, tag))
            c.restore()
        }
        if (bound > 0f) {
            fill.color = Ui.alpha(0xFFFFFFFF.toInt(), 0.82f * bound)
            c.drawRect(197f, 92.5f, 227.5f, 123f, fill)
            fill.color = Ui.alpha(lime, bound)
            c.drawCircle(212.25f, 107.75f, 7.5f * pop(seg(4100f, 4450f, tt)), fill)
            check(212.25f, 107.75f, 9f, seg(4200f, 4500f, tt), Ui.alpha(0xFF121212.toInt(), bound), 1.6f)
            text("已用蓝牙", 232f, 105f, 4.6f, 850, Ui.alpha(limeInk, bound))
            text("配对", 232f, 112f, 4.6f, 850, Ui.alpha(limeInk, bound))
        }
        c.restore()
        c.restore()
    }

    private fun qr(x: Float, y: Float, size: Float, a: Float, color: Int) {
        if (a <= 0f) return
        c.save()
        c.translate(x, y)
        c.scale(size / 25f, size / 25f)
        fill.color = Ui.alpha(color, a)
        c.drawPath(code, fill)
        c.restore()
    }

    /** 中间：没连上是一串虚点、亮点来回跑，蓝牙标志一圈圈往外扩；连上变实线，外面一圈绿，下面挂「蓝牙」 */
    private fun link(tt: Float, linked: Float, a: Float) {
        if (linked < 1f) {
            val hx = 106f + 70f * ((tt % 1400f) / 1400f)
            for (i in 0 until 5) {
                for (x in floatArrayOf(110f + 4f * i, 156f + 4f * i)) {
                    val glow = (1f - abs(x - hx) / 8f).coerceIn(0f, 1f)
                    fill.color = Ui.alpha(palette.fg, (0.22f + 0.5f * glow) * (1f - linked) * a)
                    c.drawCircle(x, 112f, 1.1f, fill)
                }
            }
            ripple(141f, 112f, (tt % 1400f) / 1400f, 15f, 24f, (1f - linked) * a)
        }
        if (linked > 0f) {
            line.color = Ui.alpha(palette.fg, a)
            line.strokeWidth = 1.6f
            c.drawLine(110f, 112f, lerp(110f, 124f, linked), 112f, line)
            c.drawLine(158f, 112f, lerp(158f, 172f, linked), 112f, line)
            line.color = Ui.alpha(lime, linked * a)
            line.strokeWidth = 1.5f
            c.drawCircle(141f, 112f, lerp(15f, 18.5f, linked), line)
            val w = textWidth("蓝牙", 5f, 850) + 9f
            val y = 140f - 3f * (1f - linked)
            fill.color = Ui.alpha(limeBg, linked * a)
            rr(141f - w / 2f, y - 5.5f, 141f + w / 2f, y + 5.5f, 5.5f, fill)
            textMid("蓝牙", 141f, y, 5f, 850, Ui.alpha(limeInk, linked * a))
        }
        val s = pop(seg(150f, 650f)) * (1f + 0.12f * sin(PI.toFloat() * seg(4000f, 4350f, tt)))
        if (s <= 0f) return
        c.save()
        c.translate(141f, 112f)
        c.scale(s, s)
        fill.color = Ui.alpha(palette.fg, a)
        c.drawCircle(0f, 0f, 15f, fill)
        line.color = Ui.alpha(palette.tile, a)
        line.strokeWidth = 1.8f
        path.reset()
        path.moveTo(-4.2f, -4.2f)
        path.lineTo(4.2f, 3.8f)
        path.lineTo(0f, 7.6f)
        path.lineTo(0f, -7.6f)
        path.lineTo(4.2f, -3.8f)
        path.lineTo(-4.2f, 4.2f)
        c.drawPath(path, line)
        c.restore()
    }
}

/**
 * 选连接方式那页：左边手机（相册）、右边电脑（「下载 › 蒜鸟」两个空位），中间两条路：上面蓝牙、下面局域网，
 * 各送一张照片过去，局域网的先到；接着网断了（Wi-Fi 标志变灰、划掉），局域网那张送不到，蓝牙那张照样送到。
 * 选好一种以后：另一条淡下去，选中的那条变实线、标志外面一圈绿，一直在送照片
 */
@SuppressLint("ViewConstructor")
/**
 * 「语音识别用哪个」的画：左边手机在听（声波跳），中间一条路上麦克风标志，右边一朵写着「豆包」的云。
 * 选了豆包：路是实线、小点往云那边走，「联网」绿标签；选了本地：云和路淡掉，手机下面「本地模型」绿标签（下载中带百分比）
 */
internal class VoiceChoiceScene(owner: Tutorial, ctx: Context) : TutorialScene(owner, ctx, 1800f) {
    private val lime = 0xFF9BE03A.toInt()
    private val y = 112f

    override fun render() {
        val intro = ease(seg(0f, 560f))
        val local = voiceNow == "local"
        val busy = modelBusy
        val have = modelHave
        val cloudA = intro * (if (local) 0.25f else 1f)

        // 路：豆包是实线，小点往云走；本地是灰虚点
        if (!local) {
            line.color = Ui.alpha(palette.fg, intro)
            line.strokeWidth = 1.6f
            c.drawLine(122f, y, 141f, y, line)
            c.drawLine(169f, y, 190f, y, line)
            for (i in 0 until 3) {
                val k = ((t / 1400f) + i / 3f) % 1f
                val x = lerp(124f, 188f, k)
                if (x in 139f..171f) continue
                fill.color = Ui.alpha(lime, intro * seg(0f, 0.1f, k) * (1f - seg(0.9f, 1f, k)))
                c.drawCircle(x, y, 2f, fill)
            }
        } else {
            for (i in 0 until 17) {
                val x = 122f + i * 4.2f
                if (x in 141f..169f) continue
                fill.color = Ui.alpha(palette.fg, 0.2f * intro)
                c.drawCircle(x, y, 1.1f, fill)
            }
        }
        // 路中间的麦克风标志
        val s = pop(seg(150f, 650f))
        if (s > 0f) {
            c.save()
            c.translate(155f, y)
            c.scale(s, s)
            if (!local) {
                line.color = Ui.alpha(lime, intro)
                line.strokeWidth = 1.6f
                c.drawCircle(0f, 0f, 14f, line)
            }
            fill.color = Ui.alpha(palette.fg, cloudA)
            c.drawCircle(0f, 0f, 11f, fill)
            mic(0f, 0.6f, Ui.alpha(palette.tile, cloudA), 0.62f)
            c.restore()
        }
        if (!local) chip("联网", 155f, y - 24f, intro, true)

        // 云：豆包
        c.save()
        c.translate(10f * (1f - intro), 0f)
        val cloud = cloudPath(232f, y - 2f, 0.92f)
        fill.color = Ui.alpha(palette.tile, cloudA)
        c.drawPath(cloud, fill)
        line.color = Ui.alpha(palette.fg, cloudA)
        line.strokeWidth = 2f
        c.drawPath(cloud, line)
        textMid("豆包", 234f, y + 4f, 11f, 900, Ui.alpha(palette.fg, cloudA))
        c.restore()

        // 手机：在听，声波跳
        c.save()
        c.translate(-10f * (1f - intro), 0f)
        phoneBody(58f, 52f, 112f, 168f, 10f, intro)
        for (i in 0 until 6) {
            val h = 6f + 13f * abs(wave(900f + i * 130f, i * 0.37f))
            fill.color = Ui.alpha(palette.fg, 0.85f * intro)
            rr(68.5f + i * 6.4f, 98f - h / 2f, 71.5f + i * 6.4f, 98f + h / 2f, 1.5f, fill)
        }
        fill.color = Ui.alpha(palette.tile, intro)
        rr(68f, 132f, 102f, 156f, 6f, fill)
        mic(85f, 145f, Ui.alpha(palette.fg, intro), 0.5f)
        c.restore()

        // 手机下面：本地模型（选了本地，或者在下、下好了）
        if (local || busy || have) {
            val label = when {
                have -> "本地模型 ✓"
                busy -> "本地模型 $modelPct%"
                else -> "本地模型"
            }
            chip(label, 85f, 186f, intro, local || have || busy)
        }
    }

    /** 绿底（on）或白底的小标签 */
    private fun chip(s: String, x: Float, cy: Float, a: Float, on: Boolean) {
        if (a <= 0f) return
        val w = textWidth(s, 7f, 850) + 14f
        fill.color = Ui.alpha(if (on) limeBg else palette.tile, a)
        rr(x - w / 2f, cy - 8f, x + w / 2f, cy + 8f, 8f, fill)
        textMid(s, x, cy, 7f, 850, Ui.alpha(if (on) limeInk else palette.sub, a))
    }
}

internal class ChoiceScene(owner: Tutorial, ctx: Context) : TutorialScene(owner, ctx, 2400f) {
    private val lime = 0xFF9BE03A.toInt()
    private val sky = if (palette.dark) 0xFF2D4157.toInt() else 0xFFCFE6F7.toInt()
    private val hill = if (palette.dark) 0xFF6C9BC7.toInt() else 0xFF5B95C9.toInt()
    private val btY = 94f
    private val lanY = 132f

    /** 画面里现在按哪种画（选了以后从选的那一刻起重新开始送） */
    private var drawn: Tutorial.Mode? = null
    private var chosenAt = -10000f
    private var brokeAtChoice = 0f
    private var lastBroke = 0f

    override fun restart() {
        drawn = mode
        chosenAt = -10000f
        brokeAtChoice = 0f
        lastBroke = 0f
    }

    override fun render() {
        if (mode != drawn) {
            drawn = mode
            chosenAt = t
            brokeAtChoice = lastBroke
        }
        val intro = ease(seg(0f, 560f))
        var btTok = -1f // 照片走到哪了（0～1），-1 不画
        var lanTok = -1f
        var lanLost = 0f // 局域网那张送不到，淡掉的程度
        var slots = 0 // 电脑上放了几张
        var broke: Float
        var btA = 1f
        var lanA = 1f
        var btOn = 0f
        var lanOn = 0f
        val m = mode
        if (m == null) {
            val tt = loop(600f, 7000f)
            // 前半：两张一起出发，局域网 0.8 秒到，蓝牙 2 秒到
            if (tt in 300f..3300f) {
                lanTok = seg(300f, 1100f, tt)
                btTok = seg(300f, 2300f, tt)
                slots = (if (tt >= 1100f) 1 else 0) + (if (tt >= 2300f) 1 else 0)
            }
            // 后半：网断了，局域网那张走到一半没了，蓝牙照样到
            broke = ease(seg(3500f, 3800f, tt)) * (1f - ease(seg(6500f, 6900f, tt)))
            if (tt in 3900f..6700f) {
                lanTok = lerp(0f, 0.42f, ease(seg(3900f, 4500f, tt)))
                lanLost = seg(4500f, 4900f, tt)
                btTok = seg(3900f, 5900f, tt)
                slots = if (tt >= 5900f) 1 else 0
            }
            if (slots > 0 && (tt in 3150f..3300f || tt > 6550f)) slots = -slots // 清空前淡掉
            lastBroke = broke
        } else {
            val k = ease(seg(chosenAt, chosenAt + 420f))
            broke = brokeAtChoice * (1f - k)
            val lan = m == Tutorial.Mode.LAN
            btA = if (lan) lerp(1f, 0.3f, k) else 1f
            lanA = if (lan) 1f else lerp(1f, 0.3f, k)
            btOn = if (lan) 0f else k
            lanOn = if (lan) k else 0f
            val start = maxOf(chosenAt, 600f)
            val period = if (lan) 1500f else 2600f
            val travel = if (lan) 800f else 2000f
            val since = t - start
            if (since >= 0f) {
                val tt = since % period
                val tok = if (tt < travel) seg(0f, travel, tt) else -1f
                if (lan) lanTok = tok else btTok = tok
                val done = floor(since / period).toInt() + (if (tt >= travel) 1 else 0)
                slots = min(done, 2)
            }
        }

        // 两条路（照片在标志后面走）
        lane(btY, intro * btA, btOn, 0f, false)
        lane(lanY, intro * lanA, lanOn, broke, true)
        if (btTok in 0f..1f) photo(lerp(108f, 176f, btTok), btY, 13f, intro * btA * seg(0f, 0.08f, btTok) * (1f - seg(0.94f, 1f, btTok)))
        if (lanTok in 0f..1f) {
            val a = intro * lanA * seg(0f, 0.08f, lanTok) * (1f - seg(0.94f, 1f, lanTok)) * (1f - lanLost)
            photo(lerp(108f, 176f, lanTok), lanY, 13f, a)
        }
        badge(btY, intro * btA, btOn, 0f, false)
        badge(lanY, intro * lanA, lanOn, broke, true)
        pill("蓝牙", btY - 21f, intro * btA, btOn)
        pill("局域网", lanY + 21f, intro * lanA, lanOn)

        // 手机：蒜鸟 + 相册
        c.save()
        c.translate(-14f * (1f - intro), 0f)
        phoneBody(40f, 56f, 102f, 180f, 10f, intro)
        text("相册", 50f, 74f, 6.6f, 900, Ui.alpha(palette.fg, intro))
        for (i in 0 until 4) for (j in 0 until 3) {
            photo(55f + j * 16f, 92f + i * 18f, 13f, intro * (if (i == 0 && j == 0) 1f else 0.55f))
        }
        line.color = Ui.alpha(lime, intro)
        line.strokeWidth = 1.4f
        rr(47.5f, 85.5f, 62.5f, 98.5f, 3f, line) // 正在发的那张
        c.restore()

        // 电脑：「下载 › 蒜鸟」，两个空位，送到的照片弹进去
        c.save()
        c.translate(14f * (1f - intro), 0f)
        laptop(182f, 70f, 282f, 138f, intro, 5f)
        text("下载 › 蒜鸟", 193f, 84f, 5f, 850, Ui.alpha(palette.fg, intro))
        val fade = if (slots < 0) 0.4f else 1f
        for (i in 0 until 2) {
            val l = 193f + i * 40f
            line.color = Ui.alpha(palette.line, intro)
            line.strokeWidth = 0.9f
            rr(l, 91f, l + 36f, 127f, 3.5f, line)
            if (i < abs(slots)) photo(l + 18f, 109f, 26f, intro * fade)
        }
        c.restore()
    }

    /** 一条路：没选是虚点；选中了变实线 */
    private fun lane(y: Float, a: Float, on: Float, broke: Float, wifi: Boolean) {
        if (a <= 0f) return
        val dim = if (wifi) 1f - 0.6f * broke else 1f
        for (i in 0 until 17) {
            fill.color = Ui.alpha(palette.fg, 0.28f * (1f - on) * a * dim)
            c.drawCircle(110f + i * 4f, y, 1.1f, fill)
        }
        if (on > 0f) {
            line.color = Ui.alpha(palette.fg, on * a)
            line.strokeWidth = 1.6f
            c.drawLine(110f, y, 174f, y, line)
        }
    }

    /** 路中间的标志：黑圆里蓝牙或 Wi-Fi；网断了变灰、划一道；选中了外面一圈绿 */
    private fun badge(y: Float, a: Float, on: Float, broke: Float, wifi: Boolean) {
        val s = pop(seg(150f, 650f)) * (1f + 0.1f * sin(PI.toFloat() * seg(chosenAt, chosenAt + 380f)) * on)
        if (s <= 0f || a <= 0f) return
        c.save()
        c.translate(141f, y)
        c.scale(s, s)
        if (on > 0f) {
            line.color = Ui.alpha(lime, on * a)
            line.strokeWidth = 1.6f
            c.drawCircle(0f, 0f, lerp(11f, 14f, on), line)
        }
        fill.color = Ui.alpha(Ui.blend(palette.fg, palette.mut, broke), a)
        c.drawCircle(0f, 0f, 11f, fill)
        c.scale(0.72f, 0.72f)
        line.color = Ui.alpha(palette.tile, a)
        line.strokeWidth = 1.9f
        if (!wifi) {
            path.reset()
            path.moveTo(-4.2f, -4.2f)
            path.lineTo(4.2f, 3.8f)
            path.lineTo(0f, 7.6f)
            path.lineTo(0f, -7.6f)
            path.lineTo(4.2f, -3.8f)
            path.lineTo(-4.2f, 4.2f)
            c.drawPath(path, line)
        } else {
            for (r in floatArrayOf(3.6f, 7f, 10.4f)) {
                box.set(-r, 5f - r, r, 5f + r)
                c.drawArc(box, 228f, 84f, false, line)
            }
            fill.color = Ui.alpha(palette.tile, a)
            c.drawCircle(0f, 5f, 1.4f, fill)
            if (broke > 0f) { // 划掉：一道斜线从左上画到右下
                line.strokeWidth = 2.2f
                c.drawLine(-9f, -9f, lerp(-9f, 9f, broke), lerp(-9f, 9f, broke), line)
            }
        }
        c.restore()
    }

    /** 路上（下）挂的名字：选中了绿底 */
    private fun pill(s: String, y: Float, a: Float, on: Float) {
        if (a <= 0f) return
        val w = textWidth(s, 5f, 850) + 9f
        fill.color = Ui.alpha(Ui.blend(palette.tile, limeBg, on), a)
        rr(141f - w / 2f, y - 5.5f, 141f + w / 2f, y + 5.5f, 5.5f, fill)
        textMid(s, 141f, y, 5f, 850, Ui.alpha(Ui.blend(palette.sub, limeInk, on), a))
    }

    /** 一张照片：浅蓝天、一座山、一个太阳 */
    private fun photo(cx: Float, cy: Float, w: Float, a: Float) {
        if (a <= 0f) return
        val h = w * 0.8f
        val l = cx - w / 2f
        val top = cy - h / 2f
        fill.color = Ui.alpha(sky, a)
        rr(l, top, l + w, top + h, w * 0.14f, fill)
        fill.color = Ui.alpha(0xFFFFC94A.toInt(), a)
        c.drawCircle(l + w * 0.72f, top + h * 0.3f, w * 0.09f, fill)
        fill.color = Ui.alpha(hill, a)
        path.reset()
        path.moveTo(l + w * 0.06f, top + h * 0.86f)
        path.lineTo(l + w * 0.36f, top + h * 0.42f)
        path.lineTo(l + w * 0.56f, top + h * 0.66f)
        path.lineTo(l + w * 0.7f, top + h * 0.52f)
        path.lineTo(l + w * 0.94f, top + h * 0.86f)
        path.close()
        c.drawPath(path, fill)
        line.color = Ui.alpha(palette.fg, a)
        line.strokeWidth = maxOf(0.7f, w * 0.06f)
        rr(l, top, l + w, top + h, w * 0.14f, line)
    }
}

/** 第 3 步：「选择电脑」列表里点自己的电脑，打勾，下面显示正在连接 → 已连接 */
@SuppressLint("ViewConstructor")
internal class PickScene(owner: Tutorial, ctx: Context) : TutorialScene(owner, ctx, 3760f) {
    var name: String? = null
        set(v) {
            if (field != v) {
                field = v
                shortName = null
            }
        }
    private var shortName: String? = null

    override fun render() {
        val intro = ease(seg(0f, 560f))
        val tt = loop(560f, 5400f)
        val back = 1f - seg(4400f, 4800f, tt)
        c.save()
        c.translate(0f, 12f * (1f - intro))
        fill.color = Ui.alpha(palette.tile, intro)
        rr(46f, 10f, 254f, 230f, 18f, fill)
        line.color = Ui.alpha(palette.line, intro)
        line.strokeWidth = 1f
        rr(46f, 10f, 254f, 230f, 18f, line)
        text("手机蓝牙选择", 62f, 37f, 12f, 900, Ui.alpha(palette.fg, intro))
        text("配对过的电脑", 62f, 53f, 6.4f, 650, Ui.alpha(palette.sub, intro))
        val mine = shortName ?: fit(name ?: "我的笔记本", 8.5f, 750, 130f).also { shortName = it }
        val chosen = seg(1150f, 1250f, tt) * back
        for (i in 0 until 3) {
            val y = 92f + 34f * i
            val a = ease(seg(160f + 90f * i, 460f + 90f * i))
            if (a <= 0f) continue
            c.save()
            c.translate(0f, 6f * (1f - a))
            if (i == 1 && chosen > 0f) {
                fill.color = Ui.alpha(palette.fg, 0.07f * chosen)
                rr(54f, y - 15f, 246f, y + 15f, 9f, fill)
            }
            miniLaptop(70f, y, a, 1.4f)
            text(if (i == 1) mine else Tutorial.OTHERS[i / 2], 88f, y + 3f, 8.5f, 750, Ui.alpha(palette.fg, a))
            if (i == 1 && chosen > 0f) {
                chevron(238f, y, a * (1f - chosen))
                check(236f, y, 12f, seg(1350f, 1650f, tt), Ui.alpha(palette.fg, a * back), 1.8f)
            } else {
                chevron(238f, y, a)
            }
            c.restore()
        }
        status(tt, back)
        c.restore()
        val fa = seg(450f, 650f, tt) * (1f - seg(1500f, 1800f, tt))
        if (fa > 0f) {
            val k = ease(seg(520f, 1100f, tt))
            finger(lerp(200f, 150f, k), lerp(250f, 126f, k) + 10f * ease(seg(1400f, 1800f, tt)), hold(tt, 1200f, 1300f), fa)
        }
        ripple(150f, 126f, seg(1200f, 1600f, tt), 10f, 30f)
    }

    /** 底下的小胶囊：「正在连接…」转圈 → 「已连接」打勾 */
    private fun status(tt: Float, back: Float) {
        val a = seg(1700f, 1900f, tt) * back
        if (a <= 0f) return
        val k = ease(seg(2700f, 2900f, tt))
        val w = lerp(textWidth("正在连接…", 7f, 850), textWidth("已连接", 7f, 850), k) + 30f
        fill.color = Ui.blend(Ui.alpha(palette.fg, 0.07f * a), Ui.alpha(palette.fg, a), k)
        rr(150f - w / 2f, 197f, 150f + w / 2f, 215f, 9f, fill)
        val ix = 150f - w / 2f + 12f
        if (k < 1f) {
            line.color = Ui.alpha(palette.sub, a * (1f - k))
            line.strokeWidth = 1.4f
            box.set(ix - 3.5f, 202.5f, ix + 3.5f, 209.5f)
            c.drawArc(box, (tt * 0.5f) % 360f, 260f, false, line)
            textMid("正在连接…", ix + 7f, 206f, 7f, 850, Ui.alpha(palette.sub, a * (1f - k)), Paint.Align.LEFT)
        }
        if (k > 0f) {
            check(ix, 206f, 9f, seg(2750f, 3050f, tt), Ui.alpha(palette.tile, a * k), 1.5f)
            textMid("已连接", ix + 7f, 206f, 7f, 850, Ui.alpha(palette.tile, a * k), Paint.Align.LEFT)
        }
    }
}

/** 触控板：屏幕上的鼠标跟着手指走，六个手势轮流演示，下面的格子同步高亮 */
@SuppressLint("ViewConstructor")
internal class PadScene(owner: Tutorial, ctx: Context, private val onGesture: (Int) -> Unit) : TutorialScene(owner, ctx, 4000f) {
    private var lastGesture = -2
    private val fx = FloatArray(3)
    private val fy = FloatArray(3)
    private var fingers = 0

    override fun restart() {
        lastGesture = -2
    }

    private fun put(i: Int, x: Float, y: Float) {
        fx[i] = x
        fy[i] = y
        fingers = max(fingers, i + 1)
    }

    override fun render() {
        val intro = ease(seg(0f, 420f))
        val g = if (t < 420f) -1 else ((t - 420f) / Tutorial.G).toInt() % 6
        val tt = if (t < 420f) 0f else (t - 420f) % Tutorial.G
        if (g != lastGesture) {
            lastGesture = g
            post { onGesture(g) }
        }
        var curX = 150f
        var curY = 40f
        var curA = 1f
        var scroll = 54f
        var fileA = 0f
        var menu = 0f
        var menuA = 0f
        var ring = 0f
        var padRing = 0f
        var tip: String? = null
        var tipA = 0f
        var fingerA = 0f
        var fingerP = 0f
        fingers = 0
        when (g) {
            -1 -> {
                curX = 104f
                curY = 66f
                curA = intro
                scroll = 0f
            }
            GestureIcon.MOVE -> {
                val k = smooth(seg(400f, 1700f, tt))
                val x = lerp(112f, 188f, k)
                val y = lerp(200f, 158f, k) - 14f * sin(PI.toFloat() * k)
                put(0, x, y)
                fingerA = seg(150f, 350f, tt) * (1f - seg(1850f, 2100f, tt))
                fingerP = 0.5f
                curX = 104f + (x - 112f) * 0.605f
                curY = 66f + (y - 200f) * 0.62f
                scroll = 0f
                tip = "移动"
                tipA = seg(500f, 700f, tt) * (1f - seg(1900f, 2100f, tt))
            }
            GestureIcon.TAP -> {
                put(0, 150f, 182f)
                fingerA = seg(200f, 400f, tt) * (1f - seg(1100f, 1350f, tt))
                fingerP = hold(tt, 650f, 760f)
                padRing = seg(650f, 1000f, tt)
                ring = seg(650f, 1050f, tt)
                scroll = 0f
                tip = "左键"
                tipA = seg(700f, 850f, tt) * (1f - seg(1900f, 2100f, tt))
            }
            GestureIcon.SCROLL -> {
                val k = smooth(seg(450f, 1250f, tt))
                val y = lerp(212f, 152f, k)
                put(0, 136f, y)
                put(1, 164f, y)
                fingerA = seg(200f, 400f, tt) * (1f - seg(1250f, 1500f, tt))
                fingerP = 0.5f
                scroll = 34f * k + 20f * ease(seg(1250f, 2000f, tt)) // 松手后还顺着滑一段
                tip = "滚动"
                tipA = seg(500f, 700f, tt) * (1f - seg(1900f, 2100f, tt))
            }
            GestureIcon.RIGHT -> {
                put(0, 138f, 182f)
                put(1, 162f, 182f)
                fingerA = seg(200f, 400f, tt) * (1f - seg(1000f, 1250f, tt))
                fingerP = hold(tt, 600f, 700f)
                padRing = seg(600f, 950f, tt)
                menu = pop(seg(700f, 1000f, tt))
                menuA = seg(700f, 850f, tt) * (1f - seg(2100f, 2350f, tt))
                tip = "右键"
                tipA = seg(750f, 900f, tt) * (1f - seg(1900f, 2100f, tt))
            }
            GestureIcon.MIDDLE -> {
                put(0, 126f, 184f)
                put(1, 150f, 180f)
                put(2, 174f, 184f)
                fingerA = seg(200f, 400f, tt) * (1f - seg(1000f, 1250f, tt))
                fingerP = hold(tt, 600f, 700f)
                padRing = seg(600f, 950f, tt)
                ring = seg(600f, 1000f, tt)
                tip = "中键"
                tipA = seg(650f, 800f, tt) * (1f - seg(1900f, 2100f, tt))
            }
            GestureIcon.DRAG -> {
                val k = smooth(seg(700f, 1700f, tt))
                val x = lerp(128f, 188f, k)
                val y = lerp(200f, 176f, k)
                put(0, x, y)
                fingerA = seg(100f, 250f, tt) * (1f - seg(1950f, 2200f, tt))
                // 点一下，再按住拖
                fingerP = max(hold(tt, 310f, 360f), seg(470f, 520f, tt) * (1f - seg(1800f, 1880f, tt)))
                padRing = seg(310f, 650f, tt)
                val reset = seg(2350f, 2550f, tt)
                if (tt < 2550f) {
                    curX = 150f + (x - 128f) * 0.6f
                    curY = 40f + (y - 200f) * 0.6f
                    curA = 1f - reset
                } else {
                    curX = 104f
                    curY = 66f
                    curA = seg(2550f, 2700f, tt)
                }
                fileA = seg(0f, 250f, tt) * (1f - reset)
                scroll = 54f * (1f - ease(seg(2350f, 2650f, tt)))
                tip = "拖动"
                tipA = seg(750f, 900f, tt) * (1f - seg(1900f, 2100f, tt))
            }
        }

        // 显示器
        c.save()
        c.translate(0f, -8f * (1f - intro))
        fill.color = Ui.alpha(palette.tile, intro)
        rr(74f, 6f, 226f, 94f, 7f, fill)
        line.color = Ui.alpha(palette.fg, intro)
        line.strokeWidth = 2f
        rr(74f, 6f, 226f, 94f, 7f, line)
        fill.color = Ui.alpha(palette.bg, intro)
        rr(79f, 11f, 221f, 89f, 3f, fill)
        fill.color = Ui.alpha(palette.fg, intro)
        rr(144f, 94f, 156f, 102f, 1f, fill)
        rr(126f, 101f, 174f, 105f, 2f, fill)
        c.save()
        c.clipRect(79f, 11f, 221f, 89f)
        fill.color = Ui.alpha(palette.tile, intro)
        rr(96f, 17f - scroll, 204f, 160f - scroll, 2.5f, fill)
        for (i in Tutorial.DOC.indices) {
            val y = 25f + 8f * i - scroll
            if (y < 6f || y > 92f) continue
            fill.color = Ui.alpha(palette.fg, (if (i == 0) 0.32f else 0.13f) * intro)
            rr(104f, y, 104f + Tutorial.DOC[i] * 0.9f, y + if (i == 0) 4.4f else 3.2f, 1.6f, fill)
        }
        if (fileA > 0f) file(curX, curY, fileA)
        if (menuA > 0f) {
            val s = lerp(0.6f, 1f, menu)
            c.save()
            c.scale(s, s, 152f, 42f)
            fill.color = Ui.alpha(palette.tile, menuA)
            rr(152f, 42f, 204f, 82f, 4f, fill)
            line.color = Ui.alpha(palette.line, menuA)
            line.strokeWidth = 0.8f
            rr(152f, 42f, 204f, 82f, 4f, line)
            fill.color = Ui.alpha(palette.fg, 0.24f * menuA)
            for (i in Tutorial.MENU.indices) rr(159f, 49.5f + 8.5f * i, 159f + Tutorial.MENU[i], 52.3f + 8.5f * i, 1.4f, fill)
            c.restore()
        }
        ripple(curX, curY, ring, 2f, 12f)
        if (tip != null) {
            if (g == GestureIcon.MOVE) bubble(tip, curX + 15f, curY + 9f, tipA, Paint.Align.LEFT)
            else bubble(tip, curX - 7f, curY + 8f, tipA, Paint.Align.RIGHT)
        }
        cursor(curX, curY, curA * intro, 0.78f)
        c.restore()
        c.restore()

        // 触控板：手指附近的点亮起来
        c.save()
        c.translate(0f, 10f * (1f - intro))
        fill.color = Ui.alpha(palette.tile, intro)
        rr(58f, 118f, 242f, 234f, 14f, fill)
        line.color = Ui.alpha(palette.line, intro)
        line.strokeWidth = 1.2f
        rr(58f, 118f, 242f, 234f, 14f, line)
        val dim = Ui.alpha(palette.mut, 0.5f * intro)
        val lit = Ui.alpha(palette.fg, 0.8f * intro)
        for (gx in 0 until 17) for (gy in 0 until 9) {
            val x = 70f + 10f * gx
            val y = 128f + 10f * gy
            var glow = 0f
            for (i in 0 until fingers) {
                val d = hypot(x - fx[i], y - fy[i])
                if (d < 26f) glow = max(glow, (1f - d / 26f) * (1f - d / 26f))
            }
            glow *= fingerA
            fill.color = Ui.blend(dim, lit, glow)
            c.drawCircle(x, y, 0.9f + 1.1f * glow, fill)
        }
        textMid("触控板", 150f, 223f, 6f, 750, Ui.alpha(palette.mut, intro))
        for (i in 0 until fingers) {
            ripple(fx[i], fy[i], padRing, 8f, 20f)
            finger(fx[i], fy[i], fingerP, fingerA)
        }
        c.restore()
    }

    /** 被拖着走的文件，鼠标尖在它中间偏上 */
    private fun file(x: Float, y: Float, a: Float) {
        val l = x - 7f
        val top = y - 5f
        val r = x + 6f
        val b = y + 11f
        path.reset()
        path.moveTo(l, top)
        path.lineTo(r - 4f, top)
        path.lineTo(r, top + 4f)
        path.lineTo(r, b)
        path.lineTo(l, b)
        path.close()
        fill.color = Ui.alpha(palette.tile, a)
        c.drawPath(path, fill)
        line.color = Ui.alpha(palette.fg, a)
        line.strokeWidth = 1f
        c.drawPath(path, line)
        fill.color = Ui.alpha(palette.fg, 0.35f * a)
        rr(l + 2.5f, top + 7f, r - 2.5f, top + 8.2f, 0.6f, fill)
        rr(l + 2.5f, top + 10f, r - 4f, top + 11.2f, 0.6f, fill)
    }
}

/** 按键：点「复制」→ 电脑按 Ctrl+C；按住「删除」一直删；点「撤销」撤回来，长按「撤销」是另一个快捷键 */
@SuppressLint("ViewConstructor")
internal class KeysScene(owner: Tutorial, ctx: Context) : TutorialScene(owner, ctx, 1700f) {
    private val sentence = "明天上午十点开会"
    private val deletes = floatArrayOf(2380f, 2780f, 2930f, 3080f, 3230f, 3380f)
    private val copy = arrayOf("Ctrl", "C")
    private val backspace = arrayOf("Backspace")
    private val undo = arrayOf("Ctrl", "Z")
    private val redo = arrayOf("Ctrl", "Y")

    override fun render() {
        val tt = loop(400f, 8800f)
        // 电脑上的输入框
        val fa = ease(seg(0f, 320f))
        c.save()
        c.translate(0f, -6f * (1f - fa))
        fill.color = Ui.alpha(palette.tile, fa)
        rr(36f, 8f, 264f, 44f, 10f, fill)
        line.color = Ui.alpha(palette.line, fa)
        line.strokeWidth = 1.2f
        rr(36f, 8f, 264f, 44f, 10f, line)
        legend(58f, 8f, fa)
        var n = sentence.length
        if (tt >= 2380f && tt < 4220f) n -= deletes.count { tt >= it }
        if (tt >= 5400f) n = 2
        var ta = fa
        if (tt >= 8300f) {
            if (tt < 8500f) {
                ta *= 1f - seg(8300f, 8500f, tt)
            } else {
                n = sentence.length
                ta *= seg(8500f, 8700f, tt)
            }
        }
        val shown = sentence.substring(0, n)
        textMid(shown, 49f, 26f, 10f, 750, Ui.alpha(palette.fg, ta), Paint.Align.LEFT)
        if (tt in 2310f..3550f || t % 1060f < 600f) {
            val x = 49f + textWidth(shown, 10f, 750) + 1.5f
            fill.color = Ui.alpha(palette.fg, fa)
            c.drawRect(x, 19.5f, x + 1.2f, 32.5f, fill)
        }
        c.restore()

        // 电脑收到的快捷键
        when {
            tt >= 920f && tt < 1900f -> chip(copy, null, seg(920f, 1060f, tt) * (1f - seg(1700f, 1900f, tt)), pop(seg(920f, 1220f, tt)), 0f)
            tt >= 2380f && tt < 3800f -> {
                var pulse = 0f
                for (d in deletes) if (tt >= d) pulse = 1f - seg(d, d + 160f, tt)
                chip(backspace, null, seg(2380f, 2520f, tt) * (1f - seg(3600f, 3800f, tt)), pop(seg(2380f, 2680f, tt)), pulse)
            }
            tt >= 4220f && tt < 5000f -> chip(undo, null, seg(4220f, 4360f, tt) * (1f - seg(4800f, 5000f, tt)), pop(seg(4220f, 4520f, tt)), 0f)
            tt >= 5400f && tt < 6600f -> chip(redo, "长按 ·", seg(5400f, 5540f, tt) * (1f - seg(6400f, 6600f, tt)), pop(seg(5400f, 5700f, tt)), 0f)
        }

        // 手机上的四个键
        key(44f, 86f, 144f, 146f, "复制", "Ctrl+C", null, hold(tt, 900f, 980f), ease(seg(80f, 380f)))
        key(156f, 86f, 256f, 146f, "粘贴", "Ctrl+V", null, 0f, ease(seg(140f, 440f)))
        key(44f, 158f, 144f, 218f, "删除", "Backspace", null, hold(tt, 2350f, 3550f), ease(seg(200f, 500f)))
        key(156f, 158f, 256f, 218f, "撤销", "Ctrl+Z", "长按", max(hold(tt, 4200f, 4300f), hold(tt, 4920f, 5700f)), ease(seg(260f, 560f)))
        bubble("按住不放，一直删", 94f, 230f, seg(2650f, 2850f, tt) * (1f - seg(3600f, 3800f, tt)), size = 7.5f)

        // 手指：复制 → 删除 → 撤销 → 离开
        val px: Float
        val py: Float
        when {
            tt < 1900f -> {
                val k = ease(seg(300f, 850f, tt))
                px = lerp(190f, 94f, k)
                py = lerp(262f, 118f, k)
            }
            tt < 3650f -> {
                px = 94f
                py = lerp(118f, 190f, ease(seg(1900f, 2300f, tt)))
            }
            tt < 5800f -> {
                px = lerp(94f, 206f, ease(seg(3650f, 4150f, tt)))
                py = 190f
            }
            else -> {
                val k = ease(seg(5800f, 6300f, tt))
                px = lerp(206f, 232f, k)
                py = lerp(190f, 262f, k)
            }
        }
        // 长按：手指外面一圈慢慢走满
        val ringA = seg(4920f, 5000f, tt) * (1f - seg(5400f, 5650f, tt))
        if (ringA > 0f) {
            line.color = Ui.alpha(palette.fg, 0.85f * ringA)
            line.strokeWidth = 2.2f
            box.set(px - 17f, py - 17f, px + 17f, py + 17f)
            c.drawArc(box, -90f, 360f * seg(4920f, 5400f, tt), false, line)
        }
        ripple(206f, 190f, seg(5400f, 5800f, tt), 16f, 30f)
        val fp = maxOf(hold(tt, 900f, 980f), hold(tt, 2350f, 3550f), max(hold(tt, 4200f, 4300f), hold(tt, 4920f, 5700f)))
        finger(px, py, fp, seg(250f, 500f, tt) * (1f - seg(5850f, 6250f, tt)))
    }

    private fun key(l: Float, top: Float, r: Float, b: Float, label: String, sub: String, corner: String?, p: Float, a: Float) {
        if (a <= 0f) return
        val s = (1f - 0.07f * p) * lerp(0.94f, 1f, a)
        val cx = (l + r) / 2f
        val cy = (top + b) / 2f
        c.save()
        c.scale(s, s, cx, cy)
        c.translate(0f, 6f * (1f - a))
        fill.color = Ui.alpha(Ui.blend(palette.tile, palette.fg, p), a)
        rr(l, top, r, b, 14f, fill)
        if (p < 1f) {
            line.color = Ui.alpha(palette.line, a * (1f - p))
            line.strokeWidth = 1f
            rr(l, top, r, b, 14f, line)
        }
        val subInk = Ui.alpha(Ui.blend(palette.sub, palette.tile, p * 0.75f), a)
        textMid(label, cx, cy - 4f, 12f, 850, Ui.alpha(Ui.blend(palette.fg, palette.tile, p), a))
        textMid(sub, cx, cy + 12f, 6f, 750, subInk)
        if (corner != null) {
            val w = textWidth(corner, 5f, 850) + 7f
            fill.color = Ui.alpha(Ui.blend(palette.fg, palette.tile, p), 0.08f * a)
            rr(r - 7f - w, top + 6f, r - 7f, top + 15f, 4.5f, fill)
            textMid(corner, r - 7f - w / 2f, top + 10.5f, 5f, 850, subInk)
        }
        c.restore()
    }

    /** 一排键帽：Ctrl + C */
    private fun chip(keys: Array<String>, prefix: String?, a: Float, k: Float, pulse: Float) {
        if (a <= 0f) return
        val size = 7f
        val gap = 4f
        val plus = textWidth("+", size, 850)
        var w = 0f
        if (prefix != null) w += textWidth(prefix, size, 850) + gap
        keys.forEachIndexed { i, key ->
            if (i > 0) w += plus + 2f * gap
            w += textWidth(key, size, 850) + 10f
        }
        var x = 150f - w / 2f
        val y = 64f
        val s = lerp(0.85f, 1f, k) * (1f + 0.06f * pulse)
        val grey = Ui.alpha(palette.sub, a)
        c.save()
        c.scale(s, s, 150f, y)
        if (prefix != null) {
            textMid(prefix, x, y, size, 850, grey, Paint.Align.LEFT)
            x += textWidth(prefix, size, 850) + gap
        }
        keys.forEachIndexed { i, key ->
            if (i > 0) {
                textMid("+", x + gap + plus / 2f, y, size, 850, grey)
                x += plus + 2f * gap
            }
            val kw = textWidth(key, size, 850) + 10f
            fill.color = Ui.alpha(palette.line, a)
            rr(x, y - 5.7f, x + kw, y + 8.3f, 3.5f, fill)
            fill.color = Ui.alpha(palette.tile, a)
            rr(x, y - 7f, x + kw, y + 7f, 3.5f, fill)
            line.color = Ui.alpha(palette.line, a)
            line.strokeWidth = 0.8f
            rr(x, y - 7f, x + kw, y + 7f, 3.5f, line)
            textMid(key, x + kw / 2f, y, size, 850, Ui.alpha(palette.fg, a))
            x += kw
        }
        c.restore()
    }
}

/** 语音：按住说话，字打到电脑上；往上滑锁定后松手接着说，点一下结束 */
@SuppressLint("ViewConstructor")
internal class VoiceScene(owner: Tutorial, ctx: Context) : TutorialScene(owner, ctx, 6200f) {
    private val first = "明天上午十点开会"
    private val second = "记得带上电脑"
    private val changes = floatArrayOf(950f, 3100f, 3900f, 4700f, 7500f)

    override fun render() {
        val tt = loop(400f, 10400f)
        val fa = ease(seg(0f, 320f))
        // 电脑上的输入框：说一句打一句
        c.save()
        c.translate(0f, -6f * (1f - fa))
        fill.color = Ui.alpha(palette.tile, fa)
        rr(30f, 6f, 270f, 74f, 10f, fill)
        line.color = Ui.alpha(palette.line, fa)
        line.strokeWidth = 1.2f
        rr(30f, 6f, 270f, 74f, 10f, line)
        legend(52f, 6f, fa)
        var s1 = first.substring(0, (first.length * seg(1300f, 2900f, tt)).toInt())
        if (tt >= 3100f) s1 += "。"
        var s2 = second.substring(0, (second.length * seg(5000f, 6700f, tt)).toInt())
        if (tt >= 7550f) s2 += "。"
        if (tt >= 10000f) {
            s1 = ""
            s2 = ""
        }
        val ink = Ui.alpha(palette.fg, fa * (1f - seg(9700f, 10000f, tt)))
        textMid(s1, 44f, 28f, 10f, 750, ink, Paint.Align.LEFT)
        textMid(s2, 44f, 52f, 10f, 750, ink, Paint.Align.LEFT)
        val rec1 = tt >= 950f && tt < 3100f
        val rec2 = tt >= 3900f && tt < 7500f
        if (rec1 || rec2 || t % 1060f < 600f) {
            val onSecond = s2.isNotEmpty()
            val x = 44f + textWidth(if (onSecond) s2 else s1, 10f, 750) + 1.5f
            val cy = if (onSecond) 52f else 28f
            fill.color = Ui.alpha(palette.fg, fa)
            c.drawRect(x, cy - 6.5f, x + 1.2f, cy + 6.5f, fill)
        }
        c.restore()

        // 手机上的语音键
        val ba = ease(seg(120f, 440f))
        val latched = tt >= 4700f && tt < 7500f
        val lk = seg(4650f, 4800f, tt) * (1f - seg(7500f, 7700f, tt))
        c.save()
        c.translate(0f, 8f * (1f - ba))
        fill.color = Ui.alpha(Ui.blend(palette.tile, palette.red, 0.06f * lk), ba)
        rr(30f, 104f, 270f, 230f, 18f, fill)
        line.color = Ui.alpha(Ui.blend(palette.line, palette.red, lk), ba)
        line.strokeWidth = 1.2f + 0.5f * lk
        rr(30f, 104f, 270f, 230f, 18f, line)
        text("语音输入", 46f, 124f, 8f, 850, Ui.alpha(palette.sub, ba))
        if (rec1 || rec2) {
            val since = tt - if (rec1) 950f else 3900f
            fill.color = Ui.alpha(palette.red, ba * (0.6f + 0.2f * (1f + wave(900f))))
            c.drawCircle(229f, 121.3f, 2.6f, fill)
            text("0:0${(since / 1000f).toInt()}", 235f, 124f, 7f, 850, Ui.alpha(palette.red, ba))
        }
        // 锁：第二次按住时出现，滑上去锁住变红
        val lockA = seg(3900f, 4100f, tt) * (1f - seg(7500f, 7800f, tt))
        if (lockA > 0f) {
            val tone = Ui.blend(palette.fg, palette.red, lk)
            fill.color = Ui.alpha(tone, 0.08f * lockA * ba)
            c.drawCircle(150f, 121f, 10.5f, fill)
            lock(150f, 121f, Ui.alpha(tone, lockA * ba))
            val up = seg(4000f, 4200f, tt) * (1f - seg(4550f, 4700f, tt))
            if (up > 0f) {
                line.color = Ui.alpha(palette.sub, up * ba)
                line.strokeWidth = 1.3f
                val ay = 141f - 4f * ((tt % 700f) / 700f)
                path.reset()
                path.moveTo(146f, ay + 3f)
                path.lineTo(150f, ay - 1f)
                path.lineTo(154f, ay + 3f)
                c.drawPath(path, line)
            }
        }
        meter(tt, ba)
        val hint = when {
            latched -> "已锁定 · 说完点一下结束"
            rec1 || rec2 -> "正在听…松手发送"
            else -> "按住说话 · 上滑锁定"
        }
        var near = 1f
        for (x in changes) near = min(near, seg(0f, 140f, abs(tt - x)))
        textMid(hint, 150f, 215f, 7f, 750, Ui.alpha(if (latched) palette.red else palette.sub, ba * near))
        c.restore()

        // 手指：按住说 → 按住往上滑到锁上、松手 → 点一下结束
        val f1 = seg(650f, 900f, tt) * (1f - seg(3200f, 3450f, tt))
        if (f1 > 0f) {
            val k = ease(seg(600f, 920f, tt))
            finger(lerp(232f, 150f, k), lerp(262f, 172f, k), hold(tt, 950f, 3100f), f1)
        }
        val f2 = seg(3600f, 3850f, tt) * (1f - seg(4850f, 5150f, tt))
        if (f2 > 0f) finger(150f, lerp(172f, 121f, ease(seg(4200f, 4700f, tt))), hold(tt, 3900f, 4800f), f2)
        val f3 = seg(7100f, 7300f, tt) * (1f - seg(7800f, 8100f, tt))
        if (f3 > 0f) finger(150f, 172f, hold(tt, 7500f, 7580f), f3)
        ripple(150f, 172f, seg(7500f, 7900f, tt), 10f, 28f)
    }

    /** 音量条：每 70ms 一格，从右往左走；说话时高、没说话时矮、没在录时是一排小点 */
    private fun meter(tt: Float, a: Float) {
        c.save()
        c.clipRect(46f, 140f, 254f, 194f)
        val step = 70f
        val slot = floor(tt / step)
        val shift = (tt - slot * step) / step * 7.6f
        val on = Ui.alpha(palette.fg, a)
        val off = Ui.alpha(palette.mut, 0.55f * a)
        for (i in 0 until 27) {
            val n = slot - 26 + i
            val lvl = level(n * step, n)
            val x = 52f + 7.6f * i - shift
            val h = 2.6f + 30f * lvl
            fill.color = if (lvl > 0f) on else off
            rr(x - 1.6f, 166f - h / 2f, x + 1.6f, 166f + h / 2f, 1.6f, fill)
        }
        c.restore()
    }

    private fun level(at: Float, n: Float): Float {
        val rec = at >= 950f && at < 3100f || at >= 3900f && at < 7500f
        if (!rec) return 0f
        val talk = at >= 1250f && at < 2950f || at >= 4950f && at < 6750f
        val x = sin(n * 12.9898f) * 43758.547f
        val r = x - floor(x)
        return if (talk) 0.3f + 0.7f * r else 0.06f + 0.08f * r
    }

    private fun lock(x: Float, y: Float, color: Int) {
        fill.color = color
        rr(x - 3.8f, y - 1f, x + 3.8f, y + 4.6f, 1.2f, fill)
        line.color = color
        line.strokeWidth = 1.2f
        box.set(x - 2.4f, y - 6f, x + 2.4f, y - 1.2f)
        c.drawArc(box, 180f, 180f, false, line)
        c.drawLine(x - 2.4f, y - 3.6f, x - 2.4f, y - 1f, line)
        c.drawLine(x + 2.4f, y - 3.6f, x + 2.4f, y - 1f, line)
    }
}

/** 右上角的「⋯」：点开是一张面板，调布局、暂停按键、换电脑、再看教程都在里面 */
@SuppressLint("ViewConstructor")
/**
 * 换电脑：点顶上的电脑名 → 「切换电脑」面板里点另一台 → 黑卡片「正在切换到…」→「已连上」
 * （打板：xiaomi13\教程打板\多电脑切换\2-方案A-新页动画分镜.png）
 */
internal class SwitchScene(owner: Tutorial, ctx: Context) : TutorialScene(owner, ctx, 5000f) {
    private val screenClip = Path()

    override fun render() {
        val intro = ease(seg(0f, 500f))
        val tt = loop(500f, 6600f)
        c.save()
        c.translate(0f, 12f * (1f - intro))
        phoneBody(70f, 4f, 230f, 236f, 18f, intro, 5f)
        screenClip.reset()
        screenClip.addRoundRect(75f, 9f, 225f, 231f, 13f, 13f, Path.Direction.CW)
        c.save()
        c.clipPath(screenClip)
        // 切过去以后名字换成第二台；一轮快完时再淡回第一台，接上下一轮
        val switched = seg(2650f, 2700f, tt) * (1f - seg(6200f, 6500f, tt))
        val back = seg(6200f, 6500f, tt)
        val name = if (switched > 0f || (tt > 2700f && back < 0.5f)) Tutorial.SWITCH_TO else Tutorial.SWITCH_FROM
        val nameA = intro * if (tt > 6200f) (if (back < 0.5f) 1f - 2f * back else 2f * back - 1f) else 1f
        val connected = seg(3900f, 4000f, tt) * (1f - back)
        val status = when {
            tt in 2700f..3900f -> "正在连接…"
            connected > 0f -> "已连接 · 蓝牙"
            else -> "已连接 · 局域网"
        }
        val pillTap = hold(tt, 1100f, 1270f)
        val pill = topBar(75f, 225f, 25f, name, status, intro, nameA, pillTap)
        fill.color = Ui.alpha(palette.tile, intro)
        rr(82f, 40f, 218f, 142f, 10f, fill)
        fill.color = Ui.alpha(palette.mut, 0.4f * intro)
        for (gx in 0 until 12) for (gy in 0 until 9) c.drawCircle(91f + 11f * gx, 48f + 11f * gy, 0.8f, fill)
        fill.color = Ui.alpha(palette.tile, intro)
        rr(82f, 150f, 218f, 222f, 10f, fill)
        mic(150f, 180f, Ui.alpha(palette.fg, intro), 1.2f)
        textMid("按住说话", 150f, 206f, 6f, 750, Ui.alpha(palette.sub, intro))
        // 面板滑上来，点第二台，滑下去
        val up = ease(seg(1250f, 1650f, tt)) * (1f - ease(seg(2600f, 2900f, tt)))
        val rowTap = hold(tt, 2350f, 2500f)
        if (up > 0f) sheet(up, seg(2450f, 2550f, tt), rowTap)
        // 黑卡片：正在切换 → 已连上
        val card = seg(2700f, 2900f, tt) * (1f - seg(5300f, 5600f, tt))
        if (card > 0f) switchCard(card, connected, tt)
        c.restore()
        // 手指：先去点电脑名，再去点面板里第二台
        val f1 = seg(350f, 550f, tt) * (1f - seg(1350f, 1550f, tt))
        if (f1 > 0f) {
            val k = ease(seg(400f, 1050f, tt))
            finger(lerp(170f, pill, k), lerp(205f, 26f, k), pillTap, f1, 0.85f)
        }
        ripple(pill, 25f, seg(1100f, 1500f, tt), 6f, 18f)
        val f2 = seg(1650f, 1800f, tt) * (1f - seg(2550f, 2750f, tt))
        if (f2 > 0f) {
            val k = ease(seg(1700f, 2250f, tt))
            finger(lerp(200f, 170f, k), lerp(215f, 194f, k), rowTap, f2, 0.85f)
        }
        c.restore()
    }

    /** 「切换电脑」面板：两台电脑，第一台正在用；picked = 点了第二台以后「正在用」挪过去 */
    private fun sheet(up: Float, picked: Float, press: Float) {
        fill.color = Ui.alpha(0xFF000000.toInt(), 0.3f * up)
        c.drawRect(75f, 9f, 225f, 231f, fill)
        val y = lerp(236f, 128f, up)
        fill.color = palette.tile
        rr(75f, y, 225f, y + 120f, 12f, fill)
        fill.color = Ui.alpha(palette.fg, 0.15f)
        rr(140f, y + 5f, 160f, y + 7.5f, 1.25f, fill)
        text("切换电脑", 84f, y + 22f, 8.5f, 900, palette.fg)
        text("选哪台就连哪台", 84f, y + 32f, 5.2f, 650, palette.sub)
        pcRow(y + 50f, Tutorial.SWITCH_FROM, if (picked > 0.5f) "局域网 · 今天用过" else "局域网 · 已连接", current = 1f - picked, press = 0f)
        pcRow(y + 66f + 0f, Tutorial.SWITCH_TO, if (picked > 0.5f) "蓝牙 · 连接中…" else "蓝牙 · 昨天用过", current = picked, press = press)
        // 底下两个按钮
        line.color = palette.line
        line.strokeWidth = 0.8f
        fill.color = palette.tile
        rr(82f, y + 88f, 147f, y + 101f, 6.5f, fill)
        rr(82f, y + 88f, 147f, y + 101f, 6.5f, line)
        textMid("手机蓝牙选择", 114.5f, y + 94.5f, 5.2f, 850, palette.fg)
        fill.color = palette.fg
        rr(153f, y + 88f, 218f, y + 101f, 6.5f, fill)
        textMid("扫码连接电脑", 185.5f, y + 94.5f, 5.2f, 850, palette.tile)
    }

    private fun pcRow(cy: Float, name: String, sub: String, current: Float, press: Float) {
        if (press > 0f) {
            fill.color = Ui.alpha(palette.fg, 0.07f * press)
            rr(79f, cy - 8f, 221f, cy + 8f, 6f, fill)
        }
        // 图标块：正在用的是黑底白电脑
        fill.color = Ui.blend(Ui.blend(palette.tile, palette.fg, 0.07f), palette.fg, current)
        rr(83f, cy - 6.5f, 96f, cy + 6.5f, 3.5f, fill)
        line.color = Ui.blend(palette.fg, palette.tile, current)
        line.strokeWidth = 0.8f
        rr(86.5f, cy - 3f, 92.5f, cy + 1.2f, 0.6f, line)
        c.drawLine(85.5f, cy + 2.8f, 93.5f, cy + 2.8f, line)
        text(name, 101f, cy - 0.8f, 6.4f, 750, palette.fg)
        text(sub, 101f, cy + 5.6f, 4.6f, 650, palette.sub)
        if (current > 0f) {
            fill.color = Ui.alpha(if (palette.dark) 0xFFC3F06A.toInt() else 0xFFDCF7A1.toInt(), current)
            rr(184f, cy - 4f, 205f, cy + 4f, 4f, fill)
            textMid("正在用", 194.5f, cy, 4.4f, 850, Ui.alpha(if (palette.dark) 0xFF1C2A06.toInt() else 0xFF3D5C0E.toInt(), current))
        }
        fill.color = palette.mut
        for (i in -1..1) c.drawCircle(213f + 2.6f * i, cy, 0.8f, fill)
    }

    /** 顶栏下面的黑卡片：转圈「正在切换到…」，连上了打勾「已连上…」 */
    private fun switchCard(a: Float, done: Float, tt: Float) {
        val y = 33f + 5f * (1f - ease(a))
        fill.color = Ui.alpha(palette.fg, a)
        rr(80f, y, 220f, y + 15f, 7.5f, fill)
        val ix = 89f
        val cy = y + 7.5f
        if (done < 1f) {
            line.color = Ui.alpha(palette.tile, a * (1f - done))
            line.strokeWidth = 1.1f
            box.set(ix - 2.8f, cy - 2.8f, ix + 2.8f, cy + 2.8f)
            c.drawArc(box, (tt * 0.5f) % 360f, 260f, false, line)
            textMid("正在切换到「$Tutorial.SWITCH_TO」…", ix + 6f, cy, 5.4f, 800, Ui.alpha(palette.tile, a * (1f - done)), Paint.Align.LEFT)
        }
        if (done > 0f) {
            check(ix, cy, 7f, seg(3950f, 4250f, tt), Ui.alpha(0xFF9BE03A.toInt(), a * done), 1.3f)
            textMid("已连上「$Tutorial.SWITCH_TO」", ix + 6f, cy, 5.4f, 800, Ui.alpha(palette.tile, a * done), Paint.Align.LEFT)
        }
    }
}

internal class MenuScene(owner: Tutorial, ctx: Context) : TutorialScene(owner, ctx, 3100f) {
    private val rows = arrayOf("调整布局", "暂停按键", "切换电脑", "使用教程")
    private val screenClip = Path()

    override fun render() {
        val intro = ease(seg(0f, 500f))
        val tt = loop(500f, 6000f)
        c.save()
        c.translate(0f, 12f * (1f - intro))
        phoneBody(80f, 4f, 220f, 236f, 18f, intro, 5f)
        screenClip.reset()
        screenClip.addRoundRect(85f, 9f, 215f, 231f, 13f, 13f, Path.Direction.CW)
        c.save()
        c.clipPath(screenClip)
        // 主界面：顶栏（「⋯」在最右边）、触控板、语音键
        val tap = hold(tt, 1100f, 1270f)
        if (tap > 0f) {
            fill.color = Ui.alpha(palette.fg, 0.08f * tap)
            c.drawCircle(207f, 24.5f, 8f, fill)
        }
        topBar(85f, 215f, 24.5f, Tutorial.SWITCH_FROM, "已连接 · 局域网", intro)
        fill.color = Ui.alpha(palette.tile, intro)
        rr(92f, 40f, 208f, 142f, 10f, fill)
        fill.color = Ui.alpha(palette.mut, 0.4f * intro)
        for (gx in 0 until 11) for (gy in 0 until 9) c.drawCircle(100f + 10f * gx, 48f + 11f * gy, 0.8f, fill)
        fill.color = Ui.alpha(palette.tile, intro)
        rr(92f, 150f, 208f, 222f, 10f, fill)
        mic(150f, 180f, Ui.alpha(palette.fg, intro), 1.2f)
        textMid("按住说话", 150f, 206f, 6f, 750, Ui.alpha(palette.sub, intro))
        // 面板从下面滑上来，高亮在几行之间挪
        val up = ease(seg(1250f, 1650f, tt)) * (1f - ease(seg(5000f, 5350f, tt)))
        if (up > 0f) {
            fill.color = Ui.alpha(0xFF000000.toInt(), 0.3f * up)
            c.drawRect(85f, 9f, 215f, 231f, fill)
            val y = lerp(236f, 112f, up)
            fill.color = palette.tile
            rr(85f, y, 215f, y + 140f, 12f, fill)
            fill.color = Ui.alpha(palette.fg, 0.15f)
            rr(140f, y + 6f, 160f, y + 8.5f, 1.25f, fill)
            val ha = seg(1900f, 2050f, tt) * (1f - seg(4800f, 4950f, tt))
            if (ha > 0f) {
                val hp = (tt - 1900f) / 750f
                val at = (floor(hp) - 1f + ease(seg(0f, 220f, (hp - floor(hp)) * 750f))).coerceIn(0f, 3f)
                val hy = y + 26f + 24f * at
                fill.color = Ui.alpha(palette.fg, 0.07f * ha)
                rr(89f, hy - 10f, 211f, hy + 10f, 7f, fill)
            }
            rows.forEachIndexed { i, s ->
                val ry = y + 26f + 24f * i
                textMid(s, 98f, ry, 8f, 750, palette.fg, Paint.Align.LEFT)
                chevron(203f, ry, 1f)
            }
        }
        c.restore()
        val fa = seg(350f, 550f, tt) * (1f - seg(1350f, 1650f, tt))
        if (fa > 0f) {
            val k = ease(seg(400f, 1050f, tt))
            finger(lerp(176f, 207f, k), lerp(205f, 26f, k), tap, fa, 0.85f)
        }
        c.restore()
    }
}

/** 画里的二维码：25×25 格，三个定位角 + 固定的随机点，存成 Path（1 格 = 1 单位） */
internal fun qrModules() = Path().apply {
    val n = 25
    val rnd = Random(7)
    fun finder(x: Int, y: Int) {
        addRect(x.toFloat(), y.toFloat(), x + 7f, y + 7f, Path.Direction.CW)
        addRect(x + 1f, y + 1f, x + 6f, y + 6f, Path.Direction.CCW)
        addRect(x + 2f, y + 2f, x + 5f, y + 5f, Path.Direction.CW)
    }
    for (i in 0 until n) for (j in 0 until n) {
        val inFinder = (i < 8 && j < 8) || (i > n - 9 && j < 8) || (i < 8 && j > n - 9)
        if (!inFinder && rnd.nextFloat() < 0.47f) addRect(i.toFloat(), j.toFloat(), i + 1.04f, j + 1.04f, Path.Direction.CW)
    }
    finder(0, 0)
    finder(n - 7, 0)
    finder(0, n - 7)
}
