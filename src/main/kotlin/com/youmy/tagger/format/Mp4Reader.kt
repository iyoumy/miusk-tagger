package com.youmy.tagger.format

import com.youmy.tagger.AudioCodec
import com.youmy.tagger.AudioFormatReader
import com.youmy.tagger.AudioMetadataResult
import com.youmy.tagger.AudioProperties
import com.youmy.tagger.AudioTagData
import com.youmy.tagger.ContainerFormat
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
import com.youmy.tagger.internal.FlacStreamInfo
import com.youmy.tagger.internal.ImageSniffer
import com.youmy.tagger.internal.TagParsingUtils
import java.nio.channels.FileChannel

internal object Mp4Reader : AudioFormatReader {
    override val supportedExtensions: Set<String> = ContainerFormat.MP4.extensions

    private const val MAX_METADATA_BOX_BYTES = 32 * 1024 * 1024
    private const val MAX_BOXES_PER_CONTAINER = 10_000

    override fun matchesMagic(header: ByteArray): Boolean =
        header.size >= 12 && ChannelReader.matchesAscii(header, 4, "ftyp")

    private data class Box(
        val type: String,
        val payloadOffset: Long,
        val payloadSize: Long,
        val endOffset: Long,
    )

    override fun read(
        channel: FileChannel,
        fileSize: Long,
        options: ReadOptions,
    ): AudioMetadataResult {
        val warnings = mutableListOf<TagWarning>()
        val topBoxes = listBoxes(channel, 0L, fileSize)
        val moov = topBoxes.firstOrNull { it.type == "moov" }
            ?: throw IllegalArgumentException("Missing 'moov' atom in MP4 container")

        val moovChildren = listBoxes(channel, moov.payloadOffset, moov.endOffset)
        var durationMs = 0L
        var sampleRate: Int? = null
        var bitDepth: Int? = null
        var channels: Int? = null
        var codec = AudioCodec.AAC
        var isLossless = false

        moovChildren.firstOrNull { it.type == "mvhd" }?.let { mvhd ->
            val data = ChannelReader.readAt(channel, mvhd.payloadOffset, minOf(mvhd.payloadSize, 40L).toInt())
            durationMs = parseMvhdDurationMs(data)
        }

        // Locate the first audio track (hdlr == 'soun') for accurate sample rate / codec / bit depth.
        for (trak in moovChildren.filter { it.type == "trak" }) {
            val mdia = listBoxes(channel, trak.payloadOffset, trak.endOffset).firstOrNull { it.type == "mdia" } ?: continue
            val mdiaChildren = listBoxes(channel, mdia.payloadOffset, mdia.endOffset)
            val hdlr = mdiaChildren.firstOrNull { it.type == "hdlr" } ?: continue
            val hdlrData = ChannelReader.readAt(channel, hdlr.payloadOffset, minOf(hdlr.payloadSize, 20L).toInt())
            val isSound = hdlrData.size >= 12 && ChannelReader.matchesAscii(hdlrData, 8, "soun")
            if (!isSound) continue

            if (durationMs <= 0L) {
                mdiaChildren.firstOrNull { it.type == "mdhd" }?.let { mdhd ->
                    val data = ChannelReader.readAt(channel, mdhd.payloadOffset, minOf(mdhd.payloadSize, 40L).toInt())
                    durationMs = parseMvhdDurationMs(data)
                }
            }

            val minf = mdiaChildren.firstOrNull { it.type == "minf" } ?: break
            val stbl = listBoxes(channel, minf.payloadOffset, minf.endOffset).firstOrNull { it.type == "stbl" } ?: break
            val stsd = listBoxes(channel, stbl.payloadOffset, stbl.endOffset).firstOrNull { it.type == "stsd" } ?: break
            if (stsd.payloadSize >= 16L) {
                val entryStart = stsd.payloadOffset + 8L // skip version/flags + entry_count
                val firstEntry = listBoxes(channel, entryStart, stsd.endOffset).firstOrNull()
                if (firstEntry != null) {
                    val sampleEntry = ChannelReader.readAt(
                        channel,
                        firstEntry.payloadOffset,
                        minOf(firstEntry.payloadSize, 128L).toInt(),
                    )
                    when (firstEntry.type) {
                        "alac" -> {
                            codec = AudioCodec.ALAC
                            isLossless = true
                            val alacInfo = parseAlacEntry(sampleEntry)
                            channels = alacInfo.channels
                            bitDepth = alacInfo.bitDepth
                            sampleRate = alacInfo.sampleRate
                        }
                        "fLaC" -> {
                            codec = AudioCodec.FLAC
                            isLossless = true
                            // The 16.16 sample rate field cannot hold hi-res rates; 'dfLa' carries the real STREAMINFO
                            // behind its box header (8B), version/flags (4B) and metadata block header (4B).
                            findCodecConfigBox(sampleEntry, "dfLa")?.let { FlacStreamInfo.parse(sampleEntry, it + 16) }?.let { info ->
                                channels = info.channels
                                bitDepth = info.bitDepth
                                sampleRate = info.sampleRate
                            }
                        }
                        "Opus" -> {
                            codec = AudioCodec.OPUS
                            isLossless = false
                        }
                        "mp4a", "enca", "drms" -> codec = AudioCodec.AAC
                        else -> codec = AudioCodec.UNKNOWN
                    }
                    if (sampleRate == null && sampleEntry.size >= 28) {
                        if (channels == null) channels = ChannelReader.readUInt16BE(sampleEntry, 16).takeIf { it > 0 }
                        if (bitDepth == null) bitDepth = ChannelReader.readUInt16BE(sampleEntry, 18).takeIf { it in 8..32 && codec == AudioCodec.ALAC }
                        val srFixed = ChannelReader.readUInt32BE(sampleEntry, 24)
                        val sr = (srFixed shr 16).toInt()
                        if (sr > 0) sampleRate = sr
                    }
                }
            }
            break
        }

        val mdatBytes = topBoxes.filter { it.type == "mdat" }.sumOf { it.payloadSize }
        val bitrateKbps = if (durationMs > 0L) {
            val streamBytes = if (mdatBytes > 0L) mdatBytes else fileSize
            ((streamBytes * 8L) / durationMs).toInt()
        } else {
            0
        }

        val builder = Mp4TagBuilder(options, warnings)
        val udta = moovChildren.firstOrNull { it.type == "udta" }
        val metaContainer = udta?.let { listBoxes(channel, it.payloadOffset, it.endOffset).firstOrNull { b -> b.type == "meta" } }
            ?: moovChildren.firstOrNull { it.type == "meta" }

        if (metaContainer != null && metaContainer.payloadSize > 4L) {
            // 'meta' is a FullBox: skip 4-byte version + flags before scanning children.
            val metaChildren = listBoxes(channel, metaContainer.payloadOffset + 4L, metaContainer.endOffset)
            val ilst = metaChildren.firstOrNull { it.type == "ilst" }
            if (ilst != null) {
                for (item in listBoxes(channel, ilst.payloadOffset, ilst.endOffset)) {
                    if (item.payloadSize > MAX_METADATA_BOX_BYTES.toLong()) {
                        warnings += TagWarning("MP4_ATOM_TOO_LARGE", "MP4 atom '${item.type}' skipped (${item.payloadSize} bytes)")
                        continue
                    }
                    builder.consumeItem(channel, item)
                }
            }
        }

        return AudioMetadataResult(
            properties = AudioProperties(
                durationMs = durationMs.coerceAtLeast(0L),
                bitrateKbps = bitrateKbps.coerceAtLeast(0),
                sampleRate = sampleRate,
                bitDepth = bitDepth,
                channels = channels,
                containerFormat = ContainerFormat.MP4,
                codec = codec,
                mimeType = ContainerFormat.MP4.defaultMimeType,
                isLossless = isLossless,
            ),
            tags = builder.build(),
            warnings = warnings,
        )
    }

