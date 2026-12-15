package com.trenzterra.tripcam

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.view.*
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.trenzterra.tripcam.Ui.dp
import com.trenzterra.tripcam.Ui.lp
import com.trenzterra.tripcam.Ui.pad

class CameraActivity : AppCompatActivity(), CameraController.Listener {
    private lateinit var prefs: Prefs
    private lateinit var store: TripStore
    private lateinit var luts: LutStore
    private lateinit var errorText: TextView
    private val gl = GlRenderer()
    private lateinit var cam: CameraController
    private var glReady = false
    private var opened = false
    private var isResumed = false

    private lateinit var tripChip: TextView
    private lateinit var topButtons: LinearLayout
    private lateinit var surface: SurfaceView
    private lateinit var overlay: GridOverlay
    private lateinit var badge: TextView
    private lateinit var readout: TextView
    private lateinit var busyView: ProgressBar
    private lateinit var recDot: TextView
    private lateinit var modePanel: FrameLayout
    private lateinit var lensRow: LinearLayout
    private lateinit var pvRow: LinearLayout
    private lateinit var pasmRow: LinearLayout
    private lateinit var thumb: ImageView
    private lateinit var shutter: View
    private lateinit var shutterInner: View

    private val SHUTTERS = longArrayOf(250_000, 1_000_000, 2_000_000, 4_000_000, 8_000_000, 16_666_667, 33_333_333, 66_666_667, 125_000_000, 250_000_000, 500_000_000, 1_000_000_000)
    private val ISOS = intArrayOf(50, 100, 200, 400, 800, 1600, 3200)

