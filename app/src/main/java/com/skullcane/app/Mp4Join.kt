package com.skullcane.app

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile

/** The files are not laid out the way this joiner understands: the caller falls back to Android's MediaMuxer. */
class JoinUnsupported(message: String) : Exception(message)

/**
 * Joins a DASH video file and a DASH audio file (both "init segment + moof/mdat fragments", as downloaded) into
 * one ordinary mp4 WITHOUT decoding or re-encoding, by copying the sample bytes and writing a new index.
 *
 * Android's MediaMuxer needs about a millisecond per sample (a long video has 100,000 of them, so 90 seconds);
 * copying the bytes takes a second or two.
 *
 * The method was first written and checked in Python against ffmpeg: same packets, same sizes and times,
 * same decoded pictures and sound.
 */
object Mp4Join {

    private const val MOVIE_TS = 1000L

    // ------------------------------------------------------------------ small helpers

    private fun u32(b: ByteArray, o: Int): Long =
        ((b[o].toLong() and 0xFF) shl 24) or ((b[o + 1].toLong() and 0xFF) shl 16) or
            ((b[o + 2].toLong() and 0xFF) shl 8) or (b[o + 3].toLong() and 0xFF)

    private fun s32(b: ByteArray, o: Int): Int = u32(b, o).toInt()

    private fun u64(b: ByteArray, o: Int): Long = (u32(b, o) shl 32) or u32(b, o + 4)

    private fun typeAt(b: ByteArray, o: Int): String = String(b, o, 4, Charsets.ISO_8859_1)

    private fun put32(b: ByteArray, o: Int, v: Long) {
        b[o] = (v shr 24).toByte()
        b[o + 1] = (v shr 16).toByte()
        b[o + 2] = (v shr 8).toByte()
        b[o + 3] = v.toByte()
    }

    private fun put64(b: ByteArray, o: Int, v: Long) {
        put32(b, o, v shr 32)
        put32(b, o + 4, v and 0xFFFFFFFFL)
    }

    private fun ceilDiv(a: Long, b: Long): Long = (a + b - 1) / b

    /** A growing list of ints that does not box each value. */
    private class IntList {
        var a = IntArray(1024)
        var n = 0
        fun add(v: Int) {
            if (n == a.size) a = a.copyOf(n * 2)
            a[n++] = v
        }
        fun get(i: Int): Int = a[i]
    }

    /** Builds big-endian byte sequences. */
    private class Out {
        private val s = ByteArrayOutputStream()
        fun u8(v: Int): Out {
            s.write(v and 0xFF)
            return this
        }
        fun u32(v: Long): Out {
            s.write(((v shr 24) and 0xFF).toInt())
            s.write(((v shr 16) and 0xFF).toInt())
            s.write(((v shr 8) and 0xFF).toInt())
            s.write((v and 0xFF).toInt())
            return this
        }
        fun u32(v: Int): Out = u32(v.toLong() and 0xFFFFFFFFL)
        fun u64(v: Long): Out {
            u32(v shr 32)
            u32(v and 0xFFFFFFFFL)
            return this
        }
        fun bytes(b: ByteArray): Out {
            s.write(b, 0, b.size)
            return this
        }
        fun toByteArray(): ByteArray = s.toByteArray()
    }

    private fun box(type: String, payload: ByteArray): ByteArray =
        Out().u32(8L + payload.size).bytes(type.toByteArray(Charsets.ISO_8859_1)).bytes(payload).toByteArray()

    private class Box(val type: String, val start: Int, val hdr: Int, val size: Int)

    private fun children(b: ByteArray, start: Int, end: Int): List<Box> {
        val out = ArrayList<Box>()
        var o = start
        while (o + 8 <= end) {
            var size = u32(b, o)
            var hdr = 8
            if (size == 1L) {
                size = u64(b, o + 8)
                hdr = 16
            } else if (size == 0L) {
                size = (end - o).toLong()
            }
            if (size < hdr || o + size > end) throw JoinUnsupported("damaged box at $o")
            out.add(Box(typeAt(b, o + 4), o, hdr, size.toInt()))
            o += size.toInt()
        }
        return out
    }

