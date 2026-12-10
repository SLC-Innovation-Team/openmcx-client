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

/** A transport diagnostic. The request and reply carry only a probe identifier. */
internal object WifiDirectUdpProbe {
    const val PORT = 43842
    private const val PROBE_TIMEOUT_MS = 3000
    private const val LISTEN_TIMEOUT_MS = 250
    private const val MAX_PACKET_BYTES = 128
    private val requestPattern = Regex("OPENMCX-UDP/1 PING ([0-9a-f]{32})")

    suspend fun listen(
        address: Inet4Address,
        onListening: suspend () -> Unit,
        onReply: suspend (Inet4Address) -> Unit,
    ) = withContext(Dispatchers.IO) {
        DatagramSocket(InetSocketAddress(address, PORT)).use { socket ->
            socket.soTimeout = LISTEN_TIMEOUT_MS
            onListening()
            val incoming = DatagramPacket(ByteArray(MAX_PACKET_BYTES), MAX_PACKET_BYTES)
            while (isActive) {
                incoming.length = MAX_PACKET_BYTES
                try {
                    socket.receive(incoming)
                } catch (_: SocketTimeoutException) {
                    // Bound the time until a closed screen or released group stops this listener.
                    continue
                }
                val peer = incoming.address as? Inet4Address ?: continue
                val request = requestPattern.matchEntire(incoming.data.decodeToString(0, incoming.length))
                    ?: continue
                val reply = "OPENMCX-UDP/1 PONG ${request.groupValues[1]}".encodeToByteArray()
                socket.send(DatagramPacket(reply, reply.size, peer, incoming.port))
                onReply(peer)
            }
        }
    }

    suspend fun roundTrip(address: Inet4Address, owner: Inet4Address): Long = withContext(Dispatchers.IO) {
        val probeId = UUID.randomUUID().toString().replace("-", "")
        val request = "OPENMCX-UDP/1 PING $probeId".encodeToByteArray()
        val expectedReply = "OPENMCX-UDP/1 PONG $probeId"
        DatagramSocket(InetSocketAddress(address, 0)).use { socket ->
            socket.connect(owner, PORT)
            socket.soTimeout = PROBE_TIMEOUT_MS
            val startedAt = System.nanoTime()
            socket.send(DatagramPacket(request, request.size, owner, PORT))
            val incoming = DatagramPacket(ByteArray(MAX_PACKET_BYTES), MAX_PACKET_BYTES)
            socket.receive(incoming)
            if (incoming.data.decodeToString(0, incoming.length) != expectedReply) {
                throw IOException("Unexpected UDP reply")
            }
            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
        }
    }
}
