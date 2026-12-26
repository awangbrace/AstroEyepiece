# AstroEyepiece Android (V0.1)

面向标准免驱 UVC 天文电子目镜的原生 Android 观测与采集工程，参考 Windows SharpCap 核心工作流实现。

## 目录结构
- `app/src/main/cpp/`：C++17 暗场/平场校准、星点三角形 RANSAC 对齐与 32-bit 浮点 Live Stacking（`live_stacker.*`）、异步环形缓冲 SER v3 写入器（`ser_writer.*`）及 JNI 桥接，已配置 Android 15/16 强制 16 KB 页对齐（`-Wl,-z,max-page-size=16384`）。
- `app/src/main/assets/shaders/yuyv_mtf_stretch.frag`：OpenGL ES 3.0 Fragment Shader（YUYV 4:2:2 零拷贝解码、白平衡、MTF 直方图拉伸、OLED 暗夜红光模式、电子十字分划板）。
- `app/src/main/java/com/astro/eyepiece/`：Kotlin JNI 封装、OpenGL ES 3.0 渲染器、Android 14+ 合规 USB OTG 控制器与 Jetpack Compose 全屏横屏观测 UI。

## 构建要求
1. Android Studio Meerkat / Narwhal 及以上，JDK 17，Android SDK 36，NDK `28.0.13004108`（或更新版本）。
2. 使用 Android Studio 打开 `AstroEyepieceAndroid` 目录同步 Gradle 即可编译。
3. 在 `MainActivity.kt` / `UvcEyepieceController.kt` 中将 `ernestp/AndroidUSBCamera` 的 `IPreviewDataCallBack.onPreviewData` 回调转发至 `controller.onUvcYuyvFrame(directBuffer, width, height)` 即可接入真机 UVC 视频流。
