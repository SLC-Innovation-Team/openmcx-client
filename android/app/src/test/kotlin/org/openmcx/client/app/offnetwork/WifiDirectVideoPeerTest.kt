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
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.openmcx.client.media.RtpPacket
import org.openmcx.client.offnetwork.OFF_NETWORK_VIDEO_DATAGRAM_BYTES
import org.openmcx.client.offnetwork.OffNetworkVideoFloor
import org.openmcx.client.offnetwork.OffNetworkVideoGroupCall
import org.openmcx.client.offnetwork.OffNetworkVideoGroupMode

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

    @Test
    fun eitherClientCanCoordinateAndExchangeVideoWithTheGroupOwnerApplicationClosed() = runBlocking {
        val ownerIp = InetAddress.getByName("127.0.0.1") as Inet4Address
        val alice = InetAddress.getByName("127.0.0.2") as Inet4Address
        val bob = InetAddress.getByName("127.0.0.3") as Inet4Address
        exchangeDirectGroupVideo(ownerIp, alice, bob)
        exchangeDirectGroupVideo(ownerIp, bob, alice)
    }

    private suspend fun exchangeDirectGroupVideo(
        ownerIp: Inet4Address,
        initiatorIp: Inet4Address,
        participantIp: Inet4Address,
    ) = withContext(Dispatchers.IO) {
        val (port, directoryPort) = videoPorts(initiatorIp)
        val initiatorAddress = checkNotNull(initiatorIp.hostAddress)
        val participantAddress = checkNotNull(participantIp.hostAddress)
        val initiatorCall = OffNetworkVideoGroupCall("team", "initiator", initiatorAddress)
        val participantCall = OffNetworkVideoGroupCall("team", "participant", participantAddress)
        val announcement = checkNotNull(initiatorCall.start(OffNetworkVideoGroupMode.DIRECT, 0, 1_700_000_000))
        participantCall.receive(announcement, 10)
        val session = checkNotNull(initiatorCall.active).id
        val coordinator = checkNotNull(participantCall.coordinatorAddress)
        assertEquals(initiatorIp, coordinator)
        val initiatorLogs = ConcurrentLinkedQueue<String>()
        val participantLogs = ConcurrentLinkedQueue<String>()
        val initiatorTrace = OffNetworkVideoSignallingTrace { initiatorLogs.add(it) }.also { it.configure(true) }
        val participantTrace = OffNetworkVideoSignallingTrace { participantLogs.add(it) }.also { it.configure(true) }
        val initiatorCapture = OffNetworkSignallingCapture().also { it.start() }
        val participantCapture = OffNetworkSignallingCapture().also { it.start() }
        val directory = WifiDirectVideoDirectory(coordinator, directoryPort, port, initiatorTrace, initiatorCapture)
        directory.setSession(session)
        val server = launch { directory.serve() }
        val initiatorFloor = OffNetworkVideoFloor(session, "initiator", initiatorAddress, initiatorAddress)
        val participantFloor = OffNetworkVideoFloor(session, "participant", participantAddress, initiatorAddress)
        val initialGrant = checkNotNull(initiatorFloor.request(20))
        participantFloor.receive(initialGrant, initiatorAddress, 30)
        assertEquals(initiatorAddress, participantFloor.snapshot(31).holder?.address)
        val source = AtomicReference(initiatorIp)
        val initiatorRoute = WifiDirectVideoDirectory.Route(
            session, coordinator, directory, source::get, directoryPort, initiatorTrace, initiatorCapture,
        )
        val participantRoute = WifiDirectVideoDirectory.Route(
            session, coordinator, null, source::get, directoryPort, participantTrace, participantCapture,
        )
        try {
            withTimeout(5_000) {
                val received = Channel<ByteArray>(Channel.CONFLATED)
                val viewer = watch(participantIp, ownerIp, port, received, direct = true, group = participantRoute)
                try {
                    val sender = InetSocketAddress(initiatorIp, port)
                    while (directory.recipients(session, sender).isEmpty()) delay(25)
                    val frame = RtpPacket(96, 7, 42L, 10L, byteArrayOf(0x65), marker = true).encode()
                    WifiDirectVideoPeer(initiatorIp, ownerIp, port, initiatorRoute)
                        .open(sending = true, multiUnicast = this, direct = true).use { it.send(frame) }
                    assertArrayEquals(frame, received.receive())
                } finally {
                    viewer.cancelAndJoin()
                }
            }

            val release = checkNotNull(initiatorFloor.release(50))
            participantFloor.receive(release, initiatorAddress, 60)
            val request = checkNotNull(participantFloor.request(70))
            val grant = checkNotNull(initiatorFloor.receive(request, participantAddress, 80))
            participantFloor.receive(grant, initiatorAddress, 90)
            assertEquals(participantAddress, initiatorFloor.snapshot(91).holder?.address)
            source.set(participantIp)
            withTimeout(5_000) {
                val received = Channel<ByteArray>(Channel.CONFLATED)
                val viewer = watch(initiatorIp, ownerIp, port, received, direct = true, group = initiatorRoute)
                try {
                    val sender = InetSocketAddress(participantIp, port)
                    while (directory.recipients(session, sender).isEmpty()) delay(25)
                    val frame = RtpPacket(96, 7, 42L, 11L, byteArrayOf(0x65), marker = true).encode()
                    WifiDirectVideoPeer(participantIp, ownerIp, port, participantRoute)
                        .open(sending = true, multiUnicast = this, direct = true).use { it.send(frame) }
                    assertArrayEquals(frame, received.receive())
                    assertEquals(session, participantCall.active?.id)
                } finally {
                    viewer.cancelAndJoin()
                }
            }
            assertTrue(participantLogs.any { it.startsWith("TX session=$session DIRECTORY_WATCH") })
            assertTrue(initiatorLogs.any { it.startsWith("RX session=$session DIRECTORY_LOOKUP") })
            assertTrue(participantLogs.any { it.startsWith("RX session=$session DIRECTORY_PEERS") && "$initiatorAddress:$port" in it })
            assertTrue(initiatorLogs.any { it.startsWith("TX session=$session RTP_DESTINATIONS") && "$participantAddress:$port" in it })
            assertTrue(participantLogs.any { it.startsWith("TX session=$session RTP_DESTINATIONS") && "$initiatorAddress:$port" in it })
            val participantPackets = participantCapture.stop().packets
            val initiatorPackets = initiatorCapture.stop().packets
            val lookup = participantPackets.first { it.payload.copyOf(4).decodeToString() == "OVL1" }
            assertEquals(OffNetworkSignallingCapture.Direction.TX, lookup.direction)
            assertEquals(InetSocketAddress(participantIp, port), lookup.source)
            assertEquals(InetSocketAddress(initiatorIp, directoryPort), lookup.destination)
            val receivedLookup = initiatorPackets.first { it.payload.copyOf(4).decodeToString() == "OVL1" }
            assertEquals(OffNetworkSignallingCapture.Direction.RX, receivedLookup.direction)
            assertEquals(lookup.source, receivedLookup.source)
            assertEquals(lookup.destination, receivedLookup.destination)
            assertArrayEquals(lookup.payload, receivedLookup.payload)
            assertTrue((initiatorPackets + participantPackets).all {
                it.source.port == directoryPort || it.destination.port == directoryPort
            })
        } finally {
            server.cancelAndJoin()
        }
    }

    @Test
    fun groupVideoFlowsBetweenClientsBeforeTheOwnerJoinsAndAfterItLeaves() = runBlocking {
        val ownerIp = InetAddress.getByName("127.0.0.1") as Inet4Address
        val senderIp = InetAddress.getByName("127.0.0.2") as Inet4Address
        val viewerIp = InetAddress.getByName("127.0.0.3") as Inet4Address
        val (port, directoryPort) = videoPorts(ownerIp)
        val session = UUID.randomUUID()
        val directory = WifiDirectVideoDirectory(ownerIp, directoryPort, port)
        directory.setSession(session)
        val server = launch(Dispatchers.IO) { directory.serve() }
        val source = AtomicReference(senderIp)
        val clientRoute = WifiDirectVideoDirectory.Route(session, ownerIp, null, source::get, directoryPort)
        val ownerRoute = WifiDirectVideoDirectory.Route(session, ownerIp, directory, source::get, directoryPort)
        val clientPackets = Channel<ByteArray>(Channel.CONFLATED)
        val ownerPackets = Channel<ByteArray>(Channel.CONFLATED)
        val picture = RtpPacket(96, 7, 42L, 10L, byteArrayOf(0x65), marker = true).encode()
        val viewer = watch(viewerIp, ownerIp, port, clientPackets, direct = true, group = clientRoute)
        val sender = launch(Dispatchers.IO) {
            WifiDirectVideoPeer(senderIp, ownerIp, port, clientRoute)
                .open(sending = true, multiUnicast = this, direct = true).use { channel ->
                    while (isActive) {
                        channel.send(picture)
                        delay(25)
                    }
                }
        }
        try {
            withContext(Dispatchers.IO) {
                DatagramSocket(InetSocketAddress(ownerIp, port)).use { probe ->
                    assertArrayEquals(picture, withTimeout(5_000) { clientPackets.receive() })
                    assertNoMedia(probe)
                }
                val owner = watch(ownerIp, null, port, ownerPackets, direct = true, group = ownerRoute)
                try {
                    assertArrayEquals(picture, withTimeout(5_000) { ownerPackets.receive() })
                    assertArrayEquals(picture, withTimeout(5_000) { clientPackets.receive() })
                } finally {
                    owner.cancelAndJoin()
                }
                // Allow the sender to refresh its destinations.
                delay(750)
                DatagramSocket(InetSocketAddress(ownerIp, port)).use { probe ->
                    clientPackets.tryReceive()
                    assertArrayEquals(picture, withTimeout(5_000) { clientPackets.receive() })
                    assertNoMedia(probe)
                }
                sender.cancelAndJoin()
                source.set(ownerIp)
                clientPackets.tryReceive()
                val next = RtpPacket(96, 7, 42L, 11L, byteArrayOf(0x65), marker = true).encode()
                WifiDirectVideoPeer(ownerIp, null, port, ownerRoute)
                    .open(sending = true, multiUnicast = this, direct = true).use { channel ->
                        channel.send(next)
                        assertArrayEquals(next, withTimeout(5_000) { clientPackets.receive() })
                    }
            }
        } finally {
            sender.cancelAndJoin()
            viewer.cancelAndJoin()
            server.cancelAndJoin()
        }
    }

    @Test
    fun directWatchersFollowTheGrantAndRejectThePreviousSenderImmediately() = runBlocking {
        val ownerIp = InetAddress.getByName("127.0.0.1") as Inet4Address
        val firstIp = InetAddress.getByName("127.0.0.2") as Inet4Address
        val nextIp = InetAddress.getByName("127.0.0.3") as Inet4Address
        val viewerIp = InetAddress.getByName("127.0.0.4") as Inet4Address
        val (port, directoryPort) = videoPorts(ownerIp)
        val session = UUID.randomUUID()
        val directory = WifiDirectVideoDirectory(ownerIp, directoryPort, port)
        directory.setSession(session)
        val server = launch(Dispatchers.IO) { directory.serve() }
        val source = AtomicReference(firstIp)
        val clientRoute = WifiDirectVideoDirectory.Route(session, ownerIp, null, source::get, directoryPort)
        val ownerRoute = WifiDirectVideoDirectory.Route(session, ownerIp, directory, source::get, directoryPort)
        val receivedOwner = Channel<ByteArray>(Channel.UNLIMITED)
        val receivedViewer = Channel<ByteArray>(Channel.UNLIMITED)
        val owner = watch(ownerIp, null, port, receivedOwner, direct = true, group = ownerRoute)
        val viewer = watch(viewerIp, ownerIp, port, receivedViewer, direct = true, group = clientRoute)
        val first = RtpPacket(96, 7, 42L, 10L, byteArrayOf(0x65), marker = true).encode()
        val former = RtpPacket(96, 8, 84L, 10L, byteArrayOf(0x41), marker = true).encode()
        val next = RtpPacket(96, 7, 42L, 11L, byteArrayOf(0x65), marker = true).encode()
        try {
            withContext(Dispatchers.IO) {
                withTimeout(5_000) {
                    val sender = InetSocketAddress(firstIp, port)
                    while (directory.recipients(session, sender).size != 2) delay(25)
                    WifiDirectVideoPeer(firstIp, ownerIp, port, clientRoute).open(sending = true, multiUnicast = this, direct = true)
                        .use { it.send(first) }
                    assertArrayEquals(first, receivedOwner.receive())
                }
                source.set(nextIp)
                // The old sender transmits to both viewers after the grant has changed.
                DatagramSocket(InetSocketAddress(firstIp, port)).use { stale ->
                    stale.send(DatagramPacket(former, former.size, ownerIp, port))
                    stale.send(DatagramPacket(former, former.size, viewerIp, port))
                }
                withTimeout(2_500) {
                    WifiDirectVideoPeer(nextIp, ownerIp, port, clientRoute).open(sending = true, multiUnicast = this, direct = true)
                        .use { sender ->
                            // Keep sending while the directory learns the viewer's subscription.
                            val sending = launch {
                                while (isActive) {
                                    sender.send(next)
                                    delay(25)
                                }
                            }
                            try {
                                assertArrayEquals(next, receivedOwner.receive())
                                var packet = receivedViewer.receive()
                                // The first transmission may have reached the viewer before the grant changed.
                                if (packet.contentEquals(first)) packet = receivedViewer.receive()
                                assertArrayEquals(next, packet)
                            } finally {
                                sending.cancelAndJoin()
                            }
                        }
                }
            }
        } finally {
            viewer.cancelAndJoin()
            owner.cancelAndJoin()
            server.cancelAndJoin()
            receivedViewer.cancel()
            receivedOwner.cancel()
        }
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
        group: WifiDirectVideoDirectory.Route? = null,
    ) = launch(Dispatchers.IO) {
        WifiDirectVideoPeer(local, owner, port, group).open(sending = false, multiUnicast = this, direct = direct)
            .use { channel -> channel.receive { onPacket.send(it) } }
    }

    private fun videoPorts(owner: Inet4Address): Pair<Int, Int> =
        DatagramSocket(InetSocketAddress(owner, 0)).use { media ->
            DatagramSocket(InetSocketAddress(owner, 0)).use { directory -> media.localPort to directory.localPort }
        }

    private fun assertNoMedia(probe: DatagramSocket) {
        probe.soTimeout = 750
        val packet = DatagramPacket(ByteArray(OFF_NETWORK_VIDEO_DATAGRAM_BYTES), OFF_NETWORK_VIDEO_DATAGRAM_BYTES)
        val received = try {
            probe.receive(packet)
            packet.socketAddress
        } catch (_: SocketTimeoutException) {
            null
        }
        assertNull("Group Owner outside the call received RTP", received)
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
