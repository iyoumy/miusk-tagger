# miusk-tagger

**English** | [简体中文](./README.zh-CN.md)

A lightweight, pure-Kotlin JVM 21 audio metadata reading library with zero external runtime dependencies.

## Features

- **Format coverage**: MP3 (`ID3v2.2 / 2.3 / 2.4` + `ID3v1` + `Xing/VBRI`), FLAC, Ogg Vorbis, Ogg Opus, MP4 / M4A (`AAC` / `ALAC`), WAV (`RIFF/INFO` + `ID3`), and DSF.
- **Magic-byte detection**: Detects containers from header bytes first, with file-extension fallback.
- **CJK-friendly encoding fallback**: Strict `UTF-8` probing and scored fallback decoding (`GB18030`, `Big5`, `Shift_JIS`) for legacy Latin-1 ID3 tags.
- **Rich metadata**: Multi-value artists/genres, credits & contributor roles, ReplayGain, MusicBrainz IDs, embedded pictures, and embedded lyrics.
- **Safe bounded parsing**: Uses `FileChannel` with strict size caps so malformed files emit `TagWarning` entries instead of crashing or exhausting memory.

## Usage

```kotlin
import com.youmy.tagger.MiuskTagger
import java.nio.file.Path

val result = MiuskTagger.read(Path.of("/path/to/track.flac"))
println("${result.tags.title} - ${result.tags.artists.joinToString(" / ")}")
println("${result.properties.codec} ${result.properties.sampleRate}Hz ${result.properties.durationMs}ms")
```

## Roadmap

- Phase 1 (current): Read-only metadata & technical properties engine.
- Phase 2 (planned): Safe atomic write-back implementation for `AudioMetadataWriter` (`TagWriteContract.kt`).
