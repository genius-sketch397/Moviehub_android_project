package com.moviehub.app

import android.content.Intent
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
    private var wasActive = false

    private val ticker = object : Runnable {
        override fun run() {
            updateActiveBar()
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
            return v
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_downloads)
        list = findViewById(R.id.list)
        empty = findViewById(R.id.empty)
        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { finish() }
        list.adapter = adapter
        list.setOnItemClickListener { _, _, position, _ -> showActions(files[position]) }
    }

    override fun onResume() {
        super.onResume()
        refresh()
        handler.post(ticker)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(ticker)
    }

    private fun updateActiveBar() {
        val bar = findViewById<View>(R.id.activeBar)
        val title = findViewById<TextView>(R.id.activeTitle)
        val progress = findViewById<ProgressBar>(R.id.activeProgress)
        val info = findViewById<TextView>(R.id.activeInfo)
        val button = findViewById<Button>(R.id.activeButton)
        if (HlsState.active) {
            wasActive = true
            bar.visibility = View.VISIBLE
            title.text = getString(R.string.hls_active_title, HlsState.name)
            val total = HlsState.total
            progress.visibility = View.VISIBLE
            progress.isIndeterminate = total == 0
            progress.max = if (total > 0) total else 1
            progress.progress = HlsState.done
            info.text = if (total > 0) {
                HlsState.phase + ": " + HlsState.done + " / " + total
            } else {
                HlsState.phase
            }
            button.text = getString(R.string.cancel)
            button.setOnClickListener { HlsState.cancel = true }
        } else {
            if (wasActive) {
                wasActive = false
                refresh()
            }
            val msg = HlsState.lastMessage
            if (msg.isEmpty()) {
                bar.visibility = View.GONE
            } else {
                bar.visibility = View.VISIBLE
                title.text = getString(R.string.hls_last_title)
                progress.visibility = View.GONE
                info.text = msg
                button.text = getString(R.string.dismiss)
                button.setOnClickListener {
                    HlsState.lastMessage = ""
                    updateActiveBar()
                }
            }
        }
    }

    private fun refresh() {
        files.clear()
        val found = Downloads.dir(this).listFiles()
            ?.filter { it.isFile && !it.name.endsWith(".tmp") && !it.name.endsWith(".part") }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
        files.addAll(found)
        adapter.notifyDataSetChanged()
        empty.visibility = if (files.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun showActions(file: File) {
        val items = arrayOf(
            getString(R.string.dl_play),
            getString(R.string.dl_open_with),
            getString(R.string.dl_share),
            getString(R.string.dl_save_copy),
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
                    4 -> confirmDelete(file)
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
