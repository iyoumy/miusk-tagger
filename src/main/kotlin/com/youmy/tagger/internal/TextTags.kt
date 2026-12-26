package com.youmy.tagger.internal

import com.youmy.tagger.AudioTagData
import com.youmy.tagger.ReadOptions
import com.youmy.tagger.TagWarning

/** Shared text extensions. Readers decide which keys have already been mapped natively. */
internal class TextTags(private val options: ReadOptions, private val warnings: MutableList<TagWarning>) {
    private val standard = mutableMapOf<String, String>()
    private val custom = linkedMapOf<String, MutableList<String>>()
    private val raw = linkedMapOf<String, MutableList<String>>()
    private var rawRemaining = options.maxTextBytes
    private var customRemaining = options.maxTextBytes
    private var truncated = false

    fun raw(key: String, values: List<String>) {
        if (options.readRawTags) append(raw, key, values)
    }

    fun native(key: String, values: List<String>) {
        val name = when (key) {
            "TSOP", "soar" -> "ARTISTSORT"
            "TSO2", "soaa" -> "ALBUMARTISTSORT"
            "TSRC", "TRC" -> "ISRC"
            "TPUB", "TPB" -> "LABEL"
            "TCOP", "TCR", "cprt", "©cpy", "ICOP" -> "COPYRIGHT"
            "TLAN", "TLA", "ILNG" -> "LANGUAGE"
            "TMOO" -> "MOOD"
            "TENC", "TEN", "©too", "ISFT" -> "ENCODEDBY"
            else -> key
        }
        field(name, values)
    }

    fun field(key: String, values: List<String>) {
        val name = when (key) {
            "ARTISTSORT", "ARTIST_SORT", "ARTIST SORT" -> "sortArtist"
            "ALBUMARTISTSORT", "ALBUM ARTIST SORT", "ALBUM_ARTIST_SORT" -> "sortAlbumArtist"
            "ISRC" -> "isrc"
            "LABEL", "PUBLISHER", "ORGANIZATION" -> "label"
            "CATALOGNUMBER", "CATALOG NUMBER", "CATALOG_NUMBER" -> "catalogNumber"
            "COPYRIGHT" -> "copyright"
            "LANGUAGE" -> "language"
            "RELEASECOUNTRY", "RELEASE COUNTRY", "MUSICBRAINZ_ALBUMRELEASECOUNTRY" -> "releaseCountry"
            "RELEASETYPE", "RELEASE TYPE", "MUSICBRAINZ_ALBUMTYPE", "MUSICBRAINZ ALBUM TYPE" -> "releaseType"
            "BARCODE" -> "barcode"
            "MOOD" -> "mood"
            "ACOUSTID_ID", "ACOUSTID ID", "ACOUSTID" -> "acoustId"
            "ENCODEDBY", "ENCODED_BY", "ENCODER" -> "encodedBy"
            else -> {
                if (options.readCustomTags) append(custom, key.uppercase(), values)
                return
            }
        }
        values.firstOrNull { it.isNotBlank() }?.let { standard.putIfAbsent(name, it.trim()) }
    }

    private fun append(target: MutableMap<String, MutableList<String>>, key: String, values: List<String>) {
        if (values.isEmpty() || key.isBlank()) return
        val isCustom = target === custom
        if (isCustom && key !in custom && custom.size >= options.maxCustomTagCount) return warn()
        var remaining = if (isCustom) customRemaining else rawRemaining
        if (key.length > options.maxTextBytes) return warn()
        var cost = if (key in target) 0 else key.toByteArray().size
        for (value in values) {
            if (value.isEmpty()) continue
            if (value.length > remaining - cost) return warn()
            val bytes = value.toByteArray().size
            if (bytes > remaining - cost) return warn()
            remaining -= cost + bytes
            if (isCustom) customRemaining = remaining else rawRemaining = remaining
            cost = 0
            target.getOrPut(key) { mutableListOf() } += value
        }
    }

    private fun warn() {
        if (!truncated) warnings += TagWarning("TEXT_TAG_LIMIT", "Text tag output limit reached")
        truncated = true
    }

    fun applyTo(tags: AudioTagData): AudioTagData = tags.copy(
        rawTags = raw,
        customTags = custom,
        sortArtist = tags.sortArtist ?: standard["sortArtist"],
        sortAlbumArtist = tags.sortAlbumArtist ?: standard["sortAlbumArtist"],
        isrc = tags.isrc ?: standard["isrc"],
        label = tags.label ?: standard["label"],
        catalogNumber = tags.catalogNumber ?: standard["catalogNumber"],
        copyright = tags.copyright ?: standard["copyright"],
        language = tags.language ?: standard["language"],
        releaseCountry = tags.releaseCountry ?: standard["releaseCountry"],
        releaseType = tags.releaseType ?: standard["releaseType"],
        barcode = tags.barcode ?: standard["barcode"],
        mood = tags.mood ?: standard["mood"],
        acoustId = tags.acoustId ?: standard["acoustId"],
        encodedBy = tags.encodedBy ?: standard["encodedBy"],
    )
}
