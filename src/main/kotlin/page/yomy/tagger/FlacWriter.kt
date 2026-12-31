package page.yomy.tagger

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal fun rewriteFlac(input: RandomAccessFile, out: RandomAccessFile, edits: TagEdits) {
    require(input.readInt() == 0x664c6143)
    out.writeBytes("fLaC")
    var found = false
    var count = 0
    fun block(type: Int, bytes: ByteArray, last: Boolean = false) {
        require(bytes.size <= 0xffffff)
        out.writeInt(((type or if (last) 128 else 0) shl 24) or bytes.size)
        out.write(bytes)
    }
    // Append a final block ourselves, preserving stream info and unknown blocks byte for byte.
    do {
        val header = input.readInt()
        val type = (header ushr 24) and 127
        val size = header and 0xffffff
        require(++count <= 4096 && type != 127)
        if (count == 1) require(type == 0 && size == 34) else require(type != 0)
        when {
            type == 1 && size == 0 -> Unit
            type == 4 -> {
                require(!found)
                found = true
                block(4, mergeComments(ByteArray(size).also(input::readFully), edits))
            }
            type == 6 && edits.patch.pictures != null -> require(input.skipBytes(size) == size)
            else -> {
                out.writeInt(header and Int.MAX_VALUE)
                input.copyTo(out, size.toLong())
            }
        }
    } while (header >= 0)
    require(input.filePointer < input.length())
    if (!found) block(4, mergeComments(null, edits))
    edits.patch.pictures?.forEach { pic ->
        val data = ByteArrayOutputStream()
        DataOutputStream(data).apply {
            writeInt(pic.pictureType.id3Code)
            writeInt(pic.mimeType.length)
            writeBytes(pic.mimeType)
            writeInt(0)
            writeInt(pic.width ?: 0)
            writeInt(pic.height ?: 0)
            writeLong(0)
            writeInt(pic.data.size)
            write(pic.data)
        }
        block(6, data.toByteArray())
    }
    block(1, byteArrayOf(), last = true)
    input.copyTo(out)
}

private fun mergeComments(old: ByteArray?, edits: TagEdits): ByteArray {
    val input = old?.let { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN) }
    fun ByteBuffer.entry(): ByteArray {
        val n = int
        require(n in 0..remaining())
        return ByteArray(n).also { get(it) }
    }
    val vendor = input?.entry() ?: "Miusk".toByteArray()
    val entries = mutableListOf<ByteArray>()
    if (input != null) {
        repeat(input.int.also { require(it in 0..50000) }) {
            val entry = input.entry()
            val key = entry.decodeToString().substringBefore('=').trim().uppercase()
            if (key !in edits.comments) entries.add(entry)
        }
        require(!input.hasRemaining())
    }
    edits.comments.forEach { (key, values) -> values.forEach { entries.add("$key=$it".toByteArray()) } }
    val size = 8L + vendor.size + entries.sumOf { 4L + it.size }
    require(size <= 0xffffff && entries.size <= 50000)
    return ByteBuffer.allocate(size.toInt()).order(ByteOrder.LITTLE_ENDIAN).apply {
        putInt(vendor.size).put(vendor).putInt(entries.size)
        entries.forEach { putInt(it.size).put(it) }
    }.array()
}