    private fun listBoxes(channel: FileChannel, start: Long, end: Long): List<Box> {
        val boxes = mutableListOf<Box>()
        var pos = start
        while (pos + 8L <= end && boxes.size < MAX_BOXES_PER_CONTAINER) {
            val hdr = ChannelReader.readAt(channel, pos, 8)
            if (hdr.size < 8) break
            val size32 = ChannelReader.readUInt32BE(hdr, 0)
            val type = ChannelReader.readAscii(hdr, 4, 4)

            val headerSize: Long
            val totalSize: Long
            when (size32) {
                1L -> {
                    if (pos + 16L > end) break
                    val large = ChannelReader.readInt64BEAt(channel, pos + 8L) ?: break
                    if (large < 16L) break
                    headerSize = 16L
                    totalSize = large
                }
                0L -> {
                    headerSize = 8L
                    totalSize = end - pos
                }
                else -> {
                    if (size32 < 8L) break
                    headerSize = 8L
                    totalSize = size32
                }
            }

            val boxEnd = pos + totalSize
            if (boxEnd > end || boxEnd <= pos) break
            boxes += Box(
                type = type,
                payloadOffset = pos + headerSize,
                payloadSize = totalSize - headerSize,
                endOffset = boxEnd,
            )
            pos = boxEnd
        }
        return boxes
    }

