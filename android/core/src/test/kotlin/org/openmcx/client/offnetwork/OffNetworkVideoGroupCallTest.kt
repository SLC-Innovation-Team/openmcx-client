//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.offnetwork

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class OffNetworkVideoGroupCallTest {
    @Test
    fun twoReceiversDiscoverTheSameSessionIncludingALateJoinerAndSeeItsEnd() {
        val sender = OffNetworkVideoGroupCall("team", "alice")
        val owner = OffNetworkVideoGroupCall("team", "owner")
        val late = OffNetworkVideoGroupCall("team", "bob")
        val anotherGroup = OffNetworkVideoGroupCall("different", "eve")

        val first = checkNotNull(sender.start(OffNetworkVideoGroupMode.DIRECT, 0))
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

        val next = checkNotNull(sender.start(OffNetworkVideoGroupMode.DIRECT, 1_600))
        owner.receive(next, 1_615)
        owner.receive(end, 1_625)
        assertNotEquals(session.id, owner.active?.id)
        assertEquals(sender.active, owner.active)
    }

    @Test
    fun receiverExpiresTheInvitationWhenTheSenderDisappears() {
        val sender = OffNetworkVideoGroupCall("team", "alice")
        val viewer = OffNetworkVideoGroupCall("team", "bob")
        viewer.receive(checkNotNull(sender.start(OffNetworkVideoGroupMode.RELAY, 0)), 10)
        assertNotNull(viewer.active)
        viewer.onTimer(4_009)
        assertNotNull(viewer.active)
        viewer.onTimer(4_010)
        assertNull(viewer.active)
    }

    @Test
    fun simultaneousStartsConvergeOnOneSession() {
        val a = OffNetworkVideoGroupCall("team", "alice")
        val b = OffNetworkVideoGroupCall("team", "bob")
        val firstA = checkNotNull(a.start(OffNetworkVideoGroupMode.DIRECT, 0))
        val firstB = checkNotNull(b.start(OffNetworkVideoGroupMode.RELAY, 0))
        val expected = listOf(checkNotNull(a.active), checkNotNull(b.active)).minBy { it.id }

        a.receive(firstB, 20)
        b.receive(firstA, 20)

        assertEquals(expected, a.active)
        assertEquals(expected, b.active)
    }

    @Test
    fun outOfOrderEndAndMalformedPacketsDoNotOpenAnInvitation() {
        val sender = OffNetworkVideoGroupCall("team", "alice")
        val viewer = OffNetworkVideoGroupCall("team", "bob")
        val announcement = checkNotNull(sender.start(OffNetworkVideoGroupMode.MULTICAST, 0))
        val end = checkNotNull(sender.stop(checkNotNull(sender.active).id, 50))

        viewer.receive(end, 55)
        viewer.receive(announcement, 60)
        viewer.receive(byteArrayOf(0xff.toByte()), 70)
        viewer.receive(announcement.decodeToString().replace("49004", "49005").encodeToByteArray(), 75)
        assertNull(viewer.active)
    }
}
