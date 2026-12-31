package page.yomy.tagger.internal

internal data class FlacStreamInfo(
    val sampleRate: Int?,
    val channels: Int,
    val bitDepth: Int,
    val totalSamples: Long,
) {
    companion object {
        private const val REQUIRED_BYTES = 18

        /** Parses a STREAMINFO block body (without its 4-byte block header) starting at [offset]. */
        fun parse(bytes: ByteArray, offset: Int = 0): FlacStreamInfo? {
            if (offset < 0 || bytes.size - offset < REQUIRED_BYTES) return null
            val b12 = ChannelReader.readUInt8(bytes, offset + 12)
            val b13 = ChannelReader.readUInt8(bytes, offset + 13)
            val sampleRate = ChannelReader.readUInt24BE(bytes, offset + 10) shr 4
            return FlacStreamInfo(
                sampleRate = sampleRate.takeIf { it > 0 },
                channels = ((b12 and 0x0E) shr 1) + 1,
                bitDepth = (((b12 and 0x01) shl 4) or (b13 shr 4)) + 1,
                totalSamples = ((b13 and 0x0F).toLong() shl 32) or ChannelReader.readUInt32BE(bytes, offset + 14),
            )
        }
    }
}
