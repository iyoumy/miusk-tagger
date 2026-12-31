package page.yomy.tagger

import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.*
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.*
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

object SafeTagWriter : AudioMetadataWriter {
    override val writableExtensions = setOf("flac", "mp3", "wav", "wave")

    override fun write(path: Path, patch: TagWritePatch) {
        prepare(path, patch).use { it.commit() }
    }

    /** Preflight a patch without touching the source file or creating sibling backups. */
    fun validate(path: Path, patch: TagWritePatch) = checkedWrite {
        val source = path.toAbsolutePath().normalize()
        require(Files.isRegularFile(source, NOFOLLOW_LINKS))
        val ext = source.fileName.toString().substringAfterLast('.').lowercase()
        require(ext in writableExtensions)
        val edits = TagEdits(patch, AudioTagData())
        when (ext) {
            "mp3" -> RandomAccessFile(source.toFile(), "r").use { validateMp3Write(it, edits) }
            "wav", "wave" -> RandomAccessFile(source.toFile(), "r").use { validateWaveWrite(it, edits) }
        }
    }

    /** Stage expensive copies outside the caller's transaction. Uncommitted stages are discarded. */
    fun prepare(path: Path, patch: TagWritePatch): PreparedWrite = checkedWrite {
        val source = path.toAbsolutePath().normalize()
        require(source.toRealPath() == source && Files.isRegularFile(source, NOFOLLOW_LINKS))
        val attrs = Files.readAttributes(source, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        val ext = source.fileName.toString().substringAfterLast('.').lowercase()
        require(ext in writableExtensions && Files.isWritable(source))
        val backup = Files.createTempFile(source.parent, ".miusk-", ".bak")
        try {
            Files.copy(source, backup, REPLACE_EXISTING, COPY_ATTRIBUTES, NOFOLLOW_LINKS)
            require(Files.isRegularFile(backup, NOFOLLOW_LINKS))
            backup.sync()
            val originalDigest = backup.digest()
            val before = MiuskTagger.read(backup)
            require(ext in before.properties.containerFormat.extensions && before.properties.sampleRate != null)
            require(before.warnings.isEmpty())
            val edits = TagEdits(patch, before.tags)
            val temp = Files.createTempFile(source.parent, ".miusk-", ".tmp")
            try {
                RandomAccessFile(backup.toFile(), "r").use { input ->
                    RandomAccessFile(temp.toFile(), "rw").use { output ->
                        when (ext) {
                            "flac" -> rewriteFlac(input, output, edits)
                            "mp3" -> rewriteMp3(input, output, edits)
                            else -> rewriteWave(input, output, edits)
                        }
                        output.channel.force(true)
                    }
                }
                val after = MiuskTagger.read(temp)
                require(after.warnings.isEmpty())
                require(after.properties.copy(bitrateKbps = before.properties.bitrateKbps) == before.properties)
                edits.verify(after.tags)
                if (Files.getFileStore(source).supportsFileAttributeView("posix")) {
                    val original = Files.readAttributes(backup, java.nio.file.attribute.PosixFileAttributes::class.java)
                    val view = Files.getFileAttributeView(temp, java.nio.file.attribute.PosixFileAttributeView::class.java)
                    view.setOwner(original.owner())
                    view.setGroup(original.group())
                    view.setPermissions(original.permissions())
                }
                PreparedWrite(source, attrs, backup, temp, originalDigest, temp.digest())
            } catch (e: Throwable) {
                Files.deleteIfExists(temp)
                throw e
            }
        } catch (e: Throwable) {
            Files.deleteIfExists(backup)
            throw e
        }
    }
}

class PreparedWrite internal constructor(
    private val source: Path,
    private val attrs: BasicFileAttributes,
    val backup: Path,
    val staged: Path,
    private val originalDigest: ByteArray,
    private val digest: ByteArray,
) : AutoCloseable {
    private var committed = false

    fun commit() = checkedWrite {
        check(!committed)
        val current = Files.readAttributes(source, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        require(current.isRegularFile && current.fileKey() == attrs.fileKey() &&
            current.lastModifiedTime() == attrs.lastModifiedTime() && source.toRealPath() == source)
        require(originalDigest.contentEquals(backup.digest()) && Files.mismatch(source, backup) == -1L && digest.contentEquals(staged.digest()))
        Files.move(staged, source, ATOMIC_MOVE, REPLACE_EXISTING)
        committed = true
    }

    /** Refuse to undo a subsequent external edit. Retain the backup even after rollback. */
    fun rollback() = checkedWrite {
        if (committed) {
            val restore = Files.createTempFile(source.parent, ".miusk-", ".tmp")
            try {
                Files.copy(backup, restore, REPLACE_EXISTING, COPY_ATTRIBUTES, NOFOLLOW_LINKS)
                require(originalDigest.contentEquals(restore.digest()))
                restore.sync()
                require(source.toRealPath() == source && digest.contentEquals(source.digest()))
                Files.move(restore, source, ATOMIC_MOVE, REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(restore)
            }
        }
    }

    override fun close() {
        if (!committed) {
            Files.deleteIfExists(staged)
            Files.deleteIfExists(backup)
        }
    }
}

private inline fun <T> checkedWrite(block: () -> T): T = try {
    block()
} catch (e: TagWriteException) {
    throw e
} catch (e: Exception) {
    throw TagWriteException("Cannot safely write tags", e)
}

private fun Path.sync() = FileChannel.open(this, StandardOpenOption.WRITE).use { it.force(true) }

private fun Path.digest(): ByteArray {
    val md = MessageDigest.getInstance("SHA-256")
    Files.newInputStream(this, NOFOLLOW_LINKS).use { input ->
        val buf = ByteArray(65536)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
    }
    return md.digest()
}

internal fun RandomAccessFile.copyTo(out: RandomAccessFile, length: Long = length() - filePointer) {
    require(length >= 0 && length <= length() - filePointer)
    var left = length
    while (left > 0) {
        val n = channel.transferTo(filePointer, left, out.channel)
        require(n > 0)
        seek(filePointer + n)
        left -= n
    }
}
