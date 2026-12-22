package momoi.mod.qqpro.lib.material.expressive

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import momoi.mod.qqpro.lib.dp
import momoi.mod.qqpro.lib.material.M3
import momoi.mod.qqpro.lib.material.M3Motion

/**
 * The Material 3 Expressive loading indicator: one shape that keeps changing its mind.
 *
 * The official component morphs through a small set of rounded polygons while rotating slowly. The
 * point of the morph is that it is *one* object — a circle that swells into a squircle, then a
 * cookie, then a star — which is why it reads as "working" rather than as a spinner. Sampling the
 * shapes radially (see [Expressive.Shapes]) makes the morph a per-angle interpolation, so no two
 * frames share a silhouette and the corners stay round at any size.
 *
 * Indeterminate only; for determinate progress use [ExpressiveWavyProgress].
 */
class ExpressiveLoadingIndicator(ctx: Context) : View(ctx) {

    var color: Int = M3.primary
        set(value) {
            field = value
            paint.color = value
            invalidate()
        }

    /** Size of the shape in dp; the view is measured square. */
    var indicatorSize: Int = 28.dp
        set(value) {
            field = value
            requestLayout()
        }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = M3.primary
    }

    private val shapes = listOf(
        Expressive.Shapes.circle(),
        Expressive.Shapes.squircle(),
        Expressive.Shapes.cookie(),
        Expressive.Shapes.star(),
        Expressive.Shapes.blob(),
    )

    private var running = false
    private var startedAt = 0L

    fun start() {
        if (running) return
        running = true
        startedAt = System.currentTimeMillis()
        postInvalidateOnAnimation()
    }

    fun stop() {
        running = false
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = resolveSize(indicatorSize, widthMeasureSpec)
        setMeasuredDimension(size, resolveSize(size, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val size = minOf(width, height).toFloat()
        if (size <= 0f) return
        if (!running) {
            canvas.drawPath(Expressive.Shapes.path(shapes[0], size), paint)
            return
        }
        val elapsed = System.currentTimeMillis() - startedAt
        val segmentMs = SEGMENT_MS
        val index = ((elapsed / segmentMs) % shapes.size).toInt()
        val next = (index + 1) % shapes.size
        val raw = (elapsed % segmentMs).toFloat() / segmentMs
        // Emphasized easing inside the segment: quick to leave, long to land.
        val t = M3Motion.EasingEmphasized.getInterpolation(raw)
        val radii = Expressive.Shapes.mix(shapes[index], shapes[next], t)
        val rotation = (elapsed / ROTATION_MS).toFloat() * 2f * Math.PI.toFloat()
        canvas.drawPath(Expressive.Shapes.path(radii, size, rotation), paint)
        postInvalidateOnAnimation()
    }

    companion object {
        private const val SEGMENT_MS = 650L
        private const val ROTATION_MS = 2600f
    }
}
