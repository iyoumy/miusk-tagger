package page.yomy.tagger

import page.yomy.tagger.testutil.*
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
    private fun commPayload(language: String, description: String, text: String): ByteArray =
        ByteBuilder()
            .writeUInt8(0)
            .writeAscii(language)
            .writeAscii(description)
            .writeUInt8(0)
            .writeAscii(text)
            .toByteArray()

    private fun pcmFmtChunk(): ByteArray = ByteBuilder()
        .writeAscii("fmt ")
        .writeUInt32LE(16)
        .writeUInt16LE(1)
        .writeUInt16LE(2)
        .writeUInt32LE(44100)
        .writeUInt32LE(44100 * 4)
        .writeUInt16LE(4)
        .writeUInt16LE(16)
        .toByteArray()

    private fun wavWithId3(id3: ByteArray): ByteArray = buildWavFile(
        listOf(pcmFmtChunk(), buildWavChunk("data", ByteArray(400)), buildWavChunk("id3 ", id3)),
    )

    @Test fun multipleOrDescribedCommFramesAreRejectedWithoutChanges() {
        for (version in 3..4) {
            val twoComments = buildId3v2Tag(version, frames = listOf(
                buildId3v2Frame(version, "COMM", commPayload("eng", "", "Old")),
                buildId3v2Frame(version, "COMM", commPayload("eng", "Extra", "Keep")),
            )) + audio
            sample("mp3", twoComments) { path ->
                val error = assertFailsWith<TagWriteException> {
                    SafeTagWriter.write(path, TagWritePatch(comment = "新备注"))
                }
                assertEquals("TAG_COMMENT_AMBIGUOUS", error.code)
                assertContentEquals(twoComments, Files.readAllBytes(path))
                assertEquals(1L, Files.list(path.parent).use { it.count() })
                assertEquals("TAG_COMMENT_AMBIGUOUS", assertFailsWith<TagWriteException> {
                    SafeTagWriter.validate(path, TagWritePatch(comment = "新备注"))
                }.code)
            }
        }
        val described = buildId3v2Tag(4, frames = listOf(
            buildId3v2Frame(4, "COMM", commPayload("eng", "Extra", "Keep")),
        )) + audio
        sample("mp3", described) { path ->
            val error = assertFailsWith<TagWriteException> {
                SafeTagWriter.write(path, TagWritePatch(comment = "新备注"))
            }
            assertEquals("TAG_COMMENT_PROTECTED", error.code)
            assertContentEquals(described, Files.readAllBytes(path))
        }
    }

    @Test fun singlePlainCommentUsesSafeEncodingAndKeepsLanguage() {
        for (version in 3..4) {
            val bytes = buildId3v2Tag(version, frames = listOf(
                buildId3v2Frame(version, "COMM", commPayload("eng", "", "Old")),
            )) + audio
            sample("mp3", bytes) { path ->
                SafeTagWriter.write(path, TagWritePatch(comment = "新备注"))
                val tags = MiuskTagger.read(path).tags
                assertEquals("新备注", tags.comment)
                val raw = Files.readAllBytes(path)
                assertTrue(String(raw, Charsets.ISO_8859_1).contains("eng"))
                assertFalse(String(raw, Charsets.ISO_8859_1).contains("und"))
            }
        }
    }

    @Test fun id3v23RejectsYearMonthInPreflightAndWriteButKeepsNormalDates() {
        val v23 = buildId3v2Tag(3, frames = listOf(
            buildId3v2Frame(3, "TIT2", ByteBuilder().writeUInt8(3).writeUtf8("Song").toByteArray()),
        )) + audio
        sample("mp3", v23) { path ->
            val patch = TagWritePatch(releaseDate = "2005-06")
            assertEquals("TAG_DATE_PRECISION", assertFailsWith<TagWriteException> {
                SafeTagWriter.validate(path, patch)
            }.code)
            val error = assertFailsWith<TagWriteException> { SafeTagWriter.write(path, patch) }
            assertEquals("TAG_DATE_PRECISION", error.code)
            assertContentEquals(v23, Files.readAllBytes(path))

            SafeTagWriter.write(path, TagWritePatch(releaseDate = "2005-06-12"))
            assertEquals("2005-06-12", MiuskTagger.read(path).tags.releaseDate)
            SafeTagWriter.write(path, TagWritePatch(releaseDate = "2005"))
            assertEquals("2005", MiuskTagger.read(path).tags.releaseDate)
        }
        val v24 = buildId3v2Tag(4, frames = listOf(
            buildId3v2Frame(4, "TIT2", ByteBuilder().writeUInt8(3).writeUtf8("Song").toByteArray()),
        )) + audio
        sample("mp3", v24) { path ->
            SafeTagWriter.write(path, TagWritePatch(releaseDate = "2005-06"))
            assertEquals("2005-06", MiuskTagger.read(path).tags.releaseDate)
        }
        val wav = wavWithId3(buildId3v2Tag(3, frames = listOf(
            buildId3v2Frame(3, "TIT2", ByteBuilder().writeUInt8(3).writeUtf8("Song").toByteArray()),
        )))
        sample("wav", wav) { path ->
            assertEquals("TAG_DATE_PRECISION", assertFailsWith<TagWriteException> {
                SafeTagWriter.validate(path, TagWritePatch(releaseDate = "2005-06"))
            }.code)
            assertEquals("TAG_DATE_PRECISION", assertFailsWith<TagWriteException> {
                SafeTagWriter.write(path, TagWritePatch(releaseDate = "2005-06"))
            }.code)
            assertContentEquals(wav, Files.readAllBytes(path))
        }
    }

}
