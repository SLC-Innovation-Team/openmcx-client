//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.offnetwork

import kotlin.math.roundToLong
import kotlin.random.Random

/** Basic MONP group-call signalling for a preconfigured group, TS 24.379 §10.2.2. */
class MonpBasicGroupCall(
    private val groupId: String,
    private val userId: String,
    private val maxDurationSeconds: Long,
    private val createSdp: () -> String,
    private val random: Random = Random.Default,
) {
    sealed interface State {
        data object Idle : State
        data class Waiting(val announcementDeadlineMs: Long, val nextProbeMs: Long, val requestedAtSeconds: Long) : State
        data class Active(
            val announcement: MonpGroupCallAnnouncement,
            val nextAnnouncementMs: Long,
            val expiresAtMs: Long,
            val probeResponsePending: Boolean = false,
        ) : State
        data class Left(val announcement: MonpGroupCallAnnouncement, val forgetAtMs: Long) : State
    }

    private val group = groupId.encodeToByteArray()
    var state: State = State.Idle
        private set

    val nextTimerAtMs: Long?
        get() = when (val current = state) {
            State.Idle -> null
            is State.Waiting -> minOf(current.announcementDeadlineMs, current.nextProbeMs)
            is State.Active -> minOf(current.nextAnnouncementMs, current.expiresAtMs)
            is State.Left -> current.forgetAtMs
        }

    fun start(nowMs: Long, utcSeconds: Long): ByteArray? {
        val current = state
        if (current is State.Waiting || current is State.Active) return null
        if (current is State.Left && nowMs < current.forgetAtMs && activate(current.announcement, nowMs, utcSeconds)) {
            return null
        }
        state = State.Waiting(nowMs + TFG1_MS, nowMs + TFG3_MS, utcSeconds)
        return MonpGroupCallProbe.encode(group)
    }

    fun leave(nowMs: Long) {
        val current = state as? State.Active ?: return
        state = State.Left(current.announcement, nowMs + TFG5_MS)
    }

    fun receive(message: ByteArray, nowMs: Long, utcSeconds: Long) {
        val announcement = MonpGroupCallAnnouncement.decode(message)
        if (announcement != null) {
            if (announcement.groupId == groupId && !announcement.confirmMode) {
                receiveAnnouncement(announcement, nowMs, utcSeconds)
            }
            return
        }
        val probe = MonpGroupCallProbe.decode(message) ?: return
        val current = state as? State.Active ?: return
        if (probe.contentEquals(group) && !current.probeResponsePending && nowMs < current.expiresAtMs) {
            val delay = (1000.0 / 12 * random.nextDouble()).roundToLong()
            state = current.copy(nextAnnouncementMs = nowMs + delay, probeResponsePending = true)
        }
    }

    /** Process the due timer using a monotonic clock for deadlines and UTC for MONP call timestamps. */
    fun onTimer(nowMs: Long, utcSeconds: Long): ByteArray? = when (val current = state) {
        State.Idle -> null
        is State.Waiting -> when {
            nowMs >= current.announcementDeadlineMs -> originate(current, nowMs, utcSeconds)
            nowMs >= current.nextProbeMs -> {
                state = current.copy(nextProbeMs = nowMs + TFG3_MS)
                MonpGroupCallProbe.encode(group)
            }
            else -> null
        }
        is State.Active -> when {
            nowMs >= current.expiresAtMs -> {
                leave(nowMs)
                null
            }
            nowMs >= current.nextAnnouncementMs -> {
                val message = current.announcement.copy(probeResponse = current.probeResponsePending).encode()
                state = current.copy(
                    nextAnnouncementMs = nextAnnouncement(current.announcement, nowMs),
                    probeResponsePending = false,
                )
                message
            }
            else -> null
        }
        is State.Left -> {
            if (nowMs >= current.forgetAtMs) state = State.Idle
            null
        }
    }

    private fun originate(waiting: State.Waiting, nowMs: Long, utcSeconds: Long): ByteArray {
        val announcement = MonpGroupCallAnnouncement(
            callId = random.nextInt(0x10000),
            refreshIntervalMs = 10_000,
            startTimeSeconds = utcSeconds,
            lastTypeChangeSeconds = waiting.requestedAtSeconds,
            groupId = groupId,
            sdp = createSdp(),
            originatingUserId = userId,
            lastTypeChangeUserId = userId,
        )
        val message = announcement.encode()
        activate(announcement, nowMs, utcSeconds)
        return message
    }

    private fun receiveAnnouncement(announcement: MonpGroupCallAnnouncement, nowMs: Long, utcSeconds: Long) {
        if (remainingSeconds(announcement, utcSeconds) <= 0) return
        when (val current = state) {
            State.Idle, is State.Waiting -> activate(announcement, nowMs, utcSeconds)
            is State.Left -> state = State.Left(announcement, nowMs + TFG5_MS)
            is State.Active -> {
                val stored = current.announcement
                if (stored.originatingUserId != announcement.originatingUserId || stored.callId != announcement.callId) {
                    // Same call type: prefer the older call, then the lower call identifier (§10.2.2.4.6.1).
                    if (announcement.startTimeSeconds < stored.startTimeSeconds ||
                        (announcement.startTimeSeconds == stored.startTimeSeconds && announcement.callId < stored.callId)
                    ) activate(announcement, nowMs, utcSeconds)
                } else if (announcement.startTimeSeconds == stored.startTimeSeconds &&
                    announcement.lastTypeChangeSeconds == stored.lastTypeChangeSeconds &&
                    announcement.lastTypeChangeUserId == stored.lastTypeChangeUserId &&
                    (!current.probeResponsePending || announcement.probeResponse)
                ) {
                    state = current.copy(
                        nextAnnouncementMs = nextAnnouncement(stored, nowMs),
                        probeResponsePending = false,
                    )
                }
            }
        }
    }

    private fun activate(announcement: MonpGroupCallAnnouncement, nowMs: Long, utcSeconds: Long): Boolean {
        val remaining = remainingSeconds(announcement, utcSeconds)
        if (remaining <= 0) return false
        state = State.Active(
            announcement.copy(probeResponse = false),
            nextAnnouncement(announcement, nowMs),
            nowMs + remaining * 1000,
        )
        return true
    }

    private fun remainingSeconds(announcement: MonpGroupCallAnnouncement, utcSeconds: Long): Long =
        maxDurationSeconds - (utcSeconds - announcement.startTimeSeconds).coerceAtLeast(0)

    private fun nextAnnouncement(announcement: MonpGroupCallAnnouncement, nowMs: Long): Long =
        nowMs + (announcement.refreshIntervalMs * (2.0 / 3 * (1 + random.nextDouble()))).roundToLong()

    companion object {
        const val TFG1_MS = 150L
        const val TFG3_MS = 40L
        private const val TFG5_MS = 30_000L
    }
}
