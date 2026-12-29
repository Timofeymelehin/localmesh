package com.localmesh.messenger

import android.app.Application
import com.localmesh.messenger.ui.AppContainer

class LocalMeshApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }
}
