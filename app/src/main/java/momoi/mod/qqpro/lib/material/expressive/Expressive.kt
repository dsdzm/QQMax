package momoi.mod.qqpro.lib.material.expressive

import android.graphics.Path
import android.view.Gravity
import android.widget.TextView
import momoi.mod.qqpro.lib.dp
import momoi.mod.qqpro.lib.material.M3
import momoi.mod.qqpro.lib.material.M3Motion
import momoi.mod.qqpro.lib.material.SpringAnimator

/**
 * Material 3 Expressive tokens, self-drawn.
 *
 * The official Expressive components cannot be injected here (the target APK ships no Compose and no
 * androidx.wear, and its Material Views library predates 1.14), but the *specification* is just
 * numbers — shape scale, emphasized type scale, spring tokens — and numbers are exactly what this
 * project has been re-implementing since [momoi.mod.qqpro.lib.material.M3Motion]. This object is the
 * single place those numbers live, so a component that wants to be Expressive asks here instead of
 * inventing a radius.
 *
 * Two scales are kept apart on purpose:
 *
 *  * **shape** follows the Wear Expressive corner scale (4 / 8 / 18 / 26 / 36 dp). A watch is 192 dp
 *    wide; the phone's larger radii would swallow the content.
 *  * **type** is the emphasized scale — larger steps and heavier weights than baseline M3, because
 *    Expressive is about a few confident elements rather than many quiet ones.
 */
object Expressive {

    // ── shape ───────────────────────────────────────────────────────────────────
    val shapeXs = 4.dp
    val shapeSm = 8.dp
    val shapeMd = 18.dp
    val shapeLg = 26.dp
    val shapeXl = 36.dp

    /** Full pill — the shape Expressive uses for edge buttons and for a pressed button in a group. */
    val shapePill = 999.dp

    // ── emphasized type scale ───────────────────────────────────────────────────
    class TypeStyle(
        val size: Float,
        val lineHeight: Float,
        val bold: Boolean,
        val tracking: Float,
    )

    val displaySmall = TypeStyle(34f, 38f, true, -0.6f)
    val headlineMedium = TypeStyle(26f, 30f, true, -0.4f)
    val headlineSmall = TypeStyle(22f, 26f, true, -0.2f)
    val titleLarge = TypeStyle(19f, 23f, true, 0f)
    val titleMedium = TypeStyle(16f, 20f, true, 0.1f)
    val bodyLarge = TypeStyle(15f, 20f, false, 0.15f)
    val bodyMedium = TypeStyle(13.5f, 18f, false, 0.2f)
    val labelLarge = TypeStyle(13f, 16f, true, 0.1f)
    val labelMedium = TypeStyle(11.5f, 14f, true, 0.4f)

    fun text(view: TextView, style: TypeStyle, color: Int = M3.onSurface): TextView = view.apply {
        textSize = style.size
        setLineSpacing(0f, style.lineHeight / style.size)
        typeface = if (style.bold) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT
        letterSpacing = style.tracking / style.size
        setTextColor(color)
        includeFontPadding = false
    }

    fun centered(view: TextView, style: TypeStyle, color: Int = M3.onSurface): TextView =
        text(view, style, color).apply { gravity = Gravity.CENTER }

    // ── springs ─────────────────────────────────────────────────────────────────
    // M3 Expressive splits motion into "spatial" (things that travel; may overshoot) and "effects"
    // (opacity, colour; never bounce). The fast/default/slow presets are the published ones.
    object Springs {
        const val SPATIAL_FAST_DAMPING = 0.7f
        const val SPATIAL_FAST_STIFFNESS = 800f
        const val SPATIAL_DEFAULT_DAMPING = 0.75f
        const val SPATIAL_DEFAULT_STIFFNESS = 350f
        const val SPATIAL_SLOW_DAMPING = 0.8f
        const val SPATIAL_SLOW_STIFFNESS = 200f
        const val EFFECTS_DAMPING = 1.0f
        const val EFFECTS_STIFFNESS = 1200f
    }

    /** A spatial spring animator on the Expressive fast preset. */
    fun spatialFast(): SpringAnimator = SpringAnimator()
        .dampingRatio(Springs.SPATIAL_FAST_DAMPING)
        .stiffness(Springs.SPATIAL_FAST_STIFFNESS)

