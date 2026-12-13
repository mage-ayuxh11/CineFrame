# CineFrame — Project State & Build Status

## Build Progress (`SPEC.md` §6)
- [x] Step 0: `DeviceCapabilityProfiler.kt` CineProbe logging + Camera2 YUV burst verification (`cam=0/1/2/3`, gyro=`true`)
- [x] Step 1: `app/build.gradle.kts` offline bundled ML Kit (Image Labeling, Object Detection, Face Detection) + NDK/CMake 16 KB page alignment
- [x] Step 2: `Camera2Controller.kt` 6-frame YUV_420_888 burst capture, AE/AWB lock & restore, -1 EV low-light shift, fallback & debug YUV dump
- [x] Step 3: Pure C++17 `burst_merge_core.hpp/.cpp` (pyramid alignment, 32x32 Hann merge, motion rejection, 16-bit Base+Detail tone/sharpen, BT.601 YUV->RGB) + Linux CLI test binary
- [x] Step 4: `YuvBurstDenoiser.kt` + `burst_merge_jni.cpp` wired into `Camera2Controller.kt` + quality 97 JPEG/EXIF pipeline
- [x] Step 5: OpenGL ES 3.2 `highp float` shader upgrade + async 480x360 ungraded FBO+PBO readback (`~350 ms`) + live graded RGB histogram
- [x] Step 6: `SmartSceneryAnalyzer.kt` offline ML Kit composition/exposure/sharpness/level scoring (`0-100`), `Sensor.TYPE_GYROSCOPE` stability, and `1.5s` auto-shutter hold ring
- [x] Step 7: `PostCaptureFrameSheet.kt` + non-blocking preview pill, clean unframed capture + non-destructive `DCIM/CineFrame` export (`Original`, `White 4:5`, `Dark 4:5`, `9:16 Story`), and safe `content://` share URIs
- [x] Step 8: Single compact top status pill (`FPS`, `EV`, `LUT`, `Auto-Frame`), clean bottom bar (`VIEW`, `LOOK`, `Shutter`, `FLIP`, `PRO`), `PRO` sheet (independent Zebras / Peaking / False Color, Histogram, `2.39:1` / `4:5` / `1:1` / `3x3` guides, JPEG quality `97`, explicit AE/AF lock, WB/Flicker/Torch), rotation support, `>=48dp` targets, and persistent settings

## Verified Device Hardware (`CineProbe`)
- Device: `samsung SM-E476B` | Android 17 (`API 37`) | `5.23 GB` RAM | OpenGL ES 3.2 | `gyro=true accel=true`
- `cam=0`: BACK `LIMITED` | `BURST_CAPTURE=true` | `12.5 MP` (`4080x3060`) | `NR=[OFF,FAST,HIGH_QUALITY,MINIMAL]`
- `cam=1`: FRONT `LIMITED` | `BURST_CAPTURE=true` | `12.0 MP` (`4000x3000`)
- `cam=2`: BACK ultra-wide `LIMITED` | `BURST_CAPTURE=true` | `5.0 MP` (`2576x1932`)
- `cam=3`: FRONT `LIMITED` | `BURST_CAPTURE=true` | `12.0 MP` (`4000x3000`)
