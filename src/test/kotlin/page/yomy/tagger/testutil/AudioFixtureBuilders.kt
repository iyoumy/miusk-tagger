package page.yomy.tagger.testutil

import java.io.ByteArrayOutputStream
import java.nio.channels.FileChannel
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

internal class ByteBuilder {
    private val out = ByteArrayOutputStream()

    val size: Int
        get() = out.size()

    fun writeUInt8(value: Int): ByteBuilder = apply {
        out.write(value and 0xFF)
    }

    fun writeUInt16BE(value: Int): ByteBuilder = apply {
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    fun writeUInt16LE(value: Int): ByteBuilder = apply {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
    }

    fun writeUInt24BE(value: Int): ByteBuilder = apply {
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    fun writeUInt32BE(value: Long): ByteBuilder = apply {
        out.write(((value ushr 24) and 0xFFL).toInt())
        out.write(((value ushr 16) and 0xFFL).toInt())
        out.write(((value ushr 8) and 0xFFL).toInt())
        out.write((value and 0xFFL).toInt())
    }

    fun writeUInt32BE(value: Int): ByteBuilder = writeUInt32BE(value.toLong() and 0xFFFFFFFFL)

    fun writeUInt32LE(value: Long): ByteBuilder = apply {
        out.write((value and 0xFFL).toInt())
        out.write(((value ushr 8) and 0xFFL).toInt())
        out.write(((value ushr 16) and 0xFFL).toInt())
        out.write(((value ushr 24) and 0xFFL).toInt())
    }

    fun writeUInt32LE(value: Int): ByteBuilder = writeUInt32LE(value.toLong() and 0xFFFFFFFFL)

    fun writeInt64BE(value: Long): ByteBuilder = apply {
        for (shift in 56 downTo 0 step 8) {
            out.write(((value ushr shift) and 0xFFL).toInt())
        }
    }

    fun writeInt64LE(value: Long): ByteBuilder = apply {
        for (shift in 0..56 step 8) {
            out.write(((value ushr shift) and 0xFFL).toInt())
        }
    }

    fun writeSyncSafe32(value: Int): ByteBuilder = apply {
        out.write((value ushr 21) and 0x7F)
        out.write((value ushr 14) and 0x7F)
        out.write((value ushr 7) and 0x7F)
        out.write(value and 0x7F)
    }

    fun writeAscii(text: String): ByteBuilder = apply {
        out.write(text.toByteArray(Charsets.ISO_8859_1))
    }

    fun writeUtf8(text: String): ByteBuilder = apply {
        out.write(text.toByteArray(Charsets.UTF_8))
    }

    fun writeBytes(bytes: ByteArray): ByteBuilder = apply {
        out.write(bytes)
    }

    fun writeZeros(count: Int): ByteBuilder = apply {
        repeat(count) { out.write(0) }
    }

    fun toByteArray(): ByteArray = out.toByteArray()
}

internal inline fun <T> withTempFile(
    fileName: String,
    content: ByteArray,
    block: (Path) -> T,
): T {
    val dir = Files.createTempDirectory("miusk-tagger-test-")
    val file = dir.resolve(fileName)
    try {
        Files.write(file, content)
        return block(file)
    } finally {
        runCatching { Files.deleteIfExists(file) }
        runCatching { Files.deleteIfExists(dir) }
    }
}

internal inline fun <T> withTempChannel(
    content: ByteArray,
    block: (FileChannel, Long) -> T,
): T = withTempFile("fixture.bin", content) { path ->
    FileChannel.open(path, StandardOpenOption.READ).use { channel ->
        block(channel, channel.size())
    }
}

// ---------------------------------------------------------------------------
// Minimal Image Builders
// ---------------------------------------------------------------------------

internal fun minimalPng(width: Int, height: Int): ByteArray = ByteBuilder()
    .writeBytes(
        byteArrayOf(
            0x89.toByte(),
            'P'.code.toByte(),
            'N'.code.toByte(),
            'G'.code.toByte(),
            0x0D,
            0x0A,
            0x1A,
            0x0A
        )
    )
    .writeUInt32BE(13)
    .writeAscii("IHDR")
    .writeUInt32BE(width)
    .writeUInt32BE(height)
    .writeUInt8(8) // bit depth
    .writeUInt8(2) // color type RGB
    .writeZeros(3) // compression, filter, interlace
    .writeUInt32BE(0) // dummy CRC
    .toByteArray()

internal fun minimalJpeg(
    width: Int,
    height: Int,
    sofMarker: Int = 0xC0,
    includeApp0AndFillBytes: Boolean = false,
): ByteArray = ByteBuilder().apply {
    writeUInt8(0xFF)
    writeUInt8(0xD8) // SOI
    if (includeApp0AndFillBytes) {
        // APP0 segment (length = 16 including length field)
        writeUInt8(0xFF)
        writeUInt8(0xE0)
        writeUInt16BE(16)
        writeAscii("JFIF")
        writeUInt8(0)
        writeZeros(9)
        // Multiple FF fill bytes + standalone RST0 marker (0xFFD0) + fill bytes
        writeUInt8(0xFF)
        writeUInt8(0xFF)
        writeUInt8(0xD0)
        writeUInt8(0xFF)
        writeUInt8(0xFF)
    }
    writeUInt8(0xFF)
    writeUInt8(sofMarker)
    writeUInt16BE(11) // 2 (len) + 1 (prec) + 2 (H) + 2 (W) + 1 (comp) + 3 (comp desc)
    writeUInt8(8)
    writeUInt16BE(height)
    writeUInt16BE(width)
    writeUInt8(1)
    writeZeros(3)
    writeUInt8(0xFF)
    writeUInt8(0xD9) // EOI
}.toByteArray()

internal fun minimalWebpVp8x(width: Int, height: Int): ByteArray = ByteBuilder().apply {
    val w = width - 1
    val h = height - 1
    writeAscii("RIFF")
    writeUInt32LE(22)
    writeAscii("WEBP")
    writeAscii("VP8X")
    writeUInt32LE(10)
    writeUInt8(0) // flags
    writeZeros(3) // reserved
    writeUInt8(w and 0xFF)
    writeUInt8((w ushr 8) and 0xFF)
    writeUInt8((w ushr 16) and 0xFF)
    writeUInt8(h and 0xFF)
    writeUInt8((h ushr 8) and 0xFF)
    writeUInt8((h ushr 16) and 0xFF)
}.toByteArray()

internal fun minimalWebpVp8l(width: Int, height: Int): ByteArray = ByteBuilder().apply {
    val w = (width - 1) and 0x3FFF
    val h = (height - 1) and 0x3FFF
    val packed = (w.toLong() and 0x3FFFL) or ((h.toLong() and 0x3FFFL) shl 14)
    writeAscii("RIFF")
    writeUInt32LE(17)
    writeAscii("WEBP")
    writeAscii("VP8L")
    writeUInt32LE(5)
    writeUInt8(0x2F) // VP8L signature
    writeUInt32LE(packed)
}.toByteArray()

internal fun minimalBmpInfoHeader(
    width: Int,
    height: Int,
    dibHeaderSize: Int = 40,
): ByteArray = ByteBuilder().apply {
    writeAscii("BM")
    writeUInt32LE(14 + dibHeaderSize)
    writeUInt32LE(0) // reserved
    writeUInt32LE(14 + dibHeaderSize) // pixel data offset
    writeUInt32LE(dibHeaderSize)
    writeUInt32LE(width)
    writeUInt32LE(height)
}.toByteArray()

internal fun minimalBmpCoreHeader(width: Int, height: Int): ByteArray = ByteBuilder().apply {
    writeAscii("BM")
    writeUInt32LE(26)
    writeUInt32LE(0)
    writeUInt32LE(26)
    writeUInt32LE(12) // BITMAPCOREHEADER
    writeUInt16LE(width)
    writeUInt16LE(height)
    writeUInt16LE(1) // planes
    writeUInt16LE(24) // bpp
}.toByteArray()

internal fun minimalWebpVp8(width: Int, height: Int): ByteArray = ByteBuilder().apply {
    writeAscii("RIFF")
    writeUInt32LE(22)
    writeAscii("WEBP")
    writeAscii("VP8 ")
    writeUInt32LE(10)
    writeZeros(3) // frame tag
    writeBytes(byteArrayOf(0x9D.toByte(), 0x01, 0x2A)) // start code
    // Upper 2 bits set to verify 14-bit masking (0x3FFF)
    writeUInt16LE((width and 0x3FFF) or 0xC000)
    writeUInt16LE((height and 0x3FFF) or 0x8000)
}.toByteArray()

internal fun minimalGif(
    width: Int,
    height: Int,
    header: String = "GIF89a",
): ByteArray = ByteBuilder()
    .writeAscii(header)
    .writeUInt16LE(width)
    .writeUInt16LE(height)
    .writeUInt8(0) // packed
    .writeUInt8(0) // bg
    .writeUInt8(0) // pixel aspect
    .toByteArray()

// ---------------------------------------------------------------------------
// Vorbis Comment & FLAC Picture Block Builders
// ---------------------------------------------------------------------------

internal fun buildVorbisCommentBlock(
    vendor: String = "miusk-test",
    comments: List<Pair<String, String>>,
): ByteArray {
    val vendorBytes = vendor.toByteArray(Charsets.UTF_8)
    return ByteBuilder().apply {
        writeUInt32LE(vendorBytes.size)
        writeBytes(vendorBytes)
        writeUInt32LE(comments.size)
        for ((k, v) in comments) {
            val entry = "$k=$v".toByteArray(Charsets.UTF_8)
            writeUInt32LE(entry.size)
            writeBytes(entry)
        }
    }.toByteArray()
}

internal fun buildFlacPictureBlock(
    pictureType: Int = 3,
    mime: String = "image/png",
    description: String = "",
    width: Int = 0,
    height: Int = 0,
    colorDepth: Int = 24,
    indexedColors: Int = 0,
    data: ByteArray,
): ByteArray {
    val mimeBytes = mime.toByteArray(Charsets.ISO_8859_1)
    val descBytes = description.toByteArray(Charsets.UTF_8)
    return ByteBuilder().apply {
        writeUInt32BE(pictureType)
        writeUInt32BE(mimeBytes.size)
        writeBytes(mimeBytes)
        writeUInt32BE(descBytes.size)
        writeBytes(descBytes)
        writeUInt32BE(width)
        writeUInt32BE(height)
        writeUInt32BE(colorDepth)
        writeUInt32BE(indexedColors)
        writeUInt32BE(data.size)
        writeBytes(data)
    }.toByteArray()
}

// ---------------------------------------------------------------------------
// ID3v2 / ID3v1 Builders
// ---------------------------------------------------------------------------

internal fun applyUnsync(src: ByteArray): ByteArray {
    val out = ByteArrayOutputStream(src.size + 16)
    var i = 0
    while (i < src.size) {
        val b = src[i].toInt() and 0xFF
        out.write(b)
        if (b == 0xFF && i + 1 < src.size) {
            val next = src[i + 1].toInt() and 0xFF
            if (next == 0x00 || next >= 0xE0) {
                out.write(0x00)
            }
        }
        i++
    }
    return out.toByteArray()
}

internal fun buildId3v2Frame(
    majorVersion: Int,
    id: String,
    payload: ByteArray,
    flags1: Int = 0,
    flags2: Int = 0,
): ByteArray = ByteBuilder().apply {
    if (majorVersion == 2) {
        writeAscii(id)
        writeUInt24BE(payload.size)
    } else {
        writeAscii(id)
        if (majorVersion == 4) {
            writeSyncSafe32(payload.size)
        } else {
            writeUInt32BE(payload.size)
        }
        writeUInt8(flags1)
        writeUInt8(flags2)
    }
    writeBytes(payload)
}.toByteArray()

internal fun buildId3v2Tag(
    majorVersion: Int,
    minorVersion: Int = 0,
    flags: Int = 0,
    extendedHeader: ByteArray? = null,
    frames: List<ByteArray>,
    trailingPadding: Int = 0,
    applyGlobalUnsync: Boolean = false,
): ByteArray {
    val rawBody = ByteBuilder().apply {
        if (extendedHeader != null) writeBytes(extendedHeader)
        for (frame in frames) writeBytes(frame)
        if (trailingPadding > 0) writeZeros(trailingPadding)
    }.toByteArray()

    val body = if (applyGlobalUnsync) applyUnsync(rawBody) else rawBody
    val effectiveFlags = if (applyGlobalUnsync) (flags or 0x80) else flags

    return ByteBuilder().apply {
        writeAscii("ID3")
        writeUInt8(majorVersion)
        writeUInt8(minorVersion)
        writeUInt8(effectiveFlags)
        writeSyncSafe32(body.size)
        writeBytes(body)
    }.toByteArray()
}

internal fun buildId3v1Tail(
    title: String = "",
    artist: String = "",
    album: String = "",
    year: String = "",
    comment: String = "",
    track: Int? = null,
    genre: Int = 12,
    charset: Charset = Charsets.ISO_8859_1,
): ByteArray {
    fun writeFixed(target: ByteBuilder, text: String, length: Int) {
        val raw = text.toByteArray(charset)
        val count = minOf(raw.size, length)
        target.writeBytes(raw.copyOf(count))
        if (count < length) target.writeZeros(length - count)
    }

    return ByteBuilder().apply {
        writeAscii("TAG")
        writeFixed(this, title, 30)
        writeFixed(this, artist, 30)
        writeFixed(this, album, 30)
        writeFixed(this, year, 4)
        if (track != null) {
            writeFixed(this, comment, 28)
            writeUInt8(0)
            writeUInt8(track)
        } else {
            writeFixed(this, comment, 30)
        }
        writeUInt8(genre)
    }.toByteArray()
}

// ---------------------------------------------------------------------------
// MPEG Audio Frame Builder
// ---------------------------------------------------------------------------

internal fun buildMpegFrame(
    versionBits: Int = 3, // 3=V1, 2=V2, 0=V2.5
    layerBits: Int = 1,   // 3=L1, 2=L2, 1=L3
    bitrateIdx: Int = 9,  // V1 L3: 9 -> 128 kbps
    sampleRateIdx: Int = 0, // V1: 0 -> 44100 Hz
    padding: Int = 0,
    channelMode: Int = 0, // 0=stereo, 3=mono
    payloadPatch: ((ByteArray) -> Unit)? = null,
): ByteArray {
    val isV1 = versionBits == 3
    val sr = when (versionBits) {
        3 -> intArrayOf(44100, 48000, 32000, 0)[sampleRateIdx]
        2 -> intArrayOf(22050, 24000, 16000, 0)[sampleRateIdx]
        else -> intArrayOf(11025, 12000, 8000, 0)[sampleRateIdx]
    }
    val bitrateKbps = when {
        isV1 && layerBits == 3 -> intArrayOf(
            0,
            32,
            64,
            96,
            128,
            160,
            192,
            224,
            256,
            288,
            320,
            352,
            384,
            416,
            448,
            0
        )[bitrateIdx]

        isV1 && layerBits == 2 -> intArrayOf(
            0,
            32,
            48,
            56,
            64,
            80,
            96,
            112,
            128,
            160,
            192,
            224,
            256,
            320,
            384,
            0
        )[bitrateIdx]

        isV1 && layerBits == 1 -> intArrayOf(
            0,
            32,
            40,
            48,
            56,
            64,
            80,
            96,
            112,
            128,
            160,
            192,
            224,
            256,
            320,
            0
        )[bitrateIdx]

        !isV1 && layerBits == 3 -> intArrayOf(
            0,
            32,
            48,
            56,
            64,
            80,
            96,
            112,
            128,
            144,
            160,
            176,
            192,
            224,
            256,
            0
        )[bitrateIdx]

        else -> intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0)[bitrateIdx]
    }
    val frameSize = when (layerBits) {
        3 -> (12 * bitrateKbps * 1000 / sr + padding) * 4
        2 -> 144 * bitrateKbps * 1000 / sr + padding
        else -> (if (isV1) 144 else 72) * bitrateKbps * 1000 / sr + padding
    }
    val frame = ByteArray(frameSize)
    frame[0] = 0xFF.toByte()
    frame[1] = (0xE0 or (versionBits shl 3) or (layerBits shl 1) or 0x01).toByte() // protection bit = 1 (no CRC)
    frame[2] = ((bitrateIdx shl 4) or (sampleRateIdx shl 2) or (padding shl 1)).toByte()
    frame[3] = (channelMode shl 6).toByte()
    payloadPatch?.invoke(frame)
    return frame
}

/** One ADTS frame (MPEG-4 AAC-LC, no CRC) with a zero-filled payload; [length] includes the 7-byte header. */
internal fun buildAdtsFrame(
    length: Int = 300,
    sampleRateIdx: Int = 3, // 3 -> 48000 Hz
    channelConfig: Int = 2,
): ByteArray = ByteBuilder()
    .writeUInt8(0xFF)
    .writeUInt8(0xF1)
    .writeUInt8((1 shl 6) or (sampleRateIdx shl 2) or (channelConfig shr 2))
    .writeUInt8(((channelConfig and 0x03) shl 6) or (length shr 11))
    .writeUInt8((length shr 3) and 0xFF)
    .writeUInt8(((length and 0x07) shl 5) or 0x1F)
    .writeUInt8(0xFC)
    .writeZeros(length - 7)
    .toByteArray()

// ---------------------------------------------------------------------------
// FLAC Stream Builder
// ---------------------------------------------------------------------------

internal fun buildFlacStreamInfo(
    sampleRate: Int,
    channels: Int,
    bitDepth: Int,
    totalSamples: Long,
): ByteArray = ByteBuilder().apply {
    writeUInt16BE(4096) // min block size
    writeUInt16BE(4096) // max block size
    writeUInt24BE(0) // min frame size
    writeUInt24BE(0) // max frame size
    // 20-bit sampleRate | 3-bit (channels-1) | 5-bit (bps-1) | 36-bit totalSamples
    val b10 = (sampleRate ushr 12) and 0xFF
    val b11 = (sampleRate ushr 4) and 0xFF
    val b12 = ((sampleRate and 0x0F) shl 4) or (((channels - 1) and 0x07) shl 1) or (((bitDepth - 1) ushr 4) and 0x01)
    val b13 = (((bitDepth - 1) and 0x0F) shl 4) or (((totalSamples ushr 32) and 0x0FL).toInt())
    writeUInt8(b10)
    writeUInt8(b11)
    writeUInt8(b12)
    writeUInt8(b13)
    writeUInt32BE(totalSamples and 0xFFFFFFFFL)
    writeZeros(16) // MD5 signature
}.toByteArray()

internal fun buildFlacMetadataBlock(
    blockType: Int,
    isLast: Boolean,
    payload: ByteArray,
): ByteArray = ByteBuilder()
    .writeUInt8((if (isLast) 0x80 else 0x00) or (blockType and 0x7F))
    .writeUInt24BE(payload.size)
    .writeBytes(payload)
    .toByteArray()

internal fun buildFlacStream(
    blocks: List<Pair<Int, ByteArray>>,
    audioPayload: ByteArray = ByteArray(0),
    leadingId3: ByteArray? = null,
): ByteArray = ByteBuilder().apply {
    if (leadingId3 != null) writeBytes(leadingId3)
    writeAscii("fLaC")
    blocks.forEachIndexed { idx, (type, payload) ->
        writeBytes(buildFlacMetadataBlock(type, isLast = idx == blocks.lastIndex, payload = payload))
    }
    writeBytes(audioPayload)
}.toByteArray()

// ---------------------------------------------------------------------------
// Ogg Page & Stream Builder
// ---------------------------------------------------------------------------

internal fun buildOggPage(
    headerType: Int = 0,
    granulePosition: Long = 0L,
    serialNumber: Long = 1L,
    sequenceNumber: Long = 0L,
    segmentSizes: List<Int>,
    payload: ByteArray,
): ByteArray = ByteBuilder().apply {
    writeAscii("OggS")
    writeUInt8(0) // stream structure version
    writeUInt8(headerType)
    writeInt64LE(granulePosition)
    writeUInt32LE(serialNumber)
    writeUInt32LE(sequenceNumber)
    writeUInt32LE(0) // CRC placeholder
    writeUInt8(segmentSizes.size)
    for (s in segmentSizes) writeUInt8(s)
    writeBytes(payload)
}.toByteArray()

internal fun lacePacket(packet: ByteArray): List<Int> {
    if (packet.isEmpty()) return listOf(0)
    val lacing = mutableListOf<Int>()
    var remaining = packet.size
    while (remaining >= 255) {
        lacing += 255
        remaining -= 255
    }
    lacing += remaining
    return lacing
}

// ---------------------------------------------------------------------------
// MP4 / ISO BMFF Box Builders
// ---------------------------------------------------------------------------

internal fun buildMp4Box(type: String, payload: ByteArray): ByteArray = ByteBuilder()
    .writeUInt32BE(8L + payload.size.toLong())
    .writeAscii(type)
    .writeBytes(payload)
    .toByteArray()

internal fun buildMp4LargeBox(type: String, payload: ByteArray): ByteArray = ByteBuilder()
    .writeUInt32BE(1L)
    .writeAscii(type)
    .writeInt64BE(16L + payload.size.toLong())
    .writeBytes(payload)
    .toByteArray()

internal fun buildMp4EofBox(type: String, payload: ByteArray): ByteArray = ByteBuilder()
    .writeUInt32BE(0L)
    .writeAscii(type)
    .writeBytes(payload)
    .toByteArray()

internal fun buildMp4Ftyp(brand: String = "M4A "): ByteArray = buildMp4Box(
    "ftyp",
    ByteBuilder()
        .writeAscii(brand)
        .writeUInt32BE(0)
        .writeAscii("isommp42")
        .toByteArray(),
)

internal fun buildMp4DataBox(typeFlag: Int, data: ByteArray): ByteArray = buildMp4Box(
    "data",
    ByteBuilder()
        .writeUInt32BE(typeFlag)
        .writeUInt32BE(0) // locale
        .writeBytes(data)
        .toByteArray(),
)

internal fun buildMp4TextItem(atomType: String, values: List<String>): ByteArray = buildMp4Box(
    atomType,
    ByteBuilder().apply {
        for (v in values) {
            writeBytes(buildMp4DataBox(1, v.toByteArray(Charsets.UTF_8)))
        }
    }.toByteArray(),
)

internal fun buildMp4FreeformItem(
    mean: String = "com.apple.iTunes",
    name: String,
    values: List<String>,
): ByteArray = buildMp4Box(
    "----",
    ByteBuilder().apply {
        writeBytes(buildMp4Box("mean", ByteBuilder().writeUInt32BE(0).writeUtf8(mean).toByteArray()))
        writeBytes(buildMp4Box("name", ByteBuilder().writeUInt32BE(0).writeUtf8(name).toByteArray()))
        for (v in values) {
            writeBytes(buildMp4DataBox(1, v.toByteArray(Charsets.UTF_8)))
        }
    }.toByteArray(),
)

// ---------------------------------------------------------------------------
// WAV & DSF Builders
// ---------------------------------------------------------------------------

internal fun buildWavChunk(id: String, payload: ByteArray): ByteArray = ByteBuilder().apply {
    writeAscii(id)
    writeUInt32LE(payload.size)
    writeBytes(payload)
    if ((payload.size and 1) == 1) writeUInt8(0)
}.toByteArray()

internal fun buildWavFile(chunks: List<ByteArray>): ByteArray {
    val body = ByteBuilder().apply {
        writeAscii("WAVE")
        for (c in chunks) writeBytes(c)
    }.toByteArray()
    return ByteBuilder()
        .writeAscii("RIFF")
        .writeUInt32LE(body.size)
        .writeBytes(body)
        .toByteArray()
}

internal fun buildDsfFile(
    dsdChunkExtraBytes: Int = 0,
    channels: Int = 2,
    sampleRate: Int = 2_822_400,
    bitDepth: Int = 1,
    sampleCount: Long = 2_822_400L * 10L,
    audioData: ByteArray = ByteArray(16),
    id3Bytes: ByteArray? = null,
    overrideMetadataOffset: Long? = null,
): ByteArray {
    val dsdChunkSize = 28L + dsdChunkExtraBytes
    val fmtChunkSize = 52L
    val dataChunkSize = 12L + audioData.size.toLong()
    val calculatedMetaOffset = if (id3Bytes != null) dsdChunkSize + fmtChunkSize + dataChunkSize else 0L
    val metadataOffset = overrideMetadataOffset ?: calculatedMetaOffset
    val totalFileSize = dsdChunkSize + fmtChunkSize + dataChunkSize + (id3Bytes?.size?.toLong() ?: 0L)

    return ByteBuilder().apply {
        // DSD chunk
        writeAscii("DSD ")
        writeInt64LE(dsdChunkSize)
        writeInt64LE(totalFileSize)
        writeInt64LE(metadataOffset)
        if (dsdChunkExtraBytes > 0) writeZeros(dsdChunkExtraBytes)
        // fmt chunk (52 bytes)
        writeAscii("fmt ")
        writeInt64LE(fmtChunkSize)
        writeUInt32LE(1) // format version
        writeUInt32LE(0) // format id (DSD raw)
        writeUInt32LE(2) // channel type (stereo)
        writeUInt32LE(channels)
        writeUInt32LE(sampleRate)
        writeUInt32LE(bitDepth)
        writeInt64LE(sampleCount)
        writeUInt32LE(4096) // block size per channel
        writeUInt32LE(0) // reserved
        // data chunk
        writeAscii("data")
        writeInt64LE(dataChunkSize)
        writeBytes(audioData)
        // optional ID3v2
        if (id3Bytes != null) writeBytes(id3Bytes)
    }.toByteArray()
}
