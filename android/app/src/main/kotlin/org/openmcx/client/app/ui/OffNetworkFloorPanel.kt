//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.app.ui

import android.net.InetAddresses
import android.os.SystemClock
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import org.openmcx.client.app.offnetwork.OffNetworkMulticastSocket
import org.openmcx.client.mcptt.FloorCodecError
import org.openmcx.client.mcptt.FloorMessage
import org.openmcx.client.mcptt.McpttSdp
import org.openmcx.client.offnetwork.MonpGroupCallAnnouncement
import org.openmcx.client.offnetwork.OffNetworkFloor
import org.openmcx.client.offnetwork.OffNetworkFloor.State
import org.openmcx.client.sdp.SessionDescription

@Composable
internal fun OffNetworkFloorPanel(interfaceName: String, localUserId: String, call: MonpGroupCallAnnouncement) {
    val events = remember(interfaceName, call, localUserId) { Channel<FloorEvent>(Channel.BUFFERED) }
    var ready by remember(events) { mutableStateOf(false) }
    var state by remember(events) { mutableStateOf<State>(State.Free) }
    var error by remember(events) { mutableStateOf<String?>(null) }

    LaunchedEffect(events) {
        try {
            withContext(Dispatchers.IO) {
                val network = NetworkInterface.getByName(interfaceName)
                    ?: throw IOException("Wi-Fi Direct interface $interfaceName unavailable")
                val ownAddresses = network.inetAddresses.toList()
                val sdp = SessionDescription.parse(call.sdp)
                val media = sdp.media.firstOrNull { it.media == "application" && it.proto == "udp" && "MCPTT" in it.formats }
                    ?: throw IOException("No MCPTT floor stream in the SDP")
                val multicast = sdp.address(media)?.substringBefore('/')?.let(InetAddresses::parseNumericAddress)
                    ?: throw IOException("No floor multicast address in the SDP")
                require(multicast is Inet4Address && multicast.isMulticastAddress && media.port in 1..65535) {
                    "Invalid IPv4 floor multicast endpoint"
                }
                val advertisedSsrc = media.fmtp("MCPTT")?.split(';')?.firstNotNullOfOrNull { parameter ->
                    parameter.trim().takeIf { it.startsWith("mc_floor_ssrc=") }?.substringAfter('=')?.toLongOrNull()
                }?.takeIf { it in 1..0xffffffffL }
                val ssrc = if (localUserId == call.originatingUserId) advertisedSsrc else null
                val floor = OffNetworkFloor(ssrc ?: McpttSdp.newFloorSsrc(), localUserId)

                OffNetworkMulticastSocket(network, multicast, media.port).use { socket ->
                    try {
                        coroutineScope {
                            launch {
                                socket.receive { source, packet ->
                                    if (source in ownAddresses) return@receive
                                    val message = try {
                                        FloorMessage.decode(packet)
                                    } catch (_: FloorCodecError) {
                                        return@receive
                                    }
                                    events.send(FloorEvent.Packet(message))
                                }
                            }
                            withContext(Dispatchers.Main) { ready = true }
                            runFloor(socket, floor, events) { next -> withContext(Dispatchers.Main) { state = next } }
                        }
                    } finally {
                        // Best effort on call end or when the Wi-Fi Direct link is removed.
                        floor.release(SystemClock.elapsedRealtime())?.let { runCatching { socket.send(it.encode()) } }
                    }
                }
            }
        } catch (failure: IOException) {
            error = "Floor control failed: ${failure.message ?: "I/O error"}"
        } catch (failure: IllegalArgumentException) {
            error = "Invalid floor configuration: ${failure.message ?: "invalid field"}"
        } finally {
            ready = false
            state = State.Free
        }
    }

    val current = state
    val colors = MaterialTheme.colorScheme
    val held = current is State.Held
    val floorStatus = error ?: if (!ready) "Opening floor control…" else when (current) {
        State.Free -> "Floor free"
        is State.Requesting -> "Floor request in progress"
        is State.Held -> "Floor granted"
        is State.Busy -> {
            val holder = current.holder.userId ?: "SSRC ${current.holder.ssrc}"
            if (current.denied) "Floor denied · held by $holder" else "Floor held by $holder"
        }
    }
    Text(floorStatus, style = MaterialTheme.typography.bodySmall)
    Surface(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(Tags.PTT)
            .semantics {
                role = Role.Button
                contentDescription = "Push to talk: press and hold"
                if (!ready) disabled()
            }
            .pointerInput(events, ready) {
                if (ready) detectTapGestures(onPress = {
                    if (events.trySend(FloorEvent.Press).isSuccess) {
                        try {
                            tryAwaitRelease()
                        } finally {
                            events.trySend(FloorEvent.Release)
                        }
                    }
                })
            },
        shape = MaterialTheme.shapes.medium,
        color = if (held) colors.primary else colors.surfaceVariant,
        contentColor = if (held) colors.onPrimary else colors.onSurfaceVariant,
    ) {
        Box(contentAlignment = Alignment.Center) { Text("Hold to talk") }
    }
}

private sealed interface FloorEvent {
    data object Press : FloorEvent
    data object Release : FloorEvent
    data object Timer : FloorEvent
    data class Packet(val message: FloorMessage) : FloorEvent
}

@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun runFloor(
    socket: OffNetworkMulticastSocket,
    floor: OffNetworkFloor,
    events: Channel<FloorEvent>,
    onState: suspend (State) -> Unit,
) {
    while (true) {
        val event = select<FloorEvent> {
            events.onReceive { it }
            floor.nextTimerAtMs?.let { deadline ->
                onTimeout((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0)) { FloorEvent.Timer }
            }
        }
        val nowMs = SystemClock.elapsedRealtime()
        val previous = floor.state
        val outgoing = when (event) {
            FloorEvent.Press -> floor.press(nowMs)
            FloorEvent.Release -> floor.release(nowMs)
            FloorEvent.Timer -> floor.onTimer(nowMs)
            is FloorEvent.Packet -> floor.receive(event.message, nowMs)
        }
        outgoing?.let { socket.send(it.encode()) }
        if (floor.state !== previous) onState(floor.state)
    }
}
