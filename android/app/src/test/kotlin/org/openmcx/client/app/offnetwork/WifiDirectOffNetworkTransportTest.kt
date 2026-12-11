//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.app.offnetwork

import android.net.wifi.WifiManager
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.openmcx.client.offnetwork.OFF_NETWORK_MONP_PORT
import org.openmcx.client.offnetwork.OFF_NETWORK_VIDEO_GROUP_END_PORT
import org.openmcx.client.offnetwork.OFF_NETWORK_VIDEO_PORT

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WifiDirectOffNetworkTransportTest {
    private val local = InetAddress.getByName("127.0.0.1")
    private val group = InetAddress.getByName("239.255.24.37") as Inet4Address

    @Before fun onLinux() {
        // The socket tests use Linux IPv4 multicast on loopback.
        assumeTrue(System.getProperty("os.name").orEmpty().startsWith("Linux"))
    }

    @Test fun closesEachChannelIndependentlyAndReleasesTheLockOnOpenFailure() {
        val context = RuntimeEnvironment.getApplication()
        val wifi = shadowOf(checkNotNull(context.getSystemService(WifiManager::class.java)))
        val transport = transport()
        assertEquals(local.hostAddress, transport.localIpv4Address)
        val initialLocks = wifi.activeLockCount

        transport.openGroup(group, freePort()).use {
            transport.openGroup(group, freePort()).use { media ->
                assertEquals(initialLocks + 2, wifi.activeLockCount)
                media.close()
                assertEquals(initialLocks + 1, wifi.activeLockCount)
            }
            assertEquals(initialLocks + 1, wifi.activeLockCount)
            DatagramSocket(InetSocketAddress(group, 0)).use { occupied ->
                assertThrows(IOException::class.java) { transport.openGroup(group, occupied.localPort) }
            }
            assertEquals(initialLocks + 1, wifi.activeLockCount)
        }
        assertEquals(initialLocks, wifi.activeLockCount)
    }

    @Test fun deliversPeerDatagramsAndDiscardsOwnMulticast() = runBlocking {
        val port = freePort()
        val network = NetworkInterface.getByInetAddress(local)
        val localPayload = byteArrayOf(1, 2, 3)
        val peerPayload = byteArrayOf(4, 5, 6)
        transport().openGroup(group, port).use { endpoint ->
            val packets = Channel<ByteArray>(Channel.UNLIMITED)
            val receiver = launch(Dispatchers.IO) { endpoint.receive { packets.send(it) } }
            try {
                MulticastSocket(null).use { monitor ->
                    monitor.reuseAddress = true
                    val destination = InetSocketAddress(group, port)
                    monitor.bind(destination)
                    monitor.joinGroup(destination, network)
                    monitor.soTimeout = 3000
                    endpoint.send(localPayload)
                    val packet = DatagramPacket(ByteArray(32), 32)
                    monitor.receive(packet)
                    assertArrayEquals(localPayload, packet.data.copyOf(packet.length))
                }
                val peer = InetAddress.getByName("127.0.0.2")
                MulticastSocket(InetSocketAddress(peer, 0)).use { sender ->
                    sender.networkInterface = network
                    sender.send(DatagramPacket(peerPayload, peerPayload.size, group, port))
                }
                assertArrayEquals(peerPayload, withTimeout(3000) { packets.receive() })
                assertNull(withTimeoutOrNull(300) { packets.receive() })
            } finally {
                receiver.cancelAndJoin()
                packets.cancel()
            }
        }
    }

    @Test fun captureKeepsMulticastVideoSignallingAndItsRealSourcePort() = runBlocking {
        val capture = OffNetworkSignallingCapture().also { it.start() }
        val transport = transport(capture)
        val announce = byteArrayOf(0x16, 0x82.toByte(), 0, 0x33)
        val accept = byteArrayOf(0x16, 0x83.toByte(), 0, 0x33)
        val floor = "OMF1".encodeToByteArray()
        val destination = InetSocketAddress(group, OFF_NETWORK_MONP_PORT)
        val network = NetworkInterface.getByInetAddress(local)
        val peer = InetAddress.getByName("127.0.0.2")
        val (sourcePort, peerPort) = transport.openGroup(group, OFF_NETWORK_MONP_PORT).use { endpoint ->
            val sentFromPort = MulticastSocket(null).use { monitor ->
                monitor.reuseAddress = true
                monitor.bind(destination)
                monitor.joinGroup(destination, network)
                monitor.soTimeout = 3000
                endpoint.send(announce)
                val packet = DatagramPacket(ByteArray(32), 32)
                monitor.receive(packet)
                assertArrayEquals(announce, packet.data.copyOf(packet.length))
                packet.port
            }
            endpoint.send(byteArrayOf(0x01))
            val packets = Channel<ByteArray>(Channel.UNLIMITED)
            val receiver = launch(Dispatchers.IO) { endpoint.receive { packets.send(it) } }
            try {
                val receivedFromPort = MulticastSocket(InetSocketAddress(peer, 0)).use { sender ->
                    sender.networkInterface = network
                    sender.send(DatagramPacket(accept, accept.size, destination))
                    sender.localPort
                }
                assertArrayEquals(accept, withTimeout(3_000) { packets.receive() })
                sentFromPort to receivedFromPort
            } finally {
                receiver.cancelAndJoin()
            }
        }
        transport.openGroup(group, OFF_NETWORK_VIDEO_GROUP_END_PORT).use { it.send(floor) }
        transport.openGroup(group, OFF_NETWORK_VIDEO_PORT).use { it.send(byteArrayOf(0x80.toByte())) }

        val packets = capture.stop().packets
        assertEquals(3, packets.size)
        assertArrayEquals(announce, packets[0].payload)
        assertEquals(InetSocketAddress(local, sourcePort), packets[0].source)
        assertEquals(destination, packets[0].destination)
        assertEquals(OffNetworkSignallingCapture.Direction.TX, packets[0].direction)
        assertArrayEquals(accept, packets[1].payload)
        assertEquals(InetSocketAddress(peer, peerPort), packets[1].source)
        assertEquals(destination, packets[1].destination)
        assertEquals(OffNetworkSignallingCapture.Direction.RX, packets[1].direction)
        assertArrayEquals(floor, packets[2].payload)
        assertEquals(OFF_NETWORK_VIDEO_GROUP_END_PORT, packets[2].destination.port)
    }

    private fun transport(capture: OffNetworkSignallingCapture? = null) = WifiDirectOffNetworkTransport(
        RuntimeEnvironment.getApplication(), NetworkInterface.getByInetAddress(local).name, capture,
    )

    private fun freePort(): Int = DatagramSocket(0).use { it.localPort }
}
