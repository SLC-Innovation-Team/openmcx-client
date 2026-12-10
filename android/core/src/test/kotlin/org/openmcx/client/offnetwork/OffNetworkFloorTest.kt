//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.offnetwork

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openmcx.client.mcptt.FloorField
import org.openmcx.client.mcptt.FloorMessage
import org.openmcx.client.mcptt.FloorType
import org.openmcx.client.offnetwork.OffNetworkFloor.State

class OffNetworkFloorTest {
    @Test fun takesTheFloorAfterThreeRequestsAndReturnsThePeerToFreeOnRelease() {
        val alice = OffNetworkFloor(42, "alice-off")
        val bob = OffNetworkFloor(43, "bob-off")
        val request = alice.press(0)!!.onWire()
        assertEquals(FloorType.REQUEST, request.type)
        assertEquals("sip:alice-off@openmcx.invalid", request.field(FloorField.USER_ID)!!.decodeToString())
        assertNull(alice.onTimer(39))
        assertEquals(request, alice.onTimer(40)!!.onWire())
        assertEquals(request, alice.onTimer(80)!!.onWire())
        val taken = alice.onTimer(120)!!.onWire()
        assertEquals(FloorType.TAKEN, taken.type)
        assertEquals(42L, taken.mediaSsrc)
        assertArrayEquals(byteArrayOf(0, 0, 0, 42, 0, 0), taken.field(FloorField.SSRC))
        assertEquals(1, taken.permissionToRequest)
        assertEquals(alice.userId, taken.grantedParty)
        assertTrue(alice.state is State.Held)
        bob.receive(taken, 125)
        assertEquals(alice.userId, (bob.state as State.Busy).holder.userId)

        val release = alice.release(900)!!.onWire()
        assertEquals(FloorType.RELEASE, release.type)
        assertEquals(0, release.floorIndicator)
        bob.receive(release, 905)
        assertEquals(State.Free, alice.state)
        assertEquals(State.Free, bob.state)
    }

    @Test fun holderDeniesAnotherRequesterAndTheRequesterKeepsTheKnownHolder() {
        val alice = OffNetworkFloor(42, "alice-off")
        val bob = OffNetworkFloor(43, "bob-off")
        bob.receive(take(alice), 122)
        val denial = alice.receive(bob.press(200)!!.onWire(), 205)!!.onWire()
        assertEquals(FloorType.DENY, denial.type)
        assertEquals(1, denial.rejectCause)
        assertEquals(bob.userId, denial.field(FloorField.USER_ID)!!.decodeToString())
        bob.receive(denial, 210)
        val busy = bob.state as State.Busy
        assertEquals(alice.userId, busy.holder.userId)
        assertTrue(busy.denied)
        assertNull(bob.onTimer(400))
        assertTrue(alice.state is State.Held)
    }

    @Test fun simultaneousRequestsGiveTheHigherSsrcTimeToTakeTheFloor() {
        val alice = OffNetworkFloor(42, "alice-off")
        val bob = OffNetworkFloor(43, "bob-off")
        val aliceRequest = alice.press(0)!!
        val bobRequest = bob.press(0)!!
        alice.receive(bobRequest, 1)
        bob.receive(aliceRequest, 1)
        assertEquals(41L, alice.nextTimerAtMs)
        assertEquals(40L, bob.nextTimerAtMs)
        alice.receive(bob.onTimer(40)!!, 41)
        alice.receive(bob.onTimer(80)!!, 81)
        alice.receive(bob.onTimer(120)!!, 121)
        assertTrue(bob.state is State.Held)
        assertEquals(FloorType.REQUEST, alice.onTimer(161)?.type)
        assertEquals(FloorType.REQUEST, alice.onTimer(201)?.type)
        assertNull(alice.onTimer(241))
        assertEquals(bob.userId, (alice.state as State.Busy).holder.userId)

        alice.receive(bob.release(260)!!.onWire(), 261)
        assertEquals(State.Free, alice.state)
        bob.receive(take(alice, 270), 391)
        assertTrue(alice.state is State.Held)
        assertEquals(alice.userId, (bob.state as State.Busy).holder.userId)
    }

