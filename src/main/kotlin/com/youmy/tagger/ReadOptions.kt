package com.youmy.tagger

data class ReadOptions(
    val readPictures: Boolean = true,
    val readLyrics: Boolean = true,
    val maxPictureBytes: Int = 16 * 1024 * 1024,
    val readCustomTags: Boolean = true,
    val readRawTags: Boolean = true,
    val maxCustomTagCount: Int = 256,
    /** UTF-8 output budget per map, including keys. Structured metadata is independent. */
    val maxTextBytes: Int = 1024 * 1024,
) {
    init {
        require(maxCustomTagCount >= 0 && maxTextBytes >= 0)
    }
}
