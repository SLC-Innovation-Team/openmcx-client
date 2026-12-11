//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.app.offnetwork

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import org.openmcx.client.offnetwork.OFF_NETWORK_VIDEO_DATAGRAM_BYTES
import org.openmcx.client.offnetwork.OFF_NETWORK_VIDEO_PORT

/** Unicast control socket on the initiator of a direct group video session. */
internal class WifiDirectVideoDirectory(
    val localAddress: Inet4Address,
    private val port: Int = PORT,
    private val mediaPort: Int = OFF_NETWORK_VIDEO_PORT,
    private val trace: OffNetworkVideoSignallingTrace? = null,
    private val capture: OffNetworkSignallingCapture? = null,
) {
    class Route(
        val session: UUID,
        val coordinatorAddress: Inet4Address,
        val directory: WifiDirectVideoDirectory?,
        val authorizedSource: () -> Inet4Address?,
        val port: Int = PORT,
        val trace: OffNetworkVideoSignallingTrace? = null,
        val capture: OffNetworkSignallingCapture? = null,
    ) {
        val watch = header(WATCH, session).array()
        val lookup = header(LOOKUP, session).array()

        fun record(direction: String, message: () -> String) {
            trace?.record(direction, session, message)
        }

        fun peers(packet: DatagramPacket): List<Inet4Address>? {
            if (packet.length !in HEADER_BYTES..OFF_NETWORK_VIDEO_DATAGRAM_BYTES ||
                (packet.length - HEADER_BYTES) % IPV4_BYTES != 0
            ) return null
            val input = ByteBuffer.wrap(packet.data, packet.offset, packet.length)
            if (input.int != PEERS || input.readUuid() != session) return null
            return List(input.remaining() / IPV4_BYTES) {
                InetAddress.getByAddress(ByteArray(IPV4_BYTES).also { input.get(it) }) as Inet4Address
            }
        }
    }

    private class Registrations(val session: UUID) {
        val localWatching = AtomicBoolean()
        val remotes = ConcurrentHashMap<InetSocketAddress, Long>()
    }

    private val registrations = AtomicReference<Registrations?>()

    fun setSession(session: UUID?) {
        registrations.set(session?.let(::Registrations))
    }

    fun setLocalWatching(session: UUID, watching: Boolean) {
        val active = registrations.get()?.takeIf { it.session == session } ?: return
        active.localWatching.set(watching)
        trace?.record("LOCAL", session) { "DIRECTORY_WATCH listening=$watching endpoint=${localAddress.hostAddress}:$mediaPort" }
    }

    fun recipients(session: UUID, sender: InetSocketAddress): List<InetSocketAddress> {
        val active = registrations.get()?.takeIf { it.session == session } ?: return emptyList()
        val now = System.nanoTime()
        return buildList {
            val local = InetSocketAddress(localAddress, mediaPort)
            if (local != sender && active.localWatching.get()) add(local)
            for ((peer, lastSeen) in active.remotes) {
                if (now - lastSeen >= EXPIRY_NANOS) active.remotes.remove(peer, lastSeen)
                else if (peer != sender) add(peer)
            }
        }
    }

    suspend fun serve() {
        DatagramSocket(null).use { socket ->
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(localAddress, port))
            socket.soTimeout = 250
            val packet = DatagramPacket(ByteArray(HEADER_BYTES + 1), HEADER_BYTES + 1)
            while (currentCoroutineContext().isActive) {
                packet.length = packet.data.size
                try {
                    socket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                if (packet.length != HEADER_BYTES || packet.port != mediaPort || packet.address !is Inet4Address ||
                    packet.address == localAddress
                ) continue
                val input = ByteBuffer.wrap(packet.data, packet.offset, packet.length)
                val command = input.int
                val session = input.readUuid()
                val active = registrations.get()?.takeIf { it.session == session } ?: continue
                val peer = packet.socketAddress as InetSocketAddress
                if (capture?.recording == true && (command == WATCH || command == LOOKUP)) {
                    capture.record(
                        OffNetworkSignallingCapture.Direction.RX, socket.localSocketAddress, peer, packet.data, packet.length,
                    )
                }
                when (command) {
                    WATCH -> {
                        active.remotes[peer] = System.nanoTime()
                        trace?.record("RX", session) { "DIRECTORY_WATCH src=$peer dst=${socket.localSocketAddress}" }
                    }
                    LOOKUP -> {
                        trace?.record("RX", session) { "DIRECTORY_LOOKUP src=$peer dst=${socket.localSocketAddress}" }
                        val peers = recipients(session, peer).take(MAX_PEERS)
                        val reply = header(PEERS, session, peers.size * IPV4_BYTES)
                        peers.forEach { reply.put(it.address.address) }
                        socket.send(DatagramPacket(reply.array(), reply.capacity(), peer))
                        if (capture?.recording == true) {
                            capture.record(OffNetworkSignallingCapture.Direction.TX, socket.localSocketAddress, peer, reply.array())
                        }
                        trace?.record("TX", session) {
                            "DIRECTORY_PEERS src=${socket.localSocketAddress} dst=$peer peers=$peers"
                        }
                    }
                }
            }
        }
    }

    companion object {
        private const val PORT = 49_007
        private const val WATCH = 0x4f565731 // OVW1
        private const val LOOKUP = 0x4f564c31 // OVL1
        private const val PEERS = 0x4f565031 // OVP1
        private const val HEADER_BYTES = 20
        private const val IPV4_BYTES = 4
        private const val EXPIRY_NANOS = 3_000_000_000L
        private const val MAX_PEERS = (OFF_NETWORK_VIDEO_DATAGRAM_BYTES - HEADER_BYTES) / IPV4_BYTES

        private fun header(command: Int, session: UUID, extraBytes: Int = 0): ByteBuffer =
            ByteBuffer.allocate(HEADER_BYTES + extraBytes)
                .putInt(command).putLong(session.mostSignificantBits).putLong(session.leastSignificantBits)

        private fun ByteBuffer.readUuid(): UUID = UUID(long, long)
    }
}
