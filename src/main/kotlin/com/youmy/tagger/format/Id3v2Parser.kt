package com.youmy.tagger.format

import com.youmy.tagger.AudioTagData
import com.youmy.tagger.CreditEntry
import com.youmy.tagger.CreditRole
import com.youmy.tagger.EmbeddedLyrics
import com.youmy.tagger.EmbeddedPicture
import com.youmy.tagger.LyricsFormat
import com.youmy.tagger.MusicBrainzIds
import com.youmy.tagger.PictureType
import com.youmy.tagger.ReadOptions
import com.youmy.tagger.ReplayGainInfo
import com.youmy.tagger.TagWarning
import com.youmy.tagger.internal.ChannelReader
import com.youmy.tagger.internal.ImageSniffer
import com.youmy.tagger.internal.PICTURE_LINK_MIME
import com.youmy.tagger.internal.TagParsingUtils
import com.youmy.tagger.internal.TextTags
import java.nio.channels.FileChannel

internal data class Id3v2ParseResult(
    val tagData: AudioTagData,
    val totalSize: Long,
    val warnings: List<TagWarning>,
)

internal object Id3v2Parser {
    private const val MAX_TAG_BYTES = 64 * 1024 * 1024

    fun hasHeader(header: ByteArray): Boolean =
        header.size >= 10 &&
            ChannelReader.matchesAscii(header, 0, "ID3") &&
            (header[3].toInt() and 0xFF) in 2..4 &&
            (header[4].toInt() and 0xFF) != 0xFF &&
            (header[6].toInt() and 0x80) == 0 &&
            (header[7].toInt() and 0x80) == 0 &&
            (header[8].toInt() and 0x80) == 0 &&
            (header[9].toInt() and 0x80) == 0

    fun totalTagSize(header: ByteArray): Long {
        val majorVersion = header[3].toInt() and 0xFF
        val flags = header[5].toInt() and 0xFF
        val tagSize = ChannelReader.readSyncSafeInt32(header, 6).toLong()
        val footerSize = if (majorVersion == 4 && (flags and 0x10) != 0) 10L else 0L
        return 10L + tagSize + footerSize
    }

