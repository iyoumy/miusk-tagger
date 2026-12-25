package com.youmy.tagger.internal

import com.youmy.tagger.CreditEntry
import com.youmy.tagger.CreditRole
import com.youmy.tagger.LyricsFormat
import com.youmy.tagger.ReadOptions
import com.youmy.tagger.TagWarning
import com.youmy.tagger.testutil.ByteBuilder
import com.youmy.tagger.testutil.buildFlacPictureBlock
import com.youmy.tagger.testutil.buildVorbisCommentBlock
import com.youmy.tagger.testutil.minimalPng
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VorbisCommentMapperTest {

    @Test
    fun `parseCommentBlock normalizes keys preserves equals in values and skips malformed entries`() {
        val raw = ByteBuilder().apply {
            val vendor = "vendor"
            writeUInt32LE(vendor.length)
            writeUtf8(vendor)
            val entries = listOf(
                "title=Song A",
                "ARTIST=Alice",
                "artist=Bob",
                "url=https://example.com/?a=1&b=2",
                "no_equals_here",
                "=missing_key",
                "EMPTY=",
            )
            writeUInt32LE(entries.size)
            for (e in entries) {
                val b = e.toByteArray(Charsets.UTF_8)
                writeUInt32LE(b.size)
                writeBytes(b)
            }
        }.toByteArray()

        val warnings = mutableListOf<TagWarning>()
        val map = VorbisCommentMapper.parseCommentBlock(raw, 0, raw.size, warnings)

        assertTrue(warnings.isEmpty())
        assertEquals(listOf("Song A"), map["TITLE"])
        assertEquals(listOf("Alice", "Bob"), map["ARTIST"])
        assertEquals(listOf("https://example.com/?a=1&b=2"), map["URL"])
        assertNull(map["EMPTY"])
        assertEquals(3, map.size)
    }

    @Test
    fun `parseCommentBlock guards corrupt vendor length truncated entry and excessive comment count`() {
        // Invalid vendorLen
        run {
            val raw = ByteBuilder().writeUInt32LE(999).writeUtf8("short").toByteArray()
            val warnings = mutableListOf<TagWarning>()
            val map = VorbisCommentMapper.parseCommentBlock(raw, 0, raw.size, warnings)
            assertTrue(map.isEmpty())
            assertEquals(listOf("CORRUPT_VORBIS_COMMENT"), warnings.map { it.code })
        }

        // Truncated second entry preserves first entry
        run {
            val first = "TITLE=Good".toByteArray(Charsets.UTF_8)
            val raw = ByteBuilder()
                .writeUInt32LE(0) // vendor
                .writeUInt32LE(2) // count
                .writeUInt32LE(first.size)
                .writeBytes(first)
                .writeUInt32LE(100) // exceeds block
                .writeUtf8("ARTIST=Cut")
                .toByteArray()
            val warnings = mutableListOf<TagWarning>()
            val map = VorbisCommentMapper.parseCommentBlock(raw, 0, raw.size, warnings)
            assertEquals(listOf("Good"), map["TITLE"])
            assertNull(map["ARTIST"])
            assertEquals(listOf("CORRUPT_VORBIS_COMMENT"), warnings.map { it.code })
        }

        // rawCount > 50_000 is capped without hanging or OOM
        run {
            val raw = ByteBuilder()
                .writeUInt32LE(0)
                .writeUInt32LE(1_000_000L)
                .toByteArray()
            val warnings = mutableListOf<TagWarning>()
            val map = VorbisCommentMapper.parseCommentBlock(raw, 0, raw.size, warnings)
            assertTrue(map.isEmpty())
            assertEquals(listOf("VORBIS_COMMENT_CAPPED"), warnings.map { it.code })
        }
    }

    @Test
    fun `toTagData maps track disc totals credits MusicBrainz BPM and filters rawTags`() {
        val png = minimalPng(64, 64)
        val picBlock = buildFlacPictureBlock(data = png)
        val mimeB64 = Base64.getMimeEncoder(16, "\n".toByteArray()).encodeToString(picBlock)

        val comments = linkedMapOf(
            "TITLE" to listOf("Echoes"),
            "TITLESORT" to listOf("Echoes Sort"),
            "ALBUM" to listOf("Meddle"),
            "ALBUMSORT" to listOf("Meddle Sort"),
            "ARTIST" to listOf("Pink Floyd", "Pink Floyd"),
            "ARTISTS" to listOf("David Gilmour"),
            "ALBUMARTIST" to listOf("Pink Floyd"),
            "COMPOSER" to listOf("Roger Waters"),
            "LYRICIST" to listOf("Roger Waters"),
            "PRODUCER" to listOf("Norman Smith"),
            "ARRANGER" to listOf("Bob Ezrin"),
            "CONDUCTOR" to listOf("Michael Kamen"),
            "ENGINEER" to listOf("Peter Bown"),
            "REMIXER" to listOf("DJ X"),
            "PERFORMER" to listOf("Alice (Violin)", "Bob ()", "Carol", "(Solo)"),
            "GENRE" to listOf("Prog Rock", "Prog Rock", "Psychedelic"),
            "TRACKNUMBER" to listOf("3/9"),
            "TRACKTOTAL" to listOf("10"), // overrides fraction total
            "DISCNUMBER" to listOf("1/2"), // fallback to fraction total
            "DISCSUBTITLE" to listOf("Part I"),
            "DATE" to listOf("1971-10-30"),
            "ORIGINALDATE" to listOf("1971"),
            "COMPILATION" to listOf("true"),
            "BPM" to listOf("120.7"),
            "COMMENT" to listOf("Great track"),
            "GROUPING" to listOf("Suite"),
            "MUSICBRAINZ_TRACKID" to listOf("rec-1"),
            "MUSICBRAINZ RELEASE TRACK ID" to listOf("trk-1"),
            "MUSICBRAINZ RELEASE ID" to listOf("rel-1"),
            "MUSICBRAINZ_RELEASEGROUPID" to listOf("rg-1"),
            "MUSICBRAINZ_ARTISTID" to listOf("art-1"),
            "MUSICBRAINZ ARTIST ID" to listOf("art-2", "art-1"),
            "MUSICBRAINZ_ALBUMARTISTID" to listOf("aa-1"),
            "METADATA_BLOCK_PICTURE" to listOf(mimeB64, "!!!not-base64!!!"),
            "LANGUAGE" to listOf("eng"),
            "LYRICS" to listOf("[00:10.00]Overhead the albatross"),
            "UNSYNCEDLYRICS" to listOf("Hangs motionless upon the air"),
        )

        val warnings = mutableListOf<TagWarning>()
        val tag = VorbisCommentMapper.toTagData(comments, options = ReadOptions(), warnings = warnings)

        assertEquals("Echoes", tag.title)
        assertEquals("Echoes Sort", tag.sortTitle)
        assertEquals("Meddle", tag.album)
        assertEquals("Meddle Sort", tag.sortAlbum)
        assertEquals(listOf("David Gilmour"), tag.artists)
        assertEquals("Pink Floyd", tag.displayArtist)
        assertEquals(listOf("Pink Floyd"), tag.albumArtists)
        assertEquals(listOf("Prog Rock", "Psychedelic"), tag.genres)
        assertEquals(3, tag.trackNumber)
        assertEquals(10, tag.trackTotal)
        assertEquals(1, tag.discNumber)
        assertEquals(2, tag.discTotal)
        assertEquals("Part I", tag.discSubtitle)
        assertEquals(1971, tag.year)
        assertEquals("1971-10-30", tag.releaseDate)
        assertEquals(1971, tag.originalYear)
        assertEquals("1971", tag.originalDate)
        assertTrue(tag.isCompilation)
        assertEquals(120, tag.bpm)
        assertEquals("Great track", tag.comment)
        assertEquals("Suite", tag.grouping)

        // Credits including ENGINEER -> MIXER and PERFORMER subRole edge cases
        assertTrue(CreditEntry("Peter Bown", CreditRole.MIXER) in tag.credits)
        assertTrue(CreditEntry("Alice", CreditRole.PERFORMER, "Violin") in tag.credits)
        assertTrue(CreditEntry("Bob", CreditRole.PERFORMER, null) in tag.credits)
        assertTrue(CreditEntry("Carol", CreditRole.PERFORMER, null) in tag.credits)
        assertTrue(CreditEntry("(Solo)", CreditRole.PERFORMER, null) in tag.credits)

        // MusicBrainz
        assertEquals("rec-1", tag.musicBrainz.recordingId)
        assertEquals("trk-1", tag.musicBrainz.trackId)
        assertEquals("rel-1", tag.musicBrainz.releaseId)
        assertEquals("rg-1", tag.musicBrainz.releaseGroupId)
        assertEquals(listOf("art-1", "art-2"), tag.musicBrainz.artistIds)
        assertEquals(listOf("aa-1"), tag.musicBrainz.albumArtistIds)

        // Pictures & rawTags filtering
        assertEquals(1, tag.pictures.size)
        assertEquals(64, tag.pictures[0].width)
        assertEquals(listOf("CORRUPT_PICTURE"), warnings.map { it.code })
        assertFalse(tag.rawTags.containsKey("METADATA_BLOCK_PICTURE"))

        // Lyrics
        assertEquals(2, tag.lyrics.size)
        assertEquals("eng", tag.lyrics[0].language)
        assertTrue(tag.lyrics[0].isSynced)
        assertEquals(LyricsFormat.LRC, tag.lyrics[0].format)
        assertFalse(tag.lyrics[1].isSynced)
        assertEquals(LyricsFormat.PLAIN, tag.lyrics[1].format)
    }

    @Test
    fun `toTagData handles Opus R128 Q7_8 conversion ReplayGain precedence and read toggles`() {
        val r128Comments = mapOf(
            "R128_TRACK_GAIN" to listOf("-256"), // -256 / 256 + 5 = 4.0 dB
            "R128_ALBUM_GAIN" to listOf("-1280"), // -1280 / 256 + 5 = 0.0 dB
            "BPM" to listOf("0"),
            "METADATA_BLOCK_PICTURE" to listOf("bad-b64"),
            "LYRICS" to listOf("[00:01.00]ignored"),
        )
        val w1 = mutableListOf<TagWarning>()
        val opusTag = VorbisCommentMapper.toTagData(
            r128Comments,
            isOpus = true,
            options = ReadOptions(readPictures = false, readLyrics = false),
            warnings = w1,
        )
        assertEquals(4.0, opusTag.replayGain.trackGainDb)
        assertEquals(0.0, opusTag.replayGain.albumGainDb)
        assertNull(opusTag.bpm)
        assertTrue(opusTag.pictures.isEmpty())
        assertTrue(opusTag.lyrics.isEmpty())
        assertTrue(w1.isEmpty())

        // Non-Opus ignores R128
        val flacTag = VorbisCommentMapper.toTagData(r128Comments, isOpus = false, options = ReadOptions(readPictures = false), warnings = mutableListOf())
        assertNull(flacTag.replayGain.trackGainDb)
        assertNull(flacTag.replayGain.albumGainDb)

        // Explicit ReplayGain overrides R128 in Opus
        val overrideComments = r128Comments + mapOf(
            "REPLAYGAIN_TRACK_GAIN" to listOf("-3.5 dB"),
            "REPLAYGAIN_TRACK_PEAK" to listOf("0.91"),
        )
        val overrideTag = VorbisCommentMapper.toTagData(overrideComments, isOpus = true, options = ReadOptions(readPictures = false), warnings = mutableListOf())
        assertEquals(-3.5, overrideTag.replayGain.trackGainDb)
        assertEquals(0.91, overrideTag.replayGain.trackPeak)
        assertEquals(0.0, overrideTag.replayGain.albumGainDb)

        // Round-trip through buildVorbisCommentBlock helper
        val encoded = buildVorbisCommentBlock(comments = listOf("TITLE" to "RoundTrip"))
        val parsed = VorbisCommentMapper.parseCommentBlock(encoded, 0, encoded.size, mutableListOf())
        assertEquals(listOf("RoundTrip"), parsed["TITLE"])
    }

    @Test
    fun `ARTISTS wins over joined ARTIST credit which is kept as displayArtist`() {
        fun map(vararg comments: Pair<String, List<String>>) =
            VorbisCommentMapper.toTagData(mapOf(*comments), options = ReadOptions(), warnings = mutableListOf())

        val joined = map("ARTIST" to listOf("A feat. B"), "ARTISTS" to listOf("A", "B"))
        assertEquals(listOf("A", "B"), joined.artists)
        assertEquals("A feat. B", joined.displayArtist)
        assertEquals(listOf("A", "B"), joined.credits.filter { it.role == CreditRole.ARTIST }.map { it.name })

        val single = map("ARTIST" to listOf("Solo"), "ARTISTS" to listOf(" "))
        assertEquals(listOf("Solo"), single.artists)
        assertEquals("Solo", single.displayArtist)

        val multi = map("ARTIST" to listOf("A", "B"))
        assertEquals(listOf("A", "B"), multi.artists)
        assertEquals(null, multi.displayArtist)
    }
}
