package com.skullcane.app

import java.io.File

/**
 * Turns downloaded pieces into one playable mp4, trying the best tool first:
 *  1. Mp4Join: fragmented mp4 video + sound are copied byte for byte and given a new index (seconds, not minutes).
 *  2. The app's own writer for H.264 + AAC (Android's MediaMuxer gave a blue picture on some phones).
 *  3. Android's MediaMuxer with the stream fixes (negative start times, several SPS/PPS, first key frame).
 *  4. The original muxer code in [Hls.mux].
 * Every result is checked (complete enough, sound present when it should be) before it is accepted.
 */
object Merger {

    private fun good(out: File, source: File, needAudio: Boolean): Boolean =
        out.exists() && Hls.looksComplete(out, source) && (!needAudio || Hls.hasAudio(out))

    /** Video file + separate sound file -> one mp4. [fragmented] is true for fragmented mp4 input (DASH, CMAF). */
    fun mergeAv(video: File, audio: File, out: File, expectedSec: Double, fragmented: Boolean, job: Job): Boolean {
        if (fragmented) {
            try {
                var lastPct = -1
                val note = Mp4Join.join(video, audio, out) { done, total ->
                    val pct = if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else 0
                    if (pct != lastPct) {
                        lastPct = pct
                        job.phase = "Merging $pct%"
                        job.beat()
                    }
                }
                val problem = MediaTools.checkPlayable(out)
                if (problem == null && good(out, video, true)) {
                    LabLog.add("Merge: fast join ($note)")
                    return true
                }
                LabLog.add("Merge: the fast join did not pass the playback check ($problem); using the muxer.")
            } catch (e: Throwable) {
                LabLog.add("Merge: fast join not possible (${e.javaClass.simpleName}: ${e.message}); using the muxer.")
            }
            out.delete()
        }
        job.phase = "Merging"
        job.beat()
        val r = MediaTools.mergeBest(video, audio, out)
        if (r.ok && r.audioIncluded && good(out, video, true)) return true
        LabLog.add("Merge: the merge tools did not keep the sound (${r.reason}); trying the original muxer.")
        out.delete()
        return Hls.mux(listOf(video, audio), out, requireAudioFromLast = true, expectedSec = expectedSec) &&
            good(out, video, true)
    }

    /** One file (an MPEG-TS or fragmented mp4 with its own sound) -> normal mp4. [srcAudio] says whether the .ts really has sound. */
    fun convertOne(ts: File, out: File, expectedSec: Double, srcAudio: Boolean, job: Job): Boolean {
        job.phase = "Converting to mp4"
        job.beat()
        val r = MediaTools.mergeBest(ts, null, out)
        if (r.ok && good(out, ts, srcAudio)) return true
        LabLog.add("Convert: the merge tools did not finish correctly (${r.reason}); trying the original muxer.")
        out.delete()
        return Hls.mux(listOf(ts), out, expectedSec = expectedSec) && good(out, ts, srcAudio)
    }
}
