package com.youmy.tagger.internal

import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

internal data class DecodedText(
    val text: String,
    val usedFallbackCharset: String? = null,
)

internal object CharsetDetector {
    fun decodeLatin1Smart(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
        fallbackCharsets: List<String> = listOf("GB18030", "Big5", "Shift_JIS"),
    ): DecodedText {
        val trimmedLen = trimTrailingNulls(bytes, offset, length)
        if (trimmedLen <= 0) return DecodedText("")

        var hasHighByte = false
        for (i in offset until offset + trimmedLen) {
            if ((bytes[i].toInt() and 0x80) != 0) {
                hasHighByte = true
                break
            }
        }
        if (!hasHighByte) {
            return DecodedText(String(bytes, offset, trimmedLen, Charsets.ISO_8859_1))
        }

        // First try strict UTF-8 (common when tools write UTF-8 into a Latin-1 frame).
        tryDecodeStrict(bytes, offset, trimmedLen, Charsets.UTF_8)?.let { utf8 ->
            if (isLikelyReadable(utf8)) {
                return DecodedText(utf8, usedFallbackCharset = "UTF-8")
            }
        }

        var bestText: String? = null
        var bestCharset: String? = null
        var bestScore = Int.MIN_VALUE

        for (charsetName in fallbackCharsets) {
            val charset = runCatching { Charset.forName(charsetName) }.getOrNull() ?: continue
            val decoded = tryDecodeStrict(bytes, offset, trimmedLen, charset) ?: continue
            val score = scoreDecodedText(decoded, charsetName)
            if (score > bestScore) {
                bestScore = score
                bestText = decoded
                bestCharset = charset.name()
            }
        }

        // Require a positive score to avoid turning valid European accented Latin-1 into random CJK.
        if (bestText != null && bestScore > 0) {
            return DecodedText(bestText, usedFallbackCharset = bestCharset)
        }

        return DecodedText(String(bytes, offset, trimmedLen, Charsets.ISO_8859_1))
    }

    fun decodeWithCharset(bytes: ByteArray, offset: Int, length: Int, charset: Charset): String {
        val trimmedLen = if (charset.name().startsWith("UTF-16", ignoreCase = true)) {
            trimTrailingUtf16Nulls(bytes, offset, length)
        } else {
            trimTrailingNulls(bytes, offset, length)
        }
        if (trimmedLen <= 0) return ""
        return String(bytes, offset, trimmedLen, charset)
    }

    private fun trimTrailingNulls(bytes: ByteArray, offset: Int, length: Int): Int {
        var end = minOf(bytes.size, offset + length)
        while (end > offset && bytes[end - 1].toInt() == 0) {
            end--
        }
        return (end - offset).coerceAtLeast(0)
    }

    private fun trimTrailingUtf16Nulls(bytes: ByteArray, offset: Int, length: Int): Int {
        var end = minOf(bytes.size, offset + length)
        if (((end - offset) and 1) == 1 && end > offset && bytes[end - 1].toInt() == 0) {
            end--
        }
        while (end - offset >= 2 && bytes[end - 1].toInt() == 0 && bytes[end - 2].toInt() == 0) {
            end -= 2
        }
        return (end - offset).coerceAtLeast(0)
    }

    private fun tryDecodeStrict(bytes: ByteArray, offset: Int, length: Int, charset: Charset): String? {
        return try {
            val decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(bytes, offset, length)).toString()
        } catch (_: Exception) {
            null
        }
    }

    private fun isLikelyReadable(text: String): Boolean {
        if (text.isEmpty()) return false
        var controlCount = 0
        for (ch in text) {
            if (ch == '\uFFFD') return false
            if (ch.code < 0x20 && ch != '\n' && ch != '\r' && ch != '\t') controlCount++
        }
        return controlCount == 0
    }

    private fun scoreDecodedText(text: String, charsetName: String): Int {
        var score = 0
        var cjkCount = 0
        var kanaCount = 0
        var halfwidthKatakana = 0
        var weirdCount = 0

        for (ch in text) {
            val cp = ch.code
            when {
                cp in 0x4E00..0x9FFF -> {
                    cjkCount++
                    score += 3
                    if (charsetName.equals("Big5", ignoreCase = true) && ch in traditionalChineseMarkers) {
                        score += 4
                    }
                    if ((charsetName.equals("GB18030", ignoreCase = true) || charsetName.equals("GBK", ignoreCase = true)) &&
                        ch in simplifiedChineseMarkers
                    ) {
                        score += 4
                    }
                }
                cp in 0x3040..0x30FF -> {
                    kanaCount++
                    score += if (charsetName.equals("Shift_JIS", ignoreCase = true)) 4 else -4
                }
                cp in 0x3000..0x303F || cp in 0xFF01..0xFF5E -> {
                    // CJK punctuation / full-width forms
                    score += 2
                }
                cp in 0x0020..0x007E || ch == '\n' || ch == '\r' || ch == '\t' -> {
                    score += 1
                }
                cp in 0xFF61..0xFF9F -> {
                    halfwidthKatakana++
                    score -= 3
                }
                cp in 0xE000..0xF8FF || cp == 0xFFFD || cp < 0x20 -> {
                    weirdCount++
                    score -= 10
                }
                cp in 0x0080..0x00FF -> {
                    score -= 1
                }
                else -> {
                    score -= 2
                }
            }
        }

        if (cjkCount == 0 && !(kanaCount > 0 && charsetName.equals("Shift_JIS", ignoreCase = true))) return -1
        if (weirdCount > 0 || halfwidthKatakana > cjkCount) return -1

        // Slight preference for GB18030 on ties (most common legacy Chinese ID3 encoding).
        if (charsetName.equals("GB18030", ignoreCase = true) || charsetName.equals("GBK", ignoreCase = true)) {
            score += 1
        }
        return score
    }

    private const val traditionalChineseMarkers = "體測試學習樂東門國際長後發現書畫語車電視萬與為這個時會說對經過還開關報號認讓從來進場業產點頭實現風雲專業"
    private const val simplifiedChineseMarkers = "体测试学习乐东门国际长后发现书画语车电视万与为这个时会说对经过还开关报号认让从来进场业产点头实现风云专业"
}
