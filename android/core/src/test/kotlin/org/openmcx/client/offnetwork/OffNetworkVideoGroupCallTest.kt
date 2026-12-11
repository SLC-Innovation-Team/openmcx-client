//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.offnetwork

import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OffNetworkVideoGroupCallTest {
    private val utcSeconds = 1_700_000_000L

    private fun call(group: String, user: String) = OffNetworkVideoGroupCall(group, user, "192.168.49.1")

    @Test
    fun twoReceiversDiscoverTheSameSessionIncludingALateJoinerAndSeeItsEnd() {
        val sender = call("team", "alice")
        val owner = call("team", "owner")
        val late = call("team", "bob")
        val anotherGroup = call("different", "eve")

        val first = checkNotNull(sender.start(OffNetworkVideoGroupMode.DIRECT, 0, utcSeconds))
        val session = checkNotNull(sender.active)
        assertEquals(OffNetworkVideoGroupMode.DIRECT, session.mode)
        owner.receive(first, 15)
        anotherGroup.receive(first, 15)
        assertEquals(session, owner.active)
        assertNull(anotherGroup.active)
        assertNull(late.active)
        assertNull(sender.onTimer(999))
        val repeat = checkNotNull(sender.onTimer(1_000))
        owner.receive(repeat, 1_020)
        late.receive(repeat, 1_020)
        assertEquals(session, owner.active)
        assertEquals(session, late.active)

        val end = checkNotNull(sender.stop(session.id, 1_500))
        owner.receive(end, 1_515)
        late.receive(end, 1_515)
        owner.receive(repeat, 1_550)
        assertNull(sender.active)
        assertNull(owner.active)
        assertNull(late.active)

        val next = checkNotNull(sender.start(OffNetworkVideoGroupMode.DIRECT, 1_600, utcSeconds))
        owner.receive(next, 1_615)
        owner.receive(end, 1_625)
        assertNotEquals(session.id, owner.active?.id)
        assertEquals(sender.active, owner.active)
    }

    @Test
    fun receiverExpiresTheInvitationWhenTheSenderDisappears() {
        val sender = call("team", "alice")
        val viewer = call("team", "bob")
        viewer.receive(checkNotNull(sender.start(OffNetworkVideoGroupMode.DIRECT, 0, utcSeconds)), 10)
        assertNotNull(viewer.active)
        assertEquals(sender.coordinatorAddress, viewer.coordinatorAddress)
        viewer.onTimer(4_009)
        assertNotNull(viewer.active)
        viewer.onTimer(4_010)
        assertNull(viewer.active)
        assertNull(viewer.coordinatorAddress)
    }

    @Test
    fun simultaneousStartsConvergeOnOneSession() {
        val a = call("team", "alice")
        val b = call("team", "bob")
        val firstA = checkNotNull(a.start(OffNetworkVideoGroupMode.DIRECT, 0, utcSeconds))
        val firstB = checkNotNull(b.start(OffNetworkVideoGroupMode.RELAY, 0, utcSeconds))
        val expected = listOf(checkNotNull(a.active), checkNotNull(b.active)).minBy { it.id }

        a.receive(firstB, 20)
        b.receive(firstA, 20)

        assertEquals(expected, a.active)
        assertEquals(expected, b.active)
    }

    @Test
    fun outOfOrderEndAndMalformedPacketsDoNotOpenAnInvitation() {
        val sender = call("team", "alice")
        val viewer = call("team", "bob")
        val announcement = checkNotNull(sender.start(OffNetworkVideoGroupMode.MULTICAST, 0, utcSeconds))
        val end = checkNotNull(sender.stop(checkNotNull(sender.active).id, 50))

        viewer.receive(end, 55)
        viewer.receive(announcement, 60)
        viewer.receive(byteArrayOf(0xff.toByte()), 70)
        assertNull(viewer.active)
    }

    @Test
    fun encodesTheCarrierAndGroupAnnouncementWithNoExtraLengthPrefix() {
        val session = OffNetworkVideoGroupSession(
            UUID.fromString("00000000-0000-0000-0000-000000000033"),
            "team",
            "alice",
            OffNetworkVideoGroupMode.DIRECT,
        )
        val bytes = MonpVideoGroupAnnouncement.encode(session, "192.168.49.7", 1_000, utcSeconds)
        assertArrayEquals(
            byteArrayOf(0x16, 0x82.toByte(), 0, 0x33, 1, 0x03, 0xe8.toByte(), 0, 0x65, 0x53, 0xf1.toByte(), 0),
            bytes.copyOfRange(0, 12),
        )
        val received = checkNotNull(MonpVideoGroupAnnouncement.decode(bytes))
        assertEquals(session, received.session)
        assertEquals("192.168.49.7", received.coordinatorAddress?.hostAddress)
        assertTrue(received.confirmMode)
        assertNull(MonpGroupCallAnnouncement.decode(bytes))
        assertNull(MonpVideoGroupAnnouncement.decode(bytes.copyOfRange(1, bytes.size)))

        val inner = checkNotNull(MonpGroupCallAnnouncement.decodeForType(bytes.copyOfRange(1, bytes.size), 0x82.toByte()))
        val wrongMedia = inner.copy(sdp = inner.sdp.replace("m=video 49004", "m=video 49005"))
        assertNull(MonpVideoGroupAnnouncement.decode(byteArrayOf(0x16) + wrongMedia.encodeForType(0x82.toByte())))
    }

    @Test
    fun firstValidAnnouncementPinsTheCoordinatorForTheLifetimeOfTheCall() {
        val session = OffNetworkVideoGroupSession(UUID.randomUUID(), "team", "alice", OffNetworkVideoGroupMode.DIRECT)
        val viewer = call("team", "bob")
        val invalid = MonpVideoGroupAnnouncement.encode(session, "239.255.24.37", 1_000, utcSeconds)
        viewer.receive(invalid, 10)
        assertNull(viewer.active)
        assertNull(viewer.coordinatorAddress)

        val announcement = MonpVideoGroupAnnouncement.encode(session, "192.168.49.7", 1_000, utcSeconds)
        viewer.receive(announcement, 20)
        assertEquals(session, viewer.active)
        val conflicting = MonpVideoGroupAnnouncement.encode(session, "192.168.49.8", 1_000, utcSeconds)
        viewer.receive(conflicting, 1_000)
        assertEquals("192.168.49.7", viewer.coordinatorAddress?.hostAddress)
        viewer.onTimer(4_020)
        assertNull(viewer.active)
        assertNull(viewer.coordinatorAddress)
    }

    @Test
    fun acceptanceIsCorrelatedToTheCallAndDeduplicatedAcrossTwoReceivers() {
        val sender = call("team", "alice")
        val owner = call("team", "owner")
        val late = call("team", "bob")
        val announcement = checkNotNull(sender.start(OffNetworkVideoGroupMode.DIRECT, 0, utcSeconds))
        val session = checkNotNull(sender.active)

        owner.receive(announcement, 10)
        assertTrue(sender.acceptedUsers.isEmpty())
        assertNull(owner.accept(UUID.randomUUID(), 18))
        val first = checkNotNull(owner.accept(session.id, 20))
        sender.receive(first, 22)
        sender.receive(first, 23)
        sender.receive(MonpVideoGroupAccept(session.callId, "another-group", "eve").encode(), 25)
        sender.receive(MonpVideoGroupAccept(session.callId xor 1, "team", "eve").encode(), 26)
        assertEquals(setOf("owner"), sender.acceptedUsers)

        late.receive(checkNotNull(sender.onTimer(1_000)), 1_010)
        sender.receive(checkNotNull(late.accept(session.id, 1_050)), 1_055)
        assertEquals(setOf("owner", "bob"), sender.acceptedUsers)
        assertEquals(session, sender.active)
        sender.stop(session.id, 1_100)
        sender.receive(first, 1_120)
        assertTrue(sender.acceptedUsers.isEmpty())
    }

    @Test
    fun acceptanceRequiresTheConfirmIndicationAndAnUnexpiredInvitation() {
        val session = OffNetworkVideoGroupSession(UUID.randomUUID(), "team", "alice", OffNetworkVideoGroupMode.DIRECT)
        val viewer = call("team", "bob")
        val noConfirmation = MonpVideoGroupAnnouncement.encode(
            session, "192.168.49.1", 1_000, utcSeconds, confirmMode = false,
        )
        viewer.receive(noConfirmation, 10)
        assertEquals(session, viewer.active)
        assertNull(viewer.accept(session.id, 20))

        val withConfirmation = MonpVideoGroupAnnouncement.encode(session, "192.168.49.1", 1_000, utcSeconds)
        viewer.receive(withConfirmation, 1_000)
        assertNotNull(viewer.accept(session.id, 1_010))
        assertNull(viewer.accept(session.id, 5_000))
        assertNull(viewer.active)
    }

    @Test
    fun acceptanceUsesTheBasicGroupWireLayout() {
        val accept = MonpVideoGroupAccept(0x1234, "g", "ue")
        val expected = byteArrayOf(0x16, 0x83.toByte(), 0x12, 0x34, 0x01, 0, 1, 0x67, 0, 2, 0x75, 0x65)
        assertArrayEquals(expected, accept.encode())
        assertEquals(accept, MonpVideoGroupAccept.decode(expected))
        assertNull(MonpVideoGroupAccept.decode(expected.copyOf(expected.size - 1)))
        assertNull(MonpVideoGroupAccept.decode(expected + byteArrayOf(0)))
    }
}
