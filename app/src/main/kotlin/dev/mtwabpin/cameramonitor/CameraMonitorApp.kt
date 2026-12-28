package dev.mtwabpin.cameramonitor

import android.app.Application
import dev.mtwabpin.cameramonitor.log.AppLog
import dev.mtwabpin.cameramonitor.session.Monitor
import dev.mtwabpin.cameramonitor.session.SettingsStore

class CameraMonitorApp : Application() {
    lateinit var log: AppLog
        private set
    lateinit var monitor: Monitor
        private set

    override fun onCreate() {
        super.onCreate()
        log = AppLog(this)
        log.catchCrashes()
        log.line("start: ${log.describeApp()}")
        monitor = Monitor(this, log, SettingsStore(this))
    }
}
