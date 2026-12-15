package com.trenzterra.tripcam

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Copies every photo and video of a trip into a folder, or packs them into one ZIP file. */
class Exporter(private val ctx: Context) {
    @Volatile var cancelled = false

    data class Progress(val done: Int, val total: Int, val bytes: Long, val name: String)

    private fun mimeOf(m: MediaItem) = ctx.contentResolver.getType(m.uri) ?: if (m.isVideo) "video/mp4" else "image/jpeg"

    private fun sizeOf(m: MediaItem): Long = runCatching {
        ctx.contentResolver.query(m.uri, arrayOf(MediaStore.MediaColumns.SIZE), null, null, null)?.use { if (it.moveToFirst()) it.getLong(0) else 0L } ?: 0L
    }.getOrDefault(0L)

    fun totalBytes(items: List<MediaItem>) = expand(items).sumOf { sizeOf(it) }

    /** a RAW+JPEG pair exports as both files */
    fun expand(items: List<MediaItem>): List<MediaItem> = items.flatMap { m ->
        listOf(m) + listOfNotNull(m.raw?.let { r ->
            val n = runCatching { ctx.contentResolver.query(r, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null } }.getOrNull()
            MediaItem(r, false, m.taken, 0, n ?: (m.name.substringBeforeLast('.') + ".dng"))
        })
    }

    /** Unique file names inside the export (two cameras can both make IMG_0001.jpg). */
    private fun names(items: List<MediaItem>): List<String> {
        val used = HashSet<String>()
        return items.map { m ->
            val raw = m.name.ifBlank { (if (m.isVideo) "VID_" else "IMG_") + TripStore.stamp(m.taken) + if (m.isVideo) ".mp4" else ".jpg" }
            val base = raw.substringBeforeLast('.'); val ext = raw.substringAfterLast('.', "")
            var n = raw; var i = 2
            while (!used.add(n.lowercase())) { n = "$base ($i)" + (if (ext.isNotEmpty()) ".$ext" else ""); i++ }
            n
        }
    }

    private fun copy(input: InputStream, out: java.io.OutputStream, onBytes: (Long) -> Unit) {
        val buf = ByteArray(1 shl 20)
        while (true) {
            if (cancelled) throw InterruptedException("Export cancelled")
            val r = input.read(buf); if (r < 0) break
            out.write(buf, 0, r); onBytes(r.toLong())
        }
    }

    /** Writes a ZIP to [dest] (from a Save-as picker). Photos/videos are already compressed, so they're stored as-is (fast). */
    fun zip(trip: String, input: List<MediaItem>, dest: Uri, progress: (Progress) -> Unit) {
        val items = expand(input)
        val names = names(items)
        var bytes = 0L
        ctx.contentResolver.openOutputStream(dest, "w")!!.buffered(1 shl 20).use { os ->
            ZipOutputStream(os).use { zos ->
                zos.setLevel(0)
                items.forEachIndexed { i, m ->
                    progress(Progress(i, items.size, bytes, names[i]))
                    val e = ZipEntry("$trip/${if (m.isVideo) "Videos" else if (m.isDng) "RAW" else "Photos"}/${names[i]}")
                    e.time = m.taken
                    zos.putNextEntry(e)
                    ctx.contentResolver.openInputStream(m.uri)?.use { copy(it, zos) { b -> bytes += b } }
                    zos.closeEntry()
                }
            }
        }
        progress(Progress(items.size, items.size, bytes, ""))
    }

    /** Copies everything into a new "<trip>" folder inside the folder the user picked. */
    fun toFolder(trip: String, input: List<MediaItem>, tree: Uri, progress: (Progress) -> Unit) {
        val items = expand(input)
        val cr = ctx.contentResolver
        val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val tripDir = DocumentsContract.createDocument(cr, root, DocumentsContract.Document.MIME_TYPE_DIR, trip)
            ?: throw IllegalStateException("Couldn't create a folder there")
        val photos by lazy { DocumentsContract.createDocument(cr, tripDir, DocumentsContract.Document.MIME_TYPE_DIR, "Photos")!! }
        val videos by lazy { DocumentsContract.createDocument(cr, tripDir, DocumentsContract.Document.MIME_TYPE_DIR, "Videos")!! }
        val raws by lazy { DocumentsContract.createDocument(cr, tripDir, DocumentsContract.Document.MIME_TYPE_DIR, "RAW")!! }
        val names = names(items)
        var bytes = 0L
        items.forEachIndexed { i, m ->
            progress(Progress(i, items.size, bytes, names[i]))
            val doc = DocumentsContract.createDocument(cr, if (m.isVideo) videos else if (m.isDng) raws else photos, mimeOf(m), names[i])
                ?: throw IllegalStateException("Couldn't create ${names[i]}")
            cr.openOutputStream(doc, "w")!!.use { o -> cr.openInputStream(m.uri)?.use { copy(it, o) { b -> bytes += b } } }
        }
        progress(Progress(items.size, items.size, bytes, ""))
    }
}
