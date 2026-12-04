# AnyCam Mobile 重构：从实时滤镜相机 → RAW 后期处理器

## Context（为什么改）

当前 AnyCam Mobile 是一个基于 CameraX 的实时滤镜相机 APP。用户反馈正确的工作流应该是：

1. 用户用小米 15 Ultra 自带相机拍 RAW（DNG 格式，30-80MB）
2. 打开 AnyCam Mobile，从相册/文件管理器选择 DNG
3. APP 真正解码 RAW sensor 数据 → 应用富士/徕卡风格化 → 显示预览
4. 双指缩放查看细节，按住屏幕对比原图
5. 一键导出风格化照片到相册

这与原实现的差别是：**输入源从 CameraX 实时帧 → 真实 DNG 文件**，**色彩管线从 sRGB → 真线性 RAW**（色彩信息完整，高光/阴影可恢复，色彩校准更精准）。已确认走"真正的 RAW 解析（进阶）"路线。

## 架构总览

```
SAF 选 DNG 文件
  → 复制到 cache（dcraw 需要可 seek 的真实路径）
  → JNI 调 dcraw_main（串行 Mutex 保护，dcraw 全局状态非重入）：
      参数：-h -w -4 -o 0 <input.dng>
        -h        half-size demosaic（4 像素合并成 1）
        -w        用机内白平衡
        -4        16-bit 线性输出（禁 gamma / auto-bright）
        -o 0      不做色彩空间映射（保留 camera RGB）
      dcraw 写出 <input.ppm> 到磁盘
  → bridge 流式读 PPM → 转 RGB16 ShortArray → box-average 缩放到工作尺寸
  → 删除临时 PPM
  → Kotlin 同时解析 DNG TIFF 元数据（FM1、CM1、AsShotNeutral、Orientation、Make/Model）
  → 用 DNG 的 ForwardMatrix1 + XYZ_TO_PROPHOTO + PROPHOTO_TO_SRGB 做源端校准
  → 生成"中性渲染 Bitmap"（原图）作为长按对比基准
  → 选风格 → ColorEngine.apply() → 生成 styled Bitmap
  → PhotoView 显示 styled；长按切换显示 original
  → 保存：导出 styled Bitmap → JPEG + EXIF → MediaStore.DCIM/AnyCam
```

**关键决定**：用 **dcraw.c**（单文件 C，~10000 行，最后版本 9.28 / 2018）。理由：
- 单文件，编译产物小（~500KB）
- 对 DNG 格式支持完善（DNG 是开放标准，dcraw 内置完整解析）
- 不依赖外部库，无第三方依赖传递
- Android NDK 兼容性好（只用到 stdio / stdlib / math）

**dcraw 已知限制**：
- 不支持 OpcodeList（小米 15 Ultra DNG 里 OpcodeList 主要用于镜头畸变校正，对色彩管线影响小，可接受）
- 全局状态非重入 → JNI 层用 Mutex 串行化调用
- 默认输出 PPM 到磁盘 → bridge 流式读取 + 删除临时文件

## 文件级改动清单

### 删除（不再相关）
- `app/src/main/java/com/anycam/mobile/camera/CameraController.kt`
- `app/src/main/java/com/anycam/mobile/camera/LensInfo.kt`
- `app/src/main/assets/dcp/`（小米四个镜头的 FM1/CM1 不再需要——每张照片自己的 DNG 已包含完整色彩元数据）
- `app/src/main/res/drawable/bg_lens_btn.xml`、`bg_shutter.xml`

### 修改
- **`app/build.gradle.kts`**：
  - 删 CameraX 三件套 + `kotlinx-coroutines-guava`
  - 加 NDK 配置：`ndkVersion = "26.1.10909125"`、`externalNativeBuild.cmake` 路径、ABI filters（armeabi-v7a + arm64-v8a）
  - 加 `implementation("com.github.chrisbanes:PhotoView:2.3.0")`（已验证 JitPack 可用）
  - `packagingOptions.jniLibs.useLegacyPackaging = false`（减小 APK）

- **`settings.gradle.kts`**：dependencyResolutionManagement 加 JitPack 仓库（仅 com.github.chrisbanes）

