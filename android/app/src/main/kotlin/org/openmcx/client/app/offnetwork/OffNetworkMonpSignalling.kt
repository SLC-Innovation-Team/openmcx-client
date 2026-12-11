//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.app.offnetwork

import kotlinx.coroutines.channels.Channel
import org.openmcx.client.offnetwork.MonpVideoCarrier

/** Dispatches the shared UDP 8809 channel to the MCPTT and MCVideo call controllers. */
internal class OffNetworkMonpSignalling(private val channel: OffNetworkDatagramChannel) {
    val voice = Endpoint()
    val video = Endpoint()

    suspend fun receive() {
        channel.receive { bytes ->
            val endpoint = if (MonpVideoCarrier.matches(bytes)) video else voice
            endpoint.deliver(bytes)
        }
    }

    inner class Endpoint {
        private val incoming = Channel<ByteArray>(Channel.BUFFERED)

        fun send(bytes: ByteArray) = channel.send(bytes)
        internal fun deliver(bytes: ByteArray) { incoming.trySend(bytes) }

        suspend fun receive(onMessage: suspend (ByteArray) -> Unit) {
            for (bytes in incoming) onMessage(bytes)
        }
    }
}
