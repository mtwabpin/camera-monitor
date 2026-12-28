package dev.mtwabpin.cameramonitor.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.mtwabpin.cameramonitor.R
import dev.mtwabpin.cameramonitor.session.Connection
import dev.mtwabpin.cameramonitor.session.Monitor
import dev.mtwabpin.cameramonitor.simulator.Fault

/** Everything but the live picture: what is wrong and what to do about it. */
@Composable
fun StatusScreen(monitor: Monitor, connection: Connection, onSettings: () -> Unit) {
    val simulation by monitor.simulation.collectAsStateWithLifecycle()
    val unpluggedSimulation = simulation?.fault == Fault.UNPLUGGED
    val (title, steps) = message(connection, unpluggedSimulation)
    Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = 520.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(title, style = MaterialTheme.typography.headlineSmall, color = Color.White)
            steps.forEach { Text(it, style = MaterialTheme.typography.bodyLarge, color = Color(0xFFC9CDD2)) }
            when {
                unpluggedSimulation -> Button({ monitor.changeSimulation(fault = Fault.NONE) }) { Text(stringResource(R.string.simulated_plug_in)) }
                connection == Connection.AccessRefused -> Button(monitor::look) { Text(stringResource(R.string.ask_again)) }
            }
            if (simulation == null) {
                OutlinedButton({ monitor.simulate() }) { Text(stringResource(R.string.try_simulated)) }
            } else {
                OutlinedButton(monitor::endSimulation) { Text(stringResource(R.string.end_simulated)) }
            }
            TextButton(onSettings) { Text(stringResource(R.string.settings)) }
        }
    }
}

@Composable
private fun message(connection: Connection, unpluggedSimulation: Boolean): Pair<String, List<String>> {
    if (unpluggedSimulation) return stringResource(R.string.simulated_unplugged_title) to emptyList()
    val (title, steps) = when (connection) {
        Connection.NoCamera, Connection.Live -> R.string.no_camera_title to
            listOf(R.string.no_camera_1, R.string.no_camera_2, R.string.no_camera_photos, R.string.no_camera_3, R.string.no_camera_4)
        Connection.Charging -> R.string.charging_title to listOf(R.string.charging_1, R.string.charging_2)
        Connection.FilesMode -> R.string.files_title to listOf(R.string.files_1, R.string.files_2, R.string.files_3)
        Connection.AskingAccess -> R.string.access_title to listOf(R.string.access_1)
        Connection.AccessRefused -> R.string.refused_access_title to listOf(R.string.refused_access_1)
        Connection.Connecting -> R.string.connecting_title to emptyList()
        Connection.NoAnswer -> R.string.no_answer_title to listOf(R.string.no_answer_1)
        Connection.InUse -> R.string.in_use_title to listOf(R.string.in_use_1)
        Connection.NoUsbHost -> R.string.no_host_title to listOf(R.string.no_host_1)
        is Connection.Refused -> return stringResource(R.string.refused_title) to
            listOf(stringResource(R.string.refused_1), stringResource(R.string.refused_2, "%04x".format(connection.response)))
    }
    return stringResource(title) to steps.map { stringResource(it) }
}