    fun parseAt(
        channel: FileChannel,
        offset: Long,
        maxLength: Long,
        options: ReadOptions,
    ): Id3v2ParseResult? {
        if (maxLength < 10L) return null
        val header = ChannelReader.readAt(channel, offset, 10)
        if (!hasHeader(header)) return null

        val majorVersion = header[3].toInt() and 0xFF
        val flags = header[5].toInt() and 0xFF
        val tagSize = ChannelReader.readSyncSafeInt32(header, 6)
        val totalSize = totalTagSize(header)
        val warnings = mutableListOf<TagWarning>()

        if (tagSize <= 0) {
            return Id3v2ParseResult(AudioTagData(), totalSize, warnings)
        }
        if (tagSize > MAX_TAG_BYTES || totalSize > maxLength) {
            warnings += TagWarning("ID3V2_SIZE_INVALID", "ID3v2.$majorVersion tag size $tagSize exceeds bounds")
            val clampedTotal = minOf(totalSize, maxLength)
            return Id3v2ParseResult(AudioTagData(), clampedTotal, warnings)
        }

        val rawBody = ChannelReader.readAt(channel, offset + 10L, tagSize)
        val globalUnsync = (flags and 0x80) != 0
        val hasExtHeader = (flags and 0x40) != 0

        val body = if (globalUnsync && majorVersion <= 3) {
            removeUnsynchronisation(rawBody)
        } else {
            rawBody
        }

        var pos = 0
        if (hasExtHeader && body.size >= 4) {
            val extSize = if (majorVersion == 4) {
                ChannelReader.readSyncSafeInt32(body, pos)
            } else {
                ChannelReader.readUInt32BE(body, pos).toInt()
            }
            val skip = if (majorVersion == 4) extSize else extSize + 4
            if (skip in 4..(body.size - pos)) {
                pos += skip
            } else {
                warnings += TagWarning("ID3V2_EXT_HEADER", "Invalid ID3v2.$majorVersion extended header size: $extSize")
            }
        }

        val frameHeaderSize = if (majorVersion == 2) 6 else 10
        val plainV24Sizes = majorVersion == 4 && usesPlainV24FrameSizes(body, pos)
        val builder = TagBuilder(options, warnings)

        while (pos + frameHeaderSize <= body.size) {
            // Padding starts with zero bytes.
            if (body[pos].toInt() == 0) break

            val frameId: String
            val frameSize: Long
            var frameFlags2 = 0

            if (majorVersion == 2) {
                frameId = ChannelReader.readAscii(body, pos, 3)
                frameSize = ChannelReader.readUInt24BE(body, pos + 3).toLong()
            } else {
                frameId = ChannelReader.readAscii(body, pos, 4)
                frameSize = if (majorVersion == 4 && !plainV24Sizes) {
                    ChannelReader.readSyncSafeInt32(body, pos + 4).toLong()
                } else {
                    ChannelReader.readUInt32BE(body, pos + 4)
                }
                frameFlags2 = body[pos + 9].toInt() and 0xFF
            }

            pos += frameHeaderSize
            if (!isValidFrameId(frameId)) break
            val remaining = (body.size - pos).toLong()
            if (frameSize == 0L) {
                warnings += TagWarning("ID3V2_FRAME_EMPTY", "Frame $frameId has no content and was skipped")
                continue
            }
            if (frameSize > remaining) {
                warnings += TagWarning("ID3V2_FRAME_TRUNCATED", "Frame $frameId truncated (size=$frameSize)")
                break
            }

            val safeFrameSize = frameSize.toInt()
            var frameBytes = body.copyOfRange(pos, pos + safeFrameSize)
            pos += safeFrameSize

            if (majorVersion == 4) {
                // Skip compressed or encrypted frames before decoding payload.
                if ((frameFlags2 and 0x0C) != 0) continue
                // Unsynchronisation applies when either tag-level or frame-level flag is set.
                if (globalUnsync || (frameFlags2 and 0x02) != 0) {
                    frameBytes = removeUnsynchronisation(frameBytes)
                }
                // Grouping identity (bit 6) prepends 1 byte before DLI (bit 0).
                if ((frameFlags2 and 0x40) != 0 && frameBytes.isNotEmpty()) {
                    frameBytes = frameBytes.copyOfRange(1, frameBytes.size)
                }
                // Data length indicator (bit 0) prepends a 4-byte syncsafe integer.
                if ((frameFlags2 and 0x01) != 0 && frameBytes.size >= 4) {
                    frameBytes = frameBytes.copyOfRange(4, frameBytes.size)
                }
            } else if (majorVersion == 3) {
                if ((frameFlags2 and 0xC0) != 0) continue
                if ((frameFlags2 and 0x20) != 0 && frameBytes.isNotEmpty()) {
                    frameBytes = frameBytes.copyOfRange(1, frameBytes.size)
                }
            }

            builder.consumeFrame(majorVersion, frameId, frameBytes)
        }

        return Id3v2ParseResult(
            tagData = builder.build(),
            totalSize = totalSize,
            warnings = warnings,
        )
    }

    private fun isValidFrameId(id: String): Boolean =
        id.isNotEmpty() && id.all { (it in 'A'..'Z') || (it in '0'..'9') }

    private data class FrameWalk(val frames: Int, val reachedEnd: Boolean)

    /**
     * Old iTunes versions wrote ID3v2.4 frame sizes as plain integers instead of syncsafe ones.
     * Both readings are walked over the whole tag; plain sizes win only when the syncsafe walk derails.
     */
    private fun usesPlainV24FrameSizes(body: ByteArray, start: Int): Boolean {
        val syncSafe = walkV24Frames(body, start, plainSizes = false)
        if (syncSafe.reachedEnd) return false
        val plain = walkV24Frames(body, start, plainSizes = true)
        return plain.reachedEnd || plain.frames > syncSafe.frames
    }

