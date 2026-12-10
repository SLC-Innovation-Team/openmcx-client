//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.net.InetAddresses
import android.os.SystemClock
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import org.openmcx.client.app.BuildConfig
import org.openmcx.client.app.media.MediaCodecAmrWb
import org.openmcx.client.app.media.PlatformAudio
import org.openmcx.client.app.offnetwork.OffNetworkMulticastSocket
import org.openmcx.client.mcptt.FloorCodecError
import org.openmcx.client.mcptt.FloorMessage
import org.openmcx.client.mcptt.McpttSdp
import org.openmcx.client.mcptt.SdpNegotiationError
import org.openmcx.client.offnetwork.MonpGroupCallAnnouncement
import org.openmcx.client.offnetwork.OffNetworkFloor
import org.openmcx.client.offnetwork.OffNetworkFloor.State
import org.openmcx.client.offnetwork.OffNetworkVoice
import org.openmcx.client.sdp.SessionDescription

@Composable
internal fun OffNetworkFloorPanel(interfaceName: String, localUserId: String, call: MonpGroupCallAnnouncement) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var session by remember(interfaceName, call, localUserId) { mutableStateOf<Channel<FloorEvent>?>(null) }
    var state by remember(interfaceName, call, localUserId) { mutableStateOf<State>(State.Free) }
    var error by remember(interfaceName, call, localUserId) { mutableStateOf<String?>(null) }
    var microphoneHint by remember { mutableStateOf<String?>(null) }
    val microphonePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        microphoneHint = if (granted) "Hold to talk again to start speaking" else "Microphone permission required"
    }

    LaunchedEffect(lifecycle, interfaceName, call, localUserId) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val events = Channel<FloorEvent>(Channel.BUFFERED)
            error = null
            try {
                withContext(Dispatchers.IO) {
                    runMediaSession(interfaceName, localUserId, call, events,
                        onReady = { withContext(Dispatchers.Main) { session = events } },
                        onState = { next -> withContext(Dispatchers.Main) { state = next } },
                        onError = { message -> withContext(Dispatchers.Main) { error = message } },
                    )
                }
            } catch (failure: IOException) {
                error = "Off-network media failed: ${failure.message ?: "I/O error"}"
            } catch (failure: SdpNegotiationError) {
                error = "Invalid off-network media SDP: ${failure.message}"
            } catch (failure: IllegalArgumentException) {
                error = "Invalid off-network media configuration: ${failure.message ?: "invalid field"}"
            } catch (failure: IllegalStateException) {
                error = "Off-network audio unavailable: ${failure.message ?: "codec error"}"
            } finally {
                events.cancel()
                session = null
                state = State.Free
            }
        }
    }

    val events = session
    val colors = MaterialTheme.colorScheme
    val held = state is State.Held
    val floorStatus = error ?: microphoneHint ?: if (events == null) "Opening off-network media…" else state.label()
    Text(floorStatus, style = MaterialTheme.typography.bodySmall)
    Surface(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(Tags.PTT)
            .semantics {
                role = Role.Button
                contentDescription = "Push to talk: press and hold"
                if (events == null) disabled()
            }
            .pointerInput(events) {
                if (events != null) detectTapGestures(onPress = {
                    if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                        microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
                    } else if (events.trySend(FloorEvent.Press(SystemClock.elapsedRealtime())).isSuccess) {
                        microphoneHint = null
                        error = null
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
    data class Press(val atMs: Long) : FloorEvent
    data object Release : FloorEvent
    data object Timer : FloorEvent
    data class Packet(val message: FloorMessage) : FloorEvent
    data class Media(val speech: OffNetworkVoice.Speech, val arrivalMs: Long) : FloorEvent
    data class CaptureEnded(val id: Long, val reason: String) : FloorEvent
    data class PlayoutFailed(val reason: String) : FloorEvent
}

private fun State.label(): String = when (this) {
    State.Free -> "Floor free"
    is State.Requesting -> "Floor request in progress"
    is State.Held -> "Floor granted"
    is State.Busy -> {
        val name = holder.userId ?: "SSRC ${holder.ssrc}"
        if (denied) "Floor denied · held by $name" else "Floor held by $name"
    }
}

private suspend fun runMediaSession(
    interfaceName: String,
    localUserId: String,
    call: MonpGroupCallAnnouncement,
    events: Channel<FloorEvent>,
    onReady: suspend () -> Unit,
    onState: suspend (State) -> Unit,
    onError: suspend (String) -> Unit,
) {
    val network = NetworkInterface.getByName(interfaceName)
        ?: throw IOException("Wi-Fi Direct interface $interfaceName unavailable")
    val ownAddresses = network.inetAddresses.toList()
    val sdp = SessionDescription.parse(call.sdp)
    val media = McpttSdp.remote(call.sdp)
    val audioStream = sdp.media.firstOrNull { it.media == "audio" && it.port != 0 }
    require(audioStream?.proto == "RTP/AVP" && media.keyMgmt == null) {
        "Expected the RTP/AVP audio profile for the off-network demo"
    }
    val floorStream = sdp.media.firstOrNull { it.media == "application" && it.proto == "udp" && "MCPTT" in it.formats }
        ?: throw IOException("No MCPTT floor stream in the SDP")
    val floorAddress = multicastEndpoint(sdp.address(floorStream), floorStream.port)
    val speechAddress = multicastEndpoint(media.address, media.audioPort)
    val advertisedSsrc = media.floorSsrc.takeIf { localUserId == call.originatingUserId && it in 1..0xffffffffL }
    val ssrc = advertisedSsrc ?: McpttSdp.newFloorSsrc()
    val floor = OffNetworkFloor(ssrc, localUserId)

    OffNetworkMulticastSocket(network, floorAddress, floorStream.port).use { control ->
        OffNetworkMulticastSocket(network, speechAddress, media.audioPort).use { speech ->
            coroutineScope {
                val voice = OffNetworkVoice(this, PlatformAudio, MediaCodecAmrWb, media, ssrc, speech::send,
                    onCaptureEnded = { id, reason -> events.trySend(FloorEvent.CaptureEnded(id, reason)) },
                    onPlayoutError = { reason -> events.trySend(FloorEvent.PlayoutFailed(reason)) },
                )
                try {
                    launch {
                        control.receive { source, packet ->
                            if (source in ownAddresses) return@receive
                            val message = try {
                                FloorMessage.decode(packet)
                            } catch (_: FloorCodecError) {
                                return@receive
                            }
                            events.send(FloorEvent.Packet(message))
                        }
                    }
                    launch {
                        speech.receive { source, packet ->
                            if (source in ownAddresses) return@receive
                            val decoded = voice.decode(packet) ?: return@receive
                            events.send(FloorEvent.Media(decoded, SystemClock.elapsedRealtime()))
                        }
                    }
                    onReady()
                    runFloor(control, floor, voice, events, onState, onError) { message ->
                        if (BuildConfig.DEBUG) Log.d("OpenMcxOffNetworkPtt", "call=${call.callId} ssrc=$ssrc $message")
                    }
                } finally {
                    withContext(NonCancellable) {
                        try {
                            voice.close()
                        } finally {
                            floor.release(SystemClock.elapsedRealtime())?.let { runCatching { control.send(it.encode()) } }
                        }
                    }
                }
            }
        }
    }
}

private fun multicastEndpoint(address: String?, port: Int): Inet4Address {
    val multicast = address?.substringBefore('/')?.let(InetAddresses::parseNumericAddress)
    require(multicast is Inet4Address && multicast.isMulticastAddress && port in 1..65535) {
        "Invalid IPv4 multicast media endpoint"
    }
    return multicast
}

@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun runFloor(
    socket: OffNetworkMulticastSocket,
    floor: OffNetworkFloor,
    voice: OffNetworkVoice,
    events: Channel<FloorEvent>,
    onState: suspend (State) -> Unit,
    onError: suspend (String) -> Unit,
    trace: (String) -> Unit,
) {
    var pressedAtMs = 0L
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
            is FloorEvent.Press -> floor.press(nowMs)?.also {
                pressedAtMs = event.atMs
                trace("press monotonicMs=$pressedAtMs")
            }
            FloorEvent.Release -> floor.release(nowMs)
            FloorEvent.Timer -> floor.onTimer(nowMs)
            is FloorEvent.Packet -> floor.receive(event.message, nowMs)
            is FloorEvent.Media -> {
                if (floor.receiveMedia(event.speech.ssrc, nowMs)) voice.play(event.speech, event.arrivalMs)
                null
            }
            is FloorEvent.CaptureEnded -> if (voice.isCurrentCapture(event.id)) {
                onError("Microphone: ${event.reason}")
                floor.release(nowMs)
            } else null
            is FloorEvent.PlayoutFailed -> {
                onError("Audio playback: ${event.reason}")
                null
            }
        }
        val next = floor.state
        if (previous is State.Held && next !is State.Held) voice.stopCapture()
        outgoing?.let { socket.send(it.encode()) }
        if (previous !is State.Held && next is State.Held) {
            val press = pressedAtMs
            val grant = SystemClock.elapsedRealtime()
            trace("grant monotonicMs=$grant pressToGrantMs=${grant - press}")
            voice.stopPlayout()
            voice.startCapture {
                val sent = SystemClock.elapsedRealtime()
                trace("first_rtp monotonicMs=$sent pressToRtpMs=${sent - press} grantToRtpMs=${sent - grant}")
            }
        } else if (next is State.Busy && (previous is State.Held || previous is State.Requesting)) {
            trace("floor_busy holderSsrc=${next.holder.ssrc} denied=${next.denied}")
        }
        if (next.label() != previous.label()) onState(next)
    }
}