    fun spatialDefault(): SpringAnimator = SpringAnimator()
        .dampingRatio(Springs.SPATIAL_DEFAULT_DAMPING)
        .stiffness(Springs.SPATIAL_DEFAULT_STIFFNESS)

    fun spatialSlow(): SpringAnimator = SpringAnimator()
        .dampingRatio(Springs.SPATIAL_SLOW_DAMPING)
        .stiffness(Springs.SPATIAL_SLOW_STIFFNESS)

    /** Effects (opacity / colour) spring: critically damped, never overshoots. */
    fun effects(): SpringAnimator = SpringAnimator()
        .dampingRatio(Springs.EFFECTS_DAMPING)
        .stiffness(Springs.EFFECTS_STIFFNESS)

    /** Scale a view with a press: down fast and dead, up with the Expressive spatial spring. */
    fun pressScale(view: android.view.View, pressed: Boolean, pressedScale: Float = 0.94f) {
        val animator = if (pressed) {
            SpringAnimator().dampingRatio(M3Motion.SpringDampingNoBouncy).stiffness(1400f)
        } else {
            spatialDefault()
        }
        animator.startFrom(view.scaleX).animateTo(if (pressed) pressedScale else 1f) { value ->
            view.scaleX = value
            view.scaleY = value
        }
    }

    // ── shape morphing ──────────────────────────────────────────────────────────

    /**
     * Radial shape functions sampled at [SAMPLES] angles.
     *
     * The Expressive shape library is a set of rounded polygons; morphing between two of them is a
     * per-angle interpolation of the radius, which is what makes the LoadingIndicator look like one
     * object changing its mind rather than two objects cross-fading. Sampling keeps the code small
     * and the result smooth at any size.
     */
    object Shapes {
        const val SAMPLES = 72

        /** Unit circle. */
        fun circle(): FloatArray = FloatArray(SAMPLES) { 1f }

        /** Rounded square: a superellipse, which is what a 4-sided cookie looks like once rounded. */
        fun squircle(exponent: Float = 4f): FloatArray = FloatArray(SAMPLES) { i ->
            val theta = angle(i)
            val c = Math.abs(Math.cos(theta))
            val s = Math.abs(Math.sin(theta))
            1f / Math.pow(Math.pow(c, exponent.toDouble()) + Math.pow(s, exponent.toDouble()), 1.0 / exponent).toFloat()
        }

        /** A soft four-lobed "cookie". */
        fun cookie(lobes: Int = 4, depth: Float = 0.12f): FloatArray = FloatArray(SAMPLES) { i ->
            1f + depth * Math.cos(lobes * angle(i)).toFloat()
        }

        /** An eight-point star, the shape the Expressive indicator settles into while loading. */
        fun star(points: Int = 8, depth: Float = 0.16f): FloatArray = FloatArray(SAMPLES) { i ->
            1f - depth * (0.5f + 0.5f * Math.cos(points * angle(i)).toFloat())
        }

        /** A hexagon-ish blob, for variety in the morph cycle. */
        fun blob(lobes: Int = 6, depth: Float = 0.08f): FloatArray = FloatArray(SAMPLES) { i ->
            1f + depth * Math.sin(lobes * angle(i) + 0.6f).toFloat()
        }

        fun mix(a: FloatArray, b: FloatArray, t: Float): FloatArray = FloatArray(SAMPLES) { i ->
            a[i] + (b[i] - a[i]) * t
        }

        /** Build a closed path for [radii] scaled to [size], rotated by [rotation] radians. */
        fun path(radii: FloatArray, size: Float, rotation: Float = 0f, cx: Float = size / 2f, cy: Float = size / 2f): Path {
            val path = Path()
            val r = size / 2f
            for (i in 0 until SAMPLES) {
                val theta = angle(i) + rotation
                val x = cx + r * radii[i] * Math.cos(theta).toFloat()
                val y = cy + r * radii[i] * Math.sin(theta).toFloat()
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            path.close()
            return path
        }

        private fun angle(index: Int): Double = index * 2.0 * Math.PI / SAMPLES
    }
}
