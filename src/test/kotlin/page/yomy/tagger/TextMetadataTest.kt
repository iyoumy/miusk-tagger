package page.yomy.tagger

import page.yomy.tagger.testutil.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TextMetadataTest {
    private fun read(bytes: ByteArray, options: ReadOptions = ReadOptions()): AudioMetadataResult =
        withTempFile("track.bin", bytes) { MiuskTagger.read(it, options) }

    private fun flac(vararg fields: Pair<String, String>) = buildFlacStream(
        listOf(
            0 to buildFlacStreamInfo(44100, 2, 16, 44100L),
            4 to buildVorbisCommentBlock(comments = fields.toList()),
        ),
    )

    private fun mp4(items: ByteArray, keys: ByteArray = byteArrayOf()): ByteArray {
        val meta = buildMp4Box("meta", ByteArray(4) + keys + buildMp4Box("ilst", items))
        return buildMp4Ftyp() + buildMp4Box("moov", buildMp4Box("udta", meta))
    }

    @Test
    fun `standard aliases and arbitrary custom names stay separate even with raw output disabled`() {
        val tags = read(flac(
            "ALBUMARTISTSORT" to "sorted", "RELEASECOUNTRY" to "JP", "RELEASETYPE" to "single",
            "BARCODE" to "001", "ACOUSTID_ID" to "id", "ENCODER" to "tool", "LANGUAGE" to "jpn",
            "TSOP" to "custom", "LYRICS" to "words",
        ), ReadOptions(readRawTags = false)).tags
        assertEquals("sorted", tags.sortAlbumArtist)
        assertEquals("JP", tags.releaseCountry)
        assertEquals("single", tags.releaseType)
        assertEquals("001", tags.barcode)
        assertEquals("id", tags.acoustId)
        assertEquals("tool", tags.encodedBy)
        assertEquals("jpn", tags.language)
        assertEquals("jpn", tags.lyrics.single().language)
        assertEquals(mapOf("TSOP" to listOf("custom")), tags.customTags)
    }

    @Test
    fun `a large raw value cannot consume custom tag budget`() {
        val result = read(flac("TITLE" to "abc", "X" to "xyz"), ReadOptions(maxTextBytes = 8))
        assertEquals(mapOf("TITLE" to listOf("abc")), result.tags.rawTags)
        assertEquals(mapOf("X" to listOf("xyz")), result.tags.customTags)
    }

    @Test
    fun `ID3 and Vorbis yield the same custom values without duplicating mapped fields`() {
        fun frame(id: String, text: String) = buildId3v2Frame(4, id, byteArrayOf(3) + text.toByteArray())
        val mp3 = buildId3v2Tag(4, frames = listOf(
            frame("TSRC", "GB123"), frame("TSOP", "Beatles"), frame("TPUB", "Label"),
            frame("TXXX", "CatalogNumber\u0000A-1"), frame("TXXX", "My_Tag\u0000一\u0000二"),
        )) + buildMpegFrame() + buildMpegFrame()
        val vorbis = flac(
            "ISRC" to "GB123", "ARTISTSORT" to "Beatles", "LABEL" to "Label",
            "CATALOGNUMBER" to "A-1", "My_Tag" to "一", "MY_TAG" to "二",
            "TRACKNUMBER" to "1/2", "ARTIST" to "A", "LYRICS" to "lyrics",
        )
        for (bytes in listOf(mp3, vorbis)) {
            val tags = read(bytes, ReadOptions(readRawTags = false, readLyrics = false)).tags
            assertEquals("GB123", tags.isrc)
            assertEquals("Beatles", tags.sortArtist)
            assertEquals("Label", tags.label)
            assertEquals("A-1", tags.catalogNumber)
            assertEquals(mapOf("MY_TAG" to listOf("一", "二")), tags.customTags)
            assertTrue(tags.rawTags.isEmpty())
            val rawOnly = read(bytes, ReadOptions(readCustomTags = false)).tags
            assertTrue(rawOnly.customTags.isEmpty())
            assertTrue(rawOnly.rawTags.values.contains(listOf("一", "二")))
        }
    }

    @Test
    fun `mdta keys are one based and unknown namespaces keep their slot`() {
        val keys = buildMp4Box("keys", ByteBuilder().writeUInt32BE(0).writeUInt32BE(4)
            .writeBytes(buildMp4Box("mdta", "title".toByteArray()))
            .writeBytes(buildMp4Box("test", "skip".toByteArray()))
            .writeBytes(buildMp4Box("mdta", "MiUsK_Mood".toByteArray()))
            .writeBytes(buildMp4Box("mdta", "track".toByteArray())).toByteArray())
        val items = buildMp4TextItem("\u0000\u0000\u0000\u0001", listOf("Sample")) +
            buildMp4TextItem("\u0000\u0000\u0000\u0003", listOf("Relaxed")) +
            buildMp4TextItem("\u0000\u0000\u0000\u0004", listOf("3/9"))
        val tags = read(mp4(items, keys)).tags
        assertEquals("Sample", tags.title)
        assertEquals(3, tags.trackNumber)
        assertEquals(9, tags.trackTotal)
        assertEquals(mapOf("MIUSK_MOOD" to listOf("Relaxed")), tags.customTags)
        assertEquals(listOf("Relaxed"), tags.rawTags["mdta:MiUsK_Mood"])
    }

    @Test
    fun `mdta accepts UTF16 text and skips binary data under the same key`() {
        val keys = buildMp4Box("keys", ByteBuilder().writeUInt32BE(0).writeUInt32BE(1)
            .writeBytes(buildMp4Box("mdta", "my_tag".toByteArray())).toByteArray())
        val item = buildMp4Box("\u0000\u0000\u0000\u0001",
            buildMp4DataBox(13, byteArrayOf(1, 2, 3)) +
                buildMp4DataBox(2, "曲目".toByteArray(Charsets.UTF_16BE)))
        val tags = read(mp4(item, keys)).tags
        assertEquals(listOf("曲目"), tags.customTags["MY_TAG"])
    }

    @Test
    fun `QuickTime maps known keys without stripping vendor prefixes from others`() {
        val keys = buildMp4Box("keys", ByteBuilder().writeUInt32BE(0).writeUInt32BE(2)
            .writeBytes(buildMp4Box("mdta", "com.apple.quicktime.title".toByteArray()))
            .writeBytes(buildMp4Box("mdta", "org.example.title".toByteArray())).toByteArray())
        val items = buildMp4TextItem("\u0000\u0000\u0000\u0001", listOf("Song")) +
            buildMp4TextItem("\u0000\u0000\u0000\u0002", listOf("Alternate"))
        val tags = read(mp4(items, keys)).tags
        assertEquals("Song", tags.title)
        assertEquals(mapOf("ORG.EXAMPLE.TITLE" to listOf("Alternate")), tags.customTags)
    }

    @Test
    fun `OpusTags expose user fields and keep R128 gain out of custom tags`() {
        val head = ByteBuilder().writeAscii("OpusHead").writeUInt8(1).writeUInt8(2)
            .writeUInt16LE(0).writeUInt32LE(48000).writeZeros(3).toByteArray()
        val comments = "OpusTags".toByteArray() + buildVorbisCommentBlock(
            comments = listOf("miusk_mood" to "calm", "R128_TRACK_GAIN" to "256"),
        )
        fun page(packet: ByteArray, flags: Int, seq: Long) = buildOggPage(
            headerType = flags, serialNumber = 1L, sequenceNumber = seq,
            segmentSizes = lacePacket(packet), payload = packet,
        )
        val tags = read(page(head, 2, 0) + page(comments, 0, 1)).tags
        assertEquals(mapOf("MIUSK_MOOD" to listOf("calm")), tags.customTags)
        assertEquals(6.0, tags.replayGain.trackGainDb)
    }

    @Test
    fun `invalid mdta lengths and indices are skipped without losing other text`() {
        val keys = buildMp4Box("keys", ByteBuilder().writeUInt32BE(0).writeUInt32BE(1)
            .writeUInt32BE(0xffffffffL).writeAscii("mdta").toByteArray())
        val items = buildMp4TextItem("\u0000\u0000\u0000\u0001", listOf("bad")) +
            buildMp4TextItem("©nam", listOf("ok"))
        val result = read(mp4(items, keys))
        assertEquals("ok", result.tags.title)
        assertTrue(result.tags.customTags.isEmpty())
        assertEquals(setOf("INVALID_MP4_KEYS", "INVALID_MP4_KEY_INDEX"), result.warnings.map { it.code }.toSet())
    }

    @Test
    fun `freeform namespaces separate vendor tags from standard tags`() {
        val tags = read(mp4(
            buildMp4FreeformItem(name = "MOOD", values = listOf("calm")) +
                buildMp4FreeformItem("org.example", "MOOD", listOf("other")) +
                buildMp4FreeformItem(name = "my_tag", values = listOf("a", "b")) +
                buildMp4TextItem("soaa", listOf("Sort")),
        )).tags
        assertEquals("calm", tags.mood)
        assertEquals("Sort", tags.sortAlbumArtist)
        assertEquals(listOf("other"), tags.rawTags["----:org.example:MOOD"])
        assertEquals(listOf("other"), tags.customTags["ORG.EXAMPLE:MOOD"])
        assertEquals(listOf("a", "b"), tags.customTags["MY_TAG"])
    }

    @Test
    fun `RIFF INFO preserves repeated unknown keys and copyright`() {
        val info = "INFO".toByteArray() + buildWavChunk("INAM", "Name".toByteArray()) +
            buildWavChunk("ICOP", "Rights".toByteArray()) + buildWavChunk("XVAL", "1".toByteArray()) +
            buildWavChunk("XVAL", "2".toByteArray())
        val tags = read(buildWavFile(listOf(buildWavChunk("LIST", info)))).tags
        assertEquals("Name", tags.title)
        assertEquals("Rights", tags.copyright)
        assertEquals(listOf("Name"), tags.rawTags["INAM"])
        assertEquals(mapOf("XVAL" to listOf("1", "2")), tags.customTags)
    }

    @Test
    fun `output limits count UTF8 bytes and distinct keys without dropping structured fields`() {
        val file = flac("A" to "你", "B" to "abc", "C" to "c", "TITLE" to "title", "MOOD" to "mood")
        for (options in listOf(
            ReadOptions(maxTextBytes = 4),
            ReadOptions(readRawTags = false, maxTextBytes = 4),
            ReadOptions(maxCustomTagCount = 1),
        )) {
            val result = read(file, options)
            assertEquals("title", result.tags.title)
            assertEquals("mood", result.tags.mood)
            assertEquals(mapOf("A" to listOf("你")), result.tags.customTags)
            assertEquals(1, result.warnings.count { it.code == "TEXT_TAG_LIMIT" })
        }
    }
}
