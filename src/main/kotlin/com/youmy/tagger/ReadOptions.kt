package com.youmy.tagger

data class ReadOptions(
    val readPictures: Boolean = true,
    val readLyrics: Boolean = true,
    val maxPictureBytes: Int = 16 * 1024 * 1024,
    val fallbackCharsets: List<String> = listOf("GB18030", "Big5", "Shift_JIS"),
)
