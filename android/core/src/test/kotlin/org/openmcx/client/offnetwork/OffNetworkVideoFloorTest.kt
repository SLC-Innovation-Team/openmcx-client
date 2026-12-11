//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.offnetwork

import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OffNetworkVideoFloorTest {
    private val session = UUID.randomUUID()
    private val ownerIp = "192.168.49.1"
    private val aliceIp = "192.168.49.2"
    private val bobIp = "192.168.49.3"
    private val owner = OffNetworkVideoFloor(session, "owner", ownerIp, ownerIp)
    private val alice = OffNetworkVideoFloor(session, "alice", aliceIp, ownerIp)
    private val bob = OffNetworkVideoFloor(session, "bob", bobIp, ownerIp)

    @Test
    fun competingRequestsGrantOneSenderAndReleaseLetsTheOtherTakeOver() {
        val first = checkNotNull(alice.request(100))
        val competing = checkNotNull(bob.request(100))
        assertTrue(alice.snapshot(100).requesting)
        assertEquals(0L, alice.snapshot(100).transmitUntilMs)

        val granted = checkNotNull(owner.receive(first, aliceIp, 200))
        val denied = checkNotNull(owner.receive(competing, bobIp, 201))
        alice.receive(granted, ownerIp, 210)
        bob.receive(denied, ownerIp, 211)
        assertTrue(alice.snapshot(211).transmitUntilMs > 211)
        assertFalse(bob.snapshot(211).requesting)
        assertEquals(0L, bob.snapshot(211).transmitUntilMs)
        assertEquals(aliceIp, bob.snapshot(211).holder?.address)

        val release = checkNotNull(alice.release(220))
        assertEquals(0L, alice.snapshot(220).transmitUntilMs)
        val free = checkNotNull(owner.receive(release, aliceIp, 230))
        owner.receive(competing, bobIp, 231)
        owner.receive(first, aliceIp, 232)
        assertNull(owner.snapshot(232).holder)
        alice.receive(free, ownerIp, 240)
        bob.receive(free, ownerIp, 240)
        bob.receive(denied, ownerIp, 241)
        assertNull(bob.snapshot(241).holder)

        val next = checkNotNull(bob.request(250))
        val transferred = checkNotNull(owner.receive(next, bobIp, 260))
        alice.receive(transferred, ownerIp, 270)
        bob.receive(transferred, ownerIp, 270)
        assertEquals(bobIp, alice.snapshot(270).holder?.address)
        assertEquals(0L, alice.snapshot(270).transmitUntilMs)
        assertTrue(bob.snapshot(270).transmitUntilMs > 270)
    }

    @Test
    fun leasesExpireUsingEachTerminalsClockAndRejectAnExpiredRenewal() {
        val first = checkNotNull(alice.request(100))
        val granted = checkNotNull(owner.receive(first, aliceIp, 8_000))
        alice.receive(granted, ownerIp, 150)
        bob.receive(granted, ownerIp, 250_000)
        val renewal = checkNotNull(alice.onTimer(500))
        val renewed = checkNotNull(owner.receive(renewal, aliceIp, 8_400))
        alice.receive(renewed, ownerIp, 550)
        bob.receive(renewed, ownerIp, 250_400)

        assertEquals(2_100L, alice.snapshot(2_100).transmitUntilMs)
        assertTrue(alice.snapshot(2_100).requesting)
        assertEquals(0L, bob.snapshot(252_200).transmitUntilMs)
        assertNull(bob.snapshot(252_200).holder)
        assertEquals(aliceIp, owner.snapshot(10_899).holder?.address)
        assertNull(owner.snapshot(10_900).holder)
        owner.receive(renewal, aliceIp, 10_901)
        assertNull(owner.snapshot(10_901).holder)
    }

    @Test
    fun onlyConfiguredArbitratorAndMatchingSessionCanGrantMedia() {
        val request = checkNotNull(alice.request(100))
        val granted = checkNotNull(owner.receive(request, aliceIp, 200))
        alice.receive(granted, bobIp, 220)
        assertNull(alice.snapshot(220).holder)
        assertEquals(0L, alice.snapshot(220).transmitUntilMs)

        val foreign = OffNetworkVideoFloor(UUID.randomUUID(), "owner", ownerIp, ownerIp)
        alice.receive(checkNotNull(foreign.request(225)), ownerIp, 230)
        assertNull(alice.snapshot(230).holder)
        assertNull(owner.receive(request.copyOf(request.size - 1), aliceIp, 235))
        alice.receive(granted, ownerIp, 240)
        assertEquals(aliceIp, alice.snapshot(240).holder?.address)
        assertTrue(alice.snapshot(240).transmitUntilMs > 240)
    }

    @Test
    fun theArbitratorCanTakeAndReleaseTheFloorLocally() {
        val granted = checkNotNull(owner.request(100))
        assertTrue(owner.snapshot(100).transmitUntilMs > 100)
        alice.receive(granted, ownerIp, 110)
        assertEquals(ownerIp, alice.snapshot(110).holder?.address)

        val free = checkNotNull(owner.release(120))
        assertNull(owner.snapshot(120).holder)
        assertEquals(0L, owner.snapshot(120).transmitUntilMs)
        alice.receive(free, ownerIp, 130)
        assertNull(alice.snapshot(130).holder)
    }
}
