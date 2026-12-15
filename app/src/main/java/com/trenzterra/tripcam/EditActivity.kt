package com.trenzterra.tripcam

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.exifinterface.media.ExifInterface
import com.trenzterra.tripcam.Ui.dp
import com.trenzterra.tripcam.Ui.lp
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

/**
 * Non-destructive editor. Always works from the untouched original; the result is kept in ONE copy
 * per original, which is overwritten on every save. "Revert" deletes the copy.
 */
class EditActivity : AppCompatActivity() {
    companion object {
        var item: MediaItem? = null; var trip: String = ""
        /** set when something was saved/reverted, so the viewer can refresh */
        var changed = false
    }

    private data class Tool(val name: String, val min: Int, val max: Int, val neutral: Int, var value: Int)
    private val tools = listOf(
        Tool("Strength", 0, 100, 100, 100), Tool("Exposure", -100, 100, 0, 0), Tool("Contrast", -100, 100, 0, 0), Tool("Saturation", -100, 100, 0, 0),
        Tool("Warmth", -100, 100, 0, 0), Tool("Fade", 0, 100, 0, 0), Tool("Grain", 0, 100, 0, 0), Tool("Vignette", 0, 100, 0, 0),
    )
    private val CROP = tools.size; private val ROTATE = tools.size + 1
    private var tool = 0
    private lateinit var luts: LutStore
    private lateinit var store: TripStore
    private lateinit var original: Uri
    private var existing: EditState? = null
    private var look = LutStore.NATURAL
    private var lutData: ByteArray? = null
    private var rotation = 0
    private var raw: Uri? = null          // the DNG shot alongside this JPEG, if any
    private var useRaw = true
    /** what we decode: the RAW when there is one (and it's chosen), else the original JPEG */
    private val source get() = if (useRaw && raw != null) raw!! else original
    private val ASPECTS = listOf("Free" to 0f, "Original" to -1f, "1:1" to 1f, "4:3" to 4f / 3, "3:4" to 3f / 4, "3:2" to 1.5f, "16:9" to 16f / 9, "9:16" to 9f / 16)
    private var aspectIdx = 0

