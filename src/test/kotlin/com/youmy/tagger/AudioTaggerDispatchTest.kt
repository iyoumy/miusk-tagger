package com.youmy.tagger

import com.youmy.tagger.testutil.ByteBuilder
import com.youmy.tagger.testutil.buildDsfFile
import com.youmy.tagger.testutil.buildFlacStream
import com.youmy.tagger.testutil.buildFlacStreamInfo
import com.youmy.tagger.testutil.buildId3v2Frame
import com.youmy.tagger.testutil.buildId3v2Tag
import com.youmy.tagger.testutil.buildMp4Box
import com.youmy.tagger.testutil.buildMp4Ftyp
import com.youmy.tagger.testutil.buildMpegFrame
import com.youmy.tagger.testutil.buildOggPage
import com.youmy.tagger.testutil.buildWavChunk
import com.youmy.tagger.testutil.buildWavFile
import com.youmy.tagger.testutil.buildVorbisCommentBlock
import com.youmy.tagger.testutil.lacePacket
import com.youmy.tagger.testutil.withTempFile
import java.nio.channels.FileChannel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class AudioTaggerDispatchTest {

    @Test
    fun `MiuskTagger exposes all supported extensions`() {
        val expected = setOf(
            "mp3", "flac", "m4a", "mp4", "m4b", "m4p", "alac", "aac",
            "ogg", "oga", "opus", "wav", "wave", "dsf",
        )
        assertEquals(expected, MiuskTagger.supportedExtensions)
    }

    @Test
    fun `throws UnsupportedAudioFormatException for empty and unknown files`() {
        withTempFile("empty.mp3", ByteArray(0)) { path ->
            assertFailsWith<UnsupportedAudioFormatException> { MiuskTagger.read(path) }
        }
        withTempFile("notes.txt", "hello world".toByteArray()) { path ->
            assertFailsWith<UnsupportedAudioFormatException> { MiuskTagger.read(path) }
        }
    }

    @Test
    fun `prefers magic bytes over misnamed file extensions`() {
        val flac = buildFlacStream(listOf(0 to buildFlacStreamInfo(44100, 2, 16, 44100L)))
        withTempFile("actually-flac.mp3", flac) { path ->
            assertEquals(ContainerFormat.FLAC, MiuskTagger.read(path).properties.containerFormat)
        }

        val wav = buildWavFile(listOf(buildWavChunk("fmt ", ByteBuilder().writeUInt16LE(1).writeUInt16LE(2).writeUInt32LE(44100).writeUInt32LE(176400).writeUInt16LE(4).writeUInt16LE(16).toByteArray())))
        withTempFile("actually-wav.flac", wav) { path ->
            assertEquals(ContainerFormat.WAV, MiuskTagger.read(path).properties.containerFormat)
        }

        val mp4 = buildMp4Ftyp() + buildMp4Box("moov", ByteArray(0))
        withTempFile("actually-mp4.ogg", mp4) { path ->
            assertEquals(ContainerFormat.MP4, MiuskTagger.read(path).properties.containerFormat)
        }

        val dsf = buildDsfFile()
        withTempFile("actually-dsf.mp3", dsf) { path ->
            assertEquals(ContainerFormat.DSF, MiuskTagger.read(path).properties.containerFormat)
        }

        val opusPkt = ByteBuilder().writeAscii("OpusHead").writeUInt8(1).writeUInt8(2).writeUInt16LE(0).writeUInt32LE(48000).writeZeros(3).toByteArray()
        val opus = buildOggPage(headerType = 0x02, serialNumber = 1L, segmentSizes = lacePacket(opusPkt), payload = opusPkt)
        withTempFile("actually-opus.mp3", opus) { path ->
            assertEquals(ContainerFormat.OGG_OPUS, MiuskTagger.read(path).properties.containerFormat)
        }
    }

    @Test
    fun `recognizes FLAC after a leading ID3v2 tag through the public entry point`() {
        val leadingId3 = buildId3v2Tag(
            majorVersion = 3,
            frames = listOf(
                buildId3v2Frame(3, "TIT2", ByteBuilder().writeUInt8(3).writeUtf8("Leading ID3 title").toByteArray()),
            ),
        )
        val flac = buildFlacStream(
            blocks = listOf(
                0 to buildFlacStreamInfo(48_000, 2, 24, 96_000L),
                4 to buildVorbisCommentBlock(comments = listOf("TITLE" to "FLAC title")),
            ),
            leadingId3 = leadingId3,
        )

        withTempFile("leading-id3.flac", flac) { path ->
            val result = MiuskTagger.read(path)
            assertEquals(ContainerFormat.FLAC, result.properties.containerFormat)
            assertEquals(AudioCodec.FLAC, result.properties.codec)
            assertEquals(2_000L, result.properties.durationMs)
            assertEquals("FLAC title", result.tags.title)
        }
    }

    @Test
    fun `recognizes FLAC after a leading ID3v2_4 tag with footer`() {
        val headerAndBody = buildId3v2Tag(
            majorVersion = 4,
            flags = 0x10,
            frames = listOf(
                buildId3v2Frame(4, "TIT2", ByteBuilder().writeUInt8(3).writeUtf8("Footer ID3").toByteArray()),
            ),
        )
        // ID3v2.4 footer ("3DI" + version + flags + syncsafe size) adds 10 bytes.
        val footer = headerAndBody.copyOf(10).also {
            it[0] = '3'.code.toByte()
            it[1] = 'D'.code.toByte()
            it[2] = 'I'.code.toByte()
        }
        val flac = buildFlacStream(
            blocks = listOf(
                0 to buildFlacStreamInfo(48_000, 2, 24, 48_000L),
                4 to buildVorbisCommentBlock(comments = listOf("TITLE" to "After Footer")),
            ),
            leadingId3 = headerAndBody + footer,
        )

        withTempFile("leading-id3v24-footer.flac", flac) { path ->
            val result = MiuskTagger.read(path)
            assertEquals(ContainerFormat.FLAC, result.properties.containerFormat)
            assertEquals("After Footer", result.tags.title)
            assertEquals(1_000L, result.properties.durationMs)
        }
    }

    @Test
    fun `does not route leading ID3v2 files to readers that do not support leading ID3`() {
        val leadingId3 = buildId3v2Tag(
            majorVersion = 3,
            frames = listOf(
                buildId3v2Frame(3, "TIT2", ByteBuilder().writeUInt8(3).writeUtf8("MP3 Title").toByteArray()),
            ),
        )
        // Payload happens to start with OggS bytes before valid MPEG frames; OggReader cannot skip leading ID3,
        // so dispatch must keep it on Mp3Reader instead of crashing inside OggReader.
        val mp3WithOggLikeGarbage = leadingId3 + "OggS".toByteArray(Charsets.ISO_8859_1) + buildMpegFrame() + buildMpegFrame()
        withTempFile("id3-then-oggs.mp3", mp3WithOggLikeGarbage) { path ->
            val result = MiuskTagger.read(path)
            assertEquals(ContainerFormat.MP3, result.properties.containerFormat)
            assertEquals("MP3 Title", result.tags.title)
        }
    }

    @Test
    fun `falls back to case-insensitive extension when header magic misses`() {
        val mpeg = buildMpegFrame()
        // 40 leading zeros exceed the 32-byte probe window, so magic match fails and .MP3 extension fallback kicks in.
        val data = ByteArray(40) + mpeg + mpeg
        withTempFile("DELAYED.MP3", data) { path ->
            val res = MiuskTagger.read(path)
            assertEquals(ContainerFormat.MP3, res.properties.containerFormat)
            assertEquals(44100, res.properties.sampleRate)
        }
    }

    @Test
    fun `DefaultAudioTagger respects reader ordering and deduplicates extensions`() {
        fun stubReader(name: String, ext: String, matchMagic: Boolean): AudioFormatReader = object : AudioFormatReader {
            override val supportedExtensions: Set<String> = setOf(ext)
            override fun matchesMagic(header: ByteArray): Boolean = matchMagic
            override fun read(channel: FileChannel, fileSize: Long, options: ReadOptions): AudioMetadataResult =
                AudioMetadataResult(AudioProperties(0L, 0), AudioTagData(title = name))
        }

        val tagger = DefaultAudioTagger(
            listOf(
                stubReader("first", "abc", matchMagic = false),
                stubReader("second", "abc", matchMagic = false),
            ),
        )
        assertEquals(setOf("abc"), tagger.supportedExtensions)
        withTempFile("file.ABC", byteArrayOf(1, 2, 3)) { path ->
            assertEquals("first", tagger.read(path).tags.title)
        }
    }

    @Test
    fun `EmbeddedPicture equality and hashCode compare byte contents and PictureType fromCode handles boundaries`() {
        val p1 = EmbeddedPicture("image/png", PictureType.FRONT_COVER, "desc", byteArrayOf(1, 2, 3), 10, 20)
        val p2 = EmbeddedPicture("image/png", PictureType.FRONT_COVER, "desc", byteArrayOf(1, 2, 3), 10, 20)
        val p3 = EmbeddedPicture("image/png", PictureType.FRONT_COVER, "desc", byteArrayOf(1, 2, 4), 10, 20)

        assertEquals(p1, p2)
        assertEquals(p1.hashCode(), p2.hashCode())
        assertNotEquals(p1, p3)
        assertTrue(setOf(p1).contains(p2))

        assertEquals(PictureType.OTHER, PictureType.fromCode(0))
        assertEquals(PictureType.FRONT_COVER, PictureType.fromCode(3))
        assertEquals(PictureType.PUBLISHER_LOGOTYPE, PictureType.fromCode(20))
        assertEquals(PictureType.OTHER, PictureType.fromCode(-1))
        assertEquals(PictureType.OTHER, PictureType.fromCode(21))
    }
}
