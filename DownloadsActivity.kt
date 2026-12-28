package com.skullcane.app

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.format.Formatter
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.ProgressBar
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import java.io.File
import java.text.DateFormat
import java.util.Date

/** Lists everything downloaded into the app, with play, share, save-a-copy and delete. */
class DownloadsActivity : AppCompatActivity() {

    private lateinit var list: ListView
    private lateinit var empty: TextView
    private val files = ArrayList<File>()
    private val handler = Handler(Looper.getMainLooper())
    private var seenVersion = -1
    private val rows = HashMap<String, View>()
    private val selected = LinkedHashSet<String>()
    private val selecting get() = selected.isNotEmpty()

    private val ticker = object : Runnable {
        override fun run() {
            updateJobs()
            handler.postDelayed(this, 1000L)
        }
    }

    private val adapter = object : BaseAdapter() {
        override fun getCount(): Int = files.size
        override fun getItem(position: Int): Any = files[position]
        override fun getItemId(position: Int): Long = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val v = convertView ?: layoutInflater.inflate(R.layout.item_download, parent, false)
            val f = files[position]
            v.findViewById<TextView>(R.id.name).text = f.name
            v.findViewById<TextView>(R.id.meta).text =
                Formatter.formatShortFileSize(this@DownloadsActivity, f.length()) + "  -  " +
                    DateFormat.getDateInstance().format(Date(f.lastModified()))
            val preview = previewFor(f)
            v.findViewById<android.widget.ImageView>(R.id.thumb).setImageBitmap(preview?.picture)
            preview?.length?.takeIf { it.isNotEmpty() }?.let {
                v.findViewById<TextView>(R.id.meta).append("  -  $it")
            }
            val on = selected.contains(f.absolutePath)
            v.findViewById<View>(R.id.row).setBackgroundColor(if (on) 0x33FF9D21 else 0x00000000)
            v.findViewById<View>(R.id.check).visibility = if (on) View.VISIBLE else View.GONE
            return v
        }
    }

    private class Preview(val picture: android.graphics.Bitmap?, val length: String)

    private val previews = HashMap<String, Preview>()
    private val previewsLoading = HashSet<String>()
    private val previewWorker = java.util.concurrent.Executors.newSingleThreadExecutor()

    /** The video's picture and length. Read once in the background; the row updates when it is ready. */
    private fun previewFor(f: File): Preview? {
        val key = f.absolutePath + ":" + f.lastModified() + ":" + f.length()
        previews[key]?.let { return it }
        if (previewsLoading.add(key)) {
            previewWorker.execute {
                var picture: android.graphics.Bitmap? = null
                var length = ""
                val reader = android.media.MediaMetadataRetriever()
                try {
                    reader.setDataSource(f.absolutePath)
                    val ms = reader.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
                        ?.toLongOrNull() ?: 0L
                    if (ms > 0) length = android.text.format.DateUtils.formatElapsedTime(ms / 1000)
                    reader.getFrameAtTime(ms * 100)?.let { frame ->
                        // A tenth of the way in; kept small to save memory.
                        val height = (frame.height * 240 / frame.width).coerceAtLeast(1)
                        picture = android.graphics.Bitmap.createScaledBitmap(frame, 240, height, true)
                    }
                } catch (e: Exception) {
                    // not a video, or a format the phone cannot read
                } finally {
                    reader.release()
                }
                runOnUiThread {
                    previews[key] = Preview(picture, length)
                    adapter.notifyDataSetChanged()
                }
            }
        }
        return null
    }

    override fun onDestroy() {
        previewWorker.shutdownNow()
        super.onDestroy()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_downloads)
        list = findViewById(R.id.list)
        empty = findViewById(R.id.empty)
        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { finish() }
        list.adapter = adapter
        list.setOnItemClickListener { _, _, position, _ ->
            if (selecting) toggle(files[position]) else showActions(files[position])
        }
        list.setOnItemLongClickListener { _, _, position, _ ->
            toggle(files[position])
            true
        }
        findViewById<View>(R.id.selClose).setOnClickListener { clearSelection() }
        findViewById<View>(R.id.selAll).setOnClickListener {
            if (selected.size == files.size) clearSelection() else {
                files.forEach { selected.add(it.absolutePath) }
                updateSelection()
            }
        }
        findViewById<View>(R.id.selRename).setOnClickListener { selectedFiles().singleOrNull()?.let { promptRename(it) } }
        findViewById<View>(R.id.selSave).setOnClickListener { saveMany(selectedFiles()) }
        findViewById<View>(R.id.selShare).setOnClickListener { shareMany(selectedFiles()) }
        findViewById<View>(R.id.selDelete).setOnClickListener { confirmDeleteMany(selectedFiles()) }
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (selecting) clearSelection() else finish()
            }
        })
        Toast.makeText(this, R.string.dl_hint_select, Toast.LENGTH_SHORT).show()
    }

    private fun selectedFiles(): List<File> = files.filter { selected.contains(it.absolutePath) }

    private fun toggle(f: File) {
        if (!selected.remove(f.absolutePath)) selected.add(f.absolutePath)
        updateSelection()
    }

    private fun clearSelection() {
        selected.clear()
        updateSelection()
    }

    private fun updateSelection() {
        val on = selecting
        findViewById<View>(R.id.selBar).visibility = if (on) View.VISIBLE else View.GONE
        findViewById<View>(R.id.topBar).visibility = if (on) View.GONE else View.VISIBLE
        findViewById<TextView>(R.id.selCount).text = getString(R.string.sel_count, selected.size)
        findViewById<View>(R.id.selRename).visibility = if (selected.size == 1) View.VISIBLE else View.GONE
        adapter.notifyDataSetChanged()
    }

    private fun promptRename(file: File) {
        val dot = file.name.lastIndexOf('.')
        val base = if (dot > 0) file.name.substring(0, dot) else file.name
        val input = android.widget.EditText(this).apply {
            setText(base)
            setSelectAllOnFocus(true)
            setSingleLine(true)
            setTextColor(resources.getColor(R.color.text, theme))
        }
        val box = android.widget.FrameLayout(this)
        val pad = (20 * resources.displayMetrics.density).toInt()
        box.setPadding(pad, pad / 2, pad, 0)
        box.addView(input)
        AlertDialog.Builder(this)
            .setTitle(R.string.dl_rename)
            .setView(box)
            .setPositiveButton(R.string.dl_rename) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) {
                    val result = Downloads.rename(file, name)
                    Toast.makeText(
                        this,
                        if (result != null) R.string.dl_renamed else R.string.dl_rename_failed,
                        Toast.LENGTH_SHORT
                    ).show()
                    selected.clear()
                    refresh()
                    updateSelection()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Copies the selected files to the phone's Downloads/Skullcane folder (in the background). */
    private fun saveMany(list: List<File>) {
        if (list.isEmpty()) return
        Toast.makeText(this, R.string.dl_saving, Toast.LENGTH_LONG).show()
        val app = applicationContext
        Thread {
            var ok = 0
            for (f in list) if (Downloads.exportCopy(app, f)) ok++
            runOnUiThread {
                val msg = if (Build.VERSION.SDK_INT < 29) getString(R.string.dl_copy_failed)
                else getString(R.string.dl_saved_n, ok, list.size)
                Toast.makeText(app, msg, Toast.LENGTH_LONG).show()
            }
        }.start()
    }

    private fun shareMany(list: List<File>) {
        if (list.isEmpty()) return
        try {
            val i = if (list.size == 1) {
                Intent(Intent.ACTION_SEND)
                    .setType(Downloads.mimeOf(list[0].name))
                    .putExtra(Intent.EXTRA_STREAM, uriFor(list[0]))
            } else {
                Intent(Intent.ACTION_SEND_MULTIPLE)
                    .setType("*/*")
                    .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(list.map { uriFor(it) }))
            }
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(i, getString(R.string.dl_share)))
        } catch (e: Exception) {
            Toast.makeText(this, R.string.no_app, Toast.LENGTH_SHORT).show()
        }
    }

    private fun confirmDeleteMany(list: List<File>) {
        if (list.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.dl_delete_many, list.size))
            .setMessage(list.joinToString("\n") { it.name })
            .setPositiveButton(R.string.dl_delete) { _, _ ->
                list.forEach { it.delete() }
                selected.clear()
                refresh()
                updateSelection()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    override fun onResume() {
        super.onResume()
        DownloadCenter.restore(this)
        seenVersion = DownloadCenter.version
        refresh()
        handler.post(ticker)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(ticker)
    }

    // ---------------------------------------------------------------- downloads in progress

    /** Keeps one row per download: running, waiting, paused, failed, and just-finished ones. */
    private fun updateJobs() {
        if (DownloadCenter.version != seenVersion) {
            seenVersion = DownloadCenter.version
            refresh()
        }
        val box = findViewById<LinearLayout>(R.id.jobsBox)
        val scroll = findViewById<ScrollView>(R.id.jobsScroll)
        val jobs = DownloadCenter.visible()
        val ids = jobs.map { it.id }.toSet()

        val gone = rows.keys.filter { it !in ids }
        for (id in gone) {
            rows.remove(id)?.let { box.removeView(it) }
        }
        for ((index, job) in jobs.withIndex()) {
            var row = rows[job.id]
            if (row == null) {
                row = layoutInflater.inflate(R.layout.item_job, box, false)
                rows[job.id] = row
                box.addView(row, minOf(index, box.childCount))
            }
            bindRow(row, job)
        }
        scroll.visibility = if (jobs.isEmpty()) View.GONE else View.VISIBLE

        // Keep the list of finished downloads visible: the rows may use at most 40% of the screen.
        box.post {
            val max = (resources.displayMetrics.heightPixels * 0.4).toInt()
            val lp = scroll.layoutParams
            val want = if (box.height > max) max else ViewGroup.LayoutParams.WRAP_CONTENT
            if (lp.height != want) {
                lp.height = want
                scroll.layoutParams = lp
            }
        }
    }

    private fun bindRow(row: View, job: Job) {
        val title = row.findViewById<TextView>(R.id.jobTitle)
        val progress = row.findViewById<ProgressBar>(R.id.jobProgress)
        val info = row.findViewById<TextView>(R.id.jobInfo)
        val primary = row.findViewById<Button>(R.id.jobPrimary)
        val secondary = row.findViewById<Button>(R.id.jobSecondary)
        title.text = job.name
        job.sample()

        val percent = job.percent()
        val known = percent >= 0
        val sizeText = if (job.sizeBytes > 0) {
            Formatter.formatShortFileSize(this, job.bytes) + " / " + Formatter.formatShortFileSize(this, job.sizeBytes)
        } else if (job.bytes > 0) {
            Formatter.formatShortFileSize(this, job.bytes)
        } else {
            ""
        }
        val partsText = if (job.isStream && job.total > 0) getString(R.string.job_parts, job.done, job.total) else ""

        when (job.status) {
            JobStatus.RUNNING -> {
                progress.visibility = View.VISIBLE
                progress.isIndeterminate = !known
                if (known) {
                    progress.max = 100
                    progress.progress = percent
                }
                val parts = ArrayList<String>()
                val stage = job.phase
                if (stage.isNotEmpty() && !stage.startsWith("Downloading")) parts.add(stage)
                if (known) parts.add("$percent%")
                if (partsText.isNotEmpty()) parts.add(partsText)
                if (sizeText.isNotEmpty() && !job.isStream) parts.add(sizeText)
                if (job.speed > 0) parts.add(Formatter.formatShortFileSize(this, job.speed) + "/s")
                if (job.speed > 0 && job.sizeBytes > job.bytes) {
                    parts.add(getString(R.string.job_left, eta((job.sizeBytes - job.bytes) / job.speed)))
                }
                if (job.connections > 1) parts.add(getString(R.string.job_connections, job.connections))
                if (parts.isEmpty()) parts.add(getString(R.string.hls_starting))
                info.text = parts.joinToString("  \u2022  ")
                primary.visibility = if (job.canPause) View.VISIBLE else View.GONE
                primary.text = getString(R.string.pause)
                primary.setOnClickListener { DownloadCenter.pause(job) }
                secondary.visibility = View.VISIBLE
                secondary.text = getString(R.string.cancel)
                secondary.setOnClickListener { DownloadCenter.cancel(job); updateJobs() }
            }
            JobStatus.QUEUED -> {
                progress.visibility = if (known) View.VISIBLE else View.GONE
                progress.isIndeterminate = false
                if (known) {
                    progress.max = 100
                    progress.progress = percent
                }
                info.text = getString(R.string.job_waiting)
                primary.visibility = View.VISIBLE
                primary.text = getString(R.string.pause)
                primary.setOnClickListener { DownloadCenter.pause(job); updateJobs() }
                secondary.visibility = View.VISIBLE
                secondary.text = getString(R.string.cancel)
                secondary.setOnClickListener { DownloadCenter.cancel(job); updateJobs() }
            }
            JobStatus.PAUSED -> {
                progress.visibility = if (known) View.VISIBLE else View.GONE
                progress.isIndeterminate = false
                if (known) {
                    progress.max = 100
                    progress.progress = percent
                }
                val parts = ArrayList<String>()
                parts.add(getString(R.string.job_paused))
                if (known) parts.add("$percent%")
                if (partsText.isNotEmpty()) parts.add(partsText)
                if (sizeText.isNotEmpty() && !job.isStream) parts.add(sizeText)
                info.text = parts.joinToString("  \u2022  ")
                primary.visibility = View.VISIBLE
                primary.text = getString(R.string.resume)
                primary.setOnClickListener { DownloadCenter.resume(this, job); updateJobs() }
                secondary.visibility = View.VISIBLE
                secondary.text = getString(R.string.discard)
                secondary.setOnClickListener { DownloadCenter.cancel(job); updateJobs() }
            }
            JobStatus.FAILED -> {
                progress.visibility = View.GONE
                info.text = job.message
                val canResume = try { job.hasSavedState() } catch (e: Exception) { false }
                if (canResume) {
                    primary.visibility = View.VISIBLE
                    primary.text = getString(R.string.resume)
                    primary.setOnClickListener { DownloadCenter.resume(this, job); updateJobs() }
                    secondary.visibility = View.VISIBLE
                    secondary.text = getString(R.string.discard)
                    secondary.setOnClickListener { DownloadCenter.cancel(job); updateJobs() }
                } else {
                    primary.visibility = View.VISIBLE
                    primary.text = getString(R.string.dismiss)
                    primary.setOnClickListener { DownloadCenter.dismiss(job); updateJobs() }
                    secondary.visibility = View.GONE
                }
            }
            JobStatus.DONE -> {
                progress.visibility = View.GONE
                info.text = job.message
                primary.visibility = View.VISIBLE
                primary.text = getString(R.string.dismiss)
                primary.setOnClickListener { DownloadCenter.dismiss(job); updateJobs() }
                secondary.visibility = View.GONE
            }
        }
    }

    private fun eta(seconds: Long): String {
        val t = seconds.coerceAtLeast(0)
        val h = t / 3600
        val m = (t % 3600) / 60
        val s = t % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%d:%02d", m, s)
    }

    private fun refresh() {
        files.clear()
        val hiddenNow = DownloadCenter.hiddenNames()
        val found = Downloads.dir(this).listFiles()
            ?.filter {
                it.isFile && !it.name.endsWith(".tmp") && !it.name.endsWith(".part") &&
                    it.name !in hiddenNow
            }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
        files.addAll(found)
        selected.retainAll(files.map { it.absolutePath }.toSet())
        adapter.notifyDataSetChanged()
        empty.visibility = if (files.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun showActions(file: File) {
        val items = arrayOf(
            getString(R.string.dl_play),
            getString(R.string.dl_open_with),
            getString(R.string.dl_share),
            getString(R.string.dl_save_copy),
            getString(R.string.dl_rename),
            getString(R.string.dl_delete)
        )
        AlertDialog.Builder(this)
            .setTitle(file.name)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> PlayerActivity.start(this, file.absolutePath)
                    1 -> openWith(file)
                    2 -> share(file)
                    3 -> saveCopy(file)
                    4 -> promptRename(file)
                    5 -> confirmDelete(file)
                }
            }
            .show()
    }

    private fun uriFor(file: File) = FileProvider.getUriForFile(this, packageName + ".files", file)

    private fun openWith(file: File) {
        try {
            val i = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uriFor(file), Downloads.mimeOf(file.name))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(i, getString(R.string.open_with)))
        } catch (e: Exception) {
            Toast.makeText(this, R.string.no_app, Toast.LENGTH_SHORT).show()
        }
    }

    private fun share(file: File) {
        try {
            val i = Intent(Intent.ACTION_SEND)
                .setType(Downloads.mimeOf(file.name))
                .putExtra(Intent.EXTRA_STREAM, uriFor(file))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(i, getString(R.string.dl_share)))
        } catch (e: Exception) {
            Toast.makeText(this, R.string.no_app, Toast.LENGTH_SHORT).show()
        }
    }

    private fun saveCopy(file: File) {
        val ok = Downloads.exportCopy(this, file)
        Toast.makeText(
            this,
            if (ok) R.string.dl_copy_saved else R.string.dl_copy_failed,
            Toast.LENGTH_LONG
        ).show()
    }

    private fun confirmDelete(file: File) {
        AlertDialog.Builder(this)
            .setTitle(R.string.dl_delete)
            .setMessage(file.name)
            .setPositiveButton(R.string.dl_delete) { _, _ ->
                file.delete()
                refresh()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }
}
