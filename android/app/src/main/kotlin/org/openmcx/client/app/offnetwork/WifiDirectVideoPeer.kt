//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.app.offnetwork

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.openmcx.client.offnetwork.OFF_NETWORK_VIDEO_DATAGRAM_BYTES

/**
 * Video over unicast. The Wi-Fi Direct client knows the Group Owner's IP.
 * The Group Owner learns each client's IP from a request on the video socket.
 */
internal class WifiDirectVideoPeer(
    private val localAddress: Inet4Address,
    groupOwner: Inet4Address?,
    private val port: Int = 49_004,
    private val group: WifiDirectVideoDirectory.Route? = null,
) {
    // Null on the Group Owner, whose peer must first send a datagram.
    private val knownPeer = groupOwner?.let { InetSocketAddress(it, port) }
    private val directoryPeer = if (group == null) knownPeer
        else group.coordinatorAddress.takeUnless { it == localAddress }?.let { InetSocketAddress(it, group.port) }

    suspend fun open(
        sending: Boolean,
        multiUnicast: CoroutineScope? = null,
        direct: Boolean = false,
    ): OffNetworkDatagramChannel {
        require(!direct || multiUnicast != null) { "Direct distribution requires a multi-unicast scope" }
        require(group == null || direct) { "A group video directory requires direct distribution" }
        val socket = DatagramSocket(InetSocketAddress(localAddress, port))
        return try {
            socket.soTimeout = POLL_MS
            if (direct && sending && (directoryPeer != null || group != null)) {
                val channel = DirectFanOutChannel(socket)
                if (directoryPeer != null) {
                    channel.refreshDirectory(firstOnly = true)
                    checkNotNull(multiUnicast).launch(Dispatchers.IO) { channel.refreshDirectory(firstOnly = false) }
                }
                return channel
            }

            if (group != null) {
                group.directory?.setLocalWatching(group.session, true)
                return VideoChannel(socket, null, refreshSubscription = true, direct = true)
            }
            val destination = if (sending) socket.awaitWatcher() else null
            when {
                multiUnicast == null || knownPeer != null ->
                    VideoChannel(socket, destination, refreshSubscription = multiUnicast != null, direct = direct)
                destination == null -> GroupOwnerWatchChannel(socket, direct)
                else -> FanOutChannel(socket, destination).also { channel ->
                    multiUnicast.launch(Dispatchers.IO) { channel.listenForWatchers() }
                }
            }
        } catch (error: Exception) {
            socket.close()
            throw error
        }
    }

    private suspend fun DatagramSocket.awaitWatcher(): InetSocketAddress {
        val context = currentCoroutineContext()
        val incoming = videoPacket()
        var nextOffer = System.nanoTime()
        while (true) {
            context.ensureActive()
            val now = System.nanoTime()
            if (knownPeer != null && now - nextOffer >= 0) {
                sendTo(OFFER, knownPeer)
                nextOffer = now + POLL_NANOS
            }
            if (!read(incoming)) continue
            val source = incoming.peer() ?: continue
            if (incoming.matches(WATCH)) return source
        }
    }

    private inner class VideoChannel(
        private val socket: DatagramSocket,
        private val destination: InetSocketAddress?,
        private val refreshSubscription: Boolean,
        private val direct: Boolean,
    ) : OffNetworkDatagramChannel {
        override fun send(message: ByteArray) {
            socket.sendTo(message, checkNotNull(destination))
        }

        override suspend fun receive(onMessage: suspend (ByteArray) -> Unit) {
            val incoming = videoPacket()
            var sourceOfVideo = knownPeer
            var sourceExpires = System.nanoTime()
            var nextWatch = System.nanoTime()
            val watch = group?.watch ?: WATCH
            while (currentCoroutineContext().isActive) {
                val now = System.nanoTime()
                if (directoryPeer != null && now - nextWatch >= 0) {
                    socket.sendTo(watch, directoryPeer)
                    val capture = group?.capture
                    if (capture?.recording == true) {
                        capture.record(OffNetworkSignallingCapture.Direction.TX, socket.localSocketAddress, directoryPeer, watch)
                    }
                    group?.record("TX") { "DIRECTORY_WATCH src=${socket.localSocketAddress} dst=$directoryPeer" }
                    nextWatch = now + if (refreshSubscription) WATCH_REFRESH_NANOS else POLL_NANOS
                }
                if (!socket.read(incoming)) continue
                val source = incoming.peer(allowOtherClients = direct) ?: continue
                if (group != null) {
                    if (source.address == group.authorizedSource() && incoming.isRtp()) {
                        onMessage(incoming.data.copyOf(incoming.length))
                    }
                    continue
                }
                if (direct && source == knownPeer) {
                    val announced = incoming.addresses(DIRECT_SOURCE)?.singleOrNull()
                    if (announced != null && announced != localAddress) {
                        sourceOfVideo = InetSocketAddress(announced, port)
                        sourceExpires = now + WATCH_EXPIRY_NANOS
                        continue
                    }
                    // When the Group Owner takes over Send, it becomes the media source itself.
                    if (incoming.isRtp()) sourceOfVideo = knownPeer
                }
                if (sourceOfVideo != null && source != sourceOfVideo) continue
                if (direct && source != knownPeer && now - sourceExpires >= 0) continue
                if (knownPeer == null && incoming.matches(OFFER)) {
                    socket.sendTo(WATCH, source)
                    continue
                }
                if (!incoming.isRtp()) continue
                // The Group Owner can reopen Watch on an already running client stream.
                sourceOfVideo = source
                // Point-to-point only subscribes when idle. Fan-out subscriptions need a heartbeat.
                if (!refreshSubscription) nextWatch = System.nanoTime() + RTP_IDLE_NANOS
                onMessage(incoming.data.copyOf(incoming.length))
            }
        }

        override fun close() {
            group?.directory?.setLocalWatching(group.session, false)
            socket.close()
        }
    }

    private inner class FanOutChannel(
        private val socket: DatagramSocket,
        firstWatcher: InetSocketAddress,
    ) : OffNetworkDatagramChannel {
        private val watchers = Watchers().apply { refresh(firstWatcher) }

        suspend fun listenForWatchers() {
            val packet = videoPacket()
            try {
                while (currentCoroutineContext().isActive) {
                    if (!socket.read(packet) || !packet.matches(WATCH)) continue
                    val watcher = packet.peer() ?: continue
                    watchers.refresh(watcher)
                }
            } catch (error: SocketException) {
                if (!socket.isClosed) throw error
            }
        }

        override fun send(message: ByteArray) = watchers.forward(socket, message)

        override suspend fun receive(onMessage: suspend (ByteArray) -> Unit): Unit =
            error("Multi-unicast sender has no incoming media")

        override fun close() = socket.close()
    }

    private class Directory(val peers: List<InetSocketAddress>, val expiresAt: Long)

    private inner class DirectFanOutChannel(
        private val socket: DatagramSocket,
    ) : OffNetworkDatagramChannel {
        private val directory = AtomicReference<Directory?>()
        private var lastTracedDestinations: List<InetSocketAddress>? = null

        suspend fun refreshDirectory(firstOnly: Boolean) {
            val context = currentCoroutineContext()
            val packet = videoPacket()
            val lookupPeer = checkNotNull(directoryPeer)
            val lookup = group?.lookup ?: DIRECT_OFFER
            val capture = group?.capture
            var nextOffer = System.nanoTime()
            try {
                while (true) {
                    context.ensureActive()
                    val now = System.nanoTime()
                    if (now - nextOffer >= 0) {
                        socket.sendTo(lookup, lookupPeer)
                        if (capture?.recording == true) {
                            capture.record(OffNetworkSignallingCapture.Direction.TX, socket.localSocketAddress, lookupPeer, lookup)
                        }
                        group?.record("TX") { "DIRECTORY_LOOKUP src=${socket.localSocketAddress} dst=$lookupPeer" }
                        nextOffer = now + WATCH_REFRESH_NANOS
                    }
                    if (!socket.read(packet) || packet.socketAddress != lookupPeer) continue
                    val addresses = (if (group != null) group.peers(packet) else packet.addresses(DIRECT_PEERS))
                        ?: continue
                    if (capture?.recording == true) {
                        capture.record(
                            OffNetworkSignallingCapture.Direction.RX, socket.localSocketAddress, lookupPeer, packet.data, packet.length,
                        )
                    }
                    val peers = addresses.filter { it != localAddress && (group != null || it != lookupPeer.address) }
                        .map { InetSocketAddress(it, port) }
                    val destinations = if (group != null) peers else listOf(lookupPeer) + peers
                    directory.set(Directory(destinations, System.nanoTime() + WATCH_EXPIRY_NANOS))
                    group?.record("RX") {
                        "DIRECTORY_PEERS src=$lookupPeer dst=${socket.localSocketAddress} peers=$destinations"
                    }
                    if (firstOnly) return
                }
            } catch (error: SocketException) {
                if (!socket.isClosed) throw error
            }
        }

        override fun send(message: ByteArray) {
            val destinations = if (directoryPeer == null) {
                val route = checkNotNull(group)
                checkNotNull(route.directory).recipients(route.session, InetSocketAddress(localAddress, port))
            } else {
                val current = checkNotNull(directory.get())
                if (System.nanoTime() - current.expiresAt >= 0) throw IOException("Video directory timed out")
                current.peers
            }
            for (peer in destinations) socket.sendTo(message, peer)
            if (group?.trace?.enabled == true) {
                if (lastTracedDestinations != destinations) {
                    lastTracedDestinations = destinations
                    group.record("TX") { "RTP_DESTINATIONS src=${socket.localSocketAddress} peers=$destinations" }
                }
            } else lastTracedDestinations = null
        }

        override suspend fun receive(onMessage: suspend (ByteArray) -> Unit): Unit =
            error("Multi-unicast sender has no incoming media")

        override fun close() = socket.close()
    }

    /** The Group Owner renders a local copy and coordinates delivery to its clients. */
    private inner class GroupOwnerWatchChannel(
        private val socket: DatagramSocket,
        private val direct: Boolean,
    ) : OffNetworkDatagramChannel {
        override suspend fun receive(onMessage: suspend (ByteArray) -> Unit): Unit = coroutineScope {
            // Keep a slow local decoder from delaying forwarding or consumption of UDP.
            val local = Channel<ByteArray>(64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
            val decoder = launch { for (packet in local) onMessage(packet) }
            try {
                relay(local)
            } finally {
                local.cancel()
                decoder.cancel()
            }
        }

        private suspend fun relay(local: Channel<ByteArray>) {
            val watchers = Watchers()
            val offer = if (direct) DIRECT_OFFER else OFFER
            val packet = videoPacket()
            var activeSender: InetSocketAddress? = null
            var lastSenderActivity = System.nanoTime()
            while (currentCoroutineContext().isActive) {
                if (!socket.read(packet)) continue
                val source = packet.peer() ?: continue
                val now = System.nanoTime()
                if (now - lastSenderActivity > RELAY_SOURCE_TIMEOUT_NANOS) activeSender = null

                if (packet.matches(WATCH)) {
                    watchers.refresh(source)
                    if (direct && activeSender != null && source != activeSender) {
                        socket.sendTo(DIRECT_SOURCE + activeSender.address.address, source)
                    }
                    continue
                }
                if (activeSender != null && activeSender != source) continue

                when {
                    packet.matches(offer) -> {
                        if (activeSender == null) lastSenderActivity = now
                        activeSender = source
                        if (direct) {
                            val peers = watchers.activePeers(skip = source)
                            val announcement = DIRECT_SOURCE + source.address.address
                            for (peer in peers) socket.sendTo(announcement, peer)
                            socket.sendTo(directoryMessage(peers), source)
                        } else {
                            socket.sendTo(WATCH, source)
                        }
                    }
                    packet.isRtp() && (!direct || activeSender != null) -> {
                        activeSender = source
                        lastSenderActivity = now
                        val bytes = packet.data.copyOf(packet.length)
                        if (!direct) watchers.forward(socket, bytes, skip = source)
                        local.trySend(bytes)
                    }
                }
            }
        }

        override fun send(message: ByteArray): Unit = error("Multi-unicast coordinator is a viewer")
        override fun close() = socket.close()
    }

    private class Watchers {
        private val lastWatch = ConcurrentHashMap<InetSocketAddress, Long>()

        fun refresh(peer: InetSocketAddress) {
            lastWatch[peer] = System.nanoTime()
        }

        fun forward(socket: DatagramSocket, bytes: ByteArray, skip: InetSocketAddress? = null) {
            forEachActive(skip) { socket.sendTo(bytes, it) }
        }

        fun activePeers(skip: InetSocketAddress?): List<InetSocketAddress> =
            buildList { forEachActive(skip) { add(it) } }

        private inline fun forEachActive(skip: InetSocketAddress?, onPeer: (InetSocketAddress) -> Unit) {
            val now = System.nanoTime()
            for ((watcher, lastSeen) in lastWatch) {
                if (now - lastSeen > WATCH_EXPIRY_NANOS) lastWatch.remove(watcher, lastSeen)
                else if (watcher != skip) onPeer(watcher)
            }
        }
    }

    private fun DatagramPacket.peer(allowOtherClients: Boolean = false): InetSocketAddress? {
        val source = socketAddress as InetSocketAddress
        if (source.address !is Inet4Address || source.address == localAddress || source.port != port) return null
        return source.takeIf { allowOtherClients || knownPeer == null || it == knownPeer }
    }

    private companion object {
        const val POLL_MS = 250
        const val POLL_NANOS = POLL_MS * 1_000_000L
        const val RTP_IDLE_NANOS = 500_000_000L
        const val WATCH_REFRESH_NANOS = 500_000_000L
        const val WATCH_EXPIRY_NANOS = 3_000_000_000L
        const val RELAY_SOURCE_TIMEOUT_NANOS = 3_000_000_000L
        val OFFER = "OPENMCX-VIDEO/2 OFFER".encodeToByteArray()
        val WATCH = "OPENMCX-VIDEO/2 WATCH".encodeToByteArray()
        val DIRECT_OFFER = "OPENMCX-VIDEO/3 OFFER".encodeToByteArray()
        val DIRECT_PEERS = "OPENMCX-VIDEO/3 PEERS ".encodeToByteArray()
        val DIRECT_SOURCE = "OPENMCX-VIDEO/3 SOURCE ".encodeToByteArray()
        const val IPV4_BYTES = 4

        fun directoryMessage(peers: List<InetSocketAddress>): ByteArray {
            val count = minOf(peers.size, (OFF_NETWORK_VIDEO_DATAGRAM_BYTES - DIRECT_PEERS.size) / IPV4_BYTES)
            val bytes = DIRECT_PEERS.copyOf(DIRECT_PEERS.size + count * IPV4_BYTES)
            for (i in 0 until count) {
                peers[i].address.address.copyInto(bytes, DIRECT_PEERS.size + i * IPV4_BYTES)
            }
            return bytes
        }

        fun DatagramPacket.addresses(prefix: ByteArray): List<Inet4Address>? {
            if (length !in prefix.size..OFF_NETWORK_VIDEO_DATAGRAM_BYTES ||
                (length - prefix.size) % IPV4_BYTES != 0 ||
                !prefix.indices.all { data[it] == prefix[it] }
            ) return null
            return (prefix.size until length step IPV4_BYTES).map { offset ->
                InetAddress.getByAddress(data.copyOfRange(offset, offset + IPV4_BYTES)) as Inet4Address
            }
        }

        fun videoPacket(): DatagramPacket {
            val bytes = ByteArray(OFF_NETWORK_VIDEO_DATAGRAM_BYTES + 1)
            return DatagramPacket(bytes, bytes.size)
        }

        fun DatagramSocket.sendTo(bytes: ByteArray, peer: InetSocketAddress) {
            send(DatagramPacket(bytes, bytes.size, peer))
        }

        fun DatagramSocket.read(packet: DatagramPacket): Boolean {
            packet.length = packet.data.size
            return try {
                receive(packet)
                true
            } catch (_: SocketTimeoutException) {
                false
            }
        }

        fun DatagramPacket.matches(message: ByteArray): Boolean =
            length == message.size && message.indices.all { data[it] == message[it] }

        fun DatagramPacket.isRtp(): Boolean =
            length in 12..OFF_NETWORK_VIDEO_DATAGRAM_BYTES && (data[0].toInt() and 0xc0) == 0x80
    }
}
