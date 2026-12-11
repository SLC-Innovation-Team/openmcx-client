//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.util.Log
import android.view.Surface
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface as MaterialSurface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import java.util.UUID
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.openmcx.client.app.media.AndroidVideo
import org.openmcx.client.app.offnetwork.OffNetworkDatagramChannel
import org.openmcx.client.app.offnetwork.OffNetworkVideoTrial
import org.openmcx.client.app.offnetwork.WifiDirectVideoDirectory
import org.openmcx.client.offnetwork.OffNetworkVideoGroupMode

internal enum class DirectVideoTransport(val label: String, val groupMode: OffNetworkVideoGroupMode? = null) {
    MULTICAST("Multicast", OffNetworkVideoGroupMode.MULTICAST),
    UNICAST("Unicast"),
    MULTI_UNICAST("Multi-unicast relay", OffNetworkVideoGroupMode.RELAY),
    DIRECT_MULTI_UNICAST("Multi-unicast direct", OffNetworkVideoGroupMode.DIRECT),
}

internal typealias OpenOffNetworkVideoChannel =
    suspend CoroutineScope.(DirectVideoTransport, sending: Boolean, WifiDirectVideoDirectory.Route?) -> OffNetworkDatagramChannel

internal enum class VideoRole { WATCH, SEND }
private const val VIDEO_TAG = "mcx.offnetwork.video"

@Composable
internal fun OffNetworkVideoButton(
    mediaLock: Mutex,
    openChannel: OpenOffNetworkVideoChannel,
) {
    var open by remember { mutableStateOf(false) }
    var mode by remember { mutableStateOf(DirectVideoTransport.MULTICAST) }
    OutlinedButton(onClick = { open = true }) { Text("Direct video") }
    if (open) DirectVideoDialog(mode, { mode = it }, openChannel, mediaLock) { open = false }
}

