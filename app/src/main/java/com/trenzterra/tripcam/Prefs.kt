package com.trenzterra.tripcam

import android.content.Context

/** All user settings, stored as small ints (index of the chosen option). */
class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private fun get(k: String, d: Int) = sp.getInt(k, d)
    fun set(k: String, v: Int) = sp.edit().putInt(k, v).apply()

    /** 0 = 12MP, 1 = 24MP merged, 2 = 50MP */
    val resolution get() = get(RES, 1)
    /** 0 off, 1 auto, 2 on */
    val hdr get() = get(HDR, 1)
    /** 0 off, 1 3x3, 2 3x3 + level */
    val grid get() = get(GRID, 1)
    /** 0 AF-S, 1 AF-C, 2 manual */
    val af get() = get(AF, 1)
    /** 0 JPEG, 1 HEIF */
    val format get() = get(FMT, 0)
    /** 0 1080p60, 1 4K30, 2 4K60 */
    val video get() = get(VID, 1)
    /** 0 standard, 1 super steady, 2 horizon lock */
    val stab get() = get(STAB, 2)
    /** 0 level (±15°, sharper), 1 full 360° */
    val lockRange get() = get(LOCK, 0)
    /** 0 off, 1 on: Samsung Camera / Expert RAW shots taken while a trip is active show up in it */
    val collect get() = get(COLLECT, 1)
    /** 0 off, 1 on: GPS location written into Trip Cam photos and videos */
    val geotag get() = get(GEO, 1)
    /** Gallery folders (MediaStore RELATIVE_PATH, e.g. "DCIM/Camera/") that collecting pulls from, subfolders included. */
    var collectDirs: Set<String>
        get() = sp.getStringSet(COLLECT_DIRS, null) ?: DEFAULT_COLLECT_DIRS
        set(v) { sp.edit().putStringSet(COLLECT_DIRS, v).apply() }
    /** 0 photo, 1 retro, 2 film: which photo style the camera opens in */
    val retro get() = get(RETRO, 0)
    /** 0 camera, 1 trips (album mode) */
    val startScreen get() = get(START, 1)

    fun value(k: String): Int = when (k) {
        RES -> resolution; HDR -> hdr; GRID -> grid; AF -> af; FMT -> format; VID -> video; STAB -> stab; COLLECT -> collect; GEO -> geotag; START -> startScreen; else -> lockRange
    }


    companion object {
        const val RES = "res"; const val COLLECT = "collect"; const val GEO = "geo"; const val START = "start"; const val RETRO = "retro"; const val HDR = "hdr"; const val GRID = "grid"
        const val COLLECT_DIRS = "collect_dirs"
        /** Samsung Camera and Expert RAW both save here. */
        val DEFAULT_COLLECT_DIRS = setOf("DCIM/Camera/")
        const val AF = "af"; const val FMT = "fmt"; const val VID = "vid"; const val STAB = "stab"; const val LOCK = "lock"

        val GROUPS = listOf(
            Triple(RES, "Default photo resolution", listOf("12MP", "24MP merged", "50MP")),
            Triple(HDR, "HDR", listOf("Off", "Auto", "On")),
            Triple(GRID, "Grid lines", listOf("Off", "3×3", "3×3 + level")),
            Triple(FMT, "Photo format", listOf("JPEG", "HEIF")),
            Triple(VID, "Video", listOf("1080p 60", "4K 30", "4K 60")),
            Triple(STAB, "Video stabilisation", listOf("Standard", "Super Steady", "Horizon lock")),
            Triple(LOCK, "Horizon lock range", listOf("Level ±15° (sharpest 4K)", "Full 360°")),
            Triple(COLLECT, "Collect Samsung Camera & Expert RAW shots", listOf("Off", "Into the active trip")),
            Triple(GEO, "Save location in Trip Cam shots", listOf("Off", "On")),
            Triple(START, "App opens to", listOf("Camera", "Trips (album mode)")),
        )
    }
}
