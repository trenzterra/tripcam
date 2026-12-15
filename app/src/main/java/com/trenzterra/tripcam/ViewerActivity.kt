package com.trenzterra.tripcam

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.RectF
import android.os.Bundle
import android.util.LruCache
import android.util.Size
import android.view.*
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.VideoView
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import com.trenzterra.tripcam.Ui.dp
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

/** Full-screen swipeable viewer for everything in a trip (photos zoom, videos play). */
class ViewerActivity : AppCompatActivity() {
    companion object {
        /** set by TripActivity right before opening (same process, avoids the Intent size limit) */
        var items: List<MediaItem> = emptyList()
        var trip: String = ""
    }

    private val list = items
    private val io = Executors.newFixedThreadPool(2)
    private val cache = object : LruCache<String, Bitmap>(64 * 1024 * 1024) { override fun sizeOf(k: String, v: Bitmap) = v.allocationByteCount }
    private lateinit var pager: RecyclerView
    private lateinit var title: TextView
    private lateinit var sub: TextView
    private lateinit var bars: List<View>
    private var current = 0
    private var playing: VideoView? = null
    private val fmt = SimpleDateFormat("EEE d MMM yyyy · HH:mm", Locale.getDefault())

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        if (list.isEmpty()) { finish(); return }
        current = intent.getIntExtra("index", 0).coerceIn(0, list.lastIndex)
        val root = FrameLayout(this).apply { setBackgroundColor(0xFF000000.toInt()) }

