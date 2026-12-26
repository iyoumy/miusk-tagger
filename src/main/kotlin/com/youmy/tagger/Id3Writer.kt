package com.youmy.tagger

import java.io.RandomAccessFile

private fun RandomAccessFile.readSize(syncSafe: Boolean): Int {
    if (!syncSafe) return readInt()
    var size = 0
    repeat(4) {
        val b = readUnsignedByte()
        require(b < 128)
        size = (size shl 7) or b
    }
    return size
}

private fun RandomAccessFile.writeSize(size: Int, syncSafe: Boolean) {
    require(size in 0..0x0fffffff)
    if (syncSafe) for (shift in 21 downTo 0 step 7) writeByte((size ushr shift) and 127)
    else writeInt(size)
}

private fun writeId3(input: RandomAccessFile?, out: RandomAccessFile, limit: Long, edits: TagEdits) {
    val start = out.filePointer
    out.writeBytes("ID3")
    var version = 4
    var end = 0L
    if (input != null) {
        require(input.readUnsignedByte() == 73 && input.readUnsignedByte() == 68 && input.readUnsignedByte() == 51)
        version = input.readUnsignedByte()
        // Extended headers, unsynchronisation and footer flags need independent transformations.
        require(version in 3..4 && input.readUnsignedShort() == 0)
        val length = input.readSize(true)
        end = input.filePointer + length
        require(length <= 64 * 1024 * 1024 && end <= limit)
    }
    out.writeByte(version)
    out.writeShort(0)
    out.writeInt(0)
    val sync = version == 4
    val replace = edits.frames.keys.toMutableSet()
    if ("TDRC" in replace) replace.addAll(listOf("TYER", "TDAT", "TIME"))
    if ("TDOR" in replace) replace.add("TORY")
    if ("USLT" in replace) replace.add("SYLT")
    if (edits.patch.pictures != null) replace.add("APIC")
    if (input != null) {
        var count = 0
        while (input.filePointer < end) {
            val pos = input.filePointer
            if (input.readUnsignedByte() == 0) {
                val buf = ByteArray(8192)
                while (input.filePointer < end) {
                    val n = minOf(buf.size.toLong(), end - input.filePointer).toInt()
                    input.readFully(buf, 0, n)
                    require((0 until n).all { buf[it].toInt() == 0 })
                }
                break
            }
            input.seek(pos)
            val id = ByteArray(4).also(input::readFully).decodeToString()
            require(++count <= 50000 && id.all { it in 'A'..'Z' || it in '0'..'9' })
            val size = input.readSize(sync)
            require(input.readUnsignedShort() == 0 && size > 0 && input.filePointer + size <= end)
            if (id in replace) input.seek(input.filePointer + size)
            else {
                input.seek(pos)
                input.copyTo(out, size + 10L)
            }
        }
    }
    fun frame(id: String, payload: ByteArray) {
        out.writeBytes(id)
        out.writeSize(payload.size, sync)
        out.writeShort(0)
        out.write(payload)
    }
    val encoding = if (sync) Charsets.UTF_8 else Charsets.UTF_16
    val marker = if (sync) 3.toByte() else 1.toByte()
    for ((key, values) in edits.frames) {
        if (values.isEmpty()) continue
        var id = key
        if (!sync && key == "TDOR") id = "TORY"
        if (!sync && key == "TDRC") {
            val date = values.single()
            require(date.length == 4 || date.length == 10)
            frame("TYER", byteArrayOf(marker) + date.take(4).toByteArray(encoding))
            if (date.length == 10) frame("TDAT", byteArrayOf(marker) + (date.takeLast(2) + date.substring(5, 7)).toByteArray(encoding))
            continue
        }
        val prefix = if (id == "COMM" || id == "USLT")
            "und".toByteArray() + ByteArray(if (sync) 1 else 2) else byteArrayOf()
        frame(id, byteArrayOf(marker) + prefix + values.joinToString(if (sync) "\u0000" else "\u0000\uFEFF").toByteArray(encoding))
    }
    edits.patch.pictures?.forEach {
        frame("APIC", byteArrayOf(0) + it.mimeType.toByteArray() + byteArrayOf(0, 3, 0) + it.data)
    }
    val finish = out.filePointer
    require(finish - start - 10 <= 64 * 1024 * 1024)
    out.seek(start + 6)
    out.writeSize((finish - start - 10).toInt(), true)
    out.seek(finish)
}

