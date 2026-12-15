package com.trenzterra.tripcam

import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.util.LruCache
import android.util.Size
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.trenzterra.tripcam.Ui.dp
import com.trenzterra.tripcam.Ui.lp
import java.util.concurrent.Executors

class TripActivity : AppCompatActivity() {
    private lateinit var store: TripStore
    private lateinit var trip: String
    private lateinit var info: TextView
    private lateinit var filters: android.widget.LinearLayout
    private val io = Executors.newFixedThreadPool(3)
    private val cache = LruCache<String, Bitmap>(300)
    private var all = listOf<MediaItem>()
    private var shown = listOf<MediaItem>()
    private var filter = 0
    private val adapter = Adapter()

    private val inAppPicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val list = r.data?.getStringArrayListExtra("uris") ?: return@registerForActivityResult
        val uris = list.map { android.net.Uri.parse(it) }
        io.execute {
            val n = store.linkUris(trip, uris)
            runOnUiThread { Toast.makeText(this, "Added $n to $trip (linked, no copies)", Toast.LENGTH_LONG).show(); filter = 0; renderFilters(); reload() }
        }
    }
    private val filePicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> importUris(uris) }

    private fun openPicker() {
        if (!hasMediaAccess()) { pendingAfterPerm = { openPicker() }; askMedia(); return }
        inAppPicker.launch(Intent(this, PickerActivity::class.java))
    }

    /** Gallery files are linked; anything else (Drive, USB…) has to be copied in. */
    private fun importUris(uris: List<android.net.Uri>) {
        if (uris.isEmpty()) return
        io.execute {
            val media = uris.mapNotNull { store.mediaUriFor(it) }
            val others = uris.filter { store.mediaUriFor(it) == null }
            val linked = store.linkUris(trip, media)
            val r = if (others.isNotEmpty()) store.import(trip, others) else null
            runOnUiThread {
                val parts = ArrayList<String>()
                if (media.isNotEmpty()) parts += "Linked $linked"
                if (r != null) parts += "copied ${r.added} from outside the gallery" + if (r.failed > 0) " (${r.failed} failed: ${r.error})" else ""
                Toast.makeText(this, parts.joinToString(", "), Toast.LENGTH_LONG).show(); filter = 0; renderFilters(); reload()
            }
        }
    }

    private var pendingAfterPerm: (() -> Unit)? = null
    private fun hasMediaAccess() = checkSelfPermission(android.Manifest.permission.READ_MEDIA_IMAGES) == android.content.pm.PackageManager.PERMISSION_GRANTED
    private fun askMedia() = mediaPerms.launch(arrayOf(android.Manifest.permission.READ_MEDIA_IMAGES, android.Manifest.permission.READ_MEDIA_VIDEO))

    // ---- delete (to Samsung's Recycle bin, so it can be undone for 30 days)
    private var pendingDelete: List<MediaItem> = emptyList()
    private val trashRequest = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
        if (res.resultCode != RESULT_OK) return@registerForActivityResult
        val items = pendingDelete
        io.execute {
            for (m in items) { m.editOf?.let { store.clearEdit(it) }; store.edit(m.uri)?.copy?.let { c -> runCatching { contentResolver.delete(c, null, null) }; store.clearEdit(m.uri) } }
            store.removeFromTrip(trip, items.filter { it.external })
            runOnUiThread { Toast.makeText(this, "Moved ${items.size} to the Recycle bin", Toast.LENGTH_SHORT).show(); exitSelection(); reload() }
        }
    }

    private fun deleteSelected() {
        val items = all.filter { it.uri in selected }
        if (items.isEmpty()) return
        val externals = items.count { it.external }
        android.app.AlertDialog.Builder(this).setTitle("Delete ${items.size} ${if (items.size == 1) "item" else "items"}?")
            .setMessage("They go to the gallery's Recycle bin (restorable for 30 days)." +
                (if (externals > 0) "\n\n$externals of them are originals in your gallery (Samsung Camera or albums), not just in this trip. Use 'Remove' to only take them out of the trip." else ""))
            .setPositiveButton("Delete") { _, _ ->
                pendingDelete = items
                val pi = android.provider.MediaStore.createTrashRequest(contentResolver, items.flatMap { listOfNotNull(it.uri, it.raw) }, true)
                trashRequest.launch(androidx.activity.result.IntentSenderRequest.Builder(pi.intentSender).build())
            }.setNegativeButton("Cancel", null).show()
    }

    private var pendingMove: List<android.net.Uri> = emptyList()
    private val writeRequest = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
        if (res.resultCode != RESULT_OK) return@registerForActivityResult
        val uris = pendingMove
        io.execute {
            val n = store.moveInto(trip, uris)
            runOnUiThread { Toast.makeText(this, "Moved $n into the $trip folder", Toast.LENGTH_SHORT).show(); if (selecting) exitSelection(); reload() }
        }
    }

    private lateinit var moveBtn: TextView
    private lateinit var normalBars: List<android.view.View>
    private lateinit var selBar: android.widget.LinearLayout
    private lateinit var selCount: TextView
    private var selecting = false
    private val selected = LinkedHashSet<android.net.Uri>()

    private fun enterSelection() { selecting = true; selected.clear(); normalBars.forEach { it.visibility = android.view.View.GONE }; selBar.visibility = android.view.View.VISIBLE; updateSel() }
    private fun exitSelection() { selecting = false; selected.clear(); selBar.visibility = android.view.View.GONE; normalBars[1].visibility = android.view.View.VISIBLE; apply() }
    private fun updateSel() { selCount.text = "${selected.size} selected"; adapter.notifyDataSetChanged() }
    override fun onBackPressed() { if (selecting) exitSelection() else super.onBackPressed() }

    // ---- gallery albums
    private val mediaPerms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        if (r[android.Manifest.permission.READ_MEDIA_IMAGES] == true) { (pendingAfterPerm ?: { chooseAlbum() }).invoke(); pendingAfterPerm = null }
        else Toast.makeText(this, "Allow full access to photos and videos to add gallery albums.", Toast.LENGTH_LONG).show()
    }

    private fun chooseAlbum() {
        if (!hasMediaAccess()) { pendingAfterPerm = { chooseAlbum() }; askMedia(); return }
        io.execute {
            val albums = runCatching { store.albums() }.getOrDefault(emptyList())
            runOnUiThread {
                if (albums.isEmpty()) { Toast.makeText(this, "No gallery albums found", Toast.LENGTH_SHORT).show(); return@runOnUiThread }
                android.app.AlertDialog.Builder(this).setTitle("Gallery albums")
                    .setItems(albums.map { "${it.name}  (${it.count})" }.toTypedArray()) { _, i -> chooseRange(albums[i]) }.show()
            }
        }
    }

    private fun chooseRange(a: TripStore.Album) {
        android.app.AlertDialog.Builder(this).setTitle("From ${a.name}")
            .setItems(arrayOf("Only shots taken while $trip was active", "Everything in ${a.name} (${a.count})")) { _, i ->
                io.execute {
                    val n = runCatching { store.linkAlbum(trip, a.id, onlyDuringTrip = i == 0) }.getOrDefault(0)
                    runOnUiThread {
                        Toast.makeText(this, if (n > 0) "Added $n from ${a.name}" else "Nothing new to add from ${a.name}" +
                            (if (i == 0) " for the time this trip was active" else ""), Toast.LENGTH_LONG).show()
                        reload()
                    }
                }
            }.show()
    }

    // ---- export
    private val zipPicker = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) runExport("ZIP") { ex, items, cb -> ex.zip(trip, items, uri, cb) }
    }
    private val folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) runExport("folder") { ex, items, cb -> ex.toFolder(trip, items, uri, cb) }
    }

    private fun runExport(kind: String, job: (Exporter, List<MediaItem>, (Exporter.Progress) -> Unit) -> Unit) {
        val items = all.toList()
        val ex = Exporter(this)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val bar = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = items.size }
        val txt = Ui.text(this, "Preparing…", 13f, android.graphics.Color.DKGRAY)
        val box = Ui.col(this, 10).apply { setPadding(dp(24), dp(16), dp(24), dp(8)); addView(bar); addView(txt) }
        val dlg = android.app.AlertDialog.Builder(this).setTitle("Exporting $trip").setView(box).setCancelable(false)
            .setNegativeButton("Cancel") { _, _ -> ex.cancelled = true }.show()
        io.execute {
            val total = ex.totalBytes(items)
            val r = runCatching {
                job(ex, items) { p ->
                    runOnUiThread {
                        bar.max = p.total; bar.progress = p.done
                        txt.text = "${p.done} of ${p.total} · %.0f of %.0f MB".format(p.bytes / 1e6, total / 1e6) + if (p.name.isNotEmpty()) "\n${p.name}" else ""
                    }
                }
            }
            runOnUiThread {
                window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                runCatching { dlg.dismiss() }
                r.onSuccess { Toast.makeText(this, "Exported ${items.size} items to $kind", Toast.LENGTH_LONG).show() }
                 .onFailure { Toast.makeText(this, if (ex.cancelled) "Export cancelled" else "Export failed: ${it.message}", Toast.LENGTH_LONG).show() }
            }
        }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        store = TripStore(this)
        trip = intent.getStringExtra("trip") ?: store.activeOrDefault()
        val root = Ui.col(this, 14).apply { setBackgroundColor(Ui.BG); setPadding(dp(16), dp(20), dp(16), 0) }
        val header = Ui.row(this, 8)
        header.addView(Ui.text(this, "‹", 26f).apply {
            gravity = Gravity.CENTER; background = Ui.round(this@TripActivity, Ui.SURFACE, 22); contentDescription = "Back"
            setOnClickListener { finish() }
        }, lp(dp(44), dp(44)))
        header.addView(android.view.View(this), lp(0, 1, 1f))
        header.addView(Ui.text(this, "Select", 13f, Ui.TEXT, true).apply {
            gravity = Gravity.CENTER; background = Ui.round(this@TripActivity, Ui.SURFACE, 22); setPadding(dp(14), 0, dp(14), 0); minHeight = dp(44)
            setOnClickListener { if (selecting) exitSelection() else enterSelection() }
        })
        header.addView(Ui.text(this, "Shoot here", 13f, Ui.TEXT, true).apply {
            gravity = Gravity.CENTER; background = Ui.round(this@TripActivity, Ui.SURFACE, 22); setPadding(dp(14), 0, dp(14), 0); minHeight = dp(44)
            setOnClickListener { store.active = trip; Toast.makeText(this@TripActivity, "New photos go to $trip", Toast.LENGTH_SHORT).show() }
        })
        header.addView(Ui.text(this, "+ Add", 14f, Ui.ON_ACCENT, true).apply {
            gravity = Gravity.CENTER; background = Ui.round(this@TripActivity, Ui.ACCENT, 22); setPadding(dp(16), 0, dp(16), 0); minHeight = dp(44)
            setOnClickListener {
                android.app.AlertDialog.Builder(this@TripActivity).setTitle("Add to $trip (linked, no copies)")
                    .setItems(arrayOf("Pick photos & videos", "Add a whole gallery album", "Browse files")) { _, i ->
                        when (i) { 0 -> openPicker(); 1 -> chooseAlbum(); else -> filePicker.launch(arrayOf("image/*", "video/*")) }
                    }.show()
            }
        })
        root.addView(header)
        root.addView(Ui.text(this, trip, 28f, Ui.TEXT, true))
        info = Ui.text(this, "", 13f, Ui.MUTED)
        root.addView(info)
        filters = Ui.row(this, 8)
        root.addView(filters)
        moveBtn = Ui.text(this, "", 13f, Ui.TEXT, true).apply {
            gravity = Gravity.CENTER; background = Ui.round(this@TripActivity, Ui.SURFACE, 12); minHeight = dp(44); visibility = android.view.View.GONE
            setOnClickListener {
                val items = all.filter { it.collected || it.linked }.flatMap { listOfNotNull(it.uri, it.raw) }
                if (items.isEmpty()) return@setOnClickListener
                pendingMove = items
                val pi = android.provider.MediaStore.createWriteRequest(contentResolver, items)
                writeRequest.launch(androidx.activity.result.IntentSenderRequest.Builder(pi.intentSender).build())
            }
        }
        root.addView(moveBtn, lp())
        val exportRow = Ui.row(this, 8)
        fun exportBtn(label: String, click: () -> Unit) = Ui.text(this, label, 13f, Ui.TEXT, true).apply {
            gravity = Gravity.CENTER; background = Ui.round(this@TripActivity, Ui.SURFACE, 12); minHeight = dp(44); setOnClickListener { click() }
        }
        exportRow.addView(exportBtn("⇩ Export as ZIP") {
            if (all.isEmpty()) return@exportBtn
            zipPicker.launch("${trip.replace(' ', '_')}_${java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).format(System.currentTimeMillis())}.zip")
        }, lp(0, -2, 1f))
        exportRow.addView(exportBtn("⇩ Copy to folder") { if (all.isNotEmpty()) folderPicker.launch(null) }, lp(0, -2, 1f))
        root.addView(exportRow, lp())
        normalBars = listOf(moveBtn, exportRow)
        selBar = Ui.col(this, 8).apply { visibility = android.view.View.GONE }
        selCount = Ui.text(this, "", 13f, Ui.TEXT, true)
        val quick = Ui.row(this, 8)
        fun sb(label: String, accent: Boolean = false, click: () -> Unit) = Ui.text(this, label, 13f, if (accent) Ui.ON_ACCENT else Ui.TEXT, true).apply {
            gravity = Gravity.CENTER; background = Ui.round(this@TripActivity, if (accent) Ui.RED else Ui.SURFACE, 12); minHeight = dp(44)
            setPadding(dp(10), 0, dp(10), 0); setOnClickListener { click() }
        }
        quick.addView(selCount, lp(0, -2, 1f))
        quick.addView(sb("All") { selected.clear(); shown.forEach { selected += it.uri }; updateSel() })
        quick.addView(sb("Old copies") {
            // copies made by earlier versions' import (IMP_…): handy for cleaning up duplicates
            selected.clear(); all.filter { it.name.startsWith("IMP_") }.forEach { selected += it.uri }; updateSel()
            if (selected.isEmpty()) Toast.makeText(this, "No imported copies in this trip", Toast.LENGTH_SHORT).show()
        })
        val acts = Ui.row(this, 8)
        acts.addView(sb("Remove from trip") {
            val items = all.filter { it.uri in selected }
            val ext = items.filter { it.external }
            if (ext.isEmpty()) { Toast.makeText(this, "Only linked items can be removed; files in the trip folder need Delete", Toast.LENGTH_LONG).show(); return@sb }
            store.removeFromTrip(trip, ext); Toast.makeText(this, "Removed ${ext.size} from $trip (still in your gallery)", Toast.LENGTH_SHORT).show(); exitSelection(); reload()
        }, lp(0, -2, 1f))
        acts.addView(sb("Move here") {
            val items = all.filter { it.uri in selected && it.external }.flatMap { listOfNotNull(it.uri, it.raw) }
            if (items.isEmpty()) { Toast.makeText(this, "Those are already in the trip folder", Toast.LENGTH_SHORT).show(); return@sb }
            pendingMove = items
            val pi = android.provider.MediaStore.createWriteRequest(contentResolver, items)
            writeRequest.launch(androidx.activity.result.IntentSenderRequest.Builder(pi.intentSender).build())
        }, lp(0, -2, 1f))
        acts.addView(sb("Delete", accent = true) { deleteSelected() }, lp(0, -2, 1f))
        selBar.addView(quick, lp()); selBar.addView(acts, lp())
        root.addView(selBar, lp())
        val rv = RecyclerView(this).apply { layoutManager = GridLayoutManager(this@TripActivity, 4); adapter = this@TripActivity.adapter; clipToPadding = false; setPadding(0, 0, 0, dp(24)) }
        root.addView(rv, lp(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        renderFilters()
    }

    override fun onResume() { super.onResume(); reload() }

    private fun renderFilters() {
        filters.removeAllViews()
        listOf("All", "Photos", "Videos", "Samsung", "Edited").forEachIndexed { i, s ->
            filters.addView(Ui.pill(this, s, i == filter, 36, 18, 13f) { filter = i; renderFilters(); apply() }.apply {
                if (i != filter) background = Ui.round(this@TripActivity, Ui.SURFACE, 18); setPadding(dp(14), 0, dp(14), 0) })
        }
    }

    private fun reload() = io.execute {
        val m = runCatching { store.media(trip) }.getOrDefault(emptyList())
        runOnUiThread { all = m; apply() }
    }

    private fun apply() {
        shown = when (filter) { 1 -> all.filter { !it.isVideo }; 2 -> all.filter { it.isVideo }; 3 -> all.filter { it.collected }; 4 -> all.filter { it.editOf != null }; else -> all }
        val v = all.count { it.isVideo }
        val c = all.count { it.collected }
        val l = all.count { it.linked && !it.collected }
        info.text = "${all.size - v} photos · $v videos" + (if (c > 0) " · $c from Samsung Camera / Expert RAW" else "") + (if (l > 0) " · $l from gallery albums" else "")
        moveBtn.text = "Move ${c + l} linked shots into the trip folder"
        moveBtn.visibility = if (c + l > 0 && !selecting) android.view.View.VISIBLE else android.view.View.GONE
        adapter.notifyDataSetChanged()
    }

    inner class Holder(val frame: FrameLayout, val img: ImageView, val tag: TextView, val tick: TextView) : RecyclerView.ViewHolder(frame)

    inner class Adapter : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = shown.size
        override fun onCreateViewHolder(p: ViewGroup, t: Int): Holder {
            val size = p.width / 4
            val f = FrameLayout(this@TripActivity).apply { layoutParams = ViewGroup.LayoutParams(-1, (size * 4 / 3).coerceAtLeast(dp(80))); setPadding(dp(1), dp(1), dp(1), dp(1)) }
            val img = ImageView(this@TripActivity).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(Ui.SURFACE) }
            f.addView(img, FrameLayout.LayoutParams(-1, -1))
            val tag = Ui.text(this@TripActivity, "", 10f, Ui.TEXT, true).apply { background = Ui.round(this@TripActivity, 0xA6000000.toInt(), 4); setPadding(dp(5), dp(2), dp(5), dp(2)) }
            f.addView(tag, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START).apply { setMargins(dp(4), 0, 0, dp(4)) })
            val tick = Ui.text(this@TripActivity, "✓", 14f, Ui.ON_ACCENT, true).apply { gravity = Gravity.CENTER; background = Ui.round(this@TripActivity, Ui.ACCENT, 13) }
            f.addView(tick, FrameLayout.LayoutParams(dp(26), dp(26), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(6), dp(6), 0) })
            return Holder(f, img, tag, tick)
        }
        override fun onBindViewHolder(h: Holder, pos: Int) {
            val m = shown[pos]
            val key = m.uri.toString()
            h.img.tag = key
            h.img.setImageBitmap(cache.get(key))
            val kind = when { m.raw != null -> "RAW+JPG"; m.isDng -> "RAW"; else -> "" }
            val src = listOf(when { m.editOf != null -> "Edited"; m.collected -> "Samsung"; m.linked -> "Linked"; m.name.startsWith("IMP_") -> "Copy"; else -> "" }, kind)
                .filter { it.isNotEmpty() }.joinToString(" · ")
            val sel = selecting && m.uri in selected
            h.tick.visibility = if (sel) android.view.View.VISIBLE else android.view.View.GONE
            h.img.alpha = if (sel) 0.55f else 1f
            val label = if (m.isVideo) "▶ %d:%02d".format(m.durationMs / 60000, (m.durationMs / 1000) % 60) + (if (src.isNotEmpty()) " · $src" else "") else src
            h.tag.text = label; h.tag.visibility = if (label.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE
            if (cache.get(key) == null) io.execute {
                val bmp = runCatching { contentResolver.loadThumbnail(m.uri, Size(320, 320), null) }.getOrNull() ?: return@execute
                cache.put(key, bmp)
                runOnUiThread { if (h.img.tag == key) h.img.setImageBitmap(bmp) }
            }
            h.frame.setOnLongClickListener {
                if (!selecting) enterSelection()
                if (!selected.add(m.uri)) selected.remove(m.uri); updateSel(); true
            }
            h.frame.setOnClickListener {
                if (selecting) { if (!selected.add(m.uri)) selected.remove(m.uri); updateSel(); return@setOnClickListener }
                // in-app viewer: swipe through everything shown in this trip (respects the current filter)
                ViewerActivity.items = shown.toList(); ViewerActivity.trip = trip
                startActivity(Intent(this@TripActivity, ViewerActivity::class.java).putExtra("index", h.bindingAdapterPosition.coerceAtLeast(0)))
            }
        }
    }
}
