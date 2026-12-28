package com.skullcane.app

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import androidx.core.content.ContextCompat

enum class JobStatus { QUEUED, RUNNING, PAUSED, DONE, FAILED }

/**
 * One download (a stream or a plain file) and everything a screen needs to show about it.
 * The numbers are written by the download thread and read by the Downloads screen and the notification.
 */
class Job(
    val id: String,
    val name: String,
    val isStream: Boolean,
    /** Does the work on a background thread and returns the "saved" message. Throws [Hls.Paused] to pause. */
    val runner: (Job) -> String,
    /** True when a partial download is stored, so Resume can continue it. */
    val hasSavedState: () -> Boolean,
    /** Deletes the partial files and the stored progress. */
    val discard: () -> Unit,
    /** Called on failure with the message to show. */
    val onFailed: (Job, String) -> Unit
) {
    @Volatile var status = JobStatus.QUEUED
    @Volatile var phase = ""
    @Volatile var done = 0
    @Volatile var total = 0
    @Volatile var bytes = 0L
    @Volatile var sizeBytes = -1L
    @Volatile var connections = 0
    @Volatile var cancel = false
    @Volatile var pause = false
    @Volatile var canPause = true
    @Volatile var note = ""
    @Volatile var message = ""
    @Volatile var hidden: String? = null
    @Volatile var finishedAt = 0L
    @Volatile var speed = 0L
    @Volatile var failedUrl: String? = null
    @Volatile var failedReferer: String? = null
    @Volatile var failedUa: String? = null
    @Volatile var lastBeat = 0L

    private var sampleTime = 0L
    private var sampleBytes = 0L

    fun beat() {
        lastBeat = System.currentTimeMillis()
    }

    fun markFailed(url: String, referer: String?, ua: String?) {
        failedUrl = url
        failedReferer = referer
        failedUa = ua
    }

    /** Called just before a (re)start. Progress numbers stay, so the bar does not jump back to zero. */
    internal fun prepareRun() {
        cancel = false
        pause = false
        message = ""
        note = ""
        failedUrl = null
        phase = "Starting"
        speed = 0L
        sampleTime = 0L
        beat()
    }

    /** Works out the speed over roughly the last second. Called from the screen and the notification. */
    @Synchronized
    fun sample() {
        val now = SystemClock.elapsedRealtime()
        if (sampleTime == 0L) {
            sampleTime = now
            sampleBytes = bytes
            return
        }
        val dt = now - sampleTime
        if (dt >= 1000L) {
            speed = if (status == JobStatus.RUNNING) ((bytes - sampleBytes).coerceAtLeast(0L) * 1000L / dt) else 0L
            sampleTime = now
            sampleBytes = bytes
        }
    }

    /** 0..100, or -1 when the size is not known yet. */
    fun percent(): Int {
        if (sizeBytes > 0) return (bytes * 100 / sizeBytes).toInt().coerceIn(0, 100)
        if (total > 0) return (done * 100L / total).toInt().coerceIn(0, 100)
        return -1
    }
}

/**
 * Runs the downloads: up to [MAX_ACTIVE] at once, the rest wait in line and start by themselves.
 * Any running download can be paused (its progress is stored on disk) and resumed later, even after
 * the app was closed.
 */
object DownloadCenter {

    const val MAX_ACTIVE = 3
    private const val KEEP_DONE_MS = 12_000L

    private val lock = Any()
    private val jobs = ArrayList<Job>()
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var app: Context? = null

    /** Goes up every time a download ends, so screens know to reload the file list. */
    @Volatile var version = 0

    // ------------------------------------------------------------------ reading

    /** Jobs worth showing: everything running, waiting, paused or failed, and finished ones for a few seconds. */
    fun visible(): List<Job> = synchronized(lock) {
        val now = System.currentTimeMillis()
        jobs.removeAll { it.status == JobStatus.DONE && now - it.finishedAt > KEEP_DONE_MS }
        jobs.toList()
    }

    fun hasActive(): Boolean = synchronized(lock) {
        jobs.any { it.status == JobStatus.RUNNING || it.status == JobStatus.QUEUED }
    }

    fun hasPaused(): Boolean = synchronized(lock) { jobs.any { it.status == JobStatus.PAUSED } }

    /** File names that are being written right now and should not appear in the list of finished downloads. */
    fun hiddenNames(): Set<String> = synchronized(lock) {
        jobs.filter { it.status == JobStatus.RUNNING }.mapNotNull { it.hidden }.toSet()
    }

    // ------------------------------------------------------------------ starting

    fun submit(ctx: Context, job: Job) {
        val a = ctx.applicationContext
        app = a
        var waiting = 0
        var startsNow = true
        synchronized(lock) {
            job.status = JobStatus.QUEUED
            jobs.add(job)
            startsNow = jobs.count { it.status == JobStatus.RUNNING } < MAX_ACTIVE
            waiting = jobs.count { it.status == JobStatus.QUEUED }
        }
        toast(
            a,
            if (startsNow) a.getString(R.string.dl_started, job.name)
            else a.getString(R.string.dl_queued, job.name, waiting)
        )
        startService(a)
        schedule()
    }

    private fun schedule() {
        val toStart = ArrayList<Job>()
        synchronized(lock) {
            var running = jobs.count { it.status == JobStatus.RUNNING }
            for (j in jobs) {
                if (running >= MAX_ACTIVE) break
                if (j.status == JobStatus.QUEUED) {
                    j.status = JobStatus.RUNNING
                    running++
                    toStart.add(j)
                }
            }
        }
        for (j in toStart) {
            j.prepareRun()
            Thread({ runJob(j) }, "download-" + j.id.take(6)).start()
        }
    }