    private fun walkV24Frames(body: ByteArray, start: Int, plainSizes: Boolean): FrameWalk {
        var pos = start
        var frames = 0
        while (pos + 10 <= body.size && body[pos].toInt() != 0) {
            if (!isValidFrameId(ChannelReader.readAscii(body, pos, 4))) return FrameWalk(frames, false)
            val rawSize = ChannelReader.readUInt32BE(body, pos + 4)
            if (!plainSizes && (rawSize and 0x80808080L) != 0L) return FrameWalk(frames, false)
            val size = if (plainSizes) rawSize else ChannelReader.readSyncSafeInt32(body, pos + 4).toLong()
            if (size > body.size - pos - 10) return FrameWalk(frames, false)
            frames++
            pos += 10 + size.toInt()
        }
        // Only zero padding may follow the last frame.
        return FrameWalk(frames, (pos until body.size).all { body[it].toInt() == 0 })
    }

    private fun removeUnsynchronisation(src: ByteArray): ByteArray {
        val out = ByteArray(src.size)
        var j = 0
        var i = 0
        while (i < src.size) {
            val b = src[i]
            out[j++] = b
            if ((b.toInt() and 0xFF) == 0xFF && i + 1 < src.size && src[i + 1].toInt() == 0x00) {
                i += 2
            } else {
                i++
            }
        }
        return if (j == out.size) out else out.copyOf(j)
    }

