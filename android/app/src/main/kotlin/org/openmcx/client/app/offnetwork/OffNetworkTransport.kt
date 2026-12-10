//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.app.offnetwork

import java.io.Closeable
import java.net.Inet4Address

/** An IP group transport for the off-network MONP, floor control and RTP streams. */
internal interface OffNetworkTransport {
    val localIpv4Address: String
    /** Opens a channel owned by the caller for one group address and port. */
    fun openGroup(address: Inet4Address, port: Int): OffNetworkDatagramChannel
}

/** Sends one datagram per call and delivers only datagrams received from peers. */
internal interface OffNetworkDatagramChannel : Closeable {
    fun send(message: ByteArray)
    suspend fun receive(onMessage: suspend (ByteArray) -> Unit)
}
