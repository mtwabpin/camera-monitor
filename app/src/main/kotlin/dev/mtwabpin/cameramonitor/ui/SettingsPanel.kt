package dev.mtwabpin.cameramonitor.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.mtwabpin.cameramonitor.R
import dev.mtwabpin.cameramonitor.log.AppLog
import dev.mtwabpin.cameramonitor.session.Monitor
import dev.mtwabpin.cameramonitor.session.SimulatedShot
import dev.mtwabpin.cameramonitor.session.Simulation
import dev.mtwabpin.cameramonitor.simulator.Fault
import dev.mtwabpin.cameramonitor.simulator.SimulatedMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

/** Settings on the right side, so that the picture stays visible next to them. */
@Composable
fun SettingsPanel(monitor: Monitor, log: AppLog, onClose: () -> Unit) {
    val settings by monitor.settings.settings.collectAsStateWithLifecycle()
    val simulation by monitor.simulation.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    BackHandler(onBack = onClose)
    Box(Modifier.fillMaxSize().clickable(remember { MutableInteractionSource() }, indication = null, onClick = onClose)) {
        Surface(
            Modifier.align(Alignment.CenterEnd).fillMaxHeight().widthIn(max = 380.dp)
                .clickable(remember { MutableInteractionSource() }, indication = null) { },
            color = Color(0xF816191D),
            contentColor = Color.White,
        ) {
            Column(
                Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.settings), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    TextButton(onClose) { Text(stringResource(R.string.close)) }
                }
                simulation?.let { SimulationControls(monitor, it); HorizontalDivider() }
                Choice(stringResource(R.string.show_numbers), settings.showNumbers) { on -> monitor.settings.change { it.copy(showNumbers = on) } }
                Choice(stringResource(R.string.record_sound), settings.sound) { on -> monitor.settings.change { it.copy(sound = on) } }
                Choice(stringResource(R.string.save_photos), settings.savePhotos) { on -> monitor.settings.change { it.copy(savePhotos = on) } }
                Help(stringResource(R.string.save_photos_help))
                SoundShift(settings.soundShiftMillis) { shift -> monitor.settings.change { it.copy(soundShiftMillis = shift) } }
                HorizontalDivider()
                OutlinedButton({
                    scope.launch {
                        val intent = withContext(Dispatchers.IO) { log.shareIntent() }
                        context.startActivity(intent)
                    }
                }) { Text(stringResource(R.string.share_log)) }
                Help(stringResource(R.string.share_log_help))
            }
        }
    }
}

@Composable
private fun Choice(text: String, on: Boolean, onChange: (Boolean) -> Unit) = Row(
    Modifier.fillMaxWidth().toggleable(on, role = Role.Switch, onValueChange = onChange),
    verticalAlignment = Alignment.CenterVertically,
) {
    Text(text, Modifier.weight(1f).padding(end = 12.dp))
    Switch(on, onCheckedChange = null)
}

@Composable
private fun SoundShift(millis: Int, onChange: (Int) -> Unit) = Column {
    fun set(value: Int) = onChange(((value / 10f).roundToInt() * 10).coerceIn(-500, 500))
    Text(stringResource(R.string.sound_shift) + ": " + when {
        millis > 0 -> stringResource(R.string.sound_later, millis)
        millis < 0 -> stringResource(R.string.sound_earlier, abs(millis))
        else -> stringResource(R.string.sound_in_place)
    })
    Slider(millis.toFloat(), { set(it.roundToInt()) }, valueRange = -500f..500f)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton({ set(millis - 10) }) { Text(stringResource(R.string.less)) }
        OutlinedButton({ set(millis + 10) }) { Text(stringResource(R.string.more)) }
    }
    Help(stringResource(R.string.sound_shift_help))
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SimulationControls(monitor: Monitor, simulation: Simulation) {
    Text(stringResource(R.string.simulated), style = MaterialTheme.typography.titleMedium)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SimulatedMode.entries.forEach { mode ->
            FilterChip(simulation.mode == mode, { monitor.changeSimulation(mode = mode) }, { Text(stringResource(when (mode) {
                SimulatedMode.MOVIE_30P -> R.string.mode_movie_30p
                SimulatedMode.MOVIE_60P -> R.string.mode_movie_60p
                SimulatedMode.PHOTO -> R.string.mode_photo
            })) })
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Fault.entries.forEach { fault ->
            FilterChip(simulation.fault == fault, { monitor.changeSimulation(fault = fault) }, { Text(stringResource(when (fault) {
                Fault.NONE -> R.string.fault_none
                Fault.UNPLUGGED -> R.string.fault_unplugged
                Fault.SILENT -> R.string.fault_silent
                Fault.HALF_ANSWER -> R.string.fault_half_answer
                Fault.BROKEN_JPEG -> R.string.fault_broken_jpeg
            })) })
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SimulatedShot.entries.forEach { shot ->
            OutlinedButton({ monitor.simulateShot(shot) }) { Text(stringResource(when (shot) {
                SimulatedShot.JPEG -> R.string.shot_jpeg
                SimulatedShot.RAW_AND_JPEG -> R.string.shot_raw_and_jpeg
                SimulatedShot.THREE_JPEGS -> R.string.shot_three
            })) }
        }
    }
    Choice(stringResource(R.string.simulate_only_to_computer), simulation.onlyToComputer, monitor::simulateDestination)
    OutlinedButton(monitor::endSimulation) { Text(stringResource(R.string.end_simulated)) }
}

@Composable
private fun Help(text: String) = Text(text, style = MaterialTheme.typography.bodySmall, color = Color(0xFFAAB0B7))
