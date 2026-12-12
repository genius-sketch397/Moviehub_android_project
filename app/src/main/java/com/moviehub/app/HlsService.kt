package com.moviehub.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/** Runs a clear HLS VOD download in the foreground with live progress. */
class HlsService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val url = intent?.getStringExtra(EXTRA_URL)
        val referer = intent?.getStringExtra(EXTRA_REFERER)
        val ua = intent?.getStringExtra(EXTRA_UA)
        val name = intent?.getStringExtra(EXTRA_NAME) ?: "video"
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW))
        val builder = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(name).setContentText(getString(R.string.hls_starting))
            .setOngoing(true).setOnlyAlertOnce(true).setProgress(0, 0, true)

        if (Build.VERSION.SDK_INT >= 29)
            startForeground(NOTIF_ID, builder.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(NOTIF_ID, builder.build())

        if (url.isNullOrBlank()) {
            HlsState.finish(getString(R.string.hls_failed))
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }

        Thread {
            val result = try {
                HlsState.phase = "Reading playlist"
                HlsState.beat()
                manager.notify(NOTIF_ID, builder.setContentText("Reading playlist...").build())
                val file = Hls.download(applicationContext, url, referer, ua, name) { done, total ->
                    HlsState.phase = "Downloading"
                    HlsState.done = done
                    HlsState.total = total
                    HlsState.beat()
                    builder.setProgress(total, done, false).setContentText("$done / $total segments")
                    manager.notify(NOTIF_ID, builder.build())
                }
                getString(R.string.hls_done, file.name)
            } catch (e: Hls.Unsupported) {
                e.message ?: getString(R.string.hls_failed)
            } catch (e: Throwable) {
                getString(R.string.hls_failed_why, e.message ?: e.javaClass.simpleName)
            }

            HlsState.finish(result)
            stopForeground(STOP_FOREGROUND_DETACH)
            manager.notify(NOTIF_ID, NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(name).setContentText(result).setAutoCancel(true).build())
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(applicationContext, result, Toast.LENGTH_LONG).show()
            }
            stopSelf(startId)
        }.start()
        return START_NOT_STICKY
    }

    companion object {
        private const val CHANNEL = "moviehub_streams"
        private const val NOTIF_ID = 4242
        private const val EXTRA_URL = "url"
        private const val EXTRA_REFERER = "referer"
        private const val EXTRA_UA = "ua"
        private const val EXTRA_NAME = "name"
        @Volatile private var starting = false

        @Synchronized
        fun start(ctx: Context, url: String, referer: String?, ua: String?, name: String) {
            val stale = HlsState.active && System.currentTimeMillis() - HlsState.lastBeat > 90_000L
            if ((HlsState.active && !stale) || starting) {
                Toast.makeText(ctx, R.string.hls_busy, Toast.LENGTH_LONG).show()
                return
            }
            if (stale) HlsState.finish("Previous stream task stopped responding. You can start again.")
            starting = true
            HlsState.begin(name)
            val intent = Intent(ctx, HlsService::class.java)
                .putExtra(EXTRA_URL, url).putExtra(EXTRA_REFERER, referer)
                .putExtra(EXTRA_UA, ua).putExtra(EXTRA_NAME, name)
            try {
                ContextCompat.startForegroundService(ctx, intent)
                Toast.makeText(ctx, R.string.hls_started, Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                HlsState.finish("Could not start the download: " + (e.message ?: e.javaClass.simpleName))
                Toast.makeText(ctx, HlsState.lastMessage, Toast.LENGTH_LONG).show()
            } finally {
                starting = false
            }
        }
    }
}
