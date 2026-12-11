//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.app.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.openmcx.client.app.offnetwork.OffNetworkPcapng
import org.openmcx.client.app.offnetwork.OffNetworkSignallingCapture

@Composable
internal fun OffNetworkCapturePanel(capture: OffNetworkSignallingCapture, canStart: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var recording by remember(capture) { mutableStateOf(capture.recording) }
    var snapshot by remember(capture) { mutableStateOf<OffNetworkSignallingCapture.Snapshot?>(null) }
    var exporting by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val saved = snapshot
        if (uri != null && saved != null) {
            exporting = true
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        val output = context.contentResolver.openOutputStream(uri)
                            ?: throw IOException("Could not open the selected file")
                        output.buffered().use { OffNetworkPcapng.write(saved, it) }
                    }
                    status = "Capture exported"
                } catch (error: IOException) {
                    status = error.message ?: "Could not export capture"
                } catch (error: SecurityException) {
                    status = error.message ?: "Could not access the selected file"
                } finally {
                    exporting = false
                }
            }
        }
    }

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(enabled = !exporting && (recording || canStart), onClick = {
            status = null
            if (recording) {
                snapshot = capture.stop()
                recording = false
            } else {
                snapshot = null
                capture.start()
                recording = true
            }
        }) {
            Text(if (recording) "Stop capture" else "Capture signalling")
        }
        OutlinedButton(
            enabled = !recording && !exporting && snapshot?.packets?.isNotEmpty() == true,
            onClick = { export.launch("openmcx-signalling-${System.currentTimeMillis()}.pcapng") },
        ) { Text("Export .pcapng") }
    }
    snapshot?.let {
        val dropped = if (it.dropped == 0) "" else " · ${it.dropped} dropped (capture limit)"
        Text("${it.packets.size} captured datagrams$dropped", style = MaterialTheme.typography.bodySmall)
    }
    status?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
}
