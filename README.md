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

## Roadmap

- SafeTagWriter supports standard FLAC, MP3 (ID3v2.3/2.4) and RIFF WAV. Use SafeTagWriter.prepare(path, patch).use { it.commit() } to retain a sibling .miusk-*.bak and inspect it.backup. Call it.rollback() on downstream failure. Unsupported layouts, unverified values, clearExisting, ReplayGain and MusicBrainz edits fail closed. Pictures and lyrics replace their whole set (one front image and one plain or LRC text supported).
