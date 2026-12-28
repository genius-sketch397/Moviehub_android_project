package com.skullcane.app

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.app.PictureInPictureParams
import android.util.Rational
import androidx.lifecycle.Lifecycle
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.webkit.CookieManager
import android.widget.ImageButton
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import java.io.File
import java.util.Locale

/**
 * Plays a video inside the app (a downloaded file, or a link from the browser as a preview).
 * Built on Media3 (ExoPlayer), so it plays HEVC/H.265, MKV, HLS and DASH streams and plain files.
 * Controls: play/pause, -10s / +10s buttons, double-tap the left or right side to jump 10 seconds,
 * and a seek bar. Tap the screen to show or hide the controls.
 */
@OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity() {

    private lateinit var playerView: PlayerView
    private var player: ExoPlayer? = null
    private lateinit var controls: View
    private lateinit var seek: SeekBar
    private lateinit var timeNow: TextView
    private lateinit var timeTotal: TextView
    private lateinit var btnPlay: ImageButton
    private lateinit var seekToast: TextView
    private lateinit var buffering: View
    private lateinit var btnSpeed: TextView

    private val speeds = floatArrayOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)

    // Set while a subtitle file the person picked is being tried, so a bad file can be undone.
    private var itemBeforeSubtitle: MediaItem? = null
    private var subtitleJustAdded = false

    private val pickSubtitle = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        pickingFile = false
        if (uri != null) addSubtitle(uri)
    }

    private val handler = Handler(Looper.getMainLooper())
    private var dragging = false
    private var prepared = false
    private var wasPlaying = true
    private var toastTotal = 0

    // Swipe gestures, zoom and the touch lock.
    private var locked = false
    private var pickingFile = false
    private var zoom = 1f
    private var multiTouch = false
    private var swipe = SWIPE_NONE
    private var swipeStart = 0f
    private lateinit var btnUnlock: View
    private lateinit var btnZoom: TextView
    private val hideUnlock = Runnable { btnUnlock.visibility = View.GONE }
    private val backWhileLocked = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = showUnlock()
    }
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

    private val listener = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            when (state) {
                Player.STATE_BUFFERING -> buffering.visibility = View.VISIBLE
                Player.STATE_READY -> {
                    buffering.visibility = View.GONE
                    subtitleJustAdded = false
                    onReady()
                }
                Player.STATE_ENDED -> {
                    buffering.visibility = View.GONE
                    updatePlayIcon()
                    setControlsVisible(true)
                }
                else -> Unit
            }
        }

        // Keep the screen on while playing (or loading); let it time out when paused or finished.
        override fun onEvents(player: Player, events: Player.Events) {
            playerView.keepScreenOn = player.playWhenReady &&
                (player.playbackState == Player.STATE_BUFFERING || player.playbackState == Player.STATE_READY)
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            updatePlayIcon()
        }

        override fun onPlayerError(error: PlaybackException) {
            val before = itemBeforeSubtitle
            val exo = player
            if (subtitleJustAdded && before != null && exo != null) {
                // The subtitle file broke playback: go back to the video without it.
                subtitleJustAdded = false
                itemBeforeSubtitle = null
                exo.setMediaItem(before, exo.currentPosition)
                exo.prepare()
                Toast.makeText(this@PlayerActivity, R.string.player_sub_failed, Toast.LENGTH_LONG).show()
                return
            }
            val codecProblem = error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
                error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED ||
                error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES
            Toast.makeText(
                this@PlayerActivity,
                if (codecProblem) R.string.player_codec_unsupported else R.string.dl_cannot_play,
                Toast.LENGTH_LONG
            ).show()
            finish()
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
        // Only one video at a time: a new one replaces the mini-player.
        current?.get()?.finish()
        current = java.lang.ref.WeakReference(this)
        setContentView(R.layout.activity_player)
        playerView = findViewById(R.id.video)
        controls = findViewById(R.id.controls)
        seek = findViewById(R.id.seek)
        timeNow = findViewById(R.id.timeNow)
        timeTotal = findViewById(R.id.timeTotal)
        btnPlay = findViewById(R.id.btnPlay)
        seekToast = findViewById(R.id.seekToast)
        buffering = findViewById(R.id.buffering)
        btnSpeed = findViewById(R.id.btnSpeed)
        btnSpeed.setOnClickListener { showSpeedDialog() }
        findViewById<View>(R.id.btnAudio).setOnClickListener { showAudioDialog() }
        findViewById<View>(R.id.btnSubs).setOnClickListener { showSubtitleDialog() }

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
                if (fromUser) timeNow.text = format(progress.toLong())
            }

            override fun onStartTrackingTouch(bar: SeekBar?) {
                dragging = true
                handler.removeCallbacks(hideControls)
            }

            override fun onStopTrackingTouch(bar: SeekBar?) {
                dragging = false
                player?.seekTo(seek.progress.toLong())
                keepControls()
            }
        })

        btnUnlock = findViewById(R.id.btnUnlock)
        btnZoom = findViewById(R.id.btnZoom)
        btnZoom.setOnClickListener { nextPictureSize(); keepControls() }
        findViewById<View>(R.id.btnLock).setOnClickListener { setLocked(true) }
        btnUnlock.setOnClickListener { setLocked(false) }
        onBackPressedDispatcher.addCallback(this, backWhileLocked)
        findViewById<View>(R.id.btnMini).setOnClickListener { enterMiniPlayer() }
        setUpGestures()

        buffering.visibility = View.VISIBLE
        val exo = buildPlayer(
            referer = intent.getStringExtra(EXTRA_REFERER),
            ua = intent.getStringExtra(EXTRA_UA)
        )
        player = exo
        playerView.player = exo
        exo.addListener(listener)
        val uri = if (path != null) Uri.fromFile(File(path)) else Uri.parse(url)
        val item = MediaItem.Builder().setUri(uri).apply {
            if (path != null) setSubtitleConfigurations(sidecarSubtitles(File(path)))
            // Playlists whose address does not end in .m3u8 would otherwise be treated as plain files.
            if (intent.getBooleanExtra(EXTRA_HLS, false)) setMimeType(MimeTypes.APPLICATION_M3U8)
            if (intent.getBooleanExtra(EXTRA_DASH, false)) setMimeType(MimeTypes.APPLICATION_MPD)
        }.build()
        exo.setMediaItem(item)
        exo.playWhenReady = true
        exo.prepare()
    }

    // ------------------------------------------------------------------ mini-player

    /** A small floating window that keeps playing while the person uses the app or the phone. */
    private fun enterMiniPlayer() {
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            Toast.makeText(this, R.string.player_no_mini, Toast.LENGTH_SHORT).show()
            return
        }
        setZoom(1f)
        val entered = try {
            enterPictureInPictureMode(PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9)).build())
        } catch (e: IllegalStateException) {
            false
        }
        if (!entered) Toast.makeText(this, R.string.player_no_mini, Toast.LENGTH_SHORT).show()
    }

    // Pressing Home while a video plays shrinks it instead of stopping it.
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (!pickingFile && player?.isPlaying == true) enterMiniPlayer()
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
            handler.removeCallbacks(hideControls)
            controls.visibility = View.GONE
            btnUnlock.visibility = View.GONE
            seekToast.visibility = View.GONE
        } else if (lifecycle.currentState == Lifecycle.State.CREATED) {
            finish() // the mini-player was closed
        } else {
            keepControls()
        }
    }

    override fun onStop() {
        player?.let {
            if (it.playWhenReady) {
                wasPlaying = true
                it.pause()
            }
        }
        super.onStop()
    }

    // ------------------------------------------------------------------ gestures, zoom, lock

    /**
     * Tap: show/hide controls. Double-tap a side: 10 seconds back/forward. Swipe up/down on the left:
     * brightness; on the right: volume. Pinch: zoom. While locked, a tap only shows the Unlock button.
     */
    private fun setUpGestures() {
        val gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                swipe = SWIPE_NONE
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (locked) showUnlock() else setControlsVisible(controls.visibility != View.VISIBLE)
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (locked) showUnlock()
                else if (e.x < playerView.width / 2f) skip(-SKIP_MS) else skip(SKIP_MS)
                return true
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
                if (locked || multiTouch || e1 == null) return false
                val height = playerView.height.toFloat()
                if (height <= 0f) return false
                if (swipe == SWIPE_NONE) {
                    // Leave the top and bottom edges to Android's own swipes.
                    val edge = e1.y < height * 0.1f || e1.y > height * 0.9f
                    swipe = if (edge || Math.abs(distanceX) > Math.abs(distanceY)) SWIPE_IGNORE
                    else if (e1.x < playerView.width / 2f) SWIPE_BRIGHTNESS else SWIPE_VOLUME
                    if (swipe == SWIPE_BRIGHTNESS) swipeStart = currentBrightness()
                    if (swipe == SWIPE_VOLUME) swipeStart = currentVolume()
                }
                // A swipe over 80% of the screen height covers the whole range.
                val value = (swipeStart + (e1.y - e2.y) / (height * 0.8f)).coerceIn(0f, 1f)
                when (swipe) {
                    SWIPE_BRIGHTNESS -> setBrightness(value)
                    SWIPE_VOLUME -> setVolume(value)
                }
                return true
            }
        })
        val pinch = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                setZoom((zoom * detector.scaleFactor).coerceIn(1f, 4f))
                showLevel(getString(R.string.player_zoom_level, (zoom * 100).toInt()))
                return true
            }
        })
        pinch.isQuickScaleEnabled = false
        val touch = View.OnTouchListener { _, ev ->
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) multiTouch = false
            if (ev.pointerCount > 1) multiTouch = true
            if (!locked) pinch.onTouchEvent(ev)
            gestures.onTouchEvent(ev)
            true
        }
        findViewById<View>(R.id.root).setOnTouchListener(touch)
        playerView.setOnTouchListener(touch)
    }

    /** A short message in the middle of the screen (brightness, volume, zoom). */
    private fun showLevel(text: String) {
        toastTotal = 0
        seekToast.text = text
        seekToast.visibility = View.VISIBLE
        handler.removeCallbacks(hideToast)
        handler.postDelayed(hideToast, 700L)
    }

    private fun currentBrightness(): Float {
        val own = window.attributes.screenBrightness
        if (own >= 0f) return own
        return try {
            (Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS) / 255f).coerceIn(0f, 1f)
        } catch (e: Settings.SettingNotFoundException) {
            0.5f
        }
    }

    /** Changes brightness for this screen only; the phone's own setting returns on leaving the player. */
    private fun setBrightness(value: Float) {
        val params = window.attributes
        params.screenBrightness = value.coerceAtLeast(0.01f)
        window.attributes = params
        showLevel(getString(R.string.player_brightness_level, (value * 100).toInt()))
    }

    private fun audio(): AudioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private fun currentVolume(): Float {
        val max = audio().getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        return if (max > 0) audio().getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max else 0f
    }

    private fun setVolume(value: Float) {
        val max = audio().getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        try {
            audio().setStreamVolume(AudioManager.STREAM_MUSIC, Math.round(value * max), 0)
        } catch (e: SecurityException) {
            // Do Not Disturb can forbid volume changes.
        }
        showLevel(getString(R.string.player_volume_level, (value * 100).toInt()))
    }

    private fun setZoom(value: Float) {
        zoom = value
        playerView.videoSurfaceView?.let {
            it.scaleX = value
            it.scaleY = value
        }
    }

    /** Fit (whole picture), Crop (fill the screen, edges cut), Stretch (fill the screen, shape changed). */
    private fun nextPictureSize() {
        setZoom(1f)
        val (mode, label) = when (playerView.resizeMode) {
            AspectRatioFrameLayout.RESIZE_MODE_FIT -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM to R.string.player_size_crop
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> AspectRatioFrameLayout.RESIZE_MODE_FILL to R.string.player_size_stretch
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT to R.string.player_size_fit
        }
        playerView.resizeMode = mode
        btnZoom.setText(label)
        showLevel(getString(label))
    }

    private fun setLocked(on: Boolean) {
        locked = on
        backWhileLocked.isEnabled = on
        if (on) {
            setControlsVisible(false)
            showUnlock()
        } else {
            handler.removeCallbacks(hideUnlock)
            btnUnlock.visibility = View.GONE
            keepControls()
        }
    }

    private fun showUnlock() {
        btnUnlock.visibility = View.VISIBLE
        handler.removeCallbacks(hideUnlock)
        handler.postDelayed(hideUnlock, 2500L)
    }

    /**
     * Local files, plain http(s) files and HLS playlists all go through one data source, which sends
     * the page's Referer, user agent and cookies the same way the downloader does.
     */
    private fun buildPlayer(referer: String?, ua: String?): ExoPlayer {
        val headers = HashMap<String, String>()
        if (!referer.isNullOrBlank()) headers["Referer"] = referer
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(if (ua.isNullOrBlank()) "Mozilla/5.0" else ua)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15000)
            .setReadTimeoutMs(20000)
            .setDefaultRequestProperties(headers)
        val withCookies = ResolvingDataSource.Factory(
            DefaultDataSource.Factory(this, http),
            ResolvingDataSource.Resolver { spec: DataSpec ->
                val scheme = spec.uri.scheme
                if (scheme == "http" || scheme == "https") {
                    val cookie = CookieManager.getInstance().getCookie(spec.uri.toString())
                    if (cookie.isNullOrBlank()) spec else spec.withAdditionalHeaders(mapOf("Cookie" to cookie))
                } else {
                    spec
                }
            }
        )
        // Fall back to another decoder when the first one for a format (HEVC, for example) fails to start.
        val renderers = DefaultRenderersFactory(this).setEnableDecoderFallback(true)
        return ExoPlayer.Builder(this, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(this).setDataSourceFactory(withCookies))
            .build()
    }

    // ------------------------------------------------------------------ speed, audio, subtitles

    private fun speedLabel(f: Float): String =
        (if (f % 1f == 0f) f.toInt().toString() else f.toString()) + "x"

    /** Keeps the controls on screen while a choice list is open, then lets them hide again. */
    private fun showChoice(title: Int, labels: Array<String>, current: Int, onPick: (Int, AlertDialog) -> Unit) {
        handler.removeCallbacks(hideControls)
        // Single-choice lists stay open after a tap, so each pick decides whether to close the list.
        AlertDialog.Builder(this)
            .setTitle(title)
            .setSingleChoiceItems(labels, current) { d, which -> onPick(which, d as AlertDialog) }
            .setNegativeButton(R.string.cancel, null)
            .setOnDismissListener { keepControls() }
            .show()
    }

    private fun showSpeedDialog() {
        val p = player ?: return
        val labels = Array(speeds.size) { speedLabel(speeds[it]) }
        val now = speeds.indexOfFirst { it == p.playbackParameters.speed }
        showChoice(R.string.player_speed, labels, now) { i, dialog ->
            p.setPlaybackSpeed(speeds[i])
            btnSpeed.text = speedLabel(speeds[i])
            dialog.dismiss()
        }
    }

    private class TrackChoice(
        val group: Tracks.Group,
        val index: Int,
        val label: String,
        val supported: Boolean,
        val selected: Boolean
    )

    private fun trackChoices(type: Int): List<TrackChoice> {
        val groups = player?.currentTracks?.groups ?: return emptyList()
        val out = ArrayList<TrackChoice>()
        var n = 0
        for (g in groups) {
            if (g.type != type) continue
            for (i in 0 until g.length) {
                n++
                var label = trackLabel(g.getTrackFormat(i), type, n)
                if (!g.isTrackSupported(i)) label += " (" + getString(R.string.player_not_supported) + ")"
                out.add(TrackChoice(g, i, label, g.isTrackSupported(i), g.isTrackSelected(i)))
            }
        }
        return out
    }

    private fun trackLabel(f: Format, type: Int, n: Int): String {
        val lang = f.language?.takeIf { it.isNotBlank() && it != "und" }
            ?.let { Locale.forLanguageTag(it).displayLanguage.takeIf { d -> d.isNotBlank() } ?: it }
        val name = f.label?.takeIf { it.isNotBlank() } ?: lang ?: getString(
            if (type == C.TRACK_TYPE_AUDIO) R.string.player_audio_track_n else R.string.player_sub_track_n, n
        )
        val extra = ArrayList<String>()
        if (type == C.TRACK_TYPE_AUDIO) {
            when (f.channelCount) {
                Format.NO_VALUE -> Unit
                1 -> extra.add("mono")
                2 -> extra.add("stereo")
                6 -> extra.add("5.1")
                8 -> extra.add("7.1")
                else -> extra.add(f.channelCount.toString() + "ch")
            }
            audioCodecName(f.sampleMimeType)?.let { extra.add(it) }
        } else if ((f.selectionFlags and C.SELECTION_FLAG_FORCED) != 0) {
            extra.add("forced")
        }
        return if (extra.isEmpty()) name else name + " \u2022 " + extra.joinToString(" ")
    }

    private fun audioCodecName(mime: String?): String? {
        if (mime == null) return null
        return when {
            mime == "audio/ac3" -> "AC3"
            mime == "audio/eac3" || mime == "audio/eac3-joc" -> "E-AC3"
            mime == "audio/mp4a-latm" -> "AAC"
            mime == "audio/mpeg" || mime == "audio/mpeg-L2" -> "MP3"
            mime == "audio/opus" -> "Opus"
            mime == "audio/flac" -> "FLAC"
            mime == "audio/true-hd" -> "TrueHD"
            mime.startsWith("audio/vnd.dts") -> "DTS"
            else -> mime.substringAfter('/').uppercase()
        }
    }

    private fun selectTrack(c: TrackChoice) {
        val p = player ?: return
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(c.group.type, false)
            .setOverrideForType(TrackSelectionOverride(c.group.mediaTrackGroup, listOf(c.index)))
            .build()
    }

    private fun showAudioDialog() {
        val list = trackChoices(C.TRACK_TYPE_AUDIO)
        if (list.isEmpty()) {
            Toast.makeText(this, R.string.player_no_audio, Toast.LENGTH_SHORT).show()
            return
        }
        showChoice(R.string.player_audio, Array(list.size) { list[it].label }, list.indexOfFirst { it.selected }) { i, dialog ->
            val c = list[i]
            if (c.supported) {
                selectTrack(c)
                dialog.dismiss()
            } else {
                Toast.makeText(this, R.string.player_track_not_supported, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showSubtitleDialog() {
        val p = player ?: return
        val list = trackChoices(C.TRACK_TYPE_TEXT)
        // Row 0 turns subtitles off, then each track, then "Load subtitle file".
        val labels = ArrayList<String>()
        labels.add(getString(R.string.player_subs_off))
        list.forEach { labels.add(it.label) }
        labels.add(getString(R.string.player_subs_load))
        val off = p.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
        val picked = list.indexOfFirst { it.selected }
        val current = if (off || picked < 0) 0 else picked + 1
        showChoice(R.string.player_subtitles, labels.toTypedArray(), current) { i, dialog ->
            when {
                i == 0 -> {
                    p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                        .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                        .build()
                    dialog.dismiss()
                }
                i == labels.size - 1 -> {
                    dialog.dismiss()
                    pickingFile = true
                    pickSubtitle.launch(arrayOf("*/*"))
                }
                else -> {
                    val c = list[i - 1]
                    if (c.supported) {
                        selectTrack(c)
                        dialog.dismiss()
                    } else {
                        Toast.makeText(this, R.string.player_track_not_supported, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun subtitleMime(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "vtt" -> MimeTypes.TEXT_VTT
        "ass", "ssa" -> MimeTypes.TEXT_SSA
        "ttml", "xml", "dfxp" -> MimeTypes.APPLICATION_TTML
        else -> MimeTypes.APPLICATION_SUBRIP
    }

    private fun displayName(uri: Uri): String {
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val n = c.getString(0)
                    if (!n.isNullOrBlank()) return n
                }
            }
        } catch (e: Exception) {
            // fall through to the last part of the address
        }
        return uri.lastPathSegment ?: "subtitles.srt"
    }

    /** Subtitle files sitting next to a downloaded video (same name, .srt/.vtt/.ass) are offered automatically. */
    private fun sidecarSubtitles(video: File): List<MediaItem.SubtitleConfiguration> {
        val dir = video.parentFile ?: return emptyList()
        val base = video.nameWithoutExtension
        val found = dir.listFiles()?.filter {
            it.isFile && it.name != video.name && it.name.startsWith("$base.") &&
                it.extension.lowercase() in setOf("srt", "vtt", "ass", "ssa")
        }?.sortedBy { it.name } ?: return emptyList()
        return found.mapIndexed { i, f ->
            MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(f))
                .setMimeType(subtitleMime(f.name))
                .setLabel(f.name)
                .setSelectionFlags(if (i == 0) C.SELECTION_FLAG_DEFAULT else 0)
                .build()
        }
    }

    /** Adds a subtitle file the person picked and keeps playing from the same spot. */
    private fun addSubtitle(uri: Uri) {
        val exo = player ?: return
        val current = exo.currentMediaItem ?: return
        val name = displayName(uri)
        val cfg = MediaItem.SubtitleConfiguration.Builder(uri)
            .setMimeType(subtitleMime(name))
            .setLabel(name)
            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
            .build()
        val existing = current.localConfiguration?.subtitleConfigurations ?: emptyList()
        itemBeforeSubtitle = current
        subtitleJustAdded = true
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .build()
        exo.setMediaItem(current.buildUpon().setSubtitleConfigurations(existing + cfg).build(), exo.currentPosition)
        exo.prepare()
        Toast.makeText(this, R.string.player_sub_loaded, Toast.LENGTH_SHORT).show()
    }

    private fun onReady() {
        val p = player ?: return
        val d = p.duration
        if (d != C.TIME_UNSET && d > 0) {
            seek.max = d.toInt()
            timeTotal.text = format(d)
        }
        if (!prepared) {
            prepared = true
            keepControls()
        }
        updatePlayIcon()
    }

    private fun skip(deltaMs: Int) {
        val p = player ?: return
        if (!prepared) return
        val d = p.duration
        val limit = if (d != C.TIME_UNSET && d > 0) maxOf(d - 500, 0) else Long.MAX_VALUE
        val target = (p.currentPosition + deltaMs).coerceIn(0L, limit)
        p.seekTo(target)
        seek.progress = target.toInt()
        timeNow.text = format(target)
        toastTotal += deltaMs / 1000
        seekToast.text = (if (toastTotal >= 0) "+" else "") + toastTotal + "s"
        seekToast.visibility = View.VISIBLE
        handler.removeCallbacks(hideToast)
        handler.postDelayed(hideToast, 700L)
    }

    private fun togglePlay() {
        val p = player ?: return
        if (!prepared) return
        if (p.playbackState == Player.STATE_ENDED) {
            p.seekTo(0L)
            p.play()
        } else if (p.isPlaying) {
            p.pause()
        } else {
            p.play()
        }
        updatePlayIcon()
    }

    private fun updatePlayIcon() {
        val playing = player?.isPlaying == true
        btnPlay.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
    }

    private fun updateProgress() {
        val p = player ?: return
        if (!prepared || dragging) return
        val d = p.duration
        if (d != C.TIME_UNSET && d > 0 && seek.max != d.toInt()) {
            seek.max = d.toInt()
            timeTotal.text = format(d)
        }
        val pos = p.currentPosition
        seek.progress = pos.toInt()
        seek.secondaryProgress = p.bufferedPosition.coerceAtMost(seek.max.toLong()).toInt()
        timeNow.text = format(pos)
        updatePlayIcon()
    }

    private fun setControlsVisible(show: Boolean) {
        handler.removeCallbacks(hideControls)
        controls.visibility = if (show) View.VISIBLE else View.GONE
        if (show) keepControls()
    }

    private fun keepControls() {
        if (locked || isInPictureInPictureMode) return
        controls.visibility = View.VISIBLE
        handler.removeCallbacks(hideControls)
        if (player?.isPlaying == true) handler.postDelayed(hideControls, 3500L)
    }

    private fun format(ms: Long): String {
        val t = (ms / 1000).coerceAtLeast(0)
        val h = t / 3600
        val m = (t % 3600) / 60
        val s = t % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%d:%02d", m, s)
    }

    override fun onResume() {
        super.onResume()
        handler.post(ticker)
        if (prepared && wasPlaying) player?.play()
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(ticker)
        if (!isInPictureInPictureMode) {
            player?.let {
                wasPlaying = it.playWhenReady
                it.pause()
            }
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        player?.let {
            it.removeListener(listener)
            playerView.player = null
            it.release()
        }
        player = null
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_PATH = "path"
        private const val EXTRA_URL = "url"
        private const val EXTRA_REFERER = "referer"
        private const val EXTRA_UA = "ua"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_HLS = "hls"
        private const val EXTRA_DASH = "dash"
        private const val SKIP_MS = 10_000
        private var current: java.lang.ref.WeakReference<PlayerActivity>? = null
        private const val SWIPE_NONE = 0
        private const val SWIPE_IGNORE = 1
        private const val SWIPE_BRIGHTNESS = 2
        private const val SWIPE_VOLUME = 3

        fun start(ctx: Context, path: String) {
            ctx.startActivity(Intent(ctx, PlayerActivity::class.java).putExtra(EXTRA_PATH, path))
        }

        /** Streams a link from the browser so the person can check which video it is before downloading. */
        fun startUrl(ctx: Context, url: String, referer: String?, ua: String?, hls: Boolean = false, dash: Boolean = false) {
            ctx.startActivity(
                Intent(ctx, PlayerActivity::class.java)
                    .putExtra(EXTRA_URL, url)
                    .putExtra(EXTRA_REFERER, referer)
                    .putExtra(EXTRA_UA, ua)
                    .putExtra(EXTRA_HLS, hls)
                    .putExtra(EXTRA_DASH, dash)
            )
        }
    }
}
