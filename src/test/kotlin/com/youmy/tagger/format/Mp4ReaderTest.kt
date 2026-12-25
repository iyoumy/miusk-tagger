package com.youmy.tagger.format

import com.youmy.tagger.AudioCodec
import com.youmy.tagger.ContainerFormat
import com.youmy.tagger.CreditEntry
import com.youmy.tagger.CreditRole
import com.youmy.tagger.LyricsFormat
import com.youmy.tagger.PictureType
import com.youmy.tagger.ReadOptions
import com.youmy.tagger.testutil.ByteBuilder
import com.youmy.tagger.testutil.buildFlacMetadataBlock
import com.youmy.tagger.testutil.buildFlacStreamInfo
import com.youmy.tagger.testutil.buildMp4Box
import com.youmy.tagger.testutil.buildMp4DataBox
import com.youmy.tagger.testutil.buildMp4EofBox
import com.youmy.tagger.testutil.buildMp4FreeformItem
import com.youmy.tagger.testutil.buildMp4Ftyp
import com.youmy.tagger.testutil.buildMp4LargeBox
import com.youmy.tagger.testutil.buildMp4TextItem
import com.youmy.tagger.testutil.minimalJpeg
import com.youmy.tagger.testutil.minimalPng
import com.youmy.tagger.testutil.withTempChannel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Mp4ReaderTest {

    private fun mvhdV0(timeScale: Long, duration: Long): ByteArray = buildMp4Box(
        "mvhd",
        ByteBuilder()
            .writeUInt8(0) // version 0
            .writeZeros(3) // flags
            .writeUInt32BE(0) // ctime
            .writeUInt32BE(0) // mtime
            .writeUInt32BE(timeScale)
            .writeUInt32BE(duration)
            .writeZeros(20)
            .toByteArray(),
    )

    private fun mvhdV1(timeScale: Long, duration: Long): ByteArray = buildMp4Box(
        "mvhd",
        ByteBuilder()
            .writeUInt8(1) // version 1
            .writeZeros(3) // flags
            .writeInt64BE(0) // ctime
            .writeInt64BE(0) // mtime
            .writeUInt32BE(timeScale)
            .writeInt64BE(duration)
            .writeZeros(8)
            .toByteArray(),
    )

    private fun hdlrBox(handlerType: String): ByteArray = buildMp4Box(
        "hdlr",
        ByteBuilder()
            .writeUInt32BE(0) // version/flags
            .writeUInt32BE(0) // pre_defined
            .writeAscii(handlerType)
            .writeZeros(8)
            .toByteArray(),
    )

    private fun audioSampleEntry(codecType: String, channels: Int, sampleSize: Int, sampleRate: Int, extra: ByteArray = ByteArray(0)): ByteArray =
        buildMp4Box(
            codecType,
            ByteBuilder()
                .writeZeros(6) // reserved
                .writeUInt16BE(1) // data_reference_index
                .writeZeros(8) // reserved
                .writeUInt16BE(channels)
                .writeUInt16BE(sampleSize)
                .writeUInt32BE(0) // pre_defined + reserved
                .writeUInt32BE(sampleRate.toLong() shl 16) // 16.16 fixed point
                .writeBytes(extra)
                .toByteArray(),
        )

    private fun trakBox(handlerType: String, sampleEntry: ByteArray, mdhdBox: ByteArray? = null): ByteArray {
        val stsd = buildMp4Box(
            "stsd",
            ByteBuilder()
                .writeUInt32BE(0) // version/flags
                .writeUInt32BE(1) // entry_count
                .writeBytes(sampleEntry)
                .toByteArray(),
        )
        val stbl = buildMp4Box("stbl", stsd)
        val minf = buildMp4Box("minf", stbl)
        val mdiaPayload = ByteBuilder().apply {
            if (mdhdBox != null) writeBytes(mdhdBox)
            writeBytes(hdlrBox(handlerType))
            writeBytes(minf)
        }.toByteArray()
        return buildMp4Box("trak", buildMp4Box("mdia", mdiaPayload))
    }

    private fun metaBox(ilstItems: List<ByteArray>): ByteArray {
        val ilst = buildMp4Box(
            "ilst",
            ByteBuilder().apply { ilstItems.forEach { writeBytes(it) } }.toByteArray(),
        )
        return buildMp4Box("meta", ByteBuilder().writeUInt32BE(0).writeBytes(ilst).toByteArray())
    }

    private fun alacMagicCookie(bitDepth: Int, channels: Int, sampleRate: Int): ByteArray = buildMp4Box(
        "alac",
        ByteBuilder()
            .writeUInt32BE(0) // FullBox version + flags
            .writeUInt32BE(4096) // frameLength
            .writeUInt8(0) // compatibleVersion
            .writeUInt8(bitDepth) // offset +17 inside alac box header? Wait: 8(hdr)+4(fullbox)+4(frameLen)+1(compat)=17
            .writeUInt8(40) // pb
            .writeUInt8(10) // mb
            .writeUInt8(14) // kb
            .writeUInt8(channels) // offset +21
            .writeUInt16BE(255) // maxRun
            .writeUInt32BE(0) // maxFrameBytes
            .writeUInt32BE(0) // avgBitRate
            .writeUInt32BE(sampleRate) // offset +32
            .toByteArray(),
    )

    @Test
    fun `parses full AAC MP4 with udta meta ilst freeform atoms and cover art`() {
        val jpeg = minimalJpeg(500, 500)
        val png = minimalPng(600, 600)
        val items = listOf(
            buildMp4TextItem("\u00A9nam", listOf("Midnight City")),
            buildMp4TextItem("sonm", listOf("Midnight Sort")),
            buildMp4TextItem("\u00A9alb", listOf("Hurry Up")),
            buildMp4TextItem("soal", listOf("Hurry Sort")),
            buildMp4TextItem("\u00A9ART", listOf("M83", "Guest")),
            buildMp4TextItem("aART", listOf("M83")),
            buildMp4TextItem("\u00A9wrt", listOf("Anthony Gonzalez")),
            buildMp4TextItem("\u00A9gen", listOf("Synthpop")),
            buildMp4Box("gnre", buildMp4DataBox(0, ByteBuilder().writeUInt16BE(18).toByteArray())), // 1-based -> index 17 = Rock
            buildMp4Box("trkn", buildMp4DataBox(0, ByteBuilder().writeUInt16BE(0).writeUInt16BE(2).writeUInt16BE(11).toByteArray())),
            buildMp4Box("disk", buildMp4DataBox(0, ByteBuilder().writeUInt16BE(0).writeUInt16BE(1).writeUInt16BE(2).toByteArray())),
            buildMp4Box("cpil", buildMp4DataBox(21, byteArrayOf(1))),
            buildMp4Box("tmpo", buildMp4DataBox(21, ByteBuilder().writeUInt16BE(105).toByteArray())),
            buildMp4TextItem("\u00A9day", listOf("2011-10-18")),
            buildMp4TextItem("\u00A9cmt", listOf("Classic")),
            buildMp4TextItem("\u00A9grp", listOf("Favorites")),
            buildMp4TextItem("\u00A9lyr", listOf("[00:10.00]Waiting in a car")),
            buildMp4Box("covr", buildMp4DataBox(13, jpeg) + buildMp4DataBox(14, png)),
            buildMp4FreeformItem(name = "REPLAYGAIN_TRACK_GAIN", values = listOf("-7.1 dB")),
            buildMp4FreeformItem(name = "REPLAYGAIN_TRACK_PEAK", values = listOf("0.98")),
            buildMp4FreeformItem(name = "REPLAYGAIN_ALBUM_GAIN", values = listOf("-6.0 dB")),
            buildMp4FreeformItem(name = "REPLAYGAIN_ALBUM_PEAK", values = listOf("1.0")),
            buildMp4FreeformItem(name = "MUSICBRAINZ TRACK ID", values = listOf("rec-1")),
            buildMp4FreeformItem(name = "MUSICBRAINZ RELEASE TRACK ID", values = listOf("trk-1")),
            buildMp4FreeformItem(name = "MUSICBRAINZ ALBUM ID", values = listOf("rel-1")),
            buildMp4FreeformItem(name = "MUSICBRAINZ RELEASE GROUP ID", values = listOf("rg-1")),
            buildMp4FreeformItem(name = "MUSICBRAINZ ARTIST ID", values = listOf("a-1", "a-2")),
            buildMp4FreeformItem(name = "MUSICBRAINZ ALBUM ARTIST ID", values = listOf("aa-1")),
            buildMp4FreeformItem(name = "ORIGINALDATE", values = listOf("2010")),
            buildMp4FreeformItem(name = "PRODUCER", values = listOf("Justin Meldal-Johnsen")),
            buildMp4FreeformItem(name = "LYRICIST", values = listOf("Yann Gonzalez")),
            buildMp4FreeformItem(name = "ARRANGER", values = listOf("Arr")),
            buildMp4FreeformItem(name = "CONDUCTOR", values = listOf("Cond")),
            buildMp4FreeformItem(name = "MIXER", values = listOf("Mix")),
        )

        val videoTrak = trakBox("vide", audioSampleEntry("avc1", 0, 0, 0))
        val soundTrak = trakBox("soun", audioSampleEntry("mp4a", 2, 16, 44100))
        val udta = buildMp4Box("udta", metaBox(items))
        val moov = buildMp4Box("moov", mvhdV0(1000L, 10_000L) + videoTrak + soundTrak + udta)
        val mdatPayload = ByteArray(16_000)
        val file = buildMp4Ftyp() + moov + buildMp4EofBox("mdat", mdatPayload)

        val res = withTempChannel(file) { ch, size -> Mp4Reader.read(ch, size, ReadOptions()) }
        assertTrue(res.warnings.isEmpty())
        assertEquals(ContainerFormat.MP4, res.properties.containerFormat)
        assertEquals(AudioCodec.AAC, res.properties.codec)
        assertFalse(res.properties.isLossless)
        assertEquals(10_000L, res.properties.durationMs)
        assertEquals(44100, res.properties.sampleRate)
        assertEquals(2, res.properties.channels)
        assertNull(res.properties.bitDepth)
        assertEquals(((mdatPayload.size.toLong() * 8L) / 10_000L).toInt(), res.properties.bitrateKbps)

        val t = res.tags
        assertEquals("Midnight City", t.title)
        assertEquals("Midnight Sort", t.sortTitle)
        assertEquals("Hurry Up", t.album)
        assertEquals("Hurry Sort", t.sortAlbum)
        assertEquals(listOf("M83", "Guest"), t.artists)
        assertEquals(listOf("M83"), t.albumArtists)
        assertEquals(listOf("Synthpop", "Rock"), t.genres)
        assertEquals(2, t.trackNumber)
        assertEquals(11, t.trackTotal)
        assertEquals(1, t.discNumber)
        assertEquals(2, t.discTotal)
        assertTrue(t.isCompilation)
        assertEquals(105, t.bpm)
        assertEquals(2011, t.year)
        assertEquals("2011-10-18", t.releaseDate)
        assertEquals(2010, t.originalYear)
        assertEquals("Classic", t.comment)
        assertEquals("Favorites", t.grouping)
        assertEquals(1, t.lyrics.size)
        assertEquals(LyricsFormat.LRC, t.lyrics[0].format)
        assertTrue(t.lyrics[0].isSynced)
        assertEquals(2, t.pictures.size)
        assertEquals(PictureType.FRONT_COVER, t.pictures[0].pictureType)
        assertEquals("image/jpeg", t.pictures[0].mimeType)
        assertEquals(500, t.pictures[0].width)
        assertEquals("image/png", t.pictures[1].mimeType)
        assertEquals(600, t.pictures[1].width)
        assertEquals(-7.1, t.replayGain.trackGainDb)
        assertEquals(0.98, t.replayGain.trackPeak)
        assertEquals(-6.0, t.replayGain.albumGainDb)
        assertEquals(1.0, t.replayGain.albumPeak)
        assertEquals("rec-1", t.musicBrainz.recordingId)
        assertEquals("trk-1", t.musicBrainz.trackId)
        assertEquals("rel-1", t.musicBrainz.releaseId)
        assertEquals("rg-1", t.musicBrainz.releaseGroupId)
        assertEquals(listOf("a-1", "a-2"), t.musicBrainz.artistIds)
        assertEquals(listOf("aa-1"), t.musicBrainz.albumArtistIds)
        assertTrue(CreditEntry("Anthony Gonzalez", CreditRole.COMPOSER) in t.credits)
        assertTrue(CreditEntry("Justin Meldal-Johnsen", CreditRole.PRODUCER) in t.credits)
        assertTrue(CreditEntry("Yann Gonzalez", CreditRole.LYRICIST) in t.credits)
        assertTrue(CreditEntry("Arr", CreditRole.ARRANGER) in t.credits)
        assertTrue(CreditEntry("Cond", CreditRole.CONDUCTOR) in t.credits)
        assertTrue(CreditEntry("Mix", CreditRole.MIXER) in t.credits)

        // maxPictureBytes warning & readPictures=false
        val capped = withTempChannel(file) { ch, size -> Mp4Reader.read(ch, size, ReadOptions(maxPictureBytes = 10, readLyrics = false)) }
        assertTrue(capped.tags.pictures.isEmpty())
        assertTrue(capped.tags.lyrics.isEmpty())
        assertEquals(2, capped.warnings.count { it.code == "PICTURE_TOO_LARGE" })
    }

    @Test
    fun `parses ALAC with magic cookie and fallback plus mvhd v1 mdhd fallback large box and direct moov meta`() {
        // Note: parseAlacEntry reads bitDepth at i+17, channels at i+21, sampleRate at i+32
        // where i starts at sampleEntry offset 28 (boxSize@28..31, boxType@32..35).
        val cookie = alacMagicCookie(bitDepth = 24, channels = 2, sampleRate = 96_000)
        // Build sample entry whose payload starts at 28 bytes before cookie.
        val alacEntry = audioSampleEntry("alac", channels = 2, sampleSize = 16, sampleRate = 48_000, extra = cookie)
        val mdhdFallback = buildMp4Box(
            "mdhd",
            ByteBuilder().writeUInt32BE(0).writeUInt32BE(0).writeUInt32BE(0).writeUInt32BE(1000).writeUInt32BE(5_000).toByteArray(),
        )
        // mvhd has duration 0 so reader falls back to mdhd; meta directly under moov (no udta)
        val directMeta = metaBox(listOf(buildMp4TextItem("\u00A9nam", listOf("Direct Meta"))))
        val moovPayload = mvhdV0(1000L, 0L) + trakBox("soun", alacEntry, mdhdBox = mdhdFallback) + directMeta
        val file = buildMp4Ftyp() + buildMp4LargeBox("moov", moovPayload)

        val res = withTempChannel(file) { ch, size -> Mp4Reader.read(ch, size, ReadOptions()) }
        assertEquals(AudioCodec.ALAC, res.properties.codec)
        assertTrue(res.properties.isLossless)
        assertEquals(5_000L, res.properties.durationMs)
        assertEquals(24, res.properties.bitDepth)
        assertEquals(2, res.properties.channels)
        assertEquals(96_000, res.properties.sampleRate)
        assertEquals("Direct Meta", res.tags.title)

        // ALAC without inner cookie falls back to sampleEntry header fields
        val noCookie = buildMp4Ftyp() + buildMp4Box("moov", mvhdV1(1000L, 8_000L) + trakBox("soun", audioSampleEntry("alac", 2, 16, 44100)))
        val rNoCookie = withTempChannel(noCookie) { ch, size -> Mp4Reader.read(ch, size, ReadOptions()) }
        assertEquals(AudioCodec.ALAC, rNoCookie.properties.codec)
        assertEquals(8_000L, rNoCookie.properties.durationMs)
        assertEquals(44100, rNoCookie.properties.sampleRate)
        assertEquals(16, rNoCookie.properties.bitDepth)
        assertEquals(2, rNoCookie.properties.channels)

        // fLaC and Opus codecs in MP4
        val flacMp4 = buildMp4Ftyp() + buildMp4Box("moov", mvhdV0(1000L, 2_000L) + trakBox("soun", audioSampleEntry("fLaC", 2, 16, 48000)))
        val rFlac = withTempChannel(flacMp4) { ch, size -> Mp4Reader.read(ch, size, ReadOptions()) }
        assertEquals(AudioCodec.FLAC, rFlac.properties.codec)
        assertTrue(rFlac.properties.isLossless)
        assertEquals(48_000, rFlac.properties.sampleRate)

        // dfLa STREAMINFO overrides the sample entry, which cannot express 96 kHz
        val dfLa = buildMp4Box("dfLa", ByteArray(4) + buildFlacMetadataBlock(0, true, buildFlacStreamInfo(96_000, 2, 24, 0L)))
        val hiRes = buildMp4Ftyp() + buildMp4Box("moov", mvhdV0(1000L, 2_000L) + trakBox("soun", audioSampleEntry("fLaC", 2, 16, 48000, dfLa)))
        val rHiRes = withTempChannel(hiRes) { ch, size -> Mp4Reader.read(ch, size, ReadOptions()) }
        assertEquals(96_000, rHiRes.properties.sampleRate)
        assertEquals(24, rHiRes.properties.bitDepth)

        val ac3 = buildMp4Ftyp() + buildMp4Box("moov", mvhdV0(1000L, 2_000L) + trakBox("soun", audioSampleEntry("ac-3", 2, 16, 48000)))
        val rAc3 = withTempChannel(ac3) { ch, size -> Mp4Reader.read(ch, size, ReadOptions()) }
        assertEquals(AudioCodec.UNKNOWN, rAc3.properties.codec)
        assertEquals(48_000, rAc3.properties.sampleRate)

        val opusMp4 = buildMp4Ftyp() + buildMp4Box("moov", mvhdV0(1000L, 2_000L) + trakBox("soun", audioSampleEntry("Opus", 2, 16, 48000)))
        val rOpus = withTempChannel(opusMp4) { ch, size -> Mp4Reader.read(ch, size, ReadOptions()) }
        assertEquals(AudioCodec.OPUS, rOpus.properties.codec)
        assertFalse(rOpus.properties.isLossless)
    }

    @Test
    fun `stops safely on malformed box size and throws when moov is missing`() {
        val noMoov = buildMp4Ftyp() + ByteBuilder().writeUInt32BE(4).writeAscii("junk").toByteArray()
        assertFailsWith<IllegalArgumentException> {
            withTempChannel(noMoov) { ch, size -> Mp4Reader.read(ch, size, ReadOptions()) }
        }
    }

    @Test
    fun `does not loop or throw on overflowing alac sub-box sizes and truncated mvhd v1`() {
        for (evilSize in listOf(0xFFFFFFF8L, 0xFFFFFFFFL)) {
            val evilSubBoxes = ByteBuilder()
                .writeUInt32BE(8L)
                .writeAscii("free")
                .writeUInt32BE(evilSize)
                .writeAscii("free")
                .writeZeros(16)
                .toByteArray()
            val alacEntry = audioSampleEntry("alac", channels = 2, sampleSize = 16, sampleRate = 44100, extra = evilSubBoxes)
            // Truncated mvhd v1 (only 24 bytes instead of >= 32)
            val truncatedMvhdV1 = buildMp4Box(
                "mvhd",
                ByteBuilder()
                    .writeUInt8(1)
                    .writeZeros(3)
                    .writeInt64BE(0)
                    .writeInt64BE(0)
                    .writeUInt32BE(1000)
                    .toByteArray(),
            )
            val file = buildMp4Ftyp() + buildMp4Box("moov", truncatedMvhdV1 + trakBox("soun", alacEntry))
            val res = withTempChannel(file) { ch, size -> Mp4Reader.read(ch, size, ReadOptions()) }
            assertEquals(AudioCodec.ALAC, res.properties.codec)
            assertEquals(0L, res.properties.durationMs)
            assertEquals(44100, res.properties.sampleRate)
        }
    }

    @Test
    fun `clamps overflowing mvhd v1 duration at Long MAX_VALUE boundary and ignores unknown versions`() {
        // Exact boundary where wholeSeconds == Long.MAX_VALUE / 1000L and remainderMs == 808 (would overflow Long by 1).
        val maxWholeSeconds = Long.MAX_VALUE / 1000L
        val boundaryDuration = maxWholeSeconds * 500L + 404L
        val boundaryFile = buildMp4Ftyp() + buildMp4Box("moov", mvhdV1(500L, boundaryDuration))
        val boundaryRes = withTempChannel(boundaryFile) { ch, size -> Mp4Reader.read(ch, size, ReadOptions()) }
        assertEquals(Long.MAX_VALUE, boundaryRes.properties.durationMs)

        // Exact Long.MAX_VALUE ms without overflow (wholeSeconds == Long.MAX_VALUE / 1000L, remainderMs == 807)
        val exactMaxFile = buildMp4Ftyp() + buildMp4Box("moov", mvhdV1(1000L, Long.MAX_VALUE))
        val exactMaxRes = withTempChannel(exactMaxFile) { ch, size -> Mp4Reader.read(ch, size, ReadOptions()) }
        assertEquals(Long.MAX_VALUE, exactMaxRes.properties.durationMs)

        // Unsupported mvhd version (version == 2) returns 0ms safely
        val unknownVersionMvhd = buildMp4Box(
            "mvhd",
            ByteBuilder().writeUInt8(2).writeZeros(31).toByteArray(),
        )
        val unknownFile = buildMp4Ftyp() + buildMp4Box("moov", unknownVersionMvhd)
        val unknownRes = withTempChannel(unknownFile) { ch, size -> Mp4Reader.read(ch, size, ReadOptions()) }
        assertEquals(0L, unknownRes.properties.durationMs)
    }

    @Test
    fun `freeform ARTISTS wins over joined artist atom`() {
        val items = listOf(
            buildMp4TextItem("\u00A9ART", listOf("A feat. B")),
            buildMp4FreeformItem(name = "ARTISTS", values = listOf("A", "B")),
            buildMp4TextItem("aART", listOf("A & B")),
            buildMp4FreeformItem(name = "ALBUMARTISTS", values = listOf("A", "B")),
        )
        val file = buildMp4Ftyp() + buildMp4Box("moov", buildMp4Box("udta", metaBox(items)))
        val tags = withTempChannel(file) { ch, size -> Mp4Reader.read(ch, size, ReadOptions()) }.tags
        assertEquals(listOf("A", "B"), tags.artists)
        assertEquals("A feat. B", tags.displayArtist)
        assertEquals(listOf("A & B"), tags.albumArtists)
    }
}
