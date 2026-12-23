# miusk-tagger

[English](./README.md) | **简体中文**

一个轻量级、零外部运行时依赖的纯 Kotlin JVM 21 音频元数据解析库。

## 核心特性

- **主流格式覆盖**：MP3（`ID3v2.2 / 2.3 / 2.4` + `ID3v1` + `Xing/VBRI`）、FLAC、Ogg Vorbis、Ogg Opus、MP4 / M4A（`AAC` / `ALAC`）、WAV（`RIFF/INFO` + `ID3`）以及 DSF。
- **Magic-byte 优先识别**：优先根据文件头 Magic-byte 判断容器格式，扩展名作为回退策略。
- **CJK 友好**：针对旧版 Latin-1 ID3 标签，优先进行严格 `UTF-8` 探测，并按评分回退解码 `GB18030`、`Big5` 与 `Shift_JIS`。
- **完整元数据模型**：支持多值艺术家与流派、参与者角色、ReplayGain、MusicBrainz ID、内嵌封及内嵌歌词。
- **安全边界控制**：基于 `FileChannel` 与严格尺寸上限解析，遇到畸形或超大文件时通过 `TagWarning` 降级报告，避免 OOM 或崩溃。

## 使用示例

```kotlin
import com.youmy.tagger.MiuskTagger
import java.nio.file.Path

val result = MiuskTagger.read(Path.of("/path/to/track.flac"))
println("${result.tags.title} - ${result.tags.artists.joinToString(" / ")}")
println("${result.properties.codec} ${result.properties.sampleRate}Hz ${result.properties.durationMs}ms")
```

## 路线图

- 第一阶段（当前）：高性能只读元数据与音频技术参数解析引擎。
- 第二阶段（规划）：基于 `AudioMetadataWriter`（`TagWriteContract.kt`）的安全原子标签写回实现。
