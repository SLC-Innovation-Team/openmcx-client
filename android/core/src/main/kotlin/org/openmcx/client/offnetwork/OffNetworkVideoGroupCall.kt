//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.offnetwork

import java.net.Inet4Address
import java.util.UUID
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

const val OFF_NETWORK_VIDEO_PORT = 49_004
const val OFF_NETWORK_VIDEO_GROUP_END_PORT = 49_006

enum class OffNetworkVideoGroupMode(val wireName: String) {
    MULTICAST("multicast"),
    RELAY("multi-unicast-relay"),
    DIRECT("multi-unicast-direct"),
}

data class OffNetworkVideoGroupSession(
    val id: UUID,
    val groupId: String,
    val senderId: String,
    val mode: OffNetworkVideoGroupMode,
) {
    val callId: Int get() = id.hashCode() and 0xffff
}

/** Prototype Wi-Fi Direct signalling. Group announcements are modelled on TS 24.281 §9.3. */
class OffNetworkVideoGroupCall(
    private val groupId: String,
    private val localUserId: String,
    private val localIpv4Address: String,
) {
    var active: OffNetworkVideoGroupSession? = null
        private set
    var coordinatorAddress: Inet4Address? = null
        private set
    var nextTimerAtMs: Long? = null
        private set
    var acceptedUsers: Set<String> = emptySet()
        private set

    private var confirmMode = false
    private val ended = LinkedHashMap<UUID, Long>()
    private var localAnnouncement: ByteArray? = null

    fun start(mode: OffNetworkVideoGroupMode, nowMs: Long, utcSeconds: Long): ByteArray? {
        expireRemote(nowMs)
        if (active != null) return null
        val session = OffNetworkVideoGroupSession(UUID.randomUUID(), groupId, localUserId, mode)
        val coordinator = if (mode == OffNetworkVideoGroupMode.DIRECT) {
            MonpVideoGroupAnnouncement.coordinatorAddress(localIpv4Address) ?: return null
        } else null
        val message = MonpVideoGroupAnnouncement.encode(session, localIpv4Address, ANNOUNCE_INTERVAL_MS.toInt(), utcSeconds)
        localAnnouncement = message
        confirmMode = true
        active = session
        coordinatorAddress = coordinator
        nextTimerAtMs = nowMs + ANNOUNCE_INTERVAL_MS
        return message
    }

    fun accept(id: UUID, nowMs: Long): ByteArray? {
        expireRemote(nowMs)
        val session = active?.takeIf { it.id == id && it.senderId != localUserId } ?: return null
        if (!confirmMode) return null
        return MonpVideoGroupAccept(session.callId, session.groupId, localUserId).encode()
    }

    fun stop(id: UUID, nowMs: Long): ByteArray? {
        val session = active?.takeIf { it.id == id && it.senderId == localUserId } ?: return null
        rememberEnd(session.id, nowMs)
        clear()
        return GroupVideoEnd(session).encode()
    }

    fun onTimer(nowMs: Long): ByteArray? {
        val session = active ?: return null
        if (nowMs < checkNotNull(nextTimerAtMs)) return null
        if (session.senderId != localUserId) {
            clear()
            return null
        }
        nextTimerAtMs = nowMs + ANNOUNCE_INTERVAL_MS
        return checkNotNull(localAnnouncement)
    }

    /** Returns an END if a simultaneous start caused the local session to yield. */
    fun receive(bytes: ByteArray, nowMs: Long): ByteArray? {
        val carrier = MonpVideoCarrier.matches(bytes)
        val announcement = if (carrier) MonpVideoGroupAnnouncement.decode(bytes) else null
        if (carrier && announcement == null) {
            val accept = MonpVideoGroupAccept.decode(bytes) ?: return null
            val session = active ?: return null
            if (session.senderId == localUserId && accept.callId == session.callId &&
                accept.groupId == session.groupId && accept.userId != localUserId
            ) {
                acceptedUsers = acceptedUsers + accept.userId
            }
            return null
        }

        val session = (announcement?.session ?: GroupVideoEnd.decode(bytes)) ?: return null
        if (session.groupId != groupId || session.senderId == localUserId) return null
        expireRemote(nowMs)
        ended.entries.removeAll { it.value <= nowMs }
        val current = active
        if (announcement == null) {
            if (current?.id == session.id && current != session) return null
            rememberEnd(session.id, nowMs)
            if (current == session) clear()
            return null
        }

        if (session.id in ended) return null
        if (current?.id == session.id && (current != session || coordinatorAddress != announcement.coordinatorAddress)) return null
        // Every phone makes the same choice if two users start at nearly the same time.
        if (current != null && current.id < session.id) return null
        val release = current?.let { stop(it.id, nowMs) }
        active = session
        coordinatorAddress = announcement.coordinatorAddress
        confirmMode = announcement.confirmMode
        nextTimerAtMs = nowMs + REMOTE_TIMEOUT_MS
        return release
    }

    private fun expireRemote(nowMs: Long) {
        val session = active ?: return
        if (session.senderId != localUserId && nowMs >= checkNotNull(nextTimerAtMs)) clear()
    }

    private fun clear() {
        active = null
        coordinatorAddress = null
        nextTimerAtMs = null
        localAnnouncement = null
        confirmMode = false
        acceptedUsers = emptySet()
    }

    private fun rememberEnd(id: UUID, nowMs: Long) {
        ended.entries.removeAll { it.value <= nowMs }
        if (ended.size >= 64 && id !in ended) ended.remove(ended.keys.first())
        ended[id] = nowMs + REMOTE_TIMEOUT_MS
    }

    companion object {
        private const val ANNOUNCE_INTERVAL_MS = 1_000L
        private const val REMOTE_TIMEOUT_MS = 4_000L

        fun decodeEnd(bytes: ByteArray): OffNetworkVideoGroupSession? = GroupVideoEnd.decode(bytes)
    }
}

