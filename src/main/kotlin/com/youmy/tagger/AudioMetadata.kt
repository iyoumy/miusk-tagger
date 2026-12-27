package com.youmy.tagger

data class AudioProperties(
    val durationMs: Long,
    val bitrateKbps: Int,
    val sampleRate: Int? = null,
    val bitDepth: Int? = null,
    val channels: Int? = null,
    val containerFormat: ContainerFormat = ContainerFormat.UNKNOWN,
    val codec: AudioCodec = AudioCodec.UNKNOWN,
    val mimeType: String = containerFormat.defaultMimeType,
    val isLossless: Boolean = codec.defaultLossless,
)

data class ReplayGainInfo(
    val trackGainDb: Double? = null,
    val trackPeak: Double? = null,
    val albumGainDb: Double? = null,
    val albumPeak: Double? = null,
)

data class MusicBrainzIds(
    val recordingId: String? = null,
    val trackId: String? = null,
    val releaseId: String? = null,
    val releaseGroupId: String? = null,
    val artistIds: List<String> = emptyList(),
    val albumArtistIds: List<String> = emptyList(),
)

enum class CreditRole {
    ARTIST,
    ALBUM_ARTIST,
    COMPOSER,
    LYRICIST,
    PRODUCER,
    ARRANGER,
    PERFORMER,
    MIXER,
    CONDUCTOR,
    REMIXER,
}

data class CreditEntry(
    val name: String,
    val role: CreditRole,
    val subRole: String? = null,
)

enum class PictureType(val id3Code: Int) {
    OTHER(0),
    FILE_ICON(1),
    OTHER_FILE_ICON(2),
    FRONT_COVER(3),
    BACK_COVER(4),
    LEAFLET_PAGE(5),
    MEDIA(6),
    LEAD_ARTIST(7),
    ARTIST(8),
    CONDUCTOR(9),
    BAND(10),
    COMPOSER(11),
    LYRICIST(12),
    RECORDING_LOCATION(13),
    DURING_RECORDING(14),
    DURING_PERFORMANCE(15),
    MOVIE_SCREEN_CAPTURE(16),
    BRIGHT_COLOURED_FISH(17),
    ILLUSTRATION(18),
    BAND_LOGOTYPE(19),
    PUBLISHER_LOGOTYPE(20),
    ;

    companion object {
        private val byCode = entries.associateBy { it.id3Code }

        fun fromCode(code: Int): PictureType = byCode[code] ?: OTHER
    }
}

data class EmbeddedPicture(
    val mimeType: String,
    val pictureType: PictureType,
    val description: String? = null,
    val data: ByteArray,
    val width: Int? = null,
    val height: Int? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EmbeddedPicture) return false
        return mimeType == other.mimeType &&
            pictureType == other.pictureType &&
            description == other.description &&
            width == other.width &&
            height == other.height &&
            data.contentEquals(other.data)
    }

    override fun hashCode(): Int {
        var result = mimeType.hashCode()
        result = 31 * result + pictureType.hashCode()
        result = 31 * result + (description?.hashCode() ?: 0)
        result = 31 * result + (width ?: 0)
        result = 31 * result + (height ?: 0)
        result = 31 * result + data.contentHashCode()
        return result
    }
}

enum class LyricsFormat {
    PLAIN,
    LRC,
    SYLT,
}

data class EmbeddedLyrics(
    val language: String = "und",
    val description: String? = null,
    val text: String,
    val isSynced: Boolean,
    val format: LyricsFormat,
)

data class AudioTagData(
    val title: String? = null,
    val sortTitle: String? = null,
    val album: String? = null,
    val sortAlbum: String? = null,
    /** Individual artists: the dedicated `ARTISTS` tag when present, otherwise the plain artist tag values. */
    val artists: List<String> = emptyList(),
    /** Artist credit exactly as tagged (e.g. "A feat. B"); null when the plain artist tag is absent or multi-valued. */
    val displayArtist: String? = null,
    val albumArtists: List<String> = emptyList(),
    val credits: List<CreditEntry> = emptyList(),
    val genres: List<String> = emptyList(),
    val trackNumber: Int? = null,
    val trackTotal: Int? = null,
    val discNumber: Int? = null,
    val discTotal: Int? = null,
    val discSubtitle: String? = null,
    val year: Int? = null,
    val releaseDate: String? = null,
    val originalYear: Int? = null,
    val originalDate: String? = null,
    val isCompilation: Boolean = false,
    val bpm: Int? = null,
    val comment: String? = null,
    val grouping: String? = null,
    val replayGain: ReplayGainInfo = ReplayGainInfo(),
    val musicBrainz: MusicBrainzIds = MusicBrainzIds(),
    val pictures: List<EmbeddedPicture> = emptyList(),
    val lyrics: List<EmbeddedLyrics> = emptyList(),
    /** Format-specific text keys, not a lossless representation of the file. */
    val rawTags: Map<String, List<String>> = emptyMap(),
    /** Unmapped text fields with normalized keys and values in file order. */
    val customTags: Map<String, List<String>> = emptyMap(),
    val sortArtist: String? = null,
    val sortAlbumArtist: String? = null,
    val isrc: String? = null,
    val label: String? = null,
    val catalogNumber: String? = null,
    val copyright: String? = null,
    val language: String? = null,
    val releaseCountry: String? = null,
    val releaseType: String? = null,
    val barcode: String? = null,
    val mood: String? = null,
    val acoustId: String? = null,
    val encodedBy: String? = null,
)

data class TagWarning(
    val code: String,
    val message: String,
)

data class AudioMetadataResult(
    val properties: AudioProperties,
    val tags: AudioTagData,
    val warnings: List<TagWarning> = emptyList(),
)
