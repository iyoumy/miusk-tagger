package com.youmy.tagger.format

import com.youmy.tagger.AudioCodec
import com.youmy.tagger.ContainerFormat
import com.youmy.tagger.MiuskTagger
import com.youmy.tagger.ReadOptions
import com.youmy.tagger.testutil.ByteBuilder
import com.youmy.tagger.testutil.buildAdtsFrame
import com.youmy.tagger.testutil.buildId3v1Tail
import com.youmy.tagger.testutil.buildId3v2Frame
import com.youmy.tagger.testutil.buildId3v2Tag
import com.youmy.tagger.testutil.buildMpegFrame
import com.youmy.tagger.testutil.withTempChannel
import com.youmy.tagger.testutil.withTempFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AdtsReaderTest {

    // 375 frames * 1024 samples at 48 kHz = 8 s; sizes vary so frames straddle the 64 KB read buffer.
    private val eightSeconds = (0 until 375).fold(ByteBuilder()) { out, i ->
        out.writeBytes(buildAdtsFrame(length = 300 + i % 7))
    }.toByteArray()

    @Test
    fun `matchesMagic accepts ADTS and rejects MPEG audio layers`() {
        assertTrue(AdtsReader.matchesMagic(buildAdtsFrame()))
        assertFalse(AdtsReader.matchesMagic(buildMpegFrame()))
        assertFalse(AdtsReader.matchesMagic(buildAdtsFrame(sampleRateIdx = 13)))
        assertFalse(AdtsReader.matchesMagic(byteArrayOf(0xFF.toByte(), 0xF1.toByte())))
        assertFalse(Mp3Reader.matchesMagic(buildAdtsFrame()))
    }

    @Test
    fun `reads raw aac with and without leading ID3v2 through the public entry point`() {
        val id3 = buildId3v2Tag(
            majorVersion = 3,
            frames = listOf(buildId3v2Frame(3, "TIT2", ByteBuilder().writeUInt8(3).writeUtf8("Raw AAC").toByteArray())),
        )
        for ((content, title) in listOf(eightSeconds to null, id3 + eightSeconds to "Raw AAC")) {
            withTempFile("track.aac", content) { path ->
                val res = MiuskTagger.read(path)
                assertTrue(res.warnings.isEmpty())
                assertEquals(ContainerFormat.ADTS, res.properties.containerFormat)
                assertEquals("audio/aac", res.properties.mimeType)
                assertEquals(AudioCodec.AAC, res.properties.codec)
                assertEquals(48_000, res.properties.sampleRate)
                assertEquals(2, res.properties.channels)
                assertEquals(8_000L, res.properties.durationMs)
                assertEquals((eightSeconds.size * 8L / 8_000L).toInt(), res.properties.bitrateKbps)
                assertEquals(title, res.tags.title)
            }
        }
    }

    @Test
    fun `stops at ID3v1 tail warns on lost sync and rejects non-ADTS input`() {
        val tagged = withTempChannel(eightSeconds + buildId3v1Tail(title = "x")) { ch, size -> AdtsReader.read(ch, size, ReadOptions()) }
        assertTrue(tagged.warnings.isEmpty())
        assertEquals(8_000L, tagged.properties.durationMs)

        val garbage = withTempChannel(eightSeconds + ByteArray(500)) { ch, size -> AdtsReader.read(ch, size, ReadOptions()) }
        assertEquals(listOf("ADTS_SYNC_LOST"), garbage.warnings.map { it.code })
        assertEquals(8_000L, garbage.properties.durationMs)

        assertFailsWith<IllegalArgumentException> {
            withTempChannel(ByteArray(100)) { ch, size -> AdtsReader.read(ch, size, ReadOptions()) }
        }
    }
}
