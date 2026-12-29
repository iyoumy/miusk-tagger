package com.youmy.tagger

import com.youmy.tagger.format.decodeId3Segment
import com.youmy.tagger.format.findId3NullTerminator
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

private data class Id3HeaderInfo(
    val version: Int,
    val bodyStart: Long,
    val bodyEnd: Long,
)

private data class Id3FrameRef(
    val position: Long,
    val id: String,
    val size: Int,
)

private data class Id3CommentHeader(
    val language: String,
    val description: String,
)

private data class Id3WritePlan(
    val frames: List<Id3FrameRef>,
    val commentTargetIndex: Int? = null,
    val commentLanguage: String? = null,
)

private fun readId3Info(input: RandomAccessFile, start: Long, limit: Long): Id3HeaderInfo? {
    input.seek(start)
    if (start + 10 > limit || input.readUnsignedByte() != 73 || input.readUnsignedByte() != 68 ||
        input.readUnsignedByte() != 51
    ) return null
    val version = input.readUnsignedByte()
    // Extended headers, unsynchronisation and footer flags need independent transformations.
    require(version in 3..4 && input.readUnsignedShort() == 0)
    val length = input.readSize(true)
    val bodyStart = input.filePointer
    val bodyEnd = bodyStart + length
    require(length <= 64 * 1024 * 1024 && bodyEnd <= limit)
    return Id3HeaderInfo(version, bodyStart, bodyEnd)
}

private fun readId3Frames(input: RandomAccessFile, info: Id3HeaderInfo): List<Id3FrameRef> {
    val sync = info.version == 4
    input.seek(info.bodyStart)
    val frames = mutableListOf<Id3FrameRef>()
    var count = 0
    while (input.filePointer < info.bodyEnd) {
        val pos = input.filePointer
        if (input.readUnsignedByte() == 0) {
            val buf = ByteArray(8192)
            while (input.filePointer < info.bodyEnd) {
                val n = minOf(buf.size.toLong(), info.bodyEnd - input.filePointer).toInt()
                input.readFully(buf, 0, n)
                require((0 until n).all { buf[it].toInt() == 0 })
            }
            break
        }
        input.seek(pos)
        val id = ByteArray(4).also(input::readFully).decodeToString()
        require(++count <= 50000 && id.all { it in 'A'..'Z' || it in '0'..'9' })
        val size = input.readSize(sync)
        require(input.readUnsignedShort() == 0 && size > 0 && input.filePointer + size <= info.bodyEnd)
        frames += Id3FrameRef(pos, id, size)
        input.seek(input.filePointer + size)
    }
    return frames
}

private fun parseCommentHeader(input: RandomAccessFile, ref: Id3FrameRef): Id3CommentHeader? {
    if (ref.size < 5) return null
    val length = minOf(ref.size, 4096)
    val prefix = ByteArray(length).also {
        input.seek(ref.position + 10)
        input.readFully(it)
    }
    val encoding = prefix[0].toInt() and 0xFF
    if (encoding !in 0..3) return null
    val term = findId3NullTerminator(prefix, 4, prefix.size, encoding)
    if (term < 0) return null
    val language = String(prefix, 1, 3, Charsets.ISO_8859_1)
    val description = decodeId3Segment(prefix, 4, term, encoding).trim()
    return Id3CommentHeader(language, description)
}

private fun validateAndPlan(input: RandomAccessFile?, info: Id3HeaderInfo?, edits: TagEdits): Id3WritePlan {
    val frames = if (input != null && info != null) readId3Frames(input, info) else emptyList()
    if ("TDRC" in edits.frames) {
        val values = edits.frames.getValue("TDRC")
        if (values.isNotEmpty()) {
            require(values.size == 1)
            val date = values.single()
            if (info != null && info.version == 3) {
                if (date.length == 7) {
                    throw TagWriteException(
                        "ID3v2.3 cannot store a year-month date without inventing a day",
                        code = "TAG_DATE_PRECISION",
                    )
                }
                if (date.length != 4 && date.length != 10) {
                    throw TagWriteException(
                        "Unsupported release date precision for ID3v2.3",
                        code = "TAG_DATE_PRECISION",
                    )
                }
            }
        }
    }
    if ("COMM" !in edits.frames) return Id3WritePlan(frames)

    val commentRefs = frames.mapIndexedNotNull { index, ref -> if (ref.id == "COMM") index to ref else null }
    if (commentRefs.isEmpty()) return Id3WritePlan(frames)
    if (commentRefs.size > 1) {
        throw TagWriteException(
            "Refusing to edit files with multiple COMM frames",
            code = "TAG_COMMENT_AMBIGUOUS",
        )
    }
    val (index, ref) = commentRefs.single()
    val comment = parseCommentHeader(input!!, ref)
        ?: throw TagWriteException("Cannot identify the COMM frame safely", code = "TAG_COMMENT_AMBIGUOUS")
    if (comment.description.isNotEmpty()) {
        throw TagWriteException(
            "COMM frame has a description and is protected from editing",
            code = "TAG_COMMENT_PROTECTED",
        )
    }
    return Id3WritePlan(frames, index, comment.language)
}

