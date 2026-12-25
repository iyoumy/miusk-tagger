package com.youmy.tagger.internal

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TagParsingUtilsTest {

    @Test
    fun `parseFraction handles valid edge zero negative and malformed inputs`() {
        assertEquals(3 to 12, TagParsingUtils.parseFraction("3/12"))
        assertEquals(3 to 12, TagParsingUtils.parseFraction("  03 / 012  "))
        assertEquals(5 to null, TagParsingUtils.parseFraction("5"))
        assertEquals(0 to 10, TagParsingUtils.parseFraction("0/10"))
        assertEquals(3 to null, TagParsingUtils.parseFraction("3/0"))
        assertEquals(null to 10, TagParsingUtils.parseFraction("/10"))
        assertEquals(null to null, TagParsingUtils.parseFraction("-1/-2"))
        assertEquals(null to null, TagParsingUtils.parseFraction(""))
        assertEquals(null to null, TagParsingUtils.parseFraction(null))
        assertEquals(null to null, TagParsingUtils.parseFraction("abc/def"))
    }

    @Test
    fun `extractYear matches valid 4-digit word-bounded years only`() {
        assertEquals(2024, TagParsingUtils.extractYear("2024-05-17"))
        assertEquals(1999, TagParsingUtils.extractYear("1999"))
        assertEquals(2001, TagParsingUtils.extractYear("Released in 2001 (remastered)"))
        assertEquals(1000, TagParsingUtils.extractYear("1000"))
        assertEquals(2199, TagParsingUtils.extractYear("2199"))

        assertNull(TagParsingUtils.extractYear("999"))
        assertNull(TagParsingUtils.extractYear("2200"))
        assertEquals(2024, TagParsingUtils.extractYear("20240517"))
        assertNull(TagParsingUtils.extractYear("20249999"))
        assertNull(TagParsingUtils.extractYear(""))
        assertNull(TagParsingUtils.extractYear(null))
    }

    @Test
    fun `parseReplayGainDb and parseDoubleSafe handle signs whitespace and non-finite values`() {
        assertEquals(-6.52, TagParsingUtils.parseReplayGainDb(" -6.52 dB "))
        assertEquals(1.25, TagParsingUtils.parseReplayGainDb("+1.25 dB"))
        assertEquals(0.0, TagParsingUtils.parseReplayGainDb("0"))
        assertEquals(-0.53, TagParsingUtils.parseReplayGainDb("-.53 dB"))
        assertNull(TagParsingUtils.parseReplayGainDb("dB"))
        assertNull(TagParsingUtils.parseReplayGainDb("   "))
        assertNull(TagParsingUtils.parseReplayGainDb(null))

        assertEquals(0.987654, TagParsingUtils.parseDoubleSafe(" 0.987654 "))
        assertNull(TagParsingUtils.parseDoubleSafe("NaN"))
        assertNull(TagParsingUtils.parseDoubleSafe("Infinity"))
        assertNull(TagParsingUtils.parseDoubleSafe("-Infinity"))
        assertNull(TagParsingUtils.parseDoubleSafe("nope"))
        assertNull(TagParsingUtils.parseDoubleSafe(null))
    }

    @Test
    fun `parseBoolFlag accepts standard truthy strings case-insensitively`() {
        assertTrue(TagParsingUtils.parseBoolFlag("1"))
        assertTrue(TagParsingUtils.parseBoolFlag("true"))
        assertTrue(TagParsingUtils.parseBoolFlag("  YES "))
        assertFalse(TagParsingUtils.parseBoolFlag("0"))
        assertFalse(TagParsingUtils.parseBoolFlag("false"))
        assertFalse(TagParsingUtils.parseBoolFlag("no"))
        assertFalse(TagParsingUtils.parseBoolFlag(""))
        assertFalse(TagParsingUtils.parseBoolFlag(null))
    }

    @Test
    fun `detectSyncedLyrics recognizes LRC timestamps and rejects plain text`() {
        assertTrue(TagParsingUtils.detectSyncedLyrics("[00:12.34]Hello"))
        assertTrue(TagParsingUtils.detectSyncedLyrics("[1:05.123]Line"))
        assertTrue(TagParsingUtils.detectSyncedLyrics("[02:30:50]Line"))
        assertTrue(TagParsingUtils.detectSyncedLyrics("[02:30]Line"))

        assertTrue(TagParsingUtils.detectSyncedLyrics("[ar:Artist]\n [00:01.00]Line"))

        assertFalse(TagParsingUtils.detectSyncedLyrics("Intro\nsolo at [3:45] then"))
        assertFalse(TagParsingUtils.detectSyncedLyrics("Plain lyrics line"))
        assertFalse(TagParsingUtils.detectSyncedLyrics("[Chorus]\nSing along"))
        assertFalse(TagParsingUtils.detectSyncedLyrics("[ar:Artist]\n[ti:Title]"))
    }

    @Test
    fun `resolveId3Genres and parseId3v1Genre handle numeric codes overrides and bounds`() {
        assertEquals(listOf("Rock"), TagParsingUtils.resolveId3Genres("(17)"))
        assertEquals(listOf("Alt Rock"), TagParsingUtils.resolveId3Genres("(17)Alt Rock"))
        assertEquals(listOf("Blues"), TagParsingUtils.resolveId3Genres("0"))
        assertEquals(listOf("Psybient"), TagParsingUtils.resolveId3Genres("191"))
        assertEquals(listOf("192"), TagParsingUtils.resolveId3Genres("192"))
        assertEquals(listOf("2024"), TagParsingUtils.resolveId3Genres("2024"))
        assertEquals(listOf("(999)"), TagParsingUtils.resolveId3Genres("(999)"))
        assertEquals(listOf("Dream Pop"), TagParsingUtils.resolveId3Genres("  Dream Pop  "))
        assertEquals(listOf("Trance", "Hard Rock"), TagParsingUtils.resolveId3Genres("(31)(79)"))
        assertEquals(listOf("Trance", "Melodic"), TagParsingUtils.resolveId3Genres("(31)(79)Melodic"))
        assertEquals(emptyList(), TagParsingUtils.resolveId3Genres("   "))

        assertEquals("Blues", TagParsingUtils.parseId3v1Genre(0))
        assertEquals("Psybient", TagParsingUtils.parseId3v1Genre(191))
        assertNull(TagParsingUtils.parseId3v1Genre(-1))
        assertNull(TagParsingUtils.parseId3v1Genre(192))
        assertNull(TagParsingUtils.parseId3v1Genre(255))
    }

    @Test
    fun `decodeText trims trailing nulls and guards slice bounds across charsets`() {
        assertEquals("", TagParsingUtils.decodeText(ByteArray(0)))
        assertEquals("", TagParsingUtils.decodeText(byteArrayOf(0, 0, 0)))

        val padded = byteArrayOf('H'.code.toByte(), 'i'.code.toByte(), 0, 0, 0)
        assertEquals("Hi", TagParsingUtils.decodeText(padded))
        assertEquals("i", TagParsingUtils.decodeText(padded, offset = 1, length = Int.MAX_VALUE))
        assertEquals("", TagParsingUtils.decodeText(padded, offset = -1, length = 2))
        assertEquals("", TagParsingUtils.decodeText(padded, offset = 10, length = 2))
        assertEquals("", TagParsingUtils.decodeText(padded, offset = 0, length = 0))

        val latin1 = "Café Résumé".toByteArray(Charsets.ISO_8859_1)
        assertEquals("Café Résumé", TagParsingUtils.decodeText(latin1, charset = Charsets.ISO_8859_1))

        val utf16LeRaw = "日本語".toByteArray(Charsets.UTF_16LE) + byteArrayOf(0, 0, 0, 0)
        assertEquals("日本語", TagParsingUtils.decodeText(utf16LeRaw, charset = Charsets.UTF_16LE))
        assertEquals("", TagParsingUtils.decodeText(byteArrayOf(0, 0), charset = Charsets.UTF_8))

        val utf16LeAscii = "DiscA".toByteArray(Charsets.UTF_16LE)
        assertEquals("DiscA", TagParsingUtils.decodeText(utf16LeAscii, charset = Charsets.UTF_16LE))
        assertEquals("DiscA", TagParsingUtils.decodeText(utf16LeAscii + byteArrayOf(0, 0), charset = Charsets.UTF_16LE))
        assertEquals("DiscA", TagParsingUtils.decodeText(utf16LeAscii + byteArrayOf(0), charset = Charsets.UTF_16LE))

        val utf16BeAscii = "DiscA".toByteArray(Charsets.UTF_16BE)
        assertEquals("DiscA", TagParsingUtils.decodeText(utf16BeAscii, charset = Charsets.UTF_16BE))
        assertEquals("", TagParsingUtils.decodeText(byteArrayOf(0, 0, 0, 0), charset = Charsets.UTF_16LE))
        assertEquals("", TagParsingUtils.decodeText(byteArrayOf(0), charset = Charsets.UTF_16BE))
    }
}
