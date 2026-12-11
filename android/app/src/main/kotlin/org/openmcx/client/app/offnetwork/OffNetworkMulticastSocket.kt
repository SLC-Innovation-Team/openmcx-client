//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.app.offnetwork

import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

/** A UDP multicast endpoint on the selected Wi-Fi Direct interface. */
internal class OffNetworkMulticastSocket(
    network: NetworkInterface,
    address: InetAddress,
    port: Int,
) : OffNetworkGroupDatagramChannel {
    private val ownAddresses = network.inetAddresses.toList().toSet()
    private val destination = InetSocketAddress(address, port)
    private val socket = MulticastSocket(null).also { multicast ->
        try {
            multicast.reuseAddress = true
            multicast.bind(destination)
            multicast.joinGroup(destination, network)
            multicast.soTimeout = 250
        } catch (error: Exception) {
            multicast.close()
            throw error
        }
    }
    // Keep an interface-bound sender for the session, including 50 packets/s during RTP speech.
    private val sender = try {
        MulticastSocket().also {
            try {
                it.networkInterface = network
                it.timeToLive = 255
            } catch (error: Exception) {
                it.close()
                throw error
            }
        }
    } catch (error: Exception) {
        socket.close()
        throw error
    }

    override fun send(message: ByteArray) {
        sender.send(DatagramPacket(message, message.size, destination))
    }

    override suspend fun receiveFrom(onMessage: suspend (Inet4Address, ByteArray) -> Unit) {
        val packet = DatagramPacket(ByteArray(MAX_DATAGRAM_BYTES), MAX_DATAGRAM_BYTES)
        while (currentCoroutineContext().isActive) {
            packet.length = MAX_DATAGRAM_BYTES
            try {
                socket.receive(packet)
            } catch (_: SocketTimeoutException) {
                // Observe coroutine cancellation even when the group is idle.
                continue
            }
            val source = packet.address as? Inet4Address ?: continue
            if (source !in ownAddresses) onMessage(source, packet.data.copyOf(packet.length))
        }
    }

    override fun close() {
        sender.close()
        socket.close()
    }

    companion object {
        private const val MAX_DATAGRAM_BYTES = 65507 // Maximum UDP payload for IPv4 without IP options.
    }
}
