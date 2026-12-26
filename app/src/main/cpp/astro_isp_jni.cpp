#include <GLES3/gl3.h>
#include <android/log.h>
#include <jni.h>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <vector>

#include "live_stacker.hpp"

#define LOG_TAG "AstroIspJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

// Native session context owned by Kotlin AstroIspBridge via opaque jlong handle
struct NativeIspSession {
    std::mutex mutex;
    astro::LiveStacker stacker;

    // Staging buffers for building Master Dark / Master Flat incrementally
    std::vector<astro::ImageF32> darkStaging;
    std::vector<astro::ImageF32> flatStaging;
    astro::ImageF32 masterDarkCache;

    // Reusable RGBA float scratch buffer for fast OpenGL ES 3.0 texture upload
    std::vector<float> glRgbaScratch;
    int lastGlTexW = 0;
    int lastGlTexH = 0;
};

inline NativeIspSession* fromHandle(jlong handle) {
    return reinterpret_cast<NativeIspSession*>(handle);
}

inline bool validFrameDims(jint width, jint height) {
    return width > 0 && height > 0 && width <= 8192 && height <= 8192;
}

// Fast BT.601 Full-Range YUYV (4:2:2) -> ImageF32 [0.0, 1.0] conversion
astro::ImageF32 yuyvToImageF32(const uint8_t* yuyv, int width, int height) {
    astro::ImageF32 img(width, height);
    constexpr float kInv255 = 1.0f / 255.0f;
    const int pairsPerRow = width / 2;

    for (int y = 0; y < height; ++y) {
        const uint8_t* rowSrc = yuyv + static_cast<size_t>(y) * width * 2;
        float* rowDst = img.pixelPtr(0, y);

        for (int p = 0; p < pairsPerRow; ++p) {
            const float y0 = static_cast<float>(rowSrc[p * 4 + 0]) * kInv255;
            const float u  = static_cast<float>(rowSrc[p * 4 + 1]) * kInv255 - 0.5f;
            const float y1 = static_cast<float>(rowSrc[p * 4 + 2]) * kInv255;
            const float v  = static_cast<float>(rowSrc[p * 4 + 3]) * kInv255 - 0.5f;

            const float rOff =  1.40200f * v;
            const float gOff = -0.34414f * u - 0.71414f * v;
            const float bOff =  1.77200f * u;

            float* dst0 = rowDst + static_cast<size_t>(p * 2) * 3;
            dst0[0] = std::clamp(y0 + rOff, 0.0f, 1.0f);
            dst0[1] = std::clamp(y0 + gOff, 0.0f, 1.0f);
            dst0[2] = std::clamp(y0 + bOff, 0.0f, 1.0f);

            float* dst1 = dst0 + 3;
            dst1[0] = std::clamp(y1 + rOff, 0.0f, 1.0f);
            dst1[1] = std::clamp(y1 + gOff, 0.0f, 1.0f);
            dst1[2] = std::clamp(y1 + bOff, 0.0f, 1.0f);
        }
    }
    return img;
}

// Compute SharpCap/PixInsight-style Auto-Stretch (blackPoint, midtones, whitePoint)
void computeAutoStretchParams(const astro::ImageF32& img,
                              float targetBg,
                              float shadowSigma,
                              float& outBlack,
                              float& outMid,
                              float& outWhite) {
    outBlack = 0.0f;
    outMid   = 0.5f;
    outWhite = 1.0f;
    if (img.empty()) return;

    const size_t numPixels = static_cast<size_t>(img.width) * img.height;
    const size_t step = std::max<size_t>(1, numPixels / 16384);
    std::vector<float> sample;
    sample.reserve(numPixels / step + 1);

    for (size_t p = 0; p < numPixels; p += step) {
        const float* px = &img.data[p * 3];
        sample.push_back(0.2126f * px[0] + 0.7152f * px[1] + 0.0722f * px[2]);
    }
    auto midIt = sample.begin() + sample.size() / 2;
    std::nth_element(sample.begin(), midIt, sample.end());
    const float median = *midIt;

    for (float& v : sample) v = std::fabs(v - median);
    std::nth_element(sample.begin(), midIt, sample.end());
    const float sigma = std::max(*midIt * 1.4826f, 1e-4f);

    outBlack = std::clamp(median - shadowSigma * sigma, 0.0f, 0.95f);
    outWhite = 1.0f;

    const float x = std::clamp((median - outBlack) / std::max(outWhite - outBlack, 1e-5f), 0.0005f, 0.999f);
    const float t = std::clamp(targetBg, 0.05f, 0.5f);
    const float denom = 2.0f * t * x - t - x;
    if (std::fabs(denom) > 1e-6f) {
        outMid = std::clamp((x * (t - 1.0f)) / denom, 0.002f, 0.998f);
    }
}

