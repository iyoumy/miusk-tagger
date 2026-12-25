package com.youmy.tagger.format

import com.youmy.tagger.AudioCodec
import com.youmy.tagger.AudioFormatReader
import com.youmy.tagger.AudioMetadataResult
import com.youmy.tagger.AudioProperties
import com.youmy.tagger.AudioTagData
import com.youmy.tagger.ContainerFormat
import com.youmy.tagger.ReadOptions
import com.youmy.tagger.TagWarning
import com.youmy.tagger.internal.ChannelReader
import com.youmy.tagger.internal.TagParsingUtils
import java.nio.channels.FileChannel

internal object DsfReader : AudioFormatReader {
    override val supportedExtensions: Set<String> = ContainerFormat.DSF.extensions

    override fun matchesMagic(header: ByteArray): Boolean =
        header.size >= 4 && ChannelReader.matchesAscii(header, 0, "DSD ")

    override fun read(
        channel: FileChannel,
        fileSize: Long,
        options: ReadOptions,
    ): AudioMetadataResult {
        val warnings = mutableListOf<TagWarning>()
        val dsdChunk = ChannelReader.readAt(channel, 0L, 28)
        if (dsdChunk.size < 28 || !ChannelReader.matchesAscii(dsdChunk, 0, "DSD ")) {
            throw IllegalArgumentException("Not a valid DSF file")
        }

        val dsdChunkSize = ChannelReader.readInt64LE(dsdChunk, 4)
        val metadataOffset = ChannelReader.readInt64LE(dsdChunk, 20)

        var channels: Int? = null
        var sampleRate: Int? = null
        var bitDepth: Int? = null
        var sampleCount = 0L

        if (dsdChunkSize >= 28L && fileSize >= 52L && dsdChunkSize <= fileSize - 52L) {
            val fmt = ChannelReader.readAt(channel, dsdChunkSize, 52)
            if (fmt.size >= 52 && ChannelReader.matchesAscii(fmt, 0, "fmt ")) {
                channels = ChannelReader.readUInt32LE(fmt, 24).toInt().takeIf { it > 0 }
                sampleRate = ChannelReader.readUInt32LE(fmt, 28).toInt().takeIf { it > 0 }
                // The "bits per sample" field (1 or 8) only encodes bit order; DSD itself is always 1-bit.
                bitDepth = 1
                sampleCount = ChannelReader.readInt64LE(fmt, 36)
            }
        }

        val durationMs = if (sampleRate != null) {
            TagParsingUtils.samplesToDurationMs(sampleCount, sampleRate.toLong())
        } else {
            0L
        }
        val bitrateKbps = if (sampleRate != null && channels != null && bitDepth != null) {
            ((sampleRate.toLong() * channels.toLong() * bitDepth.toLong()) / 1000L).toInt()
        } else if (durationMs > 0L) {
            ((fileSize * 8L) / durationMs).toInt()
        } else {
            0
        }

        var tags = AudioTagData()
        if (metadataOffset in 1..<fileSize) {
            val parsed = Id3v2Parser.parseAt(channel, metadataOffset, fileSize - metadataOffset, options)
            if (parsed != null) {
                tags = parsed.tagData
                warnings += parsed.warnings
            }
        }

        return AudioMetadataResult(
            properties = AudioProperties(
                durationMs = durationMs.coerceAtLeast(0L),
                bitrateKbps = bitrateKbps.coerceAtLeast(0),
                sampleRate = sampleRate,
                bitDepth = bitDepth,
                channels = channels,
                containerFormat = ContainerFormat.DSF,
                codec = AudioCodec.DSD,
                mimeType = ContainerFormat.DSF.defaultMimeType,
                isLossless = true,
            ),
            tags = tags,
            warnings = warnings,
        )
    }
}
