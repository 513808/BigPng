# BigPng

一个为手机设计的本地大图查看器：流式解码超大 PNG、轻量 RAW（DNG）解码、金字塔缩略图 +
后台瓦片加载，放大不卡顿。Material Design 3 界面，浅色/深色跟随系统。
无广告、无网络权限、不申请存储权限。

> **Android 6.0+（API 23）** ｜ 纯系统 API，无 AndroidX 依赖 ｜ MIT License

## 功能

- **大图查看**
  - 自研流式 PNG 解码器 `PngDecoder`，逐行解码不把原图读入内存；
  - 解码后生成 1/2 ~ 1/64 缩略图金字塔 + 原图 RGB 缓存；
  - 放大到 1/2 以上时按需读取 512×512 高清瓦片，后台线程加载、缩略图垫底，
    绘制线程不做磁盘读取和像素转换；
  - 缓存命中时再次打开同一张图可跳过解码。
- **多种格式**
  - 见下方「支持的格式」。
- **手势**
  - 双指缩放、单指拖动、双击在适配屏幕与 1:1 之间切换；
  - 看图时 2 秒不触摸自动进入沉浸式全屏；
  - 长按屏幕 1.4 秒立即进入全屏，不松手可继续拖动，全程保持全屏；
  - 全屏状态下拖动/缩放保持全屏，单击屏幕才恢复控件。
- **设置**
  - 保持屏幕常亮、双击放大开关、高清细节开关；
  - 最大放大倍数 16× / 32× / 64×（相对适配屏幕）；
  - 查看/清除图片缓存；
  - 关于页显示版本、开发者（DeepSeek）与支持格式。
- **细节**
  - 底部状态行显示尺寸、文件格式、文件大小、是否命中缓存；
  - Material 3 Expressive 风格波浪进度条（自绘 `WavyProgressBar`）；
  - 深色图形（DNG）自动按 Orientation 旋转。

## 支持的格式

| 格式 | 支持情况 |
| --- | --- |
| PNG | 8 位、非隔行，支持 RGB / RGBA / 灰度 / 灰度+Alpha / 调色板；16 位或隔行 PNG 回退系统解码器 |
| JPG / JPEG | 系统解码，支持分条图块解码与缓存 |
| WebP | 系统解码；动图仅显示第一帧 |
| GIF | 系统解码；动图仅显示第一帧 |
| BMP | 系统解码 |
| HEIF / HEIC | 系统解码（取决于设备 Android 版本是否支持） |
| TIFF | 条带式：不压缩 / LZW / Deflate / PackBits；8/16 位 RGB/RGBA/灰度、调色板、1/4 位灰度；**不支持** 瓦片式和 CCITT 传真压缩 |
| DNG | 优先提取内嵌 JPEG 预览；无预览时使用自研轻量 RAW 解码（未压缩 8/16 位 Bayer CFA） |
| CR2 / NEF / ARW 等 RAW | 提取 TIFF 结构内嵌的 JPEG 预览（需文件带预览图） |
| PDF | 使用系统 `PdfRenderer` 渲染第 1 页 |
| ICO | PNG 压缩条目，以及 1/4/8/24/32 位 BMP/DIB 条目 |

> DNG 色彩为通用 RAW 转换结果（黑电平、白平衡、去马赛克、双光源矩阵、gamma、轻度观感），
> 与手机厂商相册的私有成像管线会有差异；DNG 详细说明见下方「技术说明」。

## 安装

1. 到本仓库的 **Releases** 页面下载最新的 `BigPng-<版本>.apk`；
2. 手机上允许「安装未知来源应用」后安装；
3. 打开 BigPng → 「打开图片」→ 选择文件。

需要 **Android 6.0（API 23）或更高版本**。默认构建使用本地 debug 签名；
如需长期维护，请用你自己的 release 签名（见「构建」）。

## 构建

依赖：
- JDK 17（`javac` / `java` / `keytool`）
- Android SDK：`platforms/android-23`（或更新）的 `android.jar`；
  `build-tools` 里的 `aapt2`、`zipalign`、`apksigner`、`d8`（或提供 `tools/r8.jar`）
- Python 3

```bash
git clone https://github.com/<你的用户名>/BigPng.git
cd BigPng
./build.sh
```

产物：`out/BigPng-<版本>.apk`（每次构建只输出一个带版本号的 APK）。

- SDK 路径通过 `ANDROID_HOME` 或 `ANDROID_SDK_ROOT` 指定；默认 `/usr/lib/android-sdk`。
- 若 build-tools 里没有 `d8`，`build.sh` 会自动下载 R8/D8 到 `tools/r8.jar`（已加入 .gitignore）。
- 版本号：`VERSION_CODE=22 VERSION_NAME=3.1 ./build.sh`
- 使用自己的签名：
  ```bash
  KEYSTORE=/path/to/release.jks KEYSTORE_PASS='***' KEY_ALIAS='***' KEY_PASS='***' ./build.sh
  ```
  不设置时会在 `keystore/debug.jks` 自动生成一个 debug 密钥（不提交到仓库）。