- **`app/src/main/AndroidManifest.xml`**：删 CAMERA / RECORD_AUDIO / camera feature。API 28 加 `WRITE_EXTERNAL_STORAGE maxSdkVersion="28"`。保留单 Activity，去 `screenOrientation="portrait"`（让用户能横屏看宽图）。

- **`app/src/main/java/com/anycam/mobile/MainActivity.kt`**：完全重写
  - `ActivityResultContracts.OpenDocument` 选文件
  - 后台协程：copy SAF → cache → JNI 解码 → 解析 DNG 元数据 → 生成 original Bitmap
  - 选风格 / 拖滑杆 → 重新 ColorEngine.apply → 更新 styled Bitmap → setImageBitmap
  - 保存按钮：把 styled Bitmap 给 CaptureSaver
  - generation id 丢弃过期任务（避免快速滑动时崩溃）

- **`app/src/main/java/com/anycam/mobile/color/ColorEngine.kt`**：新增 linear RGB16 输入路径
  - 现有 `apply(Bitmap, ...)` 保留，但内部对 Bitmap 不再做 `pow(x/255, 2.2)` gamma_inv——改为对外提供 `applyLinear(rawLinearRgb: ShortArray, width, height, srcFm1, preset, strength): Bitmap`
  - 内部拆两个函数：
    - `renderNeutral(...)` → 应用 FM1 + WB + ProPhoto→sRGB 编码，无风格化（生成"原图"）
    - `renderStyled(...)` → 应用 FM1 + WB + 目标 kernel + sat + contrast + 曲线 + 颗粒 + sRGB 编码
  - 每次从原始 linear RGB 重算，不叠加

- **`app/src/main/java/com/anycam/mobile/color/SourceCalibrator.kt`**：删 LensBucket 路由。改为：
  - `buildFromDng(fm1: FloatArray, cm1: FloatArray?, illuminant: Int): ColorMatrix` —— 优先 FM1，缺失时 inverse(CM1) 并做 Bradford 到 D50 适配
  - 提供 `PROPHOTO_TO_SRGB_LINEAR` 常量矩阵

- **`app/src/main/java/com/anycam/mobile/capture/CaptureSaver.kt`**：签名改为 `save(context, styledBitmap, sourceFileName, sourceExif: ExifInterface?, preset, strength, onResult)`。复制白名单 EXIF（Make/Model/Lens/ISO/ExposureTime/FNumber/DateTimeOriginal）到新 JPEG。

- **`app/src/main/res/layout/activity_main.xml`**：重写为沉浸式编辑器（详见下）

- **`app/src/main/res/values/strings.xml`**：删相机相关文案，加 RAW 加载、保存、对比提示文案

### 新增
- **`app/src/main/cpp/`**：
  - `CMakeLists.txt`：dcraw 编为静态库（`main=dcraw_main`、`NO_JASPER`、`NO_LCMS`、`_FILE_OFFSET_BITS=64`）；JNI 共享库链 `dcraw`、`jnigraphics`、`android`、`log`、`m`
  - `dcraw.c`：单文件 dcraw 源码（9.28 版）
  - `dcraw_bridge.c`：封装 dcraw_main 调用 + PPM 解析 + 缩放
  - `raw_jni.cpp`：JNI 入口（含 Mutex 串行化）

- **`app/src/main/java/com/anycam/mobile/raw/RawDecoder.kt`**：JNI Kotlin 封装
  ```kotlin
  class RawDecoder(private val cacheDir: File) : Closeable {
      fun importSaf(uri: Uri): File          // SAF → cache 流式复制
      fun decode(file: File, halfSize: Boolean = true, maxDim: Int = 2048): RawImage
      override fun close()                    // 释放 native handle
  }
  ```

- **`app/src/main/java/com/anycam/mobile/raw/RawImage.kt`**：数据类
  ```kotlin
  class RawImage(
      val width: Int, val height: Int,
      val linearRgb: ShortArray,             // RGB16 interleaved, native-owned
      val nativeHandle: Long,                // for explicit free
  ) : Closeable
  ```

