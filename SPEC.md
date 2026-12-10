# CineFrame — Master Build Spec

## 1. Rules for the agent
- You are a senior Android camera engineer working in an existing app. Read a file before you edit it.
- No pivots, no full rewrites, no removed features. Use Camera2, not CameraX. Everything runs offline with no paid APIs.
- Do one step per turn. A step may touch other files only for wiring, and you must name them.
- Every step ends with a working app: ./gradlew assembleDebug, adb install -r, adb shell am start.
- Never say something works unless you ran it. If you could not test it, say so and give me the exact test.
- Never lose a photo. If a new capture path fails, fall back to a normal single JPEG.
- Check library versions at their official source, not from memory. Ask before upgrading Gradle, AGP or compileSdk.
- End each step with: files changed, how to test, what to send back. Then stop.

## 2. Goal
CineFrame helps beginners take well-framed, film-graded photos that are ready to post without editing. Pro tools stay one tap away. It must work well on mid-range phones with locked camera drivers.
Realistic target: this phone gives no RAW or manual sensor control. Aim for visibly less noise than a single shot, better framing and consistent colour. Do not promise to match GCam or flagship cameras.

## 3. Stack and test phone
- Kotlin, Java 17, Gradle 8.9, Jetpack Compose (Material 3 dark)
- Camera2, with OpenGL ES 3.2 shaders for preview and LUTs
- C++17 with Android NDK/JNI for the burst merge
- Google ML Kit with bundled (offline) models
- ExifInterface and MediaStore, saving to DCIM/CineFrame
- Computer: Linux, fish shell, ADB over USB
- Phone: Samsung SM-E476B, Android 17 (API 37), 5.23 GB RAM, GLES 3.2
- Cameras: LIMITED level, no RAW_SENSOR, no manual sensor. Main 12.5 MP f/1.8, ultra-wide 5 MP f/2.2, front 12 MP f/2.2

## 4. Already built (keep it working)
- DeviceCapabilityProfiler.kt: lens IDs, sizes, aperture, focal length, hardware level, RAM, GL version
- Camera2Controller.kt, CameraGLSurfaceView.kt, PassthroughShader.kt: 0.6x/1x/2x/4x and selfie, pinch zoom, tap focus, long-press AE/AF lock, EV, torch, white balance, antibanding, correct orientation
- ColorGradeEngine.kt, CubeLutEngine.kt: 6 film looks, user presets, .cube import, live preview and baked into the JPEG
- Focus peaking, zebras, false colour, aspect guides
- InstaFrameComposer.kt: 4:5 white, 4:5 dark and 9:16 story frames with EXIF

## 5. Feature specs

### 5.1 Capability probe
For every camera, log with tag CineProbe:
- The capabilities list, including whether BURST_CAPTURE is present
- isSessionConfigurationSupported for preview plus each large YUV_420_888 size
- Minimum frame duration and stall duration for those sizes
- Available noise reduction and edge modes
- AE compensation range and step size
- Whether the phone has a gyroscope

### 5.2 Six-frame burst
- Session: preview plus one YUV ImageReader at the largest size that passed the probe, with maxImages 8. Never assume full resolution works.
- Order: set EV on the preview, wait for AE to converge, lock AE and AWB, send captureBurst with 6 TEMPLATE_STILL_CAPTURE requests, then restore. If the user locked AE, keep their exposure.
- Copy the current zoom/crop, white balance, torch and antibanding settings into every burst request.
- Set only modes the camera lists. Edge mode: OFF if available. Noise reduction: start with FAST or MINIMAL, compare with HIGH_QUALITY, and keep whichever holds more detail after merging.
- Low light (start at ISO above 800 or exposure longer than 1/30 s, tunable): request about -1 EV and no more. Index = round(-1 / CONTROL_AE_COMPENSATION_STEP), clamped to the range. Log whether exposure time or ISO actually dropped.
- Copy planes into direct ByteBuffers, respecting rowStride and pixelStride, then close each Image at once. Match frames to TotalCaptureResult by timestamp.
- If fewer than 3 frames arrive within 4 s, save the best single frame. If the YUV session fails, use the old JPEG session.
- Merge in the background, show a spinner on the thumbnail, and run only one merge at a time.
- Debug switch: save the 6 YUV frames and their metadata, so they can be pulled with adb and tested on the computer.