    private class TagBuilder(
        private val options: ReadOptions,
        private val warnings: MutableList<TagWarning>,
    ) {
        private val textTags = TextTags(options, warnings)
        private val artists = mutableListOf<String>()
        private val individualArtists = mutableListOf<String>()
        private val albumArtists = mutableListOf<String>()
        private val credits = mutableListOf<CreditEntry>()
        private val genres = mutableListOf<String>()
        private val pictures = mutableListOf<EmbeddedPicture>()
        private val lyrics = mutableListOf<EmbeddedLyrics>()
        private val mbArtistIds = mutableListOf<String>()
        private val mbAlbumArtistIds = mutableListOf<String>()

        private var title: String? = null
        private var sortTitle: String? = null
        private var album: String? = null
        private var sortAlbum: String? = null
        private var trackNumber: Int? = null
        private var trackTotal: Int? = null
        private var discNumber: Int? = null
        private var discTotal: Int? = null
        private var discSubtitle: String? = null
        private var releaseDate: String? = null
        private var yearOnly: String? = null
        private var dateDayMonth: String? = null
        private var originalDate: String? = null
        private var isCompilation = false
        private var bpm: Int? = null
        private var comment: String? = null
        private var grouping: String? = null
        private var rgTrackGain: Double? = null
        private var rgTrackPeak: Double? = null
        private var rgAlbumGain: Double? = null
        private var rgAlbumPeak: Double? = null
        private var mbRecordingId: String? = null
        private var mbTrackId: String? = null
        private var mbReleaseId: String? = null
        private var mbReleaseGroupId: String? = null

        fun consumeFrame(majorVersion: Int, frameId: String, bytes: ByteArray) {
            when (frameId) {
                "TIT2", "TT2" -> {
                    val values = decodeTextValues(bytes)
                    textTags.raw(frameId, values)
                    if (title == null) title = values.firstOrNull()
                }
                "TSOT" -> {
                    val values = decodeTextValues(bytes)
                    textTags.raw(frameId, values)
                    if (sortTitle == null) sortTitle = values.firstOrNull()
                }
                "TALB", "TAL" -> {
                    val values = decodeTextValues(bytes)
                    textTags.raw(frameId, values)
                    if (album == null) album = values.firstOrNull()
                }
                "TSOA" -> {
                    val values = decodeTextValues(bytes)
                    textTags.raw(frameId, values)
                    if (sortAlbum == null) sortAlbum = values.firstOrNull()
                }
                "TPE1", "TP1" -> {
                    val values = decodeTextValues(bytes)
                    textTags.raw(frameId, values)
                    artists += values
                }
                "TPE2", "TP2" -> {
                    val values = decodeTextValues(bytes)
                    textTags.raw(frameId, values)
                    albumArtists += values
                }
                "TCOM", "TCM" -> {
                    val values = decodeTextValues(bytes)
                    textTags.raw(frameId, values)
                    values.forEach { credits += CreditEntry(it, CreditRole.COMPOSER) }
                }
                "TEXT", "TXT" -> {
                    val values = decodeTextValues(bytes)
                    textTags.raw(frameId, values)
                    values.forEach { credits += CreditEntry(it, CreditRole.LYRICIST) }
                }
                "TPE3" -> {
                    val values = decodeTextValues(bytes)
                    textTags.raw(frameId, values)
                    values.forEach { credits += CreditEntry(it, CreditRole.CONDUCTOR) }
                }
                "TPE4" -> {
                    val values = decodeTextValues(bytes)
                    textTags.raw(frameId, values)
                    values.forEach { credits += CreditEntry(it, CreditRole.REMIXER) }
                }
                "TCON", "TCO" -> {
                    val values = decodeTextValues(bytes)
                    textTags.raw(frameId, values)
                    values.forEach { genres += TagParsingUtils.resolveId3Genres(it) }
                }
                "TRCK", "TRK" -> {
                    val first = decodeTextValues(bytes).firstOrNull() ?: return
                    textTags.raw(frameId, listOf(first))
                    val (num, total) = TagParsingUtils.parseFraction(first)
                    if (num != null) trackNumber = num
                    if (total != null) trackTotal = total
                }
                "TPOS", "TPA" -> {
                    val first = decodeTextValues(bytes).firstOrNull() ?: return
                    textTags.raw(frameId, listOf(first))
                    val (num, total) = TagParsingUtils.parseFraction(first)
                    if (num != null) discNumber = num
                    if (total != null) discTotal = total
                }
                "TSST" -> {
                    val first = decodeTextValues(bytes).firstOrNull() ?: return
                    textTags.raw(frameId, listOf(first))
                    if (discSubtitle == null) discSubtitle = first
                }
                "TDRC" -> {
                    val first = decodeTextValues(bytes).firstOrNull() ?: return
                    textTags.raw(frameId, listOf(first))
                    if (releaseDate == null) releaseDate = first
                }
                "TYER", "TYE" -> {
                    val first = decodeTextValues(bytes).firstOrNull() ?: return
                    textTags.raw(frameId, listOf(first))
                    if (yearOnly == null) yearOnly = first
                }
                "TDAT" -> {
                    val first = decodeTextValues(bytes).firstOrNull() ?: return
                    if (dateDayMonth == null && first.length == 4) dateDayMonth = first
                }
                "TDOR", "TORY" -> {
                    val first = decodeTextValues(bytes).firstOrNull() ?: return
                    textTags.raw(frameId, listOf(first))
                    if (originalDate == null) originalDate = first
                }
                "TBPM", "TBP" -> {
                    val first = decodeTextValues(bytes).firstOrNull() ?: return
                    textTags.raw(frameId, listOf(first))
                    bpm = first.toDoubleOrNull()?.toInt()?.takeIf { it > 0 }
                }
                "TCMP" -> {
                    val first = decodeTextValues(bytes).firstOrNull() ?: return
                    textTags.raw(frameId, listOf(first))
                    isCompilation = TagParsingUtils.parseBoolFlag(first)
                }
                "TIT1" -> {
                    val first = decodeTextValues(bytes).firstOrNull() ?: return
                    textTags.raw(frameId, listOf(first))
                    if (grouping == null) grouping = first
                }
                "TSOP", "TSO2", "TSRC", "TRC", "TPUB", "TPB", "TCOP", "TCR",
                "TLAN", "TLA", "TMOO", "TENC", "TEN" -> {
                    val values = decodeTextValues(bytes)
                    textTags.native(frameId, values)
                    textTags.raw(frameId, values)
                }
                "TIPL", "IPLS", "IPL" -> parseInvolvedPeople(bytes, isMusicians = false)
                "TMCL" -> parseInvolvedPeople(bytes, isMusicians = true)
                "TXXX", "TXX" -> parseUserText(bytes)
                "UFID", "UFI" -> parseUniqueFileId(bytes)
                "COMM", "COM" -> parseComment(bytes)
                "USLT", "ULT" -> if (options.readLyrics) parseUnsyncedLyrics(bytes)
                "SYLT" -> if (options.readLyrics) parseSyncedLyrics(bytes)
                "APIC" -> if (options.readPictures) parseApic(bytes)
                "PIC" -> if (options.readPictures && majorVersion == 2) parsePicV22(bytes)
                else -> if (options.readRawTags && frameId.startsWith('T')) {
                    textTags.raw(frameId, decodeTextValues(bytes))
                }
            }
        }

        fun build(): AudioTagData {
            val resolvedReleaseDate = releaseDate ?: buildDateFromV23(yearOnly, dateDayMonth)
            // ARTISTS lists individual names while the main artist field is often one joined credit; never merge them.
            val creditedArtists = artists.distinct()
            val resolvedArtists = individualArtists.distinct().ifEmpty { creditedArtists }
            val allCredits = buildList {
                resolvedArtists.forEach { add(CreditEntry(it, CreditRole.ARTIST)) }
                albumArtists.distinct().forEach { add(CreditEntry(it, CreditRole.ALBUM_ARTIST)) }
                addAll(credits)
            }.distinct()

            val tags = AudioTagData(
                title = title,
                sortTitle = sortTitle,
                album = album,
                sortAlbum = sortAlbum,
                artists = resolvedArtists,
                displayArtist = creditedArtists.singleOrNull(),
                albumArtists = albumArtists.distinct(),
                credits = allCredits,
                genres = genres.distinct(),
                trackNumber = trackNumber,
                trackTotal = trackTotal,
                discNumber = discNumber,
                discTotal = discTotal,
                discSubtitle = discSubtitle,
                year = TagParsingUtils.extractYear(resolvedReleaseDate),
                releaseDate = resolvedReleaseDate,
                originalYear = TagParsingUtils.extractYear(originalDate),
                originalDate = originalDate,
                isCompilation = isCompilation,
                bpm = bpm,
                comment = comment,
                grouping = grouping,
                replayGain = ReplayGainInfo(
                    trackGainDb = rgTrackGain,
                    trackPeak = rgTrackPeak,
                    albumGainDb = rgAlbumGain,
                    albumPeak = rgAlbumPeak,
                ),
                musicBrainz = MusicBrainzIds(
                    recordingId = mbRecordingId,
                    trackId = mbTrackId,
                    releaseId = mbReleaseId,
                    releaseGroupId = mbReleaseGroupId,
                    artistIds = mbArtistIds.distinct(),
                    albumArtistIds = mbAlbumArtistIds.distinct(),
                ),
                pictures = pictures,
                lyrics = lyrics,
            )
            return textTags.applyTo(tags)
        }

        private fun buildDateFromV23(year: String?, ddmm: String?): String? {
            if (year.isNullOrBlank()) return null
            if (ddmm != null && ddmm.length == 4 && year.length == 4 && ddmm.all { it.isDigit() }) {
                val day = ddmm.substring(0, 2)
                val month = ddmm.substring(2, 4)
                return "$year-$month-$day"
            }
            return year
        }

        private fun decodeTextValues(bytes: ByteArray): List<String> {
            if (bytes.size < 2) return emptyList()
            val encoding = bytes[0].toInt() and 0xFF
            val segments = splitEncodedStrings(bytes, 1, bytes.size, encoding)
            return segments.mapNotNull { seg -> decodeSegment(seg, encoding).trim().takeIf { it.isNotEmpty() } }
        }

        private fun decodeSegment(seg: ByteArray, encoding: Int): String {
            if (seg.isEmpty()) return ""
            return when (encoding) {
                0 -> TagParsingUtils.decodeText(seg, charset = Charsets.ISO_8859_1)
                1 -> decodeUtf16WithBom(seg)
                2 -> TagParsingUtils.decodeText(seg, charset = Charsets.UTF_16BE)
                3 -> TagParsingUtils.decodeText(seg, charset = Charsets.UTF_8)
                else -> TagParsingUtils.decodeText(seg, charset = Charsets.ISO_8859_1)
            }
        }

        private fun decodeUtf16WithBom(seg: ByteArray): String {
            if (seg.size >= 2) {
                val b0 = seg[0].toInt() and 0xFF
                val b1 = seg[1].toInt() and 0xFF
                if (b0 == 0xFF && b1 == 0xFE) {
                    return TagParsingUtils.decodeText(seg, 2, seg.size - 2, Charsets.UTF_16LE)
                }
                if (b0 == 0xFE && b1 == 0xFF) {
                    return TagParsingUtils.decodeText(seg, 2, seg.size - 2, Charsets.UTF_16BE)
                }
            }
            return TagParsingUtils.decodeText(seg, charset = Charsets.UTF_16LE)
        }

        private fun findNullTerminator(bytes: ByteArray, start: Int, end: Int, encoding: Int): Int {
            val isUtf16 = encoding == 1 || encoding == 2
            var i = start
            if (isUtf16) {
                while (i + 1 < end) {
                    if (bytes[i].toInt() == 0 && bytes[i + 1].toInt() == 0) return i
                    i += 2
                }
                return -1
            } else {
                while (i < end) {
                    if (bytes[i].toInt() == 0) return i
                    i++
                }
                return -1
            }
        }

        private fun nullTermSize(encoding: Int): Int = if (encoding == 1 || encoding == 2) 2 else 1

        private fun splitEncodedStrings(bytes: ByteArray, start: Int, end: Int, encoding: Int): List<ByteArray> {
            val result = mutableListOf<ByteArray>()
            var pos = start
            val step = nullTermSize(encoding)
            while (pos < end) {
                val term = findNullTerminator(bytes, pos, end, encoding)
                if (term < 0) {
                    result += bytes.copyOfRange(pos, end)
                    break
                }
                result += bytes.copyOfRange(pos, term)
                pos = term + step
            }
            return result
        }

        private fun parseInvolvedPeople(bytes: ByteArray, isMusicians: Boolean) {
            if (bytes.isEmpty()) return
            // Empty entries are kept here: dropping one would shift every following role/name pair.
            val encoding = bytes[0].toInt() and 0xFF
            val values = splitEncodedStrings(bytes, 1, bytes.size, encoding).map { decodeSegment(it, encoding) }
            var i = 0
            while (i + 1 < values.size) {
                val roleRaw = values[i].trim()
                val name = values[i + 1].trim()
                i += 2
                if (name.isEmpty()) continue
                val roleLower = roleRaw.lowercase()
                val mappedRole = when {
                    isMusicians -> CreditRole.PERFORMER
                    "producer" in roleLower -> CreditRole.PRODUCER
                    "arranger" in roleLower -> CreditRole.ARRANGER
                    "remixer" in roleLower -> CreditRole.REMIXER
                    "mix" in roleLower || "engineer" in roleLower -> CreditRole.MIXER
                    "composer" in roleLower -> CreditRole.COMPOSER
                    "lyricist" in roleLower -> CreditRole.LYRICIST
                    "conductor" in roleLower -> CreditRole.CONDUCTOR
                    else -> CreditRole.PERFORMER
                }
                credits += CreditEntry(
                    name = name,
                    role = mappedRole,
                    subRole = if (mappedRole == CreditRole.PERFORMER && roleRaw.isNotEmpty()) roleRaw else null,
                )
            }
        }

        private fun parseUserText(bytes: ByteArray) {
            if (bytes.size < 2) return
            val encoding = bytes[0].toInt() and 0xFF
            val term = findNullTerminator(bytes, 1, bytes.size, encoding)
            if (term < 0) return
            val desc = decodeSegment(bytes.copyOfRange(1, term), encoding).trim()
            val valueStart = term + nullTermSize(encoding)
            if (valueStart >= bytes.size) return
            val values = splitEncodedStrings(bytes, valueStart, bytes.size, encoding)
                .mapNotNull { decodeSegment(it, encoding).trim().takeIf { v -> v.isNotEmpty() } }
            if (desc.isEmpty() || values.isEmpty()) return

            val key = desc.uppercase()
            textTags.raw("TXXX:$key", values)
            val first = values.first()

            when (key) {
                "ALBUM ARTIST", "ALBUMARTIST" -> albumArtists += values
                "ARTISTS" -> individualArtists += values
                "REPLAYGAIN_TRACK_GAIN" -> rgTrackGain = TagParsingUtils.parseReplayGainDb(first)
                "REPLAYGAIN_TRACK_PEAK" -> rgTrackPeak = TagParsingUtils.parseDoubleSafe(first)
                "REPLAYGAIN_ALBUM_GAIN" -> rgAlbumGain = TagParsingUtils.parseReplayGainDb(first)
                "REPLAYGAIN_ALBUM_PEAK" -> rgAlbumPeak = TagParsingUtils.parseDoubleSafe(first)
                "MUSICBRAINZ RELEASE TRACK ID", "MUSICBRAINZ_RELEASETRACKID" -> mbTrackId = first
                "MUSICBRAINZ ALBUM ID", "MUSICBRAINZ_ALBUMID" -> mbReleaseId = first
                "MUSICBRAINZ RELEASE GROUP ID", "MUSICBRAINZ_RELEASEGROUPID" -> mbReleaseGroupId = first
                "MUSICBRAINZ ARTIST ID", "MUSICBRAINZ_ARTISTID" -> mbArtistIds += values
                "MUSICBRAINZ ALBUM ARTIST ID", "MUSICBRAINZ_ALBUMARTISTID" -> mbAlbumArtistIds += values
                "MUSICBRAINZ TRACK ID" -> if (mbRecordingId == null) mbRecordingId = first
                "ORIGINALYEAR" -> if (originalDate == null) originalDate = first
                "LYRICS" -> if (options.readLyrics) {
                    val synced = TagParsingUtils.detectSyncedLyrics(first)
                    lyrics += EmbeddedLyrics(
                        language = "und",
                        description = null,
                        text = first,
                        isSynced = synced,
                        format = if (synced) LyricsFormat.LRC else LyricsFormat.PLAIN,
                    )
                }
                else -> textTags.field(key, values)
            }
        }

        private fun parseUniqueFileId(bytes: ByteArray) {
            val nullIdx = bytes.indexOf(0)
            if (nullIdx <= 0 || nullIdx + 1 >= bytes.size) return
            val owner = String(bytes, 0, nullIdx, Charsets.ISO_8859_1)
            val idValue = String(bytes, nullIdx + 1, bytes.size - nullIdx - 1, Charsets.ISO_8859_1).trim()
            if (owner.equals("http://musicbrainz.org", ignoreCase = true) && idValue.isNotEmpty()) {
                mbRecordingId = idValue
            }
        }

        private fun parseComment(bytes: ByteArray) {
            if (bytes.size < 5) return
            val encoding = bytes[0].toInt() and 0xFF
            val term = findNullTerminator(bytes, 4, bytes.size, encoding)
            val textStart = if (term >= 0) term + nullTermSize(encoding) else 4
            if (textStart >= bytes.size) return
            val desc = if (term > 4) decodeSegment(bytes.copyOfRange(4, term), encoding).trim() else ""
            val text = decodeSegment(bytes.copyOfRange(textStart, bytes.size), encoding).trim()
            if (text.isEmpty()) return
            // Avoid picking iTunes internal numeric normalization comments as primary comment when another exists.
            val isItunesNorm = desc.startsWith("iTun", ignoreCase = true)
            if (comment == null || (!isItunesNorm && comment?.length == 0)) {
                if (!isItunesNorm) comment = text
            }
        }

        private fun parseUnsyncedLyrics(bytes: ByteArray) {
            if (bytes.size < 5) return
            val encoding = bytes[0].toInt() and 0xFF
            val lang = ChannelReader.readAscii(bytes, 1, 3).lowercase().ifBlank { "und" }
            val term = findNullTerminator(bytes, 4, bytes.size, encoding)
            val textStart = if (term >= 0) term + nullTermSize(encoding) else 4
            if (textStart >= bytes.size) return
            val desc = if (term > 4) decodeSegment(bytes.copyOfRange(4, term), encoding).trim().takeIf { it.isNotEmpty() } else null
            val text = decodeSegment(bytes.copyOfRange(textStart, bytes.size), encoding).trim()
            if (text.isEmpty()) return
            val synced = TagParsingUtils.detectSyncedLyrics(text)
            lyrics += EmbeddedLyrics(
                language = lang,
                description = desc,
                text = text,
                isSynced = synced,
                format = if (synced) LyricsFormat.LRC else LyricsFormat.PLAIN,
            )
        }

        private fun parseSyncedLyrics(bytes: ByteArray) {
            if (bytes.size < 7) return
            val encoding = bytes[0].toInt() and 0xFF
            val lang = ChannelReader.readAscii(bytes, 1, 3).lowercase().ifBlank { "und" }
            val timeFormat = bytes[4].toInt() and 0xFF
            // Only convert millisecond timestamps (format == 2) reliably to LRC.
            if (timeFormat != 2) return
            val descTerm = findNullTerminator(bytes, 6, bytes.size, encoding)
            if (descTerm < 0) return
            val desc = if (descTerm > 6) decodeSegment(bytes.copyOfRange(6, descTerm), encoding).trim().takeIf { it.isNotEmpty() } else null
            var pos = descTerm + nullTermSize(encoding)
            val lines = mutableListOf<String>()
            while (pos < bytes.size) {
                val textTerm = findNullTerminator(bytes, pos, bytes.size, encoding)
                if (textTerm < 0) break
                val lineText = decodeSegment(bytes.copyOfRange(pos, textTerm), encoding).trim()
                pos = textTerm + nullTermSize(encoding)
                if (pos + 4 > bytes.size) break
                val timestampMs = ChannelReader.readUInt32BE(bytes, pos)
                pos += 4
                val minutes = timestampMs / 60_000L
                val seconds = (timestampMs % 60_000L) / 1_000L
                val millis = timestampMs % 1_000L
                lines += "[%02d:%02d.%03d]%s".format(minutes, seconds, millis, lineText)
            }
            if (lines.isNotEmpty()) {
                lyrics += EmbeddedLyrics(
                    language = lang,
                    description = desc,
                    text = lines.joinToString("\n"),
                    isSynced = true,
                    format = LyricsFormat.SYLT,
                )
            }
        }

        private fun parseApic(bytes: ByteArray) {
            if (bytes.size < 4) return
            val mimeEnd = bytes.indexOfFrom(0, 1)
            if (mimeEnd < 0 || mimeEnd + 2 >= bytes.size) return
            val declaredMime = String(bytes, 1, mimeEnd - 1, Charsets.ISO_8859_1)
            parsePictureFrame(
                bytes = bytes,
                declaredMime = declaredMime,
                pictureTypeOffset = mimeEnd + 1,
                frameName = "APIC",
            )
        }

        private fun parsePicV22(bytes: ByteArray) {
            if (bytes.size < 6) return
            val declaredMime = when (ChannelReader.readAscii(bytes, 1, 3).uppercase()) {
                "JPG", "JPE" -> "image/jpeg"
                "PNG" -> "image/png"
                "GIF" -> "image/gif"
                PICTURE_LINK_MIME -> PICTURE_LINK_MIME
                else -> "application/octet-stream"
            }
            parsePictureFrame(
                bytes = bytes,
                declaredMime = declaredMime,
                pictureTypeOffset = 4,
                frameName = "PIC",
            )
        }

        private fun parsePictureFrame(
            bytes: ByteArray,
            declaredMime: String,
            pictureTypeOffset: Int,
            frameName: String,
        ) {
            if (declaredMime == PICTURE_LINK_MIME) {
                warnings += TagWarning("PICTURE_EXTERNAL_LINK", "$frameName picture links to an external file and was skipped")
                return
            }
            val encoding = bytes[0].toInt() and 0xFF
            val pictureTypeCode = bytes[pictureTypeOffset].toInt() and 0xFF
            val descStart = pictureTypeOffset + 1
            val descEnd = findNullTerminator(bytes, descStart, bytes.size, encoding)
            val desc = if (descEnd > descStart) {
                decodeSegment(bytes.copyOfRange(descStart, descEnd), encoding).trim().takeIf { it.isNotEmpty() }
            } else {
                null
            }
            val dataStart = if (descEnd >= 0) descEnd + nullTermSize(encoding) else descStart
            if (dataStart >= bytes.size) return
            val dataLen = bytes.size - dataStart
            if (dataLen > options.maxPictureBytes) {
                warnings += TagWarning("PICTURE_TOO_LARGE", "$frameName picture skipped ($dataLen bytes exceeds limit)")
                return
            }
            val data = bytes.copyOfRange(dataStart, bytes.size)
            val sniffed = ImageSniffer.sniff(data, declaredMime)
            pictures += EmbeddedPicture(
                mimeType = sniffed.mimeType,
                pictureType = PictureType.fromCode(pictureTypeCode),
                description = desc,
                data = data,
                width = sniffed.width,
                height = sniffed.height,
            )
        }

        private fun ByteArray.indexOfFrom(target: Byte, fromIndex: Int): Int {
            for (i in fromIndex until size) {
                if (this[i] == target) return i
            }
            return -1
        }
    }
}