    private fun kids(b: ByteArray, p: Box): List<Box> = children(b, p.start + p.hdr, p.start + p.size)

    private fun find(b: ByteArray, list: List<Box>, type: String): Box? {
        for (x in list) if (x.type == type) return x
        return null
    }

    private fun copyOf(b: ByteArray, x: Box): ByteArray = b.copyOfRange(x.start, x.start + x.size)

    // ------------------------------------------------------------------ what we learn about each input

    private class Run(val offset: Long, val length: Long, val count: Int, val startTicks: Long)

    private class Trk(val file: File) {
        var mvhd = ByteArray(0)
        var mvhdTs = 1000L
        var tkhd = ByteArray(0)
        var trackId = 0L
        var elst: List<LongArray>? = null // each: segment duration, media time (rate is always 1)
        var mdhd = ByteArray(0)
        var ts = 1L
        var hdlr = ByteArray(0)
        var minfOther = ByteArray(0)
        var stsd = ByteArray(0)
        var trexSdi = 1L
        var trexDur = 0L
        var trexSize = 0L
        var trexFlags = 0L
        val dur = IntList()
        val size = IntList()
        val cts = IntList()
        val sync = IntList()
        val runs = ArrayList<Run>()
    }

    /** Reads the header part (ftyp + moov) of a downloaded file and picks its video or sound track. */
    private fun readInit(file: File, handler: String): Trk {
        val f = RandomAccessFile(file, "r")
        try {
            val fsize = f.length()
            var off = 0L
            var moov: ByteArray? = null
            while (off + 8 <= fsize) {
                val h = ByteArray(16)
                f.seek(off)
                f.readFully(h, 0, minOf(16L, fsize - off).toInt())
                var s = u32(h, 0)
                if (s == 1L) s = u64(h, 8) else if (s == 0L) s = fsize - off
                if (s < 8) throw JoinUnsupported("damaged box")
                if (typeAt(h, 4) == "moov") {
                    if (s > 64L * 1024 * 1024) throw JoinUnsupported("moov too large")
                    val m = ByteArray(s.toInt())
                    f.seek(off)
                    f.readFully(m)
                    moov = m
                    break
                }
                off += s
            }
            if (moov == null) throw JoinUnsupported("no moov box in ${file.name}")
            val top = children(moov, 8, moov.size)
            val mvhdBox = find(moov, top, "mvhd") ?: throw JoinUnsupported("no mvhd")
            val t = Trk(file)
            t.mvhd = copyOf(moov, mvhdBox)
            t.mvhdTs = if (t.mvhd[8].toInt() == 0) u32(t.mvhd, 20) else u32(t.mvhd, 28)

            // default values for the fragments, per track
            val trexById = HashMap<Long, LongArray>()
            val mvex = find(moov, top, "mvex")
            if (mvex != null) {
                for (x in kids(moov, mvex)) {
                    if (x.type == "trex") {
                        trexById[u32(moov, x.start + 12)] = longArrayOf(
                            u32(moov, x.start + 16), u32(moov, x.start + 20),
                            u32(moov, x.start + 24), u32(moov, x.start + 28)
                        )
                    }
                }
            }

            var found = false
            for (trak in top) {
                if (trak.type != "trak") continue
                val tk = kids(moov, trak)
                val mdia = find(moov, tk, "mdia") ?: continue
                val md = kids(moov, mdia)
                val hdlr = find(moov, md, "hdlr") ?: continue
                if (typeAt(moov, hdlr.start + 16) != handler) continue

                val tkhdBox = find(moov, tk, "tkhd") ?: throw JoinUnsupported("no tkhd")
                t.tkhd = copyOf(moov, tkhdBox)
                t.trackId = if (t.tkhd[8].toInt() == 0) u32(t.tkhd, 20) else u32(t.tkhd, 28)

                val edts = find(moov, tk, "edts")
                if (edts != null) {
                    val elstBox = find(moov, kids(moov, edts), "elst")
                    if (elstBox != null) {
                        val e = elstBox.start
                        val ver = moov[e + 8].toInt()
                        val n = u32(moov, e + 12).toInt()
                        var p = e + 16
                        val list = ArrayList<LongArray>()
                        for (i in 0 until n) {
                            val sd: Long
                            val mt: Long
                            if (ver == 1) {
                                sd = u64(moov, p)
                                mt = u64(moov, p + 8)
                                p += 16
                            } else {
                                sd = u32(moov, p)
                                mt = s32(moov, p + 4).toLong()
                                p += 8
                            }
                            p += 4 // media rate
                            list.add(longArrayOf(sd, mt))
                        }
                        t.elst = list
                    }
                }

                val mdhdBox = find(moov, md, "mdhd") ?: throw JoinUnsupported("no mdhd")
                t.mdhd = copyOf(moov, mdhdBox)
                t.ts = if (t.mdhd[8].toInt() == 0) u32(t.mdhd, 20) else u32(t.mdhd, 28)
                if (t.ts <= 0) throw JoinUnsupported("bad timescale")
                t.hdlr = copyOf(moov, hdlr)

                val minf = find(moov, md, "minf") ?: throw JoinUnsupported("no minf")
                val other = ByteArrayOutputStream()
                var stbl: Box? = null
                for (x in kids(moov, minf)) {
                    if (x.type == "stbl") stbl = x else other.write(moov, x.start, x.size)
                }
                if (stbl == null) throw JoinUnsupported("no stbl")
                t.minfOther = other.toByteArray()
                val stsd = find(moov, kids(moov, stbl), "stsd") ?: throw JoinUnsupported("no stsd")
                t.stsd = copyOf(moov, stsd)
                found = true
                break
            }
            if (!found) throw JoinUnsupported("no '$handler' track in ${file.name}")
            val tr = trexById[t.trackId]
            if (tr != null) {
                t.trexSdi = tr[0]
                t.trexDur = tr[1]
                t.trexSize = tr[2]
                t.trexFlags = tr[3]
            }
            return t
        } finally {
            f.close()
        }
    }

