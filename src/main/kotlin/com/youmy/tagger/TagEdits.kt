package com.youmy.tagger

/** Collect only touched fields. An empty list removes the corresponding frame/comment. */
internal class TagEdits(val patch: TagWritePatch, before: AudioTagData) {
    val frames = mutableMapOf<String, List<String>>()
    val comments = mutableMapOf<String, List<String>>()
    private val checks = mutableListOf<(AudioTagData) -> Boolean>()

    init {
        require(!patch.clearExisting && patch.replayGain == null && patch.musicBrainz == null)
        fun field(id: String, keys: String, values: List<String>?, get: (AudioTagData) -> List<String>) {
            if (values == null) return
            require(values.all { it.isNotBlank() && '\u0000' !in it })
            frames[id] = values
            keys.split('|').forEachIndexed { i, key -> comments[key] = if (i == 0) values else emptyList() }
            checks += { get(it) == values }
        }
        fun text(id: String, keys: String, value: String?, get: (AudioTagData) -> String?) =
            field(id, keys, value?.let { listOfNotNull(it.ifEmpty { null }) }) { listOfNotNull(get(it)) }

        with(patch) {
            text("TIT2", "TITLE", title, AudioTagData::title)
            text("TSOT", "TITLESORT", sortTitle, AudioTagData::sortTitle)
            text("TALB", "ALBUM", album, AudioTagData::album)
            text("TSOA", "ALBUMSORT", sortAlbum, AudioTagData::sortAlbum)
            field("TPE1", "ARTIST|ARTISTS", artists, AudioTagData::artists)
            field("TPE2", "ALBUMARTIST|ALBUM ARTIST", albumArtists, AudioTagData::albumArtists)
            field("TCON", "GENRE", genres, AudioTagData::genres)
            text("TSST", "DISCSUBTITLE|SETSUBTITLE", discSubtitle, AudioTagData::discSubtitle)
            text("TDRC", "DATE|YEAR", releaseDate, AudioTagData::releaseDate)
            text("TDOR", "ORIGINALDATE|ORIGINALYEAR", originalDate, AudioTagData::originalDate)
            text("COMM", "COMMENT|DESCRIPTION", comment, AudioTagData::comment)
            text("TIT1", "GROUPING|CONTENTGROUP", grouping, AudioTagData::grouping)
            text("TCMP", "COMPILATION", isCompilation?.let { if (it) "1" else "0" }) { if (it.isCompilation) "1" else "0" }

            fun number(key: NumberTag, value: Int?, old: Int?): Int? {
                require(value == null || (value > 0 && key !in clearNumbers))
                return if (key in clearNumbers) null else value ?: old
            }
            if (bpm != null || NumberTag.BPM in clearNumbers)
                text("TBPM", "BPM|TBPM", number(NumberTag.BPM, bpm, before.bpm)?.toString().orEmpty()) { it.bpm?.toString() }

            fun fraction(id: String, key: String, n: Int?, total: Int?, get: (AudioTagData) -> Pair<Int?, Int?>) {
                require(n == null || total == null || n <= total)
                frames[id] = if (total != null) listOf("${n ?: 0}/$total") else listOfNotNull(n?.toString())
                comments[key + "NUMBER"] = listOfNotNull(n?.toString())
                comments[key + "TOTAL"] = listOfNotNull(total?.toString())
                comments[key] = emptyList()
                comments["TOTAL" + key + "S"] = emptyList()
                checks += { get(it) == (n to total) }
            }
            if (trackNumber != null || trackTotal != null || NumberTag.TRACK in clearNumbers || NumberTag.TRACK_TOTAL in clearNumbers)
                fraction("TRCK", "TRACK", number(NumberTag.TRACK, trackNumber, before.trackNumber),
                    number(NumberTag.TRACK_TOTAL, trackTotal, before.trackTotal)) { it.trackNumber to it.trackTotal }
            if (discNumber != null || discTotal != null || NumberTag.DISC in clearNumbers || NumberTag.DISC_TOTAL in clearNumbers)
                fraction("TPOS", "DISC", number(NumberTag.DISC, discNumber, before.discNumber),
                    number(NumberTag.DISC_TOTAL, discTotal, before.discTotal)) { it.discNumber to it.discTotal }
            lyrics?.let { items ->
                require(items.size <= 1 && items.all { it.format != LyricsFormat.SYLT && it.language == "und" && it.description == null })
                field("USLT", "LYRICS|UNSYNCEDLYRICS|SYNCEDLYRICS", items.map { it.text }) { tags -> tags.lyrics.map { it.text } }
            }
            pictures?.let { items ->
                require(items.size <= 1 && items.all { it.pictureType == PictureType.FRONT_COVER && it.description == null &&
                    it.mimeType in setOf("image/jpeg", "image/png") && it.data.size in 1..16777216 })
                comments["METADATA_BLOCK_PICTURE"] = emptyList()
                checks += { tags -> tags.pictures.size == items.size && tags.pictures.zip(items).all { (a,b) ->
                    a.data.contentEquals(b.data) && a.pictureType == b.pictureType && a.mimeType == b.mimeType
                } }
            }
            require(checks.isNotEmpty())
        }
    }

    fun verify(tags: AudioTagData) = require(checks.all { it(tags) })
}
