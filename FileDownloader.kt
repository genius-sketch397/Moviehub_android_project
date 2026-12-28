package com.skullcane.app

import android.content.Context
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.BitSet
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** What is stored about a half-finished file download, so it can continue after a pause or a restart. */
object FileResume {

    class State(
        val id: String,
        val url: String,
        val referer: String?,
        val ua: String?,
        val name: String,
        val firstName: String,
        val total: Long,
        val blockSize: Long,
        val done: List<Int>,
        val extra: Map<String, String> = emptyMap()
    ) {
        var updated: Long = System.currentTimeMillis()

        fun doneBytes(): Long {
            var sum = 0L
            for (i in done) {
                val start = i * blockSize
                sum += minOf(blockSize, total - start).coerceAtLeast(0L)
            }
            return sum
        }
    }

    private const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000

    private fun folder(ctx: Context): File = File(ctx.filesDir, "file_resume").also { it.mkdirs() }
    private fun file(ctx: Context, id: String) = File(folder(ctx), "$id.json")

    @Synchronized
    fun save(ctx: Context, s: State) {
        s.updated = System.currentTimeMillis()
        val arr = JSONArray()
        s.done.forEach { arr.put(it) }
        val o = JSONObject()
            .put("id", s.id)
            .put("url", s.url)
            .put("referer", s.referer ?: JSONObject.NULL)
            .put("ua", s.ua ?: JSONObject.NULL)
            .put("name", s.name)
            .put("firstName", s.firstName)
            .put("total", s.total)
            .put("blockSize", s.blockSize)
            .put("done", arr)
            .put("extra", JSONObject(s.extra))
            .put("updated", s.updated)
        val target = file(ctx, s.id)
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeText(o.toString())
        if (!tmp.renameTo(target)) {
            target.delete()
            tmp.renameTo(target)
        }
    }

    @Synchronized
    fun load(ctx: Context, id: String): State? = read(file(ctx, id))

    private fun read(f: File): State? {
        return try {
            if (!f.exists()) return null
            val o = JSONObject(f.readText())
            val arr = o.getJSONArray("done")
            val done = ArrayList<Int>(arr.length())
            for (i in 0 until arr.length()) done.add(arr.getInt(i))
            State(
                id = o.getString("id"),
                url = o.getString("url"),
                referer = if (o.isNull("referer")) null else o.getString("referer"),
                ua = if (o.isNull("ua")) null else o.getString("ua"),
                name = o.getString("name"),
                firstName = o.getString("firstName"),
                total = o.getLong("total"),
                blockSize = o.getLong("blockSize"),
                done = done,
                extra = o.optJSONObject("extra")?.let { e ->
                    val m = HashMap<String, String>()
                    for (k in e.keys()) m[k] = e.optString(k)
                    m
                } ?: emptyMap()
            ).also { it.updated = o.optLong("updated", 0L) }
        } catch (e: Exception) {
            null
        }
    }

    /** Unfinished downloads, newest first. [skip] holds the ids of downloads that are running right now. */
    @Synchronized
    fun list(ctx: Context, skip: Set<String> = emptySet()): List<State> {
        val dir = Downloads.dir(ctx)
        val out = ArrayList<State>()
        val files = folder(ctx).listFiles() ?: return out
        for (f in files) {
            if (!f.name.endsWith(".json")) {
                if (f.name.endsWith(".tmp")) f.delete()
                continue
            }
            if (f.name.removeSuffix(".json") in skip) continue
            val s = read(f)
            val stale = s == null ||
                !File(dir, s.firstName + ".part").exists() ||
                System.currentTimeMillis() - s.updated > MAX_AGE_MS
            if (stale) {
                if (s != null) File(dir, s.firstName + ".part").delete()
                f.delete()
            } else {
                out.add(s!!)
            }
        }
        return out.sortedByDescending { it.updated }
    }

    @Synchronized
    fun delete(ctx: Context, id: String) {
        file(ctx, id).delete()
    }

    @Synchronized
    fun discard(ctx: Context, s: State) {
        File(Downloads.dir(ctx), s.firstName + ".part").delete()
        file(ctx, s.id).delete()
    }
}

