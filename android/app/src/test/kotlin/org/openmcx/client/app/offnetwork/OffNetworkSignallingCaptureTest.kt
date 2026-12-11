//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.app.offnetwork

import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openmcx.client.app.offnetwork.OffNetworkSignallingCapture.Direction

class OffNetworkSignallingCaptureTest {
    private val local = InetSocketAddress("192.168.49.2", 53_714)
    private val peer = InetSocketAddress("239.255.24.37", 8809)

    @Test
    fun writesIpv4UdpPayloadAndDirectionInReadablePcapngBlocks() {
        val capture = OffNetworkSignallingCapture()
        val expected = byteArrayOf(0x16, 0x82.toByte(), 0, 0x33, 5)
        val reusable = expected + byteArrayOf(99)
        capture.record(Direction.TX, local, peer, expected)
        assertTrue(capture.stop().packets.isEmpty())
        val beforeRecording = System.currentTimeMillis() * 1_000
        capture.start()
        capture.record(Direction.TX, local, peer, reusable, expected.size)
        reusable.fill(0)
        capture.record(Direction.RX, peer, local, expected)
        val snapshot = capture.stop()
        capture.record(Direction.TX, local, peer, expected)
        assertEquals(2, capture.stop().packets.size)
        val output = ByteArrayOutputStream()
        OffNetworkPcapng.write(snapshot, output)

        val file = ByteBuffer.wrap(output.toByteArray()).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0x0a0d0d0a, file.getInt())
        val sectionLength = file.getInt()
        assertEquals(0x1a2b3c4d, file.getInt())
        assertEquals(sectionLength, file.getInt(sectionLength - 4))
        file.position(sectionLength)
        assertEquals(1, file.getInt())
        assertEquals(20, file.getInt())
        assertEquals(101, file.getShort().toInt())
        file.position(sectionLength + 20)
        for (direction in listOf(Direction.TX, Direction.RX)) {
            val start = file.position()
            assertEquals(6, file.getInt())
            val blockLength = file.getInt()
            assertEquals(0, file.getInt())
            val micros = (file.getInt().toLong() shl 32) or (file.getInt().toLong() and 0xffffffffL)
            assertTrue(micros >= beforeRecording)
            val packetLength = file.getInt()
            assertEquals(packetLength, file.getInt())
            val ip = ByteArray(packetLength).also { file.get(it) }
            val header = ByteBuffer.wrap(ip)
            assertEquals(0x45, ip[0].toInt())
            assertEquals(packetLength, header.getShort(2).toInt())
            assertEquals(17, ip[9].toInt())
            var checksum = (0 until 20 step 2).sumOf { header.getShort(it).toInt() and 0xffff }
            while (checksum ushr 16 != 0) checksum = (checksum and 0xffff) + (checksum ushr 16)
            assertEquals(0xffff, checksum)
            assertArrayEquals(local.address.address, ip.copyOfRange(12, 16))
            assertArrayEquals(peer.address.address, ip.copyOfRange(16, 20))
            assertEquals(local.port, header.getShort(20).toInt() and 0xffff)
            assertEquals(peer.port, header.getShort(22).toInt() and 0xffff)
            assertEquals(8 + expected.size, header.getShort(24).toInt())
            assertArrayEquals(expected, ip.copyOfRange(28, ip.size))
            file.position(start + 28 + ((packetLength + 3) and -4))
            assertEquals(2, file.getShort().toInt())
            assertEquals(4, file.getShort().toInt())
            assertEquals(direction.flag, file.getInt())
            assertEquals(0, file.getInt())
            assertEquals(blockLength, file.getInt())
            assertEquals(start + blockLength, file.position())
        }
        assertEquals(0, file.remaining())
    }

    @Test
    fun boundsMemoryAndKeepsAStoppedSnapshotWhenRecordingRestarts() {
        val capture = OffNetworkSignallingCapture()
        capture.start()
        val payload = ByteArray(1500)
        repeat(4097) { capture.record(Direction.TX, local, peer, payload) }
        val stopped = capture.stop()
        assertTrue(stopped.dropped > 0)
        assertTrue(stopped.packets.sumOf { it.payload.size } <= 4 * 1024 * 1024)
        assertEquals(4097, stopped.packets.size + stopped.dropped)
        capture.start()
        assertTrue(capture.stop().packets.isEmpty())
        assertEquals(4097, stopped.packets.size + stopped.dropped)
    }
}
