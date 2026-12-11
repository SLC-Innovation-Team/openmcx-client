//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.offnetwork

import java.net.Inet4Address
import java.net.InetAddress
import java.util.UUID

const val OFF_NETWORK_MONP_GROUP = "239.255.24.37"
const val OFF_NETWORK_MONP_PORT = 8_809

/** TS 24.379 §15.1.22 MCVIDEO MESSAGE CARRIER. */
object MonpVideoCarrier {
    private const val TYPE: Byte = 0x16

    fun matches(message: ByteArray): Boolean = message.firstOrNull() == TYPE

    internal fun wrap(payload: ByteArray): ByteArray = (byteArrayOf(TYPE) + payload).also {
        require(it.size <= OFF_NETWORK_VIDEO_DATAGRAM_BYTES) { "Group video signalling datagram is too large" }
    }

    internal fun unwrap(message: ByteArray, innerType: Byte): ByteArray? {
        if (message.size !in 2..OFF_NETWORK_VIDEO_DATAGRAM_BYTES || !matches(message) || message[1] != innerType) {
            return null
        }
        return message.copyOfRange(1, message.size)
    }
}

/** TS 24.281 §17.1.3 basic group announcement. */
object MonpVideoGroupAnnouncement {
    private val videoAnnouncementType = 0x82.toByte()
    private const val TRANSPORT_ATTRIBUTE = "a=x-openmcx-video-transport:"
    private const val SESSION_ATTRIBUTE = "a=x-openmcx-video-session:"
    private const val MEDIA = "m=video $OFF_NETWORK_VIDEO_PORT RTP/AVP 96"
    private const val H264 = "a=rtpmap:96 H264/90000"

    class Received(
        val session: OffNetworkVideoGroupSession,
        val confirmMode: Boolean,
        val coordinatorAddress: Inet4Address?,
        val sdp: String,
    )

    internal fun encode(
        session: OffNetworkVideoGroupSession,
        localIpv4Address: String,
        refreshIntervalMs: Int,
        utcSeconds: Long,
        confirmMode: Boolean = true,
    ): ByteArray {
        val sdp = listOf(
            "v=0",
            "o=- $utcSeconds 1 IN IP4 $localIpv4Address",
            "s=-",
            "c=IN IP4 $OFF_NETWORK_MONP_GROUP",
            "t=0 0",
            TRANSPORT_ATTRIBUTE + session.mode.wireName,
            SESSION_ATTRIBUTE + session.id,
            MEDIA,
            "i=video component of MCVideo",
            H264,
            "a=fmtp:96 packetization-mode=1",
        ).joinToString("\r\n", postfix = "\r\n")
        // The compulsory field layout is shared with the basic MCPTT announcement.
        val announcement = MonpGroupCallAnnouncement(
            callId = session.callId,
            refreshIntervalMs = refreshIntervalMs,
            startTimeSeconds = utcSeconds,
            lastTypeChangeSeconds = utcSeconds,
            groupId = session.groupId,
            sdp = sdp,
            originatingUserId = session.senderId,
            lastTypeChangeUserId = session.senderId,
            confirmMode = confirmMode,
        )
        return MonpVideoCarrier.wrap(announcement.encodeForType(videoAnnouncementType))
    }

    fun decode(message: ByteArray): Received? {
        val payload = MonpVideoCarrier.unwrap(message, videoAnnouncementType) ?: return null
        val announcement = MonpGroupCallAnnouncement.decodeForType(payload, videoAnnouncementType) ?: return null
        val sdp = announcement.sdp.lines()
        if (MEDIA !in sdp || H264 !in sdp) return null
        val sessionId = attribute(sdp, SESSION_ATTRIBUTE)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            ?: return null
        val mode = attribute(sdp, TRANSPORT_ATTRIBUTE)
        val transport = OffNetworkVideoGroupMode.entries.firstOrNull { it.wireName == mode } ?: return null
        val session = OffNetworkVideoGroupSession(sessionId, announcement.groupId, announcement.originatingUserId, transport)
        if (announcement.callId != session.callId) return null
        // The initiator already advertises its address in the prototype SDP origin.
        val coordinator = if (transport == OffNetworkVideoGroupMode.DIRECT) {
            val origin = attribute(sdp, "o=")?.split(' ') ?: return null
            if (origin.size != 6 || origin[3] != "IN" || origin[4] != "IP4") return null
            coordinatorAddress(origin[5]) ?: return null
        } else null
        return Received(session, announcement.confirmMode, coordinator, announcement.sdp)
    }

    internal fun coordinatorAddress(text: String): Inet4Address? {
        val octets = text.split('.')
        if (octets.size != 4) return null
        val bytes = ByteArray(4)
        for ((index, octet) in octets.withIndex()) {
            val value = octet.toIntOrNull()?.takeIf { it in 0..255 && it.toString() == octet } ?: return null
            bytes[index] = value.toByte()
        }
        val address = InetAddress.getByAddress(bytes) as Inet4Address
        return address.takeUnless { it.isAnyLocalAddress || it.isMulticastAddress || text == "255.255.255.255" }
    }

    private fun attribute(lines: List<String>, prefix: String): String? =
        lines.singleOrNull { it.startsWith(prefix) }?.removePrefix(prefix)
}
