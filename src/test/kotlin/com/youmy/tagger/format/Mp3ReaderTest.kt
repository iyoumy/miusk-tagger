package com.youmy.tagger.format

import com.youmy.tagger.AudioCodec
import com.youmy.tagger.ContainerFormat
import com.youmy.tagger.ReadOptions
import com.youmy.tagger.testutil.ByteBuilder
import com.youmy.tagger.testutil.buildId3v1Tail
import com.youmy.tagger.testutil.buildId3v2Frame
import com.youmy.tagger.testutil.buildId3v2Tag
import com.youmy.tagger.testutil.buildMpegFrame
import com.youmy.tagger.testutil.withTempChannel
import java.nio.charset.Charset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Mp3ReaderTest {

    @Test
    fun `matchesMagic accepts ID3 and valid MPEG sync and rejects reserved header bits`() {
        val validMpeg = buildMpegFrame()
        assertTrue(Mp3Reader.matchesMagic(validMpeg))
        assertTrue(Mp3Reader.matchesMagic(buildId3v2Tag(3, frames = emptyList())))

        // Invalid versionBits == 1
        assertFalse(Mp3Reader.matchesMagic(byteArrayOf(0xFF.toByte(), 0xEA.toByte(), 0x90.toByte(), 0x00)))
        // Invalid layerBits == 0
        assertFalse(Mp3Reader.matchesMagic(byteArrayOf(0xFF.toByte(), 0xF8.toByte(), 0x90.toByte(), 0x00)))
        // Invalid bitrateIdx == 0
        assertFalse(Mp3Reader.matchesMagic(byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x00, 0x00)))
        // Invalid bitrateIdx == 15
        assertFalse(Mp3Reader.matchesMagic(byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0xF0.toByte(), 0x00)))
        // Invalid sampleRateIdx == 3
        assertFalse(Mp3Reader.matchesMagic(byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x9C.toByte(), 0x00)))
    }

    @Test
    fun `reads CBR duration and properties across MPEG versions layers and channel modes`() {
        // MPEG-1 Layer III stereo, 44.1 kHz, 128 kbps (bitrateIdx=9, sampleRateIdx=0)
        val f1 = buildMpegFrame(versionBits = 3, layerBits = 1, bitrateIdx = 9, sampleRateIdx = 0, channelMode = 0)
        val mp3V1L3 = ByteBuilder().apply { repeat(10) { writeBytes(f1) } }.toByteArray()
        val r1 = withTempChannel(mp3V1L3) { ch, size -> Mp3Reader.read(ch, size, ReadOptions()) }
        assertEquals(ContainerFormat.MP3, r1.properties.containerFormat)
        assertEquals(AudioCodec.MP3, r1.properties.codec)
        assertFalse(r1.properties.isLossless)
        assertEquals(44100, r1.properties.sampleRate)
        assertEquals(128, r1.properties.bitrateKbps)
        assertEquals(2, r1.properties.channels)
        assertNull(r1.properties.bitDepth)
        assertEquals((mp3V1L3.size.toLong() * 8L) / 128L, r1.properties.durationMs)

        // MPEG-1 Layer III mono, 48 kHz, 320 kbps (bitrateIdx=14, sampleRateIdx=1, mono=3)
        val fMono = buildMpegFrame(versionBits = 3, layerBits = 1, bitrateIdx = 14, sampleRateIdx = 1, channelMode = 3)
        val rMono = withTempChannel(fMono + fMono) { ch, size -> Mp3Reader.read(ch, size, ReadOptions()) }
        assertEquals(48000, rMono.properties.sampleRate)
        assertEquals(320, rMono.properties.bitrateKbps)
        assertEquals(1, rMono.properties.channels)

        // MPEG-2 Layer III stereo, 22.05 kHz, 64 kbps (bitrateIdx=8, sampleRateIdx=0)
        val fV2 = buildMpegFrame(versionBits = 2, layerBits = 1, bitrateIdx = 8, sampleRateIdx = 0, channelMode = 0)
        val rV2 = withTempChannel(fV2 + fV2) { ch, size -> Mp3Reader.read(ch, size, ReadOptions()) }
        assertEquals(22050, rV2.properties.sampleRate)
        assertEquals(64, rV2.properties.bitrateKbps)

        // MPEG-1 Layer I (bitrateIdx=4 -> 128 kbps)
        val fL1 = buildMpegFrame(versionBits = 3, layerBits = 3, bitrateIdx = 4, sampleRateIdx = 0)
        val rL1 = withTempChannel(fL1 + fL1) { ch, size -> Mp3Reader.read(ch, size, ReadOptions()) }
        assertEquals(128, rL1.properties.bitrateKbps)

        // MPEG-1 Layer II (bitrateIdx=7 -> 112 kbps)
        val fL2 = buildMpegFrame(versionBits = 3, layerBits = 2, bitrateIdx = 7, sampleRateIdx = 0)
        val rL2 = withTempChannel(fL2 + fL2) { ch, size -> Mp3Reader.read(ch, size, ReadOptions()) }
        assertEquals(112, rL2.properties.bitrateKbps)
    }

    @Test
    fun `skips false sync bytes before two consecutive valid MPEG frames`() {
        // 48kHz / 32kbps MPEG-1 Layer III has frameSize = 96 bytes, so next+4 easily fits inside window.size.
        val falseSync = buildMpegFrame(versionBits = 3, layerBits = 1, bitrateIdx = 1, sampleRateIdx = 1, channelMode = 3)
        // Garbage after the 4-byte false sync header ensures the next frame check fails.
        val garbage = ByteArray(120) { 0x11 }
        val realFrame = buildMpegFrame(versionBits = 3, layerBits = 1, bitrateIdx = 9, sampleRateIdx = 0, channelMode = 0)
        val data = falseSync.copyOf(4) + garbage + realFrame + realFrame

        val res = withTempChannel(data) { ch, size -> Mp3Reader.read(ch, size, ReadOptions()) }
        assertEquals(44100, res.properties.sampleRate)
        assertEquals(128, res.properties.bitrateKbps)
        assertEquals(2, res.properties.channels)
    }

    @Test
    fun `parses Xing Info and VBRI VBR headers`() {
        // Xing MPEG-1 stereo (sideInfoSize = 32, xingOffset = 36)
        val xingFrame = buildMpegFrame(versionBits = 3, layerBits = 1, bitrateIdx = 9, sampleRateIdx = 0, channelMode = 0) { f ->
            val hdr = ByteBuilder()
                .writeAscii("Xing")
                .writeUInt32BE(0x03) // frames + bytes flags
                .writeUInt32BE(1000) // totalFrames
                .writeUInt32BE(500_000) // totalBytes
                .toByteArray()
            hdr.copyInto(f, destinationOffset = 36)
        }
        val rXing = withTempChannel(xingFrame + buildMpegFrame()) { ch, size -> Mp3Reader.read(ch, size, ReadOptions()) }
        val expectedMs = (1000L * 1152L * 1000L) / 44100L
        assertEquals(expectedMs, rXing.properties.durationMs)
        assertEquals(((500_000L * 8L) / expectedMs).toInt(), rXing.properties.bitrateKbps)

        // Info MPEG-2 mono (sideInfoSize = 9, xingOffset = 13), frames-only flag 0x01
        val infoFrame = buildMpegFrame(versionBits = 2, layerBits = 1, bitrateIdx = 8, sampleRateIdx = 0, channelMode = 3) { f ->
            val hdr = ByteBuilder()
                .writeAscii("Info")
                .writeUInt32BE(0x01)
                .writeUInt32BE(200)
                .toByteArray()
            hdr.copyInto(f, destinationOffset = 13)
        }
        val rInfo = withTempChannel(infoFrame + buildMpegFrame(versionBits = 2, layerBits = 1, bitrateIdx = 8, sampleRateIdx = 0, channelMode = 3)) { ch, size ->
            Mp3Reader.read(ch, size, ReadOptions())
        }
        assertEquals((200L * 576L * 1000L) / 22050L, rInfo.properties.durationMs)

        // VBRI at frameOffset + 4 + 32 = 36
        val vbriFrame = buildMpegFrame(versionBits = 3, layerBits = 1, bitrateIdx = 9, sampleRateIdx = 0, channelMode = 0) { f ->
            val hdr = ByteBuilder()
                .writeAscii("VBRI")
                .writeZeros(6)
                .writeUInt32BE(400_000) // bytes @ +10
                .writeUInt32BE(500) // frames @ +14
                .toByteArray()
            hdr.copyInto(f, destinationOffset = 36)
        }
        val rVbri = withTempChannel(vbriFrame + buildMpegFrame()) { ch, size -> Mp3Reader.read(ch, size, ReadOptions()) }
        val vbriMs = (500L * 1152L * 1000L) / 44100L
        assertEquals(vbriMs, rVbri.properties.durationMs)
        assertEquals(((400_000L * 8L) / vbriMs).toInt(), rVbri.properties.bitrateKbps)
    }

    @Test
    fun `merges ID3v1 and ID3v1_1 with ID3v2 precedence excludes tail from CBR duration and handles GB18030`() {
        val id3v2 = buildId3v2Tag(
            majorVersion = 3,
            frames = listOf(
                buildId3v2Frame(3, "TIT2", ByteBuilder().writeUInt8(3).writeUtf8("V2 Title").toByteArray()),
            ),
        )
        val audio = ByteBuilder().apply { repeat(4) { writeBytes(buildMpegFrame()) } }.toByteArray()
        val id3v11 = buildId3v1Tail(
            title = "V1 Title",
            artist = "V1 Artist",
            album = "V1 Album",
            year = "2001",
            comment = "V1 Comment",
            track = 7,
            genre = 17, // Rock
        )

        val res = withTempChannel(id3v2 + audio + id3v11) { ch, size -> Mp3Reader.read(ch, size, ReadOptions()) }
        assertEquals("V2 Title", res.tags.title)
        assertEquals(listOf("V1 Artist"), res.tags.artists)
        assertEquals("V1 Album", res.tags.album)
        assertEquals(2001, res.tags.year)
        assertEquals("V1 Comment", res.tags.comment)
        assertEquals(7, res.tags.trackNumber)
        assertEquals(listOf("Rock"), res.tags.genres)
        // ID3v1 128-byte tail excluded from CBR duration calculation
        assertEquals((audio.size.toLong() * 8L) / 128L, res.properties.durationMs)

        // ID3v1.0 (no track number, 30-char comment) + GB18030 fallback warning
        val v10Gb = buildId3v1Tail(
            title = "中文歌名",
            artist = "中文歌手",
            comment = "123456789012345678901234567890",
            track = null,
            charset = Charset.forName("GB18030"),
        )
        val rGb = withTempChannel(audio + v10Gb) { ch, size -> Mp3Reader.read(ch, size, ReadOptions()) }
        assertEquals("中文歌名", rGb.tags.title)
        assertEquals(listOf("中文歌手"), rGb.tags.artists)
        assertEquals("123456789012345678901234567890", rGb.tags.comment)
        assertNull(rGb.tags.trackNumber)
        assertEquals(listOf("ENCODING_FALLBACK"), rGb.warnings.map { it.code })
    }

    @Test
    fun `ID3v2-only file with no valid MPEG frames returns zero duration and preserves tags`() {
        val id3 = buildId3v2Tag(
            majorVersion = 4,
            frames = listOf(buildId3v2Frame(4, "TIT2", ByteBuilder().writeUInt8(3).writeUtf8("Tags Only").toByteArray())),
        )
        val res = withTempChannel(id3 + ByteArray(64)) { ch, size -> Mp3Reader.read(ch, size, ReadOptions()) }
        assertEquals("Tags Only", res.tags.title)
        assertEquals(0L, res.properties.durationMs)
        assertEquals(0, res.properties.bitrateKbps)
    }
}
