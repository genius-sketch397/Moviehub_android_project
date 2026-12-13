package com.moviehub.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.webkit.CookieManager
import android.widget.ImageButton
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.io.File

/**
 * Plays a video inside the app (a downloaded file, or a link from the browser as a preview).
 * Controls: play/pause, -10s / +10s buttons, double-tap the left or right side to jump 10 seconds,
 * and a seek bar. Tap the screen to show or hide the controls.
 */
class PlayerActivity : AppCompatActivity() {

    private lateinit var video: VideoView
    private lateinit var controls: View
    private lateinit var seek: SeekBar
    private lateinit var timeNow: TextView
    private lateinit var timeTotal: TextView
    private lateinit var btnPlay: ImageButton
    private lateinit var seekToast: TextView
    private lateinit var buffering: View

    private val handler = Handler(Looper.getMainLooper())
    private var dragging = false
    private var prepared = false
    private var resumeAt = 0
    private var wasPlaying = true
    private var toastTotal = 0
    private val hideControls = Runnable { setControlsVisible(false) }
    private val hideToast = Runnable {
        seekToast.visibility = View.GONE
        toastTotal = 0
    }

    private val ticker = object : Runnable {
        override fun run() {
            updateProgress()
            handler.postDelayed(this, 500L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val path = intent.getStringExtra(EXTRA_PATH)
        val url = intent.getStringExtra(EXTRA_URL)
        if (path == null && url == null) {
            finish()
            return
        }
        setContentView(R.layout.activity_player)
        video = findViewById(R.id.video)
        controls = findViewById(R.id.controls)
        seek = findViewById(R.id.seek)
        timeNow = findViewById(R.id.timeNow)
        timeTotal = findViewById(R.id.timeTotal)
        btnPlay = findViewById(R.id.btnPlay)
        seekToast = findViewById(R.id.seekToast)
        buffering = findViewById(R.id.buffering)

        val bars = WindowCompat.getInsetsController(window, window.decorView)
        bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars.hide(WindowInsetsCompat.Type.systemBars())

        findViewById<TextView>(R.id.title).text =
            if (path != null) File(path).name else (intent.getStringExtra(EXTRA_TITLE) ?: getString(R.string.video_preview))
        findViewById<View>(R.id.btnClose).setOnClickListener { finish() }
        findViewById<View>(R.id.btnBack10).setOnClickListener { skip(-SKIP_MS); keepControls() }
        findViewById<View>(R.id.btnFwd10).setOnClickListener { skip(SKIP_MS); keepControls() }
        btnPlay.setOnClickListener { togglePlay(); keepControls() }

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) timeNow.text = format(progress)
            }

            override fun onStartTrackingTouch(bar: SeekBar?) {
                dragging = true
                handler.removeCallbacks(hideControls)
            }

            override fun onStopTrackingTouch(bar: SeekBar?) {
                dragging = false
                video.seekTo(seek.progress)
                keepControls()
            }
        })

        // Tap = show/hide controls. Double-tap left/right half = back/forward 10 seconds.
        val gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                setControlsVisible(controls.visibility != View.VISIBLE)
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (e.x < video.width / 2f) skip(-SKIP_MS) else skip(SKIP_MS)
                return true
            }
        })
        findViewById<View>(R.id.root).setOnTouchListener { _, ev -> gestures.onTouchEvent(ev) }
        video.setOnTouchListener { _, ev -> gestures.onTouchEvent(ev) }

        video.setOnPreparedListener { mp ->
            prepared = true
            buffering.visibility = View.GONE
            seek.max = video.duration
            timeTotal.text = format(video.duration)
            if (resumeAt > 0) video.seekTo(resumeAt)
            if (wasPlaying) video.start()
            updatePlayIcon()
            mp.setOnInfoListener { _, what, _ ->
                if (what == android.media.MediaPlayer.MEDIA_INFO_BUFFERING_START) buffering.visibility = View.VISIBLE
                if (what == android.media.MediaPlayer.MEDIA_INFO_BUFFERING_END) buffering.visibility = View.GONE
                false
            }
            keepControls()
        }
        video.setOnCompletionListener {
            updatePlayIcon()
            setControlsVisible(true)
        }
        video.setOnErrorListener { _, _, _ ->
            Toast.makeText(this, R.string.dl_cannot_play, Toast.LENGTH_LONG).show()
            finish()
            true
        }

        buffering.visibility = View.VISIBLE
        if (path != null) {
            video.setVideoPath(path)
        } else {
            val headers = HashMap<String, String>()
            intent.getStringExtra(EXTRA_REFERER)?.takeIf { it.isNotBlank() }?.let { headers["Referer"] = it }
            intent.getStringExtra(EXTRA_UA)?.takeIf { it.isNotBlank() }?.let { headers["User-Agent"] = it }
            CookieManager.getInstance().getCookie(url)?.let { headers["Cookie"] = it }
            video.setVideoURI(Uri.parse(url), headers)
        }
    }

    private fun skip(deltaMs: Int) {
        if (!prepared) return
        val target = (video.currentPosition + deltaMs).coerceIn(0, maxOf(video.duration - 500, 0))
        video.seekTo(target)
        seek.progress = target
        timeNow.text = format(target)
        toastTotal += deltaMs / 1000
        seekToast.text = (if (toastTotal >= 0) "+" else "") + toastTotal + "s"
        seekToast.visibility = View.VISIBLE
        handler.removeCallbacks(hideToast)
        handler.postDelayed(hideToast, 700L)
    }

    private fun togglePlay() {
        if (!prepared) return
        if (video.isPlaying) video.pause() else video.start()
        updatePlayIcon()
    }

    private fun updatePlayIcon() {
        btnPlay.setImageResource(if (video.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
    }

    private fun updateProgress() {
        if (!prepared || dragging) return
        val pos = video.currentPosition
        seek.progress = pos
        seek.secondaryProgress = (video.bufferPercentage / 100f * seek.max).toInt()
        timeNow.text = format(pos)
        updatePlayIcon()
    }

    private fun setControlsVisible(show: Boolean) {
        handler.removeCallbacks(hideControls)
        controls.visibility = if (show) View.VISIBLE else View.GONE
        if (show) keepControls()
    }

    private fun keepControls() {
        controls.visibility = View.VISIBLE
        handler.removeCallbacks(hideControls)
        if (video.isPlaying) handler.postDelayed(hideControls, 3500L)
    }

    private fun format(ms: Int): String {
        val t = ms / 1000
        val h = t / 3600
        val m = (t % 3600) / 60
        val s = t % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%d:%02d", m, s)
    }

    override fun onResume() {
        super.onResume()
        handler.post(ticker)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(ticker)
        if (prepared) {
            wasPlaying = video.isPlaying
            resumeAt = video.currentPosition
            video.pause()
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_PATH = "path"
        private const val EXTRA_URL = "url"
        private const val EXTRA_REFERER = "referer"
        private const val EXTRA_UA = "ua"
        private const val EXTRA_TITLE = "title"
        private const val SKIP_MS = 10_000

        fun start(ctx: Context, path: String) {
            ctx.startActivity(Intent(ctx, PlayerActivity::class.java).putExtra(EXTRA_PATH, path))
        }

        /** Streams a link from the browser so the person can check which video it is before downloading. */
        fun startUrl(ctx: Context, url: String, referer: String?, ua: String?) {
            ctx.startActivity(
                Intent(ctx, PlayerActivity::class.java)
                    .putExtra(EXTRA_URL, url)
                    .putExtra(EXTRA_REFERER, referer)
                    .putExtra(EXTRA_UA, ua)
            )
        }
    }
}
