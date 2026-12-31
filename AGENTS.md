# AGENTS.md — iUI

## Project Overview

**iUI** (`dev.iui.overlay`) is a minimal, ultra-lightweight native Android global UI overlay inspired by iOS 27's **Liquid Glass** aesthetic. It is designed to pair seamlessly with **iDroid** (`dev.idroid.panel`, <https://github.com/tiann/idroid>).

Scope is intentionally limited to **two global UI surfaces**:
1. **Interactive Bottom Home Indicator Bar** (iPhone 14 proportions, elastic drag-up → Android `HOME`, low-frequency luminance inversion via `AccessibilityService.takeScreenshot()`).
2. **Volume Key Interception + Liquid Glass Volume Capsule + Recessed Black Side Mask** (upper-left edge, iPhone 14 proportions, iOS wide/narrow/hold/overshoot spring physics, linear-motor tick haptics, direct touch scrubbing, ~2s auto-retract).

## Build, Debug & Release Workflow (No Local Android Studio)

This repository intentionally does **not** rely on a local Android Studio or JDK installation. All compilation, APK packaging, and on-device debugging happen via **GitHub Actions**:

- **Current phase ("先全都丢产物")**: Every `push` (any branch) and `pull_request` builds the APK on `ubuntu-latest` and uploads it as a GitHub Actions artifact for direct download and on-device testing.
- **Target phase (after repository cleanup)**:
  - Automated `push` / `pull_request` builds produce **CI** artifacts (`iUI-ci-apk`).
  - **Release** APKs (`iUI-release-apk`) are triggered **manually** via `workflow_dispatch` (selecting `build_type = release`).
- **Static APK Signing**:
  - Signing keystore is committed directly to the repo at `signing/iui-static.p12` (PKCS12 format, generated with `uv run --with cryptography`, zero local Java pollution).
  - Alias (`iui-static`) and passwords (`iui-static-2026`) are **statically hardcoded** in `app/build.gradle.kts` so every CI and Release APK shares the exact same signature and can overwrite-install without uninstalling.
- **Gradle Strategy**:
  - No `gradle-wrapper.jar` is committed; GitHub Actions uses `gradle/actions/setup-gradle@v4` with pinned `gradle-version: 8.11.1`.

## Architectural Invariants

1. **Zero Root / Zero Shizuku**: Only `SYSTEM_ALERT_WINDOW` + `AccessibilityService` (plus normal `VIBRATE` permission for linear-motor haptics).
2. **Complete iDroid Silence**: Whenever the foreground package is `dev.idroid.panel` (or the screen is off), `iUI`:
   - Hides the bottom home bar immediately.
   - Cancels and hides the volume capsule and recessed black mask.
   - Returns `false` from `AccessibilityService.onKeyEvent()` so hardware volume keys pass straight through untouched.
   - Cancels any pending luminance screenshot call.
3. **Pure Native Views + System Blur + AGSL RuntimeShader**:
   - No Jetpack Compose in overlays (or app UI) — keeps APK tiny and 120Hz spring animation overhead minimal.
   - Volume capsule composites over Android's native system `BackgroundBlurDrawable` (SurfaceFlinger cross-window blur clipped to the animated capsule shape via `SystemBlurBridge`, with seamless smoked-tint fallback when disabled or unavailable), while AGSL renders the tint, liquid fill, specular crown, dark bezel, and ambient shadow.
   - `AccessibilityService.takeScreenshot()` is used **strictly** for low-frequency foreground luminance sampling behind the bottom home bar (on foreground/window change only, with settle debounce + cooldown, falling back to system `uiMode` on failure or secure/DRM windows).
4. **Idle Power Efficiency**:
   - The `Choreographer` spring loop automatically stops once all springs settle (`0%` idle CPU).
5. **Android Version Target**:
   - `minSdk = 33` (Android 13), `compileSdk = 35`, `targetSdk = 35`.
6. **App Entry & Settings**:
   - Opening the launcher icon immediately ensures the overlay is running (if both permissions are granted, finishes immediately; otherwise displays the minimal 2-item permission checklist and auto-closes once granted).
   - Long-pressing the app icon reveals the static shortcut **设置 (Settings)**, opening `SettingsActivity` (currently housing an **关于 / About** placeholder plus live debug status).
