package com.trenzterra.tripcam

import android.content.Context
import android.net.Uri
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Looks (3D LUTs). Built-in ones are generated in code; .cube files can be imported.
 * Every LUT is stored as N*N*N RGB bytes in .cube order (red fastest), N = 33.
 */
class LutStore(private val ctx: Context) {
    private val sp = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val dir = File(ctx.filesDir, "luts").apply { mkdirs() }

    var selected: String
        get() = sp.getString("lut", NATURAL)!!.takeIf { it in names() } ?: NATURAL
        set(v) = sp.edit().putString("lut", v).apply()

    /** Look used in Retro mode (kept separate from the normal camera's look). */
    var retroSelected: String
        get() = sp.getString("lut_retro", RETRO_DEFAULT)!!.takeIf { it in names() } ?: RETRO_DEFAULT
        set(v) = sp.edit().putString("lut_retro", v).apply()
    /** Look used in Film mode (the Fujifilm-style film simulations). */
    var filmSelected: String
        get() = sp.getString("lut_film", FILM_DEFAULT)!!.takeIf { it in names() } ?: FILM_DEFAULT
        set(v) = sp.edit().putString("lut_film", v).apply()

    /** style: 0 photo, 1 retro, 2 film */
    fun selectedFor(style: Int) = when (style) { 1 -> retroSelected; 2 -> filmSelected; else -> selected }
    fun select(style: Int, name: String) { when (style) { 1 -> retroSelected = name; 2 -> filmSelected = name; else -> selected = name } }

    fun names(): List<String> = BUILT_IN.map { it.first } + imported()
    fun imported(): List<String> = dir.listFiles { f -> f.extension == "lut" }?.map { it.nameWithoutExtension }?.sorted() ?: emptyList()

    /** null = no look (Natural). */
    fun load(name: String): ByteArray? {
        if (name == NATURAL) return null
        BUILT_IN.firstOrNull { it.first == name }?.let { return generate(it.second) }
        val f = File(dir, "$name.lut")
        return if (f.exists() && f.length() == (N * N * N * 3).toLong()) f.readBytes() else null
    }

    fun delete(name: String) {
        File(dir, "$name.lut").delete()
        if (selected == name) selected = NATURAL
        if (retroSelected == name) retroSelected = RETRO_DEFAULT
        if (filmSelected == name) filmSelected = FILM_DEFAULT
    }

