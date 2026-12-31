package page.yomy.tagger.internal

import page.yomy.tagger.AudioTagData
import page.yomy.tagger.CreditEntry
import page.yomy.tagger.CreditRole
import page.yomy.tagger.EmbeddedLyrics
import page.yomy.tagger.EmbeddedPicture
import page.yomy.tagger.LyricsFormat
import page.yomy.tagger.MusicBrainzIds
import page.yomy.tagger.ReadOptions
import page.yomy.tagger.ReplayGainInfo
import page.yomy.tagger.TagWarning
import java.util.Base64

internal object VorbisCommentMapper {
    private const val MAX_COMMENT_COUNT = 50_000
    private const val MAX_COMMENT_BYTES = 16 * 1024 * 1024

    fun parseCommentBlock(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        warnings: MutableList<TagWarning>,
    ): Map<String, List<String>> {
        val end = minOf(bytes.size, offset + length)
        var pos = offset
        if (pos + 4 > end) return emptyMap()

        val vendorLen = ChannelReader.readUInt32LE(bytes, pos)
        pos += 4
        if (vendorLen < 0 || pos + vendorLen > end) {
            warnings += TagWarning("CORRUPT_VORBIS_COMMENT", "Invalid vendor string length: $vendorLen")
            return emptyMap()
        }
        pos += vendorLen.toInt()

        if (pos + 4 > end) return emptyMap()
        val rawCount = ChannelReader.readUInt32LE(bytes, pos)
        pos += 4
        val commentCount = minOf(rawCount, MAX_COMMENT_COUNT.toLong()).toInt()
        if (rawCount > MAX_COMMENT_COUNT) {
            warnings += TagWarning("VORBIS_COMMENT_CAPPED", "Comment count truncated from $rawCount to $MAX_COMMENT_COUNT")
        }

        val map = linkedMapOf<String, MutableList<String>>()
        for (i in 0 until commentCount) {
            if (pos + 4 > end) break
            val entryLen = ChannelReader.readUInt32LE(bytes, pos)
            pos += 4
            if (entryLen < 0 || pos + entryLen > end) {
                warnings += TagWarning("CORRUPT_VORBIS_COMMENT", "Comment entry $i exceeds block bounds")
                break
            }
            if (entryLen > MAX_COMMENT_BYTES.toLong()) {
                pos += entryLen.toInt()
                continue
            }
            val entry = String(bytes, pos, entryLen.toInt(), Charsets.UTF_8)
            pos += entryLen.toInt()
            val eqIdx = entry.indexOf('=')
            if (eqIdx <= 0) continue
            val key = entry.substring(0, eqIdx).trim().uppercase()
            val value = entry.substring(eqIdx + 1)
            if (key.isNotEmpty() && value.isNotEmpty()) {
                map.getOrPut(key) { mutableListOf() } += value
            }
        }
        return map
    }

