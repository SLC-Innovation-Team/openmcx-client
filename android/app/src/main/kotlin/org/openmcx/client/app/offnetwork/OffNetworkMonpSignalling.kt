//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.app.offnetwork

import java.net.Inet4Address
import kotlinx.coroutines.channels.Channel
import org.openmcx.client.offnetwork.MonpVideoCarrier

/** Dispatches the shared UDP 8809 channel to the MCPTT and MCVideo call controllers. */
internal class OffNetworkMonpSignalling(private val channel: OffNetworkGroupDatagramChannel) {
    internal class Datagram(val source: Inet4Address, val bytes: ByteArray)

    val voice = Endpoint()
    val video = Endpoint()

    suspend fun receive() {
        channel.receiveFrom { source, bytes ->
            val endpoint = if (MonpVideoCarrier.matches(bytes)) video else voice
            endpoint.deliver(Datagram(source, bytes))
        }
    }

    inner class Endpoint {
        private val incoming = Channel<Datagram>(Channel.BUFFERED)

        fun send(bytes: ByteArray) = channel.send(bytes)
        internal fun deliver(datagram: Datagram) { incoming.trySend(datagram) }

        suspend fun receive(onMessage: suspend (ByteArray) -> Unit) {
            receiveFrom { _, bytes -> onMessage(bytes) }
        }

        suspend fun receiveFrom(onMessage: suspend (Inet4Address, ByteArray) -> Unit) {
            for (datagram in incoming) onMessage(datagram.source, datagram.bytes)
        }
    }
}