        pager = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@ViewerActivity, LinearLayoutManager.HORIZONTAL, false)
            adapter = Adapter()
            setHasFixedSize(true)
            itemAnimator = null
        }
        PagerSnapHelper().attachToRecyclerView(pager)
        pager.scrollToPosition(current)
        pager.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(rv: RecyclerView, state: Int) {
                if (state == RecyclerView.SCROLL_STATE_IDLE) {
                    val p = (rv.layoutManager as LinearLayoutManager).findFirstCompletelyVisibleItemPosition()
                    if (p >= 0 && p != current) { current = p; stopVideo(); updateBar() }
                }
            }
        })
        root.addView(pager, FrameLayout.LayoutParams(-1, -1))

        // top bar
        val top = Ui.row(this, 10).apply { setBackgroundColor(0x99000000.toInt()); setPadding(dp(12), dp(36), dp(12), dp(10)) }
        top.addView(Ui.text(this, "‹", 26f).apply { gravity = Gravity.CENTER; contentDescription = "Back"; setOnClickListener { finish() } }, Ui.lp(dp(44), dp(44)))
        val texts = Ui.col(this)
        title = Ui.text(this, "", 15f, Ui.TEXT, true); sub = Ui.text(this, "", 12f, Ui.MUTED)
        texts.addView(title); texts.addView(sub)
        top.addView(texts, Ui.lp(0, -2, 1f))
        root.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        // bottom bar
        val bottom = Ui.row(this, 10).apply { setBackgroundColor(0x99000000.toInt()); setPadding(dp(16), dp(10), dp(16), dp(28)); gravity = Gravity.CENTER }
        fun btn(label: String, click: () -> Unit) = Ui.text(this, label, 13f, Ui.TEXT, true).apply {
            gravity = Gravity.CENTER; background = Ui.round(this@ViewerActivity, Ui.SURFACE, 22); minHeight = dp(44); setPadding(dp(4), 0, dp(4), 0)
            setOnClickListener { click() }
        }
        bottom.addView(btn("Info") { showInfo() }, Ui.lp(0, -2, 1f))
        bottom.addView(btn("Edit") {
            val m = list[current]
            if (m.isVideo) { android.widget.Toast.makeText(this, "Looks and adjustments are for photos", android.widget.Toast.LENGTH_SHORT).show(); return@btn }
            EditActivity.item = m; EditActivity.trip = trip
            startActivity(Intent(this, EditActivity::class.java))
        }, Ui.lp(0, -2, 1f))
        bottom.addView(btn("Share") {
            val m = list[current]
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType(if (m.isVideo) "video/*" else "image/*")
                .putExtra(Intent.EXTRA_STREAM, m.uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share"))
        }, Ui.lp(0, -2, 1f))
        bottom.addView(btn("Gallery") {
            val m = list[current]
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(m.uri, if (m.isVideo) "video/*" else "image/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }, Ui.lp(0, -2, 1f))
        root.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        bars = listOf(top, bottom)

        setContentView(root)
        updateBar()
    }

    override fun onPause() { super.onPause(); stopVideo() }
    override fun onResume() {
        super.onResume()
        // after an edit/revert the trip's contents changed: go back so the album refreshes
        if (EditActivity.changed) { EditActivity.changed = false; finish() }
    }

    private val locPerm = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { showInfo(asked = true) }

    private fun showInfo(asked: Boolean = false) {
        if (!asked && checkSelfPermission(android.Manifest.permission.ACCESS_MEDIA_LOCATION) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            locPerm.launch(android.Manifest.permission.ACCESS_MEDIA_LOCATION); return
        }
        val m = list[current]
        val dlg = android.app.AlertDialog.Builder(this).setTitle("Details").setMessage("Reading…").setPositiveButton("Close", null).show()
        io.execute {
            val info = runCatching { MediaInfoReader.read(this, m) }.getOrNull()
            runOnUiThread {
                if (info == null) { dlg.setMessage("Couldn't read this file's details"); return@runOnUiThread }
                val sb = android.text.SpannableStringBuilder()
                for ((k, v) in info.rows) {
                    val st = sb.length; sb.append(k).append("\n")
                    sb.setSpan(android.text.style.ForegroundColorSpan(0xFF8A8A93.toInt()), st, sb.length, 0)
                    sb.setSpan(android.text.style.RelativeSizeSpan(0.85f), st, sb.length, 0)
                    sb.append(v).append("\n\n")
                }
                dlg.setMessage(sb)
                if (info.lat != null && info.lon != null) {
                    dlg.getButton(android.content.DialogInterface.BUTTON_NEUTRAL)?.visibility = View.VISIBLE
                    dlg.dismiss()
                    android.app.AlertDialog.Builder(this).setTitle("Details").setMessage(sb).setPositiveButton("Close", null)
                        .setNeutralButton("Open in Maps") { _, _ ->
                            val q = android.net.Uri.parse("geo:${info.lat},${info.lon}?q=${info.lat},${info.lon}")
                            runCatching { startActivity(Intent(Intent.ACTION_VIEW, q)) }
                        }.show()
                }
            }
        }
    }
    override fun onDestroy() { super.onDestroy(); io.shutdownNow() }

    private fun toggleBars() { val show = bars[0].visibility != View.VISIBLE; bars.forEach { it.visibility = if (show) View.VISIBLE else View.GONE } }

    private fun updateBar() {
        val m = list[current]
        title.text = fmt.format(m.taken)
        val src = when { m.editOf != null -> " · Edited (original kept)"; m.collected -> " · Samsung Camera"; m.linked -> " · Linked from gallery"; m.name.startsWith("IMP_") -> " · Imported copy"; else -> "" }
        sub.text = "${current + 1} of ${list.size} · $trip$src" + when { m.raw != null -> " · RAW+JPG"; m.isDng -> " · RAW"; else -> "" }
    }

    private fun stopVideo() { playing?.let { runCatching { it.stopPlayback() }; (it.parent as? ViewGroup)?.removeView(it) }; playing = null }

    private fun load(m: MediaItem, into: ImageView) {
        val key = m.uri.toString()
        cache.get(key)?.let { into.setImageBitmap(it); return }
        into.setImageDrawable(null)
        into.tag = key
        val dm = resources.displayMetrics
        val target = max(dm.widthPixels, dm.heightPixels) * 2      // enough detail to zoom in a bit
        io.execute {
            val bmp = runCatching {
                if (m.isVideo) contentResolver.loadThumbnail(m.uri, Size(dm.widthPixels, dm.heightPixels), null)
                else ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, m.uri)) { d, info, _ ->
                    val w = info.size.width; val h = info.size.height
                    val s = min(1f, target.toFloat() / max(w, h))
                    d.setTargetSize(max(1, (w * s).toInt()), max(1, (h * s).toInt()))   // also applies the photo's rotation
                    d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }
            }.getOrNull() ?: return@execute
            cache.put(key, bmp)
            runOnUiThread { if (into.tag == key) into.setImageBitmap(bmp) }
        }
    }

    inner class Holder(val frame: FrameLayout, val img: ZoomImageView, val play: TextView) : RecyclerView.ViewHolder(frame)

    inner class Adapter : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = list.size
        override fun onCreateViewHolder(p: ViewGroup, t: Int): Holder {
            val f = FrameLayout(this@ViewerActivity).apply { layoutParams = RecyclerView.LayoutParams(-1, -1) }
            val img = ZoomImageView(this@ViewerActivity)
            f.addView(img, FrameLayout.LayoutParams(-1, -1))
            val play = Ui.text(this@ViewerActivity, "▶", 34f, Ui.TEXT, true).apply {
                gravity = Gravity.CENTER; background = Ui.round(this@ViewerActivity, 0x99000000.toInt(), 40)
                contentDescription = "Play video"
            }
            f.addView(play, FrameLayout.LayoutParams(dp(80), dp(80), Gravity.CENTER))
            return Holder(f, img, play)
        }
        override fun onBindViewHolder(h: Holder, pos: Int) {
            val m = list[pos]
            h.img.reset()
            load(m, h.img)
            h.img.onTap = { toggleBars() }
            h.play.visibility = if (m.isVideo) View.VISIBLE else View.GONE
            h.img.zoomEnabled = !m.isVideo
            h.play.setOnClickListener {
                stopVideo()
                val v = VideoView(this@ViewerActivity)
                h.frame.addView(v, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
                v.setMediaController(android.widget.MediaController(this@ViewerActivity).also { it.setAnchorView(v) })
                v.setVideoURI(m.uri); v.setOnPreparedListener { it.isLooping = false; v.start() }
                v.setOnCompletionListener { stopVideo() }
                playing = v
            }
        }
        override fun onViewRecycled(h: Holder) { if (playing?.parent === h.frame) stopVideo() }
    }
}

