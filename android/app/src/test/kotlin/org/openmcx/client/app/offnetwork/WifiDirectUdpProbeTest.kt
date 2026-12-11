//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.app.offnetwork

import java.net.Inet4Address
import java.net.InetAddress
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class WifiDirectUdpProbeTest {
    @Test
    fun twoClientAddressesExchangeLegacyAndVideoSizedDatagrams() = runBlocking {
        assumeTrue(System.getProperty("os.name").orEmpty().startsWith("Linux"))
        val clientA = InetAddress.getByName("127.0.0.2") as Inet4Address
        val clientB = InetAddress.getByName("127.0.0.3") as Inet4Address
        val readyA = CompletableDeferred<Unit>()
        val readyB = CompletableDeferred<Unit>()
        val seenA = Channel<Pair<Inet4Address, Int>>(Channel.UNLIMITED)
        val seenB = Channel<Pair<Inet4Address, Int>>(Channel.UNLIMITED)
        val listenA = launch {
            WifiDirectUdpProbe.listen(clientA, { readyA.complete(Unit) }) { peer, bytes ->
                seenA.send(peer to bytes)
            }
        }
        val listenB = launch {
            WifiDirectUdpProbe.listen(clientB, { readyB.complete(Unit) }) { peer, bytes ->
                seenB.send(peer to bytes)
            }
        }
        try {
            withTimeout(5_000) {
                readyA.await()
                readyB.await()
                WifiDirectUdpProbe.roundTrip(clientA, clientB)
                val (source, size) = seenB.receive()
                assertEquals(clientA, source)
                assertTrue(size < WifiDirectUdpProbe.VIDEO_PACKET_BYTES)

                WifiDirectUdpProbe.roundTrip(clientA, clientB, videoSize = true)
                assertEquals(clientA to WifiDirectUdpProbe.VIDEO_PACKET_BYTES, seenB.receive())

                WifiDirectUdpProbe.roundTrip(clientB, clientA, videoSize = true)
                assertEquals(clientB to WifiDirectUdpProbe.VIDEO_PACKET_BYTES, seenA.receive())
            }
        } finally {
            listenA.cancelAndJoin()
            listenB.cancelAndJoin()
            seenA.cancel()
            seenB.cancel()
        }
    }
}
