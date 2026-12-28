package dev.mtwabpin.cameramonitor.ui

import android.app.Activity
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.mtwabpin.cameramonitor.log.AppLog
import dev.mtwabpin.cameramonitor.picture.LivePicture
import dev.mtwabpin.cameramonitor.session.Connection
import dev.mtwabpin.cameramonitor.session.Monitor

private val colours = darkColorScheme(
    primary = Color(0xFFFFB59D), onPrimary = Color(0xFF5B1A05),
    secondaryContainer = Color(0xFF5D4037), onSecondaryContainer = Color(0xFFFFDBCF),
    surface = Color(0xFF16191D), background = Color.Black,
)

@Composable
fun MonitorScreen(monitor: Monitor, log: AppLog) {
    MaterialTheme(colours) {
        val connection by monitor.connection.collectAsStateWithLifecycle()
        val live = connection == Connection.Live
        var settingsOpen by rememberSaveable { mutableStateOf(false) }

        KeepScreen(on = live)
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            if (live) {
                PictureSurface(monitor.picture, Modifier.fillMaxSize())
                LiveOverlay(monitor, onSettings = { settingsOpen = true })
            } else {
                StatusScreen(monitor, connection, onSettings = { settingsOpen = true })
            }
            Messages(monitor, showPhotos = !settingsOpen)
            if (settingsOpen) SettingsPanel(monitor, log, onClose = { settingsOpen = false })
        }
    }
}

/** A SurfaceView, because it has the shortest way to the display. [LivePicture] keeps the proportions. */
@Composable
private fun PictureSurface(picture: LivePicture, modifier: Modifier) = AndroidView(
    factory = { context ->
        SurfaceView(context).apply {
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) = Unit
                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) =
                    picture.setScreen(holder.surface, width, height)
                override fun surfaceDestroyed(holder: SurfaceHolder) = picture.setScreen(null)
            })
        }
    },
    modifier = modifier,
)

/** While the picture is live: the display stays on and the system bars are away; a swipe from the edge brings them back. */
@Composable
private fun KeepScreen(on: Boolean) {
    val view = LocalView.current
    DisposableEffect(on) {
        val window = (view.context as Activity).window
        val bars = WindowCompat.getInsetsController(window, view)
        view.keepScreenOn = on
        if (on) {
            bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            bars.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            bars.show(WindowInsetsCompat.Type.systemBars())
        }
        onDispose { view.keepScreenOn = false }
    }
}
