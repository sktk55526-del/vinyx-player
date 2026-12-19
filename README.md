# Vinyx (留声)

Vinyx (留声) 是一款零广告、离线优先的发烧级无损音乐播放器，采用 **Rust 核心音频引擎 + Android Jetpack Compose 原生界面** 架构。

## 核心特性

- **Rust 48kHz 无损音频引擎**：支持 FLAC / WAV / MP3 / OGG / AAC / ALAC 等常见音频格式与高解析度解码，内置 10 段参量/图示 EQ、AutoEQ 预设与重采样管线。
- **CUE 分轨支持**：完整解析整轨无损音频与 `.cue` 分轨文件。
- **进阶播放控制**：A-B 复读、多播放队列管理、睡眠定时、无缝播放体验。
- **车机互联**：内置标准 Android `MediaLibraryService`，适配车机与蓝牙音频控制。
- **元数据与歌词**：支持离线内嵌标签与联网高清专辑封面、双语歌词匹配。
- **原生界面设计**：基于 Jetpack Compose 打造的简洁流畅交互体验。

## 项目架构

```text
.
├── rust-core/          # Rust 无损音频解码、DSP (10 段 EQ / AutoEQ) 与 JNI 桥接核心
├── android-app/        # Android Kotlin + Jetpack Compose 客户端与 MediaLibraryService
├── scripts/            # 交叉编译与构建脚本
└── version.json        # GitHub 自动更新清单
```

## 构建指南

### 1. 编译 Rust Android 动态库 (`.so`)

```powershell
.\scripts\build-android-rust.ps1
```

### 2. 构建 Android Debug APK

```powershell
cd android-app
.\gradlew.bat assembleDebug
```

构建产物位于 `android-app/app/build/outputs/apk/debug/app-debug.apk`。

## 自动更新

应用内置 GitHub 自动更新检查，版本清单地址：

```text
https://raw.githubusercontent.com/sktk55526-del/vinyx-player/main/version.json
```
