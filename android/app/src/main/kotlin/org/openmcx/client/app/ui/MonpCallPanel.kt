//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.app.ui

import android.net.InetAddresses
import android.net.wifi.WifiManager
import android.os.SystemClock
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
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
import org.openmcx.client.mcptt.LocalMedia
import org.openmcx.client.mcptt.McpttSdp
import org.openmcx.client.offnetwork.MonpBasicGroupCall
import org.openmcx.client.offnetwork.MonpBasicGroupCall.State
import org.openmcx.client.offnetwork.OffNetworkProfile

private const val DEMO_GROUP_ADDRESS = "239.255.24.37"
private const val MONP_PORT = 8809
private const val DEMO_AUDIO_PORT = 49_000
private const val DEMO_FLOOR_PORT = 49_002
private const val DEMO_MAX_DURATION_SECONDS = 120L

@Composable
internal fun MonpCallPanel(interfaceName: String, profile: OffNetworkProfile) {
    val groupId = profile.group.id
    val userId = profile.identity.id
    val context = LocalContext.current.applicationContext
    val events = remember(interfaceName, groupId, userId) { Channel<CallEvent>(Channel.BUFFERED) }
    var ready by remember(events) { mutableStateOf(false) }
    var state by remember(events) { mutableStateOf<State>(State.Idle) }
    var status by remember(events) { mutableStateOf("Opening MONP multicast…") }

    LaunchedEffect(events) {
        try {
            val wifiManager = context.getSystemService(WifiManager::class.java)
                ?: throw IOException("Wi-Fi service unavailable")
            val multicastLock = wifiManager.createMulticastLock("OpenMCX-MONP")
            multicastLock.acquire()
            try {
                withContext(Dispatchers.IO) {
                    val network = NetworkInterface.getByName(interfaceName)
                        ?: throw IOException("Wi-Fi Direct interface $interfaceName unavailable")
                    val ownAddresses = network.inetAddresses.toList()
                    val localAddress = ownAddresses.filterIsInstance<Inet4Address>().firstOrNull()?.hostAddress
                        ?: throw IOException("No IPv4 address on $interfaceName")
                    val call = MonpBasicGroupCall(groupId, userId, DEMO_MAX_DURATION_SECONDS, createSdp = {
                        val localMedia = LocalMedia(localAddress, DEMO_AUDIO_PORT, DEMO_FLOOR_PORT, McpttSdp.newFloorSsrc())
                        McpttSdp.offNetworkGroup(localMedia, DEMO_GROUP_ADDRESS)
                    })
                    val multicastAddress = InetAddresses.parseNumericAddress(DEMO_GROUP_ADDRESS)
                    OffNetworkMulticastSocket(network, multicastAddress, MONP_PORT).use { socket ->
                        coroutineScope {
                            launch {
                                socket.receive { source, message ->
                                    if (source !in ownAddresses) events.send(CallEvent.Packet(message))
                                }
                            }
                            withContext(Dispatchers.Main) {
                                ready = true
                                status = "MONP listening on $DEMO_GROUP_ADDRESS:$MONP_PORT"
                            }
                            runCall(socket, call, events) { next -> withContext(Dispatchers.Main) { state = next } }
                        }
                    }
                }
            } finally {
                multicastLock.release()
            }
        } catch (error: IOException) {
            status = "MONP call failed: ${error.message ?: "I/O error"}"
        } catch (error: IllegalArgumentException) {
            status = "Invalid MONP call configuration: ${error.message ?: "invalid field"}"
        } finally {
            ready = false
            state = State.Idle
        }
    }

    val current = state
    OutlinedButton(enabled = ready && current !is State.Waiting, onClick = {
        events.trySend(if (current is State.Active) CallEvent.Leave else CallEvent.Start)
    }) {
        Text(if (current is State.Active) "Leave group call" else "Start group call")
    }
    Text(status, style = MaterialTheme.typography.bodySmall)
    val callStatus = when (current) {
        State.Idle -> null
        is State.Waiting -> "Waiting for GROUP CALL ANNOUNCEMENT"
        is State.Active -> "Group call ${current.announcement.callId} · ${current.announcement.originatingUserId} · signalling established"
        is State.Left -> "Group call left"
    }
    callStatus?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    if (ready && current is State.Active) OffNetworkFloorPanel(interfaceName, userId, current.announcement)
}

private sealed interface CallEvent {
    data object Start : CallEvent
    data object Leave : CallEvent
    data object Timer : CallEvent
    data class Packet(val bytes: ByteArray) : CallEvent
}

@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun runCall(
    socket: OffNetworkMulticastSocket,
    call: MonpBasicGroupCall,
    events: Channel<CallEvent>,
    onState: suspend (State) -> Unit,
) {
    while (true) {
        val event = select<CallEvent> {
            events.onReceive { it }
            call.nextTimerAtMs?.let { deadline ->
                onTimeout((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0)) { CallEvent.Timer }
            }
        }
        val nowMs = SystemClock.elapsedRealtime()
        val utcSeconds = System.currentTimeMillis() / 1000
        val previous = call.state
        val outgoing = when (event) {
            CallEvent.Start -> call.start(nowMs, utcSeconds)
            CallEvent.Timer -> call.onTimer(nowMs, utcSeconds)
            CallEvent.Leave -> {
                call.leave(nowMs)
                null
            }
            is CallEvent.Packet -> {
                call.receive(event.bytes, nowMs, utcSeconds)
                null
            }
        }
        outgoing?.let(socket::send)
        if (call.state !== previous) onState(call.state)
    }
}
