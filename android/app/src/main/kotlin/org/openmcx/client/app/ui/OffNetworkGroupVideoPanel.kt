//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.net.InetAddresses
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import java.io.IOException
import java.net.Inet4Address
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.openmcx.client.app.offnetwork.OffNetworkDatagramChannel
import org.openmcx.client.app.offnetwork.OffNetworkMonpSignalling
import org.openmcx.client.app.offnetwork.OffNetworkTransport
import org.openmcx.client.offnetwork.MonpVideoCarrier
import org.openmcx.client.offnetwork.OFF_NETWORK_MONP_GROUP
import org.openmcx.client.offnetwork.OFF_NETWORK_VIDEO_GROUP_END_PORT
import org.openmcx.client.offnetwork.OffNetworkProfile
import org.openmcx.client.offnetwork.OffNetworkVideoGroupCall
import org.openmcx.client.offnetwork.OffNetworkVideoGroupMode
import org.openmcx.client.offnetwork.OffNetworkVideoGroupSession

private val groupVideoTransports = DirectVideoTransport.entries.filter { it.groupMode != null }

@Composable
internal fun OffNetworkGroupVideoPanel(
    transport: OffNetworkTransport,
    profile: OffNetworkProfile,
    monp: OffNetworkMonpSignalling.Endpoint,
    mediaLock: Mutex,
    openChannel: OpenOffNetworkVideoChannel,
) {
    val context = LocalContext.current
    val senderId = profile.identity.id
    val groupId = profile.group.id
    val events = remember(transport, monp, groupId, senderId) { Channel<GroupVideoEvent>(Channel.BUFFERED) }
    var ready by remember(events) { mutableStateOf(false) }
    var active by remember(events) { mutableStateOf<OffNetworkVideoGroupSession?>(null) }
    var acceptedUsers by remember(events) { mutableStateOf(emptySet<String>()) }
    var joinedSession by remember(events) { mutableStateOf<UUID?>(null) }
    var showSetup by remember(events) { mutableStateOf(false) }
    var mode by remember(events) { mutableStateOf(DirectVideoTransport.DIRECT_MULTI_UNICAST) }
    var status by remember(events) { mutableStateOf<String?>(null) }

    fun start() {
        showSetup = false
        if (!ready || active != null) return
        status = null
        events.trySend(GroupVideoEvent.Start(checkNotNull(mode.groupMode)))
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) start()
        else {
            showSetup = false
            status = "Camera permission is required to send group video."
        }
    }

    LaunchedEffect(events) {
        try {
            withContext(Dispatchers.IO) {
                val group = InetAddresses.parseNumericAddress(OFF_NETWORK_MONP_GROUP) as Inet4Address
                val call = OffNetworkVideoGroupCall(groupId, senderId, transport.localIpv4Address)
                transport.openGroup(group, OFF_NETWORK_VIDEO_GROUP_END_PORT).use { endChannel ->
                    coroutineScope {
                        launch { monp.receive { events.send(GroupVideoEvent.Packet(it)) } }
                        launch {
                            endChannel.receive {
                                if (!MonpVideoCarrier.matches(it)) events.send(GroupVideoEvent.Packet(it))
                            }
                        }
                        withContext(Dispatchers.Main) { ready = true }
                        runGroupVideoCall(monp, endChannel, call, events) { session, accepted ->
                            withContext(Dispatchers.Main) {
                                active = session
                                acceptedUsers = accepted
                                if (session?.id != joinedSession) joinedSession = null
                                if (session != null) showSetup = false
                            }
                        }
                    }
                }
            }
        } catch (error: IOException) {
            status = "Group video signalling failed: ${error.message ?: "I/O error"}"
        } catch (error: IllegalArgumentException) {
            status = "Group video setup failed: ${error.message ?: "invalid configuration"}"
        } finally {
            ready = false
            active = null
            acceptedUsers = emptySet()
            joinedSession = null
            showSetup = false
        }
    }

    val session = active
    if (session == null) {
        OutlinedButton(enabled = ready, onClick = { showSetup = true }) { Text("Start group video") }
    } else if (session.senderId != senderId) {
        Text("Group video from ${session.senderId}", style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = {
            status = null
            joinedSession = session.id
        }) { Text("Join group video") }
    }
    status?.let { Text(it, style = MaterialTheme.typography.bodySmall) }

    if (showSetup && session == null) {
        AlertDialog(
            onDismissRequest = { showSetup = false },
            title = { Text("Group video · ${profile.group.displayName}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    groupVideoTransports.forEach { option ->
                        FilterChip(
                            selected = mode == option,
                            onClick = { mode = option },
                            label = { Text(option.label) },
                        )
                    }
                    if (mode == DirectVideoTransport.DIRECT_MULTI_UNICAST || mode == DirectVideoTransport.MULTI_UNICAST) {
                        Text("When a client sends, join on the Wi-Fi Direct Group Owner.")
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                        start()
                    } else permission.launch(Manifest.permission.CAMERA)
                }) { Text("Send") }
            },
            dismissButton = { TextButton(onClick = { showSetup = false }) { Text("Cancel") } },
        )
    }

    if (session != null && (session.senderId == senderId || joinedSession == session.id)) {
        key(session.id) {
            val sending = session.senderId == senderId
            DirectVideoDialog(
                mode = groupVideoTransports.first { it.groupMode == session.mode },
                selectMode = {},
                openChannel = openChannel,
                mediaLock = mediaLock,
                fixedRole = if (sending) VideoRole.SEND else VideoRole.WATCH,
                title = "Group video · ${profile.group.displayName}",
                sessionDetails = if (sending) {
                    if (acceptedUsers.isEmpty()) "Awaiting group call acceptances"
                    else "Accepted: ${acceptedUsers.joinToString()}"
                } else null,
                onMediaReady = { if (!sending) events.trySend(GroupVideoEvent.Accept(session.id)) },
                onMediaFailure = { status = it },
            ) {
                if (sending) events.trySend(GroupVideoEvent.Stop(session.id))
                else joinedSession = null
            }
        }
    }
}

