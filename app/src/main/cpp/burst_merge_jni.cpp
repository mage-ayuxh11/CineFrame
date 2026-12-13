#include <jni.h>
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
