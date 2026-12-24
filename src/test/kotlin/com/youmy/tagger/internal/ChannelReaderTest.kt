package com.youmy.tagger.internal

import com.youmy.tagger.testutil.withTempChannel
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChannelReaderTest {

    @Test
    fun `readUInt8 and 16 and 24 and 32 handle unsigned high bits without sign extension`() {
        val bytes = byteArrayOf(
            0x80.toByte(),
            0xFF.toByte(),
            0x00,
            0x01,
            0x80.toByte(),
            0x00,
            0xFF.toByte(),
            0xFF.toByte(),
        )

        assertEquals(0x80, ChannelReader.readUInt8(bytes, 0))
        assertEquals(0xFF, ChannelReader.readUInt8(bytes, 1))

        assertEquals(0x80FF, ChannelReader.readUInt16BE(bytes, 0))
        assertEquals(0xFFFF, ChannelReader.readUInt16BE(bytes, 6))
        assertEquals(0xFF80, ChannelReader.readUInt16LE(bytes, 0))
        assertEquals(0x8001, ChannelReader.readUInt16LE(bytes, 3))
        assertEquals(0x8000, ChannelReader.readUInt16LE(byteArrayOf(0x00, 0x80.toByte()), 0))

        assertEquals(0x80FF00, ChannelReader.readUInt24BE(bytes, 0))
        assertEquals(0x00FFFF, ChannelReader.readUInt24BE(bytes, 5))

        assertEquals(0x80FF0001L, ChannelReader.readUInt32BE(bytes, 0))
        assertEquals(0x8000FFFFL, ChannelReader.readUInt32BE(bytes, 4))
        assertEquals(0x0100FF80L, ChannelReader.readUInt32LE(bytes, 0))
        assertEquals(0xFFFF0080L, ChannelReader.readUInt32LE(bytes, 4))

        val allFf = byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())
        assertEquals(0xFFFFFFFFL, ChannelReader.readUInt32BE(allFf, 0))
        assertEquals(0xFFFFFFFFL, ChannelReader.readUInt32LE(allFf, 0))
    }

    @Test
    fun `readInt64BE and readInt64LE handle asymmetric patterns max value and negative values`() {
        val bePattern = byteArrayOf(0x01, 0x23, 0x45, 0x67, 0x89.toByte(), 0xAB.toByte(), 0xCD.toByte(), 0xEF.toByte())
        assertEquals(0x0123456789ABCDEFL, ChannelReader.readInt64BE(bePattern, 0))
        assertEquals(-1167088121787636991L, ChannelReader.readInt64LE(bePattern, 0))

        val maxBe = byteArrayOf(0x7F, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())
        assertEquals(Long.MAX_VALUE, ChannelReader.readInt64BE(maxBe, 0))
        assertEquals(Long.MAX_VALUE, ChannelReader.readInt64LE(maxBe.reversedArray(), 0))

        val negOne = ByteArray(8) { 0xFF.toByte() }
        assertEquals(-1L, ChannelReader.readInt64BE(negOne, 0))
        assertEquals(-1L, ChannelReader.readInt64LE(negOne, 0))
    }

    @Test
    fun `readSyncSafeInt32 masks out MSB bits and computes exact boundaries`() {
        assertEquals(0, ChannelReader.readSyncSafeInt32(byteArrayOf(0, 0, 0, 0), 0))
        assertEquals(127, ChannelReader.readSyncSafeInt32(byteArrayOf(0, 0, 0, 0x7F), 0))
        assertEquals(128, ChannelReader.readSyncSafeInt32(byteArrayOf(0, 0, 1, 0), 0))
        assertEquals(0x0FFFFFFF, ChannelReader.readSyncSafeInt32(byteArrayOf(0x7F, 0x7F, 0x7F, 0x7F), 0))
        // MSB bits set should be ignored
        assertEquals(0, ChannelReader.readSyncSafeInt32(byteArrayOf(0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte()), 0))
        assertEquals(0x0FFFFFFF, ChannelReader.readSyncSafeInt32(byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()), 0))
    }

    @Test
    fun `readAscii and matchesAscii handle bounds safely`() {
        val bytes = "ID3v2".toByteArray(Charsets.ISO_8859_1)
        assertEquals("ID3", ChannelReader.readAscii(bytes, 0, 3))
        assertEquals("", ChannelReader.readAscii(bytes, 0, 0))
        assertEquals("", ChannelReader.readAscii(bytes, 0, -2))
        assertEquals("", ChannelReader.readAscii(bytes, -1, 2))
        assertEquals("", ChannelReader.readAscii(bytes, 3, 5))

        assertTrue(ChannelReader.matchesAscii(bytes, 0, "ID3"))
        assertTrue(ChannelReader.matchesAscii(bytes, 3, "v2"))
        assertFalse(ChannelReader.matchesAscii(bytes, 0, "id3"))
        assertFalse(ChannelReader.matchesAscii(bytes, -1, "ID3"))
        assertFalse(ChannelReader.matchesAscii(bytes, 3, "v2x"))
    }

    @Test
    fun `readAt and positional numeric helpers clamp at EOF and handle invalid bounds`() {
        val data = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09)
        withTempChannel(data) { ch, size ->
            assertEquals(9L, size)
            assertContentEquals(ByteArray(0), ChannelReader.readAt(ch, -1L, 4))
            assertContentEquals(ByteArray(0), ChannelReader.readAt(ch, 0L, 0))
            assertContentEquals(ByteArray(0), ChannelReader.readAt(ch, 0L, -5))
            assertContentEquals(ByteArray(0), ChannelReader.readAt(ch, 9L, 4))
            assertContentEquals(ByteArray(0), ChannelReader.readAt(ch, 100L, 4))
            // Partial read clamped to EOF
            assertContentEquals(byteArrayOf(0x07, 0x08, 0x09), ChannelReader.readAt(ch, 6L, 10))

            // Positional reads are independent
            assertEquals(0x01020304L, ChannelReader.readUInt32BEAt(ch, 0L))
            assertEquals(0x04030201L, ChannelReader.readUInt32LEAt(ch, 0L))
            assertEquals(0x0102030405060708L, ChannelReader.readInt64BEAt(ch, 0L))
            assertEquals(0x0807060504030201L, ChannelReader.readInt64LEAt(ch, 0L))
            // Second read at same offset still succeeds
            assertEquals(0x02030405L, ChannelReader.readUInt32BEAt(ch, 1L))

            // Short EOF returns null
            assertNull(ChannelReader.readUInt32BEAt(ch, 6L))
            assertNull(ChannelReader.readUInt32LEAt(ch, 6L))
            assertNull(ChannelReader.readInt64BEAt(ch, 2L))
            assertNull(ChannelReader.readInt64LEAt(ch, 2L))
        }
    }
}
