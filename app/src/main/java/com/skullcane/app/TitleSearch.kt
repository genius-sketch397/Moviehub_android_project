package com.skullcane.app

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Looks up movie and series titles using TMDB or IMDb's public suggestion endpoint. */
object TitleSearch {
    fun search(query: String, tmdbKey: String): String {
        val q = query.trim().take(100)
        if (q.isEmpty()) throw IOException("Type a title first")
        val out = JSONArray()
        if (tmdbKey.isNotBlank()) tmdb(q, tmdbKey.trim(), out) else imdb(q, out)
        return JSONObject().put("results", out).toString()
    }

    private fun get(url: String, bearer: String? = null): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 20000
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/124.0 Mobile Safari/537.36")
        c.setRequestProperty("Accept", "application/json")
        if (bearer != null) c.setRequestProperty("Authorization", "Bearer $bearer")
        try {
            val code = c.responseCode
            if (code == 401) throw IOException("The TMDB key was refused. Check it in Settings.")
            if (code !in 200..299) throw IOException("Title lookup failed (HTTP $code)")
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally { c.disconnect() }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    private fun tmdb(q: String, key: String, out: JSONArray) {
        val bearer = if (key.startsWith("eyJ")) key else null
        val keyPart = if (bearer == null) "&api_key=${enc(key)}" else ""
        val body = get("https://api.themoviedb.org/3/search/multi?include_adult=false&query=${enc(q)}$keyPart", bearer)
        val arr = JSONObject(body).optJSONArray("results") ?: return
        for (i in 0 until arr.length()) {
            val r = arr.optJSONObject(i) ?: continue
            val kind = r.optString("media_type")
            if (kind != "movie" && kind != "tv") continue
            val title = r.optString("title").ifBlank { r.optString("name") }
            if (title.isBlank()) continue
            val date = r.optString("release_date").ifBlank { r.optString("first_air_date") }
            val poster = r.optString("poster_path")
            out.put(JSONObject().put("title", title).put("year", date.take(4))
                .put("type", if (kind == "tv") "Series" else "Movie")
                .put("poster", if (poster.isNotBlank() && poster != "null") "https://image.tmdb.org/t/p/w154$poster" else ""))
            if (out.length() >= 20) break
        }
    }

    private fun imdb(q: String, out: JSONArray) {
        val first = q.lowercase().firstOrNull { it in 'a'..'z' || it in '0'..'9' } ?: 'x'
        val body = get("https://v2.sg.media-imdb.com/suggestion/$first/${enc(q.lowercase())}.json")
        val arr = JSONObject(body).optJSONArray("d") ?: return
        val wanted = setOf("movie", "tvSeries", "tvMovie", "tvMiniSeries", "tvSpecial", "video", "short")
        for (i in 0 until arr.length()) {
            val r = arr.optJSONObject(i) ?: continue
            val qid = r.optString("qid")
            if (qid !in wanted) continue
            val title = r.optString("l")
            if (title.isBlank()) continue
            val year = if (r.has("y")) r.optInt("y").toString() else ""
            out.put(JSONObject().put("title", title).put("year", year)
                .put("type", if (qid == "tvSeries" || qid == "tvMiniSeries") "Series" else "Movie")
                .put("poster", r.optJSONObject("i")?.optString("imageUrl").orEmpty()))
            if (out.length() >= 20) break
        }
    }
}
