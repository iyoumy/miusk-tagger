package page.yomy.tagger

enum class ContainerFormat(
    val extensions: Set<String>,
    val defaultMimeType: String,
) {
    MP3(setOf("mp3"), "audio/mpeg"),
    FLAC(setOf("flac"), "audio/flac"),
    MP4(setOf("m4a", "mp4", "m4b", "m4p", "alac"), "audio/mp4"),
    ADTS(setOf("aac"), "audio/aac"),
    OGG_VORBIS(setOf("ogg", "oga"), "audio/ogg"),
    OGG_OPUS(setOf("opus"), "audio/ogg; codecs=opus"),
    OGG_FLAC(setOf("oga"), "audio/ogg; codecs=flac"),
    WAV(setOf("wav", "wave"), "audio/wav"),
    DSF(setOf("dsf"), "audio/dsf"),
    UNKNOWN(emptySet(), "application/octet-stream"),
}

enum class AudioCodec(val defaultLossless: Boolean) {
    MP3(false),
    FLAC(true),
    AAC(false),
    ALAC(true),
    VORBIS(false),
    OPUS(false),
    PCM(true),
    DSD(true),
    UNKNOWN(false),
}
