package com.skullcane.app

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Base64
import android.webkit.MimeTypeMap
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.WebView
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.util.UUID

object Downloads {
    private const val FOLDER = "Skullcane"

    /** Set by the in-app browser while it is on screen, so a failure can offer "open in browser". */
    @Volatile
    var failureListener: ((String, String?, String, String?) -> Unit)? = null

    /** Tells the browser (if it is on screen) that a file download failed, otherwise shows a toast. */
    fun reportFailure(ctx: Context, msg: String, referer: String?, url: String, ua: String?, job: Job? = null) {
        Handler(Looper.getMainLooper()).post {
            val listener = failureListener
            if (listener != null && job?.failedUrl != null) {
                listener(msg, referer, url, ua)
            } else {
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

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

    /** Keeps the original extension when the user typed a new name without one. */
    fun withExtension(name: String, original: String): String {
        val ext = original.substringAfterLast('.', "")
        if (ext.isEmpty() || ext.length > 5) return name
        return if (name.lowercase().endsWith("." + ext.lowercase())) name else "$name.$ext"
    }

    /** Renames a downloaded file. Returns the new file, or null if it failed. */
    fun rename(file: File, newName: String): File? {
        val clean = sanitize(newName)
        val target = File(file.parentFile, withExtension(clean, file.name))
        if (target.name == file.name) return file
        if (target.exists()) return null
        return if (file.renameTo(target)) target else null
    }

    fun mimeOf(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
    }

    fun sanitize(name: String): String {
        val cleaned = name.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().trimStart('.')
        return if (cleaned.isEmpty()) "video.mp4" else cleaned
    }

    /**
     * Adds a normal http/https download to the list. Up to three downloads run at the same time; each file
     * is fetched over several connections at once and can be paused and resumed under Downloads.
     */
    fun enqueue(
        ctx: Context,
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mime: String?,
        referer: String?,
        customName: String? = null,
        extra: Map<String, String> = emptyMap()
    ) {
        try {
            val guessed = sanitize(URLUtil.guessFileName(url, contentDisposition, mime))
            val base = if (customName.isNullOrBlank()) guessed else withExtension(sanitize(customName), guessed)
            val app = ctx.applicationContext
            DownloadCenter.submit(app, FileDownloader.create(app, url, referer, userAgent, base, extra))
        } catch (e: Exception) {
            Toast.makeText(ctx, "Download failed: " + (e.message ?: "unknown error"), Toast.LENGTH_LONG).show()
        }
    }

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

    /** The web Settings sheet tells the app which codec to prefer when a video offers both. */
    @JavascriptInterface
    fun setPreferHevc(on: Boolean) {
        Prefs.setPreferHevc(ctx, on)
    }

    @JavascriptInterface
    fun preferHevc(): Boolean = Prefs.preferHevc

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
