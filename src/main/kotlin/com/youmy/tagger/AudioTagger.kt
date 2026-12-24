package com.youmy.tagger

import com.youmy.tagger.format.DsfReader
import com.youmy.tagger.format.FlacReader
import com.youmy.tagger.format.Mp3Reader
import com.youmy.tagger.format.Mp4Reader
import com.youmy.tagger.format.OggReader
import com.youmy.tagger.format.WavReader
import com.youmy.tagger.internal.ChannelReader
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption

class UnsupportedAudioFormatException(message: String) : RuntimeException(message)

interface AudioFormatReader {
    val supportedExtensions: Set<String>

    fun matchesMagic(header: ByteArray): Boolean

    fun read(
        channel: FileChannel,
        fileSize: Long,
        options: ReadOptions,
    ): AudioMetadataResult
}

interface AudioMetadataReader {
    val supportedExtensions: Set<String>

    fun read(
        path: Path,
        options: ReadOptions = ReadOptions(),
    ): AudioMetadataResult
}

class DefaultAudioTagger(
    private val readers: List<AudioFormatReader>,
) : AudioMetadataReader {
    override val supportedExtensions: Set<String> =
        readers.flatMapTo(linkedSetOf()) { it.supportedExtensions }

    private val readersByExtension: Map<String, AudioFormatReader> = buildMap {
        for (reader in readers) {
            for (ext in reader.supportedExtensions) {
                putIfAbsent(ext.lowercase(), reader)
            }
        }
    }

    override fun read(path: Path, options: ReadOptions): AudioMetadataResult {
        FileChannel.open(path, StandardOpenOption.READ).use { channel ->
            val fileSize = channel.size()
            if (fileSize <= 0L) {
                throw UnsupportedAudioFormatException("Empty audio file: $path")
            }

            val probeLen = minOf(fileSize, 32L).toInt()
            val header = ChannelReader.readAt(channel, 0L, probeLen)
            val ext = path.fileName?.toString()?.substringAfterLast('.', "")?.lowercase().orEmpty()
            val id3PayloadOffset = leadingId3PayloadOffset(header, fileSize)
            val id3PayloadHeader = id3PayloadOffset?.let { offset ->
                ChannelReader.readAt(channel, offset, minOf(fileSize - offset, 32L).toInt())
            }

            // Prefer magic bytes so misnamed files parse correctly; MP3 is placed last in the reader list
            // because raw MP3 streams start with frame sync bytes rather than a unique ASCII magic.
            val reader = id3PayloadHeader
                ?.let { payloadHeader -> readers.firstOrNull { reader ->
                    "mp3" !in reader.supportedExtensions && reader.matchesMagic(payloadHeader)
                } }
                ?: readers.firstOrNull { it.matchesMagic(header) }
                ?: readersByExtension[ext]
                ?: throw UnsupportedAudioFormatException("Unsupported audio format for file: $path")

            return reader.read(channel, fileSize, options)
        }
    }

    private fun leadingId3PayloadOffset(header: ByteArray, fileSize: Long): Long? {
        if (header.size < 10 || !ChannelReader.matchesAscii(header, 0, "ID3")) return null
        if ((6..9).any { (header[it].toInt() and 0x80) != 0 }) return null

        val tagSize = ChannelReader.readSyncSafeInt32(header, 6).toLong()
        val payloadOffset = 10L + tagSize
        return payloadOffset.takeIf { it < fileSize && it >= 10L }
    }
}

object MiuskTagger : AudioMetadataReader {
    private val defaultDelegate = DefaultAudioTagger(
        readers = listOf(
            FlacReader,
            OggReader,
            Mp4Reader,
            WavReader,
            DsfReader,
            Mp3Reader,
        ),
    )

    override val supportedExtensions: Set<String>
        get() = defaultDelegate.supportedExtensions

    override fun read(path: Path, options: ReadOptions): AudioMetadataResult =
        defaultDelegate.read(path, options)
}
