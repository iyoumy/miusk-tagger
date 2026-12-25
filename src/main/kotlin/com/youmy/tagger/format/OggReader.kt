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
import com.youmy.tagger.internal.FlacStreamInfo
import com.youmy.tagger.internal.TagParsingUtils
import com.youmy.tagger.internal.VorbisCommentMapper
import java.io.ByteArrayOutputStream
import java.nio.channels.FileChannel

internal object OggReader : AudioFormatReader {
    override val supportedExtensions: Set<String> =
        ContainerFormat.OGG_VORBIS.extensions + ContainerFormat.OGG_OPUS.extensions + ContainerFormat.OGG_FLAC.extensions

    private const val MAX_HEADER_PACKET_BYTES = 16 * 1024 * 1024
    private const val MAX_HEADER_PAGES = 1024

    // Ogg FLAC ID packet: 0x7F "FLAC" + version(2) + header count(2) + "fLaC" + block header(4) + STREAMINFO(34).
    private const val FLAC_ID_PACKET_BYTES = 51
    private const val FLAC_STREAMINFO_OFFSET = 17
    private const val FLAC_BLOCK_VORBIS_COMMENT = 4
    private const val FLAC_BLOCK_PICTURE = 6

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

        // Reassemble the logical header packets (ID + comment, or all FLAC metadata blocks).
        while (!hasAllHeaders(packets) && pos + 27L <= fileSize && pagesRead < MAX_HEADER_PAGES) {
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
                    if (hasAllHeaders(packets)) break
                }
            }
            pos = dataPos + bodyOffset.toLong()
        }

        val idPacket = packets.getOrNull(0)
            ?: throw IllegalArgumentException("Missing Ogg identification header packet")
        val commentPacket = packets.getOrNull(1)

        val isOpus = idPacket.size >= 8 && ChannelReader.matchesAscii(idPacket, 0, "OpusHead")
        val isFlac = isFlacIdPacket(idPacket)
        val isVorbis = idPacket.size >= 7 &&
            (idPacket[0].toInt() and 0xFF) == 1 &&
            ChannelReader.matchesAscii(idPacket, 1, "vorbis")

        val channels: Int?
        val sampleRate: Int?
        var bitDepth: Int? = null
        val clockRate: Long
        var preSkip = 0L
        var declaredSamples = 0L
        var nominalBitrateKbps = 0
        var comments: Map<String, List<String>> = emptyMap()
        val pictures = mutableListOf<EmbeddedPicture>()
        val containerFormat: ContainerFormat
        val codec: AudioCodec

        when {
            isOpus -> {
                containerFormat = ContainerFormat.OGG_OPUS
                codec = AudioCodec.OPUS
                channels = if (idPacket.size > 9) (idPacket[9].toInt() and 0xFF).takeIf { it > 0 } else null
                preSkip = if (idPacket.size >= 12) ChannelReader.readUInt16LE(idPacket, 10).toLong() else 0L
                val inputRate = if (idPacket.size >= 16) ChannelReader.readUInt32LE(idPacket, 12).toInt() else 48000
                // Opus granule position is always counted in 48 kHz samples regardless of input sample rate.
                sampleRate = if (inputRate > 0) inputRate else 48000
                clockRate = 48_000L
                if (commentPacket != null && ChannelReader.matchesAscii(commentPacket, 0, "OpusTags")) {
                    comments = VorbisCommentMapper.parseCommentBlock(commentPacket, 8, commentPacket.size - 8, warnings)
                }
            }
            isVorbis -> {
                containerFormat = ContainerFormat.OGG_VORBIS
                codec = AudioCodec.VORBIS
                channels = if (idPacket.size >= 12) (idPacket[11].toInt() and 0xFF).takeIf { it > 0 } else null
                sampleRate = if (idPacket.size >= 16) ChannelReader.readUInt32LE(idPacket, 12).toInt().takeIf { it > 0 } else null
                clockRate = sampleRate?.toLong() ?: 44_100L
                val nominal = if (idPacket.size >= 24) ChannelReader.readUInt32LE(idPacket, 20).toInt() else 0
                nominalBitrateKbps = if (nominal > 0) nominal / 1000 else 0
                if (commentPacket != null &&
                    commentPacket.size >= 7 &&
                    (commentPacket[0].toInt() and 0xFF) == 3 &&
                    ChannelReader.matchesAscii(commentPacket, 1, "vorbis")
                ) {
                    comments = VorbisCommentMapper.parseCommentBlock(commentPacket, 7, commentPacket.size - 7, warnings)
                }
            }
            isFlac -> {
                containerFormat = ContainerFormat.OGG_FLAC
                codec = AudioCodec.FLAC
                val info = FlacStreamInfo.parse(idPacket, FLAC_STREAMINFO_OFFSET)
                channels = info?.channels
                sampleRate = info?.sampleRate
                bitDepth = info?.bitDepth
                declaredSamples = info?.totalSamples ?: 0L
                clockRate = sampleRate?.toLong() ?: 0L
                // Every following header packet is one native FLAC metadata block, 4-byte block header included.
                for (packet in packets.drop(1)) {
                    if (packet.size < 4) continue
                    when (packet[0].toInt() and 0x7F) {
                        FLAC_BLOCK_VORBIS_COMMENT -> if (comments.isEmpty()) {
                            comments = VorbisCommentMapper.parseCommentBlock(packet, 4, packet.size - 4, warnings)
                        }
                        FLAC_BLOCK_PICTURE -> if (options.readPictures) {
                            FlacPictureBlockParser.parse(packet.copyOfRange(4, packet.size), options, warnings)
                                ?.let { pictures += it }
                        }
                    }
                }
            }
            else -> throw IllegalArgumentException("Unsupported Ogg stream codec (expected Vorbis, Opus or FLAC)")
        }

        val lastGranule = findLastGranulePosition(channel, fileSize, streamSerial)
        val totalSamples = if (declaredSamples > 0L) {
            declaredSamples
        } else if (lastGranule != null && lastGranule >= 0L) {
            (lastGranule - preSkip).coerceAtLeast(0L)
        } else {
            0L
        }
        val durationMs = TagParsingUtils.samplesToDurationMs(totalSamples, clockRate)
        val bitrateKbps = if (durationMs > 0L) {
            // Header packets carry the cover art, so only the bytes behind them count as audio.
            ((fileSize - pos).coerceAtLeast(0L) * 8L / durationMs).toInt()
        } else {
            nominalBitrateKbps
        }

        val tagData = VorbisCommentMapper.toTagData(
            comments = comments,
            extraPictures = pictures,
            isOpus = isOpus,
            options = options,
            warnings = warnings,
        )

        return AudioMetadataResult(
            properties = AudioProperties(
                durationMs = durationMs,
                bitrateKbps = bitrateKbps.coerceAtLeast(0),
                sampleRate = sampleRate,
                bitDepth = bitDepth,
                channels = channels,
                containerFormat = containerFormat,
                codec = codec,
            ),
            tags = tagData,
            warnings = warnings,
        )
    }

    private fun isFlacIdPacket(packet: ByteArray): Boolean =
        packet.size >= FLAC_ID_PACKET_BYTES &&
            (packet[0].toInt() and 0xFF) == 0x7F &&
            ChannelReader.matchesAscii(packet, 1, "FLAC") &&
            ChannelReader.matchesAscii(packet, 9, "fLaC")

    private fun hasAllHeaders(packets: List<ByteArray>): Boolean {
        if (packets.size < 2) return false
        if (!isFlacIdPacket(packets[0])) return true
        // The high bit marks the last metadata block; it is also set on audio frames (0xFF sync), so this always ends.
        val last = packets.last()
        return last.isNotEmpty() && (last[0].toInt() and 0x80) != 0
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
