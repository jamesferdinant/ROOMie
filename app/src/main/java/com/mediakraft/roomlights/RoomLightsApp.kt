package com.mediakraft.roomlights

import android.app.Application
import com.mediakraft.roomlights.data.AppContainer

class RoomLightsApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppContainer.init(this)
    }
}
