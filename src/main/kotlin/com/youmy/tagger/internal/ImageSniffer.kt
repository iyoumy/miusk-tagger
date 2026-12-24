package com.youmy.tagger.internal

internal data class ImageInfo(
    val mimeType: String,
    val width: Int? = null,
    val height: Int? = null,
)

internal object ImageSniffer {
    private val SAFE_RASTER_MIMES = setOf(
        "image/jpeg",
        "image/png",
        "image/webp",
        "image/gif",
        "image/bmp",
        "image/avif",
    )

    fun sniff(data: ByteArray, declaredMime: String? = null): ImageInfo {
        if (data.size >= 24 &&
            (data[0].toInt() and 0xFF) == 0x89 &&
            data[1].toInt() == 'P'.code &&
            data[2].toInt() == 'N'.code &&
            data[3].toInt() == 'G'.code &&
            data[4].toInt() == 0x0D &&
            data[5].toInt() == 0x0A &&
            data[6].toInt() == 0x1A &&
            data[7].toInt() == 0x0A
        ) {
            val width = ChannelReader.readUInt32BE(data, 16).toInt()
            val height = ChannelReader.readUInt32BE(data, 20).toInt()
            return ImageInfo("image/png", width.takeIf { it > 0 }, height.takeIf { it > 0 })
        }

        if (data.size >= 4 &&
            (data[0].toInt() and 0xFF) == 0xFF &&
            (data[1].toInt() and 0xFF) == 0xD8
        ) {
            val (w, h) = parseJpegDimensions(data)
            return ImageInfo("image/jpeg", w, h)
        }

        if (data.size >= 12 &&
            ChannelReader.matchesAscii(data, 0, "RIFF") &&
            ChannelReader.matchesAscii(data, 8, "WEBP")
        ) {
            val (w, h) = parseWebpDimensions(data)
            return ImageInfo("image/webp", w, h)
        }

        if (data.size >= 10 &&
            (ChannelReader.matchesAscii(data, 0, "GIF87a") || ChannelReader.matchesAscii(data, 0, "GIF89a"))
        ) {
            val width = ChannelReader.readUInt16LE(data, 6)
            val height = ChannelReader.readUInt16LE(data, 8)
            return ImageInfo("image/gif", width.takeIf { it > 0 }, height.takeIf { it > 0 })
        }

        if (data.size >= 22 && data[0].toInt() == 'B'.code && data[1].toInt() == 'M'.code) {
            val dibHeaderSize = ChannelReader.readUInt32LE(data, 14)
            when {
                dibHeaderSize in 40L..124L && data.size >= 26 -> {
                    val width = ChannelReader.readUInt32LE(data, 18).toInt()
                    val rawHeight = ChannelReader.readUInt32LE(data, 22).toInt()
                    val height = if (rawHeight == Int.MIN_VALUE) null else kotlin.math.abs(rawHeight)
                    return ImageInfo("image/bmp", width.takeIf { it > 0 }, height?.takeIf { it > 0 })
                }
                dibHeaderSize == 12L -> {
                    val width = ChannelReader.readUInt16LE(data, 18)
                    val height = ChannelReader.readUInt16LE(data, 20)
                    return ImageInfo("image/bmp", width.takeIf { it > 0 }, height.takeIf { it > 0 })
                }
            }
        }

        val normalizedMime = declaredMime
            ?.trim()
            ?.lowercase()
            ?.let { if (it == "image/jpg") "image/jpeg" else it }
            ?.takeIf { it in SAFE_RASTER_MIMES }
            ?: "application/octet-stream"
        return ImageInfo(normalizedMime)
    }

    private fun parseJpegDimensions(data: ByteArray): Pair<Int?, Int?> {
        var i = 2
        while (i + 3 < data.size) {
            if ((data[i].toInt() and 0xFF) != 0xFF) {
                i++
                continue
            }
            while (i < data.size && (data[i].toInt() and 0xFF) == 0xFF) i++
            if (i >= data.size) break
            val marker = data[i++].toInt() and 0xFF
            if (marker == 0xDA || marker == 0xD9) break
            if (marker == 0x00 || marker == 0xD8 || marker == 0x01 || marker in 0xD0..0xD7) {
                continue
            }
            if (i + 1 >= data.size) break
            val segmentLength = ChannelReader.readUInt16BE(data, i)
            if (segmentLength < 2 || segmentLength > data.size - i) break

            val isSof = marker in 0xC0..0xC3 ||
                marker in 0xC5..0xC7 ||
                marker in 0xC9..0xCB ||
                marker in 0xCD..0xCF
            if (isSof && segmentLength >= 7 && i + 6 < data.size) {
                val height = ChannelReader.readUInt16BE(data, i + 3)
                val width = ChannelReader.readUInt16BE(data, i + 5)
                return width.takeIf { it > 0 } to height.takeIf { it > 0 }
            }
            i += segmentLength
        }
        return null to null
    }

    private fun parseWebpDimensions(data: ByteArray): Pair<Int?, Int?> {
        if (data.size < 25) return null to null
        return when {
            ChannelReader.matchesAscii(data, 12, "VP8X") && data.size >= 30 -> {
                val width = 1 + (data[24].toInt() and 0xFF) +
                    ((data[25].toInt() and 0xFF) shl 8) +
                    ((data[26].toInt() and 0xFF) shl 16)
                val height = 1 + (data[27].toInt() and 0xFF) +
                    ((data[28].toInt() and 0xFF) shl 8) +
                    ((data[29].toInt() and 0xFF) shl 16)
                width.takeIf { it > 0 } to height.takeIf { it > 0 }
            }
            ChannelReader.matchesAscii(data, 12, "VP8L") &&
                (data[20].toInt() and 0xFF) == 0x2F -> {
                val bits = ChannelReader.readUInt32LE(data, 21)
                val width = ((bits and 0x3FFFL) + 1L).toInt()
                val height = (((bits shr 14) and 0x3FFFL) + 1L).toInt()
                width.takeIf { it > 0 } to height.takeIf { it > 0 }
            }
            ChannelReader.matchesAscii(data, 12, "VP8 ") && data.size >= 30 -> {
                val width = ChannelReader.readUInt16LE(data, 26) and 0x3FFF
                val height = ChannelReader.readUInt16LE(data, 28) and 0x3FFF
                width.takeIf { it > 0 } to height.takeIf { it > 0 }
            }
            else -> null to null
        }
    }
}
