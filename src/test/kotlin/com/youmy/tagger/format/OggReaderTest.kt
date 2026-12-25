package com.youmy.tagger.format

import com.youmy.tagger.AudioCodec
import com.youmy.tagger.ContainerFormat
import com.youmy.tagger.ReadOptions
import com.youmy.tagger.testutil.ByteBuilder
import com.youmy.tagger.testutil.buildFlacMetadataBlock
import com.youmy.tagger.testutil.buildFlacPictureBlock
import com.youmy.tagger.testutil.buildFlacStreamInfo
import com.youmy.tagger.testutil.buildOggPage
import com.youmy.tagger.testutil.buildVorbisCommentBlock
import com.youmy.tagger.testutil.lacePacket
import com.youmy.tagger.testutil.minimalPng
import com.youmy.tagger.testutil.withTempChannel
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OggReaderTest {

    private fun vorbisIdPacket(channels: Int = 2, sampleRate: Int = 44100, nominalBitrate: Int = 128_000): ByteArray =
        ByteBuilder()
            .writeUInt8(1)
            .writeAscii("vorbis")
            .writeUInt32LE(0) // version
            .writeUInt8(channels)
            .writeUInt32LE(sampleRate)
            .writeUInt32LE(0) // max bitrate
            .writeUInt32LE(nominalBitrate)
            .writeUInt32LE(0) // min bitrate
            .writeUInt8(0xB8) // blocksize
            .writeUInt8(1) // framing flag
            .toByteArray()

    private fun opusIdPacket(channels: Int = 2, preSkip: Int = 312, inputSampleRate: Int = 44100): ByteArray =
        ByteBuilder()
            .writeAscii("OpusHead")
            .writeUInt8(1) // version
            .writeUInt8(channels)
            .writeUInt16LE(preSkip)
            .writeUInt32LE(inputSampleRate)
            .writeUInt16LE(0) // output gain
            .writeUInt8(0) // channel mapping family
            .toByteArray()

    @Test
    fun `parses Ogg Vorbis with multi-segment exact-255 and multi-page comment packet reassembly`() {
        val idPkt = vorbisIdPacket(channels = 2, sampleRate = 44100, nominalBitrate = 192_000)
        val png = minimalPng(128, 128)
        val b64 = Base64.getEncoder().encodeToString(buildFlacPictureBlock(data = png))
        val commentBody = buildVorbisCommentBlock(
            comments = listOf(
                "TITLE" to "Vorbis Song",
                "ARTIST" to "Vorbis Artist",
                "DESCRIPTION" to "x".repeat(200), // ensure comment packet exceeds 255 bytes
                "METADATA_BLOCK_PICTURE" to b64,
            ),
        )
        val commentPkt = ByteBuilder().writeUInt8(3).writeAscii("vorbis").writeBytes(commentBody).toByteArray()
        assertTrue(commentPkt.size > 255, "commentPkt must exceed 255 bytes for multi-page split test")

        // Split comment packet across two pages; first page ends with a full 255-byte segment (continuation).
        val splitPoint = 255
        val part1 = commentPkt.copyOfRange(0, splitPoint)
        val part2 = commentPkt.copyOfRange(splitPoint, commentPkt.size)

        val stream = ByteBuilder().apply {
            writeBytes(buildOggPage(headerType = 0x02, granulePosition = 0L, serialNumber = 42L, sequenceNumber = 0L, segmentSizes = lacePacket(idPkt), payload = idPkt))
            writeBytes(buildOggPage(headerType = 0x00, granulePosition = -1L, serialNumber = 42L, sequenceNumber = 1L, segmentSizes = listOf(255), payload = part1))
            writeBytes(buildOggPage(headerType = 0x01, granulePosition = -1L, serialNumber = 42L, sequenceNumber = 2L, segmentSizes = lacePacket(part2), payload = part2))
            // Valid audio page granule (10s at 44.1kHz)
            writeBytes(buildOggPage(headerType = 0x04, granulePosition = 441_000L, serialNumber = 42L, sequenceNumber = 3L, segmentSizes = listOf(4), payload = ByteArray(4)))
            // Trailing page with granule = -1 (should be skipped)
            writeBytes(buildOggPage(headerType = 0x04, granulePosition = -1L, serialNumber = 42L, sequenceNumber = 4L, segmentSizes = listOf(1), payload = ByteArray(1)))
            // Trailing page with different serial (should be skipped)
            writeBytes(buildOggPage(headerType = 0x04, granulePosition = 999_999L, serialNumber = 99L, sequenceNumber = 0L, segmentSizes = listOf(1), payload = ByteArray(1)))
        }.toByteArray()

        val res = withTempChannel(stream) { ch, size -> OggReader.read(ch, size, ReadOptions()) }
        assertTrue(res.warnings.isEmpty())
        assertEquals(ContainerFormat.OGG_VORBIS, res.properties.containerFormat)
        assertEquals(AudioCodec.VORBIS, res.properties.codec)
        assertFalse(res.properties.isLossless)
        assertEquals(44100, res.properties.sampleRate)
        assertEquals(2, res.properties.channels)
        assertEquals(10_000L, res.properties.durationMs)
        assertEquals("Vorbis Song", res.tags.title)
        assertEquals(listOf("Vorbis Artist"), res.tags.artists)
        assertEquals(1, res.tags.pictures.size)
        assertEquals(128, res.tags.pictures[0].width)
    }

    @Test
    fun `Ogg Vorbis falls back to nominal bitrate when granule is zero`() {
        val idPkt = vorbisIdPacket(channels = 2, sampleRate = 48000, nominalBitrate = 160_000)
        val commentPkt = ByteBuilder().writeUInt8(3).writeAscii("vorbis").writeBytes(buildVorbisCommentBlock(comments = emptyList())).toByteArray()
        val stream = buildOggPage(headerType = 0x02, granulePosition = 0L, serialNumber = 1L, sequenceNumber = 0L, segmentSizes = lacePacket(idPkt), payload = idPkt) +
            buildOggPage(headerType = 0x04, granulePosition = 0L, serialNumber = 1L, sequenceNumber = 1L, segmentSizes = lacePacket(commentPkt), payload = commentPkt)

        val res = withTempChannel(stream) { ch, size -> OggReader.read(ch, size, ReadOptions()) }
        assertEquals(0L, res.properties.durationMs)
        assertEquals(160, res.properties.bitrateKbps)
    }

    @Test
    fun `Ogg Vorbis handles exact 255-byte comment packet lacing boundary`() {
        val idPkt = vorbisIdPacket(channels = 2, sampleRate = 44100, nominalBitrate = 128_000)
        // Compute exact padding so commentPkt.size == 255 -> lacePacket returns [255, 0]
        val baseBody = buildVorbisCommentBlock(comments = listOf("TITLE" to "Exact255", "PAD" to ""))
        val prefixLen = 7 + baseBody.size // 1 byte type + 6 bytes "vorbis" + comment block
        val padLen = 255 - prefixLen
        val exactBody = buildVorbisCommentBlock(comments = listOf("TITLE" to "Exact255", "PAD" to "a".repeat(padLen)))
        val commentPkt = ByteBuilder().writeUInt8(3).writeAscii("vorbis").writeBytes(exactBody).toByteArray()
        assertEquals(255, commentPkt.size)
        assertEquals(listOf(255, 0), lacePacket(commentPkt))

        val stream = buildOggPage(headerType = 0x02, granulePosition = 0L, serialNumber = 11L, sequenceNumber = 0L, segmentSizes = lacePacket(idPkt), payload = idPkt) +
            buildOggPage(headerType = 0x04, granulePosition = 44_100L, serialNumber = 11L, sequenceNumber = 1L, segmentSizes = lacePacket(commentPkt), payload = commentPkt)

        val res = withTempChannel(stream) { ch, size -> OggReader.read(ch, size, ReadOptions()) }
        assertEquals("Exact255", res.tags.title)
        assertEquals(1_000L, res.properties.durationMs)
        assertTrue(res.warnings.isEmpty())
    }

    @Test
    fun `Ogg Opus uses 48kHz granule clock subtracts preSkip and converts R128 gains`() {
        val idPkt = opusIdPacket(channels = 2, preSkip = 480, inputSampleRate = 44100)
        val comments = buildVorbisCommentBlock(
            comments = listOf(
                "TITLE" to "Opus Track",
                "R128_TRACK_GAIN" to "-512", // -512/256 + 5 = 3.0 dB
                "R128_ALBUM_GAIN" to "256", // 256/256 + 5 = 6.0 dB
            ),
        )
        val commentPkt = ByteBuilder().writeAscii("OpusTags").writeBytes(comments).toByteArray()
        // granule = 48_000 * 5 + 480 => after preSkip subtraction = 5000 ms
        val stream = ByteBuilder().apply {
            writeBytes(buildOggPage(headerType = 0x02, granulePosition = 0L, serialNumber = 7L, sequenceNumber = 0L, segmentSizes = lacePacket(idPkt), payload = idPkt))
            writeBytes(buildOggPage(headerType = 0x00, granulePosition = 0L, serialNumber = 7L, sequenceNumber = 1L, segmentSizes = lacePacket(commentPkt), payload = commentPkt))
            writeBytes(buildOggPage(headerType = 0x04, granulePosition = 240_480L, serialNumber = 7L, sequenceNumber = 2L, segmentSizes = listOf(4), payload = ByteArray(4)))
        }.toByteArray()

        val res = withTempChannel(stream) { ch, size -> OggReader.read(ch, size, ReadOptions()) }
        assertEquals(ContainerFormat.OGG_OPUS, res.properties.containerFormat)
        assertEquals(AudioCodec.OPUS, res.properties.codec)
        assertEquals(44100, res.properties.sampleRate) // reports inputSampleRate
        assertEquals(5_000L, res.properties.durationMs) // calculated on 48kHz clock
        assertEquals(3.0, res.tags.replayGain.trackGainDb)
        assertEquals(6.0, res.tags.replayGain.albumGainDb)

        // inputSampleRate == 0 defaults to 48000
        val idZeroSr = opusIdPacket(channels = 1, preSkip = 0, inputSampleRate = 0)
        val s2 = buildOggPage(headerType = 0x02, granulePosition = 0L, serialNumber = 8L, sequenceNumber = 0L, segmentSizes = lacePacket(idZeroSr), payload = idZeroSr) +
            buildOggPage(headerType = 0x04, granulePosition = 48_000L, serialNumber = 8L, sequenceNumber = 1L, segmentSizes = listOf(2), payload = ByteArray(2))
        val r2 = withTempChannel(s2) { ch, size -> OggReader.read(ch, size, ReadOptions()) }
        assertEquals(48000, r2.properties.sampleRate)
        assertEquals(1, r2.properties.channels)
        assertEquals(1_000L, r2.properties.durationMs)
    }

    @Test
    fun `rejects missing ID packet and unsupported Ogg codec`() {
        assertFailsWith<IllegalArgumentException> {
            withTempChannel("OggS_short".toByteArray()) { ch, size -> OggReader.read(ch, size, ReadOptions()) }
        }

        val speexPkt = ByteBuilder().writeAscii("Speex   ").writeZeros(20).toByteArray()
        val speexStream = buildOggPage(headerType = 0x02, granulePosition = 0L, serialNumber = 1L, sequenceNumber = 0L, segmentSizes = lacePacket(speexPkt), payload = speexPkt)
        assertFailsWith<IllegalArgumentException> {
            withTempChannel(speexStream) { ch, size -> OggReader.read(ch, size, ReadOptions()) }
        }
    }

    @Test
    fun `skips interleaved foreign serial pages while reassembling header packets`() {
        val idPkt = vorbisIdPacket(channels = 2, sampleRate = 44100)
        val foreignPkt = ByteBuilder().writeAscii("OTHER").writeZeros(10).toByteArray()
        val commentBody = buildVorbisCommentBlock(comments = listOf("TITLE" to "Interleaved"))
        val commentPkt = ByteBuilder().writeUInt8(3).writeAscii("vorbis").writeBytes(commentBody).toByteArray()

        val stream = ByteBuilder().apply {
            writeBytes(buildOggPage(headerType = 0x02, granulePosition = 0L, serialNumber = 10L, sequenceNumber = 0L, segmentSizes = lacePacket(idPkt), payload = idPkt))
            writeBytes(buildOggPage(headerType = 0x02, granulePosition = 0L, serialNumber = 99L, sequenceNumber = 0L, segmentSizes = lacePacket(foreignPkt), payload = foreignPkt))
            writeBytes(buildOggPage(headerType = 0x04, granulePosition = 44_100L, serialNumber = 10L, sequenceNumber = 1L, segmentSizes = lacePacket(commentPkt), payload = commentPkt))
        }.toByteArray()

        val res = withTempChannel(stream) { ch, size -> OggReader.read(ch, size, ReadOptions()) }
        assertTrue(res.warnings.isEmpty())
        assertEquals("Interleaved", res.tags.title)
        assertEquals(1_000L, res.properties.durationMs)
    }

    @Test
    fun `parses Ogg FLAC stream info comments and native picture blocks`() {
        fun stream(totalSamples: Long): ByteArray {
            val idPkt = ByteBuilder()
                .writeUInt8(0x7F).writeAscii("FLAC")
                .writeUInt8(1).writeUInt8(0) // mapping version
                .writeUInt16BE(2) // header packets that follow
                .writeAscii("fLaC")
                .writeBytes(buildFlacMetadataBlock(0, false, buildFlacStreamInfo(96_000, 2, 24, totalSamples)))
                .toByteArray()
            val commentPkt = buildFlacMetadataBlock(4, false, buildVorbisCommentBlock(comments = listOf("TITLE" to "Ogg FLAC")))
            val picturePkt = buildFlacMetadataBlock(6, true, buildFlacPictureBlock(data = minimalPng(32, 16)))
            val audioPkt = ByteArray(100).also { it[0] = 0xFF.toByte(); it[1] = 0xF8.toByte() }
            return listOf(idPkt, commentPkt, picturePkt, audioPkt).foldIndexed(ByteArray(0)) { idx, acc, pkt ->
                acc + buildOggPage(
                    headerType = if (idx == 0) 0x02 else 0,
                    granulePosition = if (idx == 3) 192_000L else 0L,
                    sequenceNumber = idx.toLong(),
                    segmentSizes = lacePacket(pkt),
                    payload = pkt,
                )
            }
        }

        // totalSamples == 0 means "unknown" in STREAMINFO, so the last granule position is used instead.
        for (totalSamples in listOf(192_000L, 0L)) {
            val res = withTempChannel(stream(totalSamples)) { ch, size -> OggReader.read(ch, size, ReadOptions()) }
            assertTrue(res.warnings.isEmpty())
            assertEquals(ContainerFormat.OGG_FLAC, res.properties.containerFormat)
            assertEquals(AudioCodec.FLAC, res.properties.codec)
            assertTrue(res.properties.isLossless)
            assertEquals(96_000, res.properties.sampleRate)
            assertEquals(24, res.properties.bitDepth)
            assertEquals(2, res.properties.channels)
            assertEquals(2_000L, res.properties.durationMs)
            assertEquals("Ogg FLAC", res.tags.title)
            assertEquals(32, res.tags.pictures.single().width)
        }

        val noPictures = withTempChannel(stream(192_000L)) { ch, size -> OggReader.read(ch, size, ReadOptions(readPictures = false)) }
        assertTrue(noPictures.tags.pictures.isEmpty())
    }

    @Test
    fun `bitrate excludes header packets carrying cover art`() {
        val idPkt = vorbisIdPacket()
        val comments = buildVorbisCommentBlock(comments = listOf("COVER" to "x".repeat(50_000)))
        val commentPkt = ByteBuilder().writeUInt8(3).writeAscii("vorbis").writeBytes(comments).toByteArray()
        val audioPkt = ByteArray(16_000)
        val audioPage = buildOggPage(granulePosition = 44_100L, segmentSizes = lacePacket(audioPkt), payload = audioPkt)
        val stream = buildOggPage(headerType = 0x02, segmentSizes = lacePacket(idPkt), payload = idPkt) +
            buildOggPage(segmentSizes = lacePacket(commentPkt), payload = commentPkt) +
            audioPage

        val res = withTempChannel(stream) { ch, size -> OggReader.read(ch, size, ReadOptions()) }
        assertEquals(1_000L, res.properties.durationMs)
        assertEquals(audioPage.size * 8 / 1_000, res.properties.bitrateKbps)
    }
}
