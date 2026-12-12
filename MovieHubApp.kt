package com.moviehub.app

import android.app.Application

class MovieHubApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AdBlocker.init(this)
    }
}
