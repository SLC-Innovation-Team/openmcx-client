//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.offnetwork

import org.junit.Assert.*
import org.junit.Test
import org.openmcx.client.media.EncodedPicture
import org.openmcx.client.media.RtpPacket

class OffNetworkVideoRtpTest {
    private val idr = listOf(byteArrayOf(0x67, 1), byteArrayOf(0x68, 2), nal(0x65, 3600))
    private val predicted = listOf(nal(0x41, 3600))

    @Test
    fun fragmentsPicturesWithinTheBudgetAndReassemblesAcrossRtpWrap() {
        val sender = OffNetworkVideoPacketizer(ssrc = 7, sequence = 65534, timestampBase = 0xfffffff0L)
        val receiver = OffNetworkVideoDepacketizer()
        val keyPackets = sender.packets(EncodedPicture(idr, 1_000))
        assertEquals(OFF_NETWORK_VIDEO_DATAGRAM_BYTES, keyPackets.maxOf { it.size })
        val headers = keyPackets.map { RtpPacket.parse(it)!! }
        assertEquals(listOf(65534, 65535, 0), headers.take(3).map { it.sequence })
        assertTrue(headers.all { it.ssrc == 7L && it.timestamp == 0xfffffff0L && it.payloadType == 96 })
        assertEquals(listOf(headers.lastIndex), headers.indices.filter { headers[it].marker })
        val start = keyPackets.mapNotNull(receiver::receive).single()
        assertTrue(start.sync)
        idr.zip(start.encoded.nals).forEach { (expected, actual) -> assertArrayEquals(expected, actual) }
        assertEquals(idr.size, start.encoded.nals.size)
        val next = sender.packets(EncodedPicture(predicted, 41_000)).mapNotNull(receiver::receive).single()
        assertFalse(next.sync)
        assertEquals(40_000L, next.encoded.presentationUs)
        assertArrayEquals(predicted.single(), next.encoded.nals.single())
        assertEquals(0L, receiver.missingPackets)
    }

    @Test
    fun dropsDamagedPicturesAndWaitsForIdrAfterLoss() {
        val sender = OffNetworkVideoPacketizer()
        val receiver = OffNetworkVideoDepacketizer()
        assertNotNull(sender.packets(EncodedPicture(idr, 0)).mapNotNull(receiver::receive).single())
        val damaged = sender.packets(EncodedPicture(predicted, 40_000))
        assertTrue(damaged.filterIndexed { index, _ -> index != 1 }.mapNotNull(receiver::receive).isEmpty())
        assertNull(receiver.receive(damaged[1]))
        assertEquals(1L, receiver.missingPackets)
        assertEquals(1L, receiver.latePackets)
        assertTrue(sender.packets(EncodedPicture(predicted, 80_000)).mapNotNull(receiver::receive).isEmpty())
        val recovered = sender.packets(EncodedPicture(idr, 1_000_000)).mapNotNull(receiver::receive).single()
        assertTrue(recovered.sync)
        assertArrayEquals(idr.last(), recovered.encoded.nals.last())
    }

    @Test
    fun waitsForAnIdrWithParameterSetsAtJoinAndWhenTheSenderRestarts() {
        val receiver = OffNetworkVideoDepacketizer()
        val first = OffNetworkVideoPacketizer(ssrc = 1)
        assertTrue(first.packets(EncodedPicture(predicted, 0)).mapNotNull(receiver::receive).isEmpty())
        assertTrue(first.packets(EncodedPicture(listOf(idr.last()), 40_000)).mapNotNull(receiver::receive).isEmpty())
        assertTrue(first.packets(EncodedPicture(idr, 80_000)).mapNotNull(receiver::receive).single().sync)

        val restarted = OffNetworkVideoPacketizer(ssrc = 2)
        assertTrue(restarted.packets(EncodedPicture(predicted, 0)).mapNotNull(receiver::receive).isEmpty())
        assertTrue(restarted.packets(EncodedPicture(idr, 40_000)).mapNotNull(receiver::receive).single().sync)
        assertEquals(0L, receiver.missingPackets)
    }

    private fun nal(header: Int, size: Int) = ByteArray(size) { 0x55 }.also { it[0] = header.toByte() }
}
