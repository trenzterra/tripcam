package com.trenzterra.tripcam

import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Backs up Trip Cam's own data (trips, links, removed items, edit history, settings, imported LUTs)
 * into one .zip. Photos/videos themselves are NOT inside: they stay in your gallery / cloud backup.
 * Each referenced photo is stored with its file name, folder and date, so a restore on another
 * phone (where gallery IDs differ) can find the same files again.
 */
class BackupManager(private val ctx: Context) {
    private val prefFiles = listOf("trips", "edits", "settings")
    private val uriRx = Regex("content://media/[a-z_]+/(images|video)/media/\\d+")

    /** org.json writes "/" as "\/" (and "\\\/" inside nested JSON strings); undo that so Uris can be found and replaced. */
    private fun plain(json: String) = json.replace("\\\\\\/", "/").replace("\\/", "/")

    data class Summary(val trips: Int, val links: Int, val edits: Int, val luts: Int)

    fun backup(dest: Uri): Summary {
        val root = JSONObject().put("app", "TripCam").put("format", 1).put("created", System.currentTimeMillis())
        val prefs = JSONObject()
        for (f in prefFiles) prefs.put(f, dump(f))
        root.put("prefs", prefs)

        // describe every photo/video the data points at
        val media = JSONObject()
        for (u in uriRx.findAll(plain(prefs.toString())).map { it.value }.toSet()) {
            runCatching {
                ctx.contentResolver.query(Uri.parse(u), arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH,
                    MediaStore.MediaColumns.DATE_TAKEN, MediaStore.MediaColumns.SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst()) media.put(u, JSONObject().put("name", c.getString(0)).put("path", c.getString(1))
                        .put("taken", c.getLong(2)).put("size", c.getLong(3)))
                }
            }
        }
        root.put("media", media)

        val lutDir = File(ctx.filesDir, "luts")
        val luts = lutDir.listFiles { f -> f.extension == "lut" }?.toList() ?: emptyList()
        ctx.contentResolver.openOutputStream(dest, "w")!!.use { os ->
            ZipOutputStream(os).use { z ->
                z.putNextEntry(ZipEntry("backup.json")); z.write(root.toString(2).toByteArray()); z.closeEntry()
                for (f in luts) { z.putNextEntry(ZipEntry("luts/${f.name}")); f.inputStream().use { it.copyTo(z) }; z.closeEntry() }
            }
        }
        return summarize(prefs, luts.size)
    }

    /** Reads a backup, re-finds its photos on this phone and replaces Trip Cam's data. */
    fun restore(src: Uri): Pair<Summary, Int> {
        var json: String? = null
        val luts = HashMap<String, ByteArray>()
        ctx.contentResolver.openInputStream(src)!!.use { ins ->
            ZipInputStream(ins).use { z ->
                while (true) {
                    val e = z.nextEntry ?: break
                    when {
                        e.name == "backup.json" -> json = z.readBytes().toString(Charsets.UTF_8)
                        e.name.startsWith("luts/") && e.name.endsWith(".lut") -> luts[e.name.removePrefix("luts/")] = z.readBytes()
                    }
                }
            }
        }
        val root = JSONObject(json ?: throw IllegalArgumentException("This isn't a Trip Cam backup"))
        require(root.optString("app") == "TripCam") { "This isn't a Trip Cam backup" }

        // map old gallery IDs to this phone's IDs (same phone: unchanged)
        var text = plain(root.getJSONObject("prefs").toString())
        val media = root.optJSONObject("media") ?: JSONObject()
        var missing = 0
        val remap = HashMap<String, String>()
        for (old in media.keys()) {
            if (exists(old)) continue
            val info = media.getJSONObject(old)
            val found = find(old, info)
            if (found != null) remap[old] = found else missing++
        }
        for ((old, new) in remap) text = Regex(Regex.escape(old) + "(?!\\d)").replace(text, new)
        val prefs = JSONObject(text)

        for (f in prefFiles) prefs.optJSONObject(f)?.let { load(f, it) }
        val dir = File(ctx.filesDir, "luts").apply { mkdirs() }
        for ((name, bytes) in luts) File(dir, File(name).name).writeBytes(bytes)
        return summarize(prefs, luts.size) to missing
    }

    private fun summarize(prefs: JSONObject, luts: Int): Summary {
        val t = prefs.optJSONObject("trips") ?: JSONObject()
        val trips = runCatching { JSONArray(t.getJSONObject("list").getString("v")).length() }.getOrDefault(0)
        var links = 0
        for (k in t.keys()) if (k.startsWith("ln_")) links += t.getJSONObject(k).optJSONArray("v")?.length() ?: 0
        val edits = (prefs.optJSONObject("edits") ?: JSONObject()).keys().asSequence().count { !it.startsWith("copy:") }
        return Summary(trips, links, edits, luts)
    }

    private fun exists(u: String) = runCatching {
        ctx.contentResolver.query(Uri.parse(u), arrayOf(MediaStore.MediaColumns._ID), null, null, null)?.use { it.count > 0 } ?: false
    }.getOrDefault(false)

    private fun find(old: String, info: JSONObject): String? {
        val coll = if (old.contains("/video/")) TripStore.vidColl else TripStore.imgColl
        val name = info.optString("name").takeIf { it.isNotEmpty() } ?: return null
        val path = info.optString("path")
        fun q(sel: String, args: Array<String>) = ctx.contentResolver.query(coll, arrayOf(MediaStore.MediaColumns._ID), sel, args, null)?.use {
            if (it.moveToFirst()) Uri.withAppendedPath(coll, it.getLong(0).toString()).toString() else null
        }
        return runCatching {
            q("${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=?", arrayOf(name, path))
                ?: q("${MediaStore.MediaColumns.DISPLAY_NAME}=?", arrayOf(name))
        }.getOrNull()
    }

    /** SharedPreferences -> JSON with types, so it restores exactly. */
    private fun dump(file: String): JSONObject {
        val o = JSONObject()
        for ((k, v) in ctx.getSharedPreferences(file, Context.MODE_PRIVATE).all) {
            val e = when (v) {
                is String -> JSONObject().put("t", "s").put("v", v)
                is Int -> JSONObject().put("t", "i").put("v", v)
                is Long -> JSONObject().put("t", "l").put("v", v)
                is Boolean -> JSONObject().put("t", "b").put("v", v)
                is Float -> JSONObject().put("t", "f").put("v", v.toDouble())
                is Set<*> -> JSONObject().put("t", "set").put("v", JSONArray(v.map { it.toString() }))
                else -> null
            }
            if (e != null) o.put(k, e)
        }
        return o
    }

    private fun load(file: String, o: JSONObject) {
        val ed = ctx.getSharedPreferences(file, Context.MODE_PRIVATE).edit().clear()
        for (k in o.keys()) {
            val e = o.getJSONObject(k)
            when (e.getString("t")) {
                "s" -> ed.putString(k, e.getString("v"))
                "i" -> ed.putInt(k, e.getInt("v"))
                "l" -> ed.putLong(k, e.getLong("v"))
                "b" -> ed.putBoolean(k, e.getBoolean("v"))
                "f" -> ed.putFloat(k, e.getDouble("v").toFloat())
                "set" -> { val a = e.getJSONArray("v"); ed.putStringSet(k, (0 until a.length()).map { a.getString(it) }.toSet()) }
            }
        }
        ed.commit()
    }
}