private sealed interface GroupVideoEvent {
    data class Start(val mode: OffNetworkVideoGroupMode) : GroupVideoEvent
    data class Stop(val id: UUID) : GroupVideoEvent
    data class Accept(val id: UUID) : GroupVideoEvent
    data class Packet(val bytes: ByteArray) : GroupVideoEvent
    data object Timer : GroupVideoEvent
}

@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun runGroupVideoCall(
    monp: OffNetworkMonpSignalling.Endpoint,
    endChannel: OffNetworkDatagramChannel,
    call: OffNetworkVideoGroupCall,
    events: Channel<GroupVideoEvent>,
    onState: suspend (OffNetworkVideoGroupSession?, Set<String>) -> Unit,
) {
    while (true) {
        val event = select<GroupVideoEvent> {
            events.onReceive { it }
            call.nextTimerAtMs?.let { deadline ->
                onTimeout((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0)) { GroupVideoEvent.Timer }
            }
        }
        val now = SystemClock.elapsedRealtime()
        val previous = call.active
        val previousAccepted = call.acceptedUsers
        val outgoing = when (event) {
            is GroupVideoEvent.Start -> call.start(event.mode, now, System.currentTimeMillis() / 1000)
            is GroupVideoEvent.Stop -> call.stop(event.id, now)
            is GroupVideoEvent.Accept -> call.accept(event.id, now)
            is GroupVideoEvent.Packet -> call.receive(event.bytes, now)
            GroupVideoEvent.Timer -> call.onTimer(now)
        }
        if (outgoing != null) {
            if (MonpVideoCarrier.matches(outgoing)) monp.send(outgoing)
            else repeat(3) { endChannel.send(outgoing) }
        }
        if (call.active != previous || call.acceptedUsers != previousAccepted) {
            onState(call.active, call.acceptedUsers)
        }
    }
}