// Fast BT.601 Full-Range NV21 (YUV420SP) -> ImageF32 [0.0, 1.0]
astro::ImageF32 nv21ToImageF32(const uint8_t* nv21, int width, int height) {
    astro::ImageF32 img(width, height);
    constexpr float kInv255 = 1.0f / 255.0f;
    const uint8_t* vuPlane = nv21 + static_cast<size_t>(width) * height;

    for (int y = 0; y < height; ++y) {
        const uint8_t* yRow = nv21 + static_cast<size_t>(y) * width;
        const uint8_t* vuRow = vuPlane + static_cast<size_t>(y >> 1) * width;
        float* dstRow = img.pixelPtr(0, y);
        for (int x = 0; x < width; ++x) {
            const float yf = static_cast<float>(yRow[x]) * kInv255;
            const int uvIdx = x & ~1;
            const float vf = static_cast<float>(vuRow[uvIdx]) * kInv255 - 0.5f;
            const float uf = static_cast<float>(vuRow[uvIdx + 1]) * kInv255 - 0.5f;

            float* dst = dstRow + static_cast<size_t>(x) * 3;
            dst[0] = std::clamp(yf + 1.40200f * vf, 0.0f, 1.0f);
            dst[1] = std::clamp(yf - 0.34414f * uf - 0.71414f * vf, 0.0f, 1.0f);
            dst[2] = std::clamp(yf + 1.77200f * uf, 0.0f, 1.0f);
        }
    }
    return img;
}

// Compute real-time Focus Assist metrics on a grayscale ROI patch [0..255]:
//   outMetrics[0] = Star FWHM (pixels, 0 if no clear point source)
//   outMetrics[1] = Lunar/Planetary Edge Sharpness (Laplacian std-dev * 10)
//   outMetrics[2] = Peak Luminance (0..255)
//   outMetrics[3] = Local Contrast (peak - border median)
void computeFocusMetricsFromLumaPatch(const std::vector<float>& luma, int roiSize, float outMetrics[4]) {
    outMetrics[0] = 0.0f;
    outMetrics[1] = 0.0f;
    outMetrics[2] = 0.0f;
    outMetrics[3] = 0.0f;
    if (roiSize < 8 || static_cast<int>(luma.size()) < roiSize * roiSize) return;

    // 1. Border median background estimate
    std::vector<float> border;
    border.reserve(roiSize * 4);
    for (int x = 0; x < roiSize; ++x) {
        border.push_back(luma[x]);
        border.push_back(luma[(roiSize - 1) * roiSize + x]);
    }
    for (int y = 1; y < roiSize - 1; ++y) {
        border.push_back(luma[y * roiSize]);
        border.push_back(luma[y * roiSize + (roiSize - 1)]);
    }
    auto midIt = border.begin() + border.size() / 2;
    std::nth_element(border.begin(), midIt, border.end());
    const float bg = *midIt;

    // 2. Find peak pixel inside ROI (avoiding 2px edge)
    float peakVal = 0.0f;
    int peakX = roiSize / 2;
    int peakY = roiSize / 2;
    for (int y = 2; y < roiSize - 2; ++y) {
        const int rowOff = y * roiSize;
        for (int x = 2; x < roiSize - 2; ++x) {
            const float v = luma[rowOff + x];
            if (v > peakVal) {
                peakVal = v;
                peakX = x;
                peakY = y;
            }
        }
    }

    const float contrast = std::max(0.0f, peakVal - bg);
    outMetrics[2] = peakVal;
    outMetrics[3] = contrast;

    // 3. Lunar / planetary edge sharpness via 4-neighbor Laplacian variance
    double lapSum = 0.0;
    double lapSqSum = 0.0;
    int lapCount = 0;
    for (int y = 1; y < roiSize - 1; ++y) {
        const int rowOff = y * roiSize;
        for (int x = 1; x < roiSize - 1; ++x) {
            const double lap = -4.0 * luma[rowOff + x]
                + luma[rowOff + x - 1]
                + luma[rowOff + x + 1]
                + luma[(y - 1) * roiSize + x]
                + luma[(y + 1) * roiSize + x];
            lapSum += lap;
            lapSqSum += lap * lap;
            ++lapCount;
        }
    }
    if (lapCount > 0) {
        const double mean = lapSum / lapCount;
        const double var = std::max(0.0, (lapSqSum / lapCount) - mean * mean);
        outMetrics[1] = static_cast<float>(std::sqrt(var) * 10.0);
    }

    // 4. Star FWHM via intensity-weighted second moment around local peak
    if (contrast >= 8.0f) {
        const int radius = std::min(8, roiSize / 3);
        const float thresh = bg + contrast * 0.20f;
        double sumW = 0.0;
        double sumWX = 0.0;
        double sumWY = 0.0;

        const int y0 = std::max(1, peakY - radius);
        const int y1 = std::min(roiSize - 2, peakY + radius);
        const int x0 = std::max(1, peakX - radius);
        const int x1 = std::min(roiSize - 2, peakX + radius);

        for (int y = y0; y <= y1; ++y) {
            const int rowOff = y * roiSize;
            for (int x = x0; x <= x1; ++x) {
                const float v = luma[rowOff + x];
                if (v > thresh) {
                    const double w = static_cast<double>(v - bg);
                    sumW += w;
                    sumWX += w * x;
                    sumWY += w * y;
                }
            }
        }

        if (sumW > 1e-3) {
            const double cx = sumWX / sumW;
            const double cy = sumWY / sumW;
            double sumWR2 = 0.0;
            for (int y = y0; y <= y1; ++y) {
                const int rowOff = y * roiSize;
                for (int x = x0; x <= x1; ++x) {
                    const float v = luma[rowOff + x];
                    if (v > thresh) {
                        const double w = static_cast<double>(v - bg);
                        const double dx = x - cx;
                        const double dy = y - cy;
                        sumWR2 += w * (dx * dx + dy * dy);
                    }
                }
            }
            const double sigma = std::sqrt(std::max(0.05, (sumWR2 / sumW) * 0.5));
            const float fwhm = static_cast<float>(2.354820045 * sigma);
            outMetrics[0] = std::clamp(fwhm, 0.8f, 25.0f);
        }
    }
}

} // namespace

