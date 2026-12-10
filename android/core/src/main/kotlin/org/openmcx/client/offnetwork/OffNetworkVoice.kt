//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.offnetwork

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.random.Random
import org.openmcx.client.mcptt.RemoteMedia
import org.openmcx.client.media.AmrWb
import org.openmcx.client.media.AudioDevices
import org.openmcx.client.media.JitterBuffer
import org.openmcx.client.media.RtpPacket
import org.openmcx.client.media.SpeechCodecFactory

/** RTP speech for an off-network session. The floor owner drives capture and admits packets for playout. */
class OffNetworkVoice(
    private val scope: CoroutineScope,
    private val audio: AudioDevices,
    private val codecs: SpeechCodecFactory,
    private val media: RemoteMedia,
    private val ssrc: Long,
    private val send: (ByteArray) -> Unit,
    private val onCaptureEnded: (Long, String) -> Unit,
    private val onPlayoutError: (String) -> Unit,
) {
    data class Speech(val ssrc: Long, val timestamp: Long, val marker: Boolean, val frames: List<AmrWb.Frame>)

    // Warm up the encoder when the call starts. The microphone is opened only by startCapture().
    private val encoder = codecs.encoder(AmrWb.sendMode(2, media.modeSet))
    private var sequence = Random.nextInt(0x10000)
    private val timestampBase = Random.nextLong(0x100000000L)
    private val clockBaseNs = System.nanoTime()
    private var sampleOffset = 0L
    private var nextCaptureId = 0L
    private var captureId: Long? = null
    private var capture: Job? = null
    private var playout: Job? = null
    private var receivingSsrc: Long? = null
    private var jitter: JitterBuffer? = null
    @Volatile private var playoutFailed = false

    fun startCapture(onFirstPacketSent: () -> Unit = {}) {
        check(captureId == null) { "Off-network microphone is already active" }
        val id = ++nextCaptureId
        captureId = id
        capture = scope.launch(Dispatchers.IO) {
            try {
                captureSpeech(onFirstPacketSent)
                onCaptureEnded(id, "Microphone stopped")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                onCaptureEnded(id, error.message ?: "Audio input failed")
            }
        }
    }

    fun isCurrentCapture(id: Long) = captureId == id

    suspend fun stopCapture() {
        captureId = null
        capture?.cancelAndJoin()
        capture = null
    }

    private suspend fun captureSpeech(onFirstPacketSent: () -> Unit) {
        val context = currentCoroutineContext()
        context.ensureActive()
        audio.source(duplex = false).use { microphone ->
            val pcm = ShortArray(AmrWb.FRAME_SAMPLES)
            var first = true
            val elapsedFrames = (System.nanoTime() - clockBaseNs) / FRAME_NS
            sampleOffset = maxOf(sampleOffset, elapsedFrames * AmrWb.FRAME_SAMPLES)
            while (context.isActive && microphone.read(pcm)) {
                context.ensureActive()
                val frame = encoder.encode(pcm)
                val timestamp = (timestampBase + sampleOffset) and 0xffffffffL
                sampleOffset += AmrWb.FRAME_SAMPLES
                if (frame.ft == AmrWb.FT_NO_DATA) continue
                val payload = AmrWb.pack(listOf(frame), media.octetAligned)
                context.ensureActive()
                send(RtpPacket(media.payloadType, sequence, timestamp, ssrc, payload, first).encode())
                sequence = (sequence + 1) and 0xffff
            if (first) {
                first = false
                onFirstPacketSent()
            }
            }
        }
        context.ensureActive()
    }

    fun decode(data: ByteArray): Speech? {
        val rtp = RtpPacket.parse(data) ?: return null
        if (rtp.payloadType != media.payloadType || rtp.ssrc == ssrc) return null
        val frames = try {
            AmrWb.unpack(rtp.payload, media.octetAligned)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (frames.none { it.ft != AmrWb.FT_NO_DATA }) return null
        return Speech(rtp.ssrc, rtp.timestamp, rtp.marker, frames)
    }

    suspend fun play(speech: Speech, arrivalMs: Long) {
        if (playoutFailed) return
        if (playout?.isActive == true && receivingSsrc == speech.ssrc) {
            val buffer = checkNotNull(jitter)
            if (speech.marker) buffer.reset()
            buffer.push(speech.timestamp, speech.frames, arrivalMs)
            return
        }
        stopPlayout()
        receivingSsrc = speech.ssrc
        val buffer = JitterBuffer().also { it.push(speech.timestamp, speech.frames, arrivalMs) }
        jitter = buffer
        playout = scope.launch(Dispatchers.IO) {
            try {
                playFrames(buffer)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                playoutFailed = true
                onPlayoutError(error.message ?: "Audio playback failed")
            }
        }
    }

    private suspend fun playFrames(buffer: JitterBuffer) {
        codecs.decoder().use { decoder ->
            audio.sink().use { speaker ->
                var silentFrames = 0
                var next = System.nanoTime()
                while (currentCoroutineContext().isActive && silentFrames < 50) {
                    when (val sample = buffer.pull()) {
                        is JitterBuffer.Pull.Frame -> {
                            silentFrames = 0
                            speaker.write(decoder.decode(sample.frame))
                        }
                        JitterBuffer.Pull.Lost -> {
                            silentFrames = 0
                            speaker.write(decoder.decode(null))
                        }
                        JitterBuffer.Pull.Silence -> silentFrames++
                    }
                    next += FRAME_NS
                    delay(((next - System.nanoTime()) / 1_000_000L).coerceAtLeast(0))
                }
            }
        }
    }

    suspend fun stopPlayout() {
        playout?.cancelAndJoin()
        playout = null
        receivingSsrc = null
        jitter = null
    }

    suspend fun close() {
        stopCapture()
        stopPlayout()
        encoder.close()
    }

    companion object {
        private const val FRAME_NS = 20_000_000L
    }
}
