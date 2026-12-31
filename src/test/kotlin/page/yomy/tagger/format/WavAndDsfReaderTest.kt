package page.yomy.tagger.format

import page.yomy.tagger.AudioCodec
import page.yomy.tagger.ContainerFormat
import page.yomy.tagger.ReadOptions
import page.yomy.tagger.testutil.ByteBuilder
import page.yomy.tagger.testutil.buildDsfFile
import page.yomy.tagger.testutil.buildId3v2Frame
import page.yomy.tagger.testutil.buildId3v2Tag
import page.yomy.tagger.testutil.buildWavChunk
import page.yomy.tagger.testutil.buildWavFile
import page.yomy.tagger.testutil.withTempChannel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class WavAndDsfReaderTest {

    private fun pcmFmtChunk(channels: Int, sampleRate: Int, bitDepth: Int): ByteArray {
        val byteRate = sampleRate * channels * (bitDepth / 8)
        val blockAlign = channels * (bitDepth / 8)
        return buildWavChunk(
            "fmt ",
            ByteBuilder()
                .writeUInt16LE(1) // PCM
                .writeUInt16LE(channels)
                .writeUInt32LE(sampleRate)
                .writeUInt32LE(byteRate)
                .writeUInt16LE(blockAlign)
                .writeUInt16LE(bitDepth)
                .toByteArray(),
        )
    }

    // -----------------------------------------------------------------------
    // WAV
    // -----------------------------------------------------------------------

    @Test
    fun `WAV parses PCM properties word-aligned odd chunks LIST INFO and ID3 precedence`() {
        val infoBody = ByteBuilder().apply {
            writeAscii("INFO")
            // Odd-length subchunk values (with null terminator / padding)
            writeBytes(buildWavChunk("INAM", "INFO Title".toByteArray(Charsets.ISO_8859_1))) // 10B
            writeBytes(buildWavChunk("IART", "Björk".toByteArray(Charsets.UTF_8) + byteArrayOf(0))) // 7B -> padded!
            writeBytes(buildWavChunk("IPRD", "INFO Album".toByteArray(Charsets.ISO_8859_1)))
            writeBytes(buildWavChunk("IGNR", "Jazz!".toByteArray(Charsets.ISO_8859_1))) // 5B -> padded!
            writeBytes(buildWavChunk("ICRD", "2023-06".toByteArray(Charsets.ISO_8859_1)))
            writeBytes(buildWavChunk("ICMT", "Note!".toByteArray(Charsets.ISO_8859_1)))
            writeBytes(buildWavChunk("ITRK", "4".toByteArray(Charsets.ISO_8859_1)))
        }.toByteArray()

        val otherList = buildWavChunk("LIST", "adtl_ignored".toByteArray(Charsets.ISO_8859_1))

        val id3 = buildId3v2Tag(
            majorVersion = 3,
            frames = listOf(
                buildId3v2Frame(3, "TIT2", ByteBuilder().writeUInt8(3).writeUtf8("ID3 Title").toByteArray()),
            ),
        )

        // Odd-sized data chunk (176_401 bytes for 44.1kHz 16-bit stereo = 1000ms) -> word-aligned pad byte before LIST
        val oddData = ByteArray(176_401)
        val wav = buildWavFile(
            listOf(
                pcmFmtChunk(channels = 2, sampleRate = 44100, bitDepth = 16),
                buildWavChunk("data", oddData),
                otherList,
                buildWavChunk("LIST", infoBody),
                buildWavChunk("id3 ", id3), // lowercase "id3 "
            ),
        )

        val res = withTempChannel(wav) { ch, size -> WavReader.read(ch, size, ReadOptions()) }
        assertTrue(res.warnings.isEmpty())
        assertEquals(ContainerFormat.WAV, res.properties.containerFormat)
        assertEquals(AudioCodec.PCM, res.properties.codec)
        assertTrue(res.properties.isLossless)
        assertEquals(44100, res.properties.sampleRate)
        assertEquals(16, res.properties.bitDepth)
        assertEquals(2, res.properties.channels)
        assertEquals(1000L, res.properties.durationMs)
        assertEquals(1411, res.properties.bitrateKbps)

        // ID3 overrides title; LIST/INFO fills remaining fields
        assertEquals("ID3 Title", res.tags.title)
        assertEquals(listOf("Björk"), res.tags.artists)
        assertEquals("INFO Album", res.tags.album)
        assertEquals(listOf("Jazz!"), res.tags.genres)
        assertEquals("2023-06", res.tags.releaseDate)
        assertEquals(2023, res.tags.year)
        assertEquals("Note!", res.tags.comment)
        assertEquals(4, res.tags.trackNumber)

        // Uppercase "ID3 " chunk also supported + 24-bit/96kHz
        val wavUpper = buildWavFile(
            listOf(
                pcmFmtChunk(channels = 2, sampleRate = 96000, bitDepth = 24),
                buildWavChunk("data", ByteArray(576_000)), // 1s
                buildWavChunk("ID3 ", id3),
            ),
        )
        val rUpper = withTempChannel(wavUpper) { ch, size -> WavReader.read(ch, size, ReadOptions()) }
        assertEquals(96000, rUpper.properties.sampleRate)
        assertEquals(24, rUpper.properties.bitDepth)
        assertEquals(1000L, rUpper.properties.durationMs)
        assertEquals("ID3 Title", rUpper.tags.title)
    }

    @Test
    fun `WAV handles truncated chunk safely and rejects invalid header`() {
        val truncatedChunk = ByteBuilder().writeAscii("data").writeUInt32LE(5000).writeZeros(10).toByteArray()
        val wav = buildWavFile(listOf(pcmFmtChunk(2, 44100, 16), truncatedChunk))
        val res = withTempChannel(wav) { ch, size -> WavReader.read(ch, size, ReadOptions()) }
        assertEquals(44100, res.properties.sampleRate)
        assertEquals(0L, res.properties.durationMs)
        assertEquals(listOf("WAV_DATA_TRUNCATED"), res.warnings.map { it.code })

        // Streamed encoders leave 0xFFFFFFFF as the data size; duration comes from the bytes actually present.
        for (declared in listOf(0xFFFFFFFFL, 352_800L)) {
            val oneSecond = ByteBuilder().writeAscii("data").writeUInt32LE(declared).writeZeros(176_400).toByteArray()
            val streamed = withTempChannel(buildWavFile(listOf(pcmFmtChunk(2, 44100, 16), oneSecond))) { ch, size ->
                WavReader.read(ch, size, ReadOptions())
            }
            assertEquals(1_000L, streamed.properties.durationMs)
            assertEquals(listOf("WAV_DATA_TRUNCATED"), streamed.warnings.map { it.code })
        }

        assertFailsWith<IllegalArgumentException> {
            withTempChannel("RIFFxxxxAVI ".toByteArray()) { ch, size -> WavReader.read(ch, size, ReadOptions()) }
        }
    }

    // -----------------------------------------------------------------------
    // DSF
    // -----------------------------------------------------------------------

    @Test
    fun `DSF parses DSD64 DSD128 extra dsdChunk bytes and embedded ID3v2`() {
        val id3 = buildId3v2Tag(
            majorVersion = 4,
            frames = listOf(
                buildId3v2Frame(4, "TIT2", ByteBuilder().writeUInt8(3).writeUtf8("DSD Track").toByteArray()),
            ),
        )
        val dsf64 = buildDsfFile(
            dsdChunkExtraBytes = 8,
            channels = 2,
            sampleRate = 2_822_400,
            bitDepth = 1,
            sampleCount = 2_822_400L * 10L,
            id3Bytes = id3,
        )
        val r64 = withTempChannel(dsf64) { ch, size -> DsfReader.read(ch, size, ReadOptions()) }
        assertTrue(r64.warnings.isEmpty())
        assertEquals(ContainerFormat.DSF, r64.properties.containerFormat)
        assertEquals(AudioCodec.DSD, r64.properties.codec)
        assertTrue(r64.properties.isLossless)
        assertEquals(2_822_400, r64.properties.sampleRate)
        assertEquals(1, r64.properties.bitDepth)
        assertEquals(2, r64.properties.channels)
        assertEquals(10_000L, r64.properties.durationMs)
        assertEquals(5644, r64.properties.bitrateKbps)
        assertEquals("DSD Track", r64.tags.title)

        // DSD128 without metadata (metadataOffset = 0)
        val dsf128 = buildDsfFile(channels = 2, sampleRate = 5_644_800, bitDepth = 1, sampleCount = 5_644_800L * 2L, id3Bytes = null)
        val r128 = withTempChannel(dsf128) { ch, size -> DsfReader.read(ch, size, ReadOptions()) }
        assertEquals(2_000L, r128.properties.durationMs)
        assertEquals(11289, r128.properties.bitrateKbps)
        assertEquals(null, r128.tags.title)

        // Out-of-bounds metadataOffset ignored safely
        val badOffset = buildDsfFile(id3Bytes = null, overrideMetadataOffset = 999_999L)
        val rBad = withTempChannel(badOffset) { ch, size -> DsfReader.read(ch, size, ReadOptions()) }
        assertEquals(null, rBad.tags.title)
        assertTrue(rBad.warnings.isEmpty())
    }

    @Test
    fun `DSF handles truncated fmt chunk and rejects invalid header`() {
        val truncatedFmt = ByteBuilder()
            .writeAscii("DSD ")
            .writeInt64LE(28L)
            .writeInt64LE(40L)
            .writeInt64LE(0L)
            .writeAscii("fmt ")
            .writeZeros(8)
            .toByteArray()
        val res = withTempChannel(truncatedFmt) { ch, size -> DsfReader.read(ch, size, ReadOptions()) }
        assertEquals(ContainerFormat.DSF, res.properties.containerFormat)
        assertEquals(0L, res.properties.durationMs)

        assertFailsWith<IllegalArgumentException> {
            withTempChannel("NOT_DSF_HEADER".toByteArray()) { ch, size -> DsfReader.read(ch, size, ReadOptions()) }
        }
    }

    @Test
    fun `DSF clamps overflowing sampleCount and rejects overflowing dsdChunkSize`() {
        val hugeSamples = buildDsfFile(
            channels = 2,
            sampleRate = 2_822_400,
            bitDepth = 1,
            sampleCount = Long.MAX_VALUE,
            id3Bytes = null,
        )
        val res = withTempChannel(hugeSamples) { ch, size -> DsfReader.read(ch, size, ReadOptions()) }
        assertTrue(res.properties.durationMs > 0L)

        val evilChunkSize = ByteBuilder()
            .writeAscii("DSD ")
            .writeInt64LE(Long.MAX_VALUE)
            .writeInt64LE(Long.MAX_VALUE)
            .writeInt64LE(0L)
            .writeZeros(52)
            .toByteArray()
        val rEvil = withTempChannel(evilChunkSize) { ch, size -> DsfReader.read(ch, size, ReadOptions()) }
        assertEquals(0L, rEvil.properties.durationMs)
    }

    @Test
    fun `WAV reads RF64 and BW64 data size from ds64 and keeps parsing later chunks`() {
        fun ds64(dataSize: Long) = buildWavChunk(
            "ds64",
            ByteBuilder().writeInt64LE(0L).writeInt64LE(dataSize).writeInt64LE(0L).writeUInt32LE(0).toByteArray(),
        )
        val data = ByteBuilder().writeAscii("data").writeUInt32LE(0xFFFFFFFFL).writeZeros(176_400).toByteArray()
        val info = buildWavChunk("LIST", "INFO".toByteArray() + buildWavChunk("INAM", "Big File".toByteArray()))

        for (id in listOf("RF64", "BW64")) {
            val file = buildWavFile(listOf(ds64(176_400L), pcmFmtChunk(2, 44100, 16), data, info))
            id.toByteArray().copyInto(file)
            val res = withTempChannel(file) { ch, size -> WavReader.read(ch, size, ReadOptions()) }
            assertTrue(res.warnings.isEmpty())
            assertEquals(1_000L, res.properties.durationMs)
            assertEquals("Big File", res.tags.title)
        }

        // A bogus 64-bit size must neither overflow nor be trusted.
        val bogus = buildWavFile(listOf(ds64(Long.MAX_VALUE), pcmFmtChunk(2, 44100, 16), data))
        val res = withTempChannel(bogus) { ch, size -> WavReader.read(ch, size, ReadOptions()) }
        assertEquals(1_000L, res.properties.durationMs)
        assertEquals(listOf("WAV_DATA_TRUNCATED"), res.warnings.map { it.code })
    }

    @Test
    fun `WAV reports the real codec and reads IPRT track numbers`() {
        fun codecOf(tag: Int, subFormat: Int? = null): AudioCodec {
            val fmt = ByteBuilder().writeUInt16LE(tag).writeUInt16LE(2).writeUInt32LE(44100).writeUInt32LE(16_000).writeUInt16LE(1).writeUInt16LE(16)
            if (subFormat != null) fmt.writeUInt16LE(22).writeUInt16LE(16).writeUInt32LE(3).writeUInt16LE(subFormat).writeZeros(14)
            val wav = buildWavFile(listOf(buildWavChunk("fmt ", fmt.toByteArray())))
            return withTempChannel(wav) { ch, size -> WavReader.read(ch, size, ReadOptions()) }.properties.also {
                assertEquals(it.codec == AudioCodec.PCM, it.isLossless)
            }.codec
        }
        assertEquals(AudioCodec.PCM, codecOf(0x0001))
        assertEquals(AudioCodec.PCM, codecOf(0x0003))
        assertEquals(AudioCodec.PCM, codecOf(0xFFFE, subFormat = 0x0001))
        assertEquals(AudioCodec.MP3, codecOf(0x0055))
        assertEquals(AudioCodec.UNKNOWN, codecOf(0x0011))

        val info = buildWavChunk("LIST", "INFO".toByteArray() + buildWavChunk("IPRT", "3/12".toByteArray()))
        val tags = withTempChannel(buildWavFile(listOf(info))) { ch, size -> WavReader.read(ch, size, ReadOptions()) }.tags
        assertEquals(3, tags.trackNumber)
        assertEquals(12, tags.trackTotal)
    }

    @Test
    fun `DSF treats bits per sample 8 as bit order rather than depth`() {
        val props = withTempChannel(buildDsfFile(bitDepth = 8)) { ch, size -> DsfReader.read(ch, size, ReadOptions()) }.properties
        assertEquals(1, props.bitDepth)
        assertEquals(5_644, props.bitrateKbps)
    }
}