/**
 * Downloads a plain file the way download managers like 1DM+ do: the file is cut into blocks and several
 * connections fetch different blocks at the same time, each writing straight into its place in the file.
 * Finished blocks are remembered, so a pause (or a dropped connection) loses at most a few MB.
 * Servers that cannot send parts of a file fall back to one ordinary connection (which cannot be paused).
 */
object FileDownloader {

    private const val CONNECTIONS = 8
    private const val MIN_BLOCK = 1L shl 20
    private const val MAX_BLOCK = 8L shl 20
    private const val SAVE_EVERY_MS = 2000L
    private const val MAX_RETRIES = 5

    private class Probe(val finalUrl: String, val total: Long, val ranged: Boolean)

    /** A new download. */
    fun create(app: Context, url: String, referer: String?, ua: String?, name: String, extra: Map<String, String> = emptyMap()): Job =
        build(app, UUID.randomUUID().toString(), url, referer, ua, name, extra)

    /** A download that was stopped earlier (shown as paused until the person resumes it). */
    fun jobFor(app: Context, s: FileResume.State): Job = build(app, s.id, s.url, s.referer, s.ua, s.name, s.extra)

    private fun build(app: Context, id: String, url: String, referer: String?, ua: String?, name: String, extra: Map<String, String>): Job =
        Job(
            id = id,
            name = name,
            isStream = false,
            runner = { job ->
                try {
                    run(app, job, id, url, referer, ua, name, extra)
                } catch (e: Hls.Paused) {
                    throw e
                } catch (e: Throwable) {
                    if (!job.cancel) job.markFailed(url, referer, ua)
                    throw e
                }
            },
            hasSavedState = { FileResume.load(app, id) != null },
            discard = { FileResume.load(app, id)?.let { FileResume.discard(app, it) } },
            onFailed = { job, msg -> Downloads.reportFailure(app, msg, referer, url, ua, job) }
        )

    // ---------------------------------------------------------------- probing

    private fun probe(url: String, ua: String?, referer: String?, extra: Map<String, String>): Probe {
        try {
            val c = Hls.open(url, ua, referer, "bytes=0-0", extra)
            try {
                val finalUrl = c.url.toString()
                if (c.responseCode == 206) {
                    val total = c.getHeaderField("Content-Range")?.substringAfterLast('/')?.trim()?.toLongOrNull() ?: -1L
                    return Probe(finalUrl, total, total > 0)
                }
                return Probe(finalUrl, c.contentLengthLong, false)
            } finally {
                c.disconnect()
            }
        } catch (e: Hls.HttpException) {
            // Some servers refuse a Range request outright: ask for the plain file instead.
            val c = Hls.open(url, ua, referer, null, extra)
            try {
                return Probe(c.url.toString(), c.contentLengthLong, false)
            } finally {
                c.disconnect()
            }
        }
    }

    // ---------------------------------------------------------------- the download

    private fun run(app: Context, job: Job, id: String, url: String, referer: String?, ua: String?, name: String, extra: Map<String, String>): String {
        val dir = Downloads.dir(app)
        job.phase = "Connecting"
        job.beat()
        val info = probe(url, ua, referer, extra)
        if (job.cancel) throw Hls.Unsupported("Cancelled.", false)
        if (job.pause) throw Hls.Paused()

        val saved = FileResume.load(app, id)
        val usable = saved != null && info.ranged && info.total == saved.total &&
            File(dir, saved.firstName + ".part").let { it.exists() && it.length() == saved.total }
        if (saved != null && !usable) File(dir, saved.firstName + ".part").delete()

        val firstName = if (usable) saved!!.firstName else Hls.freshName(dir, name)
        job.hidden = firstName
        job.sizeBytes = info.total

        if (!info.ranged || info.total <= 0) {
            FileResume.delete(app, id)
            return single(app, job, info, referer, ua, extra, dir, firstName)
        }
        return ranged(app, job, id, url, referer, ua, extra, name, info, if (usable) saved else null, dir, firstName)
    }

