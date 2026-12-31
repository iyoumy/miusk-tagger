package page.yomy.tagger.internal

import java.nio.charset.Charset

internal object TagParsingUtils {
    private val YEAR_REGEX = Regex("""\b(1\d{3}|20\d{2}|21\d{2})(?:(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\d|3[01]))?\b""")
    private val LRC_TIMESTAMP_REGEX = Regex("""(?m)^\s*\[\d{1,3}:\d{2}(?:[.:]\d{1,3})?]""")
    private val REPLAYGAIN_DB_REGEX = Regex("""([+-]?(?:\d+(?:\.\d+)?|\.\d+))""")
    private val ID3_GENRE_REF_REGEX = Regex("""^\((\d+)\)""")

    val ID3V1_GENRES: Array<String> = arrayOf(
        "Blues", "Classic Rock", "Country", "Dance", "Disco", "Funk", "Grunge", "Hip-Hop",
        "Jazz", "Metal", "New Age", "Oldies", "Other", "Pop", "R&B", "Rap",
        "Reggae", "Rock", "Techno", "Industrial", "Alternative", "Ska", "Death Metal", "Pranks",
        "Soundtrack", "Euro-Techno", "Ambient", "Trip-Hop", "Vocal", "Jazz+Funk", "Fusion", "Trance",
        "Classical", "Instrumental", "Acid", "House", "Game", "Sound Clip", "Gospel", "Noise",
        "Alternative Rock", "Bass", "Soul", "Punk", "Space", "Meditative", "Instrumental Pop", "Instrumental Rock",
        "Ethnic", "Gothic", "Darkwave", "Techno-Industrial", "Electronic", "Pop-Folk", "Eurodance", "Dream",
        "Southern Rock", "Comedy", "Cult", "Gangsta", "Top 40", "Christian Rap", "Pop/Funk", "Jungle",
        "Native US", "Cabaret", "New Wave", "Psychedelic", "Rave", "Showtunes", "Trailer", "Lo-Fi",
        "Tribal", "Acid Punk", "Acid Jazz", "Polka", "Retro", "Musical", "Rock & Roll", "Hard Rock",
        "Folk", "Folk-Rock", "National Folk", "Swing", "Fast Fusion", "Bebop", "Latin", "Revival",
        "Celtic", "Bluegrass", "Avantgarde", "Gothic Rock", "Progressive Rock", "Psychedelic Rock", "Symphonic Rock", "Slow Rock",
        "Big Band", "Chorus", "Easy Listening", "Acoustic", "Humour", "Speech", "Chanson", "Opera",
        "Chamber Music", "Sonata", "Symphony", "Booty Bass", "Primus", "Porn Groove", "Satire", "Slow Jam",
        "Club", "Tango", "Samba", "Folklore", "Ballad", "Power Ballad", "Rhythmic Soul", "Freestyle",
        "Duet", "Punk Rock", "Drum Solo", "Acapella", "Euro-House", "Dance Hall", "Goa", "Drum & Bass",
        "Club-House", "Hardcore", "Terror", "Indie", "BritPop", "Negerpunk", "Polsk Punk", "Beat",
        "Christian Gangsta Rap", "Heavy Metal", "Black Metal", "Crossover", "Contemporary Christian", "Christian Rock", "Merengue", "Salsa",
        "Thrash Metal", "Anime", "JPop", "Synthpop", "Abstract", "Art Rock", "Baroque", "Bhangra",
        "Big Beat", "Breakbeat", "Chillout", "Downtempo", "Dub", "EBM", "Eclectic", "Electro",
        "Electroclash", "Emo", "Experimental", "Garage", "Global", "IDM", "Illbient", "Industro-Goth",
        "Jam Band", "Krautrock", "Leftfield", "Lounge", "Math Rock", "New Romantic", "Nu-Breakz", "Post-Punk",
        "Post-Rock", "Psytrance", "Shoegaze", "Space Rock", "Trop Rock", "World Music", "Neoclassical", "Audiobook",
        "Audio Theatre", "Neue Deutsche Welle", "Podcast", "Indie-Rock", "G-Funk", "Dubstep", "Garage Rock", "Psybient",
    )

