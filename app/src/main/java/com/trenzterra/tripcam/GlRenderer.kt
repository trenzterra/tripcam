package com.trenzterra.tripcam

import android.graphics.SurfaceTexture
import android.opengl.*
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Camera frames -> OES texture -> (optional LUT) -> preview and, while recording, the encoder surface.
 * Every draw is "rotate by beta, crop a window of k source pixels high", which gives us
 * Horizon lock, standard recording and the photo preview from one code path.
 */
class GlRenderer {
    private val thread = HandlerThread("gl").apply { start() }
    val handler = Handler(thread.looper)

    private var display = EGL14.EGL_NO_DISPLAY
    private var context = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var pbuffer = EGL14.EGL_NO_SURFACE
    private var prevSurf = EGL14.EGL_NO_SURFACE
    private var recSurf = EGL14.EGL_NO_SURFACE
    private var prevW = 0; private var prevH = 0
    private var recW = 0; private var recH = 0
    private var program = 0
    private var tex = 0
    private var lutTex = 0
    private var lutN = 0
    var surfaceTexture: SurfaceTexture? = null; private set
    private val stm = FloatArray(16)

    @Volatile var srcW = 1920; @Volatile var srcH = 1440
    /** column-major 2x2: output NDC -> source pixel offset */
    @Volatile var recM = floatArrayOf(1f, 0f, 0f, 1f)
    @Volatile var prevM = floatArrayOf(1f, 0f, 0f, 1f)
    /** aspect (w/h) of the preview picture as it should appear on screen */
    @Volatile var prevAspect = 3f / 4f
    /** Retro mode: darken the corners of the preview like the saved photo (0 = off). */
    @Volatile var vignette = 0f
    @Volatile var frames = 0L; private set
    var onFrame: (() -> Unit)? = null
    var onError: ((String) -> Unit)? = null

