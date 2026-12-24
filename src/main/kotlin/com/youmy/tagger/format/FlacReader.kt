package com.youmy.tagger.format

import com.youmy.tagger.AudioCodec
import com.youmy.tagger.AudioFormatReader
import com.youmy.tagger.AudioMetadataResult
import com.youmy.tagger.AudioProperties
import com.youmy.tagger.ContainerFormat
import com.youmy.tagger.EmbeddedPicture
import com.youmy.tagger.ReadOptions
import com.youmy.tagger.TagWarning
import com.youmy.tagger.internal.ChannelReader
import com.youmy.tagger.internal.FlacPictureBlockParser
import com.youmy.tagger.internal.TagParsingUtils
import com.youmy.tagger.internal.VorbisCommentMapper
import java.nio.channels.FileChannel

internal object FlacReader : AudioFormatReader {
    override val supportedExtensions: Set<String> = ContainerFormat.FLAC.extensions

    private const val BLOCK_STREAMINFO = 0
    private const val BLOCK_VORBIS_COMMENT = 4
    private const val BLOCK_PICTURE = 6
    private const val MAX_VORBIS_BLOCK_BYTES = 16 * 1024 * 1024
    private const val MAX_METADATA_BLOCKS = 4_096

    override fun matchesMagic(header: ByteArray): Boolean =
        header.size >= 4 && ChannelReader.matchesAscii(header, 0, "fLaC")

    override fun read(
        channel: FileChannel,
        fileSize: Long,
        options: ReadOptions,
    ): AudioMetadataResult {
        val warnings = mutableListOf<TagWarning>()
        var pos = 0L

        // Skip rare leading ID3v2 tag prepended to FLAC files.
        val probe = ChannelReader.readAt(channel, 0L, 10)
        if (Id3v2Parser.hasHeader(probe)) {
            pos = Id3v2Parser.totalTagSize(probe)
        }

        val magic = ChannelReader.readAt(channel, pos, 4)
        if (!ChannelReader.matchesAscii(magic, 0, "fLaC")) {
            throw IllegalArgumentException("Not a valid FLAC stream")
        }
        pos += 4L

        var sampleRate: Int? = null
        var channels: Int? = null
        var bitDepth: Int? = null
        var totalSamples = 0L
        val comments = linkedMapOf<String, MutableList<String>>()
        val pictures = mutableListOf<EmbeddedPicture>()
        var metadataEnd = pos
        var blocksRead = 0

        while (pos + 4L <= fileSize) {
            if (++blocksRead > MAX_METADATA_BLOCKS) {
                warnings += TagWarning("FLAC_TOO_MANY_BLOCKS", "FLAC metadata block count exceeded $MAX_METADATA_BLOCKS")
                break
            }
            val hdr = ChannelReader.readAt(channel, pos, 4)
            if (hdr.size < 4) break
            val isLast = (hdr[0].toInt() and 0x80) != 0
            val blockType = hdr[0].toInt() and 0x7F
            val blockLen = ChannelReader.readUInt24BE(hdr, 1)
            pos += 4L
            if (blockLen < 0 || pos + blockLen.toLong() > fileSize) {
                warnings += TagWarning("FLAC_BLOCK_TRUNCATED", "FLAC block type=$blockType exceeds file size")
                break
            }

            when (blockType) {
                BLOCK_STREAMINFO -> if (blockLen >= 18) {
                    val data = ChannelReader.readAt(channel, pos, 18)
                    val sr = ((data[10].toInt() and 0xFF) shl 12) or
                        ((data[11].toInt() and 0xFF) shl 4) or
                        ((data[12].toInt() and 0xF0) shr 4)
                    val ch = ((data[12].toInt() and 0x0E) shr 1) + 1
                    val bps = (((data[12].toInt() and 0x01) shl 4) or
                        ((data[13].toInt() and 0xF0) shr 4)) + 1
                    val samples = ((data[13].toLong() and 0x0FL) shl 32) or
                        ChannelReader.readUInt32BE(data, 14)

                    sampleRate = sr.takeIf { it > 0 }
                    channels = ch.takeIf { it > 0 }
                    bitDepth = bps.takeIf { it > 0 }
                    totalSamples = samples
                }
                BLOCK_VORBIS_COMMENT -> {
                    if (blockLen <= MAX_VORBIS_BLOCK_BYTES) {
                        val data = ChannelReader.readAt(channel, pos, blockLen)
                        val parsed = VorbisCommentMapper.parseCommentBlock(data, 0, data.size, warnings)
                        parsed.forEach { (k, v) -> comments.getOrPut(k) { mutableListOf() } += v }
                    } else {
                        warnings += TagWarning("FLAC_COMMENT_TOO_LARGE", "FLAC Vorbis comment block skipped ($blockLen bytes)")
                    }
                }
                BLOCK_PICTURE -> if (options.readPictures) {
                    // Add generous headroom for header strings above maxPictureBytes.
                    val cap = options.maxPictureBytes.toLong() + 64L * 1024L
                    if (blockLen.toLong() <= cap) {
                        val data = ChannelReader.readAt(channel, pos, blockLen)
                        FlacPictureBlockParser.parse(data, options, warnings)?.let { pictures += it }
                    } else {
                        warnings += TagWarning("PICTURE_TOO_LARGE", "FLAC picture block skipped ($blockLen bytes exceeds limit)")
                    }
                }
            }

            pos += blockLen.toLong()
            metadataEnd = pos
            if (isLast) break
        }

        val durationMs = if (sampleRate != null) {
            TagParsingUtils.samplesToDurationMs(totalSamples, sampleRate.toLong())
        } else {
            0L
        }
        val audioBytes = (fileSize - metadataEnd).coerceAtLeast(0L)
        val bitrateKbps = if (durationMs > 0L) {
            ((audioBytes * 8L) / durationMs).toInt()
        } else {
            0
        }

        val tagData = VorbisCommentMapper.toTagData(
            comments = comments,
            extraPictures = pictures,
            isOpus = false,
            options = options,
            warnings = warnings,
        )

        return AudioMetadataResult(
            properties = AudioProperties(
                durationMs = durationMs,
                bitrateKbps = bitrateKbps,
                sampleRate = sampleRate,
                bitDepth = bitDepth,
                channels = channels,
                containerFormat = ContainerFormat.FLAC,
                codec = AudioCodec.FLAC,
                mimeType = ContainerFormat.FLAC.defaultMimeType,
                isLossless = true,
            ),
            tags = tagData,
            warnings = warnings,
        )
    }
}