    /** One ordinary connection. Used when the server cannot send parts of the file. */
    private fun single(app: Context, job: Job, info: Probe, referer: String?, ua: String?, extra: Map<String, String>, dir: File, firstName: String): String {
        job.canPause = false
        job.connections = 1
        job.phase = "Downloading"
        job.bytes = 0L
        val part = File(dir, "$firstName.part")
        var finished = false
        try {
            val c = Hls.open(info.finalUrl, ua, referer, null, extra)
            try {
                c.inputStream.use { input ->
                    part.outputStream().buffered(128 * 1024).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            if (job.cancel) throw Hls.Unsupported("Cancelled.", false)
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            job.bytes += n
                            job.beat()
                        }
                    }
                }
            } finally {
                c.disconnect()
            }
            finished = true
        } finally {
            if (!finished) part.delete()
        }
        return finish(app, part, File(dir, firstName))
    }

    private fun finish(app: Context, part: File, target: File): String {
        val result = if (part.renameTo(target)) target else part
        return app.getString(R.string.hls_done, result.name)
    }

    private fun ranged(
        app: Context,
        job: Job,
        id: String,
        url: String,
        referer: String?,
        ua: String?,
        extra: Map<String, String>,
        name: String,
        info: Probe,
        saved: FileResume.State?,
        dir: File,
        firstName: String
    ): String {
        val total = info.total
        val blockSize = saved?.blockSize ?: (total / 128).coerceIn(MIN_BLOCK, MAX_BLOCK)
        val blocks = ((total + blockSize - 1) / blockSize).toInt()
        val done = BitSet(blocks)
        saved?.done?.forEach { if (it in 0 until blocks) done.set(it) }
        val partFile = File(dir, "$firstName.part")

        fun doneBytes(): Long {
            var sum = 0L
            var i = done.nextSetBit(0)
            while (i >= 0) {
                sum += minOf(blockSize, total - i * blockSize)
                i = done.nextSetBit(i + 1)
            }
            return sum
        }

        val alreadyDone = synchronized(done) { doneBytes() }
        if (dir.usableSpace < total - alreadyDone + 50L * 1024 * 1024) {
            throw Hls.Unsupported("Not enough free storage on the phone.")
        }

        fun snapshot(): FileResume.State {
            val list = ArrayList<Int>()
            synchronized(done) {
                var i = done.nextSetBit(0)
                while (i >= 0) {
                    list.add(i)
                    i = done.nextSetBit(i + 1)
                }
            }
            return FileResume.State(id, url, referer, ua, name, firstName, total, blockSize, list, extra)
        }

        job.phase = "Downloading"
        job.bytes = alreadyDone
        job.done = synchronized(done) { done.cardinality() }
        job.total = blocks
        job.canPause = true
        FileResume.save(app, snapshot())

        try {
            RandomAccessFile(partFile, "rw").use { raf ->
                if (raf.length() != total) raf.setLength(total)
                val channel = raf.channel
                download(job, channel, info, url, referer, ua, extra, total, blockSize, blocks, done, ::doneBytes) {
                    FileResume.save(app, snapshot())
                }
            }
        } catch (e: Throwable) {
            val hopeless = job.cancel || (e is Hls.Unsupported && !e.canRetryElsewhere)
            if (hopeless) {
                partFile.delete()
                FileResume.delete(app, id)
            }
            throw e
        }
        FileResume.delete(app, id)
        return finish(app, partFile, File(dir, firstName))
    }

    /** Runs the connections until every block is in, or until the download is paused, cancelled or fails. */
    private fun download(
        job: Job,
        channel: FileChannel,
        info: Probe,
        url: String,
        referer: String?,
        ua: String?,
        extra: Map<String, String>,
        total: Long,
        blockSize: Long,
        blocks: Int,
        done: BitSet,
        doneBytes: () -> Long,
        save: () -> Unit
    ) {
        val conns = when {
            total < 2 * MIN_BLOCK -> 1
            blocks < CONNECTIONS -> blocks
            else -> CONNECTIONS
        }
        job.connections = conns

        val stop = AtomicBoolean(false)
        val error = AtomicReference<Throwable?>(null)
        val received = AtomicLong(synchronized(done) { doneBytes() })
        val claimed = synchronized(done) { done.clone() as BitSet }
        val open = ConcurrentHashMap.newKeySet<HttpURLConnection>()
        val target = AtomicReference(info.finalUrl)

        fun nextBlock(): Int = synchronized(claimed) {
            val i = claimed.nextClearBit(0)
            if (i >= blocks) {
                -1
            } else {
                claimed.set(i)
                i
            }
        }

        fun refreshTarget() {
            try {
                target.set(probe(url, ua, referer, extra).finalUrl)
            } catch (e: Exception) {
                // keep the old address
            }
        }

        fun fetchBlock(i: Int) {
            val start = i * blockSize
            val end = minOf(total, start + blockSize) - 1
            var pos = start
            var failures = 0
            val buf = ByteArray(64 * 1024)
            while (pos <= end && !stop.get()) {
                val before = pos
                var c: HttpURLConnection? = null
                try {
                    c = Hls.open(target.get(), ua, referer, "bytes=$pos-$end", extra)
                    open.add(c)
                    if (c.responseCode != 206) throw IOException("The server stopped supporting partial downloads.")
                    c.inputStream.use { input ->
                        while (pos <= end) {
                            if (stop.get()) return
                            val n = input.read(buf, 0, minOf(buf.size.toLong(), end - pos + 1).toInt())
                            if (n < 0) break
                            val bb = ByteBuffer.wrap(buf, 0, n)
                            var p = pos
                            while (bb.hasRemaining()) p += channel.write(bb, p)
                            pos += n
                            received.addAndGet(n.toLong())
                        }
                    }
                    if (pos > before) failures = 0 else failures++
                } catch (e: InterruptedException) {
                    return
                } catch (e: Hls.HttpException) {
                    if (stop.get()) return
                    failures++
                    if ((e.code == 401 || e.code == 403 || e.code == 410) && failures <= 2) {
                        refreshTarget()
                    } else if ((e.code in 400..499 && e.code != 408 && e.code != 429) || failures > MAX_RETRIES) {
                        throw e
                    }
                } catch (e: IOException) {
                    if (stop.get()) return
                    if (pos > before) failures = 1 else failures++
                    if (failures > MAX_RETRIES) throw e
                } finally {
                    if (c != null) {
                        open.remove(c)
                        c.disconnect()
                    }
                }
                if (pos <= end && !stop.get()) {
                    if (failures > MAX_RETRIES) throw IOException("The connection keeps closing early.")
                    try {
                        Thread.sleep(400L * failures.coerceAtLeast(1))
                    } catch (e: InterruptedException) {
                        return
                    }
                }
            }
        }

        val pool = Executors.newFixedThreadPool(conns)
        repeat(conns) {
            pool.execute {
                try {
                    while (!stop.get()) {
                        val i = nextBlock()
                        if (i < 0) break
                        fetchBlock(i)
                        if (stop.get()) break
                        synchronized(done) { done.set(i) }
                    }
                } catch (e: Throwable) {
                    error.compareAndSet(null, e)
                    stop.set(true)
                }
            }
        }
        pool.shutdown()

        var lastSave = SystemClock.elapsedRealtime()
        while (!pool.awaitTermination(250, TimeUnit.MILLISECONDS)) {
            job.bytes = received.get()
            job.done = synchronized(done) { done.cardinality() }
            job.beat()
            if ((job.cancel || job.pause) && !stop.get()) {
                stop.set(true)
                // Close the sockets so connections that are waiting for data stop at once.
                open.forEach { try { it.disconnect() } catch (e: Exception) { } }
            }
            val now = SystemClock.elapsedRealtime()
            if (now - lastSave >= SAVE_EVERY_MS) {
                save()
                lastSave = now
            }
        }

        job.done = synchronized(done) { done.cardinality() }
        val finished = job.done >= blocks
        job.bytes = if (finished) total else synchronized(done) { doneBytes() }
        save()
        if (job.cancel) throw Hls.Unsupported("Cancelled.", false)
        if (job.pause && !finished) throw Hls.Paused()
        error.get()?.let { throw it }
        if (!finished) throw IOException("The download did not finish.")
    }
}