    private val quad = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        .put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)).apply { position(0) }

    private fun fail(msg: String) { Log.e("TripCamGL", msg); onError?.invoke("Display: $msg") }

    private fun chooseConfig(vararg extra: Int): EGLConfig? {
        val base = intArrayOf(EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT) + extra + intArrayOf(EGL14.EGL_NONE)
        val cfgs = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
        return if (EGL14.eglChooseConfig(display, base, 0, cfgs, 0, 1, n, 0) && n[0] > 0) cfgs[0] else null
    }

    /** Makes the context current without a visible surface (surfaceless, or a 1x1 pbuffer). */
    private fun makeIdleCurrent(): Boolean {
        if (pbuffer != EGL14.EGL_NO_SURFACE) return EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
        return EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, context)
    }

    fun init(onReady: (SurfaceTexture) -> Unit) = handler.post {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val v = IntArray(2); EGL14.eglInitialize(display, v, 0, v, 1)
        val RECORDABLE = 0x3142
        config = chooseConfig(RECORDABLE, 1) ?: chooseConfig()
        if (config == null) { fail("no EGL config"); return@post }
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        if (context == EGL14.EGL_NO_CONTEXT) { fail("no EGL context"); return@post }
        if (!EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, context)) {
            // no surfaceless support: fall back to a tiny pbuffer
            pbuffer = EGL14.eglCreatePbufferSurface(display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
            if (!makeIdleCurrent()) { fail("could not make GL current"); return@post }
        }
        program = buildProgram()
        val t = IntArray(2); GLES20.glGenTextures(2, t, 0); tex = t[0]; lutTex = t[1]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        val st = SurfaceTexture(tex)
        st.setOnFrameAvailableListener({ runCatching { draw() }.onFailure { fail(it.message ?: "draw failed") } }, handler)
        surfaceTexture = st
        onReady(st)
    }

    /** lut: N*N*N*3 bytes in .cube order (red fastest), or null for no look. */
    fun setLut(lut: ByteArray?, n: Int) = handler.post {
        if (lut == null) { lutN = 0; return@post }
        // lay the cube out as N slices (one per blue level) side by side: width N*N, height N (green)
        val buf = ByteBuffer.allocateDirect(n * n * n * 3)
        for (g in 0 until n) for (b in 0 until n) for (r in 0 until n) {
            val i = ((b * n + g) * n + r) * 3
            buf.put(lut[i]); buf.put(lut[i + 1]); buf.put(lut[i + 2])
        }
        buf.position(0)
        makeIdleCurrent()
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTex)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGB, n * n, n, 0, GLES20.GL_RGB, GLES20.GL_UNSIGNED_BYTE, buf)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        lutN = n
    }

    fun setPreview(surface: Surface?, w: Int, h: Int) {
        val lock = Object(); var done = false
        handler.post {
            runCatching { setPreviewInner(surface, w, h) }
            synchronized(lock) { done = true; lock.notifyAll() }
        }
        synchronized(lock) { if (!done) lock.wait(1000) }
    }

    private fun setPreviewInner(surface: Surface?, w: Int, h: Int) {
        if (prevSurf != EGL14.EGL_NO_SURFACE) { makeIdleCurrent(); EGL14.eglDestroySurface(display, prevSurf) }
        prevSurf = EGL14.EGL_NO_SURFACE
        if (surface != null && surface.isValid && config != null) {
            prevSurf = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
            if (prevSurf == EGL14.EGL_NO_SURFACE) fail("preview surface error 0x${Integer.toHexString(EGL14.eglGetError())}")
            prevW = w; prevH = h
        }
    }

    /** Blocks until the encoder surface is attached/detached so recording starts/stops cleanly. */
    fun setRecorder(surface: Surface?, w: Int, h: Int) {
        val lock = Object()
        var done = false
        handler.post {
            if (recSurf != EGL14.EGL_NO_SURFACE) { makeIdleCurrent(); EGL14.eglDestroySurface(display, recSurf) }
            recSurf = EGL14.EGL_NO_SURFACE
            if (surface != null) {
                recSurf = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
                if (recSurf == EGL14.EGL_NO_SURFACE) fail("encoder surface error 0x${Integer.toHexString(EGL14.eglGetError())}")
                recW = w; recH = h
            }
            synchronized(lock) { done = true; lock.notifyAll() }
        }
        synchronized(lock) { while (!done) lock.wait(2000) }
    }

    private fun draw() {
        val st = surfaceTexture ?: return
        if (!makeIdleCurrent()) return
        st.updateTexImage()
        st.getTransformMatrix(stm)
        frames++
        if (prevSurf != EGL14.EGL_NO_SURFACE && EGL14.eglMakeCurrent(display, prevSurf, prevSurf, context)) {
            GLES20.glViewport(0, 0, prevW, prevH)
            GLES20.glClearColor(0f, 0f, 0f, 1f); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            val va = prevW.toFloat() / prevH
            var w = prevW; var h = prevH
            if (prevAspect > va) h = (prevW / prevAspect).toInt() else w = (prevH * prevAspect).toInt()
            GLES20.glViewport((prevW - w) / 2, (prevH - h) / 2, w, h)
            drawQuad(prevM, vignette, w.toFloat() / h)
            EGL14.eglSwapBuffers(display, prevSurf)
        }
        if (recSurf != EGL14.EGL_NO_SURFACE && EGL14.eglMakeCurrent(display, recSurf, recSurf, context)) {
            GLES20.glViewport(0, 0, recW, recH)
            drawQuad(recM, 0f, 1f)
            EGLExt.eglPresentationTimeANDROID(display, recSurf, st.timestamp)
            EGL14.eglSwapBuffers(display, recSurf)
        }
        onFrame?.invoke()
    }

    private fun drawQuad(m: FloatArray, vig: Float, aspect: Float) {
        GLES20.glUseProgram(program)
        val aPos = GLES20.glGetAttribLocation(program, "aPos")
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 8, quad)
        GLES20.glUniformMatrix2fv(GLES20.glGetUniformLocation(program, "uM"), 1, false, m, 0)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(program, "uSrc"), srcW.toFloat(), srcH.toFloat())
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "uSt"), 1, false, stm, 0)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uN"), lutN.toFloat())
        GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uVig"), vig)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uAsp"), aspect)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uTex"), 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uLut"), 1)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun buildProgram(): Int {
        val vs = """
            attribute vec2 aPos; uniform mat2 uM; uniform vec2 uSrc; uniform mat4 uSt; varying vec2 vTex; varying vec2 vPos;
            void main() { vPos = aPos; vec2 s = uM * aPos; vec2 t = vec2(0.5) + s / uSrc; vTex = vec2(t.x, 1.0 - t.y); gl_Position = vec4(aPos, 0.0, 1.0); }
        """.trimIndent()
        val fs = """
            #extension GL_OES_EGL_image_external : require
            precision highp float;
            uniform samplerExternalOES uTex; uniform sampler2D uLut; uniform float uN; uniform float uVig; uniform float uAsp;
            varying vec2 vTex; varying vec2 vPos;
            void main() {
                vec3 c = clamp(texture2D(uTex, vTex).rgb, 0.0, 1.0);
                if (uN > 1.5) {
                    float m = uN - 1.0;
                    float bz = c.b * m; float b0 = floor(bz); float b1 = min(b0 + 1.0, m); float f = bz - b0;
                    float x = c.r * m + 0.5; float y = (c.g * m + 0.5) / uN;
                    vec3 l0 = texture2D(uLut, vec2((b0 * uN + x) / (uN * uN), y)).rgb;
                    vec3 l1 = texture2D(uLut, vec2((b1 * uN + x) / (uN * uN), y)).rgb;
                    c = mix(l0, l1, f);
                }
                if (uVig > 0.0) {   // same falloff as Native.applyLook
                    vec2 d = vec2(vPos.x * uAsp, vPos.y); float r2 = dot(d, d) / (uAsp * uAsp + 1.0);
                    c *= 1.0 - uVig * 0.6 * r2 * r2;
                }
                gl_FragColor = vec4(c, 1.0);
            }
        """.trimIndent()
        fun sh(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type); GLES20.glShaderSource(s, src); GLES20.glCompileShader(s)
            val ok = IntArray(1); GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) fail("shader: " + GLES20.glGetShaderInfoLog(s))
            return s
        }
        return GLES20.glCreateProgram().also {
            GLES20.glAttachShader(it, sh(GLES20.GL_VERTEX_SHADER, vs)); GLES20.glAttachShader(it, sh(GLES20.GL_FRAGMENT_SHADER, fs)); GLES20.glLinkProgram(it)
            val ok = IntArray(1); GLES20.glGetProgramiv(it, GLES20.GL_LINK_STATUS, ok, 0)
            if (ok[0] == 0) fail("link: " + GLES20.glGetProgramInfoLog(it))
        }
    }

    fun release() = handler.post {
        surfaceTexture?.release(); surfaceTexture = null
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        if (prevSurf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, prevSurf)
        if (recSurf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, recSurf)
        if (pbuffer != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, pbuffer)
        EGL14.eglDestroyContext(display, context); EGL14.eglTerminate(display)
        thread.quitSafely()
    }

    companion object {
        /** Largest crop height k (source px) for an output of aspect a that stays inside the source at every angle in [betas]. */
        fun cropK(srcW: Int, srcH: Int, a: Float, betas: List<Double>): Float = betas.minOf { b ->
            val c = abs(cos(b)).toFloat(); val s = abs(sin(b)).toFloat()
            min(srcW / (a * c + s), srcH / (a * s + c))
        }

        /** M = R(beta) * diag(a k / 2, k / 2) * R(hint), column-major. */
        fun matrix(beta: Double, a: Float, k: Float, hint: Double = 0.0): FloatArray {
            val c = cos(beta).toFloat(); val s = sin(beta).toFloat()
            val a00 = c * a * k / 2; val a01 = -s * k / 2; val a10 = s * a * k / 2; val a11 = c * k / 2
            val ch = cos(hint).toFloat(); val sh = sin(hint).toFloat()
            val m00 = a00 * ch + a01 * sh; val m01 = -a00 * sh + a01 * ch
            val m10 = a10 * ch + a11 * sh; val m11 = -a10 * sh + a11 * ch
            return floatArrayOf(m00, m10, m01, m11)
        }
    }
}
