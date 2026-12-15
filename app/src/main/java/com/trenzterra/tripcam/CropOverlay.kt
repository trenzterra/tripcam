package com.trenzterra.tripcam

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Crop frame drawn over an image shown FIT_CENTER. [crop] is l, t, r, b in 0..1 of the image.
 * aspect = width/height in pixels, or 0 for free.
 */
class CropOverlay(ctx: Context) : View(ctx) {
    var imgW = 1; var imgH = 1
    val crop = floatArrayOf(0f, 0f, 1f, 1f)
    var aspect = 0f
    var onChange: (() -> Unit)? = null

    private val dim = Paint().apply { color = Color.argb(150, 0, 0, 0) }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 3f }
    private val thin = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(120, 255, 255, 255); strokeWidth = 1.5f }
    private val handle = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.ACCENT; style = Paint.Style.STROKE; strokeWidth = 8f; strokeCap = Paint.Cap.ROUND }

    /** where the picture sits inside this view */
    private fun shown(): RectF {
        val s = min(width.toFloat() / imgW, height.toFloat() / imgH)
        val w = imgW * s; val h = imgH * s
        return RectF((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2)
    }

    private fun frame(): RectF { val p = shown(); return RectF(p.left + crop[0] * p.width(), p.top + crop[1] * p.height(), p.left + crop[2] * p.width(), p.top + crop[3] * p.height()) }

    /** Fits the largest frame of the current aspect, centred. */
    fun resetToAspect() {
        if (aspect <= 0f) { crop[0] = 0f; crop[1] = 0f; crop[2] = 1f; crop[3] = 1f }
        else {
            val imgA = imgW.toFloat() / imgH
            if (aspect > imgA) { val h = imgA / aspect; crop[0] = 0f; crop[2] = 1f; crop[1] = (1 - h) / 2; crop[3] = (1 + h) / 2 }
            else { val w = aspect / imgA; crop[1] = 0f; crop[3] = 1f; crop[0] = (1 - w) / 2; crop[2] = (1 + w) / 2 }
        }
        invalidate(); onChange?.invoke()
    }

    override fun onDraw(c: Canvas) {
        val f = frame()
        c.drawRect(0f, 0f, width.toFloat(), f.top, dim); c.drawRect(0f, f.bottom, width.toFloat(), height.toFloat(), dim)
        c.drawRect(0f, f.top, f.left, f.bottom, dim); c.drawRect(f.right, f.top, width.toFloat(), f.bottom, dim)
        for (i in 1..2) {
            c.drawLine(f.left + f.width() * i / 3, f.top, f.left + f.width() * i / 3, f.bottom, thin)
            c.drawLine(f.left, f.top + f.height() * i / 3, f.right, f.top + f.height() * i / 3, thin)
        }
        c.drawRect(f, line)
        val L = 40f
        for ((x, y, dx, dy) in listOf(listOf(f.left, f.top, 1f, 1f), listOf(f.right, f.top, -1f, 1f), listOf(f.left, f.bottom, 1f, -1f), listOf(f.right, f.bottom, -1f, -1f))) {
            c.drawLine(x, y, x + L * dx, y, handle); c.drawLine(x, y, x, y + L * dy, handle)
        }
    }

    private var mode = -1          // 0..3 corner (tl, tr, bl, br), 4 = move
    private var lastX = 0f; private var lastY = 0f

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val p = shown(); val f = frame()
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val corners = listOf(f.left to f.top, f.right to f.top, f.left to f.bottom, f.right to f.bottom)
                val near = corners.withIndex().minByOrNull { (_, c) -> hypot(c.first - e.x, c.second - e.y) }!!
                mode = if (hypot(near.value.first - e.x, near.value.second - e.y) < 90f) near.index else if (f.contains(e.x, e.y)) 4 else -1
                lastX = e.x; lastY = e.y
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = (e.x - lastX) / p.width(); val dy = (e.y - lastY) / p.height()
                lastX = e.x; lastY = e.y
                val minS = 0.05f
                when (mode) {
                    4 -> {
                        val w = crop[2] - crop[0]; val h = crop[3] - crop[1]
                        crop[0] = (crop[0] + dx).coerceIn(0f, 1f - w); crop[2] = crop[0] + w
                        crop[1] = (crop[1] + dy).coerceIn(0f, 1f - h); crop[3] = crop[1] + h
                    }
                    in 0..3 -> {
                        val left = mode == 0 || mode == 2; val top = mode == 0 || mode == 1
                        if (left) crop[0] = (crop[0] + dx).coerceIn(0f, crop[2] - minS) else crop[2] = (crop[2] + dx).coerceIn(crop[0] + minS, 1f)
                        if (aspect > 0f) {
                            // height follows width to keep the ratio (in pixels)
                            val wPx = (crop[2] - crop[0]) * imgW; var hN = wPx / aspect / imgH
                            if (top) { crop[1] = crop[3] - hN; if (crop[1] < 0f) { crop[1] = 0f; hN = crop[3] } }
                            else { crop[3] = crop[1] + hN; if (crop[3] > 1f) { crop[3] = 1f; hN = 1f - crop[1] } }
                            val wN = hN * imgH * aspect / imgW      // re-fit width if height hit an edge
                            if (left) crop[0] = crop[2] - wN else crop[2] = crop[0] + wN
                        } else {
                            if (top) crop[1] = (crop[1] + dy).coerceIn(0f, crop[3] - minS) else crop[3] = (crop[3] + dy).coerceIn(crop[1] + minS, 1f)
                        }
                    }
                }
                for (i in 0..3) crop[i] = crop[i].coerceIn(0f, 1f)
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { if (mode >= 0) onChange?.invoke(); mode = -1 }
        }
        return true
    }

}