    private val cubePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        Thread {
            val r = runCatching { luts.import(uri) }
            runOnUiThread {
                r.onSuccess { applyLut(it); Toast.makeText(this, "Added look: $it", Toast.LENGTH_SHORT).show() }
                 .onFailure { Toast.makeText(this, "Couldn't import: ${it.message}", Toast.LENGTH_LONG).show() }
            }
        }.start()
    }

    private fun curLook() = luts.selectedFor(cam.style)

    private fun applyLut(name: String) {
        luts.select(cam.style, name)
        gl.vignette = CameraController.vignetteFor(cam.style)
        Thread {
            val data = luts.load(name)
            cam.lut = data
            gl.setLut(data, LutStore.N)
            runOnUiThread { refreshControls() }
        }.start()
    }

    private fun chooseLut() {
        val names = if (cam.style == 2) LutStore.FILM_LOOKS + (luts.names() - LutStore.FILM_LOOKS.toSet()) else luts.names()
        val items = names.map { if (it == curLook()) "✓  $it" else "     $it" } + listOf("＋  Import .cube file…") +
            (if (luts.imported().isNotEmpty()) listOf("－  Remove an imported look…") else emptyList())
        android.app.AlertDialog.Builder(this).setTitle(when (cam.style) { 1 -> "Retro look"; 2 -> "Film simulation"; else -> "Look (LUT)" }).setItems(items.toTypedArray()) { _, i ->
            when {
                i < names.size -> applyLut(names[i])
                i == names.size -> cubePicker.launch(arrayOf("*/*"))
                else -> {
                    val imp = luts.imported()
                    android.app.AlertDialog.Builder(this).setTitle("Remove look").setItems(imp.toTypedArray()) { _, j ->
                        luts.delete(imp[j]); applyLut(curLook())
                    }.show()
                }
            }
        }.show()
    }

    // ---- Samsung Camera hand-off: real 50MP/200MP (and Expert RAW 24MP) shots, sorted into the trip afterwards
    private var pendingMove: List<Uri> = emptyList()
    private var pendingTrip = ""
    private val writeRequest = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
        if (res.resultCode == RESULT_OK) {
            val uris = pendingMove; val trip = pendingTrip
            Thread {
                val n = store.moveInto(trip, uris)
                runOnUiThread { Toast.makeText(this, "Moved $n into $trip", Toast.LENGTH_SHORT).show(); onResumeThumb() }
            }.start()
        }
    }

    private fun openSamsungCamera() {
        val pm = packageManager
        val intent = listOf("com.sec.android.app.camera", "com.samsung.android.app.galaxyraw")
            .firstNotNullOfOrNull { pm.getLaunchIntentForPackage(it) }
        if (intent == null) { Toast.makeText(this, "Samsung Camera not found", Toast.LENGTH_SHORT).show(); return }
        getSharedPreferences("settings", MODE_PRIVATE).edit().putLong("handoff", System.currentTimeMillis()).apply()
        Toast.makeText(this, "Set 50MP or 200MP in Samsung Camera. Shots will appear in ${store.activeOrDefault()}.", Toast.LENGTH_LONG).show()
        startActivity(intent)
    }

    private fun collectHandoff() {
        val sp = getSharedPreferences("settings", MODE_PRIVATE)
        val since = sp.getLong("handoff", 0L)
        if (since == 0L) return
        sp.edit().remove("handoff").apply()
        if (prefs.collect == 1) return      // collecting is on: they already show up in the trip
        val trip = store.activeOrDefault()
        Thread {
            val found = runCatching { store.externalSince(since) }.getOrDefault(emptyList())
            if (found.isEmpty()) return@Thread
            runOnUiThread {
                android.app.AlertDialog.Builder(this)
                    .setTitle("Add ${found.size} Samsung Camera ${if (found.size == 1) "shot" else "shots"} to $trip?")
                    .setMessage("They'll be moved into the trip album (no duplicate copies).")
                    .setPositiveButton("Move") { _, _ ->
                        pendingMove = found; pendingTrip = trip
                        val pi = android.provider.MediaStore.createWriteRequest(contentResolver, found)
                        writeRequest.launch(androidx.activity.result.IntentSenderRequest.Builder(pi.intentSender).build())
                    }
                    .setNegativeButton("Leave in Camera", null).show()
            }
        }.start()
    }

    private val perms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { maybeOpen(); if (prefs.geotag == 1 && opened) cam.location.start() }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = Prefs(this); store = TripStore(this); luts = LutStore(this)
        cam = CameraController(this, gl, prefs, store, this)
        if (prefs.startScreen == 1 && intent?.action == Intent.ACTION_MAIN && !intent.getBooleanExtra("camera", false) && b == null) {
            startActivity(Intent(this, TripsActivity::class.java)); finish(); return
        }
        buildUi()
        gl.init { runOnUiThread { glReady = true; maybeOpen() } }
        val need = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.ACCESS_MEDIA_LOCATION) +
            (if (prefs.geotag == 1) arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION) else emptyArray())
        if (need.any { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) perms.launch(need)
    }

    override fun onResume() {
        super.onResume()
        isResumed = true
        cam.afMode = prefs.af
        overlay.gridMode = prefs.grid
        cam.style = if (cam.video) 0 else prefs.retro
        applyLut(curLook())
        tripChip.text = "  " + store.activeOrDefault() + "  ▾"
        refreshControls()
        maybeOpen()
        collectHandoff()
        onResumeThumb()
    }

    private fun onResumeThumb() {
        val trip = store.activeOrDefault()
        Thread {
            val last = runCatching { store.media(trip).firstOrNull() }.getOrNull()
            val bmp = last?.let { runCatching { contentResolver.loadThumbnail(it.uri, android.util.Size(160, 160), null) }.getOrNull() }
            runOnUiThread { thumb.setImageBitmap(bmp) }
        }.start()
    }

    override fun onPause() {
        super.onPause()
        isResumed = false
        if (opened) { cam.close(); opened = false }
    }

    override fun onDestroy() { super.onDestroy(); gl.release() }

    private fun maybeOpen() {
        // (the lifecycle only reports RESUMED after onResume returns, so track it ourselves)
        if (opened || !glReady || !isResumed) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        opened = true
        cam.open()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) { if (event?.repeatCount == 0) shoot(); return true }
        return super.onKeyDown(keyCode, event)
    }

    // ------------------------------------------------------------------ UI
    private fun buildUi() {
        val root = Ui.col(this).apply { setBackgroundColor(Ui.BG) }

        // top bar
        val top = Ui.row(this, 6).apply { setPadding(dp(10), dp(8), dp(10), dp(8)) }
        tripChip = Ui.text(this, "", 14f, Ui.TEXT, true).apply {
            background = Ui.round(this@CameraActivity, Ui.SURFACE, 22); gravity = Gravity.CENTER_VERTICAL
            minHeight = dp(44); setPadding(dp(10), 0, dp(10), 0); maxLines = 1
            setOnClickListener { startActivity(Intent(this@CameraActivity, TripsActivity::class.java)) }
        }
        top.addView(tripChip, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        topButtons = Ui.row(this, 6)
        top.addView(topButtons, lp(ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(top, lp())

        // preview
        val pv = FrameLayout(this)
        surface = SurfaceView(this)
        surface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) {}
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) { gl.setPreview(h.surface, w, hh) }
            override fun surfaceDestroyed(h: SurfaceHolder) { gl.setPreview(null, 0, 0) }
        })
        pv.addView(surface)
        overlay = GridOverlay(this)
        pv.addView(overlay)
        badge = Ui.text(this, "", 11f, Ui.TEXT, true).apply { background = Ui.round(this@CameraActivity, 0x99000000.toInt(), 6); setPadding(dp(8), dp(4), dp(8), dp(4)) }
        pv.addView(badge, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(dp(12), dp(12), 0, 0) })
        errorText = Ui.text(this, "", 12f, Ui.TEXT, true).apply {
            visibility = View.GONE; background = Ui.round(this@CameraActivity, 0xE6B3261E.toInt(), 8); setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        pv.addView(errorText, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_VERTICAL).apply { setMargins(dp(24), 0, dp(24), 0) })
        recDot = Ui.text(this, "● REC", 12f, Ui.RED, true).apply { visibility = View.GONE; background = Ui.round(this@CameraActivity, 0x99000000.toInt(), 6); setPadding(dp(8), dp(4), dp(8), dp(4)) }
        pv.addView(recDot, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { setMargins(0, dp(12), dp(12), 0) })
        busyView = ProgressBar(this).apply { visibility = View.GONE }
        pv.addView(busyView, FrameLayout.LayoutParams(dp(36), dp(36), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(44), dp(12), 0) })
        readout = Ui.text(this, "", 12f, Ui.TEXT, true).apply { background = Ui.round(this@CameraActivity, 0x99000000.toInt(), 6); setPadding(dp(10), dp(4), dp(10), dp(4)) }
        pv.addView(readout, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(10) })
        overlay.setOnTouchListener { v, e ->
            if (e.action == MotionEvent.ACTION_UP) {
                overlay.showFocus(e.x, e.y)
                cam.tapToFocus(e.x / v.width, e.y / v.height)
            }
            true
        }
        root.addView(pv, lp(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // controls
        val controls = Ui.col(this, 10).apply { setPadding(dp(16), dp(12), dp(16), dp(18)) }
        modePanel = FrameLayout(this)
        controls.addView(modePanel, lp(ViewGroup.LayoutParams.MATCH_PARENT, dp(64)))
        lensRow = Ui.row(this, 8).apply { gravity = Gravity.CENTER }
        controls.addView(lensRow, lp())
        pvRow = Ui.row(this, 16).apply { gravity = Gravity.CENTER }
        controls.addView(pvRow, lp())
        pasmRow = Ui.row(this).apply { background = Ui.round(this@CameraActivity, Ui.SURFACE, 14); setPadding(dp(4), dp(4), dp(4), dp(4)) }
        controls.addView(pasmRow, lp())

        val bottom = Ui.row(this).apply { setPadding(dp(12), 0, dp(12), 0) }
        thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP; background = Ui.round(this@CameraActivity, Ui.SURFACE2, 10, 2, Ui.TEXT)
            clipToOutline = true; contentDescription = "Open trip album"
            setOnClickListener { startActivity(Intent(this@CameraActivity, TripActivity::class.java).putExtra("trip", store.activeOrDefault())) }
        }
        bottom.addView(thumb, lp(dp(52), dp(52)))
        bottom.addView(View(this), lp(0, 1, 1f))
        val sh = FrameLayout(this).apply {
            background = Ui.round(this@CameraActivity, Ui.BG, 40, 4, Ui.TEXT); contentDescription = "Shutter"
            setOnClickListener { shoot() }
        }
        shutterInner = View(this)
        sh.addView(shutterInner, FrameLayout.LayoutParams(dp(62), dp(62), Gravity.CENTER))
        shutter = sh
        bottom.addView(sh, lp(dp(80), dp(80)))
        bottom.addView(View(this), lp(0, 1, 1f))
        val settings = Ui.text(this, "⚙", 22f, Ui.TEXT).apply {
            gravity = Gravity.CENTER; background = Ui.round(this@CameraActivity, Ui.SURFACE, 26); contentDescription = "Settings"
            setOnClickListener { startActivity(Intent(this@CameraActivity, SettingsActivity::class.java)) }
        }
        bottom.addView(settings, lp(dp(52), dp(52)))
        controls.addView(bottom, lp())
        root.addView(controls, lp())
        setContentView(root)
        refreshControls()
    }

    private fun refreshControls() {
        if (!::topButtons.isInitialized) return
        // top bar buttons
        topButtons.removeAllViews()
        fun topBtn(label: String, on: Boolean, desc: String, click: () -> Unit) =
            Ui.pill(this, label, on, 44, 22, 12f, click).apply { minWidth = dp(48); contentDescription = desc; if (!on) background = Ui.round(this@CameraActivity, Ui.SURFACE, 22) }
        if (cam.video) {
            val names = listOf("Std", "Steady", "Lock")
            topButtons.addView(topBtn(names[prefs.stab], prefs.stab > 0, "Stabilisation") {
                if (cam.recording) return@topBtn
                prefs.set(Prefs.STAB, (prefs.stab + 1) % 3); cam.configure(); refreshControls()
            })
        } else {
            topButtons.addView(topBtn("HDR", prefs.hdr > 0, "HDR") { prefs.set(Prefs.HDR, if (prefs.hdr > 0) 0 else 1); refreshControls() })
        }
        topButtons.addView(topBtn(listOf("Grid", "Grid", "Level")[prefs.grid], prefs.grid > 0, "Grid lines") {
            prefs.set(Prefs.GRID, (prefs.grid + 1) % 3); overlay.gridMode = prefs.grid; refreshControls()
        })
        val look = curLook()
        topButtons.addView(topBtn(if (look == LutStore.NATURAL) "LUT" else look.take(6), look != LutStore.NATURAL, "Look (LUT)") { chooseLut() })
        topButtons.addView(topBtn(listOf("AF-S", "AF-C", "MF")[cam.afMode], true, "Focus mode") {
            cam.afMode = (cam.afMode + 1) % 3; prefs.set(Prefs.AF, cam.afMode); cam.startPreview(); refreshControls()
        })

        // lens row
        lensRow.removeAllViews()
        val lenses = listOf(0.6f to "f/1.9", 1f to "f/1.7", 3f to "f/2.4", 5f to "f/3.4")
        val range = if (opened) runCatching { cam.zoomRange }.getOrNull() else null
        for ((z, f) in lenses) {
            if (range != null && (z < range.lower - 0.01f || z > range.upper + 0.01f)) continue
            val label = if (cam.mode == 'A') f else (if (z < 1) "0.6×" else "${z.toInt()}×")
            val sel = kotlin.math.abs(cam.zoom - z) < 0.01f
            lensRow.addView(Ui.pill(this, label, sel, 36, 18, 12f) {
                cam.zoom = z
                cam.startPreview()
                refreshControls()
            }.apply { if (!sel) background = Ui.round(this@CameraActivity, Ui.SURFACE, 18) }, lp(dp(54), dp(36)))
        }

        // photo / video
        pvRow.removeAllViews()
        pvRow.addView(Ui.text(this, "50MP ↗", 13f, Ui.MUTED, true).apply {
            letterSpacing = 0.08f; setPadding(dp(4), dp(4), dp(4), dp(4)); contentDescription = "Shoot 50MP in Samsung Camera"
            setOnClickListener { if (!cam.recording) openSamsungCamera() }
        })
        // PHOTO / RETRO (Leica-style) / FILM (Fujifilm-style) / VIDEO
        for ((label, m) in listOf("PHOTO" to 0, "RETRO" to 1, "FILM" to 2, "VIDEO" to 3)) {
            val cur = if (cam.video) 3 else cam.style
            pvRow.addView(Ui.text(this, label, 13f, if (cur == m) Ui.ACCENT else Ui.MUTED, true).apply {
                letterSpacing = 0.08f; setPadding(dp(4), dp(4), dp(4), dp(4))
                if (m == 1) contentDescription = "Retro: classic rangefinder look with grain and vignette"
                if (m == 2) contentDescription = "Film: film simulations with fine grain"
                setOnClickListener {
                    if (cur == m || cam.recording) return@setOnClickListener
                    val wasVideo = cam.video
                    cam.video = m == 3; cam.style = if (m == 3) 0 else m
                    if (m != 3) prefs.set(Prefs.RETRO, m)
                    applyLut(curLook())
                    if (wasVideo != cam.video) cam.configure()
                    refreshControls()
                }
            })
        }

        // PASM
        pasmRow.removeAllViews()
        for ((k, name) in listOf('P' to "Program", 'A' to "Aperture priority", 'S' to "Shutter priority", 'M' to "Manual")) {
            pasmRow.addView(Ui.pill(this, k.toString(), cam.mode == k, 40, 10, 16f) {
                cam.mode = k; cam.startPreview(); refreshControls()
            }.apply { contentDescription = name }, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        buildModePanel()

        // shutter look
        shutterInner.background = if (cam.video) Ui.round(this, Ui.RED, if (cam.recording) 8 else 31) else Ui.round(this, Ui.TEXT, 31)
        val lp = shutterInner.layoutParams as FrameLayout.LayoutParams
        lp.width = dp(if (cam.recording) 32 else 62); lp.height = lp.width; shutterInner.layoutParams = lp
    }

    private fun seek(label: String, max: Int, value: Int, onChange: (Int) -> Unit): LinearLayout {
        val col = Ui.col(this)
        val t = Ui.text(this, label, 11f, Ui.MUTED)
        col.addView(t)
        col.addView(SeekBar(this).apply {
            this.max = max; progress = value
            progressTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT)
            thumbTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) { if (fromUser) { onChange(p); t.text = labelFor(label, p) } }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        })
        return col
    }

    private fun labelFor(label: String, p: Int): String = when {
        label.startsWith("EV") -> "EV %+.1f".format((p - 10) * 0.3f)
        label.startsWith("ISO") -> "ISO ${ISOS[p]}"
        label.startsWith("Shutter") -> "Shutter ${CameraController.shutterText(SHUTTERS[p])}"
        else -> "Focus " + if (p >= 10) "∞" else "%.1fm".format(0.1f + p * 0.3f)
    }

    private fun buildModePanel() {
        modePanel.removeAllViews()
        val shutters = if (cam.video) SHUTTERS.filter { it <= 33_333_333 } else SHUTTERS.toList()
        when (cam.mode) {
            'P' -> modePanel.addView(seek("EV %+.1f · Program, auto exposure".format(cam.ev), 20, ((cam.ev / 0.3f) + 10).toInt()) {
                cam.ev = (it - 10) * 0.3f; cam.startPreview() })
            'A' -> modePanel.addView(Ui.text(this, "Aperture priority. Each lens has a fixed aperture, so pick a lens below. Now ${cam.fNumber()}. Shutter and ISO auto.", 12f, Ui.MUTED))
            'S' -> {
                val r = Ui.row(this, 6)
                for (ns in listOf(1_000_000L, 4_000_000L, 16_666_667L, 66_666_667L, 500_000_000L).filter { it in shutters }) {
                    r.addView(Ui.pill(this, CameraController.shutterText(ns), cam.shutterNs == ns, 36, 8, 12f) {
                        cam.shutterNs = ns; cam.startPreview(); buildModePanel()
                    }.apply { if (cam.shutterNs != ns) background = Ui.round(this@CameraActivity, Ui.SURFACE2, 8) }, lp(0, dp(36), 1f))
                }
                modePanel.addView(Ui.col(this, 6).apply { addView(Ui.text(this@CameraActivity, "Shutter priority · ISO auto", 12f, Ui.MUTED)); addView(r) })
            }
            'M' -> {
                val r = Ui.row(this, 10)
                val shIdx = shutters.indexOfFirst { it >= cam.shutterNs }.let { if (it < 0) shutters.lastIndex else it }
                r.addView(seek(labelFor("ISO", ISOS.indexOfFirst { it >= cam.iso }.coerceAtLeast(0)), ISOS.lastIndex, ISOS.indexOfFirst { it >= cam.iso }.coerceAtLeast(0)) {
                    cam.iso = ISOS[it]; cam.startPreview() }, lp(0, -2, 1f))
                r.addView(seek("Shutter ${CameraController.shutterText(shutters[shIdx])}", shutters.lastIndex, shIdx) {
                    cam.shutterNs = shutters[it]; cam.startPreview() }, lp(0, -2, 1f))
                r.addView(seek(labelFor("Focus", (cam.focus * 10).toInt()), 10, (cam.focus * 10).toInt()) {
                    cam.focus = it / 10f; cam.afMode = 2; prefs.set(Prefs.AF, 2); cam.startPreview() }, lp(0, -2, 1f))
                modePanel.addView(r)
            }
        }
    }

    private fun shoot() {
        if (cam.video) { if (cam.recording) cam.stopRecording() else cam.startRecording() }
        else { shutter.animate().scaleX(0.9f).scaleY(0.9f).setDuration(80).withEndAction { shutter.animate().scaleX(1f).scaleY(1f).setDuration(80) }; cam.takePhoto() }
    }

    private fun updatePictureRect() {
        val w = overlay.width.toFloat(); val h = overlay.height.toFloat()
        if (w <= 0) return
        val a = gl.prevAspect
        val r = if (a > w / h) { val ph = w / a; RectF(0f, (h - ph) / 2, w, (h + ph) / 2) } else { val pw = h * a; RectF((w - pw) / 2, 0f, (w + pw) / 2, h) }
        if (r != overlay.picture) overlay.picture = r
    }

    // ------------------------------------------------------------------ controller callbacks
    override fun onStatus(text: String) = runOnUiThread { badge.text = text }
    override fun onError(text: String?) = runOnUiThread {
        errorText.text = text ?: ""; errorText.visibility = if (text == null) View.GONE else View.VISIBLE
    }
    override fun onReadout(text: String) = runOnUiThread { readout.text = text }
    override fun onTilt(deg: Float) = runOnUiThread { overlay.tilt = deg; updatePictureRect() }
    override fun onProcessing(pending: Int) = runOnUiThread { busyView.visibility = if (pending > 0) View.VISIBLE else View.GONE }
    override fun onPhotoSaved(uri: Uri?, thumb: Bitmap?, error: String?) = runOnUiThread {
        if (thumb != null) this.thumb.setImageBitmap(thumb)
        if (error != null) Toast.makeText(this, error, Toast.LENGTH_LONG).show()
    }
    override fun onRecording(on: Boolean, error: String?) = runOnUiThread {
        recDot.visibility = if (on) View.VISIBLE else View.GONE
        if (error != null) Toast.makeText(this, error, Toast.LENGTH_LONG).show()
        refreshControls()
    }
}
