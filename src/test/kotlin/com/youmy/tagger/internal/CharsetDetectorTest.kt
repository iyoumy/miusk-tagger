package com.youmy.tagger.internal

import java.nio.charset.Charset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CharsetDetectorTest {

    @Test
    fun `empty null-only and trailing-null inputs are trimmed cleanly`() {
        assertEquals(DecodedText(""), CharsetDetector.decodeLatin1Smart(ByteArray(0)))
        assertEquals(DecodedText(""), CharsetDetector.decodeLatin1Smart(byteArrayOf(0, 0, 0)))

        val padded = byteArrayOf('H'.code.toByte(), 'i'.code.toByte(), 0, 0, 0)
        val res = CharsetDetector.decodeLatin1Smart(padded)
        assertEquals("Hi", res.text)
        assertNull(res.usedFallbackCharset)

        // offset + length exceeding bytes.size is safely clamped
        val sliced = CharsetDetector.decodeLatin1Smart(padded, offset = 1, length = 100)
        assertEquals("i", sliced.text)
        assertNull(sliced.usedFallbackCharset)
    }

    @Test
    fun `pure 7-bit ASCII returns directly without fallback charset`() {
        val ascii = "Track 01 - Hello World!".toByteArray(Charsets.ISO_8859_1)
        val res = CharsetDetector.decodeLatin1Smart(ascii)
        assertEquals("Track 01 - Hello World!", res.text)
        assertNull(res.usedFallbackCharset)
    }

    @Test
    fun `valid UTF-8 with high bytes is decoded strictly as UTF-8`() {
        val original = "夜曲 - 周杰倫 Café"
        val utf8Bytes = original.toByteArray(Charsets.UTF_8)
        val res = CharsetDetector.decodeLatin1Smart(utf8Bytes)
        assertEquals(original, res.text)
        assertEquals("UTF-8", res.usedFallbackCharset)
    }

    @Test
    fun `UTF-8 containing disallowed control characters fails readability check and falls back`() {
        // Contains 0x01 control char along with valid UTF-8 CJK bytes
        val bytes = byteArrayOf(0x01) + "晴天".toByteArray(Charsets.UTF_8)
        val res = CharsetDetector.decodeLatin1Smart(bytes, fallbackCharsets = listOf("GB18030"))
        // Should NOT report UTF-8 because isLikelyReadable rejects 0x01
        assertEquals(null, res.usedFallbackCharset)
    }

    @Test
    fun `GB18030 Chinese bytes are detected and decoded accurately`() {
        val original = "稻香 - 周杰伦"
        val gbBytes = original.toByteArray(Charset.forName("GB18030"))
        val res = CharsetDetector.decodeLatin1Smart(gbBytes)
        assertEquals(original, res.text)
        assertEquals("GB18030", res.usedFallbackCharset)
    }

    @Test
    fun `Shift_JIS Japanese kana text outscores GB18030 under default fallback list`() {
        val original = "さようなら春の日"
        val sjisBytes = original.toByteArray(Charset.forName("Shift_JIS"))
        val res = CharsetDetector.decodeLatin1Smart(sjisBytes)
        assertEquals(original, res.text)
        assertEquals("Shift_JIS", res.usedFallbackCharset)
    }

    @Test
    fun `default fallback identifies common Big5 titles without choosing GB18030 gibberish`() {
        val titles = listOf("繁體中文測試歌曲", "張學友", "五月天", "海闊天空")

        for (original in titles) {
            val big5Bytes = original.toByteArray(Charset.forName("Big5"))
            val decoded = CharsetDetector.decodeLatin1Smart(big5Bytes)
            assertEquals(original, decoded.text, "Failed to decode Big5 title $original")
            assertEquals("Big5", decoded.usedFallbackCharset, "Wrong fallback for Big5 title $original")
        }
    }

    @Test
    fun `valid European ISO-8859-1 accented text is preserved and not mangled into CJK`() {
        val original = "Café Résumé naïve"
        val latinBytes = original.toByteArray(Charsets.ISO_8859_1)
        val res = CharsetDetector.decodeLatin1Smart(latinBytes)
        assertEquals(original, res.text)
        assertNull(res.usedFallbackCharset)
    }

    @Test
    fun `unknown charset names in fallbackCharsets are safely skipped`() {
        val original = "简单测试"
        val gbBytes = original.toByteArray(Charset.forName("GB18030"))
        val res = CharsetDetector.decodeLatin1Smart(
            gbBytes,
            fallbackCharsets = listOf("NO_SUCH_CHARSET_XYZ", "GB18030"),
        )
        assertEquals(original, res.text)
        assertEquals("GB18030", res.usedFallbackCharset)
    }

    @Test
    fun `decodeWithCharset trims trailing null bytes`() {
        val raw = "日本語".toByteArray(Charsets.UTF_16LE) + byteArrayOf(0, 0, 0, 0)
        assertEquals("日本語", CharsetDetector.decodeWithCharset(raw, 0, raw.size, Charsets.UTF_16LE))
        assertEquals("", CharsetDetector.decodeWithCharset(byteArrayOf(0, 0), 0, 2, Charsets.UTF_8))

        // UTF-16LE ASCII-ending string without null terminator must keep its trailing 0x00 high byte
        val utf16LeAscii = "DiscA".toByteArray(Charsets.UTF_16LE)
        assertEquals("DiscA", CharsetDetector.decodeWithCharset(utf16LeAscii, 0, utf16LeAscii.size, Charsets.UTF_16LE))
        // UTF-16LE with 2-byte null terminator
        val utf16LeNull = utf16LeAscii + byteArrayOf(0, 0)
        assertEquals("DiscA", CharsetDetector.decodeWithCharset(utf16LeNull, 0, utf16LeNull.size, Charsets.UTF_16LE))
        // UTF-16LE with stray odd trailing 0x00 byte
        val utf16LeOddNull = utf16LeAscii + byteArrayOf(0)
        assertEquals("DiscA", CharsetDetector.decodeWithCharset(utf16LeOddNull, 0, utf16LeOddNull.size, Charsets.UTF_16LE))
        // UTF-16BE ASCII-ending string
        val utf16BeAscii = "DiscA".toByteArray(Charsets.UTF_16BE)
        assertEquals("DiscA", CharsetDetector.decodeWithCharset(utf16BeAscii, 0, utf16BeAscii.size, Charsets.UTF_16BE))
        // Null-only UTF-16 arrays
        assertEquals("", CharsetDetector.decodeWithCharset(byteArrayOf(0, 0, 0, 0), 0, 4, Charsets.UTF_16LE))
        assertEquals("", CharsetDetector.decodeWithCharset(byteArrayOf(0), 0, 1, Charsets.UTF_16BE))
    }
}