private fun writeId3(input: RandomAccessFile?, out: RandomAccessFile, limit: Long, edits: TagEdits) {
    val start = out.filePointer
    out.writeBytes("ID3")
    var version = 4
    var info: Id3HeaderInfo? = null
    if (input != null) {
        val tagStart = input.filePointer
        info = readId3Info(input, tagStart, limit)
            ?: throw TagWriteException("Cannot read existing ID3 tag")
        version = info.version
    }
    out.writeByte(version)
    out.writeShort(0)
    out.writeInt(0)
    val sync = version == 4
    val plan = validateAndPlan(input, info, edits)
    val replace = edits.frames.keys.toMutableSet()
    replace.remove("COMM")
    if ("TDRC" in replace) replace.addAll(listOf("TYER", "TDAT", "TIME"))
    if ("TDOR" in replace) replace.add("TORY")
    if (edits.patch.pictures != null) replace.add("APIC")

    fun frame(id: String, payload: ByteArray) {
        out.writeBytes(id)
        out.writeSize(payload.size, sync)
        out.writeShort(0)
        out.write(payload)
    }

    val encoding = if (sync) Charsets.UTF_8 else Charsets.UTF_16
    val marker = if (sync) 3.toByte() else 1.toByte()
    if (input != null && info != null) {
        val commentValues = edits.frames["COMM"]
        for ((index, ref) in plan.frames.withIndex()) {
            if (ref.id in replace) continue
            if (ref.id == "COMM" && commentValues != null) {
                val isTarget = index == plan.commentTargetIndex
                if (isTarget) {
                    if (commentValues.isNotEmpty()) {
                        val language = (plan.commentLanguage ?: "und").toByteArray(Charsets.ISO_8859_1)
                        val prefix = language + ByteArray(if (sync) 1 else 2)
                        frame("COMM", byteArrayOf(marker) + prefix + commentValues.single().toByteArray(encoding))
                    }
                } else {
                    input.seek(ref.position)
                    input.copyTo(out, ref.size + 10L)
                }
                continue
            }
            input.seek(ref.position)
            input.copyTo(out, ref.size + 10L)
        }
        input.seek(info.bodyEnd)
    }

    for ((key, values) in edits.frames) {
        if (key == "COMM" || values.isEmpty()) continue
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
    val commentValues = edits.frames["COMM"]
    if (commentValues != null && commentValues.isNotEmpty() && plan.commentTargetIndex == null) {
        val prefix = "und".toByteArray() + ByteArray(if (sync) 1 else 2)
        frame("COMM", byteArrayOf(marker) + prefix + commentValues.single().toByteArray(encoding))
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

internal fun validateMp3Write(input: RandomAccessFile, edits: TagEdits) {
    val tagged = input.length() >= 3 && run {
        input.seek(0)
        input.readUnsignedByte() == 73 && input.readUnsignedByte() == 68 && input.readUnsignedByte() == 51
    }
    if (!tagged) {
        validateAndPlan(null, null, edits)
        return
    }
    val info = readId3Info(input, 0, input.length())
        ?: throw TagWriteException("Cannot read existing ID3 tag")
    validateAndPlan(input, info, edits)
}

internal fun validateWaveWrite(input: RandomAccessFile, edits: TagEdits) {
    fun readLength() = Integer.reverseBytes(input.readInt()).toLong() and 0xffffffffL
    require(input.readInt() == 0x52494646 && readLength() == input.length() - 8 && input.readInt() == 0x57415645)
    var found = false
    var data = false
    var count = 0
    while (input.filePointer < input.length()) {
        require(++count <= 50000)
        val start = input.filePointer
        val id = input.readInt()
        val size = readLength()
        val end = input.filePointer + size
        require(end + size % 2 <= input.length())
        if (id == 0x69643320 || id == 0x49443320) {
            require(!found)
            found = true
            val info = readId3Info(input, start + 8, end)
                ?: throw TagWriteException("Cannot read existing ID3 tag")
            validateAndPlan(input, info, edits)
            input.seek(end + size % 2)
        } else {
            if (id == 0x64617461 && size > 0) data = true
            input.seek(end + size % 2)
        }
    }
    require(data)
    if (!found) validateAndPlan(null, null, edits)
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