    fun samplesToDurationMs(samples: Long, rate: Long): Long {
        if (samples <= 0L || rate <= 0L) return 0L
        val wholeSeconds = samples / rate
        val remainderMs = ((samples % rate) * 1000L) / rate
        val maxWholeSeconds = Long.MAX_VALUE / 1000L
        if (wholeSeconds > maxWholeSeconds ||
            (wholeSeconds == maxWholeSeconds && remainderMs > Long.MAX_VALUE - maxWholeSeconds * 1000L)
        ) {
            return Long.MAX_VALUE
        }
        return wholeSeconds * 1000L + remainderMs
    }

    fun parseFraction(raw: String?): Pair<Int?, Int?> {
        val cleaned = raw?.trim().orEmpty()
        if (cleaned.isEmpty()) return null to null
        val slash = cleaned.indexOf('/')
        return if (slash >= 0) {
            val num = cleaned.substring(0, slash).trim().toIntOrNull()?.takeIf { it >= 0 }
            val total = cleaned.substring(slash + 1).trim().toIntOrNull()?.takeIf { it > 0 }
            num to total
        } else {
            cleaned.toIntOrNull()?.takeIf { it >= 0 } to null
        }
    }

    fun extractYear(dateStr: String?): Int? {
        if (dateStr.isNullOrBlank()) return null
        return YEAR_REGEX.find(dateStr)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    fun parseReplayGainDb(raw: String?): Double? {
        if (raw.isNullOrBlank()) return null
        val match = REPLAYGAIN_DB_REGEX.find(raw.trim()) ?: return null
        return match.groupValues[1].toDoubleOrNull()?.takeIf { it.isFinite() }
    }

    fun parseDoubleSafe(raw: String?): Double? {
        if (raw.isNullOrBlank()) return null
        return raw.trim().toDoubleOrNull()?.takeIf { it.isFinite() }
    }

    fun parseBoolFlag(raw: String?): Boolean {
        val value = raw?.trim()?.lowercase().orEmpty()
        return value == "1" || value == "true" || value == "yes"
    }

    fun detectSyncedLyrics(text: String): Boolean = LRC_TIMESTAMP_REGEX.containsMatchIn(text)

    /** Resolves ID3v1 references such as "17", "(17)", "(51)(39)" and "(17)Alt Rock", where text refines the last code. */
    fun resolveId3Genres(raw: String): List<String> {
        var rest = raw.trim()
        parseId3v1Genre(rest.toIntOrNull() ?: -1)?.let { return listOf(it) }

        val genres = mutableListOf<String>()
        while (true) {
            val match = ID3_GENRE_REF_REGEX.find(rest) ?: break
            genres += parseId3v1Genre(match.groupValues[1].toIntOrNull() ?: -1) ?: break
            rest = rest.substring(match.range.last + 1).trim()
        }
        return if (rest.isEmpty()) genres else genres.dropLast(1) + rest
    }

    fun parseId3v1Genre(code: Int): String? =
        ID3V1_GENRES.getOrNull(code)

    fun decodeText(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
        charset: Charset = Charsets.ISO_8859_1,
    ): String {
        if (offset < 0 || offset >= bytes.size || length <= 0) return ""
        val clampedLength = minOf(length, bytes.size - offset)
        val trimmedLen = if (charset.name().startsWith("UTF-16", ignoreCase = true)) {
            trimTrailingUtf16Nulls(bytes, offset, clampedLength)
        } else {
            trimTrailingNulls(bytes, offset, clampedLength)
        }
        if (trimmedLen <= 0) return ""
        return String(bytes, offset, trimmedLen, charset)
    }

    private fun trimTrailingNulls(bytes: ByteArray, offset: Int, length: Int): Int {
        var end = offset + length
        while (end > offset && bytes[end - 1].toInt() == 0) {
            end--
        }
        return end - offset
    }

    private fun trimTrailingUtf16Nulls(bytes: ByteArray, offset: Int, length: Int): Int {
        var end = offset + length
        if (((end - offset) and 1) == 1 && end > offset && bytes[end - 1].toInt() == 0) {
            end--
        }
        while (end - offset >= 2 && bytes[end - 1].toInt() == 0 && bytes[end - 2].toInt() == 0) {
            end -= 2
        }
        return end - offset
    }
}
