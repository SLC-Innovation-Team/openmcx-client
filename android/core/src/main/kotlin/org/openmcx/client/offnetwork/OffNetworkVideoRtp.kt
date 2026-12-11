//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.offnetwork

import kotlin.random.Random
import org.openmcx.client.mcvideo.H264Depacketizer
import org.openmcx.client.mcvideo.H264Error
import org.openmcx.client.mcvideo.H264Rtp
import org.openmcx.client.media.EncodedPicture
import org.openmcx.client.media.RtpPacket

private const val PAYLOAD_TYPE = 96
private const val RTP_MASK = 0xffffffffL
const val OFF_NETWORK_VIDEO_DATAGRAM_BYTES = 12 + H264Rtp.MAX_PAYLOAD

/** H.264/RTP for the direct video trial. Each camera start gets a new RTP stream. */
class OffNetworkVideoPacketizer(
    private val ssrc: Long = Random.nextInt().toLong() and RTP_MASK,
    private var sequence: Int = Random.nextInt(65536),
    private val timestampBase: Long = Random.nextInt().toLong() and RTP_MASK,
) {
    private var firstUs: Long? = null
    private var lastTicks = -1L

    fun packets(picture: EncodedPicture): List<ByteArray> {
        val nals = picture.nals.filter { it.isNotEmpty() }
        if (nals.isEmpty()) return emptyList()
        val origin = firstUs ?: picture.presentationUs.also { firstUs = it }
        lastTicks = maxOf(lastTicks + 1, (picture.presentationUs - origin) * 90 / 1000)
        val timestamp = (timestampBase + lastTicks) and RTP_MASK
        return H264Rtp.packetize(nals).map { payload ->
            RtpPacket(PAYLOAD_TYPE, sequence, timestamp, ssrc, payload.bytes, payload.marker).encode().also {
                sequence = (sequence + 1) and 0xffff
            }
        }
    }
}

/** Low-latency, single-transmitter receive path. Late packets are not buffered for reordering. */
class OffNetworkVideoDepacketizer {
    class Picture(val encoded: EncodedPicture, val sync: Boolean)

    private val h264 = H264Depacketizer()
    private var ssrc: Long? = null
    private var expected: Int? = null
    private var firstTimestamp = 0L
    private var pictureTimestamp: Long? = null
    private var pictureBytes = 0
    private var awaitingIdr = true

    var missingPackets = 0L
        private set
    var latePackets = 0L
        private set

    fun requireKeyFrame() { awaitingIdr = true }

    fun receive(bytes: ByteArray): Picture? {
        if (bytes.size > OFF_NETWORK_VIDEO_DATAGRAM_BYTES) return null
        val packet = RtpPacket.parse(bytes) ?: return null
        if (packet.payloadType != PAYLOAD_TYPE) return null
        if (packet.ssrc != ssrc) {
            ssrc = packet.ssrc
            expected = null
            firstTimestamp = packet.timestamp
            pictureTimestamp = null
            h264.reset()
            requireKeyFrame()
        }
        val gap = expected?.let { (packet.sequence - it) and 0xffff } ?: 0
        if (gap >= 0x8000) {
            latePackets++
            return null
        }
        expected = (packet.sequence + 1) and 0xffff
        if (gap > 0) {
            missingPackets += gap
            requireKeyFrame()
        }

        if (packet.timestamp != pictureTimestamp) {
            pictureTimestamp = packet.timestamp
            pictureBytes = 0
        }
        pictureBytes += packet.payload.size
        // Bound memory if a malformed stream never sets the marker or changes timestamp.
        if (pictureBytes > MAX_PICTURE_BYTES) {
            pictureBytes = MAX_PICTURE_BYTES + 1
            h264.reset()
            requireKeyFrame()
            return null
        }
        val lostBefore = h264.lost
        val units = try {
            h264.push(packet.sequence, packet.timestamp, packet.marker, packet.payload)
        } catch (_: H264Error) {
            pictureBytes = MAX_PICTURE_BYTES + 1
            h264.reset()
            requireKeyFrame()
            return null
        }
        if (lostBefore != h264.lost) requireKeyFrame()
        val nals = units.firstOrNull() ?: return null
        val sync = awaitingIdr
        if (sync) {
            val types = nals.map(H264Rtp::nalType)
            if (5 !in types || 7 !in types || 8 !in types) return null
        }
        awaitingIdr = false
        val ticks = (packet.timestamp - firstTimestamp) and RTP_MASK
        return Picture(EncodedPicture(nals, ticks * 1000 / 90), sync)
    }

    private companion object {
        const val MAX_PICTURE_BYTES = 512 * 1024
    }
}
