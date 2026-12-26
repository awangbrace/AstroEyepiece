#pragma once

#include <cstddef>
#include <cstdint>
#include <vector>

namespace astro {

// Interleaved 32-bit float RGB image buffer (pixel values normalized to [0.0, 1.0])
struct ImageF32 {
    int width = 0;
    int height = 0;
    std::vector<float> data; // size = width * height * 3 (R, G, B)

    ImageF32() = default;
    ImageF32(int w, int h) : width(w), height(h), data(static_cast<size_t>(w) * h * 3, 0.0f) {}

    bool empty() const { return width <= 0 || height <= 0 || data.empty(); }

    float* pixelPtr(int x, int y) {
        return &data[(static_cast<size_t>(y) * width + x) * 3];
    }
    const float* pixelPtr(int x, int y) const {
        return &data[(static_cast<size_t>(y) * width + x) * 3];
    }
};

// Detected star centroid and quality metrics
struct StarPoint {
    float x = 0.0f;
    float y = 0.0f;
    float flux = 0.0f; // Background-subtracted total flux
    float fwhm = 0.0f; // Estimated Full Width at Half Maximum (pixels)
};

// 2D rigid transformation mapping target frame coordinates -> reference frame coordinates:
//   x_ref =  cos(theta) * x_cur - sin(theta) * y_cur + dx
//   y_ref =  sin(theta) * x_cur + cos(theta) * y_cur + dy
struct RigidTransform2D {
    float dx = 0.0f;
    float dy = 0.0f;
    float thetaRad = 0.0f;
    int inliers = 0;
    bool valid = false;
};

struct StackConfig {
    float starSigmaThreshold = 5.0f;  // Detection threshold = bgMedian + starSigmaThreshold * sigma
    int   maxStarsForAlign   = 25;    // Brightest N stars used for triangle matching
    int   minStarsRequired   = 6;     // Minimum stars required to accept a frame
    float maxAllowedFwhm     = 8.0f;  // Drop blurry/shaken frames above this FWHM (px)
    float matchTolerancePx   = 2.5f;  // Inlier reprojection tolerance (px)
    float triangleRatioTol   = 0.025f;// Normalized triangle side-ratio matching tolerance
};

struct StackStats {
    int   framesAccepted   = 0;
    int   framesRejected   = 0;
    float lastFrameFwhm    = 0.0f;
    int   lastStarsFound   = 0;
    RigidTransform2D lastTransform;
};

// Calibration container holding Master Dark and Normalized Master Flat
class CalibrationManager {
public:
    // Build Master Dark by averaging a sequence of dark frames
    static ImageF32 buildMasterDark(const std::vector<ImageF32>& darkFrames);

    // Build Normalized Master Flat: optional dark subtraction, then normalize by per-channel median
    static ImageF32 buildMasterFlat(const std::vector<ImageF32>& flatFrames,
                                    const ImageF32* masterDark = nullptr);

    void setMasterDark(const ImageF32& dark);
    void setMasterFlat(const ImageF32& normalizedFlat);
    void clearDark();
    void clearFlat();

    bool hasDark() const { return !masterDark_.empty(); }
    bool hasFlat() const { return !masterFlat_.empty(); }

    // Apply (Raw - Dark) / Flat in-place, clamping negative values to 0.0f
    void calibrateInPlace(ImageF32& frame) const;

private:
    ImageF32 masterDark_;
    ImageF32 masterFlat_;
};

// Real-time Live Stacking engine for Android NDK (zero external library dependencies)
class LiveStacker {
public:
    explicit LiveStacker(const StackConfig& config = StackConfig{});

    void reset();
    void setConfig(const StackConfig& config);
    CalibrationManager& calibration() { return calibration_; }

    // Convenience helper to convert packed 8-bit RGB buffer to ImageF32 [0.0, 1.0]
    static ImageF32 fromRgb8(const uint8_t* rgb8, int width, int height);

    // Process one incoming frame: calibrate -> detect stars -> FWHM filter -> align -> stack.
    // Returns true if the frame was accepted and added to the stack.
    bool processFrame(const ImageF32& rawFrame);
    bool processFrame(ImageF32&& ownedFrame);

    // Access current 32-bit float stacked result (ready to upload to OpenGL ES GL_RGB16F / GL_RGBA16F)
    const ImageF32& stackedImage() const { return stackBuffer_; }
    const StackStats& stats() const { return stats_; }

    // Detect stars and estimate average FWHM on a single-channel luminance plane
    std::vector<StarPoint> detectStars(const std::vector<float>& luma,
                                       int width, int height,
                                       float& outMedianFwhm) const;

    // Solve 2D rigid transform from current stars to reference stars using triangle hashing + RANSAC
    RigidTransform2D estimateRigidTransform(const std::vector<StarPoint>& refStars,
                                            const std::vector<StarPoint>& curStars) const;

private:
    static void computeLuminance(const ImageF32& img, std::vector<float>& outLuma);
    static void estimateBackgroundMad(const std::vector<float>& luma,
                                      float& outMedian, float& outSigma);
    static void warpAndAccumulate(const ImageF32& src,
                                  const RigidTransform2D& tfCurToRef,
                                  ImageF32& stackBuf,
                                  int newCount);

    StackConfig config_;
    CalibrationManager calibration_;
    StackStats stats_;

    ImageF32 stackBuffer_;
    std::vector<float> lumaScratch_;
    std::vector<StarPoint> refStars_;
    bool hasReference_ = false;
};

} // namespace astro
