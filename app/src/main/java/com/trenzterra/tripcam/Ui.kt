package com.trenzterra.tripcam

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView

/** Tiny helpers so the screens can be built in code with the mockup's look. */
object Ui {
    val BG = Color.parseColor("#0B0B0C")
    val SURFACE = Color.parseColor("#1C1C1F")
    val SURFACE2 = Color.parseColor("#26262A")
    val TEXT = Color.parseColor("#F4F4F5")
    val MUTED = Color.parseColor("#A1A1AA")
    val ACCENT = Color.parseColor("#F5B300")
    val ON_ACCENT = Color.parseColor("#111111")
    val RED = Color.parseColor("#E5484D")

    fun Context.dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    fun Context.dpf(v: Float) = v * resources.displayMetrics.density

    fun round(ctx: Context, color: Int, radiusDp: Int, stroke: Int = 0, strokeColor: Int = 0) = GradientDrawable().apply {
        setColor(color); cornerRadius = ctx.dpf(radiusDp.toFloat())
        if (stroke > 0) setStroke(ctx.dp(stroke), strokeColor)
    }

    fun text(ctx: Context, s: String, sizeSp: Float = 14f, color: Int = TEXT, bold: Boolean = false) = TextView(ctx).apply {
        text = s; textSize = sizeSp; setTextColor(color)
        if (bold) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    /** A pill/segment button. */
    fun pill(ctx: Context, s: String, selected: Boolean, heightDp: Int = 40, radiusDp: Int = 10, sizeSp: Float = 13f, onClick: () -> Unit) =
        text(ctx, s, sizeSp, if (selected) ON_ACCENT else TEXT, true).apply {
            gravity = Gravity.CENTER
            background = round(ctx, if (selected) ACCENT else Color.TRANSPARENT, radiusDp)
            minHeight = ctx.dp(heightDp)
            setPadding(ctx.dp(8), 0, ctx.dp(8), 0)
            setOnClickListener { onClick() }
        }

    fun row(ctx: Context, gapDp: Int = 0) = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        if (gapDp > 0) { showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE; dividerDrawable = GradientDrawable().apply { setSize(ctx.dp(gapDp), 1) } }
    }

    fun col(ctx: Context, gapDp: Int = 0) = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        if (gapDp > 0) { showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE; dividerDrawable = GradientDrawable().apply { setSize(1, ctx.dp(gapDp)) } }
    }

    fun lp(w: Int = ViewGroup.LayoutParams.MATCH_PARENT, h: Int = ViewGroup.LayoutParams.WRAP_CONTENT, weight: Float = 0f) =
        LinearLayout.LayoutParams(w, h, weight)

    /** Segmented control: options in a rounded track, one selected. */
    fun segmented(ctx: Context, options: List<String>, selected: Int, onPick: (Int) -> Unit): LinearLayout {
        val track = row(ctx).apply { background = round(ctx, SURFACE, 12); setPadding(ctx.dp(4), ctx.dp(4), ctx.dp(4), ctx.dp(4)) }
        fun build(sel: Int) {
            track.removeAllViews()
            options.forEachIndexed { i, o ->
                track.addView(pill(ctx, o, i == sel, 38, 9) { build(i); onPick(i) }, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
        }
        build(selected)
        return track
    }

    fun View.pad(dp: Int) = apply { val p = context.dp(dp); setPadding(p, p, p, p) }
}
