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
import java.nio.channels.FileChannel

/** Raw AAC in ADTS framing (`.aac`), optionally preceded by an ID3v2 tag. */
internal object AdtsReader : AudioFormatReader {
    override val supportedExtensions: Set<String> = ContainerFormat.ADTS.extensions

    private const val HEADER_BYTES = 7
    private const val SAMPLES_PER_BLOCK = 1024
    private const val BUFFER_BYTES = 64 * 1024

    private val SAMPLE_RATES = intArrayOf(
        96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350,
    )

    private data class AdtsFrame(
        val sampleRate: Int,
        val channels: Int?,
        val length: Int,
        val samples: Int,
    )

    override fun matchesMagic(header: ByteArray): Boolean = parseFrameHeader(header, 0) != null

    override fun read(
        channel: FileChannel,
        fileSize: Long,
        options: ReadOptions,
    ): AudioMetadataResult {
        val id3v2 = Id3v2Parser.parseAt(channel, 0L, fileSize, options)
        val warnings = id3v2?.warnings.orEmpty().toMutableList()
        val audioStart = id3v2?.totalSize ?: 0L

        val firstFrame = parseFrameHeader(ChannelReader.readAt(channel, audioStart, HEADER_BYTES), 0)
            ?: throw IllegalArgumentException("Not a valid ADTS stream")

        // ADTS stores no total length, so every frame header is walked to get an exact duration.
        var pos = audioStart
        var totalSamples = 0L
        var buffer = ByteArray(0)
        var bufferStart = 0L
        while (pos + HEADER_BYTES <= fileSize) {
            if (pos + HEADER_BYTES > bufferStart + buffer.size) {
                buffer = ChannelReader.readAt(channel, pos, BUFFER_BYTES)
                bufferStart = pos
            }
            val frame = parseFrameHeader(buffer, (pos - bufferStart).toInt()) ?: break
            totalSamples += frame.samples
            pos += frame.length
        }

        val audioEnd = minOf(pos, fileSize)
        if (audioEnd < fileSize && !ChannelReader.matchesAscii(ChannelReader.readAt(channel, audioEnd, 3), 0, "TAG")) {
            warnings += TagWarning("ADTS_SYNC_LOST", "ADTS frame sync lost at offset $audioEnd of $fileSize")
        }

        val durationMs = TagParsingUtils.samplesToDurationMs(totalSamples, firstFrame.sampleRate.toLong())
        return AudioMetadataResult(
            properties = AudioProperties(
                durationMs = durationMs,
                bitrateKbps = if (durationMs > 0L) ((audioEnd - audioStart) * 8L / durationMs).toInt() else 0,
                sampleRate = firstFrame.sampleRate,
                channels = firstFrame.channels,
                containerFormat = ContainerFormat.ADTS,
                codec = AudioCodec.AAC,
            ),
            tags = id3v2?.tagData ?: AudioTagData(),
            warnings = warnings,
        )
    }

    private fun parseFrameHeader(data: ByteArray, offset: Int): AdtsFrame? {
        if (offset + HEADER_BYTES > data.size) return null
        val b1 = ChannelReader.readUInt8(data, offset + 1)
        // 12-bit sync word followed by layer bits that are always 00 (MPEG audio layers never use 00).
        if (ChannelReader.readUInt8(data, offset) != 0xFF || (b1 and 0xF6) != 0xF0) return null

        val b2 = ChannelReader.readUInt8(data, offset + 2)
        val b3 = ChannelReader.readUInt8(data, offset + 3)
        val sampleRate = SAMPLE_RATES.getOrNull((b2 shr 2) and 0x0F) ?: return null
        val length = ((b3 and 0x03) shl 11) or (ChannelReader.readUInt16BE(data, offset + 4) shr 5)
        if (length <= HEADER_BYTES) return null

        val channelConfig = ((b2 and 0x01) shl 2) or (b3 shr 6)
        return AdtsFrame(
            sampleRate = sampleRate,
            channels = when (channelConfig) {
                0 -> null // layout is described inside the AAC payload
                7 -> 8
                else -> channelConfig
            },
            length = length,
            samples = ((ChannelReader.readUInt8(data, offset + 6) and 0x03) + 1) * SAMPLES_PER_BLOCK,
        )
    }
}
