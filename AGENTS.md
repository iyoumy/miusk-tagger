# miusk-tagger — Agent Guide

## 定位

`miusk-tagger` 是纯 Kotlin JVM 音频元数据引擎，零外部运行时依赖。它既是 `Miusk` 的 Gradle 子模块，也是独立的 Git Submodule 仓库 `imyomy/miusk-tagger`。

## 目录结构

```text
miusk-tagger/
├── AGENTS.md
├── build.gradle.kts                     # 纯 Kotlin JVM 配置，无第三方运行时依赖
├── settings.gradle.kts                  # 独立构建入口
├── gradle/
│   └── libs.versions.toml               # 独立版本目录，锁定 Kotlin 版本
└── src/main/kotlin/page/yomy/tagger/
    ├── AudioTagger.kt                   # MiuskTagger 统一入口与 AudioFormatReader SPI
    ├── AudioFormat.kt                   # ContainerFormat 与 AudioCodec 定义
    ├── AudioMetadata.kt                 # 音频属性、标签、封面、歌词、告警模型
    ├── ReadOptions.kt                   # 读取开关与封面大小上限配置
    ├── TagWriteContract.kt              # 第二阶段标签写回契约
    ├── format/                          # 格式解析器：Id3v2Parser / Mp3 / Flac / Ogg / Mp4 / Adts / Wav / Dsf
    └── internal/                        # 底层工具：ChannelReader / ImageSniffer / TagParsingUtils / VorbisCommentMapper 等
```

## 构建与校验命令

从主仓库根目录执行：

```bash
sh ./gradlew :miusk-tagger:compileKotlin --no-daemon      # 作为主项目子模块编译
sh ./gradlew -p miusk-tagger test --no-daemon             # 独立模式测试
sh ./gradlew :miusk-tagger:test --no-daemon               # 主项目中的标签库测试
```

## 开发红线

1. **零外部运行时依赖**
   只使用 Kotlin 标准库和 JDK 标准 API。禁止引入 Ktor、Exposed、SLF4J、序列化框架或 `javax.imageio.ImageIO`。图片尺寸解析统一走 `ImageSniffer`。
2. **禁止在 `build.gradle.kts` 硬编码版本**
   依赖和插件版本统一写在 `gradle/libs.versions.toml`。调整 Kotlin 版本时，同步保持与根仓库 `gradle/libs.versions.toml` 一致，防止子模块模式和独立模式构建不一致。
3. **二进制解析必须做边界保护**
   文件内读出的任意长度、偏移、帧数都不可信，必须先对照剩余字节和上限做校验。封面尺寸受 `ReadOptions.maxPictureBytes` 限制。遇到损坏帧或截断块时写入 `TagWarning` 并降级跳过，不得抛 OOM 或陷入死循环。
4. **格式探测与复用规则**
   - `DefaultAudioTagger` 读取文件头最多 32 字节。如有前置 ID3v2，先在标签后探测 FLAC 和 ADTS，再按文件头、扩展名依次回退。`Mp3Reader` 必须排在最后，避免裸帧同步误判其他格式。
   - 调整探测逻辑时在 `AudioTaggerDispatchTest` 通过 `MiuskTagger.read` 验证分派。新增扩展名时同步检查 `supportedExtensions`，主项目扫描器用它筛选文件。
   - ID3v1、ID3v2 与 WAV RIFF INFO 文本统一走 `TagParsingUtils.decodeText`，按协议声明的字符集直接解码（不做非标准旧编码猜测回退）。
   - FLAC 与 Ogg 共用 `VorbisCommentMapper`、`FlacPictureBlockParser` 和 `FlacStreamInfo`；MP3、ADTS、WAV、DSF 共用 `Id3v2Parser`。不要复制粘贴解析逻辑。
5. **只读与写回边界**
   维护 SafeTagWriter 及其他 `AudioMetadataWriter` 时必须沿用 `TagWriteContract.kt` 的契约，并采用临时文件写入、回读校验、原子替换的流程，严禁直接原地覆盖音频文件。

## 与主仓库协作

- 修改公开 API 后，同步检查主仓库 `src/main/kotlin/page/yomy/library/scanner/LibraryScannerEngine.kt` 及相关调用方，并运行主仓库编译和测试。
- 本目录是独立 Git Submodule：变更需在 `miusk-tagger/` 内独立提交和推送，再回到主仓库提交 submodule 指针更新。不要破坏 `.git` 链接，也不要把构建产物提交进仓库。
- 保持主仓库 `Dockerfile` 的 `COPY miusk-tagger ./miusk-tagger` 和 `.dockerignore` 对本目录的放行规则。
