package com.trenzterra.tripcam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import kotlin.math.abs

/** Grid lines, a level line and the focus box, drawn over the preview. */
class GridOverlay(ctx: Context) : View(ctx) {
    var gridMode = 1; set(v) { field = v; invalidate() }
    var tilt = 0f; set(v) { field = v; if (gridMode == 2) invalidate() }
    /** picture area inside the view (the preview is letterboxed) */
    var picture = RectF(); set(v) { field = v; invalidate() }
    private var focusX = -1f; private var focusY = -1f; private var focusUntil = 0L
    var focusColor = Ui.ACCENT

    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(90, 255, 255, 255); strokeWidth = 2f }
    private val level = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 5f }
    private val box = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 4f }

    fun showFocus(x: Float, y: Float) { focusX = x; focusY = y; focusUntil = System.currentTimeMillis() + 1500; invalidate(); postInvalidateDelayed(1600) }

    override fun onDraw(c: Canvas) {
        val r = if (picture.width() > 0) picture else RectF(0f, 0f, width.toFloat(), height.toFloat())
        if (gridMode >= 1) {
            for (i in 1..2) {
                val x = r.left + r.width() * i / 3; val y = r.top + r.height() * i / 3
                c.drawLine(x, r.top, x, r.bottom, line); c.drawLine(r.left, y, r.right, y, line)
            }
        }
        if (gridMode == 2) {
            level.color = if (abs(tilt) < 1f) Color.parseColor("#3DD68C") else Color.WHITE
            c.save(); c.rotate(-tilt, r.centerX(), r.centerY())
            c.drawLine(r.centerX() - r.width() * 0.18f, r.centerY(), r.centerX() + r.width() * 0.18f, r.centerY(), level)
            c.restore()
        }
        if (System.currentTimeMillis() < focusUntil && focusX >= 0) {
            val s = width * 0.1f
            box.color = focusColor
            c.drawRoundRect(focusX - s, focusY - s, focusX + s, focusY + s, 12f, 12f, box)
        }
    }
}
