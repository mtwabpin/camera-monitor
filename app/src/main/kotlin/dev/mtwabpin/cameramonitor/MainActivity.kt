package dev.mtwabpin.cameramonitor

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import dev.mtwabpin.cameramonitor.ui.MonitorScreen

class MainActivity : ComponentActivity() {
    private val app get() = application as CameraMonitorApp

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Color.TRANSPARENT))
        setContent { MonitorScreen(app.monitor, app.log) }
    }

    override fun onStart() {
        super.onStart()
        app.monitor.onVisible()
    }

    /** Android starts the app this way when the camera is plugged in, and then the app may already use it. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        app.monitor.look()
    }

    override fun onStop() {
        super.onStop()
        app.monitor.onHidden()
    }
}
