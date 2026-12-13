#include <android/bitmap.h>
#include <jni.h>
#include <cstdint>
#include <vector>
#include "burst_merge_core.hpp"

extern "C" JNIEXPORT jint JNICALL
Java_com_cineframe_camera_processing_YuvBurstDenoiser_nativeSelfTest(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jint a,
    jint b
) {
    return static_cast<jint>(cineframe::selfTestAdd(static_cast<int32_t>(a), static_cast<int32_t>(b)));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_cineframe_camera_processing_YuvBurstDenoiser_nativeMergeBurst(
    JNIEnv* env,
    jobject /* thiz */,
    jobjectArray yPlanes,
    jobjectArray uPlanes,
    jobjectArray vPlanes,
    jint width,
    jint height,
    jint iso,
    jfloat shadowLiftStrength,
    jfloat evOffset,
    jobject outBitmap,
    jdoubleArray outMetrics
) {
    if (!yPlanes || !uPlanes || !vPlanes || !outBitmap || width < 8 || height < 8) {
        return -1;
    }

    const jsize count = env->GetArrayLength(yPlanes);
    if (count <= 0 || env->GetArrayLength(uPlanes) != count || env->GetArrayLength(vPlanes) != count) {
        return -1;
    }

    const int32_t w = static_cast<int32_t>(width);
    const int32_t h = static_cast<int32_t>(height);
    const int32_t cw = (w + 1) / 2;
    const int32_t ch = (h + 1) / 2;
    const jlong expectedY = static_cast<jlong>(w) * h;
    const jlong expectedUV = static_cast<jlong>(cw) * ch;

    std::vector<cineframe::YuvFrameView> views;
    views.reserve(static_cast<size_t>(count));

    for (jsize i = 0; i < count; ++i) {
        jobject yObj = env->GetObjectArrayElement(yPlanes, i);
        jobject uObj = env->GetObjectArrayElement(uPlanes, i);
        jobject vObj = env->GetObjectArrayElement(vPlanes, i);

        const uint8_t* yPtr = yObj ? static_cast<const uint8_t*>(env->GetDirectBufferAddress(yObj)) : nullptr;
        const uint8_t* uPtr = uObj ? static_cast<const uint8_t*>(env->GetDirectBufferAddress(uObj)) : nullptr;
        const uint8_t* vPtr = vObj ? static_cast<const uint8_t*>(env->GetDirectBufferAddress(vObj)) : nullptr;

        const jlong yCap = yObj ? env->GetDirectBufferCapacity(yObj) : -1;
        const jlong uCap = uObj ? env->GetDirectBufferCapacity(uObj) : -1;
        const jlong vCap = vObj ? env->GetDirectBufferCapacity(vObj) : -1;

        if (yObj) env->DeleteLocalRef(yObj);
        if (uObj) env->DeleteLocalRef(uObj);
        if (vObj) env->DeleteLocalRef(vObj);

        if (!yPtr || !uPtr || !vPtr || yCap < expectedY || uCap < expectedUV || vCap < expectedUV) {
            return -1;
        }
        views.push_back({yPtr, uPtr, vPtr, w, h});
    }

    AndroidBitmapInfo bmpInfo{};
    if (AndroidBitmap_getInfo(env, outBitmap, &bmpInfo) != ANDROID_BITMAP_RESULT_SUCCESS) {
        return -1;
    }
    if (bmpInfo.format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
        static_cast<int32_t>(bmpInfo.width) != w ||
        static_cast<int32_t>(bmpInfo.height) != h ||
        bmpInfo.stride != static_cast<uint32_t>(w * 4)) {
        return -1;
    }

    void* bmpPixels = nullptr;
    if (AndroidBitmap_lockPixels(env, outBitmap, &bmpPixels) != ANDROID_BITMAP_RESULT_SUCCESS || !bmpPixels) {
        return -1;
    }

    cineframe::BurstMergeParams params;
    params.iso = static_cast<int32_t>(iso);
    params.shadowLiftStrength = static_cast<float>(shadowLiftStrength);
    params.evOffset = static_cast<float>(evOffset);
    params.maxThreads = 4;

    cineframe::BurstMergeStats stats;
    const bool ok = cineframe::mergeBurstToRgb(
        views,
        params,
        static_cast<uint8_t*>(bmpPixels),
        4,
        &stats
    );

    AndroidBitmap_unlockPixels(env, outBitmap);

    if (!ok) {
        return -1;
    }

    if (outMetrics && env->GetArrayLength(outMetrics) >= 2) {
        jdouble metrics[2] = {stats.meanTileWeight, stats.rejectedTileFraction};
        env->SetDoubleArrayRegion(outMetrics, 0, 2, metrics);
    }
    return static_cast<jint>(stats.refIndex);
}