    /** Reads every moof of the file and notes each sample's size, duration, time offset and key-frame flag. */
    private fun readFragments(t: Trk) {
        val f = RandomAccessFile(t.file, "r")
        try {
            val fsize = f.length()
            var ticks = 0L
            var off = 0L
            while (off + 8 <= fsize) {
                val h = ByteArray(16)
                f.seek(off)
                f.readFully(h, 0, minOf(16L, fsize - off).toInt())
                var s = u32(h, 0)
                if (s == 1L) s = u64(h, 8) else if (s == 0L) s = fsize - off
                if (s < 8) throw JoinUnsupported("damaged box")
                if (typeAt(h, 4) == "moof") {
                    if (s > 16L * 1024 * 1024) throw JoinUnsupported("moof too large")
                    val moof = ByteArray(s.toInt())
                    f.seek(off)
                    f.readFully(moof)
                    for (traf in children(moof, 8, moof.size)) {
                        if (traf.type != "traf") continue
                        val tk = kids(moof, traf)
                        val tfhd = find(moof, tk, "tfhd") ?: continue
                        val fl = u32(moof, tfhd.start + 8) and 0xFFFFFFL
                        if (u32(moof, tfhd.start + 12) != t.trackId) continue
                        var p = tfhd.start + 16
                        var base = off
                        if ((fl and 0x1L) != 0L) {
                            base = u64(moof, p)
                            p += 8
                        }
                        var sdi = t.trexSdi
                        if ((fl and 0x2L) != 0L) {
                            sdi = u32(moof, p)
                            p += 4
                        }
                        var dDur = t.trexDur
                        if ((fl and 0x8L) != 0L) {
                            dDur = u32(moof, p)
                            p += 4
                        }
                        var dSize = t.trexSize
                        if ((fl and 0x10L) != 0L) {
                            dSize = u32(moof, p)
                            p += 4
                        }
                        var dFlags = t.trexFlags
                        if ((fl and 0x20L) != 0L) {
                            dFlags = u32(moof, p)
                            p += 4
                        }
                        if (sdi != 1L) throw JoinUnsupported("sample description $sdi")
                        var cursor = -1L
                        for (trun in tk) {
                            if (trun.type != "trun") continue
                            val q0 = trun.start
                            val tfl = u32(moof, q0 + 8) and 0xFFFFFFL
                            val n = u32(moof, q0 + 12).toInt()
                            var q = q0 + 16
                            val start: Long
                            if ((tfl and 0x1L) != 0L) {
                                start = base + s32(moof, q)
                                q += 4
                            } else {
                                if (cursor < 0) throw JoinUnsupported("trun without data offset")
                                start = cursor
                            }
                            var firstFlags = -1L
                            if ((tfl and 0x4L) != 0L) {
                                firstFlags = u32(moof, q)
                                q += 4
                            }
                            val runTicks = ticks
                            var total = 0L
                            for (i in 0 until n) {
                                var d = dDur
                                var sz = dSize
                                var fg = dFlags
                                var co = 0
                                if ((tfl and 0x100L) != 0L) {
                                    d = u32(moof, q)
                                    q += 4
                                }
                                if ((tfl and 0x200L) != 0L) {
                                    sz = u32(moof, q)
                                    q += 4
                                }
                                if ((tfl and 0x400L) != 0L) {
                                    fg = u32(moof, q)
                                    q += 4
                                } else if (i == 0 && firstFlags >= 0) {
                                    fg = firstFlags
                                }
                                if ((tfl and 0x800L) != 0L) {
                                    co = s32(moof, q)
                                    q += 4
                                }
                                t.dur.add(d.toInt())
                                t.size.add(sz.toInt())
                                t.cts.add(co)
                                t.sync.add(if ((fg and 0x10000L) == 0L) 1 else 0)
                                ticks += d
                                total += sz
                            }
                            if (start < 0 || start + total > fsize) throw JoinUnsupported("sample data outside the file")
                            t.runs.add(Run(start, total, n, runTicks))
                            cursor = start + total
                        }
                    }
                }
                off += s
            }
            if (t.size.n == 0) throw JoinUnsupported("no fragments in ${t.file.name}")
        } finally {
            f.close()
        }
    }