@Composable
internal fun DirectVideoDialog(
    mode: DirectVideoTransport,
    selectMode: (DirectVideoTransport) -> Unit,
    openChannel: OpenOffNetworkVideoChannel,
    mediaLock: Mutex,
    fixedRole: VideoRole? = null,
    title: String = "Direct video",
    sessionDetails: String? = null,
    onMediaReady: () -> Unit = {},
    onMediaFailure: (String) -> Unit = {},
    groupRoute: WifiDirectVideoDirectory.Route? = null,
    canTransmit: () -> Boolean = { true },
    transmitToken: UUID? = null,
    closeLabel: String? = null,
    extraAction: @Composable () -> Unit = {},
    close: () -> Unit,
) {
    val context = LocalContext.current
    val video = remember(context) { AndroidVideo(context.applicationContext) }
    var role by remember(fixedRole) { mutableStateOf(fixedRole) }
    var surface by remember { mutableStateOf<Surface?>(null) }
    var status by remember { mutableStateOf("Choose a role on each phone.") }
    var stats by remember { mutableStateOf(OffNetworkVideoTrial.Stats()) }
    var decoded by remember { mutableStateOf(0) }
    val remoteSize by video.remoteSize.collectAsState()
    val multiUnicast = mode == DirectVideoTransport.MULTI_UNICAST || mode == DirectVideoTransport.DIRECT_MULTI_UNICAST
    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) role = VideoRole.SEND else status = "Camera permission is required to send video."
    }

    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        if (fixedRole == null) role = null else close()
    }

    LaunchedEffect(role, transmitToken) {
        val selected = role ?: return@LaunchedEffect
        val trial = OffNetworkVideoTrial(video) { sending ->
            openChannel(mode, sending, groupRoute).also { onMediaReady() }
        }
        val previousDecoded = video.decoded.get()
        video.lastError = null
        decoded = 0
        stats = trial.stats
        status = when {
            selected == VideoRole.WATCH -> "Waiting for video…"
            mode == DirectVideoTransport.MULTICAST -> "Starting camera…"
            else -> "Waiting for the viewer…"
        }
        try {
            if (selected == VideoRole.WATCH) snapshotFlow { surface }.filterNotNull().first()
            coroutineScope {
                val sampler = launch {
                    val started = System.nanoTime()
                    var previousSample = started
                    var previousBytes = 0L
                    var firstImage = true
                    while (true) {
                        delay(1000)
                        val now = System.nanoTime()
                        stats = trial.stats
                        decoded = video.decoded.get() - previousDecoded
                        val rate = (stats.bytes - previousBytes) * 8_000_000L / (now - previousSample)
                        Log.i(VIDEO_TAG, "$selected mode=${mode.name} ms=${(now - started) / 1_000_000} kbit/s=$rate " +
                            "packets=${stats.packets} bytes=${stats.bytes} maxUdp=${stats.maxDatagram} " +
                            "pictures=${stats.pictures} decoded=$decoded missing=${stats.missing} " +
                            "late=${stats.late} decoderDrops=${stats.decoderDrops}")
                        if (selected == VideoRole.WATCH && decoded > 0 && firstImage) {
                            firstImage = false
                            Log.i(VIDEO_TAG, "First decoded picture within ${(now - started) / 1_000_000} ms of starting the receiver")
                        }
                        previousBytes = stats.bytes
                        previousSample = now
                        status = video.lastError ?: when {
                            selected == VideoRole.SEND && stats.pictures > 0 -> "Sending camera video"
                            selected == VideoRole.WATCH && decoded > 0 && now - stats.lastPacketNanos > 2_000_000_000L -> "Video interrupted"
                            selected == VideoRole.WATCH && decoded > 0 -> "Receiving video"
                            else -> status
                        }
                    }
                }
                try {
                    withContext(Dispatchers.IO) {
                        mediaLock.withLock {
                            if (selected == VideoRole.SEND) trial.send(canTransmit) else trial.receive()
                        }
                    }
                } finally {
                    sampler.cancel()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(VIDEO_TAG, "Direct video failed", error)
            val message = error.message ?: "Direct video failed."
            if (fixedRole == null) {
                status = message
                role = null
            } else {
                onMediaFailure(message)
                close()
            }
        }
    }

    Dialog(onDismissRequest = close) {
        MaterialSurface(shape = MaterialTheme.shapes.large) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(title, style = MaterialTheme.typography.titleLarge)
                sessionDetails?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                if (role == null) {
                    DirectVideoTransport.entries.forEach { option ->
                        FilterChip(
                            selected = option == mode,
                            onClick = { selectMode(option) },
                            label = { Text(option.label) },
                        )
                    }
                    if (multiUnicast) Text("When a client sends, select Watch on the Group Owner.")
                } else {
                    Text("Transport: ${mode.label}", style = MaterialTheme.typography.labelLarge)
                }
                if (role == VideoRole.WATCH) {
                    Box(Modifier.fillMaxWidth().height(220.dp).background(Color.Black), contentAlignment = Alignment.Center) {
                        val aspect = remoteSize?.let { it.width.toFloat() / it.height }
                        VideoSurface(if (aspect == null) Modifier.fillMaxSize()
                            else Modifier.aspectRatio(aspect, matchHeightConstraintsFirst = aspect < 1f)) {
                            video.remoteSurface = it
                            surface = it
                        }
                        if (decoded == 0 || status == "Video interrupted") {
                            Box(Modifier.fillMaxSize().background(Color.Black))
                        }
                    }
                }
                Text(status)
                if (role != null) {
                    Text("UDP: ${stats.packets} packets · max ${stats.maxDatagram} B")
                    if (role == VideoRole.WATCH) Text("Decoded: $decoded · missing: ${stats.missing} · late: ${stats.late}")
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (fixedRole != null) {
                        extraAction()
                        TextButton(onClick = close) {
                            Text(closeLabel ?: if (fixedRole == VideoRole.SEND) "End group video" else "Leave video")
                        }
                    } else if (role == null) {
                        TextButton(onClick = { role = VideoRole.WATCH }) { Text("Watch") }
                        TextButton(onClick = {
                            if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                                role = VideoRole.SEND
                            } else cameraPermission.launch(Manifest.permission.CAMERA)
                        }) { Text("Send") }
                    } else {
                        TextButton(onClick = {
                            role = null
                            status = "Video stopped."
                        }) { Text("Stop") }
                    }
                    if (fixedRole == null) TextButton(onClick = close) { Text("Close") }
                }
            }
        }
    }
}
