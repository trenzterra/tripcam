package com.trenzterra.tripcam

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale

/** periods: when the trip was the active one, as [start, end] ms pairs (end = 0 while still active). */
data class Trip(val name: String, val created: Long, val periods: List<LongArray> = emptyList())
data class MediaItem(val uri: Uri, val isVideo: Boolean, val taken: Long, val durationMs: Long, val name: String,
                     val collected: Boolean = false, val linked: Boolean = false,
                     /** set on an edited copy: the original it was made from */
                     val editOf: Uri? = null,
                     /** the RAW (DNG) shot together with this JPEG (Expert RAW / Pro mode), shown as one item */
                     val raw: Uri? = null) {
    val isDng get() = name.endsWith(".dng", true)
    /** in the trip but not stored in the trip's own folder */
    val external get() = collected || linked
}

/** Saved editor settings for one original photo; the edited result lives in exactly one copy. */
data class EditState(val copy: Uri?, val look: String, val values: List<Int>, val crop: FloatArray, val rotation: Int, val fromRaw: Boolean = true) {
    fun toJson(): String = JSONObject().put("copy", copy?.toString()).put("look", look).put("v", JSONArray(values))
        .put("crop", JSONArray(crop.map { it.toDouble() })).put("rot", rotation).put("raw", fromRaw).toString()
    companion object {
        fun fromJson(s: String): EditState = JSONObject(s).let { o ->
            val v = o.getJSONArray("v"); val c = o.getJSONArray("crop")
            EditState(o.optString("copy").takeIf { it.isNotEmpty() && it != "null" }?.let { Uri.parse(it) }, o.getString("look"),
                (0 until v.length()).map { v.getInt(it) }, FloatArray(4) { c.getDouble(it).toFloat() }, o.optInt("rot"), o.optBoolean("raw", true))
        }
    }
}

/**
 * Trips are folders: DCIM/TripCam/<Trip> holds a trip's photos and videos (Gallery / Google Photos
 * show each as an album, and camera-backup apps such as OneDrive pick DCIM up). Before 0.21 they were
 * Pictures/TripCam/<Trip> and Movies/TripCam/<Trip>; [legacyFiles] + [migrate] move those across. On top of that, a trip "collects" photos and
 * videos that Samsung Camera / Expert RAW saved in DCIM while the trip was active, without moving them.
 */
class TripStore(private val ctx: Context) {
    private val sp = ctx.getSharedPreferences("trips", Context.MODE_PRIVATE)
    private val cr: ContentResolver get() = ctx.contentResolver
    private val prefs = Prefs(ctx)

