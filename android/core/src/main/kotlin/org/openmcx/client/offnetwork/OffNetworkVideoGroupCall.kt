//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.offnetwork

import java.util.UUID
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

const val OFF_NETWORK_VIDEO_PORT = 49_004
const val OFF_NETWORK_VIDEO_GROUP_SIGNALLING_PORT = 49_006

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
)

/** Prototype Wi-Fi Direct signalling. Group announcements are modelled on TS 24.281 §9.3. */
class OffNetworkVideoGroupCall(private val groupId: String, private val localUserId: String) {
    var active: OffNetworkVideoGroupSession? = null
        private set
    var nextTimerAtMs: Long? = null
        private set

    private val ended = LinkedHashMap<UUID, Long>()

    fun start(mode: OffNetworkVideoGroupMode, nowMs: Long): ByteArray? {
        expireRemote(nowMs)
        if (active != null) return null
        val session = OffNetworkVideoGroupSession(UUID.randomUUID(), groupId, localUserId, mode)
        val message = GroupVideoMessage(session).encode()
        active = session
        nextTimerAtMs = nowMs + ANNOUNCE_INTERVAL_MS
        return message
    }

    fun stop(id: UUID, nowMs: Long): ByteArray? {
        val session = active?.takeIf { it.id == id && it.senderId == localUserId } ?: return null
        rememberEnd(session.id, nowMs)
        clear()
        return GroupVideoMessage(session, ended = true).encode()
    }

    fun onTimer(nowMs: Long): ByteArray? {
        val session = active ?: return null
        if (nowMs < checkNotNull(nextTimerAtMs)) return null
        if (session.senderId != localUserId) {
            clear()
            return null
        }
        nextTimerAtMs = nowMs + ANNOUNCE_INTERVAL_MS
        return GroupVideoMessage(session).encode()
    }

    /** Returns an END if a simultaneous start caused the local session to yield. */
    fun receive(bytes: ByteArray, nowMs: Long): ByteArray? {
        val message = GroupVideoMessage.decode(bytes) ?: return null
        val session = message.session
        if (session.groupId != groupId || session.senderId == localUserId) return null
        expireRemote(nowMs)
        ended.entries.removeAll { it.value <= nowMs }
        val current = active
        if (message.ended) {
            if (current?.id == session.id && current != session) return null
            rememberEnd(session.id, nowMs)
            if (current == session) clear()
            return null
        }

        if (session.id in ended) return null
        if (current?.id == session.id && current != session) return null
        // Every phone makes the same choice if two users start at nearly the same time.
        if (current != null && current.id < session.id) return null
        val release = current?.let { stop(it.id, nowMs) }
        active = session
        nextTimerAtMs = nowMs + REMOTE_TIMEOUT_MS
        return release
    }

    private fun expireRemote(nowMs: Long) {
        val session = active ?: return
        if (session.senderId != localUserId && nowMs >= checkNotNull(nextTimerAtMs)) clear()
    }

    private fun clear() {
        active = null
        nextTimerAtMs = null
    }

    private fun rememberEnd(id: UUID, nowMs: Long) {
        ended.entries.removeAll { it.value <= nowMs }
        if (ended.size >= 64 && id !in ended) ended.remove(ended.keys.first())
        ended[id] = nowMs + REMOTE_TIMEOUT_MS
    }

    private companion object {
        const val ANNOUNCE_INTERVAL_MS = 1_000L
        const val REMOTE_TIMEOUT_MS = 4_000L
    }
}

private data class GroupVideoMessage(val session: OffNetworkVideoGroupSession, val ended: Boolean = false) {
    fun encode(): ByteArray = buildJsonObject {
        put("protocol", PROTOCOL)
        put("type", if (ended) "END" else "ANNOUNCE")
        put("session", session.id.toString())
        put("group", session.groupId)
        put("sender", session.senderId)
        put("transport", session.mode.wireName)
        put("video", VIDEO)
        put("port", OFF_NETWORK_VIDEO_PORT)
    }.toString().encodeToByteArray().also {
        require(it.size <= OFF_NETWORK_VIDEO_DATAGRAM_BYTES) { "Group video announcement is too large" }
    }

    companion object {
        private const val PROTOCOL = "openmcx-group-video/1"
        private const val VIDEO = "H264/RTP/96/90000"

        fun decode(bytes: ByteArray): GroupVideoMessage? {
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
            val ended = when (obj.text("type")) {
                "ANNOUNCE" -> false
                "END" -> true
                else -> return null
            }
            val id = obj.text("session")?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: return null
            val group = obj.text("group")?.takeIf { it.isNotBlank() } ?: return null
            val sender = obj.text("sender")?.takeIf { it.isNotBlank() } ?: return null
            val transport = obj.text("transport")
            val mode = OffNetworkVideoGroupMode.entries.firstOrNull { it.wireName == transport } ?: return null
            return GroupVideoMessage(OffNetworkVideoGroupSession(id, group, sender, mode), ended)
        }

        private fun JsonObject.text(name: String): String? =
            (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content
    }
}
