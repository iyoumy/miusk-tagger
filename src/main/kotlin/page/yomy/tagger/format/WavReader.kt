package page.yomy.tagger.format

import page.yomy.tagger.AudioCodec
import page.yomy.tagger.AudioFormatReader
import page.yomy.tagger.AudioMetadataResult
import page.yomy.tagger.AudioProperties
import page.yomy.tagger.AudioTagData
import page.yomy.tagger.ContainerFormat
import page.yomy.tagger.ReadOptions
import page.yomy.tagger.TagWarning
import page.yomy.tagger.internal.ChannelReader
import page.yomy.tagger.internal.TagParsingUtils
import page.yomy.tagger.internal.TextTags
import java.nio.channels.FileChannel

internal object WavReader : AudioFormatReader {
    private const val MAX_CHUNKS = 10_000
    private const val SIZE_IN_DS64 = 0xFFFFFFFFL

    // RF64 / BW64 are the >4 GB variants that keep the real data size in a 'ds64' chunk.
    private val RIFF_IDS = listOf("RIFF", "RF64", "BW64")

    override val supportedExtensions: Set<String> = ContainerFormat.WAV.extensions

    override fun matchesMagic(header: ByteArray): Boolean =
        header.size >= 12 &&
            RIFF_IDS.any { ChannelReader.matchesAscii(header, 0, it) } &&
            ChannelReader.matchesAscii(header, 8, "WAVE")

    override fun read(
        channel: FileChannel,
        fileSize: Long,
        options: ReadOptions,
    ): AudioMetadataResult {
        val warnings = mutableListOf<TagWarning>()
        val header = ChannelReader.readAt(channel, 0L, 12)
        if (!matchesMagic(header)) {
            throw IllegalArgumentException("Not a valid RIFF/WAVE file")
        }

        var pos = 12L
        var channels: Int? = null
        var sampleRate: Int? = null
        var byteRate = 0L
        var codec = AudioCodec.PCM
        var bitDepth: Int? = null
        var dataSize = 0L
        var ds64DataSize: Long? = null
        var id3Tags: AudioTagData? = null
        val text = TextTags(options, warnings)
        val infoMap = linkedMapOf<String, String>()

        var chunksRead = 0
        while (pos + 8L <= fileSize && chunksRead < MAX_CHUNKS) {
            chunksRead++
            val chHdr = ChannelReader.readAt(channel, pos, 8)
            if (chHdr.size < 8) break
            val chunkId = ChannelReader.readAscii(chHdr, 0, 4)
            val declaredSize = ChannelReader.readUInt32LE(chHdr, 4)
            val chunkSize = if (chunkId == "data" && declaredSize == SIZE_IN_DS64) ds64DataSize ?: declaredSize else declaredSize
            val dataStart = pos + 8L
            val available = fileSize - dataStart
            if (chunkSize > available) {
                // Interrupted downloads and streamed encoders declare more audio than the file holds.
                if (chunkId == "data") {
                    dataSize = available
                    warnings += TagWarning("WAV_DATA_TRUNCATED", "WAV data chunk declares $chunkSize bytes but only $available are present")
                }
                break
            }
            val chunkEnd = dataStart + chunkSize

            when (chunkId) {
                "fmt " -> if (chunkSize >= 16L) {
                    val fmt = ChannelReader.readAt(channel, dataStart, minOf(chunkSize, 26L).toInt())
                    codec = codecOf(fmt)
                    channels = ChannelReader.readUInt16LE(fmt, 2).takeIf { it > 0 }
                    sampleRate = ChannelReader.readUInt32LE(fmt, 4).toInt().takeIf { it > 0 }
                    byteRate = ChannelReader.readUInt32LE(fmt, 8)
                    bitDepth = ChannelReader.readUInt16LE(fmt, 14).takeIf { it > 0 }
                }

                "ds64" -> if (chunkSize >= 16L) {
                    ds64DataSize = ChannelReader.readInt64LE(ChannelReader.readAt(channel, dataStart, 16), 8).takeIf { it > 0L }
                }

                "data" -> dataSize = chunkSize
                "id3 ", "ID3 " -> {
                    val parsed = Id3v2Parser.parseAt(channel, dataStart, chunkSize, options)
                    if (parsed != null) {
                        id3Tags = parsed.tagData
                        warnings += parsed.warnings
                    }
                }

                "LIST" -> if (chunkSize >= 4L) {
                    val listType = ChannelReader.readAt(channel, dataStart, 4)
                    if (ChannelReader.matchesAscii(listType, 0, "INFO")) {
                        parseListInfo(channel, dataStart + 4L, chunkEnd, infoMap, text)
                    }
                }
            }

            // RIFF chunks are word-aligned (padded to even byte boundary).
            pos = chunkEnd + (chunkSize and 1L)
        }

        val durationMs = if (byteRate > 0L && dataSize > 0L) {
            (dataSize * 1000L) / byteRate
        } else {
            0L
        }
        val bitrateKbps = if (byteRate > 0L) ((byteRate * 8L) / 1000L).toInt() else 0

        val id3 = id3Tags ?: AudioTagData()
        id3.customTags.forEach { (key, values) -> text.field(key, values) }
        id3.rawTags.forEach { (key, values) -> text.raw(key, values) }
        val base = text.applyTo(id3)
        val (infoTrack, infoTrackTotal) = TagParsingUtils.parseFraction(infoMap["ITRK"] ?: infoMap["IPRT"])
        val tags = base.copy(
            title = base.title ?: infoMap["INAM"],
            artists = base.artists.ifEmpty { listOfNotNull(infoMap["IART"]) },
            album = base.album ?: infoMap["IPRD"],
            genres = base.genres.ifEmpty { listOfNotNull(infoMap["IGNR"]) },
            releaseDate = base.releaseDate ?: infoMap["ICRD"],
            year = base.year ?: TagParsingUtils.extractYear(infoMap["ICRD"]),
            comment = base.comment ?: infoMap["ICMT"],
            trackNumber = base.trackNumber ?: infoTrack?.takeIf { it > 0 },
            trackTotal = base.trackTotal ?: infoTrackTotal,
        )

        return AudioMetadataResult(
            properties = AudioProperties(
                durationMs = durationMs.coerceAtLeast(0L),
                bitrateKbps = bitrateKbps.coerceAtLeast(0),
                sampleRate = sampleRate,
                bitDepth = bitDepth,
                channels = channels,
                containerFormat = ContainerFormat.WAV,
                codec = codec,
                mimeType = ContainerFormat.WAV.defaultMimeType,
            ),
            tags = tags,
            warnings = warnings,
        )
    }