### 自动构建（GitHub Actions）

`.github/workflows/build.yml`：
- push / PR 时自动构建 APK，并上传为构建产物（artifact）；
- 推送 `v*` 标签时自动创建 Release 并附上 APK；
- 可选 Release 签名：在仓库 Secrets 中配置
  `KEYSTORE_BASE64`（keystore 文件的 base64）、`KEYSTORE_PASS`、`KEY_ALIAS`、`KEY_PASS`。

发版示例：

```bash
git tag v3.0
git push origin main --tags
```

## 技术说明

- **PNG**：`PngDecoder` 流式逐行解码（filter + Inflate），不分配整图缓冲。
- **金字塔与瓦片**：`BigImageView` 维护 1/2 ~ 1/64 缩略图与 48MB LRU 瓦片缓存；
  可见区域的高清瓦片在 `bigpng-tiles` 线程按 `raw.rgb` 偏移读取，结果在主线程回填。
- **DNG RAW**：`DngRawDecoder` 支持未压缩 8/16 位 Bayer CFA、2×2 CFA 布局，
  处理黑电平/白电平、线性化表、白平衡（AsShotNeutral）、双线性去马赛克、
  ForwardMatrix/ColorMatrix（按双光源插值）、sRGB gamma，并支持 Orientation 旋转。
  RAW 路径加了一层轻度对比度/亮度/饱和度，使观感接近手机相册。
- **缓存**：`<cache>/bigpng/current/{raw.rgb, p2.jpg, meta.txt}`；
  元数据包含源文件 URI/大小、尺寸、旋转角和缓存格式版本。
- **界面**：全部为系统控件 + XML 资源，无 AndroidX；`values` / `values-night` 跟随系统深浅色。
- **权限**：`AndroidManifest.xml` 中不声明任何权限；通过系统 SAF 文件选择器读取用户选中的文件。

## 目录结构

```
AndroidManifest.xml
src/com/dsh/pngviewer/
  MainActivity.java        欢迎页、手势与沉浸式全屏
  SettingsActivity.java    设置页
  BigImageView.java        缩放/平移/瓦片/旋转渲染
  ImageLoader.java         格式分发、金字塔/缓存、平台解码路径
  PngDecoder.java          流式 PNG 解码
  WavyProgressBar.java     M3 风格波浪进度条
  DngExtractor.java        DNG/TIFF RAW 的内嵌 JPEG 预览提取
  DngRawDecoder.java       轻量 DNG RAW 解码
  TiffDecoder.java         常规 TIFF 解码
  IcoDecoder.java          ICO 解码
res/                       Material 3 主题、布局、图标
tools/                     图标生成脚本、测试入口
build.sh                   无 Gradle 的构建脚本
.github/workflows/         自动构建与发布
```

## 已知限制

- GIF / WebP 动图只显示第一帧。
- TIFF 不支持瓦片式、CCITT Group 3/4 压缩与多页；只显示第一页。
- PDF 只渲染第一页；受系统 `PdfRenderer` 支持能力限制。
- HEIF / AVIF 依赖设备系统解码器（Android 6 设备通常不可用）。
- 非 PNG 格式原始 RGB 超过 1GB 时会自动降采样显示，并在底部标注「采样 1/N」。
- DNG 解码为轻量实现：仅支持未压缩 8/16 位 Bayer CFA、2×2 CFA 布局；
  压缩 RAW、线性 RAW 等会提示不支持。色彩与厂商相册存在差异属于正常现象。
- 默认 APK 使用 debug 签名，仅适合自用/测试；公开发布请配置自己的 release 签名。

## 隐私

BigPng 完全离线，不申请网络、存储等任何权限；图片只从系统文件选择器授权给的 URI 读取。

## 参与贡献

欢迎 Issue / PR：新格式支持、性能优化、兼容性修复都可以。
提交前请先运行 `./build.sh` 确认能打包。

## English

BigPng is an offline Android image viewer (Android 6.0+) focused on huge images:
streaming PNG decoder, lightweight DNG RAW decoder, thumbnail pyramid, background
512×512 tile loading, Material 3 UI with system light/dark themes. It also supports
JPEG, WebP, GIF, BMP, HEIF, TIFF, PDF (first page), ICO and previews of some camera RAW
formats. No AndroidX, no permissions, no network. Build with `./build.sh` (JDK 17 +
Android SDK). MIT License.

## License

[MIT](LICENSE)
