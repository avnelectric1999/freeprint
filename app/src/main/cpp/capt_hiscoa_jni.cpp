/*
 * JNI bridge for the GPL-3.0 HiSCOA compressor.
 * Compressor implementation: muxoc/captdriver-lbp6000, Copyright (C) 2013 Alexey Galakhov.
 * See the original GPL-3.0 headers in hiscoa-compress.c and the repository LICENSE.
 */
#include <jni.h>
#include <cstdint>
#include <vector>
#include "hiscoa-compress.h"

extern "C" JNIEXPORT jbyteArray JNICALL
Java_crescentric_freeprint_otg_CaptCompressor_nativeCompress(
        JNIEnv *env, jobject, jbyteArray input, jint lineSize, jint rows, jboolean last) {
    if (!input || lineSize <= 0 || rows <= 0 || rows > 512) return nullptr;
    const jsize inputSize = env->GetArrayLength(input);
    const size_t expected = static_cast<size_t>(lineSize) * static_cast<size_t>(rows);
    if (expected != static_cast<size_t>(inputSize)) return nullptr;

    std::vector<uint8_t> pixels(expected);
    env->GetByteArrayRegion(input, 0, inputSize, reinterpret_cast<jbyte *>(pixels.data()));
    if (env->ExceptionCheck()) return nullptr;

    const size_t capacity = expected * 2;
    std::vector<uint8_t> compressed(capacity, 0);
    const size_t written = hiscoa_compress_band(
            compressed.data(), compressed.size(), pixels.data(),
            static_cast<unsigned>(lineSize), static_cast<unsigned>(rows),
            last ? HISCOA_EOB_LAST : HISCOA_EOB_NORMAL,
            &hiscoa_default_params);
    if (written == 0 || written > static_cast<size_t>(0xFF00)) return nullptr;

    jbyteArray output = env->NewByteArray(static_cast<jsize>(written));
    if (output) env->SetByteArrayRegion(output, 0, static_cast<jsize>(written),
                                        reinterpret_cast<const jbyte *>(compressed.data()));
    return output;
}