    fun trips(): List<Trip> {
        val arr = JSONArray(sp.getString("list", "[]"))
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            val pa = o.optJSONArray("p") ?: JSONArray()
            Trip(o.getString("n"), o.getLong("c"), (0 until pa.length()).map { i -> pa.getJSONArray(i).let { a -> longArrayOf(a.getLong(0), a.getLong(1)) } })
        }
    }

    private fun save(list: List<Trip>) {
        val arr = JSONArray()
        list.forEach { t ->
            val pa = JSONArray(); t.periods.forEach { pa.put(JSONArray().put(it[0]).put(it[1])) }
            arr.put(JSONObject().put("n", t.name).put("c", t.created).put("p", pa))
        }
        sp.edit().putString("list", arr.toString()).apply()
    }

    var active: String?
        get() = sp.getString("active", null)?.takeIf { a -> trips().any { it.name == a } }
        set(v) {
            val now = System.currentTimeMillis()
            if (v == sp.getString("active", null) && trips().any { t -> t.name == v && t.periods.any { it[1] == 0L } }) return
            // close the open period of every trip, open one for the new active trip
            save(trips().map { t ->
                val closed = t.periods.map { if (it[1] == 0L) longArrayOf(it[0], now) else it }
                if (t.name == v) t.copy(periods = closed + listOf(longArrayOf(now, 0L))) else t.copy(periods = closed)
            })
            sp.edit().putString("active", v).apply()
        }

    /** Active trip; if none is set, the most recent trip; if there are no trips, a new one. */
    fun activeOrDefault(): String = active?.also { active = it } ?: trips().firstOrNull()?.name?.also { active = it } ?: run {
        val name = "Trip " + SimpleDateFormat("MMM yyyy", Locale.getDefault()).format(System.currentTimeMillis())
        addTrip(name); name
    }

    fun addTrip(raw: String): String {
        val name = safe(raw)
        if (trips().none { it.name == name }) save(listOf(Trip(name, System.currentTimeMillis())) + trips())
        active = name
        return name
    }

    /**
     * Renames the trip: its folder (DCIM/TripCam/<trip>, plus any pre-0.21 folders) and the files inside,
     * whose names start with the trip name. Returns the files Android wouldn't let us touch yet
     * (not created by Trip Cam); call [renameFiles] on those after the user grants access.
     */
    fun rename(old: String, raw: String): List<Uri> {
        val name = safe(raw)
        if (name == old || trips().any { it.name == name }) return emptyList()
        val wasActive = sp.getString("active", null) == old
        save(trips().map { if (it.name == old) it.copy(name = name) else it })
        if (wasActive) sp.edit().putString("active", name).apply()
        sp.getStringSet("ex_$old", null)?.let { sp.edit().putStringSet("ex_$name", it).remove("ex_$old").apply() }
        sp.getStringSet("ln_$old", null)?.let { sp.edit().putStringSet("ln_$name", it).remove("ln_$old").apply() }
        val files = ArrayList<Uri>()
        for ((coll, dir) in listOf(imgColl to photoDir(old), vidColl to videoDir(old), imgColl to LEGACY_PHOTO + "$old/", vidColl to LEGACY_VIDEO + "$old/")) {
            cr.query(coll, arrayOf(MediaStore.MediaColumns._ID), "${MediaStore.MediaColumns.RELATIVE_PATH}=?", arrayOf(dir), null)?.use { c ->
                while (c.moveToNext()) files += Uri.withAppendedPath(coll, c.getLong(0).toString())
            }
        }
        sp.edit().putString("renamed_from_$name", old).apply()
        return renameFiles(name, files)
    }

    /** Moves [files] into [trip]'s folder and gives them the trip's name. Returns the ones that still need permission. */
    fun renameFiles(trip: String, files: List<Uri>): List<Uri> {
        val old = sp.getString("renamed_from_$trip", null)
        val blocked = ArrayList<Uri>()
        for (u in files) {
            val isVideo = u.toString().startsWith(vidColl.toString())
            val cur = runCatching { cr.query(u, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } }.getOrNull() ?: continue
            val v = ContentValues().apply {
                put(MediaStore.MediaColumns.RELATIVE_PATH, if (isVideo) videoDir(trip) else photoDir(trip))
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileNameFor(cur, old, trip))
            }
            try { cr.update(u, v, null, null) }
            catch (e: SecurityException) { blocked += u }
            catch (e: Exception) { android.util.Log.w("TripCam", "rename $u", e) }
        }
        return blocked
    }

    /** "Japan_20261214_153000.jpg" -> "Osaka_20261214_153000.jpg"; anything else gets the trip name in front. */
    fun fileNameFor(name: String, oldTrip: String?, newTrip: String): String {
        val nt = tag(newTrip) + "_"
        val ot = oldTrip?.let { tag(it) + "_" }
        return when {
            name.startsWith(nt) -> name
            ot != null && name.startsWith(ot) -> nt + name.removePrefix(ot)
            name.startsWith("TC_") -> nt + name.removePrefix("TC_")
            name.startsWith("IMP_") -> nt + name.removePrefix("IMP_")
            else -> nt + name
        }
    }

    /** Removes the trip from the app's list. Photos stay in the gallery. */
    fun forget(name: String) {
        val wasActive = sp.getString("active", null) == name
        save(trips().filter { it.name != name })
        if (wasActive) { sp.edit().remove("active").apply(); trips().firstOrNull()?.let { active = it.name } }
    }

    fun photoDir(trip: String) = "$ROOT$trip/"
    fun videoDir(trip: String) = "$ROOT$trip/"

    /** Files still in the pre-0.21 folders (Pictures/TripCam, Movies/TripCam). */
    fun legacyFiles(): List<Uri> {
        val out = ArrayList<Uri>()
        for ((coll, root) in listOf(imgColl to LEGACY_PHOTO, vidColl to LEGACY_VIDEO)) runCatching {
            cr.query(coll, arrayOf(MediaStore.MediaColumns._ID), "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?", arrayOf("$root%"), null)?.use { c ->
                while (c.moveToNext()) out += Uri.withAppendedPath(coll, c.getLong(0).toString())
            }
        }
        return out
    }

    /** Moves pre-0.21 files into DCIM/TripCam/<trip>/ (same file, same id, so links and edits keep working).
     *  Returns the files Android wants permission for (made by an earlier install). */
    fun migrate(files: List<Uri>): List<Uri> {
        val blocked = ArrayList<Uri>()
        for (u in files) {
            val path = runCatching { cr.query(u, arrayOf(MediaStore.MediaColumns.RELATIVE_PATH), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } }.getOrNull() ?: continue
            val rest = when {
                path.startsWith(LEGACY_PHOTO, true) -> path.substring(LEGACY_PHOTO.length)
                path.startsWith(LEGACY_VIDEO, true) -> path.substring(LEGACY_VIDEO.length)
                else -> continue
            }
            try { cr.update(u, ContentValues().apply { put(MediaStore.MediaColumns.RELATIVE_PATH, ROOT + rest) }, null, null) }
            catch (e: SecurityException) { blocked += u }
            catch (e: Exception) { android.util.Log.w("TripCam", "migrate $u", e) }
        }
        return blocked
    }

    fun newPhoto(trip: String, mime: String, taken: Long = System.currentTimeMillis(), name: String? = null): Uri? {
        val ext = if (mime == "image/heic") "heic" else "jpg"
        val v = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name ?: "${tag(trip)}_${stamp(taken)}.$ext")
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, photoDir(trip))
            put(MediaStore.MediaColumns.DATE_TAKEN, taken)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        return cr.insert(imgColl, v)
    }

    fun newVideo(trip: String, taken: Long = System.currentTimeMillis(), name: String? = null, mime: String = "video/mp4"): Uri? {
        val v = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name ?: "${tag(trip)}_${stamp(taken)}.mp4")
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, videoDir(trip))
            put(MediaStore.MediaColumns.DATE_TAKEN, taken)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        return cr.insert(vidColl, v)
    }

    fun publish(uri: Uri) {
        cr.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
    }

    fun discard(uri: Uri) { runCatching { cr.delete(uri, null, null) } }

    private val cols = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DATE_TAKEN, MediaStore.MediaColumns.DATE_ADDED,
        MediaStore.MediaColumns.DURATION, MediaStore.MediaColumns.DISPLAY_NAME)

    /** Everything in the trip: its own folders, plus (if collecting) Samsung Camera / Expert RAW shots taken while it was active. */
    fun media(trip: String): List<MediaItem> {
        val out = ArrayList<MediaItem>()
        for ((coll, dir, isVideo) in listOf(Triple(imgColl, photoDir(trip), false), Triple(vidColl, videoDir(trip), true),
                Triple(imgColl, LEGACY_PHOTO + "$trip/", false), Triple(vidColl, LEGACY_VIDEO + "$trip/", true))) {
            cr.query(coll, cols, "${MediaStore.MediaColumns.RELATIVE_PATH}=?", arrayOf(dir), null)?.use { c ->
                while (c.moveToNext()) {
                    val taken = c.getLong(1).takeIf { it > 0 } ?: (c.getLong(2) * 1000)
                    out += MediaItem(Uri.withAppendedPath(coll, c.getLong(0).toString()), isVideo, taken, c.getLong(3), c.getString(4) ?: "")
                }
            }
        }
        if (prefs.collect == 1) out += collected(trip)
        out += linked(trip)
        pairRaw(out)
        // an edited original is shown as its edited copy (the original stays untouched underneath)
        val present = out.associateBy { it.uri.toString() }
        val hidden = HashSet<String>()
        val result = out.map { m ->
            val e = edit(m.uri) ?: return@map m
            val copy = e.copy?.toString()
            if (copy != null && copy in present) { hidden += m.uri.toString(); m } else m
        }.filter { it.uri.toString() !in hidden }.map { m ->
            val orig = originalOf(m.uri)
            if (orig != null) m.copy(editOf = orig, taken = present[orig.toString()]?.taken ?: m.taken, raw = present[orig.toString()]?.raw) else m
        }
        return result.distinctBy { it.uri }.sortedByDescending { it.taken }
    }

    /** Folds RAW+JPEG pairs (same file name, different extension) into one item: the JPEG, carrying the RAW. */
    private fun pairRaw(list: ArrayList<MediaItem>) {
        val byBase = list.filter { !it.isVideo }.groupBy { it.name.substringBeforeLast('.').lowercase() }
        val drop = HashSet<Uri>()
        val withRaw = HashMap<Uri, Uri>()
        for ((_, g) in byBase) {
            val dng = g.firstOrNull { it.isDng } ?: continue
            val jpg = g.firstOrNull { !it.isDng } ?: continue
            withRaw[jpg.uri] = dng.uri; drop += dng.uri
        }
        if (drop.isEmpty()) return
        val res = list.filter { it.uri !in drop }.map { m -> withRaw[m.uri]?.let { m.copy(raw = it) } ?: m }
        list.clear(); list.addAll(res)
    }

    /** The DNG saved next to a JPEG (same folder, same name), if any. */
    fun rawSibling(jpg: Uri): Uri? = runCatching {
        var name: String? = null; var path: String? = null
        cr.query(jpg, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH), null, null, null)?.use {
            if (it.moveToFirst()) { name = it.getString(0); path = it.getString(1) }
        }
        val base = name?.substringBeforeLast('.') ?: return@runCatching null
        cr.query(imgColl, arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ? AND ${MediaStore.MediaColumns.MIME_TYPE} LIKE '%dng%'",
            arrayOf(path ?: "", "$base.%"), null)?.use { if (it.moveToFirst()) Uri.withAppendedPath(imgColl, it.getLong(0).toString()) else null }
    }.getOrNull()

    /** Photos/videos in the chosen collect folders (default DCIM/Camera: Samsung Camera, Expert RAW) taken while [trip] was the active trip. */
    fun collected(trip: String): List<MediaItem> {
        val t = trips().firstOrNull { it.name == trip } ?: return emptyList()
        if (t.periods.isEmpty()) return emptyList()
        val dirs = prefs.collectDirs
        if (dirs.isEmpty()) return emptyList()
        val (dirSel, dirArgs) = folderSelection(dirs)
        val excluded = sp.getStringSet("ex_$trip", emptySet())!!
        val now = System.currentTimeMillis()
        val out = ArrayList<MediaItem>()
        for (p in t.periods) {
            val end = if (p[1] == 0L) now + 86_400_000L else p[1]
            val sel = "$dirSel AND $NOT_OURS AND ${MediaStore.MediaColumns.IS_PENDING}=0 AND " +
                "((${MediaStore.MediaColumns.DATE_TAKEN}>=? AND ${MediaStore.MediaColumns.DATE_TAKEN}<?) OR " +
                "(${MediaStore.MediaColumns.DATE_TAKEN} IS NULL AND ${MediaStore.MediaColumns.DATE_ADDED}>=? AND ${MediaStore.MediaColumns.DATE_ADDED}<?))"
            val args = dirArgs + arrayOf(p[0].toString(), end.toString(), (p[0] / 1000).toString(), (end / 1000).toString())
            for ((coll, isVideo) in listOf(imgColl to false, vidColl to true)) {
                cr.query(coll, cols, sel, args, null)?.use { c ->
                    while (c.moveToNext()) {
                        val uri = Uri.withAppendedPath(coll, c.getLong(0).toString())
                        if (uri.toString() in excluded) continue
                        val taken = c.getLong(1).takeIf { it > 0 } ?: (c.getLong(2) * 1000)
                        out += MediaItem(uri, isVideo, taken, c.getLong(3), c.getString(4) ?: "", collected = true)
                    }
                }
            }
        }
        return out.distinctBy { it.uri }
    }

    /** Hides a collected item from the trip (the file itself is untouched). */
    fun exclude(trip: String, uri: Uri) {
        val set = HashSet(sp.getStringSet("ex_$trip", emptySet())!!); set += uri.toString()
        val ln = HashSet(sp.getStringSet("ln_$trip", emptySet())!!); ln -= uri.toString()
        sp.edit().putStringSet("ex_$trip", set).putStringSet("ln_$trip", ln).apply()
    }

    fun count(trip: String) = media(trip).size

    data class ImportResult(val added: Int, val failed: Int, val error: String?)

    /** Copies picked photos/videos into the trip, keeping their original capture time. */
    fun import(trip: String, uris: List<Uri>): ImportResult {
        var n = 0; var failed = 0; var firstError: String? = null
        for (src in uris) {
            val r = runCatching {
                var mime = cr.getType(src)
                var taken = 0L
                var name: String? = null
                runCatching {
                    cr.query(src, null, null, null, null)?.use { c ->
                        if (c.moveToFirst()) {
                            c.getColumnIndex(MediaStore.MediaColumns.DATE_TAKEN).takeIf { it >= 0 }?.let { taken = c.getLong(it) }
                            c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { name = c.getString(it) }
                            if (mime == null) c.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE).takeIf { it >= 0 }?.let { mime = c.getString(it) }
                        }
                    }
                }
                val m = mime ?: "image/jpeg"
                val isVideo = m.startsWith("video")
                if (taken <= 0) taken = if (isVideo) videoTime(src) else exifTime(src)
                if (taken <= 0) taken = System.currentTimeMillis()
                // a file name whose extension matches the type, or MediaStore refuses the insert
                val ext = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(m) ?: if (isVideo) "mp4" else "jpg"
                val base = (name?.substringBeforeLast('.') ?: stamp(taken)).ifBlank { stamp(taken) }
                val dstName = "IMP_$base.$ext"
                val dst = (if (isVideo) newVideo(trip, taken, dstName, m) else newPhoto(trip, m, taken, dstName))
                    ?: throw IllegalStateException("Android refused to create $dstName")
                try {
                    val input = cr.openInputStream(src) ?: throw IllegalStateException("Can't read $base")
                    input.use { i -> cr.openOutputStream(dst)!!.use { o -> i.copyTo(o, 1 shl 20) } }
                    publish(dst)
                } catch (e: Exception) { discard(dst); throw e }
            }
            if (r.isSuccess) n++ else { failed++; if (firstError == null) firstError = r.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName } }
        }
        return ImportResult(n, failed, firstError)
    }

    // ---------------------------------------------------------------- gallery albums (linked, no copies)
    data class Album(val id: Long, val name: String, val count: Int, val cover: Uri)

    /** Gallery albums (folders) on the phone, biggest first. */
    fun albums(): List<Album> {
        val map = LinkedHashMap<Long, Album>()
        for (coll in listOf(imgColl, vidColl)) {
            cr.query(coll, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.BUCKET_ID, MediaStore.MediaColumns.BUCKET_DISPLAY_NAME),
                "${MediaStore.MediaColumns.IS_PENDING}=0", null, "${MediaStore.MediaColumns.DATE_TAKEN} DESC")?.use { c ->
                while (c.moveToNext()) {
                    val b = c.getLong(1); val name = c.getString(2) ?: "Unknown"
                    val cur = map[b]
                    map[b] = if (cur == null) Album(b, name, 1, Uri.withAppendedPath(coll, c.getLong(0).toString())) else cur.copy(count = cur.count + 1)
                }
            }
        }
        return map.values.filter { !it.name.equals("TripCam", true) }.sortedByDescending { it.count }
    }

    /** Links photos/videos of a gallery album to the trip (nothing is copied). onlyDuringTrip: just the ones taken while the trip was active. */
    fun linkAlbum(trip: String, bucket: Long, onlyDuringTrip: Boolean): Int {
        val t = trips().firstOrNull { it.name == trip } ?: return 0
        val set = HashSet(sp.getStringSet("ln_$trip", emptySet())!!)
        val before = set.size
        val now = System.currentTimeMillis()
        for (coll in listOf(imgColl, vidColl)) {
            cr.query(coll, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DATE_TAKEN, MediaStore.MediaColumns.DATE_ADDED, MediaStore.MediaColumns.MIME_TYPE),
                "${MediaStore.MediaColumns.BUCKET_ID}=? AND ${MediaStore.MediaColumns.IS_PENDING}=0", arrayOf(bucket.toString()), null)?.use { c ->
                while (c.moveToNext()) {
                    val taken = c.getLong(1).takeIf { it > 0 } ?: (c.getLong(2) * 1000)
                    if (onlyDuringTrip && t.periods.none { p -> taken >= p[0] && taken < (if (p[1] == 0L) now + 86_400_000L else p[1]) }) continue
                    set += Uri.withAppendedPath(coll, c.getLong(0).toString()).toString()
                }
            }
        }
        val ex = HashSet(sp.getStringSet("ex_$trip", emptySet())!!); ex.removeAll(set)
        sp.edit().putStringSet("ln_$trip", set).putStringSet("ex_$trip", ex).apply()
        return set.size - before
    }

    /** Items linked from gallery albums. */
    private fun linked(trip: String): List<MediaItem> {
        val ids = sp.getStringSet("ln_$trip", emptySet())!!
        if (ids.isEmpty()) return emptyList()
        val excluded = sp.getStringSet("ex_$trip", emptySet())!!
        val out = ArrayList<MediaItem>()
        for ((coll, isVideo) in listOf(imgColl to false, vidColl to true)) {
            val mine = ids.filter { it.startsWith(coll.toString() + "/") && it !in excluded }.map { it.substringAfterLast('/') }
            for (chunk in mine.chunked(500)) {
                cr.query(coll, cols, "${MediaStore.MediaColumns._ID} IN (${chunk.joinToString(",")})", null, null)?.use { c ->
                    while (c.moveToNext()) {
                        val taken = c.getLong(1).takeIf { it > 0 } ?: (c.getLong(2) * 1000)
                        out += MediaItem(Uri.withAppendedPath(coll, c.getLong(0).toString()), isVideo, taken, c.getLong(3), c.getString(4) ?: "", linked = true)
                    }
                }
            }
        }
        return out
    }

    // ---------------------------------------------------------------- edits (one copy per original)
    private val edits = ctx.getSharedPreferences("edits", Context.MODE_PRIVATE)
    fun edit(original: Uri): EditState? = edits.getString(original.toString(), null)?.let { runCatching { EditState.fromJson(it) }.getOrNull() }
    fun saveEdit(original: Uri, e: EditState) {
        edits.edit().putString(original.toString(), e.toJson()).apply()
        e.copy?.let { edits.edit().putString("copy:$it", original.toString()).apply() }
    }
    fun originalOf(copy: Uri): Uri? = edits.getString("copy:$copy", null)?.let { Uri.parse(it) }
    /** Forgets the edit (the caller deletes the copy file). */
    fun clearEdit(original: Uri) {
        val e = edit(original)
        edits.edit().remove(original.toString()).apply { e?.copy?.let { remove("copy:$it") } }.apply()
    }

    // ---------------------------------------------------------------- linking picked items (no copies)
    /** Adds MediaStore items to the trip without copying them. Returns how many were new. */
    fun linkUris(trip: String, uris: List<Uri>): Int {
        val set = HashSet(sp.getStringSet("ln_$trip", emptySet())!!)
        val ex = HashSet(sp.getStringSet("ex_$trip", emptySet())!!)
        var n = 0
        for (u in uris) {
            val k = u.toString(); ex -= k; if (set.add(k)) n++
            if (!k.startsWith(vidColl.toString())) rawSibling(u)?.let { r -> ex -= r.toString(); set += r.toString() }
        }
        sp.edit().putStringSet("ln_$trip", set).putStringSet("ex_$trip", ex).apply()
        return n
    }

    /** A gallery (MediaStore) Uri for a picked document, if it is one; null for files from Drive etc. */
    fun mediaUriFor(u: Uri): Uri? = when {
        u.authority == "media" -> u
        u.authority == "com.android.providers.media.documents" -> runCatching { MediaStore.getMediaUri(ctx, u) }.getOrNull()
        else -> null
    }?.let { mu ->
        // normalise to the images/video collection Uri we use everywhere
        val id = mu.lastPathSegment ?: return@let null
        val type = runCatching { cr.getType(mu) }.getOrNull() ?: ""
        Uri.withAppendedPath(if (type.startsWith("video")) vidColl else imgColl, id)
    }

    /** Removes items from the trip's list only (files untouched). */
    fun removeFromTrip(trip: String, items: List<MediaItem>) {
        val ex = HashSet(sp.getStringSet("ex_$trip", emptySet())!!)
        val ln = HashSet(sp.getStringSet("ln_$trip", emptySet())!!)
        for (m in items) for (u in listOfNotNull(m.uri, m.raw)) { ex += u.toString(); ln -= u.toString() }
        sp.edit().putStringSet("ex_$trip", ex).putStringSet("ln_$trip", ln).apply()
    }

    /** "(RELATIVE_PATH LIKE ? ESCAPE '\\' OR …)" matching each folder and its subfolders. */
    private fun folderSelection(dirs: Set<String>): Pair<String, Array<String>> {
        val norm = dirs.map { if (it.endsWith("/")) it else "$it/" }
        val sel = norm.joinToString(" OR ", "(", ")") { "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? ESCAPE '\\'" }
        val args = norm.map { it.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%" }.toTypedArray()
        return sel to args
    }

    data class Folder(val path: String, val count: Int)

    /** Every gallery folder that holds photos or videos (Trip Cam's own trip folders left out), biggest first. */
    fun folders(): List<Folder> {
        val counts = HashMap<String, Int>()
        for (coll in listOf(imgColl, vidColl)) runCatching {
            cr.query(coll, arrayOf(MediaStore.MediaColumns.RELATIVE_PATH), "${MediaStore.MediaColumns.IS_PENDING}=0", null, null)?.use { c ->
                while (c.moveToNext()) { val p = c.getString(0) ?: continue; counts[p] = (counts[p] ?: 0) + 1 }
            }
        }
        return counts.filterKeys { !it.startsWith(ROOT, true) && !it.startsWith(LEGACY_PHOTO, true) && !it.startsWith(LEGACY_VIDEO, true) }
            .map { Folder(it.key, it.value) }.sortedByDescending { it.count }
    }

    /** Photos/videos Samsung Camera / Expert RAW (DCIM/Camera) or the chosen collect folders got since [sinceMs]. */
    fun externalSince(sinceMs: Long): List<Uri> {
        val out = ArrayList<Uri>()
        val (dirSel, dirArgs) = folderSelection(prefs.collectDirs + Prefs.DEFAULT_COLLECT_DIRS)
        val sel = "${MediaStore.MediaColumns.DATE_ADDED}>=? AND $dirSel AND $NOT_OURS AND ${MediaStore.MediaColumns.IS_PENDING}=0"
        for (coll in listOf(imgColl, vidColl)) {
            cr.query(coll, arrayOf(MediaStore.MediaColumns._ID), sel, arrayOf((sinceMs / 1000 - 2).toString()) + dirArgs, null)?.use { c ->
                while (c.moveToNext()) out += Uri.withAppendedPath(coll, c.getLong(0).toString())
            }
        }
        return out
    }

    /** Moves items (after the user granted write access) into the trip's folders. Returns how many moved. */
    fun moveInto(trip: String, uris: List<Uri>): Int = uris.size - renameFiles(trip, uris).size

    /** Recording date stored inside a video file (e.g. "20261214T053000.000Z"). */
    private fun videoTime(uri: Uri): Long = runCatching {
        val r = android.media.MediaMetadataRetriever()
        try {
            r.setDataSource(ctx, uri)
            val d = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DATE) ?: return@runCatching 0L
            val f = SimpleDateFormat("yyyyMMdd'T'HHmmss", Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
            val t = f.parse(d.take(15))?.time ?: 0L
            if (t < 946_684_800_000L) 0L else t      // ignore the 1904/1970 placeholder dates some apps write
        } finally { r.release() }
    }.getOrDefault(0L)

    private fun exifTime(uri: Uri): Long = runCatching {
        cr.openInputStream(uri)!!.use { ExifInterface(it).dateTimeOriginal ?: 0L }
    }.getOrDefault(0L)

    companion object {
        /** Trip Cam's own folder; one subfolder per trip. */
        const val ROOT = "DCIM/TripCam/"
        const val LEGACY_PHOTO = "Pictures/TripCam/"
        const val LEGACY_VIDEO = "Movies/TripCam/"
        private val NOT_OURS = "${MediaStore.MediaColumns.RELATIVE_PATH} NOT LIKE '$ROOT%'"
        val imgColl: Uri = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val vidColl: Uri = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        fun safe(s: String) = s.trim().replace(Regex("[\\\\/:*?\"<>|]"), "-").ifBlank { "Trip" }.take(60)
        fun stamp(t: Long): String = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(t)
        /** trip name as used at the start of file names: "Japan 2026" -> "Japan_2026" */
        fun tag(trip: String) = trip.trim().replace(Regex("\\s+"), "_")
    }
}
