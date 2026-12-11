//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.app.offnetwork

import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal class OffNetworkSignallingCapture {
    enum class Direction(val flag: Int) { RX(1), TX(2) }

    data class Datagram(
        val direction: Direction,
        val micros: Long,
        val source: InetSocketAddress,
        val destination: InetSocketAddress,
        val payload: ByteArray,
    )

    data class Snapshot(val packets: List<Datagram>, val dropped: Int)

    @Volatile
    var recording = false
        private set
    private val packets = mutableListOf<Datagram>()
    private var bytes = 0
    private var dropped = 0

    @Synchronized
    fun start() {
        packets.clear()
        bytes = 0
        dropped = 0
        recording = true
    }

    @Synchronized
    fun stop(): Snapshot {
        recording = false
        return Snapshot(packets.toList(), dropped)
    }

    @Synchronized
    fun record(direction: Direction, local: SocketAddress?, peer: SocketAddress?, data: ByteArray, length: Int = data.size) {
        if (!recording) return
        if (local !is InetSocketAddress || local.address !is Inet4Address ||
            peer !is InetSocketAddress || peer.address !is Inet4Address || length !in 0..minOf(data.size, 65_507)
        ) return
        if (packets.size >= MAX_DATAGRAMS || bytes + length > MAX_PAYLOAD_BYTES) {
            dropped++
            return
        }
        val source = if (direction == Direction.TX) local else peer
        val destination = if (direction == Direction.TX) peer else local
        packets += Datagram(direction, System.currentTimeMillis() * 1_000, source, destination, data.copyOf(length))
        bytes += length
    }

    private companion object {
        const val MAX_DATAGRAMS = 4096
        const val MAX_PAYLOAD_BYTES = 4 * 1024 * 1024
    }
}

/** PCAPNG 1.0, LINKTYPE_RAW, microsecond units. The IP and UDP headers are reconstructed. */
internal object OffNetworkPcapng {
    fun write(snapshot: OffNetworkSignallingCapture.Snapshot, output: OutputStream) {
        val comment = "OpenMCX application capture. IPv4/UDP headers reconstructed. Dropped: ${snapshot.dropped}."
            .encodeToByteArray()
        val section = block(0x0a0d0d0a, 28 + 4 + padded(comment.size) + 4)
        section.putInt(0x1a2b3c4d).putShort(1).putShort(0).putLong(-1)
        section.putShort(1).putShort(comment.size.toShort()).put(comment)
        section.position(28 + padded(comment.size))
        section.putInt(0)
        output.finish(section)

        val interfaceDescription = block(1, 20)
        interfaceDescription.putShort(101).putShort(0).putInt(65_535)
        output.finish(interfaceDescription)

        for (datagram in snapshot.packets) {
            val packet = ipv4Udp(datagram)
            val enhanced = block(6, 32 + padded(packet.size) + 8 + 4)
            enhanced.putInt(0).putInt((datagram.micros ushr 32).toInt()).putInt(datagram.micros.toInt())
                .putInt(packet.size).putInt(packet.size).put(packet)
            enhanced.position(28 + padded(packet.size))
            enhanced.putShort(2).putShort(4).putInt(datagram.direction.flag).putInt(0)
            output.finish(enhanced)
        }
    }

    private fun ipv4Udp(datagram: OffNetworkSignallingCapture.Datagram): ByteArray {
        val size = 28 + datagram.payload.size
        val packet = ByteBuffer.allocate(size)
        packet.put(0x45).put(0).putShort(size.toShort()).putInt(0).put(64).put(17).putShort(0)
        packet.put(datagram.source.address.address).put(datagram.destination.address.address)
        var sum = (0 until 20 step 2).sumOf { packet.getShort(it).toInt() and 0xffff }
        while (sum ushr 16 != 0) sum = (sum and 0xffff) + (sum ushr 16)
        packet.putShort(10, sum.inv().toShort())
        // A zero UDP checksum is valid for IPv4.
        packet.putShort(datagram.source.port.toShort()).putShort(datagram.destination.port.toShort())
            .putShort((8 + datagram.payload.size).toShort()).putShort(0).put(datagram.payload)
        return packet.array()
    }

    private fun padded(length: Int): Int = (length + 3) and -4

    private fun block(type: Int, size: Int): ByteBuffer =
        ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).putInt(type).putInt(size)

    private fun OutputStream.finish(block: ByteBuffer) {
        block.putInt(block.capacity())
        write(block.array())
    }
}
