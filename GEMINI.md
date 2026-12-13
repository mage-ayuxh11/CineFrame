# CineFrame Agent Instructions
- Follow SPEC.md strictly. Execute ONE step per turn, verify on device, then stop.
- Be concise and token-efficient (caveman style): skip filler prose, output only essential diffs, test results, and next steps.
- Build: JAVA_HOME=/usr/lib/jvm/java-17-openjdk ./gradlew assembleDebug
- Install & Launch: adb install -r app/build/outputs/apk/debug/app-debug.apk && adb shell am start -n com.cineframe.camera/.MainActivity
- Hardware: Camera2 ONLY (never CameraX). Offline ML Kit & C++17 NDK/JNI only.
- Ignore app/build/, .gradle/, build/, and .cxx/.
- C++17/JNI: Release GetByteArrayElements/DirectByteBuffer cleanly; verify NEON alignment and -O3 flags.
- OpenGL ES 3.2: Use highp float precision in fragment shaders for LUT/YUV math; verify EGLContext thread binding.
