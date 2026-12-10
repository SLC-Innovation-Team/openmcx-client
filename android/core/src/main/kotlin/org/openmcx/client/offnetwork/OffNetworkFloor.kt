//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.offnetwork

import java.net.URI
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import org.openmcx.client.mcptt.FloorField
import org.openmcx.client.mcptt.FloorMessage
import org.openmcx.client.mcptt.FloorType

/** Basic off-network group floor control (TS 24.380 §7.2.3). */
class OffNetworkFloor(private val ssrc: Long, localUserId: String) {
    val userId: String = floorIdentity(localUserId)
    private val userIdBytes = userId.encodeToByteArray()
    private var sequence = 0
    private var releasedSsrc: Long? = null
    private var releasedAtMs = 0L

    init {
        require(ssrc in 1..0xffffffffL) { "Invalid floor SSRC" }
        require(userIdBytes.size in 1..255) { "Floor User ID must fit in an RTCP field" }
    }

    data class Holder(val ssrc: Long, val userId: String?, val expiresAtMs: Long)

    sealed interface State {
        data object Free : State
        data class Requesting(val attempts: Int, val retryAtMs: Long, val holder: Holder?) : State
        data class Held(val expiresAtMs: Long) : State
        data class Busy(val holder: Holder, val denied: Boolean = false) : State
    }

    var state: State = State.Free
        private set

    val nextTimerAtMs: Long?
        get() = when (val current = state) {
            State.Free -> null
            is State.Requesting -> current.retryAtMs
            is State.Held -> current.expiresAtMs
            is State.Busy -> current.holder.expiresAtMs
        }

    fun press(nowMs: Long): FloorMessage? {
        val current = state
        if (current is State.Requesting || current is State.Held) return null
        val holder = (current as? State.Busy)?.holder?.takeIf { nowMs < it.expiresAtMs }
        state = State.Requesting(1, nowMs + T201_MS, holder)
        return request()
    }

    fun release(nowMs: Long): FloorMessage? {
        val current = state
        if (current is State.Requesting) {
            state = busyOrFree(current.holder, nowMs)
        } else if (current is State.Held) {
            state = State.Free
        } else {
            return null
        }
        return FloorMessage(FloorType.RELEASE, ssrc, fields = listOf(
            FloorField.USER_ID to userIdBytes,
            FloorField.FLOOR_INDICATOR to FloorMessage.u16(0),
        ))
    }

    fun onTimer(nowMs: Long): FloorMessage? = when (val current = state) {
        State.Free -> null
        is State.Requesting -> when {
            nowMs < current.retryAtMs -> null
            current.attempts < C201_LIMIT -> {
                state = current.copy(attempts = current.attempts + 1, retryAtMs = nowMs + T201_MS)
                request()
            }
            current.holder != null && nowMs < current.holder.expiresAtMs -> {
                // An observed owner retains the floor while their media is still arriving.
                state = State.Busy(current.holder)
                null
            }
            else -> {
                state = State.Held(nowMs + DEMO_HOLD_MS)
                taken()
            }
        }
        is State.Held -> if (nowMs >= current.expiresAtMs) release(nowMs) else null
        is State.Busy -> {
            if (nowMs >= current.holder.expiresAtMs) state = State.Free
            null
        }
    }

    fun receive(message: FloorMessage, nowMs: Long): FloorMessage? {
        if (message.ssrc == ssrc || message.ssrc == 0L) return null
        val senderId = message.field(FloorField.USER_ID)?.let(::decodeUserId) ?: return null
        return when (message.type) {
            FloorType.REQUEST -> receiveRequest(message.ssrc, senderId, nowMs)
            FloorType.TAKEN -> {
                if (message.mediaSsrc == message.ssrc) rememberHolder(message.ssrc, senderId, nowMs)
                null
            }
            FloorType.DENY -> {
                if (senderId == userId) receiveDeny(message.ssrc, nowMs)
                null
            }
            FloorType.RELEASE -> {
                receiveRelease(message.ssrc, nowMs)
                null
            }
            else -> null
        }
    }

