package com.moviehub.app

import android.content.Context
import android.webkit.CookieManager
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Downloads clear, completed HLS playlists only. DRM/encrypted and live streams are not supported. */
object Hls {
    class Unsupported(message: String) : Exception(message)

    fun download(ctx: Context, playlistUrl: String, referer: String?, ua: String?,
                 baseName: String, onProgress: (Int, Int) -> Unit): File {
        var url = playlistUrl
        var text = fetchText(url, ua, referer)
        if (!text.trimStart().startsWith("#EXTM3U")) throw Unsupported("Not a valid HLS playlist")

        if (text.contains("#EXT-X-STREAM-INF")) {
            var bestBandwidth = -1L
            var best: String? = null
            val lines = text.lines()
            for (i in lines.indices) {
                val line = lines[i].trim()
                if (!line.startsWith("#EXT-X-STREAM-INF")) continue
                val bandwidth = Regex("BANDWIDTH=(\\d+)").find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                var j = i + 1
                while (j < lines.size && (lines[j].isBlank() || lines[j].startsWith("#"))) j++
                if (j < lines.size && bandwidth > bestBandwidth) {
                    bestBandwidth = bandwidth
                    best = lines[j].trim()
                }
            }
            url = resolve(url, best ?: throw Unsupported("No video variant found"))
            text = fetchText(url, ua, referer)
        }

        for (line in text.lines()) {
            if (line.startsWith("#EXT-X-KEY") && !line.contains("METHOD=NONE"))
                throw Unsupported("Encrypted streams cannot be downloaded")
            if (line.startsWith("#EXT-X-BYTERANGE"))
                throw Unsupported("This playlist uses an unsupported byte-range format")
        }
        if (!text.contains("#EXT-X-ENDLIST")) throw Unsupported("Live streams cannot be saved")

        val init = Regex("#EXT-X-MAP:[^\\n]*URI=\"([^\"]+)\"").find(text)?.groupValues?.get(1)
        val segments = text.lines().map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .map { resolve(url, it) }
        if (segments.isEmpty()) throw Unsupported("No media segments found")

        val dir = Downloads.dir(ctx)
        val ext = if (init != null) ".mp4" else ".ts"
        val name = Downloads.uniqueName(dir, Downloads.sanitize(baseName).substringBeforeLast('.', baseName) + ext)
        val temp = File(dir, "$name.part")
        try {
            temp.outputStream().buffered().use { out ->
                if (init != null) out.write(fetchBytes(resolve(url, init), ua, referer))
                segments.forEachIndexed { index, segment ->
                    out.write(fetchBytes(segment, ua, referer))
                    onProgress(index + 1, segments.size)
                }
            }
            val result = File(dir, name)
            if (!temp.renameTo(result)) throw IOException("Could not finish saving the file")
            return result
        } catch (e: Exception) {
            temp.delete()
            throw e
        }
    }

    private fun open(address: String, ua: String?, referer: String?): HttpURLConnection {
        var current = address
        repeat(9) { hop ->
            val connection = URL(current).openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 20000
            connection.readTimeout = 30000
            connection.setRequestProperty("User-Agent", ua ?: "Mozilla/5.0")
            connection.setRequestProperty("Accept", "*/*")
            if (!referer.isNullOrBlank()) connection.setRequestProperty("Referer", referer)
            CookieManager.getInstance().getCookie(current)?.let { connection.setRequestProperty("Cookie", it) }
            val code = connection.responseCode
            if (code in 300..399) {
                val location = connection.getHeaderField("Location")
                connection.disconnect()
                if (location.isNullOrBlank() || hop == 8) throw IOException("Too many redirects")
                current = resolve(current, location)
            } else {
                if (code !in 200..299) {
                    connection.disconnect()
                    throw IOException("HTTP $code")
                }
                return connection
            }
        }
        throw IOException("Too many redirects")
    }

    private fun fetchBytes(address: String, ua: String?, referer: String?): ByteArray {
        val connection = open(address, ua, referer)
        return try { connection.inputStream.use { it.readBytes() } } finally { connection.disconnect() }
    }

    private fun fetchText(address: String, ua: String?, referer: String?) =
        String(fetchBytes(address, ua, referer), Charsets.UTF_8)

    private fun resolve(base: String, path: String) = URL(URL(base), path).toString()
}
