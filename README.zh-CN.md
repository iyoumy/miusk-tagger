# miusk-tagger

[English](./README.md) | **简体中文**

一个轻量级、零外部运行时依赖的纯 Kotlin JVM 音频元数据解析库。

## 核心特性

- **主流格式覆盖**：MP3（`ID3v2.2 / 2.3 / 2.4` + `ID3v1` + `Xing/VBRI`）、FLAC、Ogg Vorbis、Ogg Opus、Ogg FLAC、MP4 / M4A（`AAC` / `ALAC`）、裸 AAC（`ADTS`）、WAV（`RIFF/INFO` + `ID3`，含 `RF64` / `BW64`）以及 DSF。
- **Magic-byte 优先识别**：优先根据文件头 Magic-byte 判断容器格式，扩展名作为回退策略。
- **完整元数据模型**：支持多值艺术家与流派、参与者角色、ReplayGain、MusicBrainz ID、内嵌封面及内嵌歌词。
- **读取限制**：通过 `ReadOptions` 控制封面和歌词读取，单张封面默认上限为 16 MiB。

## 使用示例

```kotlin
import com.youmy.tagger.MiuskTagger
import java.nio.file.Path

val result = MiuskTagger.read(Path.of("/path/to/track.flac"))
println("${result.tags.title} - ${result.tags.artists.joinToString(" / ")}")
println("${result.properties.codec} ${result.properties.sampleRate}Hz ${result.properties.durationMs}ms")
```

可恢复的解析问题见 `result.warnings`。空文件或无法匹配读取器时，`MiuskTagger.read` 会抛出 `UnsupportedAudioFormatException`。

## 路线图

- SafeTagWriter 支持标准 FLAC、MP3（ID3v2.3/2.4）与 RIFF WAV。使用 SafeTagWriter.prepare(path, patch).use { it.commit() }，同目录保留 .miusk-*.bak，可通过 it.backup 获取路径。下游失败时调用 it.rollback()。不支持的结构、回读不符、全量清空、ReplayGain 和 MusicBrainz 修改会被拒绝。图片和歌词为整组替换，各支持一张正面封面和一份纯文本或 LRC。
