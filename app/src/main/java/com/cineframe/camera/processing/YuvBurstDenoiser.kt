package com.cineframe.camera.processing

object YuvBurstDenoiser {
    init {
        System.loadLibrary("cineframe_native")
    }

    /** Minimal JNI round-trip check verifying native C++17 library load and execution. */
    external fun nativeSelfTest(a: Int, b: Int): Int
}
