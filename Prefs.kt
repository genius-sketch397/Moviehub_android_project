package com.skullcane.app

import android.content.Context

/** Small settings the downloaders need (set from the Settings sheet). */
object Prefs {
    private const val FILE = "skullcane_prefs"
    private const val HEVC = "prefer_hevc"

    /** When a video offers both H.265 (smaller files) and H.264 (plays everywhere) at the same quality. */
    @Volatile
    var preferHevc: Boolean = true

    /** Stream quality to use without asking: 0 = ask every time, else the highest height allowed. */
    @Volatile
    var quality: Int = 0

    fun setQuality(ctx: Context, height: Int) {
        quality = height
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putInt("quality", height).apply()
    }

    fun init(ctx: Context) {
        quality = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getInt("quality", 0)
        preferHevc = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(HEVC, true)
    }

    fun setPreferHevc(ctx: Context, on: Boolean) {
        preferHevc = on
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(HEVC, on).apply()
    }

    /** 1 for the codec the person prefers, 0 otherwise (used to break ties between equal qualities). */
    fun codecScore(codecs: String?): Int {
        val c = (codecs ?: "").lowercase()
        val hevc = c.contains("hvc1") || c.contains("hev1") || c.contains("dvh")
        val avc = c.contains("avc")
        return if (preferHevc) (if (hevc) 1 else 0) else (if (avc) 1 else 0)
    }
}
