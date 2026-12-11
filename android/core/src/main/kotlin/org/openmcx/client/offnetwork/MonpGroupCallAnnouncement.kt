//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.offnetwork

import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

/** TS 24.379 §15.1.3 GROUP CALL ANNOUNCEMENT for a basic group call. */
data class MonpGroupCallAnnouncement(
    val callId: Int,
    val refreshIntervalMs: Int,
    val startTimeSeconds: Long,
    val lastTypeChangeSeconds: Long,
    val groupId: String,
    val sdp: String,
    val originatingUserId: String,
    val lastTypeChangeUserId: String,
    val confirmMode: Boolean = false,
    val probeResponse: Boolean = false,
) {
    fun encode(): ByteArray = encodeForType(TYPE)

    internal fun encodeForType(type: Byte): ByteArray {
        require(callId in 0..0xffff && refreshIntervalMs in 1..0xffff)
        require(startTimeSeconds in 0..MAX_TIMESTAMP && lastTypeChangeSeconds in 0..MAX_TIMESTAMP)
        val elements = listOf(groupId, sdp, originatingUserId, lastTypeChangeUserId).map { value ->
            value.encodeToByteArray().also { require(it.size in 1..0xffff) { "Invalid MONP LV-E length" } }
        }
        val length = FIXED_BYTES + elements.sumOf { 2 + it.size } +
            (if (confirmMode) 1 else 0) + (if (probeResponse) 1 else 0)
        return ByteBuffer.allocate(length).apply {
            put(type)
            putShort(callId.toShort())
            put(BASIC_GROUP_CALL)
            putShort(refreshIntervalMs.toShort())
            putTime(startTimeSeconds)
            putTime(lastTypeChangeSeconds)
            for (bytes in elements) {
                putShort(bytes.size.toShort())
                put(bytes)
            }
            if (confirmMode) put(CONFIRM_MODE.toByte())
            if (probeResponse) put(PROBE_RESPONSE.toByte())
        }.array()
    }

    companion object {
        private const val TYPE: Byte = 0x02
        private const val BASIC_GROUP_CALL: Byte = 0x01
        private const val FIXED_BYTES = 16
        private const val MAX_TIMESTAMP = 0xffffffffffL
        private const val CONFIRM_MODE = 0x80
        private const val PROBE_RESPONSE = 0x81

        fun decode(message: ByteArray): MonpGroupCallAnnouncement? = decodeForType(message, TYPE)

        internal fun decodeForType(message: ByteArray, type: Byte): MonpGroupCallAnnouncement? {
            val input = ByteBuffer.wrap(message)
            try {
                if (input.get() != type) return null
                val callId = input.short.toInt() and 0xffff
                if (input.get() != BASIC_GROUP_CALL) return null
                val refreshInterval = input.short.toInt() and 0xffff
                if (refreshInterval == 0) return null
                val start = input.getTime()
                val typeChange = input.getTime()
                val group = input.getLv()
                val sdp = input.getLv()
                val originatingUser = input.getLv()
                val typeChangeUser = input.getLv()
                var confirmMode = false
                var probeResponse = false
                val valid = readMonpOptionalElements(message, input.position(), input.limit()) { identifier ->
                    when (identifier) {
                        CONFIRM_MODE -> confirmMode = true
                        PROBE_RESPONSE -> probeResponse = true
                    }
                }
                if (!valid) return null
                return MonpGroupCallAnnouncement(
                    callId, refreshInterval, start, typeChange, group, sdp,
                    originatingUser, typeChangeUser, confirmMode, probeResponse,
                )
            } catch (_: BufferUnderflowException) {
                return null
            } catch (_: IllegalArgumentException) {
                return null
            } catch (_: CharacterCodingException) {
                return null
            }
        }

        private fun ByteBuffer.getLv(): String {
            val size = short.toInt() and 0xffff
            require(size in 1..remaining())
            return ByteArray(size).also { get(it) }.decodeToString(throwOnInvalidSequence = true)
        }

        private fun ByteBuffer.getTime(): Long = ((get().toLong() and 0xff) shl 32) or (int.toLong() and 0xffffffffL)

        private fun ByteBuffer.putTime(seconds: Long) {
            put((seconds ushr 32).toByte())
            putInt(seconds.toInt())
        }
    }
}
