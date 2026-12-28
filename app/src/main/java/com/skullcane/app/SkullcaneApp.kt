package com.skullcane.app

import android.app.Application

class SkullcaneApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AdBlocker.init(this)
        Prefs.init(this)
    }
}
