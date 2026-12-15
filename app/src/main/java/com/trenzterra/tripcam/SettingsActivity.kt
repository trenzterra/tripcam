package com.trenzterra.tripcam

import android.os.Bundle
import android.view.Gravity
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.trenzterra.tripcam.Ui.dp
import com.trenzterra.tripcam.Ui.lp

class SettingsActivity : AppCompatActivity() {
    private lateinit var prefs: Prefs
    private lateinit var note: TextView
    private lateinit var folderLabel: TextView

    private val mediaPerms = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()) { showFolderDialog() }

    private val io = java.util.concurrent.Executors.newSingleThreadExecutor()

    private val backupPicker = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri == null) return@registerForActivityResult
        io.execute {
            val r = runCatching { BackupManager(this).backup(uri) }
            runOnUiThread {
                r.onSuccess { android.widget.Toast.makeText(this, "Backed up ${it.trips} trips, ${it.links} links, ${it.edits} edits, ${it.luts} LUTs", android.widget.Toast.LENGTH_LONG).show() }
                 .onFailure { android.widget.Toast.makeText(this, "Backup failed: ${it.message}", android.widget.Toast.LENGTH_LONG).show() }
            }
        }
    }

    private val restorePicker = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        io.execute {
            val r = runCatching { BackupManager(this).restore(uri) }
            runOnUiThread {
                r.onSuccess { (sum, missing) ->
                    android.app.AlertDialog.Builder(this).setTitle("Restored")
                        .setMessage("${sum.trips} trips, ${sum.links} links, ${sum.edits} edits and ${sum.luts} LUTs restored." +
                            (if (missing > 0) "\n\n$missing photos/videos from the backup weren't found on this phone (restore them to the gallery first, then restore this backup again)." else "") +
                            "\n\nTrip Cam will restart.")
                        .setCancelable(false)
                        .setPositiveButton("OK") { _, _ ->
                            val i = packageManager.getLaunchIntentForPackage(packageName)!!.addFlags(android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK or android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                            startActivity(i); finishAffinity(); Runtime.getRuntime().exit(0)
                        }.show()
                }.onFailure { android.widget.Toast.makeText(this, "Restore failed: ${it.message}", android.widget.Toast.LENGTH_LONG).show() }
            }
        }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        prefs = Prefs(this)
        val root = Ui.col(this, 12).apply { setBackgroundColor(Ui.BG); setPadding(dp(16), dp(20), dp(16), dp(24)) }
        val header = Ui.row(this, 12)
        header.addView(Ui.text(this, "‹", 26f).apply {
            gravity = Gravity.CENTER; background = Ui.round(this@SettingsActivity, Ui.SURFACE, 22); contentDescription = "Back"
            setOnClickListener { finish() }
        }, lp(dp(44), dp(44)))
        header.addView(Ui.text(this, "Camera settings", 20f, Ui.TEXT, true))
        root.addView(header)
        for ((key, label, options) in Prefs.GROUPS) {
            root.addView(Ui.text(this, label.uppercase(), 12f, Ui.MUTED, true).apply { letterSpacing = 0.06f })
            val current = prefs.value(key)
            root.addView(Ui.segmented(this, options, current) { prefs.set(key, it); updateNote() }, lp())
        }
        // ---- which gallery folders collecting pulls from
        root.addView(Ui.text(this, "COLLECT FROM FOLDERS", 12f, Ui.MUTED, true).apply { letterSpacing = 0.06f })
        folderLabel = Ui.text(this, "", 14f, Ui.TEXT).apply {
            background = Ui.round(this@SettingsActivity, Ui.SURFACE, 12); setPadding(dp(14), dp(12), dp(14), dp(12)); minHeight = dp(48)
            setOnClickListener { chooseFolders() }
        }
        root.addView(folderLabel, lp())
        updateFolders()

        note = Ui.text(this, "", 12f, Ui.MUTED).apply { background = Ui.round(this@SettingsActivity, Ui.SURFACE, 12); setPadding(dp(14), dp(12), dp(14), dp(12)); setLineSpacing(0f, 1.3f) }
        root.addView(note, lp())

        // ---- backup / restore of Trip Cam's own data
        root.addView(Ui.text(this, "BACKUP", 12f, Ui.MUTED, true).apply { letterSpacing = 0.06f })
        root.addView(Ui.text(this, "Saves your trips, links, removed items, edit history, settings and imported LUTs to one small .zip " +
            "(e.g. on Google Drive). Your photos and videos aren't inside: they stay in your gallery and its cloud backup.", 12f, Ui.MUTED), lp())
        val brow = Ui.row(this, 8)
        fun bb(label: String, click: () -> Unit) = Ui.text(this, label, 14f, Ui.TEXT, true).apply {
            gravity = Gravity.CENTER; background = Ui.round(this@SettingsActivity, Ui.SURFACE, 12); minHeight = dp(48); setOnClickListener { click() }
        }
        brow.addView(bb("Back up…") {
            backupPicker.launch("TripCam_backup_" + java.text.SimpleDateFormat("yyyyMMdd_HHmm", java.util.Locale.US).format(System.currentTimeMillis()) + ".zip")
        }, lp(0, -2, 1f))
        brow.addView(bb("Restore…") {
            android.app.AlertDialog.Builder(this).setTitle("Restore a backup?")
                .setMessage("This replaces Trip Cam's current trips, links, edit history and settings with the backup's. Photos and videos aren't deleted.")
                .setPositiveButton("Choose backup") { _, _ -> restorePicker.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) }
                .setNegativeButton("Cancel", null).show()
        }, lp(0, -2, 1f))
        root.addView(brow, lp())
        updateNote()
        setContentView(ScrollView(this).apply { setBackgroundColor(Ui.BG); addView(root) })
    }

    private fun folderName(p: String) = p.trimEnd('/').let { if (it.equals("DCIM/Camera", true)) "$it (Samsung Camera, Expert RAW)" else it }

    private fun updateFolders() {
        val dirs = prefs.collectDirs
        folderLabel.text = if (dirs.isEmpty()) "No folders: nothing is collected  ›"
            else dirs.sorted().joinToString("\n") { folderName(it) } + "  ›"
    }

    private fun chooseFolders() {
        val ok = checkSelfPermission(android.Manifest.permission.READ_MEDIA_IMAGES) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (ok) showFolderDialog()
        else mediaPerms.launch(arrayOf(android.Manifest.permission.READ_MEDIA_IMAGES, android.Manifest.permission.READ_MEDIA_VIDEO))
    }

    /** Multi-select list of every gallery folder; ticked ones feed trips automatically. */
    private fun showFolderDialog() {
        io.execute {
            val found = runCatching { TripStore(this).folders() }.getOrDefault(emptyList())
            runOnUiThread {
                val chosen = prefs.collectDirs
                val counts = found.associate { it.path to it.count }
                // DCIM/Camera first, then anything already chosen, then the rest biggest first
                val paths = (Prefs.DEFAULT_COLLECT_DIRS.toList() + chosen.sorted() + found.map { it.path }).distinct()
                val labels = paths.map { p -> folderName(p) + "  ·  " + (counts[p] ?: 0) }.toTypedArray()
                val checked = BooleanArray(paths.size) { paths[it] in chosen }
                android.app.AlertDialog.Builder(this).setTitle("Collect from these folders")
                    .setMultiChoiceItems(labels, checked) { _, i, on -> checked[i] = on }
                    .setPositiveButton("Save") { _, _ ->
                        prefs.collectDirs = paths.filterIndexed { i, _ -> checked[i] }.toSet()
                        updateFolders(); updateNote()
                    }
                    .setNeutralButton("Samsung only") { _, _ -> prefs.collectDirs = Prefs.DEFAULT_COLLECT_DIRS; updateFolders(); updateNote() }
                    .setNegativeButton("Cancel", null).show()
            }
        }
    }

    private fun updateNote() {
        val res = when (prefs.resolution) {
            0 -> "12MP: 4 normal frames merged to cut noise. Smallest files."
            1 -> "24MP: 8 normal 12MP frames aligned and merged up to 24MP (multi-frame super-resolution). Cleaner than one frame, with extra detail."
            else -> "50MP: 8 normal 12MP frames aligned and merged up to 50MP (multi-frame super-resolution, the same idea GCam uses). More detail than 12MP, but not the sensor's true 50MP; for that use the 50MP ↗ button."
        }
        val vid = when (prefs.stab) {
            2 -> if (prefs.lockRange == 0) "Horizon lock ±15°: records a 4K file from the camera's biggest 4:3 stream, keeping the horizon level while you tilt up to 15° either way. Real detail is close to 4K (shown on the viewfinder badge)."
                 else "Horizon lock 360°: stays level through a full spin. The file is 4K but the crop is smaller, so detail is closer to 2.7K."
            1 -> "Super Steady: the phone's own video stabilisation, no level correction."
            else -> "Standard: no extra stabilisation."
        }
        val col = if (prefs.collect == 1) "Collecting: photos and videos saved in the folders above (by default DCIM/Camera, where Samsung Camera and Expert RAW save) while a trip is active appear in that trip automatically. Screenshots, downloads and other apps' folders are left out unless you tick them. Nothing is moved or copied unless you tap 'Move into album' in the trip."
            else "Collecting is off: only Trip Cam shots and imports appear in trips."
        note.text = "$res\n\n$vid\n\n$col"
    }
}
