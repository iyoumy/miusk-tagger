package com.youmy.tagger.format

import com.youmy.tagger.AudioCodec
import com.youmy.tagger.AudioFormatReader
import com.youmy.tagger.AudioMetadataResult
import com.youmy.tagger.AudioProperties
import com.youmy.tagger.ContainerFormat
import com.youmy.tagger.ReadOptions
import com.youmy.tagger.TagWarning
import com.youmy.tagger.internal.ChannelReader
import com.youmy.tagger.internal.TagParsingUtils
import com.youmy.tagger.internal.VorbisCommentMapper
import java.io.ByteArrayOutputStream
import java.nio.channels.FileChannel

internal object OggReader : AudioFormatReader {
    override val supportedExtensions: Set<String> =
        ContainerFormat.OGG_VORBIS.extensions + ContainerFormat.OGG_OPUS.extensions

    private const val MAX_HEADER_PACKET_BYTES = 16 * 1024 * 1024
    private const val MAX_HEADER_PAGES = 1024

    override fun matchesMagic(header: ByteArray): Boolean =
        header.size >= 4 && ChannelReader.matchesAscii(header, 0, "OggS")

    override fun read(
        channel: FileChannel,
        fileSize: Long,
        options: ReadOptions,
    ): AudioMetadataResult {
        val warnings = mutableListOf<TagWarning>()
        val packets = mutableListOf<ByteArray>()
        var currentPacket = ByteArrayOutputStream()
        var pos = 0L
        var pagesRead = 0
        var streamSerial: Long? = null
        var packetOversized = false

        // Reassemble the first two logical packets (ID header + comment header).
        while (packets.size < 2 && pos + 27L <= fileSize && pagesRead < MAX_HEADER_PAGES) {
            val pageHeader = ChannelReader.readAt(channel, pos, 27)
            if (pageHeader.size < 27 || !ChannelReader.matchesAscii(pageHeader, 0, "OggS")) break
            pagesRead++

            val serial = ChannelReader.readUInt32LE(pageHeader, 14)
            val segmentCount = ChannelReader.readUInt8(pageHeader, 26)
            val segTable = ChannelReader.readAt(channel, pos + 27L, segmentCount)
            if (segTable.size < segmentCount) break

            val dataPos = pos + 27L + segmentCount.toLong()
            val pageBodyLen = segTable.sumOf { it.toInt() and 0xFF }
            if (streamSerial == null) {
                streamSerial = serial
            } else if (serial != streamSerial) {
                pos = dataPos + pageBodyLen.toLong()
                continue
            }

            val available = (fileSize - dataPos).coerceAtLeast(0L)
            val readLen = minOf(pageBodyLen.toLong(), available).toInt()
            val pageBody = ChannelReader.readAt(channel, dataPos, readLen)
            var bodyOffset = 0
            for (segLenByte in segTable) {
                val segLen = segLenByte.toInt() and 0xFF
                if (segLen > pageBody.size - bodyOffset) break
                if (!packetOversized) {
                    if (segLen <= MAX_HEADER_PACKET_BYTES - currentPacket.size()) {
                        currentPacket.write(pageBody, bodyOffset, segLen)
                    } else {
                        packetOversized = true
                        warnings += TagWarning("OGG_PACKET_TOO_LARGE", "Ogg header packet exceeded $MAX_HEADER_PACKET_BYTES bytes")
                    }
                }
                bodyOffset += segLen
                if (segLen < 255) {
                    if (!packetOversized) {
                        packets += currentPacket.toByteArray()
                    }
                    currentPacket = ByteArrayOutputStream()
                    packetOversized = false
                    if (packets.size >= 2) break
                }
            }
            pos = dataPos + bodyOffset.toLong()
        }

        val idPacket = packets.getOrNull(0)
            ?: throw IllegalArgumentException("Missing Ogg identification header packet")
        val commentPacket = packets.getOrNull(1)

        val isOpus = idPacket.size >= 8 && ChannelReader.matchesAscii(idPacket, 0, "OpusHead")
        val isVorbis = idPacket.size >= 7 &&
            (idPacket[0].toInt() and 0xFF) == 1 &&
            ChannelReader.matchesAscii(idPacket, 1, "vorbis")

        if (!isOpus && !isVorbis) {
            throw IllegalArgumentException("Unsupported Ogg stream codec (expected Vorbis or Opus)")
        }

        val channels: Int?
        val sampleRate: Int?
        val clockRate: Long
        val preSkip: Long
        val nominalBitrateKbps: Int
        val comments: Map<String, List<String>>

        if (isOpus) {
            channels = if (idPacket.size > 9) (idPacket[9].toInt() and 0xFF).takeIf { it > 0 } else null
            preSkip = if (idPacket.size >= 12) ChannelReader.readUInt16LE(idPacket, 10).toLong() else 0L
            val inputRate = if (idPacket.size >= 16) ChannelReader.readUInt32LE(idPacket, 12).toInt() else 48000
            // Opus granule position is always counted in 48 kHz samples regardless of input sample rate.
            sampleRate = if (inputRate > 0) inputRate else 48000
            clockRate = 48_000L
            nominalBitrateKbps = 0
            comments = if (commentPacket != null &&
                commentPacket.size >= 8 &&
                ChannelReader.matchesAscii(commentPacket, 0, "OpusTags")
            ) {
                VorbisCommentMapper.parseCommentBlock(commentPacket, 8, commentPacket.size - 8, warnings)
            } else {
                emptyMap()
            }
        } else {
            channels = if (idPacket.size >= 12) (idPacket[11].toInt() and 0xFF).takeIf { it > 0 } else null
            sampleRate = if (idPacket.size >= 16) ChannelReader.readUInt32LE(idPacket, 12).toInt().takeIf { it > 0 } else null
            clockRate = sampleRate?.toLong() ?: 44_100L
            preSkip = 0L
            val nominal = if (idPacket.size >= 24) ChannelReader.readUInt32LE(idPacket, 20).toInt() else 0
            nominalBitrateKbps = if (nominal > 0) nominal / 1000 else 0
            comments = if (commentPacket != null &&
                commentPacket.size >= 7 &&
                (commentPacket[0].toInt() and 0xFF) == 3 &&
                ChannelReader.matchesAscii(commentPacket, 1, "vorbis")
            ) {
                VorbisCommentMapper.parseCommentBlock(commentPacket, 7, commentPacket.size - 7, warnings)
            } else {
                emptyMap()
            }
        }

        val lastGranule = findLastGranulePosition(channel, fileSize, streamSerial)
        val totalSamples = if (lastGranule != null && lastGranule >= 0L) {
            (lastGranule - preSkip).coerceAtLeast(0L)
        } else {
            0L
        }
        val durationMs = TagParsingUtils.samplesToDurationMs(totalSamples, clockRate)
        val bitrateKbps = if (durationMs > 0L) {
            ((fileSize * 8L) / durationMs).toInt()
        } else {
            nominalBitrateKbps
        }

        val tagData = VorbisCommentMapper.toTagData(
            comments = comments,
            isOpus = isOpus,
            options = options,
            warnings = warnings,
        )

        return AudioMetadataResult(
            properties = AudioProperties(
                durationMs = durationMs,
                bitrateKbps = bitrateKbps.coerceAtLeast(0),
                sampleRate = sampleRate,
                bitDepth = null,
                channels = channels,
                containerFormat = if (isOpus) ContainerFormat.OGG_OPUS else ContainerFormat.OGG_VORBIS,
                codec = if (isOpus) AudioCodec.OPUS else AudioCodec.VORBIS,
                mimeType = if (isOpus) ContainerFormat.OGG_OPUS.defaultMimeType else ContainerFormat.OGG_VORBIS.defaultMimeType,
                isLossless = false,
            ),
            tags = tagData,
            warnings = warnings,
        )
    }

    private fun findLastGranulePosition(
        channel: FileChannel,
        fileSize: Long,
        targetSerial: Long?,
    ): Long? {
        val searchLen = minOf(fileSize, 64L * 1024L).toInt()
        val startOffset = fileSize - searchLen.toLong()
        val tail = ChannelReader.readAt(channel, startOffset, searchLen)
        if (tail.size < 27) return null

        var i = tail.size - 27
        while (i >= 0) {
            if (ChannelReader.matchesAscii(tail, i, "OggS")) {
                val version = tail[i + 4].toInt() and 0xFF
                val serial = ChannelReader.readUInt32LE(tail, i + 14)
                val granule = ChannelReader.readInt64LE(tail, i + 6)
                if (version == 0 && (targetSerial == null || serial == targetSerial) && granule >= 0L) {
                    return granule
                }
            }
            i--
        }
        return null
    }
}
