//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.offnetwork

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.UUID

/** Single-arbitrator prototype control. The caller chooses the arbiter independently of the link. */
class OffNetworkVideoFloor(
    private val session: UUID,
    private val localUser: String,
    private val localAddress: String,
    private val arbitratorAddress: String,
) {
    data class Holder(val token: UUID, val user: String, val address: String)
    data class Snapshot(
        val holder: Holder?,
        val requesting: Boolean,
        val sourceUntilMs: Long,
        val transmitUntilMs: Long,
    )

    private val isArbitrator = localAddress == arbitratorAddress
    private var requested: UUID? = null
    private var requestedAtMs = 0L
    private var holder: Holder? = null
    private var lastRenewalMs = 0L
    private var authorityExpiresAtMs = 0L
    private var receivedStateAtMs = 0L
    private var revision = -1L
    private val retired = LinkedHashSet<UUID>()

    fun snapshot(nowMs: Long): Snapshot {
        val sourceUntilMs = if (isArbitrator) authorityExpiresAtMs else receivedStateAtMs + OBSERVER_LEASE_MS
        val current = holder?.takeIf { nowMs < sourceUntilMs }
        val transmission = if (current != null && current.token == requested &&
            current.user == localUser && current.address == localAddress
        ) minOf(lastRenewalMs + TRANSMITTER_LEASE_MS, sourceUntilMs) else 0L
        return Snapshot(current, requested != null && transmission <= nowMs, sourceUntilMs, transmission)
    }

    fun request(nowMs: Long): ByteArray? {
        if (requested != null || snapshot(nowMs).holder != null) return null
        requested = UUID.randomUUID()
        requestedAtMs = nowMs
        return sendRequest(nowMs)
    }

    fun release(nowMs: Long): ByteArray? {
        val token = requested ?: return null
        requested = null
        val release = Message.Release(token)
        return if (isArbitrator) handleRelease(release, localAddress, nowMs) else encode(release)
    }

    fun onTimer(nowMs: Long): ByteArray? {
        if (isArbitrator) expireGrant(nowMs)
        val current = snapshot(nowMs)
        if (requested != null && current.transmitUntilMs <= nowMs &&
            (current.holder != null && current.holder.token != requested || nowMs - requestedAtMs >= REQUEST_TIMEOUT_MS)
        ) {
            return release(nowMs)
        }
        if (requested != null) return sendRequest(nowMs)
        return if (isArbitrator) broadcastState(nowMs) else null
    }

    fun receive(bytes: ByteArray, source: String, nowMs: Long): ByteArray? {
        val message = decode(bytes) ?: return null
        return when (message) {
            is Message.Request -> if (isArbitrator) handleRequest(message, source, nowMs) else null
            is Message.Release -> if (isArbitrator) handleRelease(message, source, nowMs) else null
            is Message.State -> {
                if (!isArbitrator && source == arbitratorAddress && message.revision > revision) {
                    revision = message.revision
                    holder = message.holder
                    lastRenewalMs = message.renewalMs
                    receivedStateAtMs = nowMs
                    // A request denied by the current grant requires another press.
                    if (holder != null && holder?.token != requested) requested = null
                    if (holder?.token == requested && requested != null) requestedAtMs = nowMs
                }
                null
            }
        }
    }

    fun describe(bytes: ByteArray): String? = when (val message = decode(bytes)) {
        is Message.Request -> "FLOOR_REQUEST token=${message.token} renewalMs=${message.renewalMs}"
        is Message.Release -> "FLOOR_RELEASE token=${message.token}"
        is Message.State -> "FLOOR_STATE revision=${message.revision}" +
            " holder=${message.holder?.address ?: "-"} token=${message.holder?.token ?: "-"}"
        null -> null
    }

    private fun sendRequest(nowMs: Long): ByteArray {
        val request = Message.Request(checkNotNull(requested), localUser, nowMs)
        return if (isArbitrator) handleRequest(request, localAddress, nowMs) else encode(request)
    }

    private fun handleRequest(message: Message.Request, source: String, nowMs: Long): ByteArray {
        // A renewal arriving after expiry cannot revive a previous grant.
        expireGrant(nowMs)
        val current = holder
        val candidate = Holder(message.token, message.user, source)
        if (current != null && current.token != message.token) retire(message.token)
        if (message.token !in retired && (current == null || current == candidate && message.renewalMs > lastRenewalMs)
        ) {
            holder = candidate
            lastRenewalMs = message.renewalMs
            authorityExpiresAtMs = nowMs + ARBITRATOR_LEASE_MS
            if (source == localAddress && requested == message.token) requestedAtMs = nowMs
        }
        return broadcastState(nowMs)
    }

    private fun handleRelease(message: Message.Release, source: String, nowMs: Long): ByteArray {
        expireGrant(nowMs)
        val current = holder
        if (current?.token != message.token || current.address == source) {
            retire(message.token)
            if (current?.token == message.token) holder = null
        }
        return broadcastState(nowMs)
    }

    private fun expireGrant(nowMs: Long) {
        val current = holder ?: return
        if (nowMs >= authorityExpiresAtMs) {
            retire(current.token)
            holder = null
        }
    }

    private fun retire(token: UUID) {
        if (retired.size >= 64 && token !in retired) retired.remove(retired.first())
        retired += token
    }

    private fun broadcastState(nowMs: Long): ByteArray {
        revision = maxOf(nowMs, revision + 1)
        return encode(Message.State(revision, holder, lastRenewalMs))
    }

    private sealed interface Message {
        data class Request(val token: UUID, val user: String, val renewalMs: Long) : Message
        data class Release(val token: UUID) : Message
        data class State(val revision: Long, val holder: Holder?, val renewalMs: Long) : Message
    }

    private fun encode(message: Message): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeInt(MAGIC)
            out.writeUuid(session)
            when (message) {
                is Message.Request -> {
                    out.writeByte(REQUEST)
                    out.writeUuid(message.token)
                    out.writeUTF(message.user)
                    out.writeLong(message.renewalMs)
                }
                is Message.Release -> {
                    out.writeByte(RELEASE)
                    out.writeUuid(message.token)
                }
                is Message.State -> {
                    out.writeByte(STATE)
                    out.writeLong(message.revision)
                    out.writeBoolean(message.holder != null)
                    message.holder?.let { active ->
                        out.writeUuid(active.token)
                        out.writeUTF(active.user)
                        out.writeUTF(active.address)
                        out.writeLong(message.renewalMs)
                    }
                }
            }
        }
        return bytes.toByteArray()
    }

    private fun decode(bytes: ByteArray): Message? {
        if (bytes.size > OFF_NETWORK_VIDEO_DATAGRAM_BYTES) return null
        return try {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                if (input.readInt() != MAGIC || input.readUuid() != session) return null
                val message = when (input.readUnsignedByte()) {
                    REQUEST -> Message.Request(input.readUuid(), input.readUTF(), input.readLong())
                    RELEASE -> Message.Release(input.readUuid())
                    STATE -> {
                        val revision = input.readLong()
                        if (input.readBoolean()) {
                            val holder = Holder(input.readUuid(), input.readUTF(), input.readUTF())
                            Message.State(revision, holder, input.readLong())
                        } else Message.State(revision, null, 0)
                    }
                    else -> return null
                }
                message.takeIf { input.available() == 0 }
            }
        } catch (_: IOException) {
            null
        }
    }

    companion object {
        const val TICK_MS = 400L
        private const val REQUEST_TIMEOUT_MS = 2_500L
        private const val ARBITRATOR_LEASE_MS = 2_500L
        private const val OBSERVER_LEASE_MS = 1_800L
        // Echo the requesting terminal's monotonic clock, so propagation delay cannot extend its lease.
        private const val TRANSMITTER_LEASE_MS = 1_600L
        private const val MAGIC = 0x4f4d4631 // OMF1
        private const val REQUEST = 1
        private const val RELEASE = 2
        private const val STATE = 3

        fun isFloorMessage(bytes: ByteArray): Boolean =
            bytes.size >= 4 && bytes[0] == 0x4f.toByte() && bytes[1] == 0x4d.toByte() &&
                bytes[2] == 0x46.toByte() && bytes[3] == 0x31.toByte()

        private fun DataOutputStream.writeUuid(id: UUID) {
            writeLong(id.mostSignificantBits)
            writeLong(id.leastSignificantBits)
        }

        private fun DataInputStream.readUuid() = UUID(readLong(), readLong())
    }
}
