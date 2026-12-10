//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.offnetwork

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MonpGroupCallAnnouncementTest {
    private val announcement = MonpGroupCallAnnouncement(
        0x1234, 10_000, 0x0102030405L, 0x0102030404L, "g", "s", "a", "b",
        confirmMode = true, probeResponse = true,
    )

    @Test fun encodesTheFixedFieldsAndFourLengthPrefixedElementsInWireOrder() {
        val wire = byteArrayOf(
            0x02, 0x12, 0x34, 0x01, 0x27, 0x10,
            0x01, 0x02, 0x03, 0x04, 0x05,
            0x01, 0x02, 0x03, 0x04, 0x04,
            0x00, 0x01, 0x67, 0x00, 0x01, 0x73,
            0x00, 0x01, 0x61, 0x00, 0x01, 0x62,
            0x80.toByte(), 0x81.toByte(),
        )
        assertArrayEquals(wire, announcement.encode())
        assertEquals(announcement, MonpGroupCallAnnouncement.decode(wire))
    }

    @Test fun rejectsTruncatedMandatoryAndOptionalElements() {
        val wire = announcement.encode()
        assertNull(MonpGroupCallAnnouncement.decode(wire.copyOf(27)))
        assertNull(MonpGroupCallAnnouncement.decode(wire + byteArrayOf(0x78, 0x00, 0x03, 0x04)))
        assertNull(MonpGroupCallAnnouncement.decode(wire.copyOf().apply { this[3] = 0x03 }))
    }
}