internal fun rewriteMp3(input: RandomAccessFile, out: RandomAccessFile, edits: TagEdits) {
    val tagged = input.readInt() ushr 8 == 0x494433
    input.seek(0)
    writeId3(if (tagged) input else null, out, input.length(), edits)
    val audio = input.filePointer
    require((input.readUnsignedShort() and 0xffe0) == 0xffe0)
    input.seek(audio)
    input.copyTo(out)
}

internal fun rewriteWave(input: RandomAccessFile, out: RandomAccessFile, edits: TagEdits) {
    fun readLength() = Integer.reverseBytes(input.readInt()).toLong() and 0xffffffffL
    require(input.readInt() == 0x52494646 && readLength() == input.length() - 8 && input.readInt() == 0x57415645)
    out.writeBytes("RIFF")
    out.writeInt(0)
    out.writeBytes("WAVE")
    fun chunk(old: RandomAccessFile?, limit: Long) {
        out.writeBytes("id3 ")
        val sizePos = out.filePointer
        out.writeInt(0)
        writeId3(old, out, limit, edits)
        val size = (out.filePointer - sizePos - 4).toInt()
        out.seek(sizePos)
        out.writeInt(Integer.reverseBytes(size))
        out.seek(out.length())
        if (size % 2 == 1) out.writeByte(0)
    }
    var found = false
    var data = false
    var count = 0
    while (input.filePointer < input.length()) {
        require(++count <= 50000)
        val start = input.filePointer
        val id = input.readInt()
        val size = readLength()
        val end = input.filePointer + size
        if (id == 0x4c495354 && size >= 4 && input.readInt() == 0x494e464f) {
            require(end + size % 2 <= input.length())
            rewriteInfo(input, out, end, edits)
        } else if (id == 0x69643320 || id == 0x49443320) {
            require(!found)
            found = true
            chunk(input, end)
            require(input.filePointer == end && end + size % 2 <= input.length())
            input.seek(end + size % 2)
        } else {
            if (id == 0x64617461 && size > 0) data = true
            input.seek(start)
            input.copyTo(out, 8 + size + size % 2)
        }
    }
    require(data)
    if (!found) chunk(null, 0)
    require(out.length() - 8 <= 0xffffffffL)
    out.seek(4)
    out.writeInt(Integer.reverseBytes((out.length() - 8).toInt()))
}

// Remove stale RIFF fallback values for fields now owned by the ID3 chunk.
private fun rewriteInfo(input: RandomAccessFile, out: RandomAccessFile, end: Long, edits: TagEdits) {
    val fields = mapOf("INAM" to "TIT2", "IART" to "TPE1", "IPRD" to "TALB", "IGNR" to "TCON",
        "ICRD" to "TDRC", "ICMT" to "COMM", "ITRK" to "TRCK", "IPRT" to "TRCK")
    out.writeBytes("LIST")
    val sizePos = out.filePointer
    out.writeInt(0)
    out.writeBytes("INFO")
    var count = 0
    while (input.filePointer < end) {
        require(++count <= 50000)
        val start = input.filePointer
        val id = ByteArray(4).also(input::readFully).decodeToString()
        val len = Integer.reverseBytes(input.readInt()).toLong() and 0xffffffffL
        val next = input.filePointer + len + len % 2
        require(next <= end)
        if (fields[id] in edits.frames) input.seek(next)
        else {
            input.seek(start)
            input.copyTo(out, next - start)
        }
    }
    val size = out.filePointer - sizePos - 4
    out.seek(sizePos)
    out.writeInt(Integer.reverseBytes(size.toInt()))
    out.seek(out.length())
}
