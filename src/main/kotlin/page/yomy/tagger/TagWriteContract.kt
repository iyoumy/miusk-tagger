package page.yomy.tagger

import java.nio.file.Path

/**
 * Atomic metadata write-back. An empty string clears a text field.
 * Null properties mean "leave unchanged"; non-null empty lists clear that multi-valued field.
 */
data class TagWritePatch(
    val title: String? = null,
    val sortTitle: String? = null,
    val album: String? = null,
    val sortAlbum: String? = null,
    val artists: List<String>? = null,
    val albumArtists: List<String>? = null,
    val genres: List<String>? = null,
    val trackNumber: Int? = null,
    val trackTotal: Int? = null,
    val discNumber: Int? = null,
    val discTotal: Int? = null,
    val discSubtitle: String? = null,
    val releaseDate: String? = null,
    val originalDate: String? = null,
    val isCompilation: Boolean? = null,
    val bpm: Int? = null,
    val comment: String? = null,
    val grouping: String? = null,
    val replayGain: ReplayGainInfo? = null,
    val musicBrainz: MusicBrainzIds? = null,
    val pictures: List<EmbeddedPicture>? = null,
    val lyrics: List<EmbeddedLyrics>? = null,
    val clearExisting: Boolean = false,
    val clearNumbers: Set<NumberTag> = emptySet(),
)

class TagWriteException(
    message: String,
    cause: Throwable? = null,
    val code: String? = null,
) : RuntimeException(message, cause)

interface AudioMetadataWriter {
    val writableExtensions: Set<String>

    fun write(path: Path, patch: TagWritePatch)
}

enum class NumberTag { TRACK, TRACK_TOTAL, DISC, DISC_TOTAL, BPM }
