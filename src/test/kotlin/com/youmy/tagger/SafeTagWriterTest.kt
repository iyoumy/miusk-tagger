package com.youmy.tagger

import com.youmy.tagger.testutil.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class SafeTagWriterTest {
    private val audio = buildMpegFrame() + buildMpegFrame()
    private val patch = TagWritePatch(title = "新歌", artists = listOf("甲", "乙"), comment = "备注",
        trackNumber = 3, trackTotal = 12, releaseDate = "2023",
        pictures = listOf(EmbeddedPicture("image/png", PictureType.FRONT_COVER, data = minimalPng(2, 2))),
        lyrics = listOf(EmbeddedLyrics(text = "[00:01.00]词", isSynced = true, format = LyricsFormat.LRC)))

    private fun sample(ext: String, bytes: ByteArray, test: (Path) -> Unit) {
        val dir = Files.createTempDirectory("miusk-write")
        try {
            test(Files.write(dir.resolve("song.$ext"), bytes))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun id3() {
        for (version in 3..4) {
            val privateFrame = buildId3v2Frame(version, "PRIV", byteArrayOf(1, 0, 2))
            val bytes = buildId3v2Tag(version, frames = listOf(privateFrame), trailingPadding = 50) + audio
            sample("mp3", bytes) { path ->
                SafeTagWriter.prepare(path, patch).use {
                    it.commit()
                    assertContentEquals(bytes, Files.readAllBytes(it.backup))
                    assertEquals("新歌", MiuskTagger.read(path).tags.title)
                    assertContentEquals(privateFrame, Files.readAllBytes(path).copyOfRange(10, 10 + privateFrame.size))
                    assertContentEquals(audio, Files.readAllBytes(path).takeLast(audio.size).toByteArray())
                    it.rollback()
                    assertContentEquals(bytes, Files.readAllBytes(path))
                }
            }
        }
    }

    @Test fun flac() {
        val bytes = buildFlacStream(listOf(0 to buildFlacStreamInfo(44100, 2, 16, 44100)), audio)
        sample("flac", bytes) { path ->
            SafeTagWriter.write(path, patch)
            SafeTagWriter.write(path, TagWritePatch(title = "", clearNumbers = setOf(NumberTag.TRACK_TOTAL)))
            val tags = MiuskTagger.read(path).tags
            assertNull(tags.title)
            assertNull(tags.trackTotal)
            assertEquals(3, tags.trackNumber)
            assertEquals("备注", tags.comment)
            assertEquals(1, tags.lyrics.size)
            assertEquals(1, tags.pictures.size)
            assertContentEquals(audio, Files.readAllBytes(path).takeLast(audio.size).toByteArray())
        }
    }

    @Test fun rejectStaleOrTamperedFiles() = sample("mp3", audio) { path ->
        SafeTagWriter.prepare(path, patch).use {
            Files.write(it.staged, audio)
            assertFailsWith<TagWriteException> { it.commit() }
        }
        SafeTagWriter.prepare(path, patch).use {
            Files.write(path, audio + audio)
            assertFailsWith<TagWriteException> { it.commit() }
        }
        assertContentEquals(audio + audio, Files.readAllBytes(path))
        assertEquals(1L, Files.list(path.parent).use { it.count() })
        SafeTagWriter.prepare(path, patch).use {
            it.commit()
            Files.write(path, audio)
            assertFailsWith<TagWriteException> { it.rollback() }
            assertContentEquals(audio, Files.readAllBytes(path))
            assertTrue(Files.exists(it.backup))
        }
    }
}