    private fun codecOf(fmt: ByteArray): AudioCodec {
        val tag = ChannelReader.readUInt16LE(fmt, 0)
        // WAVE_FORMAT_EXTENSIBLE keeps the real format tag at the start of its SubFormat GUID.
        val format = if (tag == 0xFFFE && fmt.size >= 26) ChannelReader.readUInt16LE(fmt, 24) else tag
        return when (format) {
            0x0001, 0x0003 -> AudioCodec.PCM // integer and IEEE float
            0x0055 -> AudioCodec.MP3
            else -> AudioCodec.UNKNOWN
        }
    }

    private fun parseListInfo(
        channel: FileChannel,
        start: Long,
        end: Long,
        out: MutableMap<String, String>,
        text: TextTags,
    ) {
        var pos = start
        var itemsRead = 0
        while (pos + 8L <= end && itemsRead < MAX_CHUNKS) {
            itemsRead++
            val hdr = ChannelReader.readAt(channel, pos, 8)
            if (hdr.size < 8) break
            val key = ChannelReader.readAscii(hdr, 0, 4)
            val size = ChannelReader.readUInt32LE(hdr, 4)
            val valueStart = pos + 8L
            val valueEnd = valueStart + size
            if (size < 0L || valueEnd > end) break
            if (size in 1L..65536L) {
                val bytes = ChannelReader.readAt(channel, valueStart, size.toInt())
                val decoded = TagParsingUtils.decodeText(bytes, charset = Charsets.UTF_8).trim()
                if (decoded.isNotEmpty()) {
                    val values = listOf(decoded)
                    text.raw(key, values)
                    when (key) {
                        "INAM", "IART", "IPRD", "IGNR", "ICRD", "ICMT", "ITRK", "IPRT" -> out[key] = decoded
                        else -> text.native(key, values)
                    }
                }
            }
            pos = valueEnd + (size and 1L)
        }
    }
}
