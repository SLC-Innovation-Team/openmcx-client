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
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import java.io.IOException
import java.net.Inet4Address
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.openmcx.client.app.BuildConfig
import org.openmcx.client.app.offnetwork.OffNetworkDatagramChannel
import org.openmcx.client.app.offnetwork.OffNetworkMonpSignalling
import org.openmcx.client.app.offnetwork.OffNetworkSignallingCapture
import org.openmcx.client.app.offnetwork.OffNetworkTransport
import org.openmcx.client.app.offnetwork.OffNetworkVideoSignallingTrace
import org.openmcx.client.app.offnetwork.WifiDirectVideoDirectory
import org.openmcx.client.offnetwork.MonpVideoCarrier
import org.openmcx.client.offnetwork.OFF_NETWORK_MONP_GROUP
import org.openmcx.client.offnetwork.OFF_NETWORK_VIDEO_GROUP_END_PORT
import org.openmcx.client.offnetwork.OffNetworkProfile
import org.openmcx.client.offnetwork.OffNetworkVideoFloor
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
    capture: OffNetworkSignallingCapture?,
) {
    val context = LocalContext.current
    val senderId = profile.identity.id
    val groupId = profile.group.id
    val events = remember(transport, monp, groupId, senderId) {
        Channel<GroupVideoEvent>(Channel.BUFFERED)
    }
    val media = remember(events) { AtomicReference<VideoFloorMedia?>() }
    val trace = remember(events) { OffNetworkVideoSignallingTrace() }
    val directory = remember(events) {
        WifiDirectVideoDirectory(
            InetAddresses.parseNumericAddress(transport.localIpv4Address) as Inet4Address,
            trace = trace,
            capture = capture,
        )
    }
    var traceEnabled by remember(events) { mutableStateOf(false) }
    var ready by remember(events) { mutableStateOf(false) }
    var active by remember(events) { mutableStateOf<OffNetworkVideoGroupSession?>(null) }
    var acceptedUsers by remember(events) { mutableStateOf(emptySet<String>()) }
    var floor by remember(events) { mutableStateOf(VideoFloorUi()) }
    var floorPermissionSession by remember(events) { mutableStateOf<UUID?>(null) }
    var floorPermissionDenied by remember(events) { mutableStateOf(false) }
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
    val floorPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val session = active
        if (session?.id == floorPermissionSession && session != null &&
            (session.senderId == senderId || joinedSession == session.id)
        ) {
            if (granted) events.trySend(GroupVideoEvent.RequestFloor(session.id))
            else floorPermissionDenied = true
        }
        floorPermissionSession = null
    }

    LaunchedEffect(events) {
        try {
            withContext(Dispatchers.IO) {
                val group = InetAddresses.parseNumericAddress(OFF_NETWORK_MONP_GROUP) as Inet4Address
                val localAddress = transport.localIpv4Address
                val call = OffNetworkVideoGroupCall(groupId, senderId, localAddress)
                transport.openGroup(group, OFF_NETWORK_VIDEO_GROUP_END_PORT).use { endChannel ->
                    coroutineScope {
                        launch {
                            monp.receiveFrom { source, bytes ->
                                val address = source.hostAddress ?: return@receiveFrom
                                events.send(GroupVideoEvent.Packet(bytes, address))
                            }
                        }
                        launch {
                            endChannel.receiveFrom { source, bytes ->
                                val address = source.hostAddress ?: return@receiveFrom
                                when {
                                    OffNetworkVideoFloor.isFloorMessage(bytes) -> {
                                        events.send(GroupVideoEvent.FloorPacket(bytes, address))
                                    }
                                    !MonpVideoCarrier.matches(bytes) -> events.send(GroupVideoEvent.Packet(bytes, address))
                                }
                            }
                        }
                        withContext(Dispatchers.Main) { ready = true }
                        runGroupVideoCall(monp, endChannel, call, events, media, directory, trace, createFloor = { id, coordinator ->
                            OffNetworkVideoFloor(id, senderId, localAddress, checkNotNull(coordinator.hostAddress))
                        }) { session, accepted, floorState ->
                            withContext(Dispatchers.Main) {
                                if (active?.id != session?.id) floorPermissionDenied = false
                                active = session
                                acceptedUsers = accepted
                                floor = floorState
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
            media.set(null)
            directory.setSession(null)
            ready = false
            active = null
            acceptedUsers = emptySet()
            floor = VideoFloorUi()
            joinedSession = null
            showSetup = false
        }
    }

    if (BuildConfig.DEBUG) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = traceEnabled, onCheckedChange = {
                trace.configure(it)
                traceEnabled = it
            })
            Text("Trace signalling")
        }
    }
    val session = active
    if (session == null) {
        OutlinedButton(enabled = ready, onClick = { showSetup = true }) { Text("Start group video") }
    } else if (session.senderId != senderId) {
        val user = floor.holder?.user ?: session.senderId
        Text("Group video · $user", style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = {
            status = null
            floorPermissionDenied = false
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
                    if (mode == DirectVideoTransport.MULTI_UNICAST) {
                        Text("When a client sends, join on the Wi-Fi Direct Group Owner.")
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (mode == DirectVideoTransport.DIRECT_MULTI_UNICAST ||
                        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                    ) {
                        start()
                    } else permission.launch(Manifest.permission.CAMERA)
                }) { Text(if (mode == DirectVideoTransport.DIRECT_MULTI_UNICAST) "Start" else "Send") }
            },
            dismissButton = { TextButton(onClick = { showSetup = false }) { Text("Cancel") } },
        )
    }

    if (session != null && (session.senderId == senderId || joinedSession == session.id)) {
        key(session.id) {
            val initiator = session.senderId == senderId
            val controlled = session.mode == OffNetworkVideoGroupMode.DIRECT
            val grant = floor.transmitToken
            val sending = if (controlled) grant != null else initiator
            val coordinator = floor.coordinatorAddress
            val groupRoute = if (coordinator != null) remember(coordinator, media, directory) {
                WifiDirectVideoDirectory.Route(session.id, coordinator, directory.takeIf { it.localAddress == coordinator }, {
                    media.get()?.takeIf {
                        it.session == session.id && SystemClock.elapsedRealtime() < it.sourceUntilMs
                    }?.source
                }, trace = trace, capture = capture)
            } else null
            DirectVideoDialog(
                mode = groupVideoTransports.first { it.groupMode == session.mode },
                selectMode = {},
                openChannel = openChannel,
                mediaLock = mediaLock,
                fixedRole = if (sending) VideoRole.SEND else VideoRole.WATCH,
                title = "Group video · ${profile.group.displayName}",
                sessionDetails = listOfNotNull(
                    if (controlled) when {
                        floorPermissionDenied -> "Camera permission is required to send group video."
                        floor.requesting -> "Requesting video…"
                        floor.holder != null -> "Video floor: ${floor.holder?.user}"
                        else -> "Video floor free"
                    } else null,
                    if (initiator) {
                        if (acceptedUsers.isEmpty()) "Awaiting group call acceptances"
                        else "Accepted: ${acceptedUsers.joinToString()}"
                    } else null,
                ).joinToString("\n").ifEmpty { null },
                onMediaReady = { if (!initiator && !sending) events.trySend(GroupVideoEvent.Accept(session.id)) },
                onMediaFailure = { status = it },
                groupRoute = groupRoute,
                canTransmit = {
                    !controlled || (grant != null && media.get()?.let {
                        it.session == session.id && it.token == grant && SystemClock.elapsedRealtime() < it.transmitUntilMs
                    } == true)
                },
                transmitToken = grant,
                closeLabel = if (initiator) "End group video" else "Leave video",
                extraAction = {
                    if (controlled) {
                        if (sending || floor.requesting) {
                            TextButton(onClick = { events.trySend(GroupVideoEvent.ReleaseFloor(session.id)) }) {
                                Text(if (sending) "Release video" else "Cancel request")
                            }
                        } else {
                            TextButton(
                                enabled = floor.holder == null && floorPermissionSession == null,
                                onClick = {
                                    floorPermissionDenied = false
                                    if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                                        PackageManager.PERMISSION_GRANTED
                                    ) {
                                        events.trySend(GroupVideoEvent.RequestFloor(session.id))
                                    } else {
                                        floorPermissionSession = session.id
                                        floorPermission.launch(Manifest.permission.CAMERA)
                                    }
                                },
                            ) { Text("Request video") }
                        }
                    }
                },
            ) {
                if (initiator) events.trySend(GroupVideoEvent.Stop(session.id))
                else {
                    if (controlled) events.trySend(GroupVideoEvent.ReleaseFloor(session.id))
                    joinedSession = null
                }
            }
        }
    }
}

