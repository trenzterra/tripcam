package com.trenzterra.tripcam

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.trenzterra.tripcam.Ui.dp
import com.trenzterra.tripcam.Ui.lp
import java.util.concurrent.Executors

/**
 * In-app picker over the phone's gallery. Returns MediaStore Uris (which stay valid), so the trip
 * can link to the originals instead of copying them. Result extra "uris": ArrayList<String>.
 */
class PickerActivity : AppCompatActivity() {
    private data class Item(val uri: Uri, val isVideo: Boolean, val taken: Long, val bucket: Long, val bucketName: String, val duration: Long,
                            val name: String = "", var hasRaw: Boolean = false)

    private val io = Executors.newFixedThreadPool(3)
    private val cache = LruCache<String, Bitmap>(400)
    private var all = listOf<Item>()
    private var shown = listOf<Item>()
    private val selected = LinkedHashSet<Uri>()
    private var bucket: Long? = null
    private lateinit var albums: LinearLayout
    private lateinit var addBtn: TextView
    private val adapter = Adapter()

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val root = Ui.col(this, 12).apply { setBackgroundColor(Ui.BG); setPadding(dp(12), dp(20), dp(12), 0) }
        val header = Ui.row(this, 8)
        header.addView(Ui.text(this, "Cancel", 14f, Ui.TEXT, true).apply {
            gravity = Gravity.CENTER; background = Ui.round(this@PickerActivity, Ui.SURFACE, 22); minHeight = dp(44); setPadding(dp(16), 0, dp(16), 0)
            setOnClickListener { finish() }
        })
        header.addView(View(this), lp(0, 1, 1f))
        addBtn = Ui.text(this, "Add", 14f, Ui.ON_ACCENT, true).apply {
            gravity = Gravity.CENTER; background = Ui.round(this@PickerActivity, Ui.ACCENT, 22); minHeight = dp(44); setPadding(dp(18), 0, dp(18), 0)
            setOnClickListener {
                setResult(RESULT_OK, Intent().putStringArrayListExtra("uris", ArrayList(selected.map { it.toString() })))
                finish()
            }
        }
        header.addView(addBtn)
        root.addView(header)
        root.addView(Ui.text(this, "Tap to select. Nothing is copied: the trip links to your originals.", 12f, Ui.MUTED))
        albums = Ui.row(this, 8)
        root.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(albums) }, lp())
        val rv = RecyclerView(this).apply { layoutManager = GridLayoutManager(this@PickerActivity, 4); adapter = this@PickerActivity.adapter }
        root.addView(rv, lp(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        updateAdd()
        io.execute {
            val items = load()
            runOnUiThread { all = items; buildAlbums(); apply() }
        }
    }

    override fun onDestroy() { super.onDestroy(); io.shutdownNow() }

    private fun load(): List<Item> {
        val out = ArrayList<Item>()
        val cols = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DATE_TAKEN, MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.BUCKET_ID, MediaStore.MediaColumns.BUCKET_DISPLAY_NAME, MediaStore.MediaColumns.DURATION, MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.DISPLAY_NAME)
        for ((coll, v) in listOf(TripStore.imgColl to false, TripStore.vidColl to true)) {
            contentResolver.query(coll, cols, "${MediaStore.MediaColumns.IS_PENDING}=0", null, null)?.use { c ->
                while (c.moveToNext()) {
                    out += Item(Uri.withAppendedPath(coll, c.getLong(0).toString()), v, c.getLong(1).takeIf { it > 0 } ?: (c.getLong(2) * 1000),
                        c.getLong(3), c.getString(4) ?: "Other", c.getLong(5), c.getString(7) ?: "")
                }
            }
        }
        // a RAW+JPEG pair shows once (the JPEG, tagged RAW); the trip links both
        val drop = HashSet<Uri>()
        for ((_, g) in out.filter { !it.isVideo }.groupBy { it.bucket to it.name.substringBeforeLast('.').lowercase() }) {
            val dng = g.firstOrNull { it.name.endsWith(".dng", true) } ?: continue
            val jpg = g.firstOrNull { !it.name.endsWith(".dng", true) } ?: continue
            jpg.hasRaw = true; drop += dng.uri
        }
        return out.filter { it.uri !in drop }.sortedByDescending { it.taken }
    }

    private fun buildAlbums() {
        albums.removeAllViews()
        val groups = all.groupBy { it.bucket }.entries.sortedByDescending { it.value.size }
        fun chip(label: String, id: Long?) = Ui.pill(this, label, bucket == id, 36, 18, 13f) { bucket = id; buildAlbums(); apply() }.apply {
            if (bucket != id) background = Ui.round(this@PickerActivity, Ui.SURFACE, 18); setPadding(dp(14), 0, dp(14), 0)
        }
        albums.addView(chip("All (${all.size})", null))
        for ((id, items) in groups) albums.addView(chip("${items.first().bucketName} (${items.size})", id))
    }

    private fun apply() { shown = if (bucket == null) all else all.filter { it.bucket == bucket }; adapter.notifyDataSetChanged() }

    private fun updateAdd() { addBtn.text = if (selected.isEmpty()) "Add" else "Add ${selected.size}"; addBtn.alpha = if (selected.isEmpty()) 0.5f else 1f; addBtn.isEnabled = selected.isNotEmpty() }

    inner class Holder(val frame: FrameLayout, val img: ImageView, val tick: TextView, val tag: TextView) : RecyclerView.ViewHolder(frame)

    inner class Adapter : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = shown.size
        override fun onCreateViewHolder(p: ViewGroup, t: Int): Holder {
            val f = FrameLayout(this@PickerActivity).apply { layoutParams = ViewGroup.LayoutParams(-1, dp(110)); setPadding(dp(1), dp(1), dp(1), dp(1)) }
            val img = ImageView(this@PickerActivity).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(Ui.SURFACE) }
            f.addView(img, FrameLayout.LayoutParams(-1, -1))
            val tag = Ui.text(this@PickerActivity, "", 10f, Ui.TEXT, true).apply { background = Ui.round(this@PickerActivity, 0xA6000000.toInt(), 4); setPadding(dp(5), dp(2), dp(5), dp(2)) }
            f.addView(tag, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START).apply { setMargins(dp(4), 0, 0, dp(4)) })
            val tick = Ui.text(this@PickerActivity, "✓", 14f, Ui.ON_ACCENT, true).apply { gravity = Gravity.CENTER; background = Ui.round(this@PickerActivity, Ui.ACCENT, 13) }
            f.addView(tick, FrameLayout.LayoutParams(dp(26), dp(26), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(6), dp(6), 0) })
            return Holder(f, img, tick, tag)
        }
        override fun onBindViewHolder(h: Holder, pos: Int) {
            val m = shown[pos]; val key = m.uri.toString()
            h.img.tag = key; h.img.setImageBitmap(cache.get(key))
            if (cache.get(key) == null) io.execute {
                val bmp = runCatching { contentResolver.loadThumbnail(m.uri, Size(256, 256), null) }.getOrNull() ?: return@execute
                cache.put(key, bmp); runOnUiThread { if (h.img.tag == key) h.img.setImageBitmap(bmp) }
            }
            val sel = m.uri in selected
            h.tick.visibility = if (sel) View.VISIBLE else View.GONE
            h.img.alpha = if (sel) 0.6f else 1f
            h.tag.text = when { m.isVideo -> "▶ %d:%02d".format(m.duration / 60000, (m.duration / 1000) % 60); m.hasRaw -> "RAW+JPG"; m.name.endsWith(".dng", true) -> "RAW"; else -> "" }
            h.tag.visibility = if (h.tag.text.isNotEmpty()) View.VISIBLE else View.GONE
            h.frame.setOnClickListener {
                if (!selected.add(m.uri)) selected.remove(m.uri)
                notifyItemChanged(h.bindingAdapterPosition); updateAdd()
            }
        }
    }
}
