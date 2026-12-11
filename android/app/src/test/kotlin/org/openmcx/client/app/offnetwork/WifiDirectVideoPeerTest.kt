//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.app.offnetwork

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.openmcx.client.media.RtpPacket
import org.openmcx.client.offnetwork.OFF_NETWORK_VIDEO_DATAGRAM_BYTES

class WifiDirectVideoPeerTest {
    @Before fun onLinux() {
        assumeTrue(System.getProperty("os.name").orEmpty().startsWith("Linux"))
    }

    @Test
    fun ownerSendsAndRestartsWhileClientWatches() = runBlocking {
        sendAndRestart(ownerSends = true)
    }

    @Test
    fun clientSendsAndRestartsWhileOwnerWatches() = runBlocking {
        sendAndRestart(ownerSends = false)
    }

    @Test
    fun groupOwnerSendsToTwoClientsAndAcceptsALateWatcher() = runBlocking {
        val ownerIp = InetAddress.getByName("127.0.0.1") as Inet4Address
        val clientA = InetAddress.getByName("127.0.0.2") as Inet4Address
        val clientB = InetAddress.getByName("127.0.0.3") as Inet4Address
        val port = DatagramSocket(InetSocketAddress(ownerIp, 0)).use { it.localPort }
        val picture = RtpPacket(96, 7, 42L, 10L, byteArrayOf(0x65), marker = true).encode()
        val receivedA = Channel<ByteArray>(Channel.CONFLATED)
        val receivedB = Channel<ByteArray>(Channel.CONFLATED)
        val sending = launch(Dispatchers.IO) {
            WifiDirectVideoPeer(ownerIp, groupOwner = null, port = port)
                .open(sending = true, multiUnicast = this).use { channel ->
                    while (isActive) {
                        channel.send(picture)
                        delay(25)
                    }
                }
        }
        val watcherA = watch(clientA, ownerIp, port, receivedA)
        try {
            assertArrayEquals(picture, withTimeout(3_000) { receivedA.receive() })
            val watcherB = watch(clientB, ownerIp, port, receivedB)
            try {
                assertArrayEquals(picture, withTimeout(3_000) { receivedB.receive() })
                // The original subscriptions would have expired by now without continuous refresh.
                delay(3_200)
                receivedA.tryReceive()
                receivedB.tryReceive()
                assertArrayEquals(picture, withTimeout(3_000) { receivedA.receive() })
                assertArrayEquals(picture, withTimeout(3_000) { receivedB.receive() })
            } finally {
                watcherB.cancelAndJoin()
            }
        } finally {
            watcherA.cancelAndJoin()
            sending.cancelAndJoin()
            receivedA.close()
            receivedB.close()
        }
    }

    @Test
    fun clientSendsThroughGroupOwnerAndRelayContinuesWhileLocalDecoderWaits() = runBlocking {
        val ownerIp = InetAddress.getByName("127.0.0.1") as Inet4Address
        val clientA = InetAddress.getByName("127.0.0.2") as Inet4Address
        val clientB = InetAddress.getByName("127.0.0.3") as Inet4Address
        val port = DatagramSocket(InetSocketAddress(ownerIp, 0)).use { it.localPort }
        val first = RtpPacket(96, 7, 42L, 10L, byteArrayOf(0x65), marker = true).encode()
        val second = RtpPacket(96, 8, 84L, 10L, byteArrayOf(0x41), marker = true).encode()
        val releaseDecoder = CompletableDeferred<Unit>()
        val receivedOwner = Channel<ByteArray>(Channel.UNLIMITED)
        val receivedClient = Channel<ByteArray>(Channel.UNLIMITED)
        val relay = launch(Dispatchers.IO) {
            WifiDirectVideoPeer(ownerIp, groupOwner = null, port = port)
                .open(sending = false, multiUnicast = this).use { channel ->
                    channel.receive { bytes ->
                        receivedOwner.send(bytes)
                        releaseDecoder.await()
                    }
                }
        }
        val client = watch(clientB, ownerIp, port, receivedClient)
        try {
            withTimeout(5_000) {
                withContext(Dispatchers.IO) {
                    WifiDirectVideoPeer(clientA, ownerIp, port).open(sending = true, multiUnicast = this)
                        .use { sender ->
                            val sendingFirst = launch {
                                while (isActive) {
                                    sender.send(first)
                                    delay(25)
                                }
                            }
                            try {
                                assertArrayEquals(first, receivedOwner.receive())
                                assertArrayEquals(first, receivedClient.receive())
                            } finally {
                                sendingFirst.cancelAndJoin()
                            }

                            sender.send(second)
                            var forwarded = receivedClient.receive()
                            while (forwarded.contentEquals(first)) forwarded = receivedClient.receive()
                            assertArrayEquals(second, forwarded)

                            releaseDecoder.complete(Unit)
                            var local = receivedOwner.receive()
                            while (local.contentEquals(first)) local = receivedOwner.receive()
                            assertArrayEquals(second, local)
                        }
                }
            }
        } finally {
            client.cancelAndJoin()
            relay.cancelAndJoin()
            receivedClient.close()
            receivedOwner.close()
        }
    }

    @Test
    fun relayAcceptsAnotherClientAfterTheFirstStreamEnds() = runBlocking {
        groupOwnerAcceptsAnotherClient(direct = false)
    }

    @Test
    fun directDirectoryAcceptsAnotherClientAfterTheFirstStreamEnds() = runBlocking {
        groupOwnerAcceptsAnotherClient(direct = true)
    }

