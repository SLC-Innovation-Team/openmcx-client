//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.app.offnetwork

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.openmcx.client.offnetwork.OFF_NETWORK_VIDEO_DATAGRAM_BYTES

/** UDP echo diagnostic. Peer probes add padding to match a full video datagram. */
internal object WifiDirectUdpProbe {
    const val PORT = 43842
    private const val PROBE_TIMEOUT_MS = 3000
    private const val LISTEN_TIMEOUT_MS = 250
    const val VIDEO_PACKET_BYTES = OFF_NETWORK_VIDEO_DATAGRAM_BYTES
    private val requestPattern = Regex("OPENMCX-UDP/1 PING ([0-9a-f]{32})([.]*)")

    suspend fun listen(
        address: Inet4Address,
        onListening: suspend () -> Unit,
        onReply: suspend (Inet4Address, Int) -> Unit,
    ) = withContext(Dispatchers.IO) {
        DatagramSocket(InetSocketAddress(address, PORT)).use { socket ->
            socket.soTimeout = LISTEN_TIMEOUT_MS
            onListening()
            val incoming = probePacket()
            while (isActive) {
                incoming.length = incoming.data.size
                try {
                    socket.receive(incoming)
                } catch (_: SocketTimeoutException) {
                    // Bound the time until a closed screen or released group stops this listener.
                    continue
                }
                if (incoming.length > VIDEO_PACKET_BYTES) continue
                val peer = incoming.address as? Inet4Address ?: continue
                val request = requestPattern.matchEntire(incoming.data.decodeToString(0, incoming.length))
                    ?: continue
                val reply = "OPENMCX-UDP/1 PONG ${request.groupValues[1]}${request.groupValues[2]}".encodeToByteArray()
                socket.send(DatagramPacket(reply, reply.size, peer, incoming.port))
                onReply(peer, reply.size)
            }
        }
    }

    suspend fun roundTrip(
        address: Inet4Address,
        peer: Inet4Address,
        videoSize: Boolean = false,
    ): Long = withContext(Dispatchers.IO) {
        val probeId = UUID.randomUUID().toString().replace("-", "")
        val ping = "OPENMCX-UDP/1 PING $probeId"
        val padding = if (videoSize) ".".repeat(VIDEO_PACKET_BYTES - ping.length) else ""
        val request = (ping + padding).encodeToByteArray()
        val expectedReply = "OPENMCX-UDP/1 PONG $probeId$padding"
        DatagramSocket(InetSocketAddress(address, 0)).use { socket ->
            socket.connect(peer, PORT)
            socket.soTimeout = PROBE_TIMEOUT_MS
            val startedAt = System.nanoTime()
            socket.send(DatagramPacket(request, request.size, peer, PORT))
            val incoming = probePacket()
            socket.receive(incoming)
            if (incoming.data.decodeToString(0, incoming.length) != expectedReply) {
                throw IOException("Unexpected UDP reply")
            }
            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
        }
    }

    private fun probePacket(): DatagramPacket {
        // The extra byte lets the listener detect oversized datagrams instead of echoing a truncated request.
        val bytes = ByteArray(VIDEO_PACKET_BYTES + 1)
        return DatagramPacket(bytes, bytes.size)
    }
}