    private fun parseMvhdDurationMs(data: ByteArray): Long {
        if (data.size < 20) return 0L
        val version = data[0].toInt() and 0xFF
        val timeScale: Long
        val duration: Long
        when (version) {
            1 -> {
                if (data.size < 32) return 0L
                timeScale = ChannelReader.readUInt32BE(data, 20)
                duration = ChannelReader.readInt64BE(data, 24)
            }
            0 -> {
                timeScale = ChannelReader.readUInt32BE(data, 12)
                duration = ChannelReader.readUInt32BE(data, 16)
            }
            else -> return 0L
        }
        return TagParsingUtils.samplesToDurationMs(duration, timeScale)
    }

    private data class AlacInfo(
        val bitDepth: Int?,
        val channels: Int?,
        val sampleRate: Int?,
    )

    private fun parseAlacEntry(sampleEntry: ByteArray): AlacInfo {
        val i = findCodecConfigBox(sampleEntry, "alac")
        if (i == null || i + 36 > sampleEntry.size) return AlacInfo(null, null, null)
        // Box header (8B) + FullBox (4B) + ALACSpecificConfig (24B): bitDepth@+17, channels@+21, sampleRate@+32
        return AlacInfo(
            bitDepth = ChannelReader.readUInt8(sampleEntry, i + 17).takeIf { it in 8..32 },
            channels = ChannelReader.readUInt8(sampleEntry, i + 21).takeIf { it in 1..16 },
            sampleRate = ChannelReader.readUInt32BE(sampleEntry, i + 32).toInt().takeIf { it > 0 },
        )
    }

    /** Offset of the codec configuration box that follows the 28-byte audio sample entry fields. */
    private fun findCodecConfigBox(sampleEntry: ByteArray, type: String): Int? {
        var i = 28
        while (i + 8 <= sampleEntry.size) {
            if (ChannelReader.matchesAscii(sampleEntry, i + 4, type)) return i
            val boxSize = ChannelReader.readUInt32BE(sampleEntry, i)
            if (boxSize < 8L || boxSize > sampleEntry.size - i) break
            i += boxSize.toInt()
        }
        return null
    }