- **`app/src/main/java/com/anycam/mobile/raw/DngMetadataReader.kt`**：Kotlin TIFF 解析器
  - 用 `FileChannel` 随机访问，**不读整个 80MB 文件**
  - 支持大小端、IFD/SubIFD、内联/偏移值、RATIONAL/SRATIONAL、边界检查
  - 读 tag：50721 (ColorMatrix1)、50964 (ForwardMatrix1)、50778 (CalibrationIlluminant1)、50728 (AsShotNeutral)、256/257 (width/height)、274 (Orientation)、271/272 (Make/Model)
  - 返回 `DngMetadata` 数据类

- **`app/src/main/java/com/anycam/mobile/ui/ComparePhotoView.kt`**：PhotoView 子类
  - 重写 `onTouchEvent` 观察 DOWN/MOVE/UP/CANCEL，**始终调用 super**（不覆盖 PhotoViewAttacher）
  - DOWN：postDelayed(500ms) 触发对比
  - MOVE 超过 touch slop、POINTER_DOWN、UP、CANCEL：取消 pending
  - 对比激活时第二指按下：立即取消对比，让 pinch 进行
  - 暴露 `onCompareStart` / `onCompareEnd` 回调

## 关键实现细节

### dcraw 调用 + JNI 桥接（C）

```c
// raw_jni.cpp
static std::mutex g_dcraw_mutex;   // dcraw 全局状态非重入，串行化

extern "C" JNIEXPORT jobject JNICALL
Java_com_anycam_mobile_raw_RawDecoder_nativeDecode(
    JNIEnv* env, jclass, jstring jInputPath, jstring jWorkDir,
    jboolean jHalfSize, jint jMaxDim) {

    std::lock_guard<std::mutex> lock(g_dcraw_mutex);

    const char* input = env->GetStringUTFChars(jInputPath, nullptr);
    const char* workDir = env->GetStringUTFChars(jWorkDir, nullptr);

    // 模拟命令行参数调用 dcraw_main
    char arg0[] = "dcraw";
    char arg1[] = "-h";      // half-size
    char arg2[] = "-w";      // camera WB
    char arg3[] = "-4";      // 16-bit linear, no gamma, no auto-bright
    char arg4[] = "-o";
    char arg5[] = "0";       // output_color = 0 (raw camera RGB)
    char inputArg[PATH_MAX];
    snprintf(inputArg, sizeof(inputArg), "%s", input);

    char* argv[] = { arg0, arg1, arg2, arg3, arg4, arg5, inputArg, nullptr };
    int ret = dcraw_main(7, argv);    // dcraw 写出 <input>.ppm

    // 读 PPM → ShortArray → box-average 缩放到 maxDim
    // 删除临时 PPM
    // 构造 Kotlin RawImage 对象返回
    ...
}
```

```c
// dcraw_bridge.c — 重新封装 dcraw 入口
#define main dcraw_main
#include "dcraw.c"
#undef main
```

```cmake
# CMakeLists.txt
add_library(dcraw STATIC dcraw_bridge.c)
target_compile_definitions(dcraw PRIVATE
    NO_JASPER NO_LCMS _FILE_OFFSET_BITS=64)
set_target_properties(dcraw PROPERTIES POSITION_INDEPENDENT_CODE ON)

add_library(anycam_raw SHARED raw_jni.cpp)
target_link_libraries(anycam_raw PRIVATE dcraw jnigraphics android log m)
```

### DNG 元数据 → 校准矩阵
```
优先：FM1（cam_rgb → XYZ_D50）
回退：inverse(CM1) 是 XYZ_D50 → cam_rgb 的逆，需要做 Bradford 到 CalibrationIlluminant1 的适配
最终：M_calib = XYZ_TO_PROPHOTO @ FM1    // cam_rgb → ProPhoto_D50
显示：M_display = SRGB_FROM_PROPHOTO @ M_calib    // cam_rgb → linear sRGB
```

`ColorEngine.renderNeutral()` 用 `M_display`；`renderStyled()` 在 `M_display` 后再接风格化 kernel。

### 内存预算
- 半尺寸 demosaic：200MP → 50MP → 工作尺寸 2048 长边
- dcraw 内部 full-sensor buffer 不可避免（即使 half_size 也要先解 full raw）；先解析 IFD 检查像素数，超 100MP 提示用户
- 工作 buffer：1 份 RGB16 (~24MB @ 2048×1536) + 2 张 ARGB Bitmap (各 16MB) = ~56MB，Android 默认 heap 足够
- native handle 显式释放；每次重算从原始 linear RGB 出发