/** Prototype immediate stop, carried on its own port outside MONP. */
private class GroupVideoEnd(val session: OffNetworkVideoGroupSession) {
    fun encode(): ByteArray = buildJsonObject {
        put("protocol", PROTOCOL)
        put("type", "END")
        put("session", session.id.toString())
        put("group", session.groupId)
        put("sender", session.senderId)
        put("transport", session.mode.wireName)
        put("video", VIDEO)
        put("port", OFF_NETWORK_VIDEO_PORT)
    }.toString().encodeToByteArray().also {
        require(it.size <= OFF_NETWORK_VIDEO_DATAGRAM_BYTES) { "Group video end message is too large" }
    }

    companion object {
        private const val PROTOCOL = "openmcx-group-video/1"
        private const val VIDEO = "H264/RTP/96/90000"

        fun decode(bytes: ByteArray): OffNetworkVideoGroupSession? {
            if (bytes.size > OFF_NETWORK_VIDEO_DATAGRAM_BYTES) return null
            val obj = try {
                Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)) as? JsonObject
            } catch (_: SerializationException) {
                null
            } catch (_: java.nio.charset.CharacterCodingException) {
                null
            } ?: return null
            if (obj.text("protocol") != PROTOCOL || obj.text("video") != VIDEO ||
                (obj["port"] as? JsonPrimitive)?.intOrNull != OFF_NETWORK_VIDEO_PORT
            ) return null
            if (obj.text("type") != "END") return null
            val id = obj.text("session")?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: return null
            val group = obj.text("group")?.takeIf { it.isNotBlank() } ?: return null
            val sender = obj.text("sender")?.takeIf { it.isNotBlank() } ?: return null
            val transport = obj.text("transport")
            val mode = OffNetworkVideoGroupMode.entries.firstOrNull { it.wireName == transport } ?: return null
            return OffNetworkVideoGroupSession(id, group, sender, mode)
        }

        private fun JsonObject.text(name: String): String? =
            (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content
    }
}
