//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.offnetwork

import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

/** TS 24.281 §17.1.4 GROUP CALL ACCEPT for a basic MCVideo group call. */
internal data class MonpVideoGroupAccept(val callId: Int, val groupId: String, val userId: String) {
    fun encode(): ByteArray {
        require(callId in 0..0xffff)
        val fields = listOf(groupId, userId).map { value -> value.encodeToByteArray() }
        val innerLength = 4 + fields.sumOf { 2 + it.size }
        require(innerLength < OFF_NETWORK_VIDEO_DATAGRAM_BYTES && fields.all { it.isNotEmpty() })
        val inner = ByteBuffer.allocate(innerLength).apply {
            put(TYPE)
            putShort(callId.toShort())
            put(BASIC_GROUP_CALL)
            for (field in fields) {
                putShort(field.size.toShort())
                put(field)
            }
        }
        return MonpVideoCarrier.wrap(inner.array())
    }

    companion object {
        private val TYPE = 0x83.toByte()
        private const val BASIC_GROUP_CALL: Byte = 0x01

        fun decode(message: ByteArray): MonpVideoGroupAccept? {
            val payload = MonpVideoCarrier.unwrap(message, TYPE) ?: return null
            val input = ByteBuffer.wrap(payload)
            return try {
                input.get()
                val callId = input.short.toInt() and 0xffff
                if (input.get() != BASIC_GROUP_CALL) return null
                val group = input.getLv()
                val user = input.getLv()
                if (input.hasRemaining() || group.isBlank() || user.isBlank()) return null
                MonpVideoGroupAccept(callId, group, user)
            } catch (_: BufferUnderflowException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: CharacterCodingException) {
                null
            }
        }

        private fun ByteBuffer.getLv(): String {
            val size = short.toInt() and 0xffff
            require(size in 1..remaining())
            return ByteArray(size).also { get(it) }.decodeToString(throwOnInvalidSequence = true)
        }
    }
}
