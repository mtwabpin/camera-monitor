package dev.mtwabpin.cameramonitor.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Snackbar
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.mtwabpin.cameramonitor.R
import dev.mtwabpin.cameramonitor.record.RecordingProblem
import dev.mtwabpin.cameramonitor.record.RecordingState
import dev.mtwabpin.cameramonitor.session.Monitor
import kotlinx.coroutines.delay

private val shade = Color(0x99000000)
private val red = Color(0xFFFF4B3E)

/** What lies over the live picture. A tap on the picture hides and shows it; a running recording stays visible. */
@Composable
fun LiveOverlay(monitor: Monitor, onSettings: () -> Unit) {
    val stats by monitor.picture.stats.collectAsStateWithLifecycle()
    val recording by monitor.recorder.state.collectAsStateWithLifecycle()
    val settings by monitor.settings.settings.collectAsStateWithLifecycle()
    val simulation by monitor.simulation.collectAsStateWithLifecycle()
    var controls by remember { mutableStateOf(true) }
    val now by tick()
    val active = recording as? RecordingState.Recording

    Box(
        Modifier.fillMaxSize()
            .clickable(remember { MutableInteractionSource() }, indication = null) { controls = !controls }
            .safeDrawingPadding().padding(12.dp),
    ) {
        Column(Modifier.align(Alignment.TopStart), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (simulation != null) Label(stringResource(R.string.simulated), Color(0xFFFFD54F))
            if (settings.showNumbers && stats.width > 0) {
                Label(stringResource(R.string.numbers, stats.width, stats.height, stats.picturesPerSecond))
            }
            val silentSeconds = (now - stats.lastArrivalNanos) / 1_000_000_000
            if (stats.lastArrivalNanos == 0L) Label(stringResource(R.string.waiting), Color(0xFFFFD54F))
            else if (silentSeconds >= 2) Label(stringResource(R.string.stale, silentSeconds), Color(0xFFFFD54F))
        }
        if (active != null) {
            val silent = if (active.sound) "" else "  " + stringResource(R.string.recording_silent)
            Label("● " + clock((now - active.startedNanos) / 1_000_000) + silent, red, Modifier.align(Alignment.TopCenter))
        } else if (recording == RecordingState.Saving) {
            Label(stringResource(R.string.saving), modifier = Modifier.align(Alignment.TopCenter))
        }
        if (controls) {
            TextButton(onSettings, Modifier.align(Alignment.TopEnd).clip(CircleShape).background(shade)) {
                Text(stringResource(R.string.settings), color = Color.White)
            }
        }
        if (controls || active != null) {
            val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
            RecordButton(monitor, recording, settings.sound, Modifier.align(if (landscape) Alignment.CenterEnd else Alignment.BottomCenter))
        }
    }
}

@Composable
private fun RecordButton(monitor: Monitor, state: RecordingState, wantsSound: Boolean, modifier: Modifier) {
    val context = LocalContext.current
    val askForMicrophone = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        monitor.startRecording(sound = allowed)
    }
    val active = state is RecordingState.Recording
    val description = stringResource(if (active) R.string.stop else R.string.record)
    Box(
        modifier.size(76.dp).clip(CircleShape).background(shade).border(4.dp, Color.White, CircleShape)
            .clickable(enabled = state != RecordingState.Saving, role = Role.Button) {
                when {
                    active -> monitor.recorder.stop()
                    !wantsSound -> monitor.startRecording(sound = false)
                    context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED ->
                        monitor.startRecording(sound = true)
                    else -> askForMicrophone.launch(Manifest.permission.RECORD_AUDIO)
                }
            }
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        if (active) Box(Modifier.size(28.dp).background(red, RoundedCornerShape(6.dp)))
        else Box(Modifier.size(56.dp).background(red, CircleShape))
    }
}

/** What became of the last recording, for a few seconds; also when the picture is gone. */
@Composable
fun RecordingMessages(monitor: Monitor) {
    val state by monitor.recorder.state.collectAsStateWithLifecycle()
    var shown by remember { mutableStateOf<RecordingState.Idle?>(null) }
    LaunchedEffect(state) {
        val idle = state as? RecordingState.Idle
        shown = idle?.takeIf { it.lastSaved != null || it.problem != null }
        if (shown != null) { delay(6000); shown = null }
    }
    val idle = shown ?: return
    val context = LocalContext.current
    Box(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp), contentAlignment = Alignment.BottomStart) {
        Snackbar(
            Modifier.padding(end = 96.dp),
            action = idle.lastSaved?.let { saved ->
                {
                    TextButton({
                        val view = Intent(Intent.ACTION_VIEW).setDataAndType(saved.uri, "video/mp4")
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        runCatching { context.startActivity(view) }
                    }) { Text(stringResource(R.string.open)) }
                }
            },
        ) {
            Column {
                idle.problem?.let {
                    Text(stringResource(when (it) {
                        RecordingProblem.NO_PICTURE -> R.string.problem_no_picture
                        RecordingProblem.NO_ENCODER -> R.string.problem_no_encoder
                        RecordingProblem.NO_SPACE -> R.string.problem_no_space
                        RecordingProblem.WRITE_FAILED -> R.string.problem_write_failed
                    }))
                }
                idle.lastSaved?.let { Text(stringResource(R.string.saved, clock(it.durationMillis))) }
            }
        }
    }
}

@Composable
private fun Label(text: String, color: Color = Color.White, modifier: Modifier = Modifier) = Text(
    text, modifier.background(shade, RoundedCornerShape(6.dp)).padding(horizontal = 8.dp, vertical = 4.dp),
    color = color, fontSize = 14.sp, fontFamily = FontFamily.Monospace,
)

/** System.nanoTime(), five times a second. */
@Composable
private fun tick() = remember { mutableLongStateOf(System.nanoTime()) }.also { time ->
    LaunchedEffect(Unit) { while (true) { time.longValue = System.nanoTime(); delay(200) } }
}

private fun clock(millis: Long): String {
    val seconds = millis.coerceAtLeast(0) / 1000
    return if (seconds < 3600) "%d:%02d".format(seconds / 60, seconds % 60)
    else "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60)
}