    private fun startService(a: Context) {
        try {
            ContextCompat.startForegroundService(a, Intent(a, HlsService::class.java))
        } catch (e: Exception) {
            // The downloads still run; progress is shown under Downloads.
        }
    }

    // ------------------------------------------------------------------ running

    private fun runJob(job: Job) {
        val a = app ?: return
        var outcome = JobStatus.DONE
        var removed = false
        var text = ""
        try {
            text = job.runner(job)
        } catch (e: Hls.Paused) {
            outcome = JobStatus.PAUSED
        } catch (e: Throwable) {
            if (job.cancel) {
                removed = true
            } else {
                outcome = JobStatus.FAILED
                text = errorText(a, job, e)
            }
        }
        if (removed) {
            try {
                job.discard()
            } catch (e: Exception) {
                // nothing left to clean
            }
        }
        synchronized(lock) {
            if (removed) {
                jobs.remove(job)
            } else {
                job.status = outcome
                job.message = text
                job.finishedAt = System.currentTimeMillis()
                job.speed = 0L
            }
        }
        version++
        when {
            removed -> toast(a, a.getString(R.string.dl_cancelled, job.name))
            outcome == JobStatus.DONE -> {
                toast(a, text)
                HlsService.notifyFinished(a, job, text, false)
            }
            outcome == JobStatus.FAILED -> {
                job.onFailed(job, text)
                HlsService.notifyFinished(a, job, text, true)
            }
        }
        schedule()
    }

    private fun errorText(a: Context, job: Job, e: Throwable): String {
        val base = when {
            e is Hls.Unsupported -> e.message ?: a.getString(R.string.hls_failed)
            job.isStream -> a.getString(R.string.hls_failed_why, e.message ?: e.javaClass.simpleName)
            else -> a.getString(R.string.dl_failed_why, e.message ?: e.javaClass.simpleName)
        }
        val canResume = try {
            job.hasSavedState()
        } catch (x: Exception) {
            false
        }
        return if (canResume) base + " " + a.getString(R.string.hls_can_resume) else base
    }

    // ------------------------------------------------------------------ controls

    fun pause(job: Job) {
        synchronized(lock) {
            when (job.status) {
                JobStatus.RUNNING -> if (job.canPause) job.pause = true
                JobStatus.QUEUED -> job.status = JobStatus.PAUSED
                else -> Unit
            }
            Unit
        }
        schedule()
    }

    fun resume(ctx: Context, job: Job) {
        val a = ctx.applicationContext
        app = a
        var ok = false
        synchronized(lock) {
            val canResume = job.status == JobStatus.PAUSED ||
                (job.status == JobStatus.FAILED && try { job.hasSavedState() } catch (e: Exception) { false })
            if (canResume) {
                job.pause = false
                job.cancel = false
                job.message = ""
                job.status = JobStatus.QUEUED
                ok = true
            }
        }
        if (ok) {
            startService(a)
            schedule()
        }
    }

    /** Stops a running download and throws its partial files away, or removes a waiting, paused or failed one. */
    fun cancel(job: Job) {
        var discardNow = false
        synchronized(lock) {
            when (job.status) {
                JobStatus.RUNNING -> {
                    job.cancel = true
                    job.pause = false
                }
                JobStatus.QUEUED, JobStatus.PAUSED, JobStatus.FAILED -> {
                    jobs.remove(job)
                    discardNow = true
                }
                JobStatus.DONE -> jobs.remove(job)
            }
            Unit
        }
        if (discardNow) Thread { try { job.discard() } catch (e: Exception) { } }.start()
        version++
    }

    fun dismiss(job: Job) {
        synchronized(lock) { jobs.remove(job) }
    }

    fun pauseAll() {
        val list = synchronized(lock) { jobs.toList() }
        list.forEach { if (it.status == JobStatus.RUNNING || it.status == JobStatus.QUEUED) pause(it) }
    }

    fun resumeAll(ctx: Context) {
        val list = synchronized(lock) { jobs.filter { it.status == JobStatus.PAUSED } }
        list.forEach { resume(ctx, it) }
    }

    fun clearQueue() {
        val removed = synchronized(lock) {
            val q = jobs.filter { it.status == JobStatus.QUEUED }
            jobs.removeAll(q.toSet())
            q
        }
        Thread { removed.forEach { try { it.discard() } catch (e: Exception) { } } }.start()
    }

    // ------------------------------------------------------------------ after the app was closed

    /** Brings back downloads that were stopped half-way (as paused ones), so they can be resumed. */
    fun restore(ctx: Context) {
        val a = ctx.applicationContext
        app = a
        val known = synchronized(lock) { jobs.map { it.id }.toSet() }
        val restored = ArrayList<Job>()
        for (s in HlsResume.list(a, known)) {
            restored.add(HlsService.jobFor(a, s).also {
                it.done = s.done
                it.total = s.total
            })
        }
        for (s in FileResume.list(a, known)) {
            restored.add(FileDownloader.jobFor(a, s).also {
                it.sizeBytes = s.total
                it.bytes = s.doneBytes()
            })
        }
        if (restored.isEmpty()) return
        synchronized(lock) {
            for (j in restored) {
                if (jobs.none { it.id == j.id }) {
                    j.status = JobStatus.PAUSED
                    jobs.add(j)
                }
            }
        }
    }

    private fun toast(a: Context, msg: String) {
        main.post { Toast.makeText(a, msg, Toast.LENGTH_LONG).show() }
    }
}
