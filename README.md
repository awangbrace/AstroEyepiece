# AstroEyepiece Android (v1.2.5)

面向标准免驱 UVC 天文电子目镜的原生 Android 观测与采集工程，参考 Windows SharpCap 核心工作流实现。

## 主要功能
- **UVC 免驱接入**：基于 `ernestp/AndroidUSBCamera`（`libausbc` / `libuvc` 3.6.0）支持 NV21 / YUYV / MJPEG 预览与多分辨率切换，自动重连与带宽受限回退。
- **实时 GPU 渲染与拉伸**：OpenGL ES 3.0 Fragment Shader 支持缩放/平移/翻转/90° 旋转、白平衡、MTF 非线性直方图拉伸、OLED 暗夜红光模式与屏幕空间电子十字分划板。
- **深空实时叠加与校准（C++17 / NDK）**：Master Dark 暗场与 Master Flat 平场校准、带 NMS 去重的星点质心检测与 FWHM 质量过滤、三角形哈希 + RANSAC 2D 刚体配准与 32-bit 浮点累加。
- **辅助对焦与实时直方图**：点按 4×/8× 像素放大窗、星点 FWHM / 月面边缘锐度双曲线追踪、256-bin Log 实时直方图。
- **拍照与录像**：
  - PNG 单帧抓拍（保存至相册 `Pictures/AstroEyepiece`）
  - 硬件加速 H.264 MP4 录像（保存至相册 `Movies/AstroEyepiece`，支持按帧数/时长自动停止）
  - 异步环形缓冲 SER v3 无损录像（SAF `ParcelFileDescriptor` 写入，支持 64 位偏移 >2 GB 文件与 UTC 时间戳尾部）
- **双模语音快门**：优先使用系统 / 端侧 `SpeechRecognizer` 关键词识别，异常时自动降级为本地 `AudioRecord` 声控/拍手快门。
- **场景预设与调试日志**：普通 / 行星 / 月面 / 深空持久化预设（`SharedPreferences`）及应用内实时调试日志面板。

## 目录结构
- `app/src/main/cpp/`：C++17 Live Stacking 与校准（`live_stacker.*`）、异步 SER v3 写入器（`ser_writer.*`）及 JNI 桥接（`astro_isp_jni.cpp`、`ser_writer_jni.cpp`），已启用 `_FILE_OFFSET_BITS=64` 与 Android 15/16 16 KB 页对齐。
- `app/src/main/assets/shaders/yuyv_mtf_stretch.frag`：OpenGL ES 3.0 Fragment Shader。
- `app/src/main/java/com/astro/eyepiece/`：
  - `MainActivity.kt`：沉浸式横屏入口、权限管理、PNG 拍照与 SAF 文档创建。
  - `camera/`：`UvcEyepieceController.kt`、`AstroPresetStore.kt`。
  - `isp/`：`AstroIspBridge.kt`（Live Stacking、校准、直方图与 ROI 对焦分析 JNI 封装）。
  - `recorder/`：`Mp4VideoRecorder.kt`（会话隔离 MediaCodec/MediaMuxer 录像）、`SerRecorderBridge.kt`。
  - `renderer/`：`AstroGlRenderer.kt`。
  - `ui/`：`EyepieceViewerScreen.kt`（Jetpack Compose 观测界面与拍摄指南）。
  - `voice/`：`VoiceShutterController.kt`。
  - `debug/`：`AstroDebugLogger.kt`。

## 构建要求
1. Android Studio Meerkat / Narwhal 及以上，JDK 17，Android SDK 36，Build Tools `36.0.0`，NDK `28.0.13004108`，CMake `3.22.1`。
2. 使用 Android Studio 打开仓库根目录同步 Gradle 即可编译（签名参数可通过环境变量 `ASTRO_STORE_FILE` / `ASTRO_STORE_PASSWORD` / `ASTRO_KEY_ALIAS` / `ASTRO_KEY_PASSWORD` 或 `local.properties` 配置）。
3. 仓库暂未包含 Gradle Wrapper（`gradlew` / `gradle/wrapper/`），在 Android Studio 中同步或本地执行 `gradle wrapper` 即可生成。
