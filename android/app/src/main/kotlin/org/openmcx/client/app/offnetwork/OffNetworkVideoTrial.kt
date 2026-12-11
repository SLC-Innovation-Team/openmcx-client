//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.app.offnetwork

import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import org.openmcx.client.media.EncodedPicture
import org.openmcx.client.media.VideoDevices
import org.openmcx.client.media.VideoFormat
import org.openmcx.client.media.VideoRenderer
import org.openmcx.client.offnetwork.OffNetworkVideoDepacketizer
import org.openmcx.client.offnetwork.OffNetworkVideoPacketizer

internal class OffNetworkVideoTrial(
    private val devices: VideoDevices,
    private val openChannel: suspend CoroutineScope.(sending: Boolean) -> OffNetworkDatagramChannel,
) {
    data class Stats(
        val packets: Long = 0,
        val bytes: Long = 0,
        val maxDatagram: Int = 0,
        val pictures: Int = 0,
        val missing: Long = 0,
        val late: Long = 0,
        val decoderDrops: Int = 0,
        val lastPacketNanos: Long = 0,
    ) {
        fun packet(size: Int) = copy(
            packets = packets + 1, bytes = bytes + size, maxDatagram = maxOf(maxDatagram, size),
            lastPacketNanos = System.nanoTime(),
        )
    }

    private val counters = AtomicReference(Stats())
    val stats: Stats get() = counters.get()

    suspend fun send(canTransmit: () -> Boolean = { true }): Unit = coroutineScope {
        if (!canTransmit()) return@coroutineScope
        openChannel(true).use { channel ->
            if (!canTransmit()) return@use
            val context = currentCoroutineContext()
            val failure = CompletableDeferred<Exception>()
            val rtp = OffNetworkVideoPacketizer()
            devices.capture(FORMAT) { picture ->
                try {
                    sendPicture(channel, rtp, picture) { context.isActive && !failure.isCompleted && canTransmit() }
                } catch (error: Exception) {
                    failure.complete(error)
                }
            }.use { capture ->
                capture.requestKeyFrame()
                throw failure.await()
            }
        }
    }

    private fun sendPicture(
        channel: OffNetworkDatagramChannel,
        rtp: OffNetworkVideoPacketizer,
        picture: EncodedPicture,
        active: () -> Boolean,
    ) {
        val packets = rtp.packets(picture)
        if (packets.isEmpty()) return
        // Spread the larger pictures over half a frame interval as in the connected video path.
        val gapNanos = if (packets.size > 4) 500_000_000L / FORMAT.frameRate / packets.size else 0
        for ((index, packet) in packets.withIndex()) {
            if (!active()) return
            channel.send(packet)
            counters.updateAndGet { it.packet(packet.size) }
            if (gapNanos > 0 && index < packets.lastIndex) LockSupport.parkNanos(gapNanos)
        }
        counters.updateAndGet { it.copy(pictures = it.pictures + 1) }
    }

    suspend fun receive(): Unit = coroutineScope {
        openChannel(false).use { channel ->
            val rtp = OffNetworkVideoDepacketizer()
            var renderer: VideoRenderer? = null
            try {
                channel.receive { bytes ->
                    val picture = rtp.receive(bytes)
                    counters.updateAndGet { it.packet(bytes.size).copy(missing = rtp.missingPackets, late = rtp.latePackets) }
                    if (picture != null) {
                        val decoder = renderer?.also { if (picture.sync) it.reset() }
                            ?: devices.renderer().also { renderer = it }
                        val encoded = picture.encoded
                        if (decoder.render(encoded.nals, encoded.presentationUs)) {
                            counters.updateAndGet { it.copy(pictures = it.pictures + 1) }
                        } else {
                            rtp.requireKeyFrame()
                            counters.updateAndGet { it.copy(decoderDrops = it.decoderDrops + 1) }
                        }
                    }
                }
            } finally {
                renderer?.close()
            }
        }
    }

    private companion object {
        val FORMAT = VideoFormat(width = 640, height = 480, frameRate = 15, bitrate = 500_000)
    }
}
