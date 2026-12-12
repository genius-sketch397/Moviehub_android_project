package com.moviehub.app

import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Base64
import android.webkit.MimeTypeMap
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.WebView
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.util.UUID

object Downloads {
    private const val FOLDER = "Movie Hub"

    /** Downloads live inside the app's own storage (no permission needed). */
    fun dir(ctx: Context): File {
        val d = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: File(ctx.filesDir, "downloads")
        d.mkdirs()
        return d
    }

    fun uniqueName(dir: File, name: String): String {
        if (!File(dir, name).exists()) return name
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        while (File(dir, base + " (" + i + ")" + ext).exists()) i++
        return base + " (" + i + ")" + ext
    }

    fun mimeOf(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
    }

    fun sanitize(name: String): String {
        val cleaned = name.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().trimStart('.')
        return if (cleaned.isEmpty()) "video.mp4" else cleaned
    }

    /** Normal http/https download handled by Android's DownloadManager (shows a notification). */
    fun enqueue(
        ctx: Context,
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mime: String?,
        referer: String?
    ) {
        try {
            val name = uniqueName(dir(ctx), sanitize(URLUtil.guessFileName(url, contentDisposition, mime)))
            val req = DownloadManager.Request(Uri.parse(url))
            if (!mime.isNullOrBlank()) req.setMimeType(mime)
            CookieManager.getInstance().getCookie(url)?.let { req.addRequestHeader("Cookie", it) }
            if (!userAgent.isNullOrBlank()) req.addRequestHeader("User-Agent", userAgent)
            if (!referer.isNullOrBlank()) req.addRequestHeader("Referer", referer)
            req.setTitle(name)
            req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            req.setDestinationInExternalFilesDir(ctx, Environment.DIRECTORY_DOWNLOADS, name)
            val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            dm.enqueue(req)
            Toast.makeText(ctx, "Downloading $name (see Downloads in the menu)", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(ctx, "Download failed: " + (e.message ?: "unknown error"), Toast.LENGTH_LONG).show()
        }
    }

    /** blob: links cannot be fetched by DownloadManager, so the page reads the blob and hands it over. */
    fun fetchBlob(web: WebView, bridge: DownloadBridge, blobUrl: String, mime: String?, name: String) {
        val token = bridge.newToken()
        val js = "(function(){var x=new XMLHttpRequest();x.open('GET'," + JSONObject.quote(blobUrl) +
            ",true);x.responseType='blob';x.onload=function(){var r=new FileReader();" +
            "r.onloadend=function(){MhBridge.saveBase64(" + JSONObject.quote(token) + "," +
            JSONObject.quote(name) + "," + JSONObject.quote(mime ?: "application/octet-stream") +
            ",String(r.result).split(',')[1]);};r.readAsDataURL(x.response);};x.send();})();"
        web.evaluateJavascript(js, null)
        Toast.makeText(web.context, "Preparing download...", Toast.LENGTH_SHORT).show()
    }

    fun saveBytes(ctx: Context, name: String, mime: String, bytes: ByteArray): Boolean {
        return try {
            val d = dir(ctx)
            File(d, uniqueName(d, sanitize(name))).writeBytes(bytes)
            true
        } catch (e: Exception) {
            false
        }
    }

    /** Copies a file into the phone's public Downloads folder (Android 10 and newer). */
    fun exportCopy(ctx: Context, file: File): Boolean {
        if (Build.VERSION.SDK_INT < 29) return false
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, file.name)
                put(MediaStore.Downloads.MIME_TYPE, mimeOf(file.name))
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER)
            }
            val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            if (uri == null) {
                false
            } else {
                ctx.contentResolver.openOutputStream(uri)?.use { out ->
                    file.inputStream().use { it.copyTo(out) }
                }
                true
            }
        } catch (e: Exception) {
            false
        }
    }
}

/**
 * Exposed to web pages as "MhBridge". Every call must carry a one-time token created
 * by the app, so a random website cannot use it to write files.
 */
class DownloadBridge(private val ctx: Context) {
    @Volatile
    private var token: String? = null

    fun newToken(): String {
        val t = UUID.randomUUID().toString()
        token = t
        return t
    }

    @JavascriptInterface
    fun saveBase64(t: String, name: String, mime: String, data: String) {
        if (t != token) return
        token = null
        val bytes = try {
            Base64.decode(data, Base64.DEFAULT)
        } catch (e: Exception) {
            null
        }
        val ok = bytes != null && Downloads.saveBytes(ctx, name, mime, bytes)
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(
                ctx,
                if (ok) "Saved. Open Downloads in the menu." else "Could not save the file",
                Toast.LENGTH_LONG
            ).show()
        }
    }
}
