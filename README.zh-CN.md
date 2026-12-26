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

- 第一阶段（当前）：高性能只读元数据与音频技术参数解析引擎。
- 第二阶段（规划）：基于 `AudioMetadataWriter`（`TagWriteContract.kt`）的安全原子标签写回实现。
