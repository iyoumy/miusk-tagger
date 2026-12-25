package com.youmy.tagger

import com.youmy.tagger.format.AdtsReader
import com.youmy.tagger.format.DsfReader
import com.youmy.tagger.format.FlacReader
import com.youmy.tagger.format.Id3v2Parser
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

            // Prefer magic bytes so misnamed files parse correctly; MP3 is placed last in the reader list
            // because raw MP3 streams start with frame sync bytes rather than a unique ASCII magic.
            val reader = detectReaderAfterLeadingId3(channel, header, fileSize)
                ?: readers.firstOrNull { it.matchesMagic(header) }
                ?: readersByExtension[ext]
                ?: throw UnsupportedAudioFormatException("Unsupported audio format for file: $path")

            return reader.read(channel, fileSize, options)
        }
    }

    private fun detectReaderAfterLeadingId3(
        channel: FileChannel,
        header: ByteArray,
        fileSize: Long,
    ): AudioFormatReader? {
        if (!Id3v2Parser.hasHeader(header)) return null
        val payloadOffset = Id3v2Parser.totalTagSize(header)
        if (payloadOffset !in 10L until fileSize) return null
        val payloadHeader = ChannelReader.readAt(channel, payloadOffset, minOf(fileSize - payloadOffset, 32L).toInt())
        // Only these readers know how to skip a leading ID3v2 tag; anything else stays with Mp3Reader.
        return readers.firstOrNull { (it === FlacReader || it === AdtsReader) && it.matchesMagic(payloadHeader) }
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
            AdtsReader,
            Mp3Reader,
        ),
    )

    override val supportedExtensions: Set<String>
        get() = defaultDelegate.supportedExtensions

    override fun read(path: Path, options: ReadOptions): AudioMetadataResult =
        defaultDelegate.read(path, options)
}
