package page.yomy.tagger.format

import page.yomy.tagger.AudioCodec
import page.yomy.tagger.ContainerFormat
import page.yomy.tagger.ReadOptions
import page.yomy.tagger.testutil.ByteBuilder
import page.yomy.tagger.testutil.buildFlacMetadataBlock
import page.yomy.tagger.testutil.buildFlacPictureBlock
import page.yomy.tagger.testutil.buildFlacStream
import page.yomy.tagger.testutil.buildFlacStreamInfo
import page.yomy.tagger.testutil.buildId3v2Frame
import page.yomy.tagger.testutil.buildId3v2Tag
import page.yomy.tagger.testutil.buildVorbisCommentBlock
import page.yomy.tagger.testutil.minimalJpeg
import page.yomy.tagger.testutil.minimalPng
import page.yomy.tagger.testutil.withTempChannel
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FlacReaderTest {

    @Test
    fun `matchesMagic is case sensitive for fLaC`() {
        assertTrue(FlacReader.matchesMagic("fLaC".toByteArray(Charsets.ISO_8859_1)))
        assertFalse(FlacReader.matchesMagic("FLAC".toByteArray(Charsets.ISO_8859_1)))
        assertFalse(FlacReader.matchesMagic("fLa".toByteArray(Charsets.ISO_8859_1)))
    }

    @Test
    fun `decodes STREAMINFO bit packing including 24-bit 192kHz 6ch and 36-bit totalSamples`() {
        val totalSamples = (1L shl 32) + 12345L // > 32-bit unsigned max
        val stream = buildFlacStream(
            blocks = listOf(0 to buildFlacStreamInfo(sampleRate = 192_000, channels = 6, bitDepth = 24, totalSamples = totalSamples)),
            audioPayload = ByteArray(1000),
        )
        val res = withTempChannel(stream) { ch, size -> FlacReader.read(ch, size, ReadOptions()) }
        assertEquals(ContainerFormat.FLAC, res.properties.containerFormat)
        assertEquals(AudioCodec.FLAC, res.properties.codec)
        assertTrue(res.properties.isLossless)
        assertEquals(192_000, res.properties.sampleRate)
        assertEquals(6, res.properties.channels)
        assertEquals(24, res.properties.bitDepth)
        assertEquals((totalSamples * 1000L) / 192_000L, res.properties.durationMs)
    }

    @Test
    fun `parses full FLAC merging BLOCK_PICTURE and METADATA_BLOCK_PICTURE`() {
        val png = minimalPng(200, 200)
        val jpeg = minimalJpeg(300, 300)
        val picB64 = Base64.getEncoder().encodeToString(buildFlacPictureBlock(description = "FromComment", data = jpeg))
        val audioBytes = ByteArray(12_500)

        val stream = buildFlacStream(
            blocks = listOf(
                0 to buildFlacStreamInfo(sampleRate = 44100, channels = 2, bitDepth = 16, totalSamples = 441_000L), // 10s
                4 to buildVorbisCommentBlock(
                    comments = listOf(
                        "TITLE" to "Lossless Track",
                        "ARTIST" to "FLAC Artist",
                        "METADATA_BLOCK_PICTURE" to picB64,
                    ),
                ),
                6 to buildFlacPictureBlock(description = "FromBlock", data = png),
                1 to ByteArray(64), // PADDING block
            ),
            audioPayload = audioBytes,
        )

        val res = withTempChannel(stream) { ch, size -> FlacReader.read(ch, size, ReadOptions()) }
        assertTrue(res.warnings.isEmpty())
        assertEquals(10_000L, res.properties.durationMs)
        assertEquals(((audioBytes.size.toLong() * 8L) / 10_000L).toInt(), res.properties.bitrateKbps)
        assertEquals("Lossless Track", res.tags.title)
        assertEquals(listOf("FLAC Artist"), res.tags.artists)
        assertEquals(2, res.tags.pictures.size)
        assertEquals("FromBlock", res.tags.pictures[0].description)
        assertEquals("image/png", res.tags.pictures[0].mimeType)
        assertEquals("FromComment", res.tags.pictures[1].description)
        assertEquals("image/jpeg", res.tags.pictures[1].mimeType)
    }

    @Test
    fun `skips leading ID3v2 tag when reading FLAC directly`() {
        val leadingId3 = buildId3v2Tag(
            majorVersion = 3,
            frames = listOf(buildId3v2Frame(3, "TIT2", ByteBuilder().writeUInt8(3).writeUtf8("Ignored").toByteArray())),
        )
        val stream = buildFlacStream(
            blocks = listOf(
                0 to buildFlacStreamInfo(sampleRate = 48_000, channels = 2, bitDepth = 24, totalSamples = 96_000L),
                4 to buildVorbisCommentBlock(comments = listOf("TITLE" to "FLAC Title")),
            ),
            leadingId3 = leadingId3,
        )
        val res = withTempChannel(stream) { ch, size -> FlacReader.read(ch, size, ReadOptions()) }
        assertEquals("FLAC Title", res.tags.title)
        assertEquals(2_000L, res.properties.durationMs)
    }

    @Test
    fun `handles truncated block readPictures=false oversized picture block and non-FLAC input`() {
        // Truncated block preserves STREAMINFO
        run {
            val stream = ByteBuilder()
                .writeAscii("fLaC")
                .writeBytes(buildFlacMetadataBlock(0, isLast = false, buildFlacStreamInfo(44100, 2, 16, 44100L)))
                .writeUInt8(0x84) // last block, VORBIS_COMMENT
                .writeUInt24BE(500) // exceeds file size
                .writeZeros(10)
                .toByteArray()
            val res = withTempChannel(stream) { ch, size -> FlacReader.read(ch, size, ReadOptions()) }
            assertEquals(1_000L, res.properties.durationMs)
            assertEquals(listOf("FLAC_BLOCK_TRUNCATED"), res.warnings.map { it.code })
        }

        // Oversized picture block (> maxPictureBytes + 64KB) emits PICTURE_TOO_LARGE
        run {
            val bigPic = ByteArray(70 * 1024)
            val stream = buildFlacStream(
                blocks = listOf(
                    0 to buildFlacStreamInfo(44100, 2, 16, 44100L),
                    6 to bigPic,
                ),
            )
            val res = withTempChannel(stream) { ch, size -> FlacReader.read(ch, size, ReadOptions(maxPictureBytes = 100)) }
            assertTrue(res.tags.pictures.isEmpty())
            assertEquals(listOf("PICTURE_TOO_LARGE"), res.warnings.map { it.code })

            // readPictures=false skips without warning
            val disabled = withTempChannel(stream) { ch, size -> FlacReader.read(ch, size, ReadOptions(readPictures = false, maxPictureBytes = 100)) }
            assertTrue(disabled.tags.pictures.isEmpty())
            assertTrue(disabled.warnings.isEmpty())
        }

        // Non-FLAC throws IllegalArgumentException
        assertFailsWith<IllegalArgumentException> {
            withTempChannel("NOT_FLAC".toByteArray()) { ch, size -> FlacReader.read(ch, size, ReadOptions()) }
        }
    }
}
