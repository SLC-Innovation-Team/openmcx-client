//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.offnetwork

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MonpGroupCallProbeTest {
    @Test fun encodesTypeAndLengthFollowedByGroupId() {
        val group = "ops".encodeToByteArray()
        val wire = byteArrayOf(0x01, 0x00, 0x03, 0x6f, 0x70, 0x73)
        assertArrayEquals(wire, MonpGroupCallProbe.encode(group))
        assertArrayEquals(group, MonpGroupCallProbe.decode(wire))
    }

    @Test fun encodesExtendedLengthAndHonorsDatagramBoundary() {
        val group = ByteArray(256) { it.toByte() }
        val wire = MonpGroupCallProbe.encode(group)
        assertArrayEquals(byteArrayOf(0x01, 0x01, 0x00), wire.copyOf(3))
        assertArrayEquals(group, MonpGroupCallProbe.decode(wire.copyOf(300), wire.size))
        assertNull(MonpGroupCallProbe.decode(wire, wire.size - 1))
    }

    @Test fun skipsWellFormedUnknownElementsAndRejectsTruncation() {
        val group = byteArrayOf(0x41)
        val wire = MonpGroupCallProbe.encode(group)
        val extensions = byteArrayOf(0x80.toByte(), 0x12, 0x01, 0x01, 0x78, 0x00, 0x01, 0x02)
        assertArrayEquals(group, MonpGroupCallProbe.decode(wire + extensions))
        assertNull(MonpGroupCallProbe.decode(wire + extensions.copyOf(extensions.size - 1)))
    }

    @Test fun rejectsEmptyGroupAndOtherMessageTypes() {
        assertNull(MonpGroupCallProbe.decode(byteArrayOf(0x01, 0x00, 0x00)))
        assertNull(MonpGroupCallProbe.decode(byteArrayOf(0x02, 0x00, 0x01, 0x41)))
    }
}
