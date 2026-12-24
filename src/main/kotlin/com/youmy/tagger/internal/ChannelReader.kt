package com.youmy.tagger.internal

import java.nio.ByteBuffer
import java.nio.channels.FileChannel

internal object ChannelReader {
    fun readAt(channel: FileChannel, offset: Long, length: Int): ByteArray {
        if (length <= 0 || offset < 0L) return ByteArray(0)
        val fileSize = channel.size()
        if (offset >= fileSize) return ByteArray(0)
        val actualLen = minOf(length.toLong(), fileSize - offset).toInt()
        val buf = ByteBuffer.allocate(actualLen)
        var pos = offset
        while (buf.hasRemaining()) {
            val n = channel.read(buf, pos)
            if (n <= 0) break
            pos += n
        }
        return if (buf.position() == actualLen) buf.array() else buf.array().copyOf(buf.position())
    }

    fun readUInt8(bytes: ByteArray, offset: Int): Int =
        bytes[offset].toInt() and 0xFF

    fun readUInt16BE(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 8) or
            (bytes[offset + 1].toInt() and 0xFF)

    fun readUInt16LE(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    fun readUInt24BE(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            (bytes[offset + 2].toInt() and 0xFF)

    fun readUInt32BE(bytes: ByteArray, offset: Int): Long =
        ((bytes[offset].toLong() and 0xFFL) shl 24) or
            ((bytes[offset + 1].toLong() and 0xFFL) shl 16) or
            ((bytes[offset + 2].toLong() and 0xFFL) shl 8) or
            (bytes[offset + 3].toLong() and 0xFFL)

    fun readUInt32LE(bytes: ByteArray, offset: Int): Long =
        (bytes[offset].toLong() and 0xFFL) or
            ((bytes[offset + 1].toLong() and 0xFFL) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFFL) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFFL) shl 24)

    fun readInt32LE(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    fun readInt64BE(bytes: ByteArray, offset: Int): Long {
        var value = 0L
        for (i in 0 until 8) {
            value = (value shl 8) or (bytes[offset + i].toLong() and 0xFFL)
        }
        return value
    }

    fun readInt64LE(bytes: ByteArray, offset: Int): Long {
        var value = 0L
        for (i in 0 until 8) {
            value = value or ((bytes[offset + i].toLong() and 0xFFL) shl (i * 8))
        }
        return value
    }

    fun readSyncSafeInt32(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0x7F) shl 21) or
            ((bytes[offset + 1].toInt() and 0x7F) shl 14) or
            ((bytes[offset + 2].toInt() and 0x7F) shl 7) or
            (bytes[offset + 3].toInt() and 0x7F)

    fun readAscii(bytes: ByteArray, offset: Int, length: Int): String {
        if (length <= 0 || offset < 0 || offset + length > bytes.size) return ""
        return String(bytes, offset, length, Charsets.ISO_8859_1)
    }

    fun matchesAscii(bytes: ByteArray, offset: Int, expected: String): Boolean {
        if (offset < 0 || offset + expected.length > bytes.size) return false
        for (i in expected.indices) {
            if ((bytes[offset + i].toInt() and 0xFF) != expected[i].code) return false
        }
        return true
    }

    fun readUInt32BEAt(channel: FileChannel, offset: Long): Long? {
        val bytes = readAt(channel, offset, 4)
        return if (bytes.size == 4) readUInt32BE(bytes, 0) else null
    }

    fun readUInt32LEAt(channel: FileChannel, offset: Long): Long? {
        val bytes = readAt(channel, offset, 4)
        return if (bytes.size == 4) readUInt32LE(bytes, 0) else null
    }

    fun readInt64BEAt(channel: FileChannel, offset: Long): Long? {
        val bytes = readAt(channel, offset, 8)
        return if (bytes.size == 8) readInt64BE(bytes, 0) else null
    }

    fun readInt64LEAt(channel: FileChannel, offset: Long): Long? {
        val bytes = readAt(channel, offset, 8)
        return if (bytes.size == 8) readInt64LE(bytes, 0) else null
    }
}