/** ImageView with pinch-zoom, double-tap zoom and pan; lets the pager swipe when not zoomed in. */
class ZoomImageView(ctx: Context) : ImageView(ctx) {
    var zoomEnabled = true
    var onTap: (() -> Unit)? = null
    private val m = Matrix()
    private var scale = 1f
    private val base = Matrix()

    init { scaleType = ScaleType.MATRIX }

    fun reset() { scale = 1f; fitBase(); imageMatrix = base }

    override fun setImageBitmap(bm: Bitmap?) { super.setImageBitmap(bm); reset() }
    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { super.onSizeChanged(w, h, ow, oh); reset() }

    private fun fitBase() {
        val d = drawable ?: return
        base.setRectToRect(RectF(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat()), RectF(0f, 0f, width.toFloat(), height.toFloat()), Matrix.ScaleToFit.CENTER)
        m.set(base)
    }

    private fun clampPan() {
        val d = drawable ?: return
        val r = RectF(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat()); m.mapRect(r)
        var dx = 0f; var dy = 0f
        if (r.width() <= width) dx = width / 2f - r.centerX() else { if (r.left > 0) dx = -r.left; if (r.right < width) dx = width - r.right }
        if (r.height() <= height) dy = height / 2f - r.centerY() else { if (r.top > 0) dy = -r.top; if (r.bottom < height) dy = height - r.bottom }
        m.postTranslate(dx, dy)
    }

    private fun zoomTo(f: Float, cx: Float, cy: Float) {
        val target = f.coerceIn(1f, 6f)
        m.postScale(target / scale, target / scale, cx, cy); scale = target
        if (scale <= 1.01f) { scale = 1f; m.set(base) }
        clampPan(); imageMatrix = m
    }

    private val scaler = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean { zoomTo(scale * d.scaleFactor, d.focusX, d.focusY); return true }
    })
    private val gestures = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean { onTap?.invoke(); return true }
        override fun onDoubleTap(e: MotionEvent): Boolean { if (zoomEnabled) zoomTo(if (scale > 1.5f) 1f else 2.5f, e.x, e.y); return true }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (scale <= 1f) return false
            m.postTranslate(-dx, -dy); clampPan(); imageMatrix = m; return true
        }
    })

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (zoomEnabled) scaler.onTouchEvent(e)
        gestures.onTouchEvent(e)
        // while zoomed in (or pinching), keep the swipe for panning instead of changing photo
        parent?.requestDisallowInterceptTouchEvent(scale > 1f || e.pointerCount > 1)
        return true
    }
}
