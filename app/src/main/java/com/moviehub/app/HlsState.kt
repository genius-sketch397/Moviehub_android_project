package com.moviehub.app

/** Shared HLS download status shown in the Downloads screen. */
object HlsState {
    @Volatile var active = false
    @Volatile var name = ""
    @Volatile var phase = ""
    @Volatile var done = 0
    @Volatile var total = 0
    @Volatile var lastBeat = 0L
    @Volatile var lastMessage = ""

    @Synchronized fun begin(value: String) {
        name = value
        phase = "Starting"
        done = 0
        total = 0
        lastMessage = ""
        beat()
        active = true
    }
    fun beat() { lastBeat = System.currentTimeMillis() }
    @Synchronized fun finish(message: String) {
        lastMessage = message
        active = false
        beat()
    }
}
