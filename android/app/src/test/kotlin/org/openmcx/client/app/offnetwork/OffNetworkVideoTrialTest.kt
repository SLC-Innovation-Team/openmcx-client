//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.app.offnetwork

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openmcx.client.media.EncodedPicture
import org.openmcx.client.media.VideoCapture
import org.openmcx.client.media.VideoDevices
import org.openmcx.client.media.VideoFormat
import org.openmcx.client.media.VideoRenderer
import org.openmcx.client.offnetwork.OFF_NETWORK_VIDEO_DATAGRAM_BYTES

class OffNetworkVideoTrialTest {
    @Test
    fun sendsCameraPictureOverTheVideoChannelAndClosesBothEndpoints() = runBlocking {
        val nals = listOf(byteArrayOf(0x67, 1), byteArrayOf(0x68, 2), ByteArray(3200) { 0x65 })
        val datagrams = Channel<ByteArray>(Channel.UNLIMITED)
        val rendered = CompletableDeferred<List<ByteArray>>()
        var cameraClosed = false
        var rendererClosed = false
        val devices = object : VideoDevices {
            override fun capture(format: VideoFormat, output: (EncodedPicture) -> Unit): VideoCapture =
                object : VideoCapture {
                    override fun requestKeyFrame() = output(EncodedPicture(nals, 42))
                    override fun close() { cameraClosed = true }
                }

            override fun renderer(): VideoRenderer = object : VideoRenderer {
                override fun render(nals: List<ByteArray>, presentationUs: Long): Boolean {
                    rendered.complete(nals)
                    return true
                }
                override fun close() { rendererClosed = true }
            }
        }
        val sending = TrialChannel(datagrams)
        val receiving = TrialChannel(datagrams)
        val sender = OffNetworkVideoTrial(devices) { sendingVideo ->
            assertTrue(sendingVideo)
            sending
        }
        val receiver = OffNetworkVideoTrial(devices) { sendingVideo ->
            assertTrue(!sendingVideo)
            receiving
        }
        val rx = launch { receiver.receive() }
        val tx = launch { sender.send() }
        try {
            val decoded = withTimeout(3_000) { rendered.await() }
            assertEquals(nals.size, decoded.size)
            nals.zip(decoded).forEach { (expected, actual) -> assertArrayEquals(expected, actual) }
            assertEquals(OFF_NETWORK_VIDEO_DATAGRAM_BYTES, sender.stats.maxDatagram)
            assertEquals(sender.stats.packets, receiver.stats.packets)
            assertEquals(sender.stats.bytes, receiver.stats.bytes)
        } finally {
            tx.cancelAndJoin()
            rx.cancelAndJoin()
            datagrams.cancel()
        }
        assertTrue(cameraClosed && rendererClosed && sending.closed && receiving.closed)
    }

    private class TrialChannel(private val datagrams: Channel<ByteArray>) : OffNetworkDatagramChannel {
        var closed = false
        override fun send(message: ByteArray) { check(datagrams.trySend(message).isSuccess) }
        override suspend fun receive(onMessage: suspend (ByteArray) -> Unit) {
            for (packet in datagrams) onMessage(packet)
        }
        override fun close() { closed = true }
    }
}