    fun toTagData(
        comments: Map<String, List<String>>,
        extraPictures: List<EmbeddedPicture> = emptyList(),
        isOpus: Boolean = false,
        options: ReadOptions,
        warnings: MutableList<TagWarning>,
    ): AudioTagData {
        val mapped = mutableSetOf("LYRICS", "UNSYNCEDLYRICS", "SYNCEDLYRICS", "R128_TRACK_GAIN", "R128_ALBUM_GAIN")
        fun first(vararg keys: String): String? {
            mapped.addAll(keys)
            for (k in keys) {
                val v = comments[k]?.firstOrNull { it.isNotBlank() }?.trim()
                if (!v.isNullOrEmpty()) return v
            }
            return null
        }

        fun all(vararg keys: String): List<String> {
            val out = mutableListOf<String>()
            mapped.addAll(keys)
            for (k in keys) {
                comments[k]?.forEach { raw ->
                    val trimmed = raw.trim()
                    if (trimmed.isNotEmpty()) out += trimmed
                }
            }
            return out
        }

        val rawTrack = first("TRACKNUMBER", "TRACK")
        val (trackNum, trackTotalFromFrac) = TagParsingUtils.parseFraction(rawTrack)
        val trackTotal = first("TRACKTOTAL", "TOTALTRACKS")?.toIntOrNull()?.takeIf { it > 0 } ?: trackTotalFromFrac

        val rawDisc = first("DISCNUMBER", "DISC")
        val (discNum, discTotalFromFrac) = TagParsingUtils.parseFraction(rawDisc)
        val discTotal = first("DISCTOTAL", "TOTALDISCS")?.toIntOrNull()?.takeIf { it > 0 } ?: discTotalFromFrac

        val releaseDate = first("DATE", "YEAR")
        val originalDate = first("ORIGINALDATE", "ORIGINALYEAR")
        // ARTISTS lists individual names while ARTIST is often one joined credit ("A feat. B"), so never merge them.
        val creditedArtists = all("ARTIST").distinct()
        val artists = all("ARTISTS").distinct().ifEmpty { creditedArtists }
        val albumArtists = all("ALBUMARTIST", "ALBUM ARTIST").distinct()

        val credits = mutableListOf<CreditEntry>()
        artists.forEach { credits += CreditEntry(it, CreditRole.ARTIST) }
        albumArtists.forEach { credits += CreditEntry(it, CreditRole.ALBUM_ARTIST) }
        all("COMPOSER").forEach { credits += CreditEntry(it, CreditRole.COMPOSER) }
        all("LYRICIST").forEach { credits += CreditEntry(it, CreditRole.LYRICIST) }
        all("PRODUCER").forEach { credits += CreditEntry(it, CreditRole.PRODUCER) }
        all("ARRANGER").forEach { credits += CreditEntry(it, CreditRole.ARRANGER) }
        all("CONDUCTOR").forEach { credits += CreditEntry(it, CreditRole.CONDUCTOR) }
        all("MIXER", "ENGINEER").forEach { credits += CreditEntry(it, CreditRole.MIXER) }
        all("REMIXER").forEach { credits += CreditEntry(it, CreditRole.REMIXER) }
        all("PERFORMER").forEach { raw ->
            val parenStart = raw.indexOf('(')
            val parenEnd = raw.lastIndexOf(')')
            if (parenStart > 0 && parenEnd > parenStart) {
                val name = raw.substring(0, parenStart).trim()
                val instrument = raw.substring(parenStart + 1, parenEnd).trim().takeIf { it.isNotEmpty() }
                if (name.isNotEmpty()) credits += CreditEntry(name, CreditRole.PERFORMER, instrument)
            } else {
                credits += CreditEntry(raw, CreditRole.PERFORMER)
            }
        }

        // ReplayGain (prefer explicit ReplayGain tags; fall back to Opus R128 Q7.8 shifted by +5 dB).
        val r128Track = if (isOpus) first("R128_TRACK_GAIN")?.toDoubleOrNull()?.let { it / 256.0 + 5.0 } else null
        val r128Album = if (isOpus) first("R128_ALBUM_GAIN")?.toDoubleOrNull()?.let { it / 256.0 + 5.0 } else null
        val replayGain = ReplayGainInfo(
            trackGainDb = TagParsingUtils.parseReplayGainDb(first("REPLAYGAIN_TRACK_GAIN")) ?: r128Track,
            trackPeak = TagParsingUtils.parseDoubleSafe(first("REPLAYGAIN_TRACK_PEAK")),
            albumGainDb = TagParsingUtils.parseReplayGainDb(first("REPLAYGAIN_ALBUM_GAIN")) ?: r128Album,
            albumPeak = TagParsingUtils.parseDoubleSafe(first("REPLAYGAIN_ALBUM_PEAK")),
        )

        val pictures = extraPictures.toMutableList()
        if (options.readPictures) {
            comments["METADATA_BLOCK_PICTURE"]?.forEach { b64 ->
                runCatching {
                    val decoded = Base64.getMimeDecoder().decode(b64.trim())
                    FlacPictureBlockParser.parse(decoded, options, warnings)
                }.onSuccess { pic ->
                    if (pic != null) pictures += pic
                }.onFailure {
                    warnings += TagWarning("CORRUPT_PICTURE", "Invalid Base64 METADATA_BLOCK_PICTURE")
                }
            }
        }

        val lyrics = mutableListOf<EmbeddedLyrics>()
        if (options.readLyrics) {
            all("LYRICS", "UNSYNCEDLYRICS", "SYNCEDLYRICS").forEach { text ->
                val isSynced = TagParsingUtils.detectSyncedLyrics(text)
                lyrics += EmbeddedLyrics(
                    language = first("LANGUAGE") ?: "und",
                    description = null,
                    text = text,
                    isSynced = isSynced,
                    format = if (isSynced) LyricsFormat.LRC else LyricsFormat.PLAIN,
                )
            }
        }

        val tags = AudioTagData(
            title = first("TITLE"),
            sortTitle = first("TITLESORT"),
            album = first("ALBUM"),
            sortAlbum = first("ALBUMSORT"),
            artists = artists,
            displayArtist = creditedArtists.singleOrNull(),
            albumArtists = albumArtists,
            credits = credits.distinct(),
            genres = all("GENRE").distinct(),
            trackNumber = trackNum,
            trackTotal = trackTotal,
            discNumber = discNum,
            discTotal = discTotal,
            discSubtitle = first("DISCSUBTITLE", "SETSUBTITLE"),
            year = TagParsingUtils.extractYear(releaseDate),
            releaseDate = releaseDate,
            originalYear = TagParsingUtils.extractYear(originalDate),
            originalDate = originalDate,
            isCompilation = TagParsingUtils.parseBoolFlag(first("COMPILATION")),
            bpm = first("BPM", "TBPM")?.toDoubleOrNull()?.toInt()?.takeIf { it > 0 },
            comment = first("COMMENT", "DESCRIPTION"),
            grouping = first("GROUPING", "CONTENTGROUP"),
            replayGain = replayGain,
            musicBrainz = MusicBrainzIds(
                recordingId = first("MUSICBRAINZ_TRACKID", "MUSICBRAINZ RECORDING ID"),
                trackId = first("MUSICBRAINZ_RELEASETRACKID", "MUSICBRAINZ RELEASE TRACK ID"),
                releaseId = first("MUSICBRAINZ_ALBUMID", "MUSICBRAINZ RELEASE ID"),
                releaseGroupId = first("MUSICBRAINZ_RELEASEGROUPID", "MUSICBRAINZ RELEASE GROUP ID"),
                artistIds = all("MUSICBRAINZ_ARTISTID", "MUSICBRAINZ ARTIST ID").distinct(),
                albumArtistIds = all("MUSICBRAINZ_ALBUMARTISTID", "MUSICBRAINZ ALBUM ARTIST ID").distinct(),
            ),
            pictures = pictures,
            lyrics = lyrics,
        )
        val text = TextTags(options, warnings)
        for ((key, values) in comments) {
            if (key == "METADATA_BLOCK_PICTURE" || key == "COVERART" || key == "COVERARTMIME") continue
            if (key !in mapped || key == "LANGUAGE") text.field(key, values)
            text.raw(key, values)
        }
        return text.applyTo(tags)
    }
}