    // ------------------------------------------------------------------ building the new index

    private class Rle(val values: IntList, val counts: IntList)

    private class Item(val time: Double, val ti: Int, val ri: Int)

    private fun rle(l: IntList): Rle {
        val v = IntList()
        val c = IntList()
        for (i in 0 until l.n) {
            val x = l.get(i)
            if (v.n > 0 && v.get(v.n - 1) == x) {
                c.a[c.n - 1] = c.a[c.n - 1] + 1
            } else {
                v.add(x)
                c.add(1)
            }
        }
        return Rle(v, c)
    }

    private fun buildStbl(t: Trk, chunkOffsets: List<Long>, chunkCounts: List<Int>): ByteArray {
        val s = Out().bytes(t.stsd)

        val d = rle(t.dur)
        val stts = Out().u32(0).u32(d.values.n)
        for (i in 0 until d.values.n) stts.u32(d.counts.get(i)).u32(d.values.get(i))
        s.bytes(box("stts", stts.toByteArray()))

        var anyCts = false
        var negCts = false
        for (i in 0 until t.cts.n) {
            if (t.cts.get(i) != 0) anyCts = true
            if (t.cts.get(i) < 0) negCts = true
        }
        if (anyCts) {
            val c = rle(t.cts)
            val ctts = Out().u8(if (negCts) 1 else 0).u8(0).u8(0).u8(0).u32(c.values.n)
            for (i in 0 until c.values.n) ctts.u32(c.counts.get(i)).u32(c.values.get(i))
            s.bytes(box("ctts", ctts.toByteArray()))
        }

        var allSync = true
        var syncCount = 0
        for (i in 0 until t.sync.n) {
            if (t.sync.get(i) == 0) allSync = false else syncCount++
        }
        if (!allSync) {
            val stss = Out().u32(0).u32(syncCount)
            for (i in 0 until t.sync.n) if (t.sync.get(i) != 0) stss.u32(i + 1)
            s.bytes(box("stss", stss.toByteArray()))
        }

        // sample-to-chunk: one entry each time the number of samples per chunk changes
        val firstChunk = IntList()
        val perChunk = IntList()
        var prev = -1
        for (ci in chunkCounts.indices) {
            if (chunkCounts[ci] != prev) {
                firstChunk.add(ci + 1)
                perChunk.add(chunkCounts[ci])
                prev = chunkCounts[ci]
            }
        }
        val stsc = Out().u32(0).u32(firstChunk.n)
        for (i in 0 until firstChunk.n) stsc.u32(firstChunk.get(i)).u32(perChunk.get(i)).u32(1)
        s.bytes(box("stsc", stsc.toByteArray()))

        val stsz = Out().u32(0).u32(0).u32(t.size.n)
        for (i in 0 until t.size.n) stsz.u32(t.size.get(i))
        s.bytes(box("stsz", stsz.toByteArray()))

        var needs64 = false
        for (o in chunkOffsets) if (o > 0xFFFFFFFFL) needs64 = true
        if (needs64) {
            val co = Out().u32(0).u32(chunkOffsets.size)
            for (o in chunkOffsets) co.u64(o)
            s.bytes(box("co64", co.toByteArray()))
        } else {
            val co = Out().u32(0).u32(chunkOffsets.size)
            for (o in chunkOffsets) co.u32(o)
            s.bytes(box("stco", co.toByteArray()))
        }
        return box("stbl", s.toByteArray())
    }