    /** Observe valid speech RTP, and return true when it belongs to the current talker. */
    fun receiveMedia(peerSsrc: Long, nowMs: Long): Boolean {
        if (peerSsrc == ssrc || peerSsrc == 0L ||
            (peerSsrc == releasedSsrc && nowMs - releasedAtMs < RELEASE_REORDER_WINDOW_MS)
        ) return false

        val current = state
        val observed = when (current) {
            State.Free -> null
            is State.Busy -> current.holder
            is State.Requesting -> current.holder
            is State.Held -> return false
        }?.takeIf { nowMs < it.expiresAtMs }
        if (observed != null && observed.ssrc != peerSsrc) return false
        val holder = Holder(peerSsrc, observed?.userId, nowMs + T203_MS)
        state = when (current) {
            is State.Requesting -> current.copy(holder = holder)
            is State.Busy -> State.Busy(holder, denied = observed != null && current.denied)
            else -> State.Busy(holder)
        }
        return true
    }

    private fun receiveRequest(peerSsrc: Long, peerUserId: String, nowMs: Long): FloorMessage? {
        val current = state
        if (current is State.Held) {
            return FloorMessage(FloorType.DENY, ssrc, fields = listOf(
                FloorField.REJECT_CAUSE to FloorMessage.u16(1), // Another MCPTT client has permission.
                FloorField.USER_ID to peerUserId.encodeToByteArray(),
            ))
        }
        // All requests in this demo use the default priority. At equal priority the higher SSRC wins (§7.2.3.6.10).
        if (current is State.Requesting && peerSsrc > ssrc) {
            state = current.copy(attempts = 1, retryAtMs = nowMs + T201_MS)
        }
        return null
    }

    private fun rememberHolder(peerSsrc: Long, peerUserId: String, nowMs: Long) {
        if (releasedSsrc == peerSsrc) releasedSsrc = null
        val holder = Holder(peerSsrc, peerUserId, nowMs + T203_MS)
        when (val current = state) {
            State.Free -> state = State.Busy(holder)
            is State.Requesting -> state = current.copy(attempts = 1, retryAtMs = nowMs + T201_MS, holder = holder)
            is State.Held -> if (peerSsrc > ssrc) state = State.Busy(holder)
            is State.Busy -> if (peerSsrc >= current.holder.ssrc) state = State.Busy(holder)
        }
    }

    private fun receiveDeny(peerSsrc: Long, nowMs: Long) {
        val current = state as? State.Requesting ?: return
        val holder = current.holder
        if (holder == null || holder.ssrc == peerSsrc) {
            state = State.Busy(holder ?: Holder(peerSsrc, null, nowMs + T203_MS), denied = true)
        }
    }

    private fun receiveRelease(peerSsrc: Long, nowMs: Long) {
        val current = state
        state = when {
            current is State.Busy && current.holder.ssrc == peerSsrc -> State.Free
            current is State.Requesting && current.holder?.ssrc == peerSsrc -> current.copy(holder = null)
            else -> return
        }
        releasedSsrc = peerSsrc
        releasedAtMs = nowMs
    }

    private fun busyOrFree(holder: Holder?, nowMs: Long): State =
        if (holder != null && nowMs < holder.expiresAtMs) State.Busy(holder) else State.Free

    private fun request() = FloorMessage(FloorType.REQUEST, ssrc, fields = listOf(FloorField.USER_ID to userIdBytes))

    private fun taken(): FloorMessage {
        sequence = (sequence + 1) and 0xffff
        return FloorMessage(FloorType.TAKEN, ssrc, fields = listOf(
            FloorField.GRANTED_PARTY to userIdBytes,
            FloorField.PERMISSION_TO_REQUEST to FloorMessage.u16(1),
            FloorField.USER_ID to userIdBytes,
            FloorField.SEQUENCE to FloorMessage.u16(sequence),
            FloorField.SSRC to ByteBuffer.allocate(6).putInt(ssrc.toInt()).array(),
        ))
    }

    private fun decodeUserId(value: ByteArray): String? = try {
        value.decodeToString(throwOnInvalidSequence = true).takeIf { URI(it).isAbsolute }
    } catch (_: CharacterCodingException) {
        null
    } catch (_: java.net.URISyntaxException) {
        null
    }

    companion object {
        const val T201_MS = 40L
        private const val C201_LIMIT = 3
        const val T203_MS = 4_000L
        private const val RELEASE_REORDER_WINDOW_MS = 120L
        const val DEMO_HOLD_MS = 30_000L

        private fun floorIdentity(id: String): String {
            val configured = runCatching { URI(id) }.getOrNull()
            if (configured?.isAbsolute == true) return configured.toASCIIString()
            return "sip:${URLEncoder.encode(id, Charsets.UTF_8.name())}@openmcx.invalid"
        }
    }
}
