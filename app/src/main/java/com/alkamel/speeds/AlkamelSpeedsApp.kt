package com.alkamel.speeds

import android.app.Application
import com.alkamel.speeds.data.SpeedPreferencesStore

class AlkamelSpeedsApp : Application() {

    lateinit var preferencesStore: SpeedPreferencesStore
        private set

    override fun onCreate() {
        super.onCreate()
        preferencesStore = SpeedPreferencesStore(applicationContext)
    }
}