    /** Returns the finished trak box and the track length in movie time (milliseconds). */
    private fun buildTrak(t: Trk, newId: Long, chunkOffsets: List<Long>, chunkCounts: List<Int>): Pair<ByteArray, Long> {
        var mediaDur = 0L
        for (i in 0 until t.dur.n) mediaDur += t.dur.get(i)
        var minCts = Int.MAX_VALUE
        var maxCts = Int.MIN_VALUE
        for (i in 0 until t.cts.n) {
            if (t.cts.get(i) < minCts) minCts = t.cts.get(i)
            if (t.cts.get(i) > maxCts) maxCts = t.cts.get(i)
        }

        val md = t.mdhd.copyOf()
        if (md[8].toInt() == 0) put32(md, 24, mediaDur) else put64(md, 32, mediaDur)

        // Edit list (it carries the start offset of the sound and of reordered video), in movie time.
        val segDur = ArrayList<Long>()
        val mediaTime = ArrayList<Long>()
        val src = t.elst
        if (src != null) {
            for (e in src) {
                val sd = e[0]
                val mt = e[1]
                if (sd == 0L && src.size == 1 && mt >= 0) {
                    // Rounded UP, or the last frame would be cut. With reordered frames (B-frames) the whole media
                    // length is used, because the last shown frames lie beyond media length minus start offset.
                    val span = if (maxCts > 0) mediaDur else maxOf(0L, mediaDur - mt)
                    segDur.add(ceilDiv(span * MOVIE_TS, t.ts))
                } else {
                    segDur.add(sd * MOVIE_TS / t.mvhdTs)
                }
                mediaTime.add(mt)
            }
        } else if (minCts > 0) {
            segDur.add(ceilDiv(mediaDur * MOVIE_TS, t.ts))
            mediaTime.add(minCts.toLong())
        }

        val edts: ByteArray
        var tdur: Long
        if (segDur.isNotEmpty()) {
            val el = Out().u32(0).u32(segDur.size)
            tdur = 0L
            for (i in segDur.indices) {
                el.u32(segDur[i]).u32(mediaTime[i].toInt()).u32(0x00010000)
                if (mediaTime[i] != -1L) tdur += segDur[i]
            }
            edts = box("edts", box("elst", el.toByteArray()))
        } else {
            tdur = mediaDur * MOVIE_TS / t.ts
            edts = ByteArray(0)
        }

        val tk = t.tkhd.copyOf()
        tk[9] = 0
        tk[10] = 0
        tk[11] = 3 // enabled, used in the movie
        if (tk[8].toInt() == 0) {
            put32(tk, 20, newId)
            put32(tk, 28, tdur)
        } else {
            put32(tk, 28, newId)
            put64(tk, 36, tdur)
        }

        val stbl = buildStbl(t, chunkOffsets, chunkCounts)
        val minf = box("minf", Out().bytes(t.minfOther).bytes(stbl).toByteArray())
        val mdia = box("mdia", Out().bytes(md).bytes(t.hdlr).bytes(minf).toByteArray())
        val trak = box("trak", Out().bytes(tk).bytes(edts).bytes(mdia).toByteArray())
        return Pair(trak, tdur)
    }