    /** Parses a .cube file (any size), resamples to N=33 and saves it. Returns the look's name. */
    fun import(uri: Uri): String {
        var size = 0
        var title: String? = null
        var domMin = floatArrayOf(0f, 0f, 0f); var domMax = floatArrayOf(1f, 1f, 1f)
        val vals = ArrayList<Float>()
        ctx.contentResolver.openInputStream(uri)!!.bufferedReader().useLines { lines ->
            for (raw in lines) {
                val l = raw.trim()
                if (l.isEmpty() || l.startsWith("#")) continue
                val p = l.split(Regex("\\s+"))
                when {
                    p[0] == "TITLE" -> title = l.substringAfter("TITLE").trim().trim('"')
                    p[0] == "LUT_3D_SIZE" -> size = p[1].toInt()
                    p[0] == "LUT_1D_SIZE" -> throw IllegalArgumentException("1D LUTs aren't supported, use a 3D .cube")
                    p[0] == "DOMAIN_MIN" -> domMin = floatArrayOf(p[1].toFloat(), p[2].toFloat(), p[3].toFloat())
                    p[0] == "DOMAIN_MAX" -> domMax = floatArrayOf(p[1].toFloat(), p[2].toFloat(), p[3].toFloat())
                    p[0][0].isDigit() || p[0][0] == '-' || p[0][0] == '.' -> { vals += p[0].toFloat(); vals += p[1].toFloat(); vals += p[2].toFloat() }
                }
            }
        }
        require(size in 2..256 && vals.size == size * size * size * 3) { "Not a valid 3D .cube file" }
        fun at(r: Int, g: Int, b: Int, c: Int) = vals[((b * size + g) * size + r) * 3 + c]
        val out = ByteArray(N * N * N * 3)
        for (b in 0 until N) for (g in 0 until N) for (r in 0 until N) {
            // trilinear sample of the source cube at this grid point
            val fr = r / (N - 1f) * (size - 1); val fg = g / (N - 1f) * (size - 1); val fb = b / (N - 1f) * (size - 1)
            val r0 = fr.toInt().coerceAtMost(size - 2); val g0 = fg.toInt().coerceAtMost(size - 2); val b0 = fb.toInt().coerceAtMost(size - 2)
            val dr = fr - r0; val dg = fg - g0; val db = fb - b0
            for (c in 0 until 3) {
                fun lerp(a: Float, b2: Float, t: Float) = a + (b2 - a) * t
                val c00 = lerp(at(r0, g0, b0, c), at(r0 + 1, g0, b0, c), dr); val c10 = lerp(at(r0, g0 + 1, b0, c), at(r0 + 1, g0 + 1, b0, c), dr)
                val c01 = lerp(at(r0, g0, b0 + 1, c), at(r0 + 1, g0, b0 + 1, c), dr); val c11 = lerp(at(r0, g0 + 1, b0 + 1, c), at(r0 + 1, g0 + 1, b0 + 1, c), dr)
                val v = lerp(lerp(c00, c10, dg), lerp(c01, c11, dg), db)
                val norm = (v - domMin[c]) / (domMax[c] - domMin[c])
                out[((b * N + g) * N + r) * 3 + c] = (norm.coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
            }
        }
        var name = TripStore.safe(title ?: (uri.lastPathSegment?.substringAfterLast('/')?.substringBeforeLast('.') ?: "Imported"))
        if (BUILT_IN.any { it.first == name }) name += " (cube)"
        File(dir, "$name.lut").writeBytes(out)
        return name
    }

    companion object {
        const val N = 33
        const val NATURAL = "Natural"
        const val RETRO_DEFAULT = "Classic M"
        const val FILM_DEFAULT = "Chrome"
        /** The Fujifilm-inspired looks, listed first in Film mode. */
        val FILM_LOOKS = listOf("Chrome", "Negative", "Nostalgic", "Slide Standard", "Slide Vivid", "Slide Soft", "Cine", "Mono G", "Mono R")

        private fun luma(r: Float, g: Float, b: Float) = 0.2126f * r + 0.7152f * g + 0.0722f * b
        private fun sat(c: FloatArray, s: Float) { val y = luma(c[0], c[1], c[2]); for (i in 0..2) c[i] = y + (c[i] - y) * s }
        private fun scurve(x: Float, amt: Float): Float { val s = x * x * (3 - 2 * x); return x + (s - x) * amt }
        private fun clamp(c: FloatArray) { for (i in 0..2) c[i] = c[i].coerceIn(0f, 1f) }

        /** name -> colour transform on 0..1 RGB (in place) */
        val BUILT_IN: List<Pair<String, (FloatArray) -> Unit>> = listOf(
            NATURAL to { _ -> },
            // --- rangefinder looks inspired by Leica's classic colour and Monochrom rendering (our own approximations) ---
            RETRO_DEFAULT to { c ->       // deep contrasty shadows, rich warm skin and reds, olive greens, slate blues, gentle highlight roll-off
                val y = luma(c[0], c[1], c[2]); val sh = (1 - y).pow(2); val hi = y.pow(2)
                if (c[1] > c[0] && c[1] > c[2]) { val d = (c[1] - max(c[0], c[2])) * 0.3f; c[1] -= d * 0.6f; c[0] += d * 0.25f }   // greens toward olive
                if (c[2] > c[0] && c[2] > c[1]) { val d = (c[2] - max(c[0], c[1])) * 0.2f; c[0] -= d * 0.3f; c[1] += d * 0.1f; c[2] -= d * 0.15f }  // calmer, deeper blues
                if (c[0] > c[1] && c[1] > c[2]) { val d = (c[0] - c[2]) * 0.06f; c[0] += d; c[2] -= d * 0.5f }   // a touch richer skin and reds
                c[0] += 0.03f * hi - 0.012f * sh; c[1] += 0.012f * hi; c[2] += -0.03f * hi + 0.018f * sh   // warm highlights, faintly cool shadows
                sat(c, 0.86f); clamp(c)
                for (i in 0..2) {
                    var v = scurve(c[i], 0.5f)
                    if (v > 0.82f) v = 0.82f + (v - 0.82f) * 0.8f      // film-like highlight shoulder
                    c[i] = 0.022f + v * 0.955f                          // inky but not crushed blacks
                }
            },
            "Classic M Mono" to { c ->    // punchy rangefinder B&W: dense blacks, bright skin, slightly darkened skies
                var y = (0.34f * c[0] + 0.58f * c[1] + 0.08f * c[2]).coerceIn(0f, 1f)
                y = scurve(y, 0.6f); if (y > 0.85f) y = 0.85f + (y - 0.85f) * 0.8f
                y = 0.015f + y * 0.97f; c[0] = y; c[1] = y; c[2] = y
            },
            // --- film looks inspired by Fujifilm's film simulations (our own approximations, not Fujifilm's) ---
            "Chrome" to { c ->            // muted colour, deep shadows, cyan-leaning blues (classic-chrome feel)
                val y = luma(c[0], c[1], c[2])
                if (c[2] > c[0]) { val d = (c[2] - c[0]) * 0.25f; c[0] -= d * 0.5f; c[1] += d * 0.2f }
                if (c[0] > c[1] && c[0] > c[2]) { val d = (c[0] - max(c[1], c[2])) * 0.25f; c[0] -= d }   // calmer reds
                sat(c, 0.78f); clamp(c)
                for (i in 0..2) { c[i] = scurve(c[i], 0.35f); c[i] = c[i] * (0.96f + 0.04f * y) }
                c[0] += 0.012f * y * y; c[1] += 0.006f * y * y
            },
            "Negative" to { c ->          // hard contrast, cyan-green shadows, warm-magenta highlights (classic-neg feel)
                val y = luma(c[0], c[1], c[2]); val sh = (1 - y).pow(2); val hi = y.pow(2)
                c[0] += -0.03f * sh + 0.045f * hi; c[1] += 0.03f * sh - 0.01f * hi; c[2] += 0.03f * sh + 0.015f * hi
                sat(c, 0.85f); clamp(c)
                for (i in 0..2) { c[i] = scurve(c[i], 0.45f); c[i] = 0.02f + c[i] * 0.97f }
            },
            "Slide Vivid" to { c ->       // punchy, saturated landscape slide film (velvia feel)
                if (c[2] > c[1]) c[2] += (c[2] - c[1]) * 0.12f
                sat(c, 1.45f); clamp(c); for (i in 0..2) c[i] = scurve(c[i], 0.42f)
            },
            "Slide Standard" to { c -> sat(c, 1.12f); clamp(c); for (i in 0..2) c[i] = scurve(c[i], 0.22f) },   // provia feel
            "Slide Soft" to { c ->        // gentle contrast, flattering skin (astia feel)
                c[0] *= 1.02f; sat(c, 1.06f); clamp(c); for (i in 0..2) { c[i] = scurve(c[i], 0.08f); c[i] = 0.015f + c[i] * 0.98f }
            },
            "Cine" to { c ->              // low contrast, restrained colour, teal shadows (eterna feel)
                val y = luma(c[0], c[1], c[2]); val sh = (1 - y).pow(2)
                c[0] -= 0.02f * sh; c[2] += 0.025f * sh; c[1] += 0.01f * sh
                sat(c, 0.7f); clamp(c)
                for (i in 0..2) { val v = c[i]; c[i] = 0.06f + (v * (1.1f) / (1f + 0.1f * v)) * 0.86f }
            },
            "Nostalgic" to { c ->         // amber highlights, soft rich shadows (nostalgic-neg feel)
                val y = luma(c[0], c[1], c[2]); val hi = y.pow(1.5f)
                c[0] += 0.05f * hi; c[1] += 0.025f * hi; c[2] -= 0.03f * hi
                sat(c, 0.92f); clamp(c); for (i in 0..2) { c[i] = scurve(c[i], 0.18f); c[i] = 0.03f + c[i] * 0.96f }
            },
            "Mono G" to { c ->            // fine-grain B&W with a green filter: deeper skies, smooth skin (acros+G feel)
                val y = scurve((0.25f * c[0] + 0.65f * c[1] + 0.10f * c[2]).coerceIn(0f, 1f), 0.4f); c[0] = y; c[1] = y; c[2] = y
            },
            "Mono R" to { c ->            // red filter: dramatic dark skies
                val y = scurve((0.6f * c[0] + 0.35f * c[1] + 0.05f * c[2]).coerceIn(0f, 1f), 0.45f); c[0] = y; c[1] = y; c[2] = y
            },
            "Vivid" to { c -> sat(c, 1.3f); clamp(c); for (i in 0..2) c[i] = scurve(c[i], 0.35f) },
            "Warm" to { c -> c[0] = c[0] * 1.06f + 0.02f; c[1] *= 1.01f; c[2] = c[2] * 0.9f; clamp(c); for (i in 0..2) c[i] = scurve(c[i], 0.2f) },
            "Cool" to { c -> c[0] *= 0.93f; c[2] = c[2] * 1.07f + 0.02f; clamp(c); for (i in 0..2) c[i] = scurve(c[i], 0.15f) },
            "Film" to { c ->
                // teal shadows, warm highlights, lifted blacks, soft highlight roll-off
                val y = luma(c[0], c[1], c[2])
                val sh = (1 - y).pow(2); val hi = y.pow(2)
                c[0] += -0.04f * sh + 0.05f * hi; c[1] += 0.01f * sh + 0.015f * hi; c[2] += 0.05f * sh - 0.05f * hi
                sat(c, 0.9f); clamp(c)
                for (i in 0..2) { c[i] = scurve(c[i], 0.25f); c[i] = 0.05f + c[i] * 0.9f }
            },
            "Faded" to { c -> sat(c, 0.75f); clamp(c); for (i in 0..2) c[i] = 0.1f + c[i] * 0.82f },
            "Mono" to { c -> val y = scurve(luma(c[0], c[1], c[2]).coerceIn(0f, 1f), 0.3f); c[0] = y; c[1] = y; c[2] = y },
            "Sepia" to { c -> val y = scurve(luma(c[0], c[1], c[2]).coerceIn(0f, 1f), 0.2f); c[0] = min(1f, y * 1.07f + 0.03f); c[1] = y * 0.95f + 0.01f; c[2] = max(0f, y * 0.78f) },
        )

        fun generate(f: (FloatArray) -> Unit): ByteArray {
            val out = ByteArray(N * N * N * 3)
            val c = FloatArray(3)
            for (b in 0 until N) for (g in 0 until N) for (r in 0 until N) {
                c[0] = r / (N - 1f); c[1] = g / (N - 1f); c[2] = b / (N - 1f)
                f(c); clamp(c)
                val i = ((b * N + g) * N + r) * 3
                out[i] = (c[0] * 255 + 0.5f).toInt().toByte(); out[i + 1] = (c[1] * 255 + 0.5f).toInt().toByte(); out[i + 2] = (c[2] * 255 + 0.5f).toInt().toByte()
            }
            return out
        }
    }
}
