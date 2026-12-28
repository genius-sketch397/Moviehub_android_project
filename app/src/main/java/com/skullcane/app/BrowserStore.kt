package com.skullcane.app

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

/** The browser's search engine choice, bookmarks and history, kept on the phone. */
object BrowserStore {
    private const val FILE = "skullcane_browser"
    private const val BOOKMARKS = "bookmarks"
    private const val HISTORY = "history"
    private const val MAX_HISTORY = 300

    class Engine(val name: String, val home: String, val search: String)

    val engines = listOf(
        Engine("Google", "https://www.google.com/", "https://www.google.com/search?q="),
        Engine("Bing", "https://www.bing.com/", "https://www.bing.com/search?q="),
        Engine("DuckDuckGo", "https://duckduckgo.com/", "https://duckduckgo.com/?q="),
        Engine("Yahoo", "https://search.yahoo.com/", "https://search.yahoo.com/search?p="),
        Engine("Brave", "https://search.brave.com/", "https://search.brave.com/search?q="),
        Engine("Startpage", "https://www.startpage.com/", "https://www.startpage.com/sp/search?query=")
    )

    class Page(val title: String, val url: String)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun engineIndex(ctx: Context): Int = prefs(ctx).getInt("engine", 0).coerceIn(0, engines.size - 1)

    fun engine(ctx: Context): Engine = engines[engineIndex(ctx)]

    fun setEngine(ctx: Context, i: Int) {
        prefs(ctx).edit().putInt("engine", i).apply()
    }

    /** Turns what the person typed into an address: a web address as it is, anything else a search. */
    fun addressFor(ctx: Context, typed: String): String {
        val t = typed.trim()
        if (t.startsWith("http://", true) || t.startsWith("https://", true)) return t
        return if (!t.contains(' ') && t.contains('.')) "https://$t" else engine(ctx).search + Uri.encode(t)
    }

    private fun load(ctx: Context, key: String): MutableList<Page> = try {
        val a = JSONArray(prefs(ctx).getString(key, "[]"))
        MutableList(a.length()) { i ->
            val o = a.getJSONObject(i)
            Page(o.optString("title"), o.getString("url"))
        }
    } catch (e: Exception) {
        mutableListOf()
    }

    private fun save(ctx: Context, key: String, pages: List<Page>) {
        val a = JSONArray()
        for (p in pages) a.put(JSONObject().put("title", p.title).put("url", p.url))
        prefs(ctx).edit().putString(key, a.toString()).apply()
    }

    fun bookmarks(ctx: Context): List<Page> = load(ctx, BOOKMARKS)

    fun history(ctx: Context): List<Page> = load(ctx, HISTORY)

    private fun putFirst(ctx: Context, key: String, page: Page, max: Int) {
        val list = load(ctx, key)
        list.removeAll { it.url == page.url }
        list.add(0, page)
        save(ctx, key, list.take(max))
    }

    fun addBookmark(ctx: Context, title: String, url: String) = putFirst(ctx, BOOKMARKS, Page(title, url), 500)

    fun addHistory(ctx: Context, title: String, url: String) = putFirst(ctx, HISTORY, Page(title, url), MAX_HISTORY)

    /** Fills in the page's real title once it has loaded. */
    fun retitle(ctx: Context, url: String, title: String) {
        val list = load(ctx, HISTORY)
        val i = list.indexOfFirst { it.url == url }
        if (i < 0 || title.isBlank()) return
        list[i] = Page(title, url)
        save(ctx, HISTORY, list)
    }

    fun removeBookmark(ctx: Context, url: String) = save(ctx, BOOKMARKS, load(ctx, BOOKMARKS).filter { it.url != url })

    fun removeHistory(ctx: Context, url: String) = save(ctx, HISTORY, load(ctx, HISTORY).filter { it.url != url })

    fun blockedTotal(ctx: Context): Int = prefs(ctx).getInt("blocked", 0)

    fun addBlocked(ctx: Context, n: Int) {
        if (n > 0) prefs(ctx).edit().putInt("blocked", blockedTotal(ctx) + n).apply()
    }

    fun clearHistory(ctx: Context) {
        prefs(ctx).edit().remove(HISTORY).apply()
    }
}