    // ------------------------------------------------------------------ the join

    /**
     * Writes [out] from [videoFile] and [audioFile]. [onProgress] gets (bytes copied, bytes to copy).
     * Returns a one-line summary. Throws [JoinUnsupported] (or any other exception) when it cannot do the job;
     * the caller then uses the slower MediaMuxer instead.
     */
    fun join(videoFile: File, audioFile: File, out: File, onProgress: ((Long, Long) -> Unit)?): String {
        val v = readInit(videoFile, "vide")
        readFragments(v)
        val a = readInit(audioFile, "soun")
        readFragments(a)
        val tracks = listOf(v, a)

        var total = 0L
        for (t in tracks) for (r in t.runs) total += r.length
        val big = total + 8 > 0xFFFFFFFFL

        // Chunks in time order, so sound and picture that belong together sit close together in the file.
        val order = ArrayList<Item>()
        for (ti in tracks.indices) {
            val t = tracks[ti]
            for (ri in t.runs.indices) order.add(Item(t.runs[ri].startTicks.toDouble() / t.ts, ti, ri))
        }
        order.sortWith(compareBy<Item>({ it.time }, { it.ti }, { it.ri }))

        val ftyp = box("ftyp", Out().bytes("isom".toByteArray()).u32(512).bytes("isom".toByteArray())
            .bytes("iso2".toByteArray()).bytes("mp41".toByteArray()).toByteArray())
        val mdatHdr = if (big) Out().u32(1).bytes("mdat".toByteArray()).u64(total + 16).toByteArray()
        else Out().u32(total + 8).bytes("mdat".toByteArray()).toByteArray()

        var pos = (ftyp.size + mdatHdr.size).toLong()
        val offs = listOf(ArrayList<Long>(), ArrayList<Long>())
        val cnts = listOf(ArrayList<Int>(), ArrayList<Int>())
        for (item in order) {
            val r = tracks[item.ti].runs[item.ri]
            offs[item.ti].add(pos)
            cnts[item.ti].add(r.count)
            pos += r.length
        }

        val srcs = arrayOf(RandomAccessFile(videoFile, "r"), RandomAccessFile(audioFile, "r"))
        try {
            out.delete()
            java.io.FileOutputStream(out).use { os ->
                os.write(ftyp)
                os.write(mdatHdr)
                val buf = ByteArray(1024 * 1024)
                var copied = 0L
                var lastPct = -1
                onProgress?.invoke(0L, total)
                for (item in order) {
                    val r = tracks[item.ti].runs[item.ri]
                    val src = srcs[item.ti]
                    src.seek(r.offset)
                    var left = r.length
                    while (left > 0) {
                        val n = src.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
                        if (n < 0) throw JoinUnsupported("a source file ended early")
                        os.write(buf, 0, n)
                        left -= n
                        copied += n
                    }
                    if (onProgress != null) {
                        val pct = (copied * 100 / maxOf(total, 1L)).toInt()
                        if (pct != lastPct) {
                            lastPct = pct
                            onProgress(copied, total)
                        }
                    }
                }
                val vt = buildTrak(v, 1L, offs[0], cnts[0])
                val at = buildTrak(a, 2L, offs[1], cnts[1])
                val mv = v.mvhd.copyOf()
                val mdur = maxOf(vt.second, at.second)
                if (mv[8].toInt() == 0) {
                    put32(mv, 20, MOVIE_TS)
                    put32(mv, 24, mdur)
                } else {
                    put32(mv, 28, MOVIE_TS)
                    put64(mv, 32, mdur)
                }
                put32(mv, mv.size - 4, 3L) // next free track id
                os.write(box("moov", Out().bytes(mv).bytes(vt.first).bytes(at.first).toByteArray()))
            }
        } finally {
            for (s in srcs) {
                try {
                    s.close()
                } catch (e: Exception) {
                    // nothing more to do
                }
            }
        }
        return "video ${v.size.n} samples, audio ${a.size.n} samples, ${out.length() / 1024} KB"
    }
}
