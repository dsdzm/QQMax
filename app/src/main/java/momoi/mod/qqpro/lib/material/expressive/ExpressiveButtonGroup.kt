package momoi.mod.qqpro.lib.material.expressive

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.widget.LinearLayout
import android.widget.TextView
import momoi.mod.qqpro.lib.dp
import momoi.mod.qqpro.lib.material.M3
import momoi.mod.qqpro.lib.material.SpringAnimator

/**
 * The Expressive button group: a row of buttons that behave like one object.
 *
 * Two rules make it feel like a group rather than a toolbar:
 *
 *  * **the pressed / selected button grows and the others give way** — animated on a spatial spring,
 *    so a press is visible even on a 22 dp target where a ripple is noise;
 *  * **corners follow the group** — every button is square-ish (shape-xs) until it is the one being
 *    pressed, when it becomes a full pill. The outline of the row therefore never breaks.
 *
 * Use it for small mutually-exclusive choices (protocol v11 / v12, transport on / off).
 */
class ExpressiveButtonGroup(ctx: Context) : LinearLayout(ctx) {

    private class Item(
        val view: TextView,
        val onClick: () -> Unit,
        var weight: Float = 1f,
        var selected: Boolean = false,
        var pressed: Boolean = false,
    )

    private val items = ArrayList<Item>()
    private var activeIndex = -1

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    /** Add a button. [selected] marks it as the current choice (it stays expanded). */
    fun add(label: String, selected: Boolean = false, onClick: () -> Unit): ExpressiveButtonGroup {
        val view = TextView(context).apply {
            text = label
            isSingleLine = true
            gravity = Gravity.CENTER
            setPadding(10.dp, 9.dp, 10.dp, 9.dp)
            isClickable = true
            Expressive.centered(this, Expressive.labelLarge, M3.onSurface)
        }
        val item = Item(view, onClick, selected = selected)
        items += item
        addView(view, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> setPressed(items.indexOf(item), true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> setPressed(items.indexOf(item), false)
            }
            false
        }
        view.setOnClickListener { item.onClick() }
        if (selected && activeIndex < 0) activeIndex = items.lastIndex
        applyAll(animate = false)
        return this
    }

    /** Mark [index] as the selected choice (or -1 for none) and animate the row. */
    fun setSelected(index: Int) {
        activeIndex = index
        items.forEachIndexed { i, item -> item.selected = i == index }
        applyAll(animate = true)
    }

    fun selectedIndex(): Int = activeIndex

    private fun setPressed(index: Int, pressed: Boolean) {
        val item = items.getOrNull(index) ?: return
        if (item.pressed == pressed) return
        item.pressed = pressed
        applyAll(animate = true)
    }

    private fun applyAll(animate: Boolean) {
        items.forEachIndexed { index, item ->
            val expanded = item.pressed || item.selected
            val targetWeight = if (expanded) EXPANDED_WEIGHT else 1f
            val targetRadius = if (expanded) Expressive.shapePill.toFloat() else Expressive.shapeXs.toFloat()
            val container = if (expanded) M3.primaryContainer else M3.surfaceContainerHigh
            val fg = if (expanded) M3.onPrimaryContainer else M3.onSurface

            item.view.setTextColor(fg)
            item.view.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = targetRadius
                setColor(container)
            }

            val params = item.view.layoutParams as LayoutParams
            if (!animate) {
                params.weight = targetWeight
                item.weight = targetWeight
                item.view.layoutParams = params
            } else if (item.weight != targetWeight) {
                SpringAnimator()
                    .dampingRatio(Expressive.Springs.SPATIAL_DEFAULT_DAMPING)
                    .stiffness(Expressive.Springs.SPATIAL_DEFAULT_STIFFNESS)
                    .startFrom(item.weight)
                    .animateTo(targetWeight) { value ->
                        item.weight = value
                        (item.view.layoutParams as LayoutParams).weight = value
                        item.view.requestLayout()
                    }
            }
        }
    }

    companion object {
        private const val EXPANDED_WEIGHT = 1.7f
    }
}

/**
 * The Expressive split button: one primary action plus a secondary trigger that opens more.
 *
 * The two halves share a single outline and a 1 dp seam, and the whole thing is a pill — which is
 * what tells the user the trailing half belongs to the leading one.
 */
class ExpressiveSplitButton(ctx: Context) : LinearLayout(ctx) {

    private val primaryView = TextView(ctx)
    private val secondaryView = TextView(ctx)

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        primaryView.apply {
            isSingleLine = true
            gravity = Gravity.CENTER
            setPadding(16.dp, 10.dp, 14.dp, 10.dp)
            Expressive.centered(this, Expressive.labelLarge, M3.onPrimary)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadii = floatArrayOf(
                    Expressive.shapePill.toFloat(), Expressive.shapePill.toFloat(),
                    0f, 0f,
                    0f, 0f,
                    Expressive.shapePill.toFloat(), Expressive.shapePill.toFloat(),
                )
                setColor(M3.primary)
            }
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }
        secondaryView.apply {
            text = "▾"
            gravity = Gravity.CENTER
            setPadding(12.dp, 10.dp, 14.dp, 10.dp)
            Expressive.centered(this, Expressive.labelLarge, M3.onPrimary)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadii = floatArrayOf(
                    0f, 0f,
                    Expressive.shapePill.toFloat(), Expressive.shapePill.toFloat(),
                    Expressive.shapePill.toFloat(), Expressive.shapePill.toFloat(),
                    0f, 0f,
                )
                setColor(M3.blend(M3.primary, Color.BLACK, 0.12f))
            }
        }
        val seam = android.view.View(ctx).apply {
            setBackgroundColor(M3.blend(M3.primary, Color.BLACK, 0.3f))
            layoutParams = LayoutParams(1.dp, LayoutParams.MATCH_PARENT)
        }
        addView(primaryView)
        addView(seam)
        addView(secondaryView)
    }

    fun primary(label: String, onClick: () -> Unit): ExpressiveSplitButton = apply {
        primaryView.text = label
        primaryView.setOnClickListener { onClick() }
    }

    fun secondary(label: String = "▾", onClick: () -> Unit): ExpressiveSplitButton = apply {
        secondaryView.text = label
        secondaryView.setOnClickListener { onClick() }
    }
}
