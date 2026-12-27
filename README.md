# miusk-tagger

**English** | [简体中文](./README.zh-CN.md)

A lightweight, pure-Kotlin JVM audio metadata reading library with zero external runtime dependencies.

## Features

- **Format coverage**: MP3 (`ID3v2.2 / 2.3 / 2.4` + `ID3v1` + `Xing/VBRI`), FLAC, Ogg Vorbis, Ogg Opus, Ogg FLAC, MP4 / M4A (`AAC` / `ALAC`), raw AAC (`ADTS`), WAV (`RIFF/INFO` + `ID3`, including `RF64` / `BW64`), and DSF.
- **Magic-byte detection**: Detects containers from header bytes first, with file-extension fallback.
- **Rich metadata**: Multi-value artists/genres, credits & contributor roles, ReplayGain, MusicBrainz IDs, embedded pictures, and embedded lyrics.
- **Read options** — Use `ReadOptions` to skip pictures or lyrics. The default size limit per picture is 16 MiB.

## Usage

```kotlin
import com.youmy.tagger.MiuskTagger
import java.nio.file.Path

val result = MiuskTagger.read(Path.of("/path/to/track.flac"))
println("${result.tags.title} - ${result.tags.artists.joinToString(" / ")}")
println("${result.properties.codec} ${result.properties.sampleRate}Hz ${result.properties.durationMs}ms")
```

Check `result.warnings` for recoverable parsing issues. `MiuskTagger.read` throws `UnsupportedAudioFormatException` for empty files or when no reader matches.

## Text metadata

`AudioTagData` includes artist and album artist sort names, ISRC, label, catalog number, copyright, language, release country and type, barcode, mood, AcoustID and encoder. Each scalar uses the first nonblank value. Available fields depend on the container.

`customTags` holds unmapped text values in file order. For example, ID3 `TXXX:MY_TAG`, Vorbis `MY_TAG`, MP4 iTunes freeform `MY_TAG` and indexed MP4 `mdta` text all expose `customTags["MY_TAG"]`. Names are uppercased. Other MP4 freeform vendors retain a `VENDOR:NAME` prefix. WAV INFO uses four-character keys.

`rawTags` exposes selected format-specific text keys for diagnostics. It cannot reconstruct a file. Both maps default to enabled. Set `ReadOptions(readRawTags = false)` or `readCustomTags = false` independently. The default limits are 256 distinct custom keys (`maxCustomTagCount`) and 1 MiB of UTF-8 keys and values per map (`maxTextBytes`). Check for `TEXT_TAG_LIMIT` before treating a missing field as deleted. These limits govern map output only.

## Roadmap

- SafeTagWriter supports standard FLAC, MP3 (ID3v2.3/2.4) and RIFF WAV. Use SafeTagWriter.prepare(path, patch).use { it.commit() } to retain a sibling .miusk-*.bak and inspect it.backup. Call it.rollback() on downstream failure. Unsupported layouts, unverified values, clearExisting, ReplayGain and MusicBrainz edits fail closed. Pictures and lyrics replace their whole set (one front image and one plain or LRC text supported).
