package com.trenzterra.tripcam

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.app.AppCompatActivity
import com.trenzterra.tripcam.Ui.dp
import com.trenzterra.tripcam.Ui.lp
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.Executors

class TripsActivity : AppCompatActivity() {
    private lateinit var store: TripStore
    private lateinit var list: LinearLayout
    private val io = Executors.newSingleThreadExecutor()

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        store = TripStore(this)
        val root = Ui.col(this, 18).apply { setBackgroundColor(Ui.BG); setPadding(dp(16), dp(20), dp(16), dp(20)) }
        val header = Ui.row(this, 12)
        header.addView(Ui.text(this, "‹", 26f).apply {
            gravity = Gravity.CENTER; background = Ui.round(this@TripsActivity, Ui.SURFACE, 22); contentDescription = "Back"
            setOnClickListener { finish() }
        }, lp(dp(44), dp(44)))
        header.addView(Ui.text(this, "Trips", 20f, Ui.TEXT, true))
        header.addView(android.view.View(this), lp(0, 1, 1f))
        header.addView(Ui.text(this, "Camera", 14f, Ui.TEXT, true).apply {
            gravity = Gravity.CENTER; background = Ui.round(this@TripsActivity, Ui.SURFACE, 22); setPadding(dp(16), 0, dp(16), 0); minHeight = dp(44)
            setOnClickListener { if (isTaskRoot) startActivity(Intent(this@TripsActivity, CameraActivity::class.java).putExtra("camera", true)) else finish() }
        })
        header.addView(Ui.text(this, "⚙", 20f, Ui.TEXT).apply {
            gravity = Gravity.CENTER; background = Ui.round(this@TripsActivity, Ui.SURFACE, 22); contentDescription = "Settings"
            setOnClickListener { startActivity(Intent(this@TripsActivity, SettingsActivity::class.java)) }
        }, lp(dp(44), dp(44)))
        root.addView(header)
        root.addView(Ui.text(this, "+  New trip", 15f, Ui.ON_ACCENT, true).apply {
            gravity = Gravity.CENTER; background = Ui.round(this@TripsActivity, Ui.ACCENT, 14); minHeight = dp(52)
            setOnClickListener { nameDialog("New trip", "") { store.addTrip(it); reload() } }
        }, lp())
        list = Ui.col(this, 12)
        root.addView(list)
        setContentView(ScrollView(this).apply { setBackgroundColor(Ui.BG); addView(root) })
    }

    override fun onResume() { super.onResume(); reload(); migrateFolders() }

    // 0.21 moved trips from Pictures/TripCam + Movies/TripCam into DCIM/TripCam (so OneDrive etc. back them up)
    private var migrating = false
    private val migrateRequest = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult()) { r ->
        val uris = pendingMigrate; pendingMigrate = emptyList()
        if (r.resultCode != RESULT_OK) {
            migrating = false
            getSharedPreferences("trips", MODE_PRIVATE).edit().putBoolean("migrate_declined", true).apply()
            android.widget.Toast.makeText(this, "${uris.size} older files stay in Pictures/Movies › TripCam. They still show in their trips.", android.widget.Toast.LENGTH_LONG).show()
            return@registerForActivityResult
        }
        io.execute { val left = store.migrate(uris); runOnUiThread { migrating = false; migratedToast(uris.size - left.size); reload() } }
    }
    private var pendingMigrate: List<android.net.Uri> = emptyList()

    private fun migrateFolders() {
        if (migrating || getSharedPreferences("trips", MODE_PRIVATE).getBoolean("migrate_declined", false)) return
        migrating = true
        io.execute {
            val files = runCatching { store.legacyFiles() }.getOrDefault(emptyList())
            val blocked = if (files.isEmpty()) emptyList() else store.migrate(files)
            runOnUiThread {
                if (blocked.isEmpty()) { migrating = false; if (files.isNotEmpty()) { migratedToast(files.size); reload() }; return@runOnUiThread }
                pendingMigrate = blocked
                val pi = android.provider.MediaStore.createWriteRequest(contentResolver, blocked)
                migrateRequest.launch(androidx.activity.result.IntentSenderRequest.Builder(pi.intentSender).build())
            }
        }
    }

    private fun migratedToast(n: Int) {
        if (n > 0) android.widget.Toast.makeText(this, "Moved $n photos and videos into DCIM › TripCam", android.widget.Toast.LENGTH_LONG).show()
    }

    private fun reload() {
        val trips = store.trips(); val active = store.active
        io.execute {
            val counts = trips.associate { it.name to runCatching { store.count(it.name) }.getOrDefault(0) }
            runOnUiThread { render(trips, active, counts) }
        }
    }

    private fun render(trips: List<Trip>, active: String?, counts: Map<String, Int>) {
        list.removeAllViews()
        if (trips.isEmpty()) list.addView(Ui.text(this, "No trips yet. Tap New trip, or just start shooting and one is made for you.", 13f, Ui.MUTED))
        val fmt = SimpleDateFormat("d MMM yyyy", Locale.getDefault())
        for (t in trips) {
            val isActive = t.name == active
            val card = Ui.col(this, 4).apply {
                background = Ui.round(this@TripsActivity, Ui.SURFACE, 16, if (isActive) 2 else 0, Ui.ACCENT)
                setPadding(dp(14), dp(14), dp(14), dp(14))
                setOnClickListener { startActivity(Intent(this@TripsActivity, TripActivity::class.java).putExtra("trip", t.name)) }
                setOnLongClickListener { options(t.name); true }
            }
            val top = Ui.row(this, 8)
            top.addView(Ui.text(this, t.name, 16f, Ui.TEXT, true), lp(0, -2, 1f))
            if (isActive) top.addView(Ui.text(this, "ACTIVE", 11f, Ui.ON_ACCENT, true).apply {
                background = Ui.round(this@TripsActivity, Ui.ACCENT, 6); setPadding(dp(8), dp(3), dp(8), dp(3)) })
            card.addView(top)
            card.addView(Ui.text(this, "Started ${fmt.format(t.created)} · ${counts[t.name] ?: 0} items", 12f, Ui.MUTED))
            list.addView(card, lp())
        }
        list.addView(Ui.text(this, "Long-press a trip to make it active, rename it or remove it from this list." +
            (if (Prefs(this).collect == 1) " While a trip is active, photos you take with Samsung Camera or Expert RAW show up in it automatically." else ""), 12f, Ui.MUTED))
    }

    private fun options(name: String) {
        AlertDialog.Builder(this).setTitle(name).setItems(arrayOf("Shoot into this trip", "Rename", "Remove from list (keeps photos)")) { _, i ->
            when (i) {
                0 -> { store.active = name; reload() }
                1 -> nameDialog("Rename trip", name) { n -> rename(name, n) }
                2 -> { store.forget(name); reload() }
            }
        }.show()
    }

    // files Trip Cam didn't create (moved-in Samsung shots, older installs) need one permission prompt
    private var pendingRename: Pair<String, List<android.net.Uri>>? = null
    private val writeRequest = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult()) { r ->
        val (trip, uris) = pendingRename ?: return@registerForActivityResult
        pendingRename = null
        if (r.resultCode != RESULT_OK) { android.widget.Toast.makeText(this, "${uris.size} files kept their old names", android.widget.Toast.LENGTH_LONG).show(); reload(); return@registerForActivityResult }
        io.execute { val left = store.renameFiles(trip, uris); runOnUiThread { done(trip, left.size); reload() } }
    }

    private fun rename(old: String, new: String) {
        io.execute {
            val blocked = store.rename(old, new)
            val trip = TripStore.safe(new)
            runOnUiThread {
                if (blocked.isEmpty()) { done(trip, 0); reload(); return@runOnUiThread }
                pendingRename = trip to blocked
                val pi = android.provider.MediaStore.createWriteRequest(contentResolver, blocked)
                writeRequest.launch(androidx.activity.result.IntentSenderRequest.Builder(pi.intentSender).build())
            }
        }
    }

    private fun done(trip: String, failed: Int) {
        android.widget.Toast.makeText(this, if (failed == 0) "Renamed. Files are now in DCIM/TripCam/$trip and start with \"${TripStore.tag(trip)}_\""
            else "Renamed, but $failed files couldn't be moved", android.widget.Toast.LENGTH_LONG).show()
    }

    private fun nameDialog(title: String, initial: String, done: (String) -> Unit) {
        val input = EditText(this).apply { setText(initial); hint = "e.g. Japan Dec 2026"; setSingleLine() }
        AlertDialog.Builder(this).setTitle(title).setView(input)
            .setPositiveButton("Save") { _, _ -> input.text.toString().takeIf { it.isNotBlank() }?.let(done) }
            .setNegativeButton("Cancel", null).show()
    }
}
