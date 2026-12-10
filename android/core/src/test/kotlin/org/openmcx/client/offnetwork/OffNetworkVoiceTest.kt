//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.offnetwork

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openmcx.client.mcptt.RemoteMedia
import org.openmcx.client.media.AmrWb
import org.openmcx.client.media.AudioDevices
import org.openmcx.client.media.AudioSink
import org.openmcx.client.media.AudioSource
import org.openmcx.client.media.RtpPacket
import org.openmcx.client.media.SpeechCodecFactory
import org.openmcx.client.media.SpeechDecoder
import org.openmcx.client.media.SpeechEncoder

class OffNetworkVoiceTest {
    @Test fun microphoneStartsWithCaptureAndProducesSequencedAmrWbRtp() = runBlocking {
        val audio = TestAudio()
        val sent = Channel<ByteArray>(Channel.UNLIMITED)
        val ended = CompletableDeferred<Long>()
        val firstPacketCount = AtomicInteger()
        val voice = OffNetworkVoice(this, audio, TestCodec, media(), 42, { sent.trySend(it) },
            onCaptureEnded = { id, _ -> ended.complete(id) }, onPlayoutError = { error(it) })
        try {
            assertEquals(0, audio.sources.get())
            voice.startCapture { firstPacketCount.incrementAndGet() }
            withTimeout(3000) {
                val first = RtpPacket.parse(sent.receive())!!
                val second = RtpPacket.parse(sent.receive())!!
                assertEquals(96, first.payloadType)
                assertEquals(42L, first.ssrc)
                assertTrue(first.marker)
                assertFalse(second.marker)
                assertEquals((first.sequence + 1) and 0xffff, second.sequence)
                assertEquals((first.timestamp + 320) and 0xffffffffL, second.timestamp)
                assertEquals(FRAME, AmrWb.unpack(first.payload, octetAligned = false).single())
                val id = ended.await()
                assertEquals(1, firstPacketCount.get())
                assertTrue(voice.isCurrentCapture(id))
                assertEquals(1, audio.closedSources.get())
                voice.stopCapture()
                assertFalse(voice.isCurrentCapture(id))
            }
        } finally {
            voice.close()
        }
    }

    @Test fun parsesRemoteSpeechUsingTheSdpAndStartsPlayoutAfterBuffering() = runBlocking {
        val audio = TestAudio()
        val voice = OffNetworkVoice(this, audio, TestCodec, media(octetAligned = true), 42, {},
            onCaptureEnded = { _, reason -> error(reason) }, onPlayoutError = { error(it) })
        try {
            val payload = AmrWb.pack(listOf(FRAME), octetAligned = true)
            val packet = RtpPacket(96, 7, 1000, 43, payload, marker = true)
            assertNull(voice.decode(packet.copy(payloadType = 97).encode()))
            assertNull(voice.decode(packet.copy(ssrc = 42).encode()))
            assertNull(voice.decode(packet.copy(payload = byteArrayOf()).encode()))
            val first = voice.decode(packet.encode())!!
            val second = voice.decode(packet.copy(sequence = 8, timestamp = 1320, marker = false).encode())!!
            assertEquals(FRAME, first.frames.single())
            voice.play(first, 100)
            voice.play(second, 120)
            withTimeout(3000) { audio.written.await() }
            assertEquals(0, audio.sources.get())
        } finally {
            voice.close()
        }
    }

    @Test fun bothListenersPlayTheSameRtpIncludingTheOneJoiningMidBurst() = runBlocking {
        val talker = OffNetworkFloor(42, "alice")
        val listeners = listOf(OffNetworkFloor(43, "bob"), OffNetworkFloor(44, "carol"))
        val audio = List(2) { TestAudio() }
        val voice = audio.mapIndexed { index, devices ->
            OffNetworkVoice(this, devices, TestCodec, media(), 43L + index, {},
                onCaptureEnded = { _, reason -> error(reason) }, onPlayoutError = { error(it) })
        }
        try {
            talker.press(0)
            talker.onTimer(40)
            talker.onTimer(80)
            val taken = checkNotNull(talker.onTimer(120))
            listeners.first().receive(taken, 125)
            assertEquals(OffNetworkFloor.State.Free, listeners.last().state)

            val payload = AmrWb.pack(listOf(FRAME), octetAligned = false)
            repeat(2) { frame ->
                val packet = RtpPacket(96, 7 + frame, 1000L + 320 * frame, 42, payload, marker = false).encode()
                val arrivalMs = 200L + 20 * frame
                for (i in listeners.indices) {
                    val speech = checkNotNull(voice[i].decode(packet))
                    assertTrue(listeners[i].receiveMedia(speech.ssrc, arrivalMs))
                    voice[i].play(speech, arrivalMs)
                }
            }
            withTimeout(3000) { audio.forEach { it.written.await() } }
            val release = checkNotNull(talker.release(250))
            listeners.forEach {
                assertEquals(42L, (it.state as OffNetworkFloor.State.Busy).holder.ssrc)
                it.receive(release, 255)
                assertEquals(OffNetworkFloor.State.Free, it.state)
            }
            audio.forEach { assertEquals(0, it.sources.get()) }
        } finally {
            voice.forEach { it.close() }
        }
    }

    private fun media(octetAligned: Boolean = false) =
        RemoteMedia("239.255.24.37", 49000, 49002, 96, octetAligned, 42, null)

    private class TestAudio : AudioDevices {
        val sources = AtomicInteger()
        val closedSources = AtomicInteger()
        val written = CompletableDeferred<Unit>()

        override fun source(duplex: Boolean): AudioSource {
            sources.incrementAndGet()
            return object : AudioSource {
                private var frames = 0
                override fun read(frame: ShortArray) = frames++ < 2
                override fun close() { closedSources.incrementAndGet() }
            }
        }

        override fun sink(): AudioSink = object : AudioSink {
            override fun write(frame: ShortArray) { written.complete(Unit) }
            override fun close() = Unit
        }
    }

    private object TestCodec : SpeechCodecFactory {
        override fun encoder(mode: Int): SpeechEncoder = object : SpeechEncoder {
            override fun encode(pcm: ShortArray): AmrWb.Frame = FRAME
            override fun close() = Unit
        }

        override fun decoder(): SpeechDecoder = object : SpeechDecoder {
            override fun decode(frame: AmrWb.Frame?) = ShortArray(AmrWb.FRAME_SAMPLES)
            override fun close() = Unit
        }
    }

    companion object {
        private val FRAME = AmrWb.Frame(0, true, ByteArray(17))
    }
}
