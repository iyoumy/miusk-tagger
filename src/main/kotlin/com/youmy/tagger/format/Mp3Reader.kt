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
import com.youmy.tagger.internal.CharsetDetector
import com.youmy.tagger.internal.TagParsingUtils
import java.nio.channels.FileChannel

internal object Mp3Reader : AudioFormatReader {
    override val supportedExtensions: Set<String> = ContainerFormat.MP3.extensions

    private val BITRATES_V1_L1 = intArrayOf(0, 32, 64, 96, 128, 160, 192, 224, 256, 288, 320, 352, 384, 416, 448, 0)
    private val BITRATES_V1_L2 = intArrayOf(0, 32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384, 0)
    private val BITRATES_V1_L3 = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0)
    private val BITRATES_V2_L1 = intArrayOf(0, 32, 48, 56, 64, 80, 96, 112, 128, 144, 160, 176, 192, 224, 256, 0)
    private val BITRATES_V2_L23 = intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0)

    private val SAMPLE_RATES_V1 = intArrayOf(44100, 48000, 32000, 0)
    private val SAMPLE_RATES_V2 = intArrayOf(22050, 24000, 16000, 0)
    private val SAMPLE_RATES_V25 = intArrayOf(11025, 12000, 8000, 0)

    override fun matchesMagic(header: ByteArray): Boolean {
        if (Id3v2Parser.hasHeader(header)) return true
        return header.size >= 4 && parseMpegFrameHeader(header, 0) != null
    }

    override fun read(
        channel: FileChannel,
        fileSize: Long,
        options: ReadOptions,
    ): AudioMetadataResult {
        val warnings = mutableListOf<TagWarning>()
        val id3v2 = Id3v2Parser.parseAt(channel, 0L, fileSize, options)
        val audioStart = id3v2?.totalSize ?: 0L
        id3v2?.warnings?.let { warnings += it }

        var audioEnd = fileSize
        var tags = id3v2?.tagData ?: AudioTagData()

        // ID3v1 / ID3v1.1 sits in the final 128 bytes.
        if (fileSize - audioStart >= 128L) {
            val tail = ChannelReader.readAt(channel, fileSize - 128L, 128)
            if (tail.size == 128 && ChannelReader.matchesAscii(tail, 0, "TAG")) {
                audioEnd = fileSize - 128L
                tags = mergeId3v1Fallback(tags, tail, options, warnings)
            }
        }

        val properties = readAudioProperties(channel, audioStart, audioEnd)
        return AudioMetadataResult(properties = properties, tags = tags, warnings = warnings)
    }

    private fun mergeId3v1Fallback(
        base: AudioTagData,
        tail: ByteArray,
        options: ReadOptions,
        warnings: MutableList<TagWarning>,
    ): AudioTagData {
        var usedCharset: String? = null
        fun decodeField(offset: Int, length: Int): String? {
            val decoded = CharsetDetector.decodeLatin1Smart(tail, offset, length, options.fallbackCharsets)
            if (decoded.usedFallbackCharset != null && usedCharset == null) {
                usedCharset = decoded.usedFallbackCharset
            }
            return decoded.text.trim().takeIf { it.isNotEmpty() }
        }

        val v1Title = decodeField(3, 30)
        val v1Artist = decodeField(33, 30)
        val v1Album = decodeField(63, 30)
        val v1Year = decodeField(93, 4)
        val isV11 = tail[125].toInt() == 0 && tail[126].toInt() != 0
        val v1Comment = decodeField(97, if (isV11) 28 else 30)
        val v1Track = if (isV11) (tail[126].toInt() and 0xFF) else null
        val v1Genre = TagParsingUtils.parseId3v1Genre(tail[127].toInt() and 0xFF)

        if (usedCharset != null && base.title == null && v1Title != null) {
            warnings += TagWarning("ENCODING_FALLBACK", "Decoded ID3v1 text using fallback charset $usedCharset")
        }

        return base.copy(
            title = base.title ?: v1Title,
            artists = base.artists.ifEmpty { listOfNotNull(v1Artist) },
            album = base.album ?: v1Album,
            year = base.year ?: TagParsingUtils.extractYear(v1Year),
            releaseDate = base.releaseDate ?: v1Year,
            comment = base.comment ?: v1Comment,
            trackNumber = base.trackNumber ?: v1Track,
            genres = base.genres.ifEmpty { listOfNotNull(v1Genre) },
        )
    }

    private fun readAudioProperties(
        channel: FileChannel,
        audioStart: Long,
        audioEnd: Long,
    ): AudioProperties {
        val audioBytes = (audioEnd - audioStart).coerceAtLeast(0L)
        if (audioBytes < 4L) {
            return AudioProperties(
                durationMs = 0L,
                bitrateKbps = 0,
                containerFormat = ContainerFormat.MP3,
                codec = AudioCodec.MP3,
                isLossless = false,
            )
        }

        val searchLen = minOf(audioBytes, 64L * 1024L).toInt()
        val window = ChannelReader.readAt(channel, audioStart, searchLen)
        val frameIdx = findFirstFrame(window)
            ?: return AudioProperties(
                durationMs = 0L,
                bitrateKbps = 0,
                containerFormat = ContainerFormat.MP3,
                codec = AudioCodec.MP3,
                isLossless = false,
            )

        val frame = parseMpegFrameHeader(window, frameIdx)!!
        val vbrInfo = parseXingOrVbri(window, frameIdx, frame)

        val durationMs: Long
        val bitrateKbps: Int
        if (vbrInfo != null && vbrInfo.totalFrames > 0L && frame.sampleRate > 0) {
            val totalSamples = vbrInfo.totalFrames * frame.samplesPerFrame.toLong()
            durationMs = (totalSamples * 1000L) / frame.sampleRate.toLong()
            val streamBytes = if (vbrInfo.totalBytes > 0L) vbrInfo.totalBytes else audioBytes - frameIdx
            bitrateKbps = if (durationMs > 0L) ((streamBytes * 8L) / durationMs).toInt() else frame.bitrateKbps
        } else {
            bitrateKbps = frame.bitrateKbps
            val streamBytes = (audioBytes - frameIdx).coerceAtLeast(0L)
            durationMs = if (bitrateKbps > 0) (streamBytes * 8L) / bitrateKbps.toLong() else 0L
        }

        return AudioProperties(
            durationMs = durationMs.coerceAtLeast(0L),
            bitrateKbps = bitrateKbps.coerceAtLeast(0),
            sampleRate = frame.sampleRate,
            bitDepth = null,
            channels = frame.channels,
            containerFormat = ContainerFormat.MP3,
            codec = AudioCodec.MP3,
            mimeType = ContainerFormat.MP3.defaultMimeType,
            isLossless = false,
        )
    }

    private data class MpegFrame(
        val versionBits: Int,
        val layerBits: Int,
        val bitrateKbps: Int,
        val sampleRate: Int,
        val channels: Int,
        val samplesPerFrame: Int,
        val frameSize: Int,
        val isMono: Boolean,
    )

    private data class VbrInfo(
        val totalFrames: Long,
        val totalBytes: Long,
    )

    private fun findFirstFrame(window: ByteArray): Int? {
        var i = 0
        while (i + 4 <= window.size) {
            val candidate = parseMpegFrameHeader(window, i)
            if (candidate != null) {
                val next = i + candidate.frameSize
                // Confirm with a second consecutive frame when possible to avoid false sync hits.
                if (next + 4 > window.size || parseMpegFrameHeader(window, next) != null) {
                    return i
                }
            }
            i++
        }
        return null
    }

    private fun parseMpegFrameHeader(data: ByteArray, offset: Int): MpegFrame? {
        if (offset + 4 > data.size) return null
        val b0 = data[offset].toInt() and 0xFF
        val b1 = data[offset + 1].toInt() and 0xFF
        val b2 = data[offset + 2].toInt() and 0xFF
        val b3 = data[offset + 3].toInt() and 0xFF

        if (b0 != 0xFF || (b1 and 0xE0) != 0xE0) return null

        val versionBits = (b1 shr 3) and 0x03 // 3=V1, 2=V2, 0=V2.5, 1=reserved
        val layerBits = (b1 shr 1) and 0x03   // 3=L1, 2=L2, 1=L3, 0=reserved
        val bitrateIdx = (b2 shr 4) and 0x0F
        val sampleRateIdx = (b2 shr 2) and 0x03
        val padding = (b2 shr 1) and 0x01
        val channelMode = (b3 shr 6) and 0x03

        if (versionBits == 1 || layerBits == 0) return null
        if (bitrateIdx == 0 || bitrateIdx == 15 || sampleRateIdx == 3) return null

        val isV1 = versionBits == 3
        val sampleRate = when (versionBits) {
            3 -> SAMPLE_RATES_V1[sampleRateIdx]
            2 -> SAMPLE_RATES_V2[sampleRateIdx]
            else -> SAMPLE_RATES_V25[sampleRateIdx]
        }
        if (sampleRate <= 0) return null

        val bitrateKbps = when {
            isV1 && layerBits == 3 -> BITRATES_V1_L1[bitrateIdx]
            isV1 && layerBits == 2 -> BITRATES_V1_L2[bitrateIdx]
            isV1 && layerBits == 1 -> BITRATES_V1_L3[bitrateIdx]
            !isV1 && layerBits == 3 -> BITRATES_V2_L1[bitrateIdx]
            else -> BITRATES_V2_L23[bitrateIdx]
        }
        if (bitrateKbps <= 0) return null

        val samplesPerFrame = when (layerBits) {
            3 -> 384
            2 -> 1152
            else -> if (isV1) 1152 else 576
        }

        val frameSize = when (layerBits) {
            3 -> (12 * bitrateKbps * 1000 / sampleRate + padding) * 4
            2 -> 144 * bitrateKbps * 1000 / sampleRate + padding
            else -> {
                val coeff = if (isV1) 144 else 72
                coeff * bitrateKbps * 1000 / sampleRate + padding
            }
        }
        if (frameSize < 4) return null

        val isMono = channelMode == 3
        return MpegFrame(
            versionBits = versionBits,
            layerBits = layerBits,
            bitrateKbps = bitrateKbps,
            sampleRate = sampleRate,
            channels = if (isMono) 1 else 2,
            samplesPerFrame = samplesPerFrame,
            frameSize = frameSize,
            isMono = isMono,
        )
    }

    private fun parseXingOrVbri(window: ByteArray, frameOffset: Int, frame: MpegFrame): VbrInfo? {
        val sideInfoSize = when {
            frame.versionBits == 3 && frame.isMono -> 17
            frame.versionBits == 3 -> 32
            frame.isMono -> 9
            else -> 17
        }
        val xingOffset = frameOffset + 4 + sideInfoSize
        if (xingOffset + 12 <= window.size &&
            (ChannelReader.matchesAscii(window, xingOffset, "Xing") ||
                ChannelReader.matchesAscii(window, xingOffset, "Info"))
        ) {
            val flags = ChannelReader.readUInt32BE(window, xingOffset + 4).toInt()
            var pos = xingOffset + 8
            var frames = 0L
            var bytes = 0L
            if ((flags and 0x01) != 0 && pos + 4 <= window.size) {
                frames = ChannelReader.readUInt32BE(window, pos)
                pos += 4
            }
            if ((flags and 0x02) != 0 && pos + 4 <= window.size) {
                bytes = ChannelReader.readUInt32BE(window, pos)
            }
            return VbrInfo(frames, bytes)
        }

        val vbriOffset = frameOffset + 4 + 32
        if (vbriOffset + 18 <= window.size && ChannelReader.matchesAscii(window, vbriOffset, "VBRI")) {
            val bytes = ChannelReader.readUInt32BE(window, vbriOffset + 10)
            val frames = ChannelReader.readUInt32BE(window, vbriOffset + 14)
            return VbrInfo(frames, bytes)
        }

        return null
    }
}
