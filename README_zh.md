<div align="center">

<img src="assets/logo.svg" width="96" height="96" alt="iUI logo" />

# iUI

**适用于 Android 的 Liquid Glass UI 叠加层**

专为搭配 [iDroid](https://github.com/tiann/idroid) 使用而设计。

[English](README.md) | **简体中文**

[![Android](https://img.shields.io/badge/Android-13%2B%20(API%2033%2B)-3DDC84?logo=android&logoColor=white)](https://github.com/zhangtony239/iUI)
[![Build](https://github.com/zhangtony239/iUI/actions/workflows/build.yml/badge.svg)](https://github.com/zhangtony239/iUI/actions/workflows/build.yml)
[![Release](https://img.shields.io/github/v/release/zhangtony239/iUI)](https://github.com/zhangtony239/iUI/releases)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](LICENSE)

</div>

## 功能特性

iUI 仅聚焦于**两个全局 UI 表面**，全程**零 Root / 零 Shizuku**：

1. **交互式底部 Home 指示条**
   - 参考 iPhone 比例的底部小横条悬浮层。
   - 弹性上滑手势触发 Android `HOME`。
   - 通过 `AccessibilityService.takeScreenshot()` 进行低频前景亮度采样，自动切换明暗反色（在采样失败或安全/DRM 窗口下回退到系统 `uiMode`）。

2. **Liquid Glass 音量胶囊（竖屏 / 横屏）**
   - 通过 `AccessibilityService.onKeyEvent()` 拦截物理音量键。
   - 胶囊底部通过 `SystemBlurBridge` 叠加 Android 原生系统级 `BackgroundBlurDrawable`（SurfaceFlinger 跨窗口实时模糊，并按动画胶囊形状裁剪），上层由 AGSL `RuntimeShader` 绘制着色、液态填充、高光边缘、暗色边框与环境阴影（系统模糊不可用时无缝回退到烟熏半透明底色）。
   - 搭配内凹黑色侧边遮罩与轻微暗角遮罩。
   - iOS 风格的宽/窄/长按/回弹弹簧物理动画，支持直接触控拖拽调节音量，约 2 秒自动收起。
   - 内置独立的横屏音量 HUD 布局。
   - 线性马达刻度震动反馈（支持 RichTap，并自动回退到标准震动）。

3. **iDroid 前台完全静默**
   - 当 `dev.idroid.panel` 处于前台（或屏幕关闭）时，iUI 会自动：
     - 立即隐藏底部 Home 指示条。
     - 取消并隐藏音量胶囊与内凹黑色遮罩。
     - 原样放行物理音量键（`onKeyEvent()` 返回 `false`）。
     - 取消任何待执行的亮度采样截图。

4. **轻量与低功耗**
   - 所有全局悬浮层均为纯原生 Android `View`（无 Compose 额外开销）。
   - 所有弹簧静止后 `Choreographer` 循环自动停止（待机 `0%` CPU 占用）。
   - 设置界面采用 Jetpack Compose + [Kyant0/AndroidLiquidGlass](https://github.com/Kyant0/AndroidLiquidGlass)（`backdrop` 与 `shapes`）。

## 运行要求

- **Android 13 (API 33)** 及以上（`minSdk = 33`，`targetSdk = 35`，`compileSdk = 36`）。
- 所需权限（无需 Root / 无需 Shizuku）：
  - `SYSTEM_ALERT_WINDOW`（悬浮窗 / 显示在其他应用上层）
  - `AccessibilityService`（拦截音量键与低频亮度采样）
  - `VIBRATE`（普通权限，用于线性马达刻度反馈）

## 安装与使用

1. 前往 [GitHub Releases](https://github.com/zhangtony239/iUI/releases) 下载最新 APK（或从 [GitHub Actions](https://github.com/zhangtony239/iUI/actions) 下载 `iUI-ci-apk` 测试构建）。
2. 安装 APK 到设备。
3. 点击桌面图标启动 **iUI**：
   - 如果两项权限均已授予，悬浮层会立即启动并自动关闭启动页。
   - 否则会显示极简的 2 项权限引导清单，授权完成后自动关闭并启动悬浮层。
4. 长按桌面 **iUI** 图标，点击**设置**即可进入 `SettingsActivity`。

> [!NOTE]
> 所有 CI 与 Release APK 均使用仓库内固定的静态签名密钥（`signing/iui-static.p12`），可以直接覆盖安装任意版本，无需先卸载。

## 构建与发布（GitHub Actions）

所有编译与打包均在 GitHub Actions 上完成（`ubuntu-latest`、JDK 17、Gradle 8.11.1）：

- **`push` / `pull_request`**：自动编译 Debug APK，并上传为 Artifact `iUI-ci-apk`（保留 14 天）。
- **手动 `workflow_dispatch`（选择 `build_type = release`）**：
  - 编译 Release APK，并上传为 Artifact `iUI-release-apk`。
  - 自动从 `app/build.gradle.kts` 读取 `versionName` 作为 tag 与标题（`v<versionName>`）。
  - 自动生成 Release Notes（changelog）并发布 GitHub Release，同时附上 Release APK。

```
app/src/main/java/dev/iui/overlay/
├── app/          # LaunchActivity, SettingsActivity, LiquidGlassComponents
├── core/         # AccessibilityService, ForegroundMonitor, VolumeController,
│                 # HomeBarLuminanceSampler, RichTapHapticPlayer, PermissionsHelper
└── ui/           # OverlayManager, HomeBar, VolumeHUD（竖屏与横屏）,
                  # RecessedMask, DimScrim, LiquidGlassShaders, SystemBlurBridge,
                  # SpringValue, SpeakerIconRenderer
```

## 致谢

- [iDroid](https://github.com/tiann/idroid) — 配套项目
- [Kyant0/AndroidLiquidGlass](https://github.com/Kyant0/AndroidLiquidGlass) — 设置界面使用的 Liquid Glass backdrop 与 shapes 组件
- [LSPosed/AndroidHiddenApiBypass](https://github.com/LSPosed/AndroidHiddenApiBypass) — Hidden API 调用辅助库

