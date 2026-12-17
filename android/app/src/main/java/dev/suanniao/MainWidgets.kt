package dev.suanniao

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.view.View
import kotlin.math.sin

/** 横幅左边的状态点：没连上是空心圈（正在连时一闪一闪），暂停是两道竖线 */
@SuppressLint("ViewConstructor")
internal class StatusDot(context: Context, private val palette: Ui.Palette) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var kind = MainActivity.DOT_OFFLINE
    private var busy = false

    fun set(kind: Int, busy: Boolean) {
        this.kind = kind
        this.busy = busy
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val s = width.toFloat()
        val c = s / 2
        val pulse = if (busy) 0.45f + 0.55f * (0.5f + 0.5f * sin(SystemClock.uptimeMillis() / 160f)) else 1f
        if (kind == MainActivity.DOT_PAUSED) {
            paint.style = Paint.Style.FILL
            paint.color = palette.fg
            val bw = s * 0.22f
            canvas.drawRoundRect(c - bw * 1.6f, s * 0.12f, c - bw * 0.6f, s * 0.88f, bw / 2, bw / 2, paint)
            canvas.drawRoundRect(c + bw * 0.6f, s * 0.12f, c + bw * 1.6f, s * 0.88f, bw / 2, bw / 2, paint)
        } else {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = s * 0.17f
            paint.color = palette.fg
            paint.alpha = (pulse * 255).toInt()
            canvas.drawCircle(c, c, c - paint.strokeWidth, paint)
        }
        if (busy) postInvalidateOnAnimation()
    }
}

/** 调整布局时的「对齐 | 自由」：两段式开关，当前的那段是黑底白字，一眼看得出 */
@SuppressLint("ViewConstructor")
internal class SnapSwitch(
    context: Context,
    private val palette: Ui.Palette,
    private val density: Float,
) : View(context) {
    private fun dp(v: Int) = (v * density).toInt()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Ui.font(context, 850)
        textSize = Ui.sp(context, 13f)
        textAlign = Paint.Align.CENTER
    }
    private var t = 0f
    private var anim: ValueAnimator? = null
    private var on = true

    init {
        isClickable = true
        contentDescription = "对齐开关"
    }

    fun set(snap: Boolean) {
        if (snap == on && t == (if (snap) 0f else 1f)) return
        on = snap
        contentDescription = if (snap) "现在对齐到格子，点一下改成自由" else "现在自由摆放，点一下改成对齐"
        anim?.cancel()
        anim = ValueAnimator.ofFloat(t, if (snap) 0f else 1f).apply {
            duration = 220
            interpolator = Ui.EASE
            addUpdateListener {
                t = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(dp(104), dp(30))
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        paint.color = palette.tile
        canvas.drawRoundRect(0f, 0f, w, h, h / 2, h / 2, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = Ui.hairline(context) + 1
        paint.color = palette.line
        canvas.drawRoundRect(paint.strokeWidth / 2, paint.strokeWidth / 2, w - paint.strokeWidth / 2, h - paint.strokeWidth / 2, h / 2, h / 2, paint)
        paint.style = Paint.Style.FILL
        val half = w / 2
        val inset = dp(3).toFloat()
        val left = inset + (half - inset) * t
        paint.color = palette.fg
        canvas.drawRoundRect(left, inset, left + half - inset, h - inset, (h - 2 * inset) / 2, (h - 2 * inset) / 2, paint)
        val base = h / 2 - (text.ascent() + text.descent()) / 2
        text.color = Ui.blend(palette.tile, palette.fg, t)
        canvas.drawText("对齐", half / 2 + inset / 2, base, text)
        text.color = Ui.blend(palette.fg, palette.tile, t)
        canvas.drawText("自由", half + half / 2 - inset / 2, base, text)
    }
}
