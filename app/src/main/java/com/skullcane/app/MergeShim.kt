package com.skullcane.app

import android.util.Log

/** The labs print their steps to a log screen; in the app they go to Logcat (tag "SkullcaneMerge"). */
object LabLog {
    fun add(msg: String) {
        Log.d("SkullcaneMerge", msg)
    }
}

object Hex {
    fun of(b: ByteArray, n: Int = 32): String {
        val sb = StringBuilder()
        for (i in 0 until minOf(n, b.size)) sb.append(String.format("%02x ", b[i].toInt() and 0xff))
        return sb.toString().trim()
    }
}
