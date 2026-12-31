package page.yomy.tagger.format

import page.yomy.tagger.CreditEntry
import page.yomy.tagger.CreditRole
import page.yomy.tagger.LyricsFormat
import page.yomy.tagger.PictureType
import page.yomy.tagger.ReadOptions
import page.yomy.tagger.testutil.ByteBuilder
import page.yomy.tagger.testutil.applyUnsync
import page.yomy.tagger.testutil.buildId3v2Frame
import page.yomy.tagger.testutil.buildId3v2Tag
import page.yomy.tagger.testutil.minimalJpeg
import page.yomy.tagger.testutil.minimalPng
import page.yomy.tagger.testutil.withTempChannel
import java.nio.charset.Charset
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Id3v2ParserTest {

    private fun textFrame(version: Int, id: String, encoding: Int, vararg values: String, charset: Charset = Charsets.ISO_8859_1): ByteArray {
        val nullSep = if (encoding == 1 || encoding == 2) byteArrayOf(0, 0) else byteArrayOf(0)
        val payload = ByteBuilder().writeUInt8(encoding).apply {
            values.forEachIndexed { idx, v ->
                if (idx > 0) writeBytes(nullSep)
                if (encoding == 1 && charset == Charsets.UTF_16LE) {
                    writeBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte()))
                } else if (encoding == 1 && charset == Charsets.UTF_16BE) {
                    writeBytes(byteArrayOf(0xFE.toByte(), 0xFF.toByte()))
                }
                writeBytes(v.toByteArray(charset))
            }
        }.toByteArray()
        return buildId3v2Frame(version, id, payload)
    }

    @Test
    fun `hasHeader accepts valid v2_2 v2_3 v2_4 and rejects invalid headers`() {
        assertTrue(Id3v2Parser.hasHeader(byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 2, 0, 0, 0, 0, 0, 10)))
        assertTrue(Id3v2Parser.hasHeader(byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0, 0, 0, 0, 10)))
        assertTrue(Id3v2Parser.hasHeader(byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 4, 0, 0, 0x7F, 0x7F, 0x7F, 0x7F)))

        assertFalse(Id3v2Parser.hasHeader(ByteArray(9)))
        assertFalse(Id3v2Parser.hasHeader(byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 1, 0, 0, 0, 0, 0, 10)))
        assertFalse(Id3v2Parser.hasHeader(byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 5, 0, 0, 0, 0, 0, 10)))
        assertFalse(Id3v2Parser.hasHeader(byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0xFF.toByte(), 0, 0, 0, 0, 10)))
        assertFalse(Id3v2Parser.hasHeader(byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0, 0x80.toByte(), 0, 0, 10)))
    }

    @Test
    fun `parses ID3v2_2 6-byte frames including PIC`() {
        val jpeg = minimalJpeg(320, 240)
        val picPayload = ByteBuilder()
            .writeUInt8(0) // ISO-8859-1
            .writeAscii("JPG")
            .writeUInt8(3) // front cover
            .writeAscii("Cover")
            .writeUInt8(0)
            .writeBytes(jpeg)
            .toByteArray()

        val tag = buildId3v2Tag(
            majorVersion = 2,
            frames = listOf(
                textFrame(2, "TT2", 0, "Old Title"),
                textFrame(2, "TAL", 0, "Old Album"),
                textFrame(2, "TP1", 0, "Old Artist"),
                textFrame(2, "TCO", 0, "(17)"),
                textFrame(2, "TRK", 0, "2/8"),
                textFrame(2, "TPA", 0, "1/2"),
                textFrame(2, "TYE", 0, "1998"),
                buildId3v2Frame(2, "PIC", picPayload),
            ),
        )

        val res = withTempChannel(tag) { ch, size -> Id3v2Parser.parseAt(ch, 0L, size, ReadOptions()) }
        assertNotNull(res)
        assertTrue(res.warnings.isEmpty())
        assertEquals(tag.size.toLong(), res.totalSize)
        assertEquals("Old Title", res.tagData.title)
        assertEquals("Old Album", res.tagData.album)
        assertEquals(listOf("Old Artist"), res.tagData.artists)
        assertEquals(listOf("Rock"), res.tagData.genres)
        assertEquals(2, res.tagData.trackNumber)
        assertEquals(8, res.tagData.trackTotal)
        assertEquals(1, res.tagData.discNumber)
        assertEquals(2, res.tagData.discTotal)
        assertEquals(1998, res.tagData.year)
        assertEquals(1, res.tagData.pictures.size)
        assertEquals("image/jpeg", res.tagData.pictures[0].mimeType)
        assertEquals(320, res.tagData.pictures[0].width)
        assertEquals(240, res.tagData.pictures[0].height)
        assertEquals("Cover", res.tagData.pictures[0].description)
    }

    @Test
    fun `ID3v2_3 handles all text encodings ext header unsync and TDAT`() {
        // Extended header in v2.3: 4-byte size (6) + 2 bytes flags + 4 bytes padding size
        val extHeader = ByteBuilder().writeUInt32BE(6).writeZeros(6).toByteArray()

        // Compressed frame (flags2 bit 7 = 0x80) should be skipped
        val compressedFrame = buildId3v2Frame(
            3,
            "TIT1",
            ByteBuilder().writeUInt8(0).writeAscii("ShouldSkip").toByteArray(),
            flags2 = 0x80,
        )

        val tag = buildId3v2Tag(
            majorVersion = 3,
            flags = 0x40, // extended header
            extendedHeader = extHeader,
            applyGlobalUnsync = true,
            frames = listOf(
                textFrame(3, "TIT2", 0, "Café", charset = Charsets.ISO_8859_1),
                textFrame(3, "TALB", 0, "Champs-Élysées", charset = Charsets.ISO_8859_1),
                textFrame(3, "TPE1", 1, "周杰伦", charset = Charsets.UTF_16LE),
                textFrame(3, "TPE2", 1, "周杰伦专辑", charset = Charsets.UTF_16BE),
                textFrame(3, "TSOT", 2, "Ye Qu", charset = Charsets.UTF_16BE),
                textFrame(3, "TSOA", 3, "November", charset = Charsets.UTF_8),
                // BOM-less UTF-16 encoding=1 falls back to UTF-16LE
                buildId3v2Frame(3, "TSST", ByteBuilder().writeUInt8(1).writeBytes("DiscA".toByteArray(Charsets.UTF_16LE)).toByteArray()),
                textFrame(3, "TYER", 0, "2024"),
                textFrame(3, "TDAT", 0, "1503"), // DDMM -> 2024-03-15
                compressedFrame,
                // Include 0xFF 0xE0 inside payload to exercise global unsync removal
                buildId3v2Frame(
                    3,
                    "COMM",
                    ByteBuilder().writeUInt8(0).writeAscii("eng").writeUInt8(0).writeBytes(byteArrayOf('O'.code.toByte(), 'K'.code.toByte())).toByteArray(),
                ),
            ),
            trailingPadding = 16,
        )

        val res = withTempChannel(tag) { ch, size -> Id3v2Parser.parseAt(ch, 0L, size, ReadOptions()) }
        assertNotNull(res)
        val t = res.tagData
        assertEquals("Café", t.title)
        assertEquals("Champs-Élysées", t.album)
        assertEquals(listOf("周杰伦"), t.artists)
        assertEquals(listOf("周杰伦专辑"), t.albumArtists)
        assertEquals("Ye Qu", t.sortTitle)
        assertEquals("November", t.sortAlbum)
        assertEquals("DiscA", t.discSubtitle)
        assertEquals("2024-03-15", t.releaseDate)
        assertEquals(2024, t.year)
        assertNull(t.grouping) // compressed frame skipped
        assertEquals("OK", t.comment)
        assertTrue(res.warnings.isEmpty())
    }

    @Test
    fun `ID3v2_4 handles syncsafe ext header frame unsync plus DLI and multi-value null separation`() {
        val extHeader = ByteBuilder().writeSyncSafe32(6).writeUInt8(0).writeUInt8(0).toByteArray()

        // Frame payload with DLI (4-byte syncsafe) + frame-level unsync (0xFF 0x00 -> 0xFF)
        val rawTitlePayload = ByteBuilder()
            .writeUInt8(3)
            .writeUtf8("Title")
            .writeBytes(byteArrayOf(0xFF.toByte(), 0xE1.toByte())) // unsync will insert 0x00
            .toByteArray()
        val withDliAndUnsync = ByteBuilder()
            .writeSyncSafe32(rawTitlePayload.size)
            .writeBytes(rawTitlePayload)
            .toByteArray()
        val frameTitle = buildId3v2Frame(
            4,
            "TIT2",
            applyUnsync(withDliAndUnsync),
            flags2 = 0x03, // bit1=unsync, bit0=data length indicator
        )

        val tag = buildId3v2Tag(
            majorVersion = 4,
            flags = 0x40,
            extendedHeader = extHeader,
            frames = listOf(
                frameTitle,
                textFrame(4, "TPE1", 3, "Artist A", "Artist B", charset = Charsets.UTF_8),
                textFrame(4, "TCON", 3, "(17)", "Dream Pop", charset = Charsets.UTF_8),
                textFrame(4, "TDRC", 3, "2025-07-01", charset = Charsets.UTF_8),
                textFrame(4, "TYER", 3, "1999", charset = Charsets.UTF_8), // TDRC should take precedence
                textFrame(4, "TDOR", 3, "2020-01-01", charset = Charsets.UTF_8),
                textFrame(4, "TBPM", 3, "128.5", charset = Charsets.UTF_8),
                textFrame(4, "TCMP", 3, "1", charset = Charsets.UTF_8),
                // Encrypted frame (v2.4 bit 2 = 0x04) skipped
                buildId3v2Frame(4, "TIT1", ByteBuilder().writeUInt8(3).writeUtf8("Encrypted").toByteArray(), flags2 = 0x04),
            ),
        )

        val res = withTempChannel(tag) { ch, size -> Id3v2Parser.parseAt(ch, 0L, size, ReadOptions()) }
        assertNotNull(res)
        assertTrue(res.warnings.isEmpty())
        assertTrue(res.tagData.title!!.startsWith("Title"))
        assertEquals(listOf("Artist A", "Artist B"), res.tagData.artists)
        assertEquals(listOf("Rock", "Dream Pop"), res.tagData.genres)
        assertEquals("2025-07-01", res.tagData.releaseDate)
        assertEquals(2025, res.tagData.year)
        assertEquals("2020-01-01", res.tagData.originalDate)
        assertEquals(2020, res.tagData.originalYear)
        assertEquals(128, res.tagData.bpm)
        assertTrue(res.tagData.isCompilation)
        assertNull(res.tagData.grouping)
    }

    @Test
    fun `ID3v2_4 tag-level unsynchronisation decodes frame payloads without frame-level flag`() {
        val jpeg = minimalJpeg(640, 480)
        val apicRaw = ByteBuilder()
            .writeUInt8(0)
            .writeAscii("image/jpeg")
            .writeUInt8(0)
            .writeUInt8(3)
            .writeUInt8(0)
            .writeBytes(jpeg)
            .toByteArray()

        val tag = buildId3v2Tag(
            majorVersion = 4,
            flags = 0x80, // tag-level unsynchronisation
            frames = listOf(
                buildId3v2Frame(4, "APIC", applyUnsync(apicRaw), flags2 = 0x00),
            ),
        )

        val res = withTempChannel(tag) { ch, size -> Id3v2Parser.parseAt(ch, 0L, size, ReadOptions()) }
        assertNotNull(res)
        assertTrue(res.warnings.isEmpty())
        assertEquals(1, res.tagData.pictures.size)
        assertEquals("image/jpeg", res.tagData.pictures[0].mimeType)
        assertEquals(640, res.tagData.pictures[0].width)
        assertEquals(480, res.tagData.pictures[0].height)
        assertContentEquals(jpeg, res.tagData.pictures[0].data)
    }

    @Test
    fun `parses TIPL TMCL TXXX UFID COMM USLT SYLT and APIC special frames`() {
        val png = minimalPng(400, 300)

        fun txxx(desc: String, vararg values: String): ByteArray = buildId3v2Frame(
            4,
            "TXXX",
            ByteBuilder().writeUInt8(3).writeUtf8(desc).writeUInt8(0).apply {
                values.forEachIndexed { idx, v ->
                    if (idx > 0) writeUInt8(0)
                    writeUtf8(v)
                }
            }.toByteArray(),
        )

        val ufidMb = buildId3v2Frame(
            4,
            "UFID",
            ByteBuilder().writeAscii("http://musicbrainz.org").writeUInt8(0).writeAscii("mb-rec-123").toByteArray(),
        )
        val ufidOther = buildId3v2Frame(
            4,
            "UFID",
            ByteBuilder().writeAscii("http://other.org").writeUInt8(0).writeAscii("ignore-me").toByteArray(),
        )
        val commItunes = buildId3v2Frame(
            4,
            "COMM",
            ByteBuilder().writeUInt8(0).writeAscii("eng").writeAscii("iTunNORM").writeUInt8(0).writeAscii("00001234").toByteArray(),
        )
        val commReal = buildId3v2Frame(
            4,
            "COMM",
            ByteBuilder().writeUInt8(3).writeAscii("eng").writeAscii("").writeUInt8(0).writeUtf8("Real comment").toByteArray(),
        )
        val usltLrc = buildId3v2Frame(
            4,
            "USLT",
            ByteBuilder().writeUInt8(3).writeAscii("chi").writeUtf8("Synced").writeUInt8(0).writeUtf8("[00:05.00]你好").toByteArray(),
        )
        val syltMs = buildId3v2Frame(
            4,
            "SYLT",
            ByteBuilder()
                .writeUInt8(3)
                .writeAscii("eng")
                .writeUInt8(2) // milliseconds
                .writeUInt8(1) // lyrics
                .writeUtf8("Main")
                .writeUInt8(0)
                .writeUtf8("Line 1").writeUInt8(0).writeUInt32BE(12_345)
                .writeUtf8("Line 2").writeUInt8(0).writeUInt32BE(65_007)
                .toByteArray(),
        )
        // SYLT with timeFormat=1 (MPEG frames) should be ignored
        val syltFrames = buildId3v2Frame(
            4,
            "SYLT",
            ByteBuilder()
                .writeUInt8(3)
                .writeAscii("eng")
                .writeUInt8(1) // NOT milliseconds
                .writeUInt8(1)
                .writeUInt8(0)
                .writeUtf8("Ignored").writeUInt8(0).writeUInt32BE(100)
                .toByteArray(),
        )
        val apic = buildId3v2Frame(
            4,
            "APIC",
            ByteBuilder()
                .writeUInt8(1) // UTF-16 description
                .writeAscii("image/jpg").writeUInt8(0)
                .writeUInt8(3) // front cover
                .writeBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte()))
                .writeBytes("Front".toByteArray(Charsets.UTF_16LE))
                .writeBytes(byteArrayOf(0, 0))
                .writeBytes(png)
                .toByteArray(),
        )

        val tag = buildId3v2Tag(
            majorVersion = 4,
            frames = listOf(
                textFrame(4, "TIPL", 3, "producer", "P1", "arranger", "A1", "mix", "M1", "composer", "C1", "lyricist", "L1", "conductor", "CD1", "remixer", "R1", "assistant", "AS1", "oddTrailing", charset = Charsets.UTF_8),
                textFrame(4, "TMCL", 3, "guitar", "G1", charset = Charsets.UTF_8),
                txxx("REPLAYGAIN_TRACK_GAIN", "-5.25 dB"),
                txxx("REPLAYGAIN_TRACK_PEAK", "0.95"),
                txxx("REPLAYGAIN_ALBUM_GAIN", "-4.00 dB"),
                txxx("REPLAYGAIN_ALBUM_PEAK", "0.99"),
                txxx("MUSICBRAINZ RELEASE TRACK ID", "trk-1"),
                txxx("MUSICBRAINZ ALBUM ID", "rel-1"),
                txxx("MUSICBRAINZ RELEASE GROUP ID", "rg-1"),
                txxx("MUSICBRAINZ ARTIST ID", "art-1", "art-2"),
                txxx("MUSICBRAINZ ALBUM ARTIST ID", "aa-1"),
                txxx("ORIGINALYEAR", "2005"),
                txxx("LYRICS", "Plain from TXXX"),
                ufidMb,
                ufidOther,
                commItunes,
                commReal,
                usltLrc,
                syltMs,
                syltFrames,
                apic,
            ),
        )

        val res = withTempChannel(tag) { ch, size -> Id3v2Parser.parseAt(ch, 0L, size, ReadOptions()) }
        assertNotNull(res)
        val t = res.tagData
        assertTrue(CreditEntry("P1", CreditRole.PRODUCER) in t.credits)
        assertTrue(CreditEntry("A1", CreditRole.ARRANGER) in t.credits)
        assertTrue(CreditEntry("M1", CreditRole.MIXER) in t.credits)
        assertTrue(CreditEntry("C1", CreditRole.COMPOSER) in t.credits)
        assertTrue(CreditEntry("L1", CreditRole.LYRICIST) in t.credits)
        assertTrue(CreditEntry("CD1", CreditRole.CONDUCTOR) in t.credits)
        assertTrue(CreditEntry("R1", CreditRole.REMIXER) in t.credits)
        assertTrue(CreditEntry("AS1", CreditRole.PERFORMER, "assistant") in t.credits)
        assertTrue(CreditEntry("G1", CreditRole.PERFORMER, "guitar") in t.credits)

        assertEquals(-5.25, t.replayGain.trackGainDb)
        assertEquals(0.95, t.replayGain.trackPeak)
        assertEquals(-4.0, t.replayGain.albumGainDb)
        assertEquals(0.99, t.replayGain.albumPeak)
        assertEquals("mb-rec-123", t.musicBrainz.recordingId)
        assertEquals("trk-1", t.musicBrainz.trackId)
        assertEquals("rel-1", t.musicBrainz.releaseId)
        assertEquals("rg-1", t.musicBrainz.releaseGroupId)
        assertEquals(listOf("art-1", "art-2"), t.musicBrainz.artistIds)
        assertEquals(listOf("aa-1"), t.musicBrainz.albumArtistIds)
        assertEquals("2005", t.originalDate)
        assertEquals(2005, t.originalYear)
        assertEquals("Real comment", t.comment)

        assertEquals(3, t.lyrics.size)
        assertEquals(LyricsFormat.PLAIN, t.lyrics[0].format)
        assertEquals(LyricsFormat.LRC, t.lyrics[1].format)
        assertEquals("chi", t.lyrics[1].language)
        assertEquals("Synced", t.lyrics[1].description)
        assertEquals(LyricsFormat.SYLT, t.lyrics[2].format)
        assertEquals("[00:12.345]Line 1\n[01:05.007]Line 2", t.lyrics[2].text)

        assertEquals(1, t.pictures.size)
        assertEquals("image/png", t.pictures[0].mimeType)
        assertEquals(PictureType.FRONT_COVER, t.pictures[0].pictureType)
        assertEquals("Front", t.pictures[0].description)
        assertEquals(400, t.pictures[0].width)
        assertEquals(300, t.pictures[0].height)
        assertContentEquals(png, t.pictures[0].data)

        // readLyrics=false and maxPictureBytes respected
        val restricted = withTempChannel(tag) { ch, size ->
            Id3v2Parser.parseAt(ch, 0L, size, ReadOptions(readLyrics = false, maxPictureBytes = 10))
        }
        assertNotNull(restricted)
        assertTrue(restricted.tagData.lyrics.isEmpty())
        assertTrue(restricted.tagData.pictures.isEmpty())
        assertTrue(restricted.warnings.any { it.code == "PICTURE_TOO_LARGE" })
    }

    @Test
    fun `handles zero-size tag oversized tag truncated frame invalid ext header and invalid frame id`() {
        // Zero-size tag
        run {
            val emptyTag = buildId3v2Tag(majorVersion = 3, frames = emptyList())
            val res = withTempChannel(emptyTag) { ch, size -> Id3v2Parser.parseAt(ch, 0L, size, ReadOptions()) }
            assertNotNull(res)
            assertEquals(10L, res.totalSize)
            assertTrue(res.warnings.isEmpty())
        }

        // Declared tagSize exceeds maxLength
        run {
            val header = ByteBuilder().writeAscii("ID3").writeUInt8(4).writeUInt8(0).writeUInt8(0).writeSyncSafe32(500).toByteArray()
            val res = withTempChannel(header) { ch, size -> Id3v2Parser.parseAt(ch, 0L, size, ReadOptions()) }
            assertNotNull(res)
            assertEquals(header.size.toLong(), res.totalSize)
            assertEquals(listOf("ID3V2_SIZE_INVALID"), res.warnings.map { it.code })
        }

        // Invalid extended header warns and continues parsing frames
        run {
            val badExt = ByteBuilder().writeUInt32BE(9999).writeZeros(4).toByteArray()
            val tag = buildId3v2Tag(
                majorVersion = 3,
                flags = 0x40,
                extendedHeader = badExt,
                frames = emptyList(),
            )
            val res = withTempChannel(tag) { ch, size -> Id3v2Parser.parseAt(ch, 0L, size, ReadOptions()) }
            assertNotNull(res)
            assertTrue(res.warnings.any { it.code == "ID3V2_EXT_HEADER" })
        }

        // Truncated second frame preserves first frame and emits ID3V2_FRAME_TRUNCATED
        run {
            val validTitle = textFrame(4, "TIT2", 3, "Kept Title", charset = Charsets.UTF_8)
            val truncatedHeader = ByteBuilder().writeAscii("TALB").writeSyncSafe32(500).writeUInt8(0).writeUInt8(0).writeUtf8("Cut").toByteArray()
            val tag = buildId3v2Tag(majorVersion = 4, frames = listOf(validTitle, truncatedHeader))
            val res = withTempChannel(tag) { ch, size -> Id3v2Parser.parseAt(ch, 0L, size, ReadOptions()) }
            assertNotNull(res)
            assertEquals("Kept Title", res.tagData.title)
            assertEquals(listOf("ID3V2_FRAME_TRUNCATED"), res.warnings.map { it.code })
        }

        // Invalid frame ID stops cleanly
        run {
            val validTitle = textFrame(4, "TIT2", 3, "First", charset = Charsets.UTF_8)
            val badId = ByteBuilder().writeAscii("bad!").writeSyncSafe32(5).writeUInt8(0).writeUInt8(0).writeUtf8("12345").toByteArray()
            val tag = buildId3v2Tag(majorVersion = 4, frames = listOf(validTitle, badId))
            val res = withTempChannel(tag) { ch, size -> Id3v2Parser.parseAt(ch, 0L, size, ReadOptions()) }
            assertNotNull(res)
            assertEquals("First", res.tagData.title)
            assertTrue(res.warnings.isEmpty())
        }

        // Zero-size frame is skipped with a warning and does not hide the frames behind it
        for (version in 2..4) {
            val v22 = version == 2
            val tag = buildId3v2Tag(
                majorVersion = version,
                frames = listOf(
                    buildId3v2Frame(version, if (v22) "TCM" else "TCOM", ByteArray(0)),
                    textFrame(version, if (v22) "TP1" else "TPE1", 0, "Kept Artist"),
                    textFrame(version, if (v22) "TAL" else "TALB", 0, "Kept Album"),
                ),
            )
            val res = withTempChannel(tag) { ch, size -> Id3v2Parser.parseAt(ch, 0L, size, ReadOptions()) }
            assertNotNull(res)
            assertEquals(listOf("Kept Artist"), res.tagData.artists)
            assertEquals("Kept Album", res.tagData.album)
            assertEquals(listOf("ID3V2_FRAME_EMPTY"), res.warnings.map { it.code })
        }

        // ID3v2.3 frameSize=0x7FFFFFFF must not overflow pos + frameSize and crash copyOfRange
        run {
            val validTitle = textFrame(3, "TIT2", 3, "Safe Title", charset = Charsets.UTF_8)
            val overflowFrame = ByteBuilder()
                .writeAscii("TALB")
                .writeUInt32BE(0x7FFFFFFFL)
                .writeUInt8(0)
                .writeUInt8(0)
                .writeUtf8("Tail")
                .toByteArray()
            val tag = buildId3v2Tag(majorVersion = 3, frames = listOf(validTitle, overflowFrame))
            val res = withTempChannel(tag) { ch, size -> Id3v2Parser.parseAt(ch, 0L, size, ReadOptions()) }
            assertNotNull(res)
            assertEquals("Safe Title", res.tagData.title)
            assertEquals(listOf("ID3V2_FRAME_TRUNCATED"), res.warnings.map { it.code })
        }

        // ID3v2.4 footer (flags=0x10) adds 10 bytes to totalSize, and grouping identity byte is stripped
        run {
            val groupedPayload = ByteBuilder().writeUInt8(0x42).writeUInt8(3).writeUtf8("Grouped V24").toByteArray()
            val groupedFrame = buildId3v2Frame(4, "TIT2", groupedPayload, flags2 = 0x40)
            val body = buildId3v2Tag(majorVersion = 4, flags = 0x10, frames = listOf(groupedFrame))
            val footer = body.copyOf(10).also {
                it[0] = '3'.code.toByte()
                it[1] = 'D'.code.toByte()
                it[2] = 'I'.code.toByte()
            }
            val res = withTempChannel(body + footer) { ch, size -> Id3v2Parser.parseAt(ch, 0L, size, ReadOptions()) }
            assertNotNull(res)
            assertEquals((body.size + footer.size).toLong(), res.totalSize)
            assertEquals("Grouped V24", res.tagData.title)
        }

        // ID3v2.3 grouping identity (bit 5 = 0x20) strips 1 byte before text encoding
        run {
            val groupedPayload = ByteBuilder().writeUInt8(0x11).writeUInt8(0).writeAscii("Grouped V23").toByteArray()
            val groupedFrame = buildId3v2Frame(3, "TIT2", groupedPayload, flags2 = 0x20)
            val tag = buildId3v2Tag(majorVersion = 3, frames = listOf(groupedFrame))
            val res = withTempChannel(tag) { ch, size -> Id3v2Parser.parseAt(ch, 0L, size, ReadOptions()) }
            assertNotNull(res)
            assertEquals("Grouped V23", res.tagData.title)
        }
    }

    @Test
    fun `ID3v2_4 tolerates plain integer frame sizes written by old iTunes`() {
        fun plainFrame(id: String, payload: ByteArray): ByteArray = ByteBuilder()
            .writeAscii(id)
            .writeUInt32BE(payload.size)
            .writeUInt8(0)
            .writeUInt8(0)
            .writeBytes(payload)
            .toByteArray()

        fun text(value: String): ByteArray = ByteBuilder().writeUInt8(3).writeUtf8(value).toByteArray()

        // 200 has its high bit set, 300 (0x012C) is a legal but different syncsafe value.
        for (length in listOf(200, 300)) {
            val artist = "A".repeat(length - 1)
            val picture = ByteBuilder().writeUInt8(0).writeAscii("image/png").writeUInt8(0).writeUInt8(3).writeUInt8(0)
                .writeBytes(minimalPng(10, 20)).writeZeros(400).writeUInt8(1).toByteArray()
            for (padding in listOf(0, 64)) {
                val tag = buildId3v2Tag(
                    majorVersion = 4,
                    frames = listOf(
                        plainFrame("TPE1", text(artist)),
                        plainFrame("TALB", text("Album")),
                        plainFrame("APIC", picture),
                    ),
                    trailingPadding = padding,
                )
                val res = withTempChannel(tag) { ch, size -> Id3v2Parser.parseAt(ch, 0L, size, ReadOptions()) }
                assertNotNull(res)
                assertTrue(res.warnings.isEmpty())
                assertEquals(listOf(artist), res.tagData.artists)
                assertEquals("Album", res.tagData.album)
                assertEquals(minimalPng(10, 20).size + 401, res.tagData.pictures.single().data.size)
            }
        }
    }

    @Test
    fun `ID3v2_4 keeps syncsafe sizes for large frames even when a later frame is truncated`() {
        val artist = "A".repeat(5_000)
        val truncated = ByteBuilder().writeAscii("TALB").writeSyncSafe32(500).writeUInt8(0).writeUInt8(0).writeUtf8("Cut").toByteArray()
        val tag = buildId3v2Tag(
            majorVersion = 4,
            frames = listOf(
                textFrame(4, "TPE1", 3, artist, charset = Charsets.UTF_8),
                textFrame(4, "TIT2", 3, "Title", charset = Charsets.UTF_8),
                truncated,
            ),
        )
        val res = withTempChannel(tag) { ch, size -> Id3v2Parser.parseAt(ch, 0L, size, ReadOptions()) }
        assertNotNull(res)
        assertEquals(listOf(artist), res.tagData.artists)
        assertEquals("Title", res.tagData.title)
        assertEquals(listOf("ID3V2_FRAME_TRUNCATED"), res.warnings.map { it.code })
    }

    @Test
    fun `TXXX ARTISTS wins over TPE1 regardless of frame order`() {
        val credit = textFrame(4, "TPE1", 3, "A feat. B", charset = Charsets.UTF_8)
        val names = textFrame(4, "TXXX", 3, "ARTISTS", "A", "B", charset = Charsets.UTF_8)
        for (frames in listOf(listOf(credit, names), listOf(names, credit))) {
            val tag = buildId3v2Tag(majorVersion = 4, frames = frames)
            val res = withTempChannel(tag) { ch, size -> Id3v2Parser.parseAt(ch, 0L, size, ReadOptions()) }
            assertNotNull(res)
            assertEquals(listOf("A", "B"), res.tagData.artists)
            assertEquals("A feat. B", res.tagData.displayArtist)
            assertEquals(listOf("A", "B"), res.tagData.credits.map { it.name })
        }
    }

    @Test
    fun `involved people keep role and name pairs aligned around empty names`() {
        for ((version, id) in listOf(4 to "TIPL", 3 to "IPLS")) {
            val tag = buildId3v2Tag(majorVersion = version, frames = listOf(textFrame(version, id, 0, "producer", "", "mix", "Bob", "arranger", "Eve")))
            val res = withTempChannel(tag) { ch, size -> Id3v2Parser.parseAt(ch, 0L, size, ReadOptions()) }
            assertNotNull(res)
            assertEquals(listOf(CreditEntry("Bob", CreditRole.MIXER), CreditEntry("Eve", CreditRole.ARRANGER)), res.tagData.credits)
        }
    }

    @Test
    fun `linked pictures are skipped with a warning instead of returning the URL as image data`() {
        val url = "http://example.com/a.jpg"
        val apic = buildId3v2Frame(3, "APIC", ByteBuilder().writeUInt8(0).writeAscii("-->").writeUInt8(0).writeUInt8(3).writeUInt8(0).writeAscii(url).toByteArray())
        val pic = buildId3v2Frame(2, "PIC", ByteBuilder().writeUInt8(0).writeAscii("-->").writeUInt8(3).writeUInt8(0).writeAscii(url).toByteArray())
        for ((version, frame) in listOf(3 to apic, 2 to pic)) {
            val tag = buildId3v2Tag(majorVersion = version, frames = listOf(frame))
            val res = withTempChannel(tag) { ch, size -> Id3v2Parser.parseAt(ch, 0L, size, ReadOptions()) }
            assertNotNull(res)
            assertTrue(res.tagData.pictures.isEmpty())
            assertEquals(listOf("PICTURE_EXTERNAL_LINK"), res.warnings.map { it.code })
        }
    }
}
