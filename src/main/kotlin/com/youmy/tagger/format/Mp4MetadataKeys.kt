package com.youmy.tagger.format

import com.youmy.tagger.TagWarning
import com.youmy.tagger.internal.ChannelReader
import java.nio.channels.FileChannel

/** An ilst item uses a one-based index into keys. Preserve slots for unsupported namespaces. */
internal fun readMp4MetadataKeys(
    channel: FileChannel,
    offset: Long,
    size: Long,
    warnings: MutableList<TagWarning>,
): Map<Int, String> {
    val keys = mutableMapOf<Int, String>()
    fun invalid(): Map<Int, String> {
        warnings += TagWarning("INVALID_MP4_KEYS", "Malformed or oversized MP4 metadata key table")
        return keys
    }
    if (size !in 8L..1_048_576L) return invalid()
    val bytes = ChannelReader.readAt(channel, offset, size.toInt())
    if (bytes.size < 8) return invalid()
    val count = ChannelReader.readUInt32BE(bytes, 4)
    if (count > 10_000) return invalid()
    var pos = 8
    for (index in 1..count.toInt()) {
        if (bytes.size - pos < 8) return invalid()
        val length = ChannelReader.readUInt32BE(bytes, pos)
        if (length < 8 || length > bytes.size - pos) return invalid()
        if (ChannelReader.matchesAscii(bytes, pos + 4, "mdta") && length <= 4104) {
            val name = String(bytes, pos + 8, length.toInt() - 8, Charsets.UTF_8).trim()
            if (name.isNotEmpty()) keys[index] = name
        }
        pos += length.toInt()
    }
    return keys
}
