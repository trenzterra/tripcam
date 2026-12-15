package com.trenzterra.tripcam

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.*
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.media.MediaRecorder
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import androidx.exifinterface.media.ExifInterface
import androidx.heifwriter.HeifWriter
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.*

class CameraController(
    private val ctx: Context,
    private val gl: GlRenderer,
    private val prefs: Prefs,
    private val store: TripStore,
    private val ui: Listener,
) : SensorEventListener {

    interface Listener {
        fun onStatus(text: String)
        fun onReadout(text: String)
        fun onTilt(deg: Float)
        fun onPhotoSaved(uri: Uri?, thumb: Bitmap?, error: String?)
        /** number of shots still being merged/saved */
        fun onProcessing(pending: Int)
        fun onRecording(on: Boolean, error: String? = null)
        /** problems that must stay visible until fixed (null clears) */
        fun onError(text: String?)
    }

    // --- shooting state set by the UI ---
    var mode = 'P'
    var ev = 0f
    var shutterNs = 4_000_000L
    var iso = 100
    var focus = 1f          // 0 = closest, 1 = infinity (manual focus)
    var zoom = 1f
    var video = false
    /** Photo style: 0 plain photo, 1 Retro (Leica-style look + grain, vignette, fade), 2 Film (Fujifilm-style look + fine grain). */
    @Volatile var style = 0
    var afMode = prefs.af   // 0 AF-S, 1 AF-C, 2 MF

    private val TAG = "TripCam"
    private val camThread = HandlerThread("cam").apply { start() }
    private val camHandler = Handler(camThread.looper)
    private val worker = Executors.newSingleThreadExecutor()
    private val manager = ctx.getSystemService(CameraManager::class.java)
    private val sensors = ctx.getSystemService(SensorManager::class.java)

    private lateinit var camId: String
    private lateinit var chars: CameraCharacteristics
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var bigLockFailed = false
    private var configGen = 0
    val location = LocationTracker(ctx)
    /** current look, applied to photos (the GL renderer applies it to preview + video) */
    @Volatile var lut: ByteArray? = null

    private var lastExp = 10_000_000L
    private var lastIso = 100
    private var capturing = false
    private val pending = java.util.concurrent.atomic.AtomicInteger(0)

    // video
    private var recorder: MediaRecorder? = null
    private var recUri: Uri? = null
    private var recPfd: ParcelFileDescriptor? = null
    var recording = false; private set
    private var lockU = 90.0
    private var recW = 3840; private var recH = 2160; private var fps = 30
    private var kLevel = 1f; private var k360 = 1f; private var kFull = 1f

    // orientation: direction of world-up in buffer coordinates (degrees, y-up)
    @Volatile private var theta = 90.0
    private var vx = 0.0; private var vy = 1.0

    private val sensorOrientation get() = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90

    val zoomRange: Range<Float> get() = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) ?: Range(1f, 1f)

    // ---------------------------------------------------------------- open / close
    @SuppressLint("MissingPermission")
    fun open() {
        camId = manager.cameraIdList.first { manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK }
        chars = manager.getCameraCharacteristics(camId)
        gl.onError = { ui.onError(it) }
        if (prefs.geotag == 1) location.start()
        sensors.getDefaultSensor(Sensor.TYPE_GRAVITY)?.let { sensors.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        gl.onFrame = { updateMatrices() }
        try {
            manager.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) { device = d; configure(); startWatchdog() }
                override fun onDisconnected(d: CameraDevice) { d.close(); if (device === d) device = null; ui.onError("Camera was taken by another app. Reopen Trip Cam.") }
                override fun onError(d: CameraDevice, e: Int) { d.close(); if (device === d) device = null; ui.onError("Camera error $e. Close other camera apps and reopen Trip Cam.") }
            }, camHandler)
        } catch (t: Throwable) { ui.onError("Could not open camera: ${t.message}") }
    }

    fun close() {
        if (recording) stopRecording()
        location.stop()
        camHandler.removeCallbacksAndMessages(WATCHDOG)
        sensors.unregisterListener(this)
        camHandler.post {
            abortCapture()
            runCatching { session?.close() }; session = null
            runCatching { device?.close() }; device = null
            runCatching { reader?.close() }; reader = null
        }
    }

    // ---------------------------------------------------------------- watchdog: keeps the viewfinder alive
    private val WATCHDOG = Any()
    private var lastFrames = -1L
    private var strikes = 0

    private fun startWatchdog() {
        camHandler.removeCallbacksAndMessages(WATCHDOG)
        lastFrames = -1; strikes = 0
        tick()
    }

    private fun tick() {
        camHandler.postAtTime({
            if (device == null) return@postAtTime
            val f = gl.frames
            if (f != lastFrames || capturing || session == null) {
                if (strikes > 0) ui.onError(null)
                strikes = 0
            } else {
                strikes++
                Log.w(TAG, "viewfinder stalled, strike $strikes")
                when (strikes) {
                    1, 2 -> startPreview()                 // re-send the preview request
                    3 -> configure()                       // rebuild the session
                    7 -> if (video && prefs.stab == 2 && !bigLockFailed) { bigLockFailed = true; configure() }
                         else ui.onError("The camera stopped sending pictures. Reopen Trip Cam.")
                }
            }
            lastFrames = f
            tick()
        }, WATCHDOG, android.os.SystemClock.uptimeMillis() + 1000)
    }

    /** (Re)builds the capture session for the current photo/video settings. */
    fun configure(): Boolean = camHandler.post {
        try { configureInner() } catch (t: Throwable) {
            Log.e(TAG, "configure", t)
            if (video && prefs.stab == 2 && !bigLockFailed) { bigLockFailed = true; configure() }
            else ui.onError("Camera setup failed: ${t.message}")
        }
    }

    private fun configureInner() {
        val d = device ?: return
        val gen = ++configGen
        val st = gl.surfaceTexture ?: return
        abortCapture()
        runCatching { session?.close() }; session = null
        runCatching { reader?.close() }; reader = null
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val priv = map.getOutputSizes(SurfaceTexture::class.java).toList()

        val src: Size
        if (!video) {
            src = priv.filter { abs(it.width * 3 - it.height * 4) < 8 && it.width <= 1920 }.maxByOrNull { it.width } ?: priv.first()
        } else {
            fps = if (prefs.video == 2 || prefs.video == 0) 60 else 30
            val (tw, th) = if (prefs.video == 0) 1920 to 1080 else 3840 to 2160
            recW = tw; recH = th
            fun ok(s: Size, f: Int) = map.getOutputMinFrameDuration(SurfaceTexture::class.java, s) <= 1_000_000_000L / f + 100_000
            val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: arrayOf()
            if (fpsRanges.none { it.upper >= fps }) fps = 30
            src = if (prefs.stab == 2 && !bigLockFailed) {
                // Horizon lock: biggest 4:3 stream that keeps up, so the level 16:9 crop can still feed a 4K file
                priv.filter { abs(it.width * 3 - it.height * 4) < 8 && it.width <= 4096 && ok(it, fps) }.maxByOrNull { it.width }
                    ?: priv.filter { it.width == tw && it.height == th }.firstOrNull() ?: priv.first()
            } else {
                priv.firstOrNull { it.width == tw && it.height == th && ok(it, fps) }
                    ?: priv.filter { abs(it.width * 9 - it.height * 16) < 8 && ok(it, fps) }.maxByOrNull { it.width } ?: priv.first()
            }
            val a = 16f / 9f
            kFull = GlRenderer.cropK(src.width, src.height, a, listOf(0.0))
            kLevel = GlRenderer.cropK(src.width, src.height, a, (-15..15).map { Math.toRadians(it.toDouble()) })
            k360 = GlRenderer.cropK(src.width, src.height, a, (0 until 360 step 3).map { Math.toRadians(it.toDouble()) })
        }
        st.setDefaultBufferSize(src.width, src.height)
        gl.srcW = src.width; gl.srcH = src.height
        val previewSurface = Surface(st).also { this.previewSurface = it }
        val outputs = mutableListOf(OutputConfiguration(previewSurface))
        if (!video) {
            // the normal full-size stream (12MP on the S25 Ultra: Samsung doesn't give apps more)
            val yuv = map.getOutputSizes(ImageFormat.YUV_420_888)
            val s = yuv.filter { abs(it.width * 3 - it.height * 4) < 8 }.maxByOrNull { it.width.toLong() * it.height } ?: yuv.first()
            val r = ImageReader.newInstance(s.width, s.height, ImageFormat.YUV_420_888, 10)
            reader = r
            outputs += OutputConfiguration(r.surface)
        }
        val cfg = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, { camHandler.post(it) },
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) { if (gen == configGen) { session = s; ui.onError(null); startPreview() } else s.close() }
                override fun onConfigureFailed(s: CameraCaptureSession) {
                    if (gen != configGen) return
                    if (video && prefs.stab == 2 && !bigLockFailed) { bigLockFailed = true; configure() }
                    else ui.onError("The camera refused this setup. Try another video or stabilisation setting.")
                }
            })
        ui.onStatus(statusText())
        d.createCaptureSession(cfg)
    }

    private fun statusText(): String = if (video) {
        val res = if (recW >= 3840) "4K" else "1080p"
        when (prefs.stab) {
            2 -> { val k = if (prefs.lockRange == 0) kLevel else k360
                "$res $fps · Horizon lock ${if (prefs.lockRange == 0) "±15°" else "360°"} · ≈${(k * 16 / 9).toInt()}×${k.toInt()} detail" }
            1 -> "$res $fps · Super Steady"
            else -> "$res $fps"
        }
    } else when (prefs.resolution) {
        0 -> "12MP · 4-frame merge"
        1 -> "24MP · from 12MP ×8"
        else -> "50MP · super-res from 12MP ×8"
    }

    // ---------------------------------------------------------------- preview request
    fun startPreview() = camHandler.post {
        val s = session ?: return@post
        runCatching {
            val b = s.device.createCaptureRequest(if (video) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(previewSurface ?: return@post)
            applyCommon(b, preview = true)
            s.setRepeatingRequest(b.build(), resultCb, camHandler)
        }.onFailure { Log.e(TAG, "preview", it) }
    }
    private var previewSurface: Surface? = null

    private val resultCb = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
            val e = res.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return
            val i = res.get(CaptureResult.SENSOR_SENSITIVITY) ?: return
            if (r.get(CaptureRequest.CONTROL_AE_MODE) != CaptureRequest.CONTROL_AE_MODE_OFF) { lastExp = e; lastIso = i }
            if (frameCount++ % 10 == 0) ui.onReadout("${shutterText(if (mode == 'S' || mode == 'M') shutterNs else e)} · ISO ${if (mode == 'M') iso else i} · ${fNumber()} · EV ${"%+.1f".format(ev)}")
        }
    }
    private var frameCount = 0

    fun fNumber() = when { zoom < 0.9f -> "f/1.9"; zoom < 2.5f -> "f/1.7"; zoom < 4.5f -> "f/2.4"; else -> "f/3.4" }

    private fun applyCommon(b: CaptureRequest.Builder, preview: Boolean) {
        b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom.coerceIn(zoomRange.lower, zoomRange.upper))
        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        val evStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: (1f / 3f)
        val evRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
        when (mode) {
            'P', 'A' -> {
                b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, (ev / evStep).roundToInt().coerceIn(evRange.lower, evRange.upper))
            }
            else -> {
                val (e, i) = manualExposure()
                var pe = e; var pi = i
                if (preview && pe > 66_000_000L) { pi = (pi * pe / 66_000_000.0).toInt(); pe = 66_000_000L }   // keep preview smooth
                b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, clampExp(pe))
                b.set(CaptureRequest.SENSOR_SENSITIVITY, clampIso(pi))
                b.set(CaptureRequest.SENSOR_FRAME_DURATION, max(clampExp(pe), 33_333_333L))
            }
        }
        when (afMode) {
            0 -> b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            1 -> b.set(CaptureRequest.CONTROL_AF_MODE, if (video) CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            else -> {
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                val minD = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, (1f - focus) * minD)
            }
        }
        afRegions?.let { b.set(CaptureRequest.CONTROL_AF_REGIONS, it); b.set(CaptureRequest.CONTROL_AE_REGIONS, it) }
        if (video) {
            val modes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: intArrayOf()
            val stabMode = when {
                prefs.stab == 0 -> CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
                modes.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION) -> CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
                modes.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON) -> CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
                else -> CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            }
            b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, stabMode)
            b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(fps, fps))
        }
    }

    /** exposure + ISO for S and M modes (and for the photo burst). */
    private fun manualExposure(): Pair<Long, Int> = when (mode) {
        'M' -> shutterNs to iso
        'S' -> shutterNs to (lastIso * lastExp.toDouble() / shutterNs * 2.0.pow(ev.toDouble())).roundToInt()
        else -> {
            var e = lastExp.toDouble(); var i = lastIso.toDouble()   // AE already applied the EV compensation
            if (e > 33_333_333) { i *= e / 33_333_333; e = 33_333_333.0 }   // handheld limit for bursts
            e.toLong() to i.roundToInt()
        }
    }

    private fun clampExp(e: Long): Long { val r = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)!!; return e.coerceIn(r.lower, r.upper) }
    private fun clampIso(i: Int): Int { val r = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)!!; return i.coerceIn(r.lower, r.upper) }

    // ---------------------------------------------------------------- focus
    private var afRegions: Array<MeteringRectangle>? = null

    /** x, y: tap position in the preview, 0..1 (screen portrait). */
    fun tapToFocus(x: Float, y: Float) = camHandler.post {
        val s = session ?: return@post
        val st = gl.surfaceTexture ?: return@post
        val a = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)!!
        val bx = y; val by = 1f - x       // portrait screen -> sensor (rotated 90°)
        val cx = (a.left + bx * a.width()).toInt(); val cy = (a.top + by * a.height()).toInt()
        val half = a.width() / 16
        val r = Rect(max(a.left, cx - half), max(a.top, cy - half), min(a.right - 1, cx + half), min(a.bottom - 1, cy + half))
        afRegions = arrayOf(MeteringRectangle(r, MeteringRectangle.METERING_WEIGHT_MAX - 1))
        if (afMode == 2) return@post
        runCatching {
            val b = s.device.createCaptureRequest(if (video) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(previewSurface ?: return@post)
            applyCommon(b, true)
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
            s.capture(b.build(), null, camHandler)
        }
        startPreview()
    }

    // ---------------------------------------------------------------- photo
    private var collected = ArrayList<Long>()
    private var captureMeta: IntArray? = null   // yRow, uvRow, uvPix, w, h

    private fun abortCapture() {
        if (!capturing) return
        reader?.setOnImageAvailableListener(null, null)
        if (collected.isNotEmpty()) Native.freeFrames(collected.toLongArray())
        collected = ArrayList(); capturing = false
    }

    fun takePhoto() = camHandler.post {
        val s = session ?: return@post
        val r = reader ?: return@post
        if (video) return@post
        if (capturing) return@post                                   // previous burst still being captured (< 1 s)
        if (pending.get() >= 2) { ui.onPhotoSaved(null, null, "Still saving the last photos, one moment…"); return@post }
        capturing = true
        val styleShot = style
        val trip = store.activeOrDefault()                           // the trip active when you pressed the shutter
        val n = if (prefs.resolution == 0) 4 else 8
        val hdr = prefs.hdr == 2 || (prefs.hdr == 1 && (mode == 'P' || mode == 'A'))
        var (exp, isoV) = manualExposure()
        if (hdr) { if (isoV > 100) isoV /= 2 else exp /= 2 }   // 1 EV under to protect highlights; tone map lifts shadows
        val orientation = snap(theta)
        val loc = if (prefs.geotag == 1) location.fresh() else null
        val gen = configGen
        collected = ArrayList()
        r.setOnImageAvailableListener({ rd ->
            val img = runCatching { rd.acquireNextImage() }.getOrNull() ?: return@setOnImageAvailableListener
            try {
                if (captureMeta == null || collected.isEmpty())
                    captureMeta = intArrayOf(img.planes[0].rowStride, img.planes[1].rowStride, img.planes[1].pixelStride, img.width, img.height)
                val h = Native.copyFrame(img.planes[0].buffer, img.planes[1].buffer, img.planes[2].buffer)
                if (h != 0L) collected += h
            } finally { img.close() }                             // buffer goes straight back to the camera
            if (collected.size == n) {
                rd.setOnImageAvailableListener(null, null)
                val handles = collected.toLongArray(); val meta = captureMeta!!
                collected = ArrayList(); capturing = false
                ui.onProcessing(pending.incrementAndGet())
                worker.execute { process(handles, meta, hdr, clampIso(isoV), exp, orientation, trip, loc, styleShot) }
            }
        }, camHandler)
        try {
            val reqs = (0 until n).map {
                s.device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(r.surface)
                    set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom.coerceIn(zoomRange.lower, zoomRange.upper))
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    set(CaptureRequest.SENSOR_EXPOSURE_TIME, clampExp(exp))
                    set(CaptureRequest.SENSOR_SENSITIVITY, clampIso(isoV))
                    if (afMode == 2) {
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                        set(CaptureRequest.LENS_FOCUS_DISTANCE, (1f - focus) * (chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f))
                    } else set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)   // hold focus for the burst
                    set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST)
                    set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_HIGH_QUALITY)
                }.build()
            }
            s.captureBurst(reqs, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureSequenceCompleted(ss: CameraCaptureSession, seq: Int, frame: Long) { startPreview() }
                override fun onCaptureSequenceAborted(ss: CameraCaptureSession, seq: Int) { startPreview() }
            }, camHandler)
            camHandler.postDelayed({
                if (capturing && gen == configGen) {
                    abortCapture()
                    ui.onPhotoSaved(null, null, "The camera didn't deliver the photo. Try again.")
                    startPreview()
                }
            }, 6000L + n * clampExp(exp) / 1_000_000L)
        } catch (t: Throwable) {
            abortCapture()
            ui.onPhotoSaved(null, null, "Capture failed: ${t.message}")
        }
    }

    private fun outSize(w: Int, h: Int): Pair<Int, Int> {
        fun forMp(mp: Double): Pair<Int, Int> { val sc = sqrt(mp * 1e6 / (w.toDouble() * h)); return ((w * sc).toInt() and 1.inv()) to ((h * sc).toInt() and 1.inv()) }
        return when (prefs.resolution) { 0 -> w to h; 1 -> forMp(24.0); else -> forMp(50.0) }
    }

    private fun process(handles: LongArray, meta: IntArray, hdr: Boolean, isoV: Int, exp: Long, orientation: Int, trip: String, loc: android.location.Location?, styleShot: Int = 0) {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
        var bmp: Bitmap? = null
        var freed = false
        try {
            val (ow, oh) = outSize(meta[3], meta[4])
            bmp = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888)
            freed = true    // mergeFrames frees the handles whatever happens
            val res = Native.mergeFrames(handles, meta[0], meta[1], meta[2], meta[3], meta[4], bmp, hdr, isoV, lut, LutStore.N)
            if (res < 0) throw IllegalStateException("merge error $res")
            if (styleShot != 0) {
                // film finish: grain scaled to resolution so it reads the same at 12/24/50MP
                val retro = styleShot == 1
                val grain = ((if (retro) RETRO_GRAIN else FILM_GRAIN) * kotlin.math.sqrt(ow * oh / 12_000_000f)).coerceAtMost(0.9f)
                Native.applyLook(bmp, null, 0, 0f, 0f, if (retro) 0.04f else 0f, 0f, if (retro) 0.05f else 0f,
                    if (retro) RETRO_FADE else 0f, grain, vignetteFor(styleShot), (System.nanoTime() and 0x7fffffff).toInt())
            }
            val uri = save(bmp, orientation, isoV, exp, trip, loc)
            val thumb = Bitmap.createScaledBitmap(bmp, 160, 160 * oh / ow, true)
            ui.onPhotoSaved(uri, thumb, null)
        } catch (t: Throwable) {
            Log.e(TAG, "process", t)
            if (!freed) runCatching { Native.freeFrames(handles) }
            ui.onPhotoSaved(null, null, "Photo not saved: ${t.message ?: t.javaClass.simpleName}")
        } finally {
            bmp?.recycle()
            ui.onProcessing(pending.decrementAndGet())
        }
    }

    /** orientation = output-up angle (0/90/180/270) -> rotation the viewer must apply. */
    private fun rotationFor(u: Int) = (u - 90 + 360) % 360

    private fun save(bmp: Bitmap, u: Int, isoV: Int, exp: Long, trip: String, loc: android.location.Location?): Uri {
        val heif = prefs.format == 1
        val uri = store.newPhoto(trip, if (heif) "image/heic" else "image/jpeg") ?: throw IllegalStateException("Could not create the photo file")
        val rot = rotationFor(u)
        try {
            if (heif) {
                ctx.contentResolver.openFileDescriptor(uri, "rw")!!.use { pfd ->
                    val w = HeifWriter.Builder(pfd.fileDescriptor, bmp.width, bmp.height, HeifWriter.INPUT_MODE_BITMAP)
                        .setQuality(92).setRotation(rot).build()
                    w.start(); w.addBitmap(bmp); w.stop(30_000); w.close()
                }
            } else {
                // encode to a temp file, add EXIF there (always reliable on a real file), then copy into the album
                val tmp = java.io.File(ctx.cacheDir, "shot_${System.nanoTime()}.jpg")
                try {
                    tmp.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
                    runCatching {
                        val ex = ExifInterface(tmp.absolutePath)
                        ex.setAttribute(ExifInterface.TAG_ORIENTATION, when (rot) {
                            90 -> ExifInterface.ORIENTATION_ROTATE_90; 180 -> ExifInterface.ORIENTATION_ROTATE_180
                            270 -> ExifInterface.ORIENTATION_ROTATE_270; else -> ExifInterface.ORIENTATION_NORMAL }.toString())
                        val now = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(System.currentTimeMillis())
                        ex.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, now)
                        ex.setAttribute(ExifInterface.TAG_DATETIME, now)
                        ex.setAttribute(ExifInterface.TAG_MAKE, android.os.Build.MANUFACTURER)
                        ex.setAttribute(ExifInterface.TAG_MODEL, android.os.Build.MODEL)
                        ex.setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, isoV.toString())
                        ex.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, (exp / 1e9).toString())
                        ex.setAttribute(ExifInterface.TAG_SOFTWARE, "Trip Cam")
                        ex.setAttribute(ExifInterface.TAG_F_NUMBER, fNumber().removePrefix("f/"))
                        chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()?.let {
                            ex.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, "${(it * 1000).toInt()}/1000")
                        }
                        ex.setAttribute(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, when { zoom < 0.9f -> "13"; zoom < 2.5f -> "23"; zoom < 4.5f -> "70"; else -> "115" })
                        loc?.let { ex.setGpsInfo(it) }
                        ex.saveAttributes()
                    }.onFailure { Log.w(TAG, "exif", it) }
                    ctx.contentResolver.openOutputStream(uri)!!.use { o -> tmp.inputStream().use { it.copyTo(o, 1 shl 20) } }
                } finally { tmp.delete() }
            }
            store.publish(uri)
            return uri
        } catch (t: Throwable) { store.discard(uri); throw t }
    }

    // ---------------------------------------------------------------- video
    fun startRecording() = camHandler.post {
        if (recording || !video || session == null) return@post
        try {
            val trip = store.activeOrDefault()
            val uri = store.newVideo(trip) ?: throw IllegalStateException("Could not create file")
            recUri = uri
            val pfd = ctx.contentResolver.openFileDescriptor(uri, "rw")!!; recPfd = pfd
            lockU = snap(theta).toDouble()
            val hint = rotationFor(lockU.toInt())
            val bitrate = when { recW >= 3840 && fps >= 60 -> 80_000_000; recW >= 3840 -> 56_000_000; fps >= 60 -> 28_000_000; else -> 18_000_000 }
            val r = MediaRecorder(ctx).apply {
                setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
                setVideoSource(MediaRecorder.VideoSource.SURFACE)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setOutputFile(pfd.fileDescriptor)
                setVideoEncoder(MediaRecorder.VideoEncoder.HEVC)
                setVideoSize(recW, recH)
                setVideoFrameRate(fps)
                setVideoEncodingBitRate(bitrate)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioEncodingBitRate(256_000)
                setAudioSamplingRate(48_000)
                setAudioChannels(2)
                setOrientationHint(hint)
                if (prefs.geotag == 1) location.fresh()?.let { setLocation(it.latitude.toFloat(), it.longitude.toFloat()) }
                prepare()
            }
            recorder = r
            recording = true
            updateMatrices()
            gl.setRecorder(r.surface, recW, recH)
            r.start()
            ui.onRecording(true)
        } catch (t: Throwable) {
            Log.e(TAG, "record", t)
            cleanupRecording(false)
            ui.onRecording(false, "Could not start recording: ${t.message}")
        }
    }

    fun stopRecording() = camHandler.post {
        if (!recording) return@post
        gl.setRecorder(null, 0, 0)
        val ok = runCatching { recorder?.stop() }.isSuccess
        cleanupRecording(ok)
        ui.onRecording(false, if (ok) null else "Recording too short, discarded")
    }

    private fun cleanupRecording(ok: Boolean) {
        runCatching { recorder?.release() }; recorder = null
        runCatching { recPfd?.close() }; recPfd = null
        recUri?.let { if (ok) store.publish(it) else store.discard(it) }; recUri = null
        recording = false
    }

    // ---------------------------------------------------------------- orientation + matrices
    private fun snap(t: Double): Int = (((t / 90.0).roundToInt() * 90) % 360 + 360) % 360

    private fun wrap(d: Double): Double { var x = d % 360; if (x > 180) x -= 360; if (x <= -180) x += 360; return x }

    fun updateMatrices() {
        val t = theta
        if (!video) {
            val a = gl.srcW.toFloat() / gl.srcH
            val k = GlRenderer.cropK(gl.srcW, gl.srcH, a, listOf(0.0))
            gl.prevM = GlRenderer.matrix(0.0, a, k, Math.toRadians(sensorOrientation.toDouble()))
            gl.prevAspect = if (sensorOrientation % 180 == 0) a else 1f / a
            return
        }
        val u = if (recording) lockU else snap(t).toDouble()
        val hint = rotationFor(u.toInt()).toDouble()
        val a = 16f / 9f
        var beta = 0.0; var k = kFull
        if (prefs.stab == 2) {
            if (prefs.lockRange == 0) { beta = wrap(t - u).coerceIn(-15.0, 15.0); k = kLevel } else { beta = wrap(t - u); k = k360 }
        }
        val br = Math.toRadians(beta)
        gl.recM = GlRenderer.matrix(br, a, k, 0.0)
        gl.prevM = GlRenderer.matrix(br, a, k, Math.toRadians(hint))
        gl.prevAspect = if (hint.toInt() % 180 == 0) a else 1f / a
    }

    override fun onSensorChanged(e: SensorEvent) {
        val gx = e.values[0].toDouble(); val gy = e.values[1].toDouble()
        if (hypot(gx, gy) < 2.0) return          // phone lying flat: keep last angle
        // world-up in buffer coordinates = device-up angle rotated by the sensor orientation
        val raw = atan2(gy, gx) + Math.toRadians((if (::chars.isInitialized) sensorOrientation else 90).toDouble())
        vx += 0.25 * (cos(raw) - vx); vy += 0.25 * (sin(raw) - vy)
        theta = Math.toDegrees(atan2(vy, vx))
        ui.onTilt(wrap(theta - snap(theta)).toFloat())
    }

    override fun onAccuracyChanged(s: Sensor?, a: Int) {}

    companion object {
        const val RETRO_GRAIN = 0.35f; const val RETRO_VIGNETTE = 0.55f; const val RETRO_FADE = 0.2f
        const val FILM_GRAIN = 0.18f        // fine, "weak" grain like the camera's grain effect
        fun vignetteFor(style: Int) = when (style) { 1 -> RETRO_VIGNETTE; 2 -> 0.15f; else -> 0f }
        fun shutterText(ns: Long): String = if (ns >= 500_000_000) "%.1fs".format(ns / 1e9) else "1/${(1e9 / ns).roundToInt()}"
    }
}
