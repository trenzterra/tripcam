package com.trenzterra.tripcam

import android.content.Context
import android.location.Geocoder
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import java.util.Locale
import kotlin.math.roundToInt

/** Everything worth showing about a photo/video: file, folder, camera settings, location. */
data class MediaInfo(
    val rows: List<Pair<String, String>>,
    val lat: Double?, val lon: Double?,
    val place: String?,
)

object MediaInfoReader {
    fun read(ctx: Context, m: MediaItem): MediaInfo {
        val cr = ctx.contentResolver
        val rows = ArrayList<Pair<String, String>>()
        var path = ""; var name = m.name; var size = 0L; var w = 0; var h = 0
        runCatching {
            cr.query(m.uri, arrayOf(MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.WIDTH, MediaStore.MediaColumns.HEIGHT), null, null, null)?.use { c ->
                if (c.moveToFirst()) { path = c.getString(0) ?: ""; name = c.getString(1) ?: name; size = c.getLong(2); w = c.getInt(3); h = c.getInt(4) }
            }
        }
        rows += "File" to name
        rows += "Saved in" to "Internal storage/$path"
        rows += "Size" to "%.1f MB".format(size / 1e6) + if (w > 0) " · ${w}×${h} (%.1f MP)".format(w * h / 1e6) else ""
        m.raw?.let { r ->
            runCatching { cr.query(r, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) rows += "RAW file" to "${c.getString(0)} · %.1f MB (edits use this)".format(c.getLong(1) / 1e6) } }
        }
        rows += "Taken" to java.text.SimpleDateFormat("EEE d MMM yyyy, HH:mm:ss", Locale.getDefault()).format(m.taken)
        rows += "Source" to when { m.editOf != null -> "Edited copy (the original is kept; Edit → Revert restores it)"; m.collected -> "Samsung Camera / Expert RAW"; m.linked -> "Linked from a gallery album"; m.name.startsWith("IMP_") -> "Imported copy"; else -> "Trip Cam" }

        var lat: Double? = null; var lon: Double? = null
        // the original file (with location) needs ACCESS_MEDIA_LOCATION; fall back to the redacted one
        val original = runCatching { MediaStore.setRequireOriginal(m.uri) }.getOrDefault(m.uri)
        if (!m.isVideo) {
            val ex = runCatching { cr.openInputStream(original)!!.use { ExifInterface(it) } }
                .recoverCatching { cr.openInputStream(m.uri)!!.use { ExifInterface(it) } }.getOrNull()
            if (ex != null) {
                val make = ex.getAttribute(ExifInterface.TAG_MAKE); val model = ex.getAttribute(ExifInterface.TAG_MODEL)
                if (model != null) rows += "Camera" to listOfNotNull(make?.takeIf { !model.startsWith(it, true) }, model).joinToString(" ")
                ex.getAttribute(ExifInterface.TAG_SOFTWARE)?.let { rows += "App" to it }
                val parts = ArrayList<String>()
                ex.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, 0.0).takeIf { it > 0 }?.let { parts += "%.1fmm".format(it) }
                ex.getAttributeInt(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, 0).takeIf { it > 0 }?.let { parts += "(${it}mm equiv.)" }
                ex.getAttributeDouble(ExifInterface.TAG_F_NUMBER, 0.0).takeIf { it > 0 }?.let { parts += "f/%.1f".format(it) }
                ex.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0).takeIf { it > 0 }?.let {
                    parts += if (it >= 0.5) "%.1fs".format(it) else "1/${(1 / it).roundToInt()}s"
                }
                (ex.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY))?.let { parts += "ISO $it" }
                if (parts.isNotEmpty()) rows += "Exposure" to parts.joinToString("  ")
                ex.getAttributeDouble(ExifInterface.TAG_EXPOSURE_BIAS_VALUE, Double.NaN).takeIf { !it.isNaN() && it != 0.0 }?.let { rows += "EV" to "%+.1f".format(it) }
                ex.getAttributeInt(ExifInterface.TAG_FLASH, -1).takeIf { it >= 0 }?.let { rows += "Flash" to if (it and 1 == 1) "Fired" else "Off" }
                ex.getAttributeInt(ExifInterface.TAG_WHITE_BALANCE, -1).takeIf { it >= 0 }?.let { rows += "White balance" to if (it == 0) "Auto" else "Manual" }
                ex.latLong?.let { lat = it[0]; lon = it[1] }
                ex.getAttributeDouble(ExifInterface.TAG_GPS_ALTITUDE, Double.NaN).takeIf { !it.isNaN() }?.let { rows += "Altitude" to "%.0f m".format(it) }
            }
        } else {
            runCatching {
                val r = MediaMetadataRetriever()
                try {
                    r.setDataSource(ctx, original)
                    r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.let { rows += "Length" to "%d:%02d".format(it / 60000, (it / 1000) % 60) }
                    val vw = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH); val vh = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                    val fps = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)?.toFloatOrNull()
                    if (vw != null) rows += "Video" to "${vw}×${vh}" + (fps?.let { " · %.0f fps".format(it) } ?: "")
                    r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull()?.let { rows += "Bitrate" to "%.0f Mbps".format(it / 1e6) }
                    // "+01.3521+103.8198/"
                    r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_LOCATION)?.let { s ->
                        Regex("([+-]\\d+\\.?\\d*)([+-]\\d+\\.?\\d*)").find(s)?.let { lat = it.groupValues[1].toDouble(); lon = it.groupValues[2].toDouble() }
                    }
                } finally { r.release() }
            }
        }
        var place: String? = null
        if (lat != null && lon != null) {
            rows += "Location" to "%.5f, %.5f".format(lat, lon)
            place = runCatching {
                @Suppress("DEPRECATION")
                Geocoder(ctx, Locale.getDefault()).getFromLocation(lat!!, lon!!, 1)?.firstOrNull()?.let { a ->
                    listOfNotNull(a.featureName?.takeIf { f -> f != a.thoroughfare && f.any { ch -> ch.isLetter() } }, a.thoroughfare, a.subLocality ?: a.locality, a.adminArea, a.countryName)
                        .distinct().joinToString(", ")
                }
            }.getOrNull()
            place?.let { rows += "Place" to it }
        } else rows += "Location" to "Not recorded"
        return MediaInfo(rows, lat, lon, place)
    }
}
