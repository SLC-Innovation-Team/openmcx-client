//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.offnetwork

/** TS 24.379 Rel-19 §15.1.2: GROUP CALL PROBE, carrying an opaque MCPTT group ID. */
object MonpGroupCallProbe {
    private const val TYPE: Byte = 0x01
    private const val HEADER_BYTES = 3

    fun encode(groupId: ByteArray): ByteArray {
        require(groupId.size in 1..0xffff) { "MONP group ID must contain 1 to 65535 octets" }
        return ByteArray(HEADER_BYTES + groupId.size).also { message ->
            message[0] = TYPE
            message[1] = (groupId.size ushr 8).toByte()
            message[2] = groupId.size.toByte()
            groupId.copyInto(message, destinationOffset = HEADER_BYTES)
        }
    }

    fun decode(message: ByteArray, length: Int = message.size): ByteArray? {
        if (length !in (HEADER_BYTES + 1)..message.size || message[0] != TYPE) return null
        val groupEnd = HEADER_BYTES + message.unsignedShort(1)
        if (groupEnd !in (HEADER_BYTES + 1)..length) return null
        if (!readMonpOptionalElements(message, groupEnd, length)) return null
        return message.copyOfRange(HEADER_BYTES, groupEnd)
    }
}

/** Read the optional IE identifiers and skip their values per TS 24.379 Annex I.2.2.7. */
internal fun readMonpOptionalElements(
    message: ByteArray,
    start: Int,
    end: Int,
    onIdentifier: (Int) -> Unit = {},
): Boolean {
    var offset = start
    while (offset < end) {
        val identifier = message[offset++].toInt() and 0xff
        onIdentifier(identifier)
        if (identifier and 0x80 != 0) continue
        val lengthBytes = if (identifier and 0x78 == 0x78) 2 else 1
        if (end - offset < lengthBytes) return false
        val valueBytes = if (lengthBytes == 2) message.unsignedShort(offset) else message[offset].toInt() and 0xff
        offset += lengthBytes + valueBytes
        if (offset > end) return false
    }
    return true
}

private fun ByteArray.unsignedShort(offset: Int): Int =
    ((this[offset].toInt() and 0xff) shl 8) or (this[offset + 1].toInt() and 0xff)
