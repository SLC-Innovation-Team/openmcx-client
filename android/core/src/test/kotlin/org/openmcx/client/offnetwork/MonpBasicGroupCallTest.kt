//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.offnetwork

import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openmcx.client.mcptt.LocalMedia
import org.openmcx.client.mcptt.McpttSdp
import org.openmcx.client.offnetwork.MonpBasicGroupCall.State
import org.openmcx.client.sdp.SessionDescription

class MonpBasicGroupCallTest {
    private val group = "operations".encodeToByteArray()

    @Test fun retransmitsTheProbeUntilTfg1ThenMakesOneAnnouncement() {
        val caller = controller("alice")
        assertArrayEquals(group, MonpGroupCallProbe.decode(caller.start(0, 1000)!!))
        assertNull(caller.onTimer(39, 1000))
        for (elapsed in listOf(40L, 80L, 120L)) {
            assertEquals(elapsed, caller.nextTimerAtMs)
            assertArrayEquals(group, MonpGroupCallProbe.decode(caller.onTimer(elapsed, 1000)!!))
        }
        assertEquals(150L, caller.nextTimerAtMs)
        val announcement = MonpGroupCallAnnouncement.decode(caller.onTimer(150, 1000)!!)!!
        assertEquals("alice", announcement.originatingUserId)
        assertEquals(10_000, announcement.refreshIntervalMs)
        val active = caller.state as State.Active
        assertEquals(announcement, active.announcement)
        assertTrue(active.nextAnnouncementMs - 150 in 6_666L..13_334L)
        assertNull(caller.onTimer(160, 1000))
        assertEquals(announcement, MonpGroupCallAnnouncement.decode(caller.onTimer(active.nextAnnouncementMs, 1010)!!))
    }

    @Test fun matchingAnnouncementStopsProbesAndAProbeToTheActiveCallSchedulesAResponse() {
        val caller = controller("alice")
        val receiver = controller("bob")
        val probe = caller.start(0, 1000)!!
        val firstAnnouncement = caller.onTimer(150, 1000)!!
        receiver.start(151, 1000)
        receiver.receive(firstAnnouncement, 160, 1000)
        val joined = receiver.state as State.Active
        assertEquals((caller.state as State.Active).announcement, joined.announcement)
        assertNull(receiver.onTimer(191, 1000))

        receiver.receive(probe, 300, 1000)
        val responding = receiver.state as State.Active
        assertTrue(responding.probeResponsePending)
        assertTrue(responding.nextAnnouncementMs - 300 in 0L..83L)
        receiver.receive(probe, 301, 1000)
        assertEquals(responding, receiver.state)
        val response = MonpGroupCallAnnouncement.decode(receiver.onTimer(responding.nextAnnouncementMs, 1000)!!)!!
        assertTrue(response.probeResponse)
        assertFalse((receiver.state as State.Active).probeResponsePending)
        assertEquals(joined.announcement.callId, response.callId)
    }

    @Test fun periodicAnnouncementCanJoinLateAndContendingCallsConverge() {
        val alice = controller("alice", seed = 42)
        val bob = controller("bob", seed = 43)
        alice.start(0, 1000)
        bob.start(0, 1000)
        alice.onTimer(150, 1000)
        bob.onTimer(150, 1000)
        val aliceActive = alice.state as State.Active
        val bobActive = bob.state as State.Active
        val alicePeriodic = alice.onTimer(aliceActive.nextAnnouncementMs, 1007)!!
        val bobPeriodic = bob.onTimer(bobActive.nextAnnouncementMs, 1007)!!
        val lateReceiver = controller("carol")
        lateReceiver.receive(alicePeriodic, 9000, 1009)
        assertEquals(aliceActive.announcement, (lateReceiver.state as State.Active).announcement)
        alice.receive(bobPeriodic, 9000, 1009)
        bob.receive(alicePeriodic, 9000, 1009)
        val winner = minOf(aliceActive.announcement.callId, bobActive.announcement.callId)
        assertEquals(winner, (alice.state as State.Active).announcement.callId)
        assertEquals((alice.state as State.Active).announcement, (bob.state as State.Active).announcement)
    }

    @Test fun thirdPhoneJoinsTheExistingCallUsingAnotherParticipantsProbeResponse() {
        val alice = controller("alice", seed = 41)
        val bob = controller("bob", seed = 42)
        val carol = controller("carol", seed = 43)
        alice.start(0, 1000)
        bob.receive(alice.onTimer(150, 1000)!!, 160, 1000)
        val original = (alice.state as State.Active).announcement

        val probe = carol.start(500, 1000)!!
        bob.receive(probe, 501, 1000)
        val replyAt = checkNotNull(bob.nextTimerAtMs)
        val response = bob.onTimer(replyAt, 1000)!!
        assertTrue(MonpGroupCallAnnouncement.decode(response)!!.probeResponse)
        carol.receive(response, replyAt + 1, 1000)
        assertNull(carol.onTimer(650, 1000))
        listOf(alice, bob, carol).forEach { assertEquals(original, (it.state as State.Active).announcement) }
    }

    @Test fun filtersOtherGroupsAndDoesNotAutoRejoinAReleasedCall() {
        val alice = controller("alice")
        val bob = controller("bob")
        alice.start(0, 1000)
        val wire = alice.onTimer(150, 1000)!!
        val announcement = MonpGroupCallAnnouncement.decode(wire)!!
        bob.receive(announcement.copy(groupId = "other").encode(), 200, 1000)
        assertEquals(State.Idle, bob.state)
        bob.receive(wire, 210, 1000)
        bob.leave(500)
        bob.receive(wire, 600, 1000)
        assertTrue(bob.state is State.Left)
        assertNull(bob.start(700, 1000))
        val resumed = bob.state as State.Active
        assertEquals(announcement, resumed.announcement)
        assertNull(bob.onTimer(resumed.expiresAtMs, 1120))
        assertTrue(bob.state is State.Left)
    }

    @Test fun sdpAdvertisesMulticastSpeechAndFloorPorts() {
        val sdp = McpttSdp.offNetworkGroup(LocalMedia("192.168.49.1", 49000, 49002, 123), "239.255.24.37")
        val session = SessionDescription.parse(sdp)
        assertTrue(session.origin.endsWith("IN IP4 192.168.49.1"))
        assertEquals("IN IP4 239.255.24.37/255", session.connection)
        assertEquals("RTP/AVP", session.media[0].proto)
        assertEquals(49000, session.media[0].port)
        assertEquals("speech", session.media[0].info)
        assertEquals("AMR-WB/16000/1", session.media[0].rtpmap[96])
        assertEquals(49002, session.media[1].port)
        assertEquals("mc_floor_ssrc=123", session.media[1].fmtp("MCPTT"))
    }

    private fun controller(user: String, seed: Int = 42) =
        MonpBasicGroupCall("operations", user, 120, createSdp = { "v=0\r\n" }, random = Random(seed))
}
