package org.xmsleep.app

import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class SLEEPYAApplication : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        org.xmsleep.app.diary.ListeningDiaryManager.init(this)
        org.xmsleep.app.preferences.PreferencesManager.initialize(this)
        org.xmsleep.app.audio.ImportedAudioManager.initialize(this)
        appScope.launch {
            org.xmsleep.app.gdg.GdgSourceConfig.preload(this@SLEEPYAApplication)
            org.xmsleep.app.gdg.GdgPlayer.preload(this@SLEEPYAApplication)
        }
    }
}
