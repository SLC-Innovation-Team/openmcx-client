//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.app.offnetwork

import java.net.Inet4Address
import java.net.InetAddress
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class OffNetworkMonpSignallingTest {
    @Test
    fun voiceAndVideoUseSeparateQueuesOnOneDatagramChannel() = runBlocking {
        val voice = byteArrayOf(0x01, 0, 1, 0x67)
        val video = byteArrayOf(0x16, 0x82.toByte(), 0x42)
        val source = InetAddress.getByName("192.168.49.7") as Inet4Address
        val sent = mutableListOf<ByteArray>()
        val shared = OffNetworkMonpSignalling(object : OffNetworkGroupDatagramChannel {
            override fun send(message: ByteArray) { sent.add(message) }
            override suspend fun receiveFrom(onMessage: suspend (Inet4Address, ByteArray) -> Unit) {
                for (bytes in listOf(video, voice, video, voice)) onMessage(source, bytes)
            }
            override fun close() = Unit
        })
        shared.receive()
        val voices = Channel<ByteArray>(Channel.UNLIMITED)
        val videos = Channel<ByteArray>(Channel.UNLIMITED)
        val listenVoice = launch { shared.voice.receive { voices.send(it) } }
        val listenVideo = launch {
            shared.video.receiveFrom { sender, bytes ->
                assertEquals(source, sender)
                videos.send(bytes)
            }
        }
        try {
            withTimeout(1_000) {
                repeat(2) {
                    assertArrayEquals(voice, voices.receive())
                    assertArrayEquals(video, videos.receive())
                }
            }
            shared.voice.send(voice)
            shared.video.send(video)
            assertEquals(2, sent.size)
            assertArrayEquals(voice, sent[0])
            assertArrayEquals(video, sent[1])
        } finally {
            listenVoice.cancelAndJoin()
            listenVideo.cancelAndJoin()
        }
    }
}
