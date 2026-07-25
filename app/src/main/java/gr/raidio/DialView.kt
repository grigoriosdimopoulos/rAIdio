package gr.raidio

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import java.util.Locale
import kotlin.math.abs
import kotlin.random.Random

/**
 * Hand-drawn FM tuning dial. Ticks get a pinch of deterministic jitter so
 * the ruler looks inked rather than plotted. Drag to tune; on release the
 * needle snaps to the nearest station.
 */
class DialView @JvmOverloads constructor(
    ctx: Context, attrs: AttributeSet? = null
) : View(ctx, attrs) {

    var stations: List<Station> = emptyList()
        set(v) { field = v; invalidate() }

    var onTuned: ((Double) -> Unit)? = null

    private val minF = 87.3
    private val maxF = 108.5
    private var shownFreq = 92.0
    private var dragging = false
    private var animator: ValueAnimator? = null

    private val ink = Paint(Paint.ANTI_ALIAS_FLAG)
    private val inkSoft = Paint(Paint.ANTI_ALIAS_FLAG)
    private val needle = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    private val label = Paint(Paint.ANTI_ALIAS_FLAG)

    init {
        val res = resources
        ink.color = res.getColor(R.color.ink)
        ink.strokeWidth = dp(1.6f)
        inkSoft.color = res.getColor(R.color.ink_soft)
        inkSoft.strokeWidth = dp(1.1f)
        needle.color = res.getColor(R.color.accent)
        needle.strokeWidth = dp(2.4f)
        dot.color = res.getColor(R.color.brass)
        label.color = res.getColor(R.color.ink_soft)
        label.textSize = dp(11f)
        label.typeface = android.graphics.Typeface.MONOSPACE
        label.textAlign = Paint.Align.CENTER
    }

    fun setFrequency(f: Double, animate: Boolean) {
        if (dragging) return
        animator?.cancel()
        if (!animate) {
            shownFreq = f; invalidate(); return
        }
        val from = shownFreq
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 450
            addUpdateListener {
                val p = it.animatedValue as Float
                shownFreq = from + (f - from) * p
                invalidate()
            }
            start()
        }
    }

    private fun xFor(f: Double, w: Float): Float {
        val pad = dp(18f)
        return pad + ((f - minF) / (maxF - minF) * (w - 2 * pad)).toFloat()
    }

    private fun freqFor(x: Float, w: Float): Double {
        val pad = dp(18f)
        val t = ((x - pad) / (w - 2 * pad)).coerceIn(0f, 1f)
        return minF + t * (maxF - minF)
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val base = h * 0.52f

        // ruler line, drawn twice slightly offset = pressed-pen look
        c.drawLine(dp(6f), base, w - dp(6f), base, ink)
        c.drawLine(dp(6f), base + dp(1.2f), w - dp(6f), base + dp(1.2f), inkSoft)

        // ticks every 0.5 MHz, tall each 2 MHz with a number
        var f = 88.0
        var i = 0
        while (f <= 108.0) {
            val jr = Random(i * 7919)
            val jx = (jr.nextFloat() - 0.5f) * dp(1.4f)
            val x = xFor(f, w) + jx
            val major = (f.toInt() % 2 == 0) && (f == f.toInt().toDouble())
            val len = if (major) dp(14f) else dp(7f)
            val tilt = (jr.nextFloat() - 0.5f) * dp(1.6f)
            c.drawLine(x, base - len, x + tilt, base, if (major) ink else inkSoft)
            if (major) {
                c.drawText(String.format(Locale.US, "%d", f.toInt()), x, base - len - dp(5f), label)
            }
            f += 0.5; i++
        }

        // station markers under the line
        for (st in stations) {
            val x = xFor(st.freq, w)
            c.drawCircle(x, base + dp(9f), dp(2.4f), dot)
        }

        // needle
        val nx = xFor(shownFreq, w)
        c.drawLine(nx, base - dp(24f), nx, base + dp(16f), needle)
        // little flag on top of the needle
        c.drawLine(nx, base - dp(24f), nx + dp(5f), base - dp(19f), needle)
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragging = true
                animator?.cancel()
                parent.requestDisallowInterceptTouchEvent(true)
                shownFreq = freqFor(ev.x, width.toFloat())
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                shownFreq = freqFor(ev.x, width.toFloat())
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                val snapped = stations.minByOrNull { abs(it.freq - shownFreq) }
                if (snapped != null) {
                    shownFreq = snapped.freq
                    invalidate()
                    onTuned?.invoke(snapped.freq)
                }
                return true
            }
        }
        return super.onTouchEvent(ev)
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
}
