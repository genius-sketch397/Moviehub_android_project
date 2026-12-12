package com.moviehub.app

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.MediaController
import android.widget.Toast
import android.widget.VideoView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/** Plays a downloaded video inside the app. */
class PlayerActivity : AppCompatActivity() {

    private lateinit var video: VideoView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val path = intent.getStringExtra(EXTRA_PATH) ?: run {
            finish()
            return
        }
        setContentView(R.layout.activity_player)
        video = findViewById(R.id.video)

        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())

        val mc = MediaController(this)
        mc.setAnchorView(video)
        video.setMediaController(mc)
        video.setOnPreparedListener { it.start() }
        video.setOnErrorListener { _, _, _ ->
            Toast.makeText(this, R.string.dl_cannot_play, Toast.LENGTH_LONG).show()
            finish()
            true
        }
        video.setVideoPath(path)
    }

    override fun onPause() {
        super.onPause()
        video.pause()
    }

    companion object {
        private const val EXTRA_PATH = "path"

        fun start(ctx: Context, path: String) {
            ctx.startActivity(Intent(ctx, PlayerActivity::class.java).putExtra(EXTRA_PATH, path))
        }
    }
}
