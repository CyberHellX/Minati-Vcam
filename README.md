# Minati VCam

A modern **LibXposed (API 101 / 102)** Virtual Camera module built with **Kotlin**, **Jetpack Compose**, and **OpenGL ES 2.0 / EGL14** for **Android 12 – 17**.

**Developer:** Professor Minati ([@professorminati](https://t.me/ProfessorMinati))  
**Telegram Channel:** [https://t.me/CyberHell_X](https://t.me/CyberHell_X)

---

## Features

- **Multi-Pipeline Camera Hooking:**
  - **Camera2 & CameraX:** Supports `SessionConfiguration`, `OutputConfiguration`, `ExtensionSession`, high-speed/reprocessable sessions, and automatic 3A (`AF`/`AE`/`AWB`) convergence for instant capture.
  - **ImageReader Injection:** Native `JPEG` and `YUV_420_888` plane injection with hardware drain sinks.
  - **MediaCodec / MediaRecorder:** Redirects encoder input surfaces cleanly with presentation timestamps for video recording & WebRTC/KYC streams.
  - **Legacy Camera1:** `setPreviewTexture`, `setPreviewDisplay`, NV21 `PreviewCallback`, and `takePicture` JPEG injection.
- **Flexible Media Sources:**
  - Local **Video** & **Photo** selection via Android Photo Picker (no broad storage permissions required).
  - Network **Live Streams** (`RTSP`, `RTMP`, `HLS .m3u8`, `HTTP`).
  - Built-in **SMPTE Studio Test Pattern**.
- **Original Aspect Ratio + Live Floating Controls:**
  - Loads selected photos and videos in their original aspect ratio (`FIT_CENTER`) by default.
  - Floating Quick-Switch overlay with **Zoom (`0.50x – 3.00x`)**, **Rotate (`0°/90°/180°/270°`)**, **Mirror**, **Flip**, **Orientation-Aware Position D-Pad**, and **Liveness Micro-Shake** with adjustable speed.
- **Modern LSPosed Architecture:**
  - Powered by **LibXposed API 102** and **`XposedService`** for live LSPosed activation status and hook telemetry.
  - **No `System Framework` scope required** — select only the target apps you want to inject, keeping boot times fast with zero system UI/framework lag.
  - Cross-process **Local Media Bridge (`127.0.0.1`)** + `ContentProvider` IPC that bypasses Android 11+ `<queries>` and Scoped Storage restrictions.

---

## Requirements

- Rooted Android device running **Android 12 – 17**
- **LSPosed** with LibXposed API 101/102 support

---

## Setup Guide

1. Install **Minati VCam** and enable it inside **LSPosed Manager**.
2. In LSPosed Scope, select **only the target apps** where you want the virtual camera feed *(do **not** select System Framework)*.
3. Force-stop and reopen the target app after changing its LSPosed scope.
4. Open **Minati VCam**, pick your Video/Photo/Stream, keep **Virtual Camera Engine** toggled **ON**, and optionally enable the **Float Switch** overlay for live zoom, rotation, liveness, and position adjustments.

---

## Disclaimer

This project is intended strictly for **educational, privacy, accessibility, and software testing purposes**. Users are solely responsible for complying with applicable laws and third-party terms of service.