    private class Mp4TagBuilder(
        private val options: ReadOptions,
        private val warnings: MutableList<TagWarning>,
    ) {
        private val rawTags = linkedMapOf<String, MutableList<String>>()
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
        private var releaseDate: String? = null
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

        fun consumeItem(channel: FileChannel, item: Box) {
            val children = listBoxes(channel, item.payloadOffset, item.endOffset)
            if (item.type == "----") {
                val nameBox = children.firstOrNull { it.type == "name" } ?: return
                val nameBytes = ChannelReader.readAt(channel, nameBox.payloadOffset + 4L, (nameBox.payloadSize - 4L).toInt().coerceAtLeast(0))
                val key = String(nameBytes, Charsets.UTF_8).trim().uppercase()
                val values = children.filter { it.type == "data" }
                    .mapNotNull { readTextDataBox(channel, it) }
                if (key.isNotEmpty() && values.isNotEmpty()) {
                    consumeFreeform(key, values)
                }
                return
            }

            val dataBoxes = children.filter { it.type == "data" }
            if (dataBoxes.isEmpty()) return

            when (item.type) {
                "covr" -> if (options.readPictures) {
                    for (dataBox in dataBoxes) {
                        if (dataBox.payloadSize <= 8L) continue
                        val imgLen = dataBox.payloadSize - 8L
                        if (imgLen > options.maxPictureBytes.toLong()) {
                            warnings += TagWarning("PICTURE_TOO_LARGE", "MP4 covr skipped ($imgLen bytes exceeds limit)")
                            continue
                        }
                        val header = ChannelReader.readAt(channel, dataBox.payloadOffset, 8)
                        val typeFlag = ChannelReader.readUInt32BE(header, 0).toInt()
                        val declaredMime = when (typeFlag) {
                            13 -> "image/jpeg"
                            14 -> "image/png"
                            27 -> "image/bmp"
                            else -> null
                        }
                        val bytes = ChannelReader.readAt(channel, dataBox.payloadOffset + 8L, imgLen.toInt())
                        val sniffed = ImageSniffer.sniff(bytes, declaredMime)
                        pictures += EmbeddedPicture(
                            mimeType = sniffed.mimeType,
                            pictureType = PictureType.FRONT_COVER,
                            description = null,
                            data = bytes,
                            width = sniffed.width,
                            height = sniffed.height,
                        )
                    }
                }
                "trkn" -> {
                    val bytes = readRawDataPayload(channel, dataBoxes.first()) ?: return
                    if (bytes.size >= 4) {
                        trackNumber = ChannelReader.readUInt16BE(bytes, 2).takeIf { it > 0 }
                    }
                    if (bytes.size >= 6) {
                        trackTotal = ChannelReader.readUInt16BE(bytes, 4).takeIf { it > 0 }
                    }
                }
                "disk" -> {
                    val bytes = readRawDataPayload(channel, dataBoxes.first()) ?: return
                    if (bytes.size >= 4) {
                        discNumber = ChannelReader.readUInt16BE(bytes, 2).takeIf { it > 0 }
                    }
                    if (bytes.size >= 6) {
                        discTotal = ChannelReader.readUInt16BE(bytes, 4).takeIf { it > 0 }
                    }
                }
                "gnre" -> {
                    val bytes = readRawDataPayload(channel, dataBoxes.first()) ?: return
                    if (bytes.size >= 2) {
                        val id3Code = ChannelReader.readUInt16BE(bytes, 0) - 1
                        TagParsingUtils.parseId3v1Genre(id3Code)?.let { genres += it }
                    }
                }
                "cpil" -> {
                    val bytes = readRawDataPayload(channel, dataBoxes.first()) ?: return
                    isCompilation = bytes.isNotEmpty() && bytes[0].toInt() != 0
                }
                "tmpo" -> {
                    val bytes = readRawDataPayload(channel, dataBoxes.first()) ?: return
                    if (bytes.size >= 2) {
                        bpm = ChannelReader.readUInt16BE(bytes, 0).takeIf { it > 0 }
                    }
                }
                "©nam" -> readFirstText(channel, dataBoxes)?.let { title = it; recordRaw(item.type, listOf(it)) }
                "sonm" -> readFirstText(channel, dataBoxes)?.let { sortTitle = it }
                "©alb" -> readFirstText(channel, dataBoxes)?.let { album = it; recordRaw(item.type, listOf(it)) }
                "soal" -> readFirstText(channel, dataBoxes)?.let { sortAlbum = it }
                "©ART" -> {
                    val vals = dataBoxes.mapNotNull { readTextDataBox(channel, it) }
                    recordRaw(item.type, vals)
                    artists += vals
                }
                "aART" -> {
                    val vals = dataBoxes.mapNotNull { readTextDataBox(channel, it) }
                    recordRaw(item.type, vals)
                    albumArtists += vals
                }
                "©wrt" -> {
                    val vals = dataBoxes.mapNotNull { readTextDataBox(channel, it) }
                    recordRaw(item.type, vals)
                    vals.forEach { credits += CreditEntry(it, CreditRole.COMPOSER) }
                }
                "©gen" -> {
                    val vals = dataBoxes.mapNotNull { readTextDataBox(channel, it) }
                    recordRaw(item.type, vals)
                    genres += vals
                }
                "©day" -> readFirstText(channel, dataBoxes)?.let { releaseDate = it; recordRaw(item.type, listOf(it)) }
                "©cmt" -> readFirstText(channel, dataBoxes)?.let { comment = it }
                "©grp" -> readFirstText(channel, dataBoxes)?.let { grouping = it }
                "©lyr" -> if (options.readLyrics) {
                    readFirstText(channel, dataBoxes)?.let { text ->
                        val synced = TagParsingUtils.detectSyncedLyrics(text)
                        lyrics += EmbeddedLyrics(
                            language = "und",
                            description = null,
                            text = text,
                            isSynced = synced,
                            format = if (synced) LyricsFormat.LRC else LyricsFormat.PLAIN,
                        )
                    }
                }
            }
        }

        private fun consumeFreeform(key: String, values: List<String>) {
            recordRaw("----:$key", values)
            val first = values.first()
            when (key) {
                "ARTISTS" -> individualArtists += values
                "ALBUM ARTIST" -> albumArtists += values
                "REPLAYGAIN_TRACK_GAIN" -> rgTrackGain = TagParsingUtils.parseReplayGainDb(first)
                "REPLAYGAIN_TRACK_PEAK" -> rgTrackPeak = TagParsingUtils.parseDoubleSafe(first)
                "REPLAYGAIN_ALBUM_GAIN" -> rgAlbumGain = TagParsingUtils.parseReplayGainDb(first)
                "REPLAYGAIN_ALBUM_PEAK" -> rgAlbumPeak = TagParsingUtils.parseDoubleSafe(first)
                "MUSICBRAINZ TRACK ID" -> mbRecordingId = first
                "MUSICBRAINZ RELEASE TRACK ID" -> mbTrackId = first
                "MUSICBRAINZ ALBUM ID" -> mbReleaseId = first
                "MUSICBRAINZ RELEASE GROUP ID" -> mbReleaseGroupId = first
                "MUSICBRAINZ ARTIST ID" -> mbArtistIds += values
                "MUSICBRAINZ ALBUM ARTIST ID" -> mbAlbumArtistIds += values
                "ORIGINALDATE", "ORIGINALYEAR" -> if (originalDate == null) originalDate = first
                "PRODUCER" -> values.forEach { credits += CreditEntry(it, CreditRole.PRODUCER) }
                "LYRICIST" -> values.forEach { credits += CreditEntry(it, CreditRole.LYRICIST) }
                "ARRANGER" -> values.forEach { credits += CreditEntry(it, CreditRole.ARRANGER) }
                "CONDUCTOR" -> values.forEach { credits += CreditEntry(it, CreditRole.CONDUCTOR) }
                "MIXER" -> values.forEach { credits += CreditEntry(it, CreditRole.MIXER) }
            }
        }

        private fun readRawDataPayload(channel: FileChannel, dataBox: Box): ByteArray? {
            if (dataBox.payloadSize <= 8L) return null
            val len = (dataBox.payloadSize - 8L).toInt()
            return ChannelReader.readAt(channel, dataBox.payloadOffset + 8L, len)
        }

        private fun readTextDataBox(channel: FileChannel, dataBox: Box): String? {
            val bytes = readRawDataPayload(channel, dataBox) ?: return null
            return String(bytes, Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }
        }

        private fun readFirstText(channel: FileChannel, dataBoxes: List<Box>): String? =
            dataBoxes.firstNotNullOfOrNull { readTextDataBox(channel, it) }

        private fun recordRaw(key: String, values: List<String>) {
            if (values.isNotEmpty()) {
                rawTags.getOrPut(key) { mutableListOf() } += values
            }
        }

        fun build(): AudioTagData {
            // ARTISTS lists individual names while the main artist field is often one joined credit; never merge them.
            val creditedArtists = artists.distinct()
            val resolvedArtists = individualArtists.distinct().ifEmpty { creditedArtists }
            val allCredits = buildList {
                resolvedArtists.forEach { add(CreditEntry(it, CreditRole.ARTIST)) }
                albumArtists.distinct().forEach { add(CreditEntry(it, CreditRole.ALBUM_ARTIST)) }
                addAll(credits)
            }.distinct()

            return AudioTagData(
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
                year = TagParsingUtils.extractYear(releaseDate),
                releaseDate = releaseDate,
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
                rawTags = rawTags,
            )
        }
    }
}