### 5.3 Merge engine (C++)
- Write a plain C++ core with no Android headers, plus a thin JNI layer called from YuvBurstDenoiser.kt. The same core must compile on Linux and run on the saved frames.
- Reference frame: the sharpest of the first 3 (Laplacian variance on Y).
- Align the other frames coarse-to-fine with an image pyramid and 32x32 tiles.
- Merge Y, U and V. Weight each tile by its difference from the reference compared with expected noise, which rises with ISO. Blend overlapping tiles with a raised-cosine window. Where something moved, keep the reference.
- Working in 16-bit, lift shadows with a soft curve that protects highlights.
- Convert to RGB and confirm the saved colour matches the preview (check the YUV matrix and range). Then apply the existing LUT, encode JPEG with EXIF and save.
- Pass when: a 100% crop from a dim room is cleaner than a single shot, a waving hand leaves no ghost, there are no tile seams or green/purple tint, and saving takes under about 3 s.

### 5.4 SmartSceneryAnalyzer (auto-shutter)
- Frames: Every 350 ms, draw the ungraded camera texture into a separate small buffer (about 480x360) and read it back asynchronously with a PBO. Add no camera stream. Fix flip and rotation before ML Kit. Skip a frame while the last one is still processing. Run only when Auto-Frame is on. The histogram uses the graded preview and runs only while visible.
- Detectors: Image labeling for scene type, object detection in stream mode for the main subject box, and face detection for people (the object detector has no person category).
- Score out of 100:
  - Composition (40): Subject (eyes for faces) near a thirds point, or centred and symmetrical, and not cut by the edge. With no subject: horizon near a third line.
  - Sharpness (25): Laplacian variance compared with the recent best for this scene, so plain sky is not punished.
  - Exposure (20): Lose points for clipped highlights and crushed shadows.
  - Level (15): Tilt within 2 degrees. Full points for top-down shots.
  - A face cut by the frame edge keeps the score below the threshold.
- Trigger:
  - States: off, searching, arming, fired, cooldown.
  - Start arming at 70 or more. Cancel below 62.
  - The phone must stay steady for the full 1.5 s (gyroscope if present, otherwise accelerometer change). Any jolt resets the timer.
  - Show a ring around the shutter with "Framing... Hold steady".
  - After a shot, wait 3 s and require the scene to change before arming again.
  - Never arm while focusing, capturing, merging or while the PRO sheet is open.
  - When the score is low, show one short hint such as "Point a little left". Check the direction: turning the phone left moves the subject right in the frame.
  - In debug builds, show each score part for tuning.
  - The horizon bar is visual only. It never fires the shutter.

### 5.5 Main screen
- Full-screen graded preview with one top pill: FPS, EV, LUT, Auto-Frame toggle.
- Centre: focus reticle, optional thirds grid, horizon line.
- Bottom: lens selector above the shutter; Gallery, shutter with ring, look picker; PRO button.
- PRO sheet, hidden by default: zebras, focus peaking, false colour, RGB histogram, guides (2.39:1, 4:5, 1:1, 3x3), JPEG quality (bitrate only if video recording exists), EV, white balance, torch, AE/AF lock.
- Touch targets of at least 48 dp. Settings survive rotation and restart.

### 5.6 Post-capture frame sheet
- A small preview pill appears after each shot and opens the sheet when tapped. It never blocks the next shot. The sheet also opens from Gallery.
- Options: Original, White 4:5, Dark 4:5, 9:16 Story, using InstaFrameComposer.
- EXIF (device, focal length, f-stop, shutter, ISO) comes from the reference frame.
- Export saves a new file and never overwrites the original. Share through a content URI.
- Fit the whole photo inside the frame by default, with no surprise crop.

## 6. Build order
- Step 0: Probe in DeviceCapabilityProfiler.kt -> Pass when CineProbe log is captured and plan is adjusted to it.
- Step 1: app/build.gradle.kts: ML Kit, NDK, CMake (16 KB page aligned). Tell me if the NDK is missing -> Pass when app builds and a tiny JNI call works.
- Step 2: Camera2Controller.kt: burst, fallback, frame saving -> Pass when a photo saves from the sharpest frame.
- Step 3: C++ merge and a Linux test program -> Pass when merged result from saved frames looks right.
- Step 4: YuvBurstDenoiser.kt wired into capture -> Pass when it passes the 5.3 checks on the phone.
- Step 5: Frame readback in the GL files -> Pass when frames are upright and preview stays smooth.
- Step 6: SmartSceneryAnalyzer.kt -> Pass when trigger rules work on the phone.
- Step 7: PostCaptureFrameSheet.kt -> Pass when all four styles export.
- Step 8: MainActivity.kt new layout -> Pass when every old feature is still reachable.

## 7. Final test
- Every lens and selfie saves upright in portrait and landscape.
- Bright, indoor and night shots: no crash, no colour tint.
- 20 quick shots: no out-of-memory crash.
- Phone resting on a table with Auto-Frame on: fires once, not repeatedly.
- Walking or shaking: never fires.
- Saved colour matches the preview for every look.
- Leaving the app during a merge does not lose the photo.
