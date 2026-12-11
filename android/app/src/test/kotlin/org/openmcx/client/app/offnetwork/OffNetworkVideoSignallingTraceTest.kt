//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.app.offnetwork

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openmcx.client.offnetwork.MonpVideoGroupAnnouncement
import org.openmcx.client.offnetwork.OffNetworkVideoFloor
import org.openmcx.client.offnetwork.OffNetworkVideoGroupCall
import org.openmcx.client.offnetwork.OffNetworkVideoGroupMode

class OffNetworkVideoSignallingTraceTest {
    @Test
    fun optInTraceCorrelatesTheFullSdpAcceptFloorAndEndWithOneSession() {
        val entries = mutableListOf<String>()
        val trace = OffNetworkVideoSignallingTrace { entries.add(it) }
        val initiator = "192.168.49.2"
        val viewer = "192.168.49.3"
        val a = OffNetworkVideoGroupCall("team", "alice", initiator)
        val b = OffNetworkVideoGroupCall("team", "bob", viewer)
        val announce = checkNotNull(a.start(OffNetworkVideoGroupMode.DIRECT, 0, 1_700_000_000))
        val session = checkNotNull(a.active)
        b.receive(announce, 1)
        val accept = checkNotNull(b.accept(session.id, 2))
        val floor = OffNetworkVideoFloor(session.id, "alice", initiator, initiator)
        val follower = OffNetworkVideoFloor(session.id, "bob", viewer, initiator)
        val request = checkNotNull(follower.request(3))
        val state = checkNotNull(floor.receive(request, viewer, 4))

        trace.group("TX", initiator, announce, session)
        trace.floor("RX", viewer, request, session.id, floor)
        trace.record("LOCAL", session.id) { error("Disabled trace evaluated its message") }
        assertTrue(entries.isEmpty())

        trace.configure(true)
        trace.group("TX", initiator, announce, session)
        trace.group("TX", initiator, announce, session)
        trace.group("RX", viewer, accept, session)
        trace.floor("RX", viewer, request, session.id, floor)
        trace.floor("TX", initiator, state, session.id, floor)
        follower.receive(state, initiator, 5)
        trace.floor("RX", viewer, checkNotNull(follower.release(6)), session.id, floor)
        trace.group("TX", initiator, checkNotNull(a.stop(session.id, 7)), session)

        val sdp = checkNotNull(MonpVideoGroupAnnouncement.decode(announce)).sdp
        val sdpPrefix = "TX session=${session.id} SDP "
        assertEquals(
            sdp.lines().filter { it.isNotEmpty() },
            entries.filter { it.startsWith(sdpPrefix) }.map { it.removePrefix(sdpPrefix) },
        )
        assertEquals(2, entries.count { "MONP_ANNOUNCE" in it && "coordinator=$initiator" in it })
        assertTrue(entries.any { it.startsWith("RX session=${session.id} MONP_ACCEPT callId=${session.callId}") })
        assertTrue(entries.any { it.startsWith("RX session=${session.id} FLOOR_REQUEST") && "src=$viewer" in it })
        assertTrue(entries.any { it.startsWith("TX session=${session.id} FLOOR_STATE") && "holder=$viewer" in it })
        assertTrue(entries.any { it.startsWith("RX session=${session.id} FLOOR_RELEASE") })
        assertTrue(entries.any { it.startsWith("TX session=${session.id} END") })

        trace.configure(false)
        val count = entries.size
        trace.group("TX", initiator, announce, session)
        assertEquals(count, entries.size)
        trace.configure(true)
        trace.group("TX", initiator, announce, session)
        assertTrue(entries.drop(count).any { it.startsWith(sdpPrefix) })
    }
}
