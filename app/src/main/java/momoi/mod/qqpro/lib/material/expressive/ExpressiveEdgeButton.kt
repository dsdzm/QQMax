package momoi.mod.qqpro.lib.material.expressive

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import momoi.mod.qqpro.lib.dp
import momoi.mod.qqpro.lib.dpf
import momoi.mod.qqpro.lib.material.M3
import momoi.mod.qqpro.lib.material.MaterialSymbol

/**
 * The Expressive edge button: a full-width pill that hugs the bottom of a round screen.
 *
 * On a watch the bottom edge is the one place a wide control reads as "the" action, and a pill that
 * follows the screen's curvature invites the thumb instead of fighting it. Pressing uses the same
 * spatial spring as the button group, so every control in the app answers a finger the same way.
 */
class ExpressiveEdgeButton(ctx: Context) : TextView(ctx) {

    private var tonal = false

    init {
        isSingleLine = true
        gravity = Gravity.CENTER
        setPadding(22.dp, 12.dp, 22.dp, 12.dp)
        isClickable = true
        isFocusable = true
        applyStyle()
        setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> Expressive.pressScale(v, true, 0.95f)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> Expressive.pressScale(v, false)
            }
            false
        }
    }

    /** Tonal (secondary) instead of filled (primary). */
    fun tonal(): ExpressiveEdgeButton = apply {
        tonal = true
        applyStyle()
    }

    fun label(text: CharSequence): ExpressiveEdgeButton = apply { this.text = text }

    fun icon(symbol: MaterialSymbol): ExpressiveEdgeButton = apply {
        val size = 18.dp
        symbol.setBounds(0, 0, size, size)
        setCompoundDrawables(symbol, null, null, null)
        compoundDrawablePadding = 6.dp
    }

    private fun applyStyle() {
        Expressive.centered(this, Expressive.titleMedium, if (tonal) M3.onPrimaryContainer else M3.onPrimary)
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = Expressive.shapePill.toFloat()
            setColor(if (tonal) M3.primaryContainer else M3.primary)
        }
    }
}

/**
 * The Expressive wavy progress line — the determinate counterpart of the loading indicator.
 *
 * A straight bar on a 192 dp screen is a few pixels of information; the wave gives the eye
 * something to follow while it waits, and the wave *stops* when the work does (set [wavy] to
 * false and it relaxes into a line), which is the same "the shape says what the app is doing"
 * idea the morphing indicator uses.
 */
class ExpressiveWavyProgress(ctx: Context) : View(ctx) {

    /** 0..1. */
    var progress: Float = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidate()
        }

    var activeColor: Int = M3.primary
        set(value) {
            field = value
            activePaint.color = value
            invalidate()
        }

    var trackColor: Int = 0x33_FFFFFF
        set(value) {
            field = value
            trackPaint.color = value
            invalidate()
        }

    /** Wave on/off. Off draws a plain rounded line. */
    var wavy: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    var amplitude: Float = 2.5f.dpf
    var wavelength: Float = 22f.dpf

    private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f.dpf
        strokeCap = Paint.Cap.ROUND
        color = M3.primary
    }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f.dpf
        strokeCap = Paint.Cap.ROUND
        color = 0x33_FFFFFF
    }

    private val path = Path()
    private var phase = 0f
    private var running = false

    fun start() {
        if (running) return
        running = true
        postInvalidateOnAnimation()
    }

    fun stop() {
        running = false
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(
            resolveSize(200.dp, widthMeasureSpec),
            resolveSize(14.dp, heightMeasureSpec),
        )
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val mid = h / 2f

        buildPath(w, mid)
        canvas.drawPath(path, trackPaint)

        if (progress > 0f) {
            canvas.save()
            canvas.clipRect(Rect(0, 0, (w * progress).toInt(), height))
            buildPath(w, mid)
            canvas.drawPath(path, activePaint)
            canvas.restore()
        }

        if (running) {
            phase += 0.14f
            postInvalidateOnAnimation()
        }
    }

    private fun buildPath(width: Float, mid: Float) {
        path.reset()
        var x = 0f
        path.moveTo(0f, y(0f, mid))
        while (x <= width) {
            x += 2f
            path.lineTo(x, y(x, mid))
        }
    }

    private fun y(x: Float, mid: Float): Float {
        if (!wavy) return mid
        return mid + amplitude * Math.sin((x / wavelength) * 2.0 * Math.PI + phase).toFloat()
    }
}