### 手势协调
ComparePhotoView 用 **dispatchTouchEvent** 观察事件（不拦截），同时调用 `super.dispatchTouchEvent` 让 PhotoViewAttacher 正常工作：
- 单指 DOWN：启动 500ms postDelayed
- 任何 POINTER_DOWN：取消 pending + 取消激活中的对比
- MOVE > slop：取消 pending
- UP / CANCEL：取消 pending；若正在对比，恢复 styled
- 长按触发后回调 activity：`showOriginal()` / `showStyled()`

### 加载 UX
打开 DNG → 全屏中央 ProgressBar + 阶段文字（"复制文件…" / "解析元数据…" / "解码 RAW…"）。禁用 preset/slider/save 直到 original Bitmap 就绪。

## 风险与缓解

| 风险 | 缓解 |
|---|---|
| dcraw 在 Android NDK 编译失败（getopt、sys/mman、大文件） | dcraw 自带兼容 shim；定义 `NO_JASPER`、`NO_LCMS`、`_FILE_OFFSET_BITS=64`；遇到问题给 dcraw.c 打 Android patch |
| dcraw 不支持 OpcodeList | 小米 DNG OpcodeList 主要做镜头畸变，色彩影响小；对色彩不满意时改 libraw |
| 200MP DNG OOM | 解码前预算检查（读 IFD 的 width/height）；超 100MP 提示用户 |
| dcraw 全局状态非重入 | JNI 层 Mutex 串行化所有 native 调用 |
| dcraw 写 PPM 临时文件 | 解码后立即删除；用 app cacheDir 不在 SD 卡留垃圾 |
| 加载慢（80MB DNG 解析需 3-5s） | 进度条 + 阶段提示；首次解码后缓存 linear RGB，切风格不重解码 |
| PhotoView 长按与 pinch 冲突 | dispatchTouchEvent 监听，不覆盖 onTouchEvent；POINTER_DOWN 立即取消长按 |

## 验证方法

### 单元测试（CI）
- DngMetadataReader：大小端、SubIFD、RATIONAL/SRATIONAL、边界、损坏文件
- ColorEngine：NONE preset + strength=0 应该等于 renderNeutral 输出
- 矩阵 golden test：已知 FM1 → 已知 ProPhoto 输出

### 集成测试（需要真实 DNG 样本）
- 准备 3-5 个不同场景的小米 15 Ultra DNG（风景、人像、夜景、逆光）
- 验证：解码后色彩准确（与系统相册 DNG 预览对比）；17 个预设都能跑通；导出 JPEG 含正确 EXIF
- 性能：80MB DNG 解码 < 5s；切风格 < 200ms；导出 < 1s

### UI 测试（手动）
- 双指缩放：流畅，最大 8x，最小 fitCenter
- 长按对比：500ms 触发，松手立即恢复
- 缩放中触发长按：不应触发（POINTER_DOWN 取消）
- 连续选 5 个 DNG：无内存泄漏，无崩溃

### 部署
复用现有 Site `37n0y19s9d6px83ak7p`（已是 public），用 `deployments create` 推新版。Site URL 不变。

## 实施顺序（按依赖排序）

1. **NDK + dcraw 集成**：build.gradle.kts 加 NDK，下载 dcraw.c 到 cpp/，写 CMakeLists.txt 和 dcraw_bridge.c，空 JNI 跑通编译
2. **RawDecoder JNI 实现**：串行化调用 dcraw_main → 读 PPM → 返回 ShortArray + 宽高给 Kotlin
3. **DngMetadataReader**：独立 Kotlin 文件，先用单元测试验证 TIFF 解析正确
4. **SourceCalibrator 改造**：从 DngMetadata 生成校准矩阵
5. **ColorEngine 改造**：加 linear 输入路径，拆 renderNeutral / renderStyled
6. **ComparePhotoView**：手势处理独立组件
7. **MainActivity 重写**：串起所有组件
8. **activity_main.xml 重写**：沉浸式编辑器布局
9. **CaptureSaver 改造**：从 Bitmap 导出
10. **删除相机相关文件 + assets/dcp/**
11. **构建 + 部署**