    private val worker = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())
    private var base: Bitmap? = null          // original, small, unrotated
    private var gen = 0
    private lateinit var preview: ImageView
    private lateinit var overlay: CropOverlay
    private lateinit var looksRow: LinearLayout
    private lateinit var toolsRow: LinearLayout
    private lateinit var sRow: LinearLayout
    private lateinit var aspectRow: LinearLayout
    private lateinit var aspectScroll: HorizontalScrollView
    private lateinit var seek: SeekBar
    private lateinit var valueText: TextView

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val m = item ?: run { finish(); return }
        luts = LutStore(this); store = TripStore(this)
        original = m.editOf ?: m.uri
        raw = m.raw
        existing = store.edit(original)
        existing?.let { useRaw = it.fromRaw }
        existing?.let { e ->
            look = e.look.takeIf { it in luts.names() } ?: LutStore.NATURAL
            e.values.forEachIndexed { i, v -> if (i < tools.size) tools[i].value = v }
            rotation = e.rotation
        }

        val root = Ui.col(this, 10).apply { setBackgroundColor(Ui.BG); setPadding(dp(12), dp(16), dp(12), dp(20)) }
        val header = Ui.row(this, 8)
        fun hb(label: String, accent: Boolean = false, click: () -> Unit) = Ui.text(this, label, 14f, if (accent) Ui.ON_ACCENT else Ui.TEXT, true).apply {
            gravity = Gravity.CENTER; background = Ui.round(this@EditActivity, if (accent) Ui.ACCENT else Ui.SURFACE, 22); minHeight = dp(44)
            setPadding(dp(16), 0, dp(16), 0); setOnClickListener { click() }
        }
        header.addView(hb("Cancel") { finish() })
        header.addView(View(this), lp(0, 1, 1f))
        if (existing?.copy != null) header.addView(hb("Revert") { revert() })
        if (raw != null) {
            lateinit var srcBtn: TextView
            srcBtn = hb(if (useRaw) "From RAW" else "From JPEG") {
                useRaw = !useRaw; srcBtn.text = if (useRaw) "From RAW" else "From JPEG"
                base = null; preview.setImageDrawable(null); loadBase()
                Toast.makeText(this, if (useRaw) "Editing from the RAW file (more highlight and shadow detail, flatter start)" else "Editing from the camera's JPEG", Toast.LENGTH_SHORT).show()
            }
            header.addView(srcBtn)
        }
        header.addView(hb("Save", accent = true) { save() })
        root.addView(header)

        val stage = FrameLayout(this)
        preview = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; contentDescription = "Preview" }
        stage.addView(preview, FrameLayout.LayoutParams(-1, -1))
        overlay = CropOverlay(this).apply { visibility = View.GONE; onChange = { } }
        existing?.crop?.copyInto(overlay.crop)
        stage.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        // hold to compare with the original
        preview.setOnTouchListener { _, e ->
            when (e.action) {
                android.view.MotionEvent.ACTION_DOWN -> base?.let { preview.setImageBitmap(it) }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> render()
            }
            true
        }
        root.addView(stage, lp(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(Ui.text(this, "Hold the photo to see the original. Saving keeps the original untouched.", 11f, Ui.MUTED).apply { gravity = Gravity.CENTER }, lp())

        looksRow = Ui.row(this, 8)
        root.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(looksRow) }, lp())
        toolsRow = Ui.row(this, 8)
        root.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(toolsRow) }, lp())
        sRow = Ui.row(this, 10)
        valueText = Ui.text(this, "", 13f, Ui.TEXT, true).apply { minWidth = dp(44); gravity = Gravity.END }
        seek = SeekBar(this).apply {
            progressTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT); thumbTintList = progressTintList
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                    if (!fromUser || tool >= tools.size) return
                    tools[tool].value = p + tools[tool].min; valueText.text = "${tools[tool].value}"; buildTools(); schedule()
                }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        }
        sRow.addView(seek, lp(0, -2, 1f)); sRow.addView(valueText)
        root.addView(sRow, lp())
        aspectRow = Ui.row(this, 8)
        aspectScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(aspectRow); visibility = View.GONE }
        root.addView(aspectScroll, lp())
        setContentView(root)
        buildLooks(); buildTools(); buildAspects(); selectTool(0)
        if (look != LutStore.NATURAL) worker.execute { val d = luts.load(look); runOnUiThread { lutData = d; render() } }

        loadBase()
    }

    private fun loadBase() {
        val src = source
        worker.execute {
            val bmp = runCatching { decode(src, 1600) }.getOrNull()
                ?: if (src != original) runCatching { decode(original, 1600) }.getOrNull()?.also { runOnUiThread { useRaw = false; Toast.makeText(this, "Couldn't read the RAW file, using the JPEG", Toast.LENGTH_LONG).show() } } else null
            runOnUiThread {
                if (bmp == null) { Toast.makeText(this, "Couldn't open this photo", Toast.LENGTH_LONG).show(); finish() }
                else { base = bmp; render() }
            }
        }
    }

    override fun onDestroy() { super.onDestroy(); worker.shutdown() }

    private fun decode(uri: Uri, longSide: Int): Bitmap =
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { d, info, _ ->
            val w = info.size.width; val h = info.size.height
            val s = min(1f, longSide.toFloat() / max(w, h))
            d.setTargetSize(max(1, (w * s).toInt()), max(1, (h * s).toInt()))
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            d.isMutableRequired = true
        }.let { if (it.config == Bitmap.Config.ARGB_8888) it else it.copy(Bitmap.Config.ARGB_8888, true) }

    // ------------------------------------------------------------------ UI rows
    private fun buildLooks() {
        looksRow.removeAllViews()
        for (n in luts.names()) {
            looksRow.addView(Ui.pill(this, n, n == look, 38, 19, 13f) {
                look = n; buildLooks()
                worker.execute { val d = luts.load(n); runOnUiThread { lutData = d; render() } }
            }.apply { if (n != look) background = Ui.round(this@EditActivity, Ui.SURFACE, 19); setPadding(dp(14), 0, dp(14), 0) })
        }
    }

    private fun buildTools() {
        toolsRow.removeAllViews()
        val names = tools.map { it.name + if (it.value != it.neutral) " •" else "" } +
            listOf("Crop" + if (isCropped()) " •" else "", "Rotate" + if (rotation != 0) " ${rotation}°" else "")
        names.forEachIndexed { i, label ->
            toolsRow.addView(Ui.pill(this, label, i == tool, 34, 17, 12f) { selectTool(i) }.apply {
                if (i != tool) background = Ui.round(this@EditActivity, Ui.SURFACE2, 17); setPadding(dp(12), 0, dp(12), 0)
            })
        }
    }

    private fun buildAspects() {
        aspectRow.removeAllViews()
        ASPECTS.forEachIndexed { i, (label, _) ->
            aspectRow.addView(Ui.pill(this, label, i == aspectIdx, 34, 17, 12f) {
                aspectIdx = i; buildAspects(); applyAspect(); overlay.resetToAspect()
            }.apply { if (i != aspectIdx) background = Ui.round(this@EditActivity, Ui.SURFACE2, 17); setPadding(dp(12), 0, dp(12), 0) })
        }
    }

    private fun applyAspect() {
        val a = ASPECTS[aspectIdx].second
        overlay.aspect = if (a < 0f) overlay.imgW.toFloat() / overlay.imgH else a
    }

    private fun isCropped() = overlay.crop[0] > 0.001f || overlay.crop[1] > 0.001f || overlay.crop[2] < 0.999f || overlay.crop[3] < 0.999f

    private fun selectTool(i: Int) {
        if (i == ROTATE) {
            // each tap turns 90° clockwise; the crop resets because the frame changes shape
            rotation = (rotation + 90) % 360
            overlay.crop[0] = 0f; overlay.crop[1] = 0f; overlay.crop[2] = 1f; overlay.crop[3] = 1f
            buildTools(); render(); return
        }
        tool = i
        val cropMode = i == CROP
        sRow.visibility = if (cropMode) View.GONE else View.VISIBLE
        aspectScroll.visibility = if (cropMode) View.VISIBLE else View.GONE
        overlay.visibility = if (cropMode) View.VISIBLE else View.GONE
        if (!cropMode) { val t = tools[i]; seek.max = t.max - t.min; seek.progress = t.value - t.min; valueText.text = "${t.value}" }
        buildTools(); render()
    }

    private fun schedule() { ui.removeCallbacksAndMessages(null); ui.postDelayed({ render() }, 60) }

    private fun vals() = tools.map { it.value / 100f }

    /** rotate, (crop), look + adjustments */
    private fun process(src: Bitmap, crop: FloatArray?, rot: Int, lut: ByteArray?, v: List<Float>): Bitmap {
        var bmp = if (rot != 0) Bitmap.createBitmap(src, 0, 0, src.width, src.height, Matrix().apply { postRotate(rot.toFloat()) }, true) else src.copy(Bitmap.Config.ARGB_8888, true)
        if (crop != null && (crop[0] > 0.001f || crop[1] > 0.001f || crop[2] < 0.999f || crop[3] < 0.999f)) {
            val x = (crop[0] * bmp.width).toInt().coerceIn(0, bmp.width - 1); val y = (crop[1] * bmp.height).toInt().coerceIn(0, bmp.height - 1)
            val w = ((crop[2] - crop[0]) * bmp.width).toInt().coerceIn(1, bmp.width - x); val h = ((crop[3] - crop[1]) * bmp.height).toInt().coerceIn(1, bmp.height - y)
            val c = Bitmap.createBitmap(bmp, x, y, w, h)
            if (c !== bmp) bmp.recycle()
            bmp = if (c.isMutable) c else c.copy(Bitmap.Config.ARGB_8888, true)
        }
        if (bmp.config != Bitmap.Config.ARGB_8888 || !bmp.isMutable) bmp = bmp.copy(Bitmap.Config.ARGB_8888, true)
        Native.applyLook(bmp, lut, LutStore.N, v[0], v[1] * 2f, v[2], v[3], v[4], v[5], v[6], v[7], 7)
        return bmp
    }

    private fun render() {
        val src = base ?: return
        val my = ++gen
        val v = vals(); val lut = lutData; val rot = rotation
        val cropMode = tool == CROP
        val crop = overlay.crop.copyOf()
        worker.execute {
            if (my != gen) return@execute
            val out = process(src, if (cropMode) null else crop, rot, lut, v)
            runOnUiThread {
                if (my != gen) return@runOnUiThread
                preview.setImageBitmap(out)
                if (cropMode) { overlay.imgW = out.width; overlay.imgH = out.height; applyAspect(); overlay.invalidate() }
            }
        }
    }

    private fun isNeutral() = look == LutStore.NATURAL && tools.all { it.value == it.neutral } && rotation == 0 && !isCropped()

    // ------------------------------------------------------------------ save / revert
    private fun save() {
        if (isNeutral()) { if (existing?.copy != null) revert() else finish(); return }
        val dlg = android.app.AlertDialog.Builder(this).setMessage("Saving…").setCancelable(false).show()
        val m = item!!; val v = vals(); val lut = lutData; val lookName = look; val rot = rotation; val crop = overlay.crop.copyOf()
        worker.execute {
            val r = runCatching {
                val full = runCatching { decode(source, 8200) }.getOrElse { decode(original, 8200) }   // up to ~50MP
                val out = process(full, crop, rot, lut, v); if (out !== full) full.recycle()
                val tmp = java.io.File(cacheDir, "edit_${System.nanoTime()}.jpg")
                try {
                    tmp.outputStream().use { out.compress(Bitmap.CompressFormat.JPEG, 95, it) }
                    out.recycle()
                    copyExif(tmp)
                    // one copy per original: overwrite it if it still exists, otherwise make it
                    var copy = existing?.copy?.takeIf { c -> runCatching { contentResolver.openFileDescriptor(c, "r")?.close(); true }.getOrDefault(false) }
                    if (copy == null) {
                        val plain = m.name.substringBeforeLast('.').removePrefix("IMP_").replace(Regex("_edited$"), "").ifBlank { "IMG" }
                        val baseName = if (plain.startsWith(TripStore.tag(trip) + "_")) plain else TripStore.tag(trip) + "_" + plain
                        val taken = runCatching { contentResolver.query(original, arrayOf(MediaStore.MediaColumns.DATE_TAKEN), null, null, null)?.use { if (it.moveToFirst()) it.getLong(0) else 0L } }.getOrNull()?.takeIf { it > 0 } ?: m.taken
                        copy = store.newPhoto(trip, "image/jpeg", taken, "${baseName}_edited.jpg") ?: throw IllegalStateException("Couldn't create the copy")
                        try { contentResolver.openOutputStream(copy, "wt")!!.use { o -> tmp.inputStream().use { it.copyTo(o, 1 shl 20) } }; store.publish(copy) }
                        catch (t: Throwable) { store.discard(copy); throw t }
                    } else {
                        contentResolver.openOutputStream(copy, "wt")!!.use { o -> tmp.inputStream().use { it.copyTo(o, 1 shl 20) } }
                    }
                    store.saveEdit(original, EditState(copy, lookName, tools.map { it.value }, crop, rot, useRaw))
                } finally { tmp.delete() }
            }
            runOnUiThread {
                runCatching { dlg.dismiss() }
                r.onSuccess { changed = true; Toast.makeText(this, "Saved. The original is untouched; Edit → Revert brings it back.", Toast.LENGTH_LONG).show(); finish() }
                 .onFailure { Toast.makeText(this, "Couldn't save: ${it.message}", Toast.LENGTH_LONG).show() }
            }
        }
    }

    private fun revert() {
        val copy = existing?.copy
        worker.execute {
            copy?.let { runCatching { contentResolver.delete(it, null, null) } }
            store.clearEdit(original)
            runOnUiThread { changed = true; Toast.makeText(this, "Back to the original", Toast.LENGTH_SHORT).show(); finish() }
        }
    }

    /** Carries the original's camera settings, date and location over to the edited copy. */
    private fun copyExif(dest: java.io.File) = runCatching {
        val orig = runCatching { MediaStore.setRequireOriginal(original) }.getOrDefault(original)
        val src = runCatching { contentResolver.openInputStream(orig)!!.use { ExifInterface(it) } }
            .recoverCatching { contentResolver.openInputStream(original)!!.use { ExifInterface(it) } }.getOrThrow()
        val out = ExifInterface(dest.absolutePath)
        val tags = listOf(ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_OFFSET_TIME_ORIGINAL, ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL,
            ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, ExifInterface.TAG_FOCAL_LENGTH,
            ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, ExifInterface.TAG_EXPOSURE_BIAS_VALUE, ExifInterface.TAG_FLASH, ExifInterface.TAG_WHITE_BALANCE,
            ExifInterface.TAG_GPS_LATITUDE, ExifInterface.TAG_GPS_LATITUDE_REF, ExifInterface.TAG_GPS_LONGITUDE, ExifInterface.TAG_GPS_LONGITUDE_REF,
            ExifInterface.TAG_GPS_ALTITUDE, ExifInterface.TAG_GPS_ALTITUDE_REF, ExifInterface.TAG_GPS_TIMESTAMP, ExifInterface.TAG_GPS_DATESTAMP)
        for (t in tags) src.getAttribute(t)?.let { out.setAttribute(t, it) }
        out.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())   // pixels are already upright
        out.setAttribute(ExifInterface.TAG_SOFTWARE, "Trip Cam editor")
        out.saveAttributes()
    }
}
