//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.app.offnetwork

import android.util.Log
import java.util.UUID
import org.openmcx.client.app.BuildConfig
import org.openmcx.client.offnetwork.MonpVideoCarrier
import org.openmcx.client.offnetwork.MonpVideoGroupAccept
import org.openmcx.client.offnetwork.MonpVideoGroupAnnouncement
import org.openmcx.client.offnetwork.OFF_NETWORK_MONP_GROUP
import org.openmcx.client.offnetwork.OFF_NETWORK_MONP_PORT
import org.openmcx.client.offnetwork.OFF_NETWORK_VIDEO_GROUP_END_PORT
import org.openmcx.client.offnetwork.OffNetworkVideoFloor
import org.openmcx.client.offnetwork.OffNetworkVideoGroupCall
import org.openmcx.client.offnetwork.OffNetworkVideoGroupSession

internal class OffNetworkVideoSignallingTrace(
    private val emit: (String) -> Unit = { Log.i("mcx.offnetwork.signalling", it) },
) {
    @Volatile
    var enabled = false
        private set
    private val lastSdp = mutableMapOf<String, UUID>()

    @Synchronized
    fun configure(enabled: Boolean) {
        lastSdp.clear()
        this.enabled = BuildConfig.DEBUG && enabled
    }

    fun record(direction: String, session: UUID?, message: () -> String) {
        if (enabled) emit("$direction session=${session ?: "-"} ${message()}")
    }

    fun group(direction: String, source: String, bytes: ByteArray, active: OffNetworkVideoGroupSession?) {
        if (!enabled) return
        if (MonpVideoCarrier.matches(bytes)) {
            val link = "src=$source dst=$OFF_NETWORK_MONP_GROUP:$OFF_NETWORK_MONP_PORT bytes=${bytes.size}"
            val announcement = MonpVideoGroupAnnouncement.decode(bytes)
            if (announcement != null) {
                val session = announcement.session
                record(direction, session.id) {
                    "MONP_ANNOUNCE callId=${session.callId} coordinator=${announcement.coordinatorAddress?.hostAddress ?: "-"} $link"
                }
                if (firstSdp(direction, session.id)) {
                    announcement.sdp.lineSequence().filter { it.isNotEmpty() }.forEach { line ->
                        record(direction, session.id) { "SDP $line" }
                    }
                }
            } else {
                val accept = MonpVideoGroupAccept.decode(bytes) ?: return
                val session = active?.takeIf { it.callId == accept.callId && it.groupId == accept.groupId }
                record(direction, session?.id) {
                    "MONP_ACCEPT callId=${accept.callId} user=${accept.userId.replace('\r', ' ').replace('\n', ' ')} $link"
                }
            }
        } else {
            val session = OffNetworkVideoGroupCall.decodeEnd(bytes) ?: return
            record(direction, session.id) {
                "END callId=${session.callId} src=$source dst=$OFF_NETWORK_MONP_GROUP:$OFF_NETWORK_VIDEO_GROUP_END_PORT bytes=${bytes.size}"
            }
        }
    }

    fun floor(direction: String, source: String, bytes: ByteArray, session: UUID?, floor: OffNetworkVideoFloor?) {
        if (!enabled) return
        val description = floor?.describe(bytes) ?: return
        record(direction, session) {
            "$description src=$source dst=$OFF_NETWORK_MONP_GROUP:$OFF_NETWORK_VIDEO_GROUP_END_PORT bytes=${bytes.size}"
        }
    }

    @Synchronized
    private fun firstSdp(direction: String, session: UUID): Boolean =
        enabled && lastSdp.put(direction, session) != session
}
