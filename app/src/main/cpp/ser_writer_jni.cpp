#include <android/log.h>
#include <jni.h>

#include <cstdint>
#include <string>

#include "ser_writer.hpp"

#define LOG_TAG "SerWriterJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

inline astro::AsyncSerWriter* fromHandle(jlong handle) {
    return reinterpret_cast<astro::AsyncSerWriter*>(handle);
}

std::string jstringToStd(JNIEnv* env, jstring jstr) {
    if (!jstr) return {};
    const char* chars = env->GetStringUTFChars(jstr, nullptr);
    if (!chars) return {};
    std::string out(chars);
    env->ReleaseStringUTFChars(jstr, chars);
    return out;
}

astro::SerConfig makeConfig(JNIEnv* env,
                            jint width, jint height, jint pixelDepth, jint colorId,
                            jint ringSlots, jboolean writeTrailer,
                            jstring observer, jstring instrument, jstring telescope) {
    astro::SerConfig cfg;
    cfg.width              = width;
    cfg.height             = height;
    cfg.pixelDepthPerPlane = pixelDepth;
    cfg.colorId            = static_cast<astro::SerColorId>(colorId);
    cfg.ringBufferSlots    = ringSlots;
    cfg.writeUtcTrailer    = (writeTrailer == JNI_TRUE);
    cfg.observer           = jstringToStd(env, observer);
    cfg.instrument         = jstringToStd(env, instrument);
    cfg.telescope          = jstringToStd(env, telescope);
    return cfg;
}

} // namespace

extern "C" {

// Package: com.astro.eyepiece.recorder.SerRecorderBridge

JNIEXPORT jlong JNICALL
Java_com_astro_eyepiece_recorder_SerRecorderBridge_nativeCreate(JNIEnv*, jobject) {
    return reinterpret_cast<jlong>(new astro::AsyncSerWriter());
}

JNIEXPORT void JNICALL
Java_com_astro_eyepiece_recorder_SerRecorderBridge_nativeDestroy(JNIEnv*, jobject, jlong handle) {
    auto* writer = fromHandle(handle);
    if (writer) {
        writer->close();
        delete writer;
    }
}

JNIEXPORT jboolean JNICALL
Java_com_astro_eyepiece_recorder_SerRecorderBridge_nativeOpenPath(
    JNIEnv* env, jobject, jlong handle,
    jstring filePath,
    jint width, jint height, jint pixelDepth, jint colorId,
    jint ringSlots, jboolean writeTrailer,
    jstring observer, jstring instrument, jstring telescope) {
    auto* writer = fromHandle(handle);
    if (!writer) return JNI_FALSE;

    const std::string path = jstringToStd(env, filePath);
    auto cfg = makeConfig(env, width, height, pixelDepth, colorId,
                          ringSlots, writeTrailer, observer, instrument, telescope);
    const bool ok = writer->open(path, cfg);
    if (!ok) LOGE("Failed to open SER path: %s", path.c_str());
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_astro_eyepiece_recorder_SerRecorderBridge_nativeOpenFd(
    JNIEnv* env, jobject, jlong handle,
    jint posixFd,
    jint width, jint height, jint pixelDepth, jint colorId,
    jint ringSlots, jboolean writeTrailer,
    jstring observer, jstring instrument, jstring telescope) {
    auto* writer = fromHandle(handle);
    if (!writer) return JNI_FALSE;

    auto cfg = makeConfig(env, width, height, pixelDepth, colorId,
                          ringSlots, writeTrailer, observer, instrument, telescope);
    const bool ok = writer->openFd(posixFd, cfg);
    if (!ok) LOGE("Failed to open SER fd: %d", posixFd);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_astro_eyepiece_recorder_SerRecorderBridge_nativeEnqueueRawFrame(
    JNIEnv* env, jobject, jlong handle, jobject directBuffer, jint byteSize) {
    auto* writer = fromHandle(handle);
    if (!writer || !directBuffer) return JNI_FALSE;

    auto* ptr = static_cast<const uint8_t*>(env->GetDirectBufferAddress(directBuffer));
    const jlong cap = env->GetDirectBufferCapacity(directBuffer);
    if (!ptr || byteSize <= 0 || cap < byteSize) return JNI_FALSE;

    return writer->enqueueRawFrame(ptr, static_cast<size_t>(byteSize)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_astro_eyepiece_recorder_SerRecorderBridge_nativeEnqueueYuyvAsRgb8(
    JNIEnv* env, jobject, jlong handle, jobject yuyvDirectBuffer, jint byteSize) {
    auto* writer = fromHandle(handle);
    if (!writer || !yuyvDirectBuffer) return JNI_FALSE;

    auto* ptr = static_cast<const uint8_t*>(env->GetDirectBufferAddress(yuyvDirectBuffer));
    const jlong cap = env->GetDirectBufferCapacity(yuyvDirectBuffer);
    if (!ptr || byteSize <= 0 || cap < byteSize) return JNI_FALSE;

    return writer->enqueueYuyvAsRgb8(ptr, static_cast<size_t>(byteSize)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_astro_eyepiece_recorder_SerRecorderBridge_nativeClose(JNIEnv*, jobject, jlong handle) {
    auto* writer = fromHandle(handle);
    if (writer) writer->close();
}

// Writes [framesEnqueued, framesWritten, framesDropped, bytesWritten, isRecording(0/1)] into outStats[5]
JNIEXPORT void JNICALL
Java_com_astro_eyepiece_recorder_SerRecorderBridge_nativeGetStats(
    JNIEnv* env, jobject, jlong handle, jlongArray outStats) {
    auto* writer = fromHandle(handle);
    if (!writer || !outStats || env->GetArrayLength(outStats) < 5) return;

    const auto st = writer->stats();
    const jlong buf[5] = {
        static_cast<jlong>(st.framesEnqueued),
        static_cast<jlong>(st.framesWritten),
        static_cast<jlong>(st.framesDropped),
        static_cast<jlong>(st.bytesWritten),
        st.isRecording ? 1L : 0L
    };
    env->SetLongArrayRegion(outStats, 0, 5, buf);
}


JNIEXPORT jboolean JNICALL
Java_com_astro_eyepiece_recorder_SerRecorderBridge_nativeEnqueueNv21AsRgb8(
    JNIEnv* env, jobject, jlong handle, jbyteArray nv21Array, jint byteSize) {
    auto* writer = fromHandle(handle);
    if (!writer || !nv21Array || byteSize <= 0) return JNI_FALSE;
    if (env->GetArrayLength(nv21Array) < byteSize) return JNI_FALSE;
    auto* ptr = reinterpret_cast<uint8_t*>(env->GetByteArrayElements(nv21Array, nullptr));
    if (!ptr) return JNI_FALSE;
    const bool ok = writer->enqueueNv21AsRgb8(ptr, static_cast<size_t>(byteSize));
    env->ReleaseByteArrayElements(nv21Array, reinterpret_cast<jbyte*>(ptr), JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}

} // extern "C"
