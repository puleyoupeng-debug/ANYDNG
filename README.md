# AnyCam Mobile

把手机拍的 RAW 变成相机质感的 Android 后期工具。当前版本 **v1.3.6**（debug 自测版）。

> **⚠️ 本介绍由 AI 总结，具体以实际体验为准**
>
> 下文的功能介绍由 AI 根据当前代码自动归纳整理，未经人工逐条核对，具体表现请以实际安装体验为准，仅供参考。

## 简介

AnyCam Mobile 是一款面向手机摄影爱好者的 RAW 后期处理应用，直接读取手机相机输出的 DNG / uRAW 文件（如小米 15 Ultra），在手机端完成从解码、调色到高规格导出的完整流程。内置 30 余种相机风格——徕卡 M9 / M240 / M10-R 的经典影调、富士 X100VI 的 Provia、Velvia、Classic Chrome、Acros 全套胶片模拟，以及 OPPO Find X7 / X8 / X9 Ultra 的大师色彩，配合强度调节与拖拽排序，可以像换胶片一样快速切换观感。

除了风格预设，还提供曝光、高光、阴影、色温、降噪、锐化、暗角等基础调整，以及独立的 OPPO 大师通道（影调、饱和度、冷暖、青品、Lux）和基于深度图的景深虚化模拟：支持导入米制 NPY 或灰度深度图，自选焦距与光圈，重造大光圈虚化。导出支持原尺寸与 JPEG、Ultra HDR、PNG16、HLG PNG、TIFF16 等多种格式，画质不因移动端而妥协。交互上提供双指缩放、长按对比原图；调参时先给出快速预览，停手后自动补渲全分辨率，兼顾流畅与精度。

## 核心特性

- **原生 RAW 解码**：DNG / uRAW，双 DCP 配置文件与色彩矩阵标定
- **33 种风格预设**：徕卡 9 种、富士 X100VI 19 种、OPPO 大师 3 种，支持强度调节与自定义排序
- **专业调整**：曝光 / 高光 / 阴影 / 色温 / 降噪 / 锐化 / 暗角
- **大师色彩通道**：影调、饱和度、冷暖、青品、Lux 独立控制
- **景深模拟**：深度图导入（NPY / 灰度）、焦距与光圈可调、多种光斑形态
- **高规格导出**：原尺寸或 4096 / 2048，JPEG 质量可调，支持 Ultra HDR、PNG16、HLG PNG、TIFF16，支持批量导出
- **流畅交互**：渐进式渲染（交互 1200px 预览、停手补渲 2048px）、长按对比、双指缩放
- **系统要求**：Android 9（API 28）及以上，arm64-v8a

## 安装

1. 从 [GitHub Releases](https://github.com/puleyoupeng-debug/ANYDNG/releases) 下载 `AnyCam-Mobile-1.3.6-debug.apk`（下载量由 GitHub 统计）
2. 用文件管理器打开安装（需允许「安装未知来源应用」）

或使用命令行：

```bash
adb install AnyCam-Mobile-1.3.6-debug.apk
```

## 从源码构建

```bash
cd AnyCamMobile
./gradlew assembleDebug
```

产物位于 `AnyCamMobile/app/build/outputs/apk/debug/`。

## 目录结构

```
AnyCamMobile/             Android 应用（Kotlin + JNI/LibRaw）
  app/src/main/java/com/anycam/mobile/
    color/                色彩引擎、曲线、风格预设
    dcp/                  DCP 解析与色彩矩阵
    raw/                  DNG / uRAW 解码
    oppo/                 OPPO 大师色彩通道
    bokeh/                深度图与景深渲染
    capture/              导出（JPEG / Ultra HDR / PNG16 / TIFF16）
    ui/                   对比视图、直方图、风格列表
anycam-deploy/            发布页（静态 HTML + APK）
```

## 说明

- 本仓库中的应用为调试版，仅用于自测，未做发布签名
- 文中「本介绍由 AI 总结」部分为 AI 归纳内容，若与实现不符以代码为准，具体以实际体验为准
