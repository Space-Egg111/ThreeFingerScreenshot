# Three-Finger Screenshot

A system-wide **libxposed** module (API 101+) for Android 15–17 (LineageOS / AOSP) that adds **three-finger swipe-down** full screenshots and **three-finger touch-and-hold** partial region screenshots, complete with a Jetpack Compose companion settings app.

## Features

- **Three-Finger Swipe Down (Full Screenshot):** Hooks `WindowManagerService` in `system_server` and invokes Android's internal `ScreenshotHelper` for native full-screen captures.
- **Three-Finger Touch & Hold (Partial Screenshot):** Holding three fingers within a `24dp` slop window opens a full-screen crop overlay (`PartialCropActivity`) with:
  - Frozen screen capture via root (`su -c "screencap -p"`) with an automatic `MediaProjection` fallback.
  - Dimmed scrim (`#99000000`) with rounded cutout, corner brackets, edge drag handles, and live `W × H` pixel dimensions.
  - **Cancel**, **Full Screen**, and **Save** controls—writes PNGs to `Pictures/Screenshots` via `MediaStore` and copies the saved image URI to the clipboard.
  - Seamless handoff to downward-swipe detection if you drag past `24dp` before the hold timer fires.
- **Instant Touch Pilfering:** Uses `InputManagerService.monitorGestureInput` + `InputMonitor.pilferPointers()` when three fingers land so underlying apps don't react to the gesture.
- **Android 15–17 Compatibility:** Supports both `WindowManagerService.registerPointerEventListener` (Android 15–16) and `DisplayContent.registerPointerEventListener` (Android 17+), as well as multiple `ScreenshotHelper.takeScreenshot` / `ScreenshotRequest` signatures.
- **Companion Settings App (Material 3 / Compose):** Live-synced to `system_server` via `libxposed` `RemotePreferences`:
  - Enable/disable three-finger gestures
  - Enable/disable partial screenshot on hold & tune hold duration (`300–800 ms`, default `450 ms`)
  - Adjust swipe distance threshold (`70–200 dp`, default `120 dp`)
  - Toggle haptic feedback and disable in landscape orientation
  - View `system_server` hook status, request `system` scope, and trigger a test screenshot

## Requirements

- **Android:** Android 15+ (`minSdk = 35`, `targetSdk = 37`)
- **Xposed Framework:** LSPosed / Vector implementing **libxposed API 101+** (`PROP_CAP_REMOTE` supported for live settings sync)
- **Root (`su`)** *(optional, recommended)*: Used by the partial cropper for instant `screencap -p` without a `MediaProjection` prompt; falls back to `MediaProjection` if unavailable.

## Setup

1. Download the APK from [Releases](https://github.com/Space-Egg111/ThreeFingerScreenshot/releases) and install it.
2. Enable **Three-Finger Screenshot** in your Xposed manager (LSPosed / Vector) with **System Framework (`system`)** in scope.
3. Reboot the device to activate the `system_server` hook.
4. Open the **Three-Finger Screenshot** app to verify hook status and customize thresholds.

## Architecture

- `ThreeFingerXposedModule` — `XposedModule` entrypoint hooking `WindowManagerService.systemReady()` / `onInitReady()` and managing `InputMonitor` pilfering + `RemotePreferences`.
- `ThreeFingerTracker` & `ThreeFingerGestureDetector` — Pure JVM-tested state machine + `MotionEvent` stream detector for simultaneous 3-finger landing windows, `24dp` hold slop, vertical dominance, and cooldown.
- `ScreenshotTrigger` — Reflective `ScreenshotHelper` dispatcher and haptic feedback controller.
- `PartialCropActivity` & `ScreenCaptureProjectionService` — Translucent app-process crop UI keeping all bitmap and `MediaStore` work out of `system_server`.
- `MainActivity` — Jetpack Compose UI for module status diagnostics and gesture configuration.
