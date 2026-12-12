package com.moviehub.app

import android.content.Context
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream

/** "example.co.uk" and "m.example.co.uk" both give "example.co.uk". */
fun siteKey(host: String?): String {
    if (host.isNullOrEmpty()) return ""
    val h = host.lowercase().removePrefix("www.")
    if (h.contains(':') || h.all { it.isDigit() || it == '.' }) return h
    val parts = h.split('.')
    if (parts.size <= 2) return h
    val last = parts[parts.size - 1]
    val second = parts[parts.size - 2]
    val secondLevel = setOf("co", "com", "org", "net", "gov", "edu", "ac", "or", "ne")
    return if (last.length == 2 && second in secondLevel) {
        parts.takeLast(3).joinToString(".")
    } else {
        parts.takeLast(2).joinToString(".")
    }
}

object AdBlocker {
    private val hosts = HashSet<String>()

    @Volatile
    private var loaded = false

    @Synchronized
    fun init(context: Context) {
        if (loaded) return
        try {
            context.assets.open("adblock/hosts.txt").bufferedReader().useLines { lines ->
                for (raw in lines) {
                    val line = raw.substringBefore('#').trim()
                    if (line.isEmpty()) continue
                    val parts = line.split(Regex("\\s+"))
                    val domain = (if (parts.size >= 2) parts[1] else parts[0]).lowercase()
                    if (domain.contains('.')) hosts.add(domain)
                }
            }
        } catch (e: Exception) {
            // No list available: blocking simply stays off.
        }
        loaded = true
    }

    fun isBlocked(host: String?): Boolean {
        if (host.isNullOrEmpty()) return false
        val labels = host.lowercase().split('.')
        for (i in 0 until labels.size - 1) {
            if (labels.subList(i, labels.size).joinToString(".") in hosts) return true
        }
        return false
    }

    fun emptyResponse(): WebResourceResponse =
        WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))

    /** Hides leftover empty ad boxes. Only uses selectors that are specific to ad slots. */
    const val COSMETIC_JS = "(function(){try{if(document.getElementById('__mh_shield'))return;" +
        "var s=document.createElement('style');s.id='__mh_shield';" +
        "s.textContent='ins.adsbygoogle,.adsbygoogle,iframe[src*=\"doubleclick.net\"]," +
        "iframe[src*=\"googlesyndication.com\"],iframe[id^=\"google_ads_iframe\"]," +
        "div[id^=\"google_ads_iframe\"],div[id^=\"div-gpt-ad\"],[data-google-query-id]" +
        "{display:none!important}';" +
        "(document.head||document.documentElement).appendChild(s);}catch(e){}})();"
}
