<div align="center">

<img src="assets/logo.svg" width="96" height="96" alt="iUI logo" />

# iUI

**Liquid Glass UI overlay for Android**

Designed to pair seamlessly with [iDroid](https://github.com/tiann/idroid).

**English** | [简体中文](README_zh.md)

[![Android](https://img.shields.io/badge/Android-13%2B%20(API%2033%2B)-3DDC84?logo=android&logoColor=white)](https://github.com/zhangtony239/iUI)
[![Build](https://github.com/zhangtony239/iUI/actions/workflows/build.yml/badge.svg)](https://github.com/zhangtony239/iUI/actions/workflows/build.yml)
[![Release](https://img.shields.io/github/v/release/zhangtony239/iUI)](https://github.com/zhangtony239/iUI/releases)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](LICENSE)

</div>

## Features

iUI focuses on **two global UI surfaces** with zero root and zero Shizuku:

1. **Interactive Bottom Home Indicator Bar**
   - iPhone-proportioned bottom bar overlay.
   - Elastic drag-up gesture to trigger Android `HOME`.
   - Low-frequency foreground luminance sampling via `AccessibilityService.takeScreenshot()` to adapt bar contrast automatically (with system `uiMode` fallback on failure or secure/DRM windows).

2. **Liquid Glass Volume HUD (Portrait & Landscape)**
   - Intercepts hardware volume keys via `AccessibilityService.onKeyEvent()`.
   - Renders the volume capsule over Android's native system `BackgroundBlurDrawable` (SurfaceFlinger cross-window blur clipped to the animated capsule shape via `SystemBlurBridge`), with AGSL `RuntimeShader` for tint, liquid fill, specular crown, dark bezel, and ambient shadow (gracefully falling back to a smoked tint when blur is unavailable).
   - Paired with a recessed black side mask and subtle dim scrim.
   - iOS-style wide/narrow/hold/overshoot spring physics, direct touch scrubbing, and ~2s auto-retract.
   - Dedicated landscape volume HUD layout.
   - Linear-motor tick haptics (RichTap support with standard vibration fallback).

3. **Complete iDroid Silence**
   - Whenever `dev.idroid.panel` is in the foreground (or the screen is off), iUI automatically:
     - Hides the bottom home bar immediately.
     - Cancels and hides the volume capsule and recessed black mask.
     - Passes hardware volume keys straight through untouched (`onKeyEvent()` returns `false`).
     - Cancels any pending luminance screenshot capture.

4. **Lightweight & Power-Efficient**
   - Overlays are pure native Android `View`s (no Compose overhead on global windows).
   - The `Choreographer` spring loop stops automatically once all springs settle (`0%` idle CPU).
   - Settings UI uses Jetpack Compose with [Kyant0/AndroidLiquidGlass](https://github.com/Kyant0/AndroidLiquidGlass) (`backdrop` & `shapes`).

## Requirements

- **Android 13 (API 33)** or newer (`minSdk = 33`, `targetSdk = 35`, `compileSdk = 36`).
- Permissions (no root / no Shizuku required):
  - `SYSTEM_ALERT_WINDOW` (Display over other apps)
  - `AccessibilityService` (Volume key interception & low-frequency luminance sampling)
  - `VIBRATE` (normal permission, for tick haptics)

## Installation & Usage

1. Download the latest APK from [GitHub Releases](https://github.com/zhangtony239/iUI/releases) (or the `iUI-ci-apk` artifact from [GitHub Actions](https://github.com/zhangtony239/iUI/actions)).
2. Install the APK on your device.
3. Open **iUI** from the launcher:
   - If both required permissions are already granted, the overlay starts immediately and the launcher closes.
   - Otherwise, follow the minimal 2-item permission checklist; once granted, it closes automatically and starts the overlay.
4. Long-press the **iUI** app icon and tap **Settings** to open `SettingsActivity`.

> [!NOTE]
> All CI and Release APKs are signed with the same static keystore (`signing/iui-static.p12`), so you can overwrite-install any build directly without uninstalling first.

## Build & Release (GitHub Actions)

Compilation and packaging run on GitHub Actions (`ubuntu-latest`, JDK 17, Gradle 8.11.1):

- **`push` / `pull_request`**: Builds a debug APK and uploads it as the `iUI-ci-apk` artifact (14-day retention).
- **Manual `workflow_dispatch` (`build_type = release`)**:
  - Builds a release APK and uploads it as the `iUI-release-apk` artifact.
  - Automatically reads `versionName` from `app/build.gradle.kts` as the tag and title (`v<versionName>`).
  - Publishes a GitHub Release with auto-generated release notes and attaches the release APK.

```
app/src/main/java/dev/iui/overlay/
├── app/          # LaunchActivity, SettingsActivity, LiquidGlassComponents
├── core/         # AccessibilityService, ForegroundMonitor, VolumeController,
│                 # HomeBarLuminanceSampler, RichTapHapticPlayer, PermissionsHelper
└── ui/           # OverlayManager, HomeBar, VolumeHUD (portrait & landscape),
                  # RecessedMask, DimScrim, LiquidGlassShaders, SystemBlurBridge,
                  # SpringValue, SpeakerIconRenderer
```

## Acknowledgements

- [iDroid](https://github.com/tiann/idroid) — Companion app
- [Kyant0/AndroidLiquidGlass](https://github.com/Kyant0/AndroidLiquidGlass) — Liquid Glass backdrop & shapes used in Settings UI
- [LSPosed/AndroidHiddenApiBypass](https://github.com/LSPosed/AndroidHiddenApiBypass) — Hidden API access helper