extern "C" {

// Package: com.astro.eyepiece.isp.AstroIspBridge

JNIEXPORT jlong JNICALL
Java_com_astro_eyepiece_isp_AstroIspBridge_nativeCreate(JNIEnv*, jobject) {
    auto* session = new NativeIspSession();
    LOGI("Created NativeIspSession %p", session);
    return reinterpret_cast<jlong>(session);
}

JNIEXPORT void JNICALL
Java_com_astro_eyepiece_isp_AstroIspBridge_nativeDestroy(JNIEnv*, jobject, jlong handle) {
    auto* session = fromHandle(handle);
    if (session) {
        LOGI("Destroying NativeIspSession %p", session);
        delete session;
    }
}

JNIEXPORT void JNICALL
Java_com_astro_eyepiece_isp_AstroIspBridge_nativeReset(JNIEnv*, jobject, jlong handle) {
    auto* session = fromHandle(handle);
    if (!session) return;
    std::lock_guard<std::mutex> lock(session->mutex);
    session->stacker.reset();
}

JNIEXPORT void JNICALL
Java_com_astro_eyepiece_isp_AstroIspBridge_nativeConfigure(
    JNIEnv*, jobject, jlong handle,
    jfloat starSigmaThreshold, jint maxStars, jint minStars,
    jfloat maxAllowedFwhm, jfloat matchTolerancePx) {
    auto* session = fromHandle(handle);
    if (!session) return;

    astro::StackConfig cfg;
    cfg.starSigmaThreshold = starSigmaThreshold;
    cfg.maxStarsForAlign   = maxStars;
    cfg.minStarsRequired   = minStars;
    cfg.maxAllowedFwhm     = maxAllowedFwhm;
    cfg.matchTolerancePx   = matchTolerancePx;

    std::lock_guard<std::mutex> lock(session->mutex);
    session->stacker.setConfig(cfg);
}

JNIEXPORT jint JNICALL
Java_com_astro_eyepiece_isp_AstroIspBridge_nativeAddDarkFrameYuyv(
    JNIEnv* env, jobject, jlong handle, jobject yuyvBuffer, jint width, jint height) {
    auto* session = fromHandle(handle);
    if (!session || !yuyvBuffer || !validFrameDims(width, height)) return 0;

    auto* ptr = static_cast<const uint8_t*>(env->GetDirectBufferAddress(yuyvBuffer));
    const jlong capacity = env->GetDirectBufferCapacity(yuyvBuffer);
    if (!ptr || capacity < static_cast<jlong>(width) * height * 2) {
        LOGE("Invalid direct YUYV buffer for dark frame");
        return 0;
    }

    auto img = yuyvToImageF32(ptr, width, height);
    std::lock_guard<std::mutex> lock(session->mutex);
    if (!session->darkStaging.empty() && (session->darkStaging[0].width != img.width || session->darkStaging[0].height != img.height)) {
        session->darkStaging.clear();
    }
    session->darkStaging.push_back(std::move(img));
    return static_cast<jint>(session->darkStaging.size());
}

JNIEXPORT jboolean JNICALL
Java_com_astro_eyepiece_isp_AstroIspBridge_nativeFinalizeMasterDark(JNIEnv*, jobject, jlong handle) {
    auto* session = fromHandle(handle);
    if (!session) return JNI_FALSE;

    std::lock_guard<std::mutex> lock(session->mutex);
    if (session->darkStaging.empty()) return JNI_FALSE;
    session->masterDarkCache = astro::CalibrationManager::buildMasterDark(session->darkStaging);
    session->stacker.calibration().setMasterDark(session->masterDarkCache);
    session->darkStaging.clear();
    session->darkStaging.shrink_to_fit();
    return JNI_TRUE;
}

JNIEXPORT jint JNICALL
Java_com_astro_eyepiece_isp_AstroIspBridge_nativeAddFlatFrameYuyv(
    JNIEnv* env, jobject, jlong handle, jobject yuyvBuffer, jint width, jint height) {
    auto* session = fromHandle(handle);
    if (!session || !yuyvBuffer || !validFrameDims(width, height)) return 0;

    auto* ptr = static_cast<const uint8_t*>(env->GetDirectBufferAddress(yuyvBuffer));
    const jlong capacity = env->GetDirectBufferCapacity(yuyvBuffer);
    if (!ptr || capacity < static_cast<jlong>(width) * height * 2) {
        LOGE("Invalid direct YUYV buffer for flat frame");
        return 0;
    }

    auto img = yuyvToImageF32(ptr, width, height);
    std::lock_guard<std::mutex> lock(session->mutex);
    if (!session->flatStaging.empty() && (session->flatStaging[0].width != img.width || session->flatStaging[0].height != img.height)) {
        session->flatStaging.clear();
    }
    session->flatStaging.push_back(std::move(img));
    return static_cast<jint>(session->flatStaging.size());
}

JNIEXPORT jboolean JNICALL
Java_com_astro_eyepiece_isp_AstroIspBridge_nativeFinalizeMasterFlat(JNIEnv*, jobject, jlong handle) {
    auto* session = fromHandle(handle);
    if (!session) return JNI_FALSE;

    std::lock_guard<std::mutex> lock(session->mutex);
    if (session->flatStaging.empty()) return JNI_FALSE;
    const astro::ImageF32* darkPtr = session->masterDarkCache.empty() ? nullptr : &session->masterDarkCache;
    auto masterFlat = astro::CalibrationManager::buildMasterFlat(session->flatStaging, darkPtr);
    session->stacker.calibration().setMasterFlat(masterFlat);
    session->flatStaging.clear();
    session->flatStaging.shrink_to_fit();
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_astro_eyepiece_isp_AstroIspBridge_nativeClearCalibration(JNIEnv*, jobject, jlong handle) {
    auto* session = fromHandle(handle);
    if (!session) return;
    std::lock_guard<std::mutex> lock(session->mutex);
    session->darkStaging.clear();
    session->flatStaging.clear();
    session->masterDarkCache = {};
    session->stacker.calibration().clearDark();
    session->stacker.calibration().clearFlat();
}

JNIEXPORT void JNICALL
Java_com_astro_eyepiece_isp_AstroIspBridge_nativeClearCalibrationStaging(
    JNIEnv*, jobject, jlong handle, jboolean clearDark, jboolean clearFlat) {
    auto* session = fromHandle(handle);
    if (!session) return;
    std::lock_guard<std::mutex> lock(session->mutex);
    if (clearDark == JNI_TRUE) session->darkStaging.clear();
    if (clearFlat == JNI_TRUE) session->flatStaging.clear();
}

JNIEXPORT jboolean JNICALL
Java_com_astro_eyepiece_isp_AstroIspBridge_nativeProcessFrameYuyv(
    JNIEnv* env, jobject, jlong handle,
    jobject yuyvBuffer, jint width, jint height, jfloatArray outStats) {
    auto* session = fromHandle(handle);
    if (!session || !yuyvBuffer || !validFrameDims(width, height)) return JNI_FALSE;

    auto* ptr = static_cast<const uint8_t*>(env->GetDirectBufferAddress(yuyvBuffer));
    const jlong capacity = env->GetDirectBufferCapacity(yuyvBuffer);
    if (!ptr || capacity < static_cast<jlong>(width) * height * 2) {
        LOGE("Invalid direct YUYV buffer in nativeProcessFrameYuyv");
        return JNI_FALSE;
    }

    auto frame = yuyvToImageF32(ptr, width, height);

    bool accepted = false;
    astro::StackStats st;
    {
        std::lock_guard<std::mutex> lock(session->mutex);
        accepted = session->stacker.processFrame(std::move(frame));
        st = session->stacker.stats();
    }

    if (outStats && env->GetArrayLength(outStats) >= 8) {
        float buf[8] = {
            static_cast<float>(st.framesAccepted),
            static_cast<float>(st.framesRejected),
            static_cast<float>(st.lastStarsFound),
            static_cast<float>(st.lastTransform.inliers),
            st.lastFrameFwhm,
            st.lastTransform.dx,
            st.lastTransform.dy,
            st.lastTransform.thetaRad * 57.2957795f
        };
        env->SetFloatArrayRegion(outStats, 0, 8, buf);
    }
    return accepted ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_astro_eyepiece_isp_AstroIspBridge_nativeComputeAutoStretch(
    JNIEnv* env, jobject, jlong handle,
    jfloat targetBg, jfloat shadowSigma, jfloatArray outMtf) {
    auto* session = fromHandle(handle);
    if (!session || !outMtf || env->GetArrayLength(outMtf) < 3) return JNI_FALSE;

    float b = 0.0f, m = 0.5f, w = 1.0f;
    {
        std::lock_guard<std::mutex> lock(session->mutex);
        const auto& stacked = session->stacker.stackedImage();
        if (stacked.empty()) return JNI_FALSE;
        computeAutoStretchParams(stacked, targetBg, shadowSigma, b, m, w);
    }

    float params[3] = {b, m, w};
    env->SetFloatArrayRegion(outMtf, 0, 3, params);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_astro_eyepiece_isp_AstroIspBridge_nativeUploadStackToGlTexture(
    JNIEnv*, jobject, jlong handle, jint textureId, jboolean allocateStorage) {
    auto* session = fromHandle(handle);
    if (!session || textureId <= 0) return JNI_FALSE;

    std::lock_guard<std::mutex> lock(session->mutex);
    const auto& img = session->stacker.stackedImage();
    if (img.empty()) return JNI_FALSE;
    const int w = img.width;
    const int h = img.height;

    const size_t numPixels = static_cast<size_t>(w) * h;
    session->glRgbaScratch.resize(numPixels * 4);
    const float* src = img.data.data();
    float* dst = session->glRgbaScratch.data();
    for (size_t p = 0; p < numPixels; ++p) {
        dst[p * 4 + 0] = src[p * 3 + 0];
        dst[p * 4 + 1] = src[p * 3 + 1];
        dst[p * 4 + 2] = src[p * 3 + 2];
        dst[p * 4 + 3] = 1.0f;
    }

    const bool needAlloc = (allocateStorage == JNI_TRUE) ||
                           (w != session->lastGlTexW) ||
                           (h != session->lastGlTexH);
    glBindTexture(GL_TEXTURE_2D, static_cast<GLuint>(textureId));
    glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
    if (needAlloc) {
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA16F, w, h, 0,
                     GL_RGBA, GL_FLOAT, session->glRgbaScratch.data());
        session->lastGlTexW = w;
        session->lastGlTexH = h;
    } else {
        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h,
                        GL_RGBA, GL_FLOAT, session->glRgbaScratch.data());
    }
    glBindTexture(GL_TEXTURE_2D, 0);
    return (glGetError() == GL_NO_ERROR) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_astro_eyepiece_isp_AstroIspBridge_nativeAddDarkFrameNv21(
    JNIEnv* env, jobject, jlong handle, jbyteArray nv21Array, jint width, jint height) {
    auto* session = fromHandle(handle);
    if (!session || !nv21Array || !validFrameDims(width, height)) return 0;
    const jlong len = env->GetArrayLength(nv21Array);
    if (len < static_cast<jlong>(width) * height * 3 / 2) return 0;
    auto* ptr = reinterpret_cast<uint8_t*>(env->GetByteArrayElements(nv21Array, nullptr));
    if (!ptr) return 0;
    auto img = nv21ToImageF32(ptr, width, height);
    env->ReleaseByteArrayElements(nv21Array, reinterpret_cast<jbyte*>(ptr), JNI_ABORT);
    std::lock_guard<std::mutex> lock(session->mutex);
    if (!session->darkStaging.empty() && (session->darkStaging[0].width != img.width || session->darkStaging[0].height != img.height)) {
        session->darkStaging.clear();
    }
    session->darkStaging.push_back(std::move(img));
    return static_cast<jint>(session->darkStaging.size());
}

JNIEXPORT jint JNICALL
Java_com_astro_eyepiece_isp_AstroIspBridge_nativeAddFlatFrameNv21(
    JNIEnv* env, jobject, jlong handle, jbyteArray nv21Array, jint width, jint height) {
    auto* session = fromHandle(handle);
    if (!session || !nv21Array || !validFrameDims(width, height)) return 0;
    const jlong len = env->GetArrayLength(nv21Array);
    if (len < static_cast<jlong>(width) * height * 3 / 2) return 0;
    auto* ptr = reinterpret_cast<uint8_t*>(env->GetByteArrayElements(nv21Array, nullptr));
    if (!ptr) return 0;
    auto img = nv21ToImageF32(ptr, width, height);
    env->ReleaseByteArrayElements(nv21Array, reinterpret_cast<jbyte*>(ptr), JNI_ABORT);
    std::lock_guard<std::mutex> lock(session->mutex);
    if (!session->flatStaging.empty() && (session->flatStaging[0].width != img.width || session->flatStaging[0].height != img.height)) {
        session->flatStaging.clear();
    }
    session->flatStaging.push_back(std::move(img));
    return static_cast<jint>(session->flatStaging.size());
}

JNIEXPORT jboolean JNICALL
Java_com_astro_eyepiece_isp_AstroIspBridge_nativeProcessFrameNv21(
    JNIEnv* env, jobject, jlong handle,
    jbyteArray nv21Array, jint width, jint height, jfloatArray outStats) {
    auto* session = fromHandle(handle);
    if (!session || !nv21Array || !validFrameDims(width, height)) return JNI_FALSE;
    const jlong len = env->GetArrayLength(nv21Array);
    if (len < static_cast<jlong>(width) * height * 3 / 2) return JNI_FALSE;

    auto* ptr = reinterpret_cast<uint8_t*>(env->GetByteArrayElements(nv21Array, nullptr));
    if (!ptr) return JNI_FALSE;
    auto frame = nv21ToImageF32(ptr, width, height);
    env->ReleaseByteArrayElements(nv21Array, reinterpret_cast<jbyte*>(ptr), JNI_ABORT);

    bool accepted = false;
    astro::StackStats st;
    {
        std::lock_guard<std::mutex> lock(session->mutex);
        accepted = session->stacker.processFrame(std::move(frame));
        st = session->stacker.stats();
    }

    if (outStats && env->GetArrayLength(outStats) >= 8) {
        float buf[8] = {
            static_cast<float>(st.framesAccepted),
            static_cast<float>(st.framesRejected),
            static_cast<float>(st.lastStarsFound),
            static_cast<float>(st.lastTransform.inliers),
            st.lastFrameFwhm,
            st.lastTransform.dx,
            st.lastTransform.dy,
            st.lastTransform.thetaRad * 57.2957795f
        };
        env->SetFloatArrayRegion(outStats, 0, 8, buf);
    }
    return accepted ? JNI_TRUE : JNI_FALSE;
}

// Fast 256-bin log-normalized luminance histogram from NV21 Y-plane (4x4 stride -> <0.3 ms)
JNIEXPORT jboolean JNICALL
Java_com_astro_eyepiece_isp_AstroIspBridge_nativeComputeHistogramNv21(
    JNIEnv* env, jobject, jbyteArray nv21Array, jint width, jint height, jfloatArray outBins) {
    if (!nv21Array || !outBins || !validFrameDims(width, height) || env->GetArrayLength(outBins) < 256) return JNI_FALSE;
    const jlong len = env->GetArrayLength(nv21Array);
    if (len < static_cast<jlong>(width) * height) return JNI_FALSE;

    auto* ptr = reinterpret_cast<uint8_t*>(env->GetByteArrayElements(nv21Array, nullptr));
    if (!ptr) return JNI_FALSE;
    uint32_t bins[256] = {0};
    for (int y = 0; y < height; y += 4) {
        const uint8_t* row = ptr + static_cast<size_t>(y) * width;
        for (int x = 0; x < width; x += 4) {
            ++bins[row[x]];
        }
    }
    env->ReleaseByteArrayElements(nv21Array, reinterpret_cast<jbyte*>(ptr), JNI_ABORT);

    uint32_t maxCount = 1;
    for (int i = 0; i < 256; ++i) {
        if (bins[i] > maxCount) maxCount = bins[i];
    }
    const float invLogMax = 1.0f / std::log1p(static_cast<float>(maxCount));
    float norm[256];
    for (int i = 0; i < 256; ++i) {
        norm[i] = std::log1p(static_cast<float>(bins[i])) * invLogMax;
    }
    env->SetFloatArrayRegion(outBins, 0, 256, norm);
    return JNI_TRUE;
}

// Fast 256-bin log-normalized luminance histogram from current LiveStacker float buffer
JNIEXPORT jboolean JNICALL
Java_com_astro_eyepiece_isp_AstroIspBridge_nativeComputeHistogramStack(
    JNIEnv* env, jobject, jlong handle, jfloatArray outBins) {
    auto* session = fromHandle(handle);
    if (!session || !outBins || env->GetArrayLength(outBins) < 256) return JNI_FALSE;

    uint32_t bins[256] = {0};
    {
        std::lock_guard<std::mutex> lock(session->mutex);
        const auto& img = session->stacker.stackedImage();
        if (img.empty()) return JNI_FALSE;
        for (int y = 0; y < img.height; y += 4) {
            for (int x = 0; x < img.width; x += 4) {
                const float* p = img.pixelPtr(x, y);
                const float luma = 0.2126f * p[0] + 0.7152f * p[1] + 0.0722f * p[2];
                const int idx = std::clamp(static_cast<int>(luma * 255.0f + 0.5f), 0, 255);
                ++bins[idx];
            }
        }
    }

    uint32_t maxCount = 1;
    for (int i = 0; i < 256; ++i) {
        if (bins[i] > maxCount) maxCount = bins[i];
    }
    const float invLogMax = 1.0f / std::log1p(static_cast<float>(maxCount));
    float norm[256];
    for (int i = 0; i < 256; ++i) {
        norm[i] = std::log1p(static_cast<float>(bins[i])) * invLogMax;
    }
    env->SetFloatArrayRegion(outBins, 0, 256, norm);
    return JNI_TRUE;
}

// Extract ARGB pixel crop (roiSize x roiSize) and compute FWHM + Lunar Edge Sharpness from NV21
JNIEXPORT jboolean JNICALL
Java_com_astro_eyepiece_isp_AstroIspBridge_nativeAnalyzeFocusRoiNv21(
    JNIEnv* env, jobject,
    jbyteArray nv21Array, jint width, jint height,
    jint centerX, jint centerY, jint roiSize, jboolean nightVision,
    jintArray outArgb, jfloatArray outMetrics) {
    if (!nv21Array || !outArgb || !outMetrics || roiSize < 8 || !validFrameDims(width, height)) return JNI_FALSE;
    if (env->GetArrayLength(nv21Array) < static_cast<jlong>(width) * height * 3 / 2) return JNI_FALSE;
    if (env->GetArrayLength(outArgb) < static_cast<jlong>(roiSize) * roiSize) return JNI_FALSE;
    if (env->GetArrayLength(outMetrics) < 4) return JNI_FALSE;

    const int half = roiSize / 2;
    const int startX = std::clamp(centerX - half, 0, std::max(0, width - roiSize));
    const int startY = std::clamp(centerY - half, 0, std::max(0, height - roiSize));

    auto* ptr = reinterpret_cast<uint8_t*>(env->GetByteArrayElements(nv21Array, nullptr));
    if (!ptr) return JNI_FALSE;
    const uint8_t* vuPlane = ptr + static_cast<size_t>(width) * height;

    std::vector<float> luma(static_cast<size_t>(roiSize) * roiSize);
    std::vector<jint> argb(static_cast<size_t>(roiSize) * roiSize);

    for (int dy = 0; dy < roiSize; ++dy) {
        const int sy = std::min(startY + dy, height - 1);
        const uint8_t* yRow = ptr + static_cast<size_t>(sy) * width;
        const uint8_t* vuRow = vuPlane + static_cast<size_t>(sy >> 1) * width;
        for (int dx = 0; dx < roiSize; ++dx) {
            const int sx = std::min(startX + dx, width - 1);
            const int yVal = static_cast<int>(yRow[sx]);
            const size_t idx = static_cast<size_t>(dy) * roiSize + dx;
            luma[idx] = static_cast<float>(yVal);

            if (nightVision == JNI_TRUE) {
                argb[idx] = static_cast<jint>(0xFF000000u | (static_cast<uint32_t>(yVal) << 16));
            } else {
                const int uvIdx = sx & ~1;
                const float vf = static_cast<float>(vuRow[uvIdx]) - 128.0f;
                const float uf = static_cast<float>(vuRow[uvIdx + 1]) - 128.0f;
                const int r = std::clamp(static_cast<int>(yVal + 1.40200f * vf), 0, 255);
                const int g = std::clamp(static_cast<int>(yVal - 0.34414f * uf - 0.71414f * vf), 0, 255);
                const int b = std::clamp(static_cast<int>(yVal + 1.77200f * uf), 0, 255);
                argb[idx] = static_cast<jint>(
                    0xFF000000u |
                    (static_cast<uint32_t>(r) << 16) |
                    (static_cast<uint32_t>(g) << 8) |
                    static_cast<uint32_t>(b)
                );
            }
        }
    }
    env->ReleaseByteArrayElements(nv21Array, reinterpret_cast<jbyte*>(ptr), JNI_ABORT);

    float metrics[4];
    computeFocusMetricsFromLumaPatch(luma, roiSize, metrics);

    env->SetIntArrayRegion(outArgb, 0, roiSize * roiSize, argb.data());
    env->SetFloatArrayRegion(outMetrics, 0, 4, metrics);
    return JNI_TRUE;
}

// Extract ARGB pixel crop and compute FWHM + Lunar Edge Sharpness from current LiveStacker buffer
JNIEXPORT jboolean JNICALL
Java_com_astro_eyepiece_isp_AstroIspBridge_nativeAnalyzeFocusRoiStack(
    JNIEnv* env, jobject,
    jlong handle, jint centerX, jint centerY, jint roiSize, jboolean nightVision,
    jintArray outArgb, jfloatArray outMetrics) {
    auto* session = fromHandle(handle);
    if (!session || !outArgb || !outMetrics || roiSize < 8) return JNI_FALSE;
    if (env->GetArrayLength(outArgb) < static_cast<jlong>(roiSize) * roiSize) return JNI_FALSE;
    if (env->GetArrayLength(outMetrics) < 4) return JNI_FALSE;

    std::vector<float> luma(static_cast<size_t>(roiSize) * roiSize);
    std::vector<jint> argb(static_cast<size_t>(roiSize) * roiSize);

    {
        std::lock_guard<std::mutex> lock(session->mutex);
        const auto& img = session->stacker.stackedImage();
        if (img.empty()) return JNI_FALSE;

        const int half = roiSize / 2;
        const int startX = std::clamp(centerX - half, 0, std::max(0, img.width - roiSize));
        const int startY = std::clamp(centerY - half, 0, std::max(0, img.height - roiSize));

        for (int dy = 0; dy < roiSize; ++dy) {
            const int sy = std::min(startY + dy, img.height - 1);
            for (int dx = 0; dx < roiSize; ++dx) {
                const int sx = std::min(startX + dx, img.width - 1);
                const float* p = img.pixelPtr(sx, sy);
                const int r = std::clamp(static_cast<int>(p[0] * 255.0f + 0.5f), 0, 255);
                const int g = std::clamp(static_cast<int>(p[1] * 255.0f + 0.5f), 0, 255);
                const int b = std::clamp(static_cast<int>(p[2] * 255.0f + 0.5f), 0, 255);
                const float yVal = 0.2126f * r + 0.7152f * g + 0.0722f * b;

                const size_t idx = static_cast<size_t>(dy) * roiSize + dx;
                luma[idx] = yVal;
                if (nightVision == JNI_TRUE) {
                    const int yr = std::clamp(static_cast<int>(yVal + 0.5f), 0, 255);
                    argb[idx] = static_cast<jint>(0xFF000000u | (static_cast<uint32_t>(yr) << 16));
                } else {
                    argb[idx] = static_cast<jint>(
                        0xFF000000u |
                        (static_cast<uint32_t>(r) << 16) |
                        (static_cast<uint32_t>(g) << 8) |
                        static_cast<uint32_t>(b)
                    );
                }
            }
        }
    }

    float metrics[4];
    computeFocusMetricsFromLumaPatch(luma, roiSize, metrics);

    env->SetIntArrayRegion(outArgb, 0, roiSize * roiSize, argb.data());
    env->SetFloatArrayRegion(outMetrics, 0, 4, metrics);
    return JNI_TRUE;
}

} // extern "C"