    private suspend fun groupOwnerAcceptsAnotherClient(direct: Boolean) = coroutineScope {
        val ownerIp = InetAddress.getByName("127.0.0.1") as Inet4Address
        val clientA = InetAddress.getByName("127.0.0.2") as Inet4Address
        val clientB = InetAddress.getByName("127.0.0.3") as Inet4Address
        val port = DatagramSocket(InetSocketAddress(ownerIp, 0)).use { it.localPort }
        val received = Channel<ByteArray>(Channel.UNLIMITED)
        val relay = launch(Dispatchers.IO) {
            WifiDirectVideoPeer(ownerIp, groupOwner = null, port = port)
                .open(sending = false, multiUnicast = this, direct = direct).use { channel ->
                    channel.receive { received.send(it) }
                }
        }
        try {
            for ((index, senderIp) in listOf(clientA, clientB).withIndex()) {
                val rtp = RtpPacket(96, 7, 42L, 10L + index, byteArrayOf(0x65), marker = true).encode()
                withTimeout(6_000) {
                    withContext(Dispatchers.IO) {
                        WifiDirectVideoPeer(senderIp, ownerIp, port).open(sending = true, multiUnicast = this, direct = direct)
                            .use { it.send(rtp) }
                    }
                    assertArrayEquals(rtp, received.receive())
                }
            }
        } finally {
            relay.cancelAndJoin()
            received.cancel()
        }
    }

    @Test
    fun directDirectoryRoutesVideoFromTheSendingClientToALateViewer() = runBlocking {
        val ownerIp = InetAddress.getByName("127.0.0.1") as Inet4Address
        val sourceIp = InetAddress.getByName("127.0.0.2") as Inet4Address
        val viewerIp = InetAddress.getByName("127.0.0.3") as Inet4Address
        val port = DatagramSocket(InetSocketAddress(ownerIp, 0)).use { it.localPort }
        val picture = RtpPacket(96, 7, 42L, 10L, byteArrayOf(0x65), marker = true).encode()
        val receivedOwner = Channel<ByteArray>(Channel.CONFLATED)
        val receivedViewer = Channel<ByteArray>(Channel.CONFLATED)
        val owner = watch(ownerIp, null, port, receivedOwner, direct = true)
        val sending = launch(Dispatchers.IO) {
            WifiDirectVideoPeer(sourceIp, ownerIp, port).open(sending = true, multiUnicast = this, direct = true)
                .use { channel ->
                    while (isActive) {
                        channel.send(picture)
                        delay(25)
                    }
                }
        }
        try {
            assertArrayEquals(picture, withTimeout(3_000) { receivedOwner.receive() })
            val viewer = watch(viewerIp, ownerIp, port, receivedViewer, direct = true)
            try {
                assertArrayEquals(picture, withTimeout(3_000) { receivedViewer.receive() })
            } finally {
                viewer.cancelAndJoin()
            }

            // Inspect the UDP source after reopening the viewer's port on a raw socket.
            // A relayed packet would arrive from the Group Owner's address.
            withContext(Dispatchers.IO) {
                DatagramSocket(InetSocketAddress(viewerIp, port)).use { probe ->
                    val watch = "OPENMCX-VIDEO/2 WATCH".encodeToByteArray()
                    probe.send(DatagramPacket(watch, watch.size, ownerIp, port))
                    probe.soTimeout = 2_000
                    val bytes = ByteArray(OFF_NETWORK_VIDEO_DATAGRAM_BYTES + 1)
                    val datagram = DatagramPacket(bytes, bytes.size)
                    repeat(10) {
                        datagram.length = bytes.size
                        probe.receive(datagram)
                        if (picture.contentEquals(bytes.copyOf(datagram.length))) {
                            assertEquals(sourceIp, datagram.address)
                            return@use
                        }
                    }
                    error("No direct RTP packet received")
                }
            }
        } finally {
            sending.cancelAndJoin()
            owner.cancelAndJoin()
            receivedOwner.cancel()
            receivedViewer.cancel()
        }
    }

    private fun CoroutineScope.watch(
        local: Inet4Address,
        owner: Inet4Address?,
        port: Int,
        onPacket: Channel<ByteArray>,
        direct: Boolean = false,
    ) = launch(Dispatchers.IO) {
        WifiDirectVideoPeer(local, owner, port).open(sending = false, multiUnicast = this, direct = direct)
            .use { channel -> channel.receive { onPacket.send(it) } }
    }

    private suspend fun sendAndRestart(ownerSends: Boolean) = coroutineScope {
        val ownerIp = InetAddress.getByName("127.0.0.1") as Inet4Address
        val clientIp = InetAddress.getByName("127.0.0.2") as Inet4Address
        val port = DatagramSocket(InetSocketAddress(ownerIp, 0)).use { it.localPort }
        val owner = WifiDirectVideoPeer(ownerIp, groupOwner = null, port = port)
        val client = WifiDirectVideoPeer(clientIp, groupOwner = ownerIp, port = port)
        val sender = if (ownerSends) owner else client
        val receiver = if (ownerSends) client else owner
        val received = Channel<ByteArray>(Channel.UNLIMITED)
        val watching = launch(Dispatchers.IO) {
            receiver.open(sending = false).use { it.receive { packet -> received.send(packet) } }
        }
        try {
            repeat(2) { start ->
                val rtp = RtpPacket(96, 7, 42L, 10L + start, byteArrayOf(0x65), marker = true).encode()
                withTimeout(3_000) {
                    withContext(Dispatchers.IO) {
                        sender.open(sending = true).use { it.send(rtp) }
                    }
                    assertArrayEquals(rtp, received.receive())
                }
            }
        } finally {
            watching.cancelAndJoin()
            received.cancel()
        }
    }
}
