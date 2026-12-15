package com.trenzterra.tripcam

import android.graphics.Bitmap
import java.nio.ByteBuffer

object Native {
    init { System.loadLibrary("merge") }

    /** Copies a frame's Y/U/V planes into native memory (so the camera Image can be closed). Returns a handle, 0 on failure. */
    @JvmStatic external fun copyFrame(y: ByteBuffer, u: ByteBuffer, v: ByteBuffer): Long

    /** Aligns + merges copied frames into [out] (RGBA_8888, any size) and frees them. Returns ref frame index, or < 0 on error. */
    @JvmStatic external fun mergeFrames(
        handles: LongArray, yRow: Int, uvRow: Int, uvPix: Int, w: Int, h: Int,
        out: Bitmap, hdr: Boolean, iso: Int, lut: ByteArray?, lutN: Int
    ): Int

    @JvmStatic external fun freeFrames(handles: LongArray)

    /** Photo editor: adjustments (0 = unchanged) + a LUT blended by strength, applied in place to an RGBA bitmap. */
    @JvmStatic external fun applyLook(
        bmp: Bitmap, lut: ByteArray?, lutN: Int, strength: Float,
        exposure: Float, contrast: Float, saturation: Float, warmth: Float, fade: Float, grain: Float, vignette: Float, seed: Int
    ): Int
}
