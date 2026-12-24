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
        assertNull(TagParsingUtils.extractYear("20240517"))
        assertNull(TagParsingUtils.extractYear(""))
        assertNull(TagParsingUtils.extractYear(null))
    }

    @Test
    fun `parseReplayGainDb and parseDoubleSafe handle signs whitespace and non-finite values`() {
        assertEquals(-6.52, TagParsingUtils.parseReplayGainDb(" -6.52 dB "))
        assertEquals(1.25, TagParsingUtils.parseReplayGainDb("+1.25 dB"))
        assertEquals(0.0, TagParsingUtils.parseReplayGainDb("0"))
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

        assertFalse(TagParsingUtils.detectSyncedLyrics("Plain lyrics line"))
        assertFalse(TagParsingUtils.detectSyncedLyrics("[Chorus]\nSing along"))
        assertFalse(TagParsingUtils.detectSyncedLyrics("[ar:Artist]\n[ti:Title]"))
    }

    @Test
    fun `resolveId3Genre and parseId3v1Genre handle numeric codes overrides and bounds`() {
        assertEquals("Rock", TagParsingUtils.resolveId3Genre("(17)"))
        assertEquals("Alt Rock", TagParsingUtils.resolveId3Genre("(17)Alt Rock"))
        assertEquals("Blues", TagParsingUtils.resolveId3Genre("0"))
        assertEquals("Psybient", TagParsingUtils.resolveId3Genre("191"))
        assertEquals("192", TagParsingUtils.resolveId3Genre("192"))
        assertEquals("2024", TagParsingUtils.resolveId3Genre("2024"))
        assertEquals("(999)", TagParsingUtils.resolveId3Genre("(999)"))
        assertEquals("Dream Pop", TagParsingUtils.resolveId3Genre("  Dream Pop  "))
        assertNull(TagParsingUtils.resolveId3Genre("   "))

        assertEquals("Blues", TagParsingUtils.parseId3v1Genre(0))
        assertEquals("Psybient", TagParsingUtils.parseId3v1Genre(191))
        assertNull(TagParsingUtils.parseId3v1Genre(-1))
        assertNull(TagParsingUtils.parseId3v1Genre(192))
        assertNull(TagParsingUtils.parseId3v1Genre(255))
    }
}