private data class VideoFloorUi(
    val holder: OffNetworkVideoFloor.Holder? = null,
    val requesting: Boolean = false,
    val transmitToken: UUID? = null,
    val coordinatorAddress: Inet4Address? = null,
)

private data class VideoFloorMedia(
    val session: UUID,
    val token: UUID,
    val source: Inet4Address,
    val sourceUntilMs: Long,
    val transmitUntilMs: Long,
)

private sealed interface GroupVideoEvent {
    data class Start(val mode: OffNetworkVideoGroupMode) : GroupVideoEvent
    data class Stop(val id: UUID) : GroupVideoEvent
    data class Accept(val id: UUID) : GroupVideoEvent
    data class Packet(val bytes: ByteArray, val source: String) : GroupVideoEvent
    data class FloorPacket(val bytes: ByteArray, val source: String) : GroupVideoEvent
    data class RequestFloor(val id: UUID) : GroupVideoEvent
    data class ReleaseFloor(val id: UUID) : GroupVideoEvent
    data object Timer : GroupVideoEvent
    data object FloorTimer : GroupVideoEvent
}

@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun runGroupVideoCall(
    monp: OffNetworkMonpSignalling.Endpoint,
    endChannel: OffNetworkDatagramChannel,
    call: OffNetworkVideoGroupCall,
    events: Channel<GroupVideoEvent>,
    media: AtomicReference<VideoFloorMedia?>,
    directory: WifiDirectVideoDirectory,
    trace: OffNetworkVideoSignallingTrace,
    createFloor: (UUID, Inet4Address) -> OffNetworkVideoFloor,
    onState: suspend (OffNetworkVideoGroupSession?, Set<String>, VideoFloorUi) -> Unit,
) = coroutineScope {
    var floor: OffNetworkVideoFloor? = null
    var servingDirectory: Job? = null
    var nextFloorAtMs: Long? = null
    var floorUi = VideoFloorUi()
    val localAddress = checkNotNull(directory.localAddress.hostAddress)
    while (true) {
        val event = select<GroupVideoEvent> {
            events.onReceive { it }
            call.nextTimerAtMs?.let { deadline ->
                onTimeout((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0)) { GroupVideoEvent.Timer }
            }
            nextFloorAtMs?.let { deadline ->
                onTimeout((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0)) { GroupVideoEvent.FloorTimer }
            }
        }
        val now = SystemClock.elapsedRealtime()
        val previous = call.active
        val previousAccepted = call.acceptedUsers
        val outgoing = when (event) {
            is GroupVideoEvent.Start -> call.start(event.mode, now, System.currentTimeMillis() / 1000)
            is GroupVideoEvent.Stop -> call.stop(event.id, now)
            is GroupVideoEvent.Accept -> call.accept(event.id, now)
            is GroupVideoEvent.Packet -> {
                trace.group("RX", event.source, event.bytes, previous)
                call.receive(event.bytes, now)
            }
            GroupVideoEvent.Timer -> call.onTimer(now).also {
                if (previous != null && call.active == null) {
                    trace.record("LOCAL", previous.id) { "SESSION_EXPIRED" }
                }
            }
            else -> null
        }
        val session = call.active
        val coordinator = call.coordinatorAddress
        if (session?.id != previous?.id) {
            media.set(null)
            val localSession = session?.id?.takeIf { coordinator == directory.localAddress }
            servingDirectory?.cancelAndJoin()
            directory.setSession(localSession)
            servingDirectory = if (localSession != null) launch { directory.serve() } else null
            floor = if (session != null && coordinator != null) createFloor(session.id, coordinator) else null
            nextFloorAtMs = if (floor != null) now else null
        }
        val floorOutgoing = when (event) {
            is GroupVideoEvent.RequestFloor -> if (event.id == session?.id) {
                trace.record("LOCAL", event.id) { "FLOOR_REQUEST by=$localAddress" }
                floor?.request(now)
            } else null
            is GroupVideoEvent.ReleaseFloor -> if (event.id == session?.id) {
                trace.record("LOCAL", event.id) { "FLOOR_RELEASE by=$localAddress" }
                floor?.release(now)
            } else null
            is GroupVideoEvent.FloorPacket -> {
                trace.floor("RX", event.source, event.bytes, session?.id, floor)
                floor?.receive(event.bytes, event.source, now)
            }
            GroupVideoEvent.FloorTimer -> {
                nextFloorAtMs = now + OffNetworkVideoFloor.TICK_MS
                floor?.onTimer(now)
            }
            else -> null
        }
        val snapshot = floor?.snapshot(now)
        val holder = snapshot?.holder
        val currentUi = VideoFloorUi(
            holder,
            snapshot?.requesting == true,
            holder?.token?.takeIf { checkNotNull(snapshot).transmitUntilMs > now },
            coordinator,
        )
        val currentMedia = media.get()
        if (session != null && holder != floorUi.holder) {
            trace.record("LOCAL", session.id) {
                when {
                    holder != null -> "FLOOR_GRANTED holder=${holder.address} token=${holder.token}"
                    currentMedia?.session == session.id && now >= currentMedia.sourceUntilMs ->
                        "FLOOR_EXPIRED holder=${currentMedia.source.hostAddress}"
                    else -> "FLOOR_FREE"
                }
            }
        }
        media.set(if (session != null && snapshot != null && holder != null) {
            val source = if (currentMedia?.session == session.id && currentMedia.token == holder.token) {
                currentMedia.source
            } else runCatching { InetAddresses.parseNumericAddress(holder.address) as? Inet4Address }.getOrNull()
            source?.let { VideoFloorMedia(session.id, holder.token, it, snapshot.sourceUntilMs, snapshot.transmitUntilMs) }
        } else null)
        if (outgoing != null) {
            if (MonpVideoCarrier.matches(outgoing)) {
                monp.send(outgoing)
                trace.group("TX", localAddress, outgoing, session)
            } else repeat(3) {
                endChannel.send(outgoing)
                trace.group("TX", localAddress, outgoing, previous)
            }
        }
        if (floorOutgoing != null) {
            endChannel.send(floorOutgoing)
            trace.floor("TX", localAddress, floorOutgoing, session?.id, floor)
        }
        if (session != previous || call.acceptedUsers != previousAccepted || currentUi != floorUi) {
            floorUi = currentUi
            onState(session, call.acceptedUsers, floorUi)
        }
    }
}
