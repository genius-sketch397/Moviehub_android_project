package com.skullcane.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.format.Formatter
import android.widget.Toast
import androidx.core.app.NotificationCompat

/**
 * Keeps the app alive while downloads run and shows one notification for all of them (with a
 * "Pause all" button). The downloads themselves run on their own threads (see [DownloadCenter]),
 * so they never depend on this service.
 */
class HlsService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = applicationContext
        when (intent?.action) {
            ACTION_PAUSE_ALL -> DownloadCenter.pauseAll()
            ACTION_RESUME_ALL -> DownloadCenter.resumeAll(app)
        }
        ensureChannel(this)
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val first = activeNotification(this, DownloadCenter.visible())
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, first, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, first)
        }

        val gen = ++generation
        val handler = Handler(Looper.getMainLooper())
        handler.post(object : Runnable {
            override fun run() {
                if (gen != generation) return
                val jobs = DownloadCenter.visible()
                val busy = jobs.any { it.status == JobStatus.RUNNING || it.status == JobStatus.QUEUED }
                if (busy) {
                    jobs.filter { it.status == JobStatus.RUNNING }.forEach { it.sample() }
                    nm.notify(NOTIF_ID, activeNotification(this@HlsService, jobs))
                    handler.postDelayed(this, 1000L)
                } else {
                    stopForeground(Service.STOP_FOREGROUND_DETACH)
                    if (jobs.any { it.status == JobStatus.PAUSED }) {
                        nm.notify(NOTIF_ID, pausedNotification(this@HlsService))
                    } else {
                        nm.cancel(NOTIF_ID)
                    }
                    stopSelf()
                }
            }
        })
        return START_NOT_STICKY
    }

    companion object {
        private const val CHANNEL = "streams"
        private const val NOTIF_ID = 4242
        const val ACTION_PAUSE_ALL = "com.skullcane.app.PAUSE_ALL"
        const val ACTION_RESUME_ALL = "com.skullcane.app.RESUME_ALL"

        @Volatile
        private var generation = 0

        /** Set by the browser while it is on screen: (message, stream url, referer, user agent). */
        @Volatile
        var failureListener: ((String, String, String?, String?) -> Unit)? = null

        // ------------------------------------------------------------ starting stream downloads

        fun start(
            ctx: Context,
            url: String,
            referer: String?,
            ua: String?,
            name: String,
            maxHeight: Int = Int.MAX_VALUE,
            extra: Map<String, String> = emptyMap()
        ) {
            val app = ctx.applicationContext
            val id = java.util.UUID.randomUUID().toString()
            DownloadCenter.submit(app, streamJob(app, id, url, referer, ua, name, maxHeight, extra))
        }

        /** A stream download that was stopped earlier; it appears as paused until resumed. */
        fun jobFor(app: Context, s: HlsResume.State): Job =
            streamJob(app, s.id, s.playlistUrl, s.referer, s.ua, s.name, s.maxHeight, s.extra)

        private fun streamJob(
            app: Context,
            id: String,
            url: String,
            referer: String?,
            ua: String?,
            name: String,
            maxHeight: Int,
            extra: Map<String, String>
        ): Job = Job(
            id = id,
            name = name,
            isStream = true,
            runner = { job ->
                try {
                    val file = Hls.download(app, url, referer, ua, name, maxHeight, id, job, extra) { _, _ -> }
                    app.getString(R.string.hls_done, file.name) + job.note
                } catch (e: Hls.Paused) {
                    throw e
                } catch (e: Hls.Unsupported) {
                    if (e.canRetryElsewhere && !job.cancel) job.markFailed(url, referer, ua)
                    throw e
                } catch (e: Throwable) {
                    if (!job.cancel) job.markFailed(url, referer, ua)
                    throw e
                }
            },
            hasSavedState = { HlsResume.load(app, id) != null },
            discard = { HlsResume.load(app, id)?.let { HlsResume.discard(app, it) } },
            onFailed = { job, shown ->
                val retry = job.failedUrl
                Handler(Looper.getMainLooper()).post {
                    val listener = failureListener
                    if (retry != null && listener != null) {
                        listener(shown, retry, referer, ua)
                    } else {
                        Toast.makeText(app, shown, Toast.LENGTH_LONG).show()
                    }
                }
            }
        )

        // ------------------------------------------------------------ notifications

        private fun ensureChannel(ctx: Context) {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, ctx.getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW)
            )
        }

        private fun openDownloads(ctx: Context): PendingIntent = PendingIntent.getActivity(
            ctx, 0, Intent(ctx, DownloadsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        private fun serviceAction(ctx: Context, action: String, code: Int): PendingIntent =
            PendingIntent.getForegroundService(
                ctx, code, Intent(ctx, HlsService::class.java).setAction(action),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )

        private fun activeNotification(ctx: Context, jobs: List<Job>): Notification {
            val running = jobs.filter { it.status == JobStatus.RUNNING }
            val queued = jobs.filter { it.status == JobStatus.QUEUED }
            val total = running.size + queued.size
            val b = NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(openDownloads(ctx))
                .addAction(0, ctx.getString(R.string.svc_pause_all), serviceAction(ctx, ACTION_PAUSE_ALL, 1))

            if (running.isEmpty()) {
                return b.setContentTitle(ctx.getString(R.string.svc_title_n, total))
                    .setContentText(ctx.getString(R.string.hls_starting))
                    .setProgress(0, 0, true)
                    .build()
            }
            val speed = running.sumOf { it.speed }
            val percents = running.map { it.percent() }.filter { it >= 0 }
            val average = if (percents.isEmpty()) -1 else percents.average().toInt()
            val speedText = if (speed > 0) Formatter.formatShortFileSize(ctx, speed) + "/s" else ""
            val single = running.size == 1 && queued.isEmpty()

            val text = when {
                single && !running[0].phase.startsWith("Downloading") && running[0].phase.isNotEmpty() -> running[0].phase
                else -> listOf(if (average >= 0) "$average%" else "", speedText).filter { it.isNotEmpty() }.joinToString("  \u2022  ")
            }
            b.setContentTitle(if (single) running[0].name else ctx.getString(R.string.svc_title_n, total))
                .setContentText(text.ifEmpty { ctx.getString(R.string.hls_starting) })
            if (average >= 0) b.setProgress(100, average, false) else b.setProgress(0, 0, true)
            if (!single) {
                val style = NotificationCompat.InboxStyle()
                for (j in running.take(5)) {
                    val p = j.percent()
                    style.addLine(j.name + (if (p >= 0) "  $p%" else ""))
                }
                if (queued.isNotEmpty()) style.addLine(ctx.getString(R.string.svc_waiting_n, queued.size))
                b.setStyle(style)
            }
            return b.build()
        }

        private fun pausedNotification(ctx: Context): Notification =
            NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(ctx.getString(R.string.svc_paused_title))
                .setContentText(ctx.getString(R.string.svc_paused_text))
                .setContentIntent(openDownloads(ctx))
                .addAction(0, ctx.getString(R.string.resume), serviceAction(ctx, ACTION_RESUME_ALL, 2))
                .setAutoCancel(false)
                .build()

        /** A separate notification when a download ends, so it is still there after the progress one goes away. */
        fun notifyFinished(ctx: Context, job: Job, text: String, failed: Boolean) {
            ensureChannel(ctx)
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val b = NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(if (failed) android.R.drawable.stat_notify_error else android.R.drawable.stat_sys_download_done)
                .setContentTitle(job.name)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setContentIntent(openDownloads(ctx))
            val failedUrl = job.failedUrl
            if (failed && failedUrl != null) {
                val intents = ExternalDownloader.intentFor(failedUrl, job.failedReferer, job.failedUa)
                val intent = intents.firstOrNull { it.resolveActivity(ctx.packageManager) != null } ?: intents.first()
                b.addAction(
                    0, ctx.getString(R.string.send_to_1dm),
                    PendingIntent.getActivity(
                        ctx, 3 + (job.id.hashCode() and 0xff), intent,
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                    )
                )
            }
            nm.notify(6000 + (job.id.hashCode() and 0xfff), b.build())
        }
    }
}