    @Test fun simultaneousClaimsConvergeWhenOneFloorTakenWasLost() {
        val alice = OffNetworkFloor(42, "alice-off")
        val bob = OffNetworkFloor(43, "bob-off")
        // Lose the Floor Requests in both directions. Each phone first claims the floor locally.
        val aliceTaken = take(alice)
        val bobTaken = take(bob)
        // Bob receives Alice's claim, but Alice misses Bob's first announcement.
        val repeated = bob.receive(aliceTaken, 121)?.onWire()
        assertEquals(bobTaken, repeated)
        assertNull(bob.receive(aliceTaken, 122))
        alice.receive(checkNotNull(repeated), 123)
        assertEquals(bob.userId, (alice.state as State.Busy).holder.userId)
        assertTrue(bob.state is State.Held)
        assertTrue(alice.receiveMedia(43, 124))
        assertFalse(bob.receiveMedia(42, 124))

        alice.receive(bob.release(250)!!.onWire(), 251)
        alice.receive(repeated, 252)
        assertEquals(State.Free, alice.state)
        assertFalse(alice.receiveMedia(43, 253))
    }

    @Test fun matchingRtpResetsC201DuringAPendingRequest() {
        val alice = OffNetworkFloor(42, "alice-off")
        val bob = OffNetworkFloor(43, "bob-off")
        bob.receive(take(alice), 122)
        bob.press(125)
        assertEquals(FloorType.REQUEST, bob.onTimer(165)?.type)
        assertEquals(FloorType.REQUEST, bob.onTimer(205)?.type)
        assertTrue(bob.receiveMedia(42, 206))
        bob.receive(alice.release(212)!!.onWire(), 213)
        assertEquals(FloorType.REQUEST, bob.onTimer(245)?.type)
        assertEquals(FloorType.REQUEST, bob.onTimer(285)?.type)
        assertEquals(FloorType.TAKEN, bob.onTimer(325)?.type)
    }

    @Test fun cancellingPendingRequestPreventsLateFloorTakenAndTimeoutRecoversALostRelease() {
        val alice = OffNetworkFloor(42, "alice-off")
        val bob = OffNetworkFloor(43, "bob-off")
        alice.press(0)
        assertEquals(FloorType.RELEASE, alice.release(10)?.type)
        assertNull(alice.onTimer(120))
        assertEquals(State.Free, alice.state)

        bob.receive(take(alice, 200), 321)
        // Without received RTP or Floor Release, the remote holder expires at T203.
        assertNull(bob.onTimer(4320))
        assertTrue(bob.state is State.Busy)
        bob.onTimer(4321)
        assertEquals(State.Free, bob.state)
        assertEquals(FloorType.RELEASE, alice.onTimer(30_320)?.type)
        assertEquals(State.Free, alice.state)
    }

    @Test fun matchingRtpRestartsT203AndLateMediaCannotUndoRelease() {
        val alice = OffNetworkFloor(42, "alice-off")
        val bob = OffNetworkFloor(43, "bob-off")
        bob.receive(take(alice), 122)
        assertFalse(alice.receiveMedia(43, 150))
        assertFalse(bob.receiveMedia(43, 150))
        assertFalse(bob.receiveMedia(99, 150))
        assertTrue(bob.receiveMedia(42, 3000))
        assertNull(bob.onTimer(4122))
        assertTrue(bob.state is State.Busy)
        bob.receive(alice.release(4200)!!.onWire(), 4201)
        assertFalse(bob.receiveMedia(42, 4240))
        assertEquals(State.Free, bob.state)

        bob.receive(take(alice, 4250), 4372)
        assertTrue(bob.receiveMedia(42, 4373))
        bob.onTimer(8373)
        assertEquals(State.Free, bob.state)
    }

    private fun take(floor: OffNetworkFloor, startMs: Long = 0): FloorMessage {
        floor.press(startMs)
        floor.onTimer(startMs + 40)
        floor.onTimer(startMs + 80)
        return floor.onTimer(startMs + 120)!!.onWire()
    }

    private fun FloorMessage.onWire(): FloorMessage = FloorMessage.decode(encode())
}
