#include "live_stacker.hpp"

#include <algorithm>
#include <cmath>
#include <numeric>
#include <thread>

namespace astro {

namespace {

constexpr float kMadToSigma = 1.4826f;
constexpr float kMinFlatFloor = 0.05f; // Guard against division by near-zero vignetted corners
constexpr float kMinStarSeparationPx = 6.0f;
constexpr int   kMaxHypotheses = 400;
constexpr int   kMaxRefMatchesPerTri = 12;

struct TriangleDesc {
    int i, j, k;     // Star indices ordered opposite to sides: c (longest) >= b >= a
    float ratioB;    // b / c in (0, 1]
    float ratioA;    // a / c in (0, 1]
    float perimeter; // Used for scale sanity check
};

inline float dist2D(const StarPoint& p, const StarPoint& q) {
    float dx = p.x - q.x;
    float dy = p.y - q.y;
    return std::sqrt(dx * dx + dy * dy);
}

// Build normalized triangle descriptors from the brightest N stars
std::vector<TriangleDesc> buildTriangles(const std::vector<StarPoint>& stars, int maxStars) {
    int n = std::min(static_cast<int>(stars.size()), maxStars);
    std::vector<TriangleDesc> tris;
    if (n < 3) return tris;
    tris.reserve(static_cast<size_t>(n) * (n - 1) * (n - 2) / 6);

    for (int a = 0; a < n; ++a) {
        for (int b = a + 1; b < n; ++b) {
            float dab = dist2D(stars[a], stars[b]);
            if (dab < 8.0f) continue;
            for (int c = b + 1; c < n; ++c) {
                float dac = dist2D(stars[a], stars[c]);
                float dbc = dist2D(stars[b], stars[c]);
                if (dac < 8.0f || dbc < 8.0f) continue;

                // Order vertices so that side lengths opposite to (v0, v1, v2) satisfy s0 <= s1 <= s2
                struct SideVert { float oppLen; int idx; };
                SideVert sv[3] = {
                    {dbc, a},
                    {dac, b},
                    {dab, c}
                };
                std::sort(sv, sv + 3, [](const SideVert& lhs, const SideVert& rhs) {
                    return lhs.oppLen < rhs.oppLen;
                });

                float longest = sv[2].oppLen;
                if (longest < 15.0f) continue;

                // Reject nearly degenerate collinear triangles
                float rA = sv[0].oppLen / longest;
                float rB = sv[1].oppLen / longest;
                if (rA + rB < 1.05f) continue;

                tris.push_back(TriangleDesc{
                    sv[0].idx, sv[1].idx, sv[2].idx,
                    rB, rA, sv[0].oppLen + sv[1].oppLen + longest
                });
            }
        }
    }
    return tris;
}

// Closed-form 2D Kabsch / Procrustes rigid transform from paired points (cur -> ref)
RigidTransform2D fitRigid2D(const std::vector<std::pair<StarPoint, StarPoint>>& pairs) {
    RigidTransform2D tf;
    if (pairs.size() < 2) return tf;

    double mxCur = 0.0, myCur = 0.0, mxRef = 0.0, myRef = 0.0;
    for (const auto& [refP, curP] : pairs) {
        mxRef += refP.x; myRef += refP.y;
        mxCur += curP.x; myCur += curP.y;
    }
    const double invN = 1.0 / static_cast<double>(pairs.size());
    mxRef *= invN; myRef *= invN;
    mxCur *= invN; myCur *= invN;

    double num = 0.0, den = 0.0;
    for (const auto& [refP, curP] : pairs) {
        double cx = curP.x - mxCur;
        double cy = curP.y - myCur;
        double rx = refP.x - mxRef;
        double ry = refP.y - myRef;
        num += cx * ry - cy * rx;
        den += cx * rx + cy * ry;
    }

    double theta = std::atan2(num, den);
    double c = std::cos(theta);
    double s = std::sin(theta);

    tf.thetaRad = static_cast<float>(theta);
    tf.dx = static_cast<float>(mxRef - (c * mxCur - s * myCur));
    tf.dy = static_cast<float>(myRef - (s * mxCur + c * myCur));
    tf.valid = true;
    return tf;
}

} // namespace

// ============================================================================
// CalibrationManager
// ============================================================================

ImageF32 CalibrationManager::buildMasterDark(const std::vector<ImageF32>& darkFrames) {
    if (darkFrames.empty() || darkFrames[0].empty()) return {};
    const int w = darkFrames[0].width;
    const int h = darkFrames[0].height;
    ImageF32 master(w, h);
    const size_t totalFloats = master.data.size();

    int count = 0;
    for (const auto& f : darkFrames) {
        if (f.width != w || f.height != h) continue;
        for (size_t i = 0; i < totalFloats; ++i) {
            master.data[i] += f.data[i];
        }
        ++count;
    }
    if (count > 0) {
        const float inv = 1.0f / static_cast<float>(count);
        for (float& v : master.data) v *= inv;
    }
    return master;
}

ImageF32 CalibrationManager::buildMasterFlat(const std::vector<ImageF32>& flatFrames,
                                             const ImageF32* masterDark) {
    if (flatFrames.empty() || flatFrames[0].empty()) return {};
    const int w = flatFrames[0].width;
    const int h = flatFrames[0].height;
    ImageF32 master(w, h);
    const size_t totalFloats = master.data.size();
    const bool subDark = (masterDark != nullptr && masterDark->width == w && masterDark->height == h);

    int count = 0;
    for (const auto& f : flatFrames) {
        if (f.width != w || f.height != h) continue;
        for (size_t i = 0; i < totalFloats; ++i) {
            float val = subDark ? std::max(0.0f, f.data[i] - masterDark->data[i]) : f.data[i];
            master.data[i] += val;
        }
        ++count;
    }
    if (count == 0) return {};

    const float invCount = 1.0f / static_cast<float>(count);
    for (float& v : master.data) v *= invCount;

    // Normalize each RGB channel independently by its median value so flat division preserves color balance
    const size_t numPixels = static_cast<size_t>(w) * h;
    std::vector<float> scratch;
    scratch.reserve(numPixels / 4 + 1);

    for (int ch = 0; ch < 3; ++ch) {
        scratch.clear();
        for (size_t p = 0; p < numPixels; p += 4) { // 4x stride sampling for fast median
            scratch.push_back(master.data[p * 3 + ch]);
        }
        auto mid = scratch.begin() + scratch.size() / 2;
        std::nth_element(scratch.begin(), mid, scratch.end());
        float median = std::max(*mid, 1e-4f);

        for (size_t p = 0; p < numPixels; ++p) {
            master.data[p * 3 + ch] = std::max(master.data[p * 3 + ch] / median, kMinFlatFloor);
        }
    }
    return master;
}

void CalibrationManager::setMasterDark(const ImageF32& dark) { masterDark_ = dark; }
void CalibrationManager::setMasterFlat(const ImageF32& normalizedFlat) { masterFlat_ = normalizedFlat; }
void CalibrationManager::clearDark() { masterDark_ = {}; }
void CalibrationManager::clearFlat() { masterFlat_ = {}; }

void CalibrationManager::calibrateInPlace(ImageF32& frame) const {
    const bool useDark = (!masterDark_.empty() &&
                          masterDark_.width == frame.width &&
                          masterDark_.height == frame.height);
    const bool useFlat = (!masterFlat_.empty() &&
                          masterFlat_.width == frame.width &&
                          masterFlat_.height == frame.height);
    if (!useDark && !useFlat) return;

    const size_t n = frame.data.size();
    for (size_t i = 0; i < n; ++i) {
        float v = frame.data[i];
        if (useDark) v -= masterDark_.data[i];
        if (v < 0.0f) v = 0.0f;
        if (useFlat) v /= masterFlat_.data[i];
        frame.data[i] = std::min(v, 1.0f);
    }
}

// ============================================================================
// LiveStacker
// ============================================================================

LiveStacker::LiveStacker(const StackConfig& config) : config_(config) {}

void LiveStacker::reset() {
    stats_ = StackStats{};
    stackBuffer_ = {};
    refStars_.clear();
    hasReference_ = false;
}

void LiveStacker::setConfig(const StackConfig& config) { config_ = config; }

ImageF32 LiveStacker::fromRgb8(const uint8_t* rgb8, int width, int height) {
    ImageF32 img(width, height);
    const size_t total = img.data.size();
    constexpr float kInv255 = 1.0f / 255.0f;
    for (size_t i = 0; i < total; ++i) {
        img.data[i] = static_cast<float>(rgb8[i]) * kInv255;
    }
    return img;
}

void LiveStacker::computeLuminance(const ImageF32& img, std::vector<float>& outLuma) {
    const size_t numPixels = static_cast<size_t>(img.width) * img.height;
    outLuma.resize(numPixels);
    for (size_t p = 0; p < numPixels; ++p) {
        const float r = img.data[p * 3 + 0];
        const float g = img.data[p * 3 + 1];
        const float b = img.data[p * 3 + 2];
        outLuma[p] = 0.2126f * r + 0.7152f * g + 0.0722f * b;
    }
}

void LiveStacker::estimateBackgroundMad(const std::vector<float>& luma,
                                        float& outMedian, float& outSigma) {
    const size_t step = std::max<size_t>(1, luma.size() / 16384);
    std::vector<float> sample;
    sample.reserve(luma.size() / step + 1);
    for (size_t i = 0; i < luma.size(); i += step) {
        sample.push_back(luma[i]);
    }
    auto mid = sample.begin() + sample.size() / 2;
    std::nth_element(sample.begin(), mid, sample.end());
    outMedian = *mid;

    for (float& v : sample) v = std::fabs(v - outMedian);
    std::nth_element(sample.begin(), mid, sample.end());
    outSigma = std::max(*mid * kMadToSigma, 1e-4f);
}

std::vector<StarPoint> LiveStacker::detectStars(const std::vector<float>& luma,
                                                int width, int height,
                                                float& outMedianFwhm) const {
    float bgMedian = 0.0f, bgSigma = 0.0f;
    estimateBackgroundMad(luma, bgMedian, bgSigma);
    const float threshold = bgMedian + config_.starSigmaThreshold * bgSigma;

    constexpr int kBorder = 8;
    constexpr int kBoxRadius = 5;
    std::vector<StarPoint> candidates;

    // 1. Find local maxima in 5x5 neighborhood above threshold (tie-break saturated plateaus)
    for (int y = kBorder; y < height - kBorder; ++y) {
        for (int x = kBorder; x < width - kBorder; ++x) {
            float center = luma[static_cast<size_t>(y) * width + x];
            if (center <= threshold) continue;

            bool isPeak = true;
            for (int dy = -2; dy <= 2 && isPeak; ++dy) {
                for (int dx = -2; dx <= 2; ++dx) {
                    if (dx == 0 && dy == 0) continue;
                    float nb = luma[static_cast<size_t>(y + dy) * width + (x + dx)];
                    if (nb > center || (nb == center && (dy < 0 || (dy == 0 && dx < 0)))) {
                        isPeak = false;
                        break;
                    }
                }
            }
            if (!isPeak) continue;

            // 2. Sub-pixel intensity-weighted centroid & second-moment FWHM
            double sumW = 0.0, sumX = 0.0, sumY = 0.0;
            for (int dy = -kBoxRadius; dy <= kBoxRadius; ++dy) {
                for (int dx = -kBoxRadius; dx <= kBoxRadius; ++dx) {
                    float val = luma[static_cast<size_t>(y + dy) * width + (x + dx)] - bgMedian;
                    if (val <= bgSigma) continue;
                    sumW += val;
                    sumX += static_cast<double>(val) * static_cast<double>(x + dx);
                    sumY += static_cast<double>(val) * static_cast<double>(y + dy);
                }
            }
            if (sumW <= 0.0) continue;

            double cx = sumX / sumW;
            double cy = sumY / sumW;

            // Estimate Gaussian sigma from radial second moment -> FWHM = 2.3548 * sigma
            double sumR2 = 0.0;
            for (int dy = -kBoxRadius; dy <= kBoxRadius; ++dy) {
                for (int dx = -kBoxRadius; dx <= kBoxRadius; ++dx) {
                    float val = luma[static_cast<size_t>(y + dy) * width + (x + dx)] - bgMedian;
                    if (val <= bgSigma) continue;
                    double rx = (x + dx) - cx;
                    double ry = (y + dy) - cy;
                    sumR2 += val * (rx * rx + ry * ry);
                }
            }
            double variance = sumR2 / (2.0 * sumW); // 2D isotropic variance = sigma^2
            float fwhm = static_cast<float>(2.35482 * std::sqrt(std::max(variance, 0.05)));

            // Reject single-pixel hot pixels (unphysically small FWHM < 0.9 px)
            if (fwhm < 0.9f) continue;

            candidates.push_back(StarPoint{
                static_cast<float>(cx),
                static_cast<float>(cy),
                static_cast<float>(sumW),
                fwhm
            });
        }
    }

    // Sort brightest stars first
    std::sort(candidates.begin(), candidates.end(), [](const StarPoint& a, const StarPoint& b) {
        return a.flux > b.flux;
    });

    // Non-maximum suppression: avoid duplicate centroids on saturated bright stars
    constexpr float kMinSep2 = kMinStarSeparationPx * kMinStarSeparationPx;
    std::vector<StarPoint> stars;
    stars.reserve(candidates.size());
    for (const auto& c : candidates) {
        bool tooClose = false;
        for (const auto& kept : stars) {
            float dx = c.x - kept.x;
            float dy = c.y - kept.y;
            if (dx * dx + dy * dy < kMinSep2) {
                tooClose = true;
                break;
            }
        }
        if (!tooClose) {
            stars.push_back(c);
        }
    }

    if (stars.empty()) {
        outMedianFwhm = 99.0f;
    } else {
        int evalCount = std::min(static_cast<int>(stars.size()), 20);
        std::vector<float> fwhms;
        fwhms.reserve(evalCount);
        for (int i = 0; i < evalCount; ++i) fwhms.push_back(stars[i].fwhm);
        auto mid = fwhms.begin() + fwhms.size() / 2;
        std::nth_element(fwhms.begin(), mid, fwhms.end());
        outMedianFwhm = *mid;
    }
    return stars;
}

RigidTransform2D LiveStacker::estimateRigidTransform(const std::vector<StarPoint>& refStars,
                                                     const std::vector<StarPoint>& curStars) const {
    auto refTris = buildTriangles(refStars, config_.maxStarsForAlign);
    auto curTris = buildTriangles(curStars, config_.maxStarsForAlign);
    if (refTris.empty() || curTris.empty()) return {};

    // Sort reference triangles by ratioB for fast binary-search range lookup
    std::sort(refTris.begin(), refTris.end(), [](const TriangleDesc& a, const TriangleDesc& b) {
        return a.ratioB < b.ratioB;
    });

    const float tol = config_.triangleRatioTol;
    const float tolPx2 = config_.matchTolerancePx * config_.matchTolerancePx;

    const int nCur = std::min(static_cast<int>(curStars.size()), config_.maxStarsForAlign);
    const int nRef = std::min(static_cast<int>(refStars.size()), config_.maxStarsForAlign);
    const int earlyStopInliers = std::max(10, (std::min(nCur, nRef) * 4) / 5);

    RigidTransform2D bestTf;
    std::vector<std::pair<StarPoint, StarPoint>> bestPairs;
    bestPairs.reserve(nCur);
    std::vector<std::pair<StarPoint, StarPoint>> seed(3);
    std::vector<std::pair<StarPoint, StarPoint>> inlierPairs;
    inlierPairs.reserve(nCur);
    std::vector<uint8_t> refUsed(nRef, 0);

    bool foundConsensus = false;
    int hypothesesTested = 0;
    for (const auto& ct : curTris) {
        if (foundConsensus || hypothesesTested >= kMaxHypotheses) break;
        auto itLow = std::lower_bound(refTris.begin(), refTris.end(), ct.ratioB - tol,
                                      [](const TriangleDesc& t, float val) { return t.ratioB < val; });

        int matchedForThisTri = 0;
        for (auto it = itLow;
             it != refTris.end() && it->ratioB <= ct.ratioB + tol &&
             matchedForThisTri < kMaxRefMatchesPerTri && hypothesesTested < kMaxHypotheses;
             ++it) {
            if (std::fabs(it->ratioA - ct.ratioA) > tol) continue;
            // Same optical train -> triangle perimeter scale must match within 5%
            float scaleRatio = ct.perimeter / it->perimeter;
            if (scaleRatio < 0.95f || scaleRatio > 1.05f) continue;

            ++matchedForThisTri;
            ++hypothesesTested;

            // Hypothesis transform from the 3 matched triangle vertices (reusing preallocated buffer)
            seed[0] = {refStars[it->i], curStars[ct.i]};
            seed[1] = {refStars[it->j], curStars[ct.j]};
            seed[2] = {refStars[it->k], curStars[ct.k]};
            RigidTransform2D hyp = fitRigid2D(seed);
            if (!hyp.valid) continue;

            // Count unique 1-to-1 inliers across top stars
            const float c = std::cos(hyp.thetaRad);
            const float s = std::sin(hyp.thetaRad);
            inlierPairs.clear();
            std::fill(refUsed.begin(), refUsed.end(), 0);

            for (int ci = 0; ci < nCur; ++ci) {
                const float tx = c * curStars[ci].x - s * curStars[ci].y + hyp.dx;
                const float ty = s * curStars[ci].x + c * curStars[ci].y + hyp.dy;

                int bestRi = -1;
                float bestD2 = tolPx2;
                for (int ri = 0; ri < nRef; ++ri) {
                    if (refUsed[ri]) continue;
                    const float ex = tx - refStars[ri].x;
                    const float ey = ty - refStars[ri].y;
                    const float d2 = ex * ex + ey * ey;
                    if (d2 < bestD2) {
                        bestD2 = d2;
                        bestRi = ri;
                    }
                }
                if (bestRi >= 0) {
                    refUsed[bestRi] = 1;
                    inlierPairs.emplace_back(refStars[bestRi], curStars[ci]);
                }
            }

            if (static_cast<int>(inlierPairs.size()) > bestTf.inliers) {
                bestTf = hyp;
                bestTf.inliers = static_cast<int>(inlierPairs.size());
                bestPairs = inlierPairs;
                if (bestTf.inliers >= earlyStopInliers) {
                    foundConsensus = true;
                    break;
                }
            }
        }
    }

    // Refine transform using all consensus inliers
    if (bestTf.inliers >= std::max(3, config_.minStarsRequired / 2) && bestPairs.size() >= 3) {
        RigidTransform2D refined = fitRigid2D(bestPairs);
        refined.inliers = static_cast<int>(bestPairs.size());
        return refined;
    }
    return {};
}

void LiveStacker::warpAndAccumulate(const ImageF32& src,
                                    const RigidTransform2D& tfCurToRef,
                                    ImageF32& stackBuf,
                                    int newCount) {
    const int w = stackBuf.width;
    const int h = stackBuf.height;
    if (src.width != w || src.height != h || newCount <= 0) return;

    // Inverse mapping: for each output pixel (x_ref, y_ref), sample source at (x_cur, y_cur)
    const float c = std::cos(tfCurToRef.thetaRad);
    const float s = std::sin(tfCurToRef.thetaRad);
    const float invWeight = 1.0f / static_cast<float>(newCount);

    const float maxX = static_cast<float>(w - 1);
    const float maxY = static_cast<float>(h - 1);
    const float baseRx = -tfCurToRef.dx;
    const int srcRowStride = w * 3;
    const float* srcData = src.data.data();
    float* dstData = stackBuf.data.data();

    auto processRows = [&](int yStart, int yEnd) {
        for (int y = yStart; y < yEnd; ++y) {
            const float ry = static_cast<float>(y) - tfCurToRef.dy;
            float sx =  c * baseRx + s * ry;
            float sy = -s * baseRx + c * ry;
            float* dst = dstData + static_cast<size_t>(y) * srcRowStride;

            for (int x = 0; x < w; ++x, sx += c, sy -= s, dst += 3) {
                if (sx < 0.0f || sy < 0.0f || sx >= maxX || sy >= maxY) continue;
                const int x0 = static_cast<int>(sx);
                const int y0 = static_cast<int>(sy);

                const float fx = sx - static_cast<float>(x0);
                const float fy = sy - static_cast<float>(y0);
                const float oneMinusFx = 1.0f - fx;
                const float oneMinusFy = 1.0f - fy;
                const float w00 = oneMinusFx * oneMinusFy;
                const float w10 = fx * oneMinusFy;
                const float w01 = oneMinusFx * fy;
                const float w11 = fx * fy;

                const float* p00 = srcData + (static_cast<size_t>(y0) * w + x0) * 3;
                const float* p10 = p00 + 3;
                const float* p01 = p00 + srcRowStride;
                const float* p11 = p01 + 3;

                const float s0 = w00 * p00[0] + w10 * p10[0] + w01 * p01[0] + w11 * p11[0];
                const float s1 = w00 * p00[1] + w10 * p10[1] + w01 * p01[1] + w11 * p11[1];
                const float s2 = w00 * p00[2] + w10 * p10[2] + w01 * p01[2] + w11 * p11[2];

                dst[0] += (s0 - dst[0]) * invWeight;
                dst[1] += (s1 - dst[1]) * invWeight;
                dst[2] += (s2 - dst[2]) * invWeight;
            }
        }
    };

    const int hwThreads = static_cast<int>(std::thread::hardware_concurrency());
    const int numThreads = (static_cast<int64_t>(w) * h >= 500000 && hwThreads > 1)
        ? std::min(4, hwThreads) : 1;
    if (numThreads <= 1) {
        processRows(0, h);
    } else {
        std::vector<std::thread> workers;
        workers.reserve(numThreads - 1);
        const int chunk = (h + numThreads - 1) / numThreads;
        for (int t = 0; t < numThreads - 1; ++t) {
            int y0 = t * chunk;
            int y1 = std::min(h, y0 + chunk);
            if (y0 < y1) {
                workers.emplace_back(processRows, y0, y1);
            }
        }
        int lastStart = (numThreads - 1) * chunk;
        if (lastStart < h) {
            processRows(lastStart, h);
        }
        for (auto& th : workers) th.join();
    }
}

bool LiveStacker::processFrame(const ImageF32& rawFrame) {
    if (rawFrame.empty()) return false;
    ImageF32 frame = rawFrame;
    return processFrame(std::move(frame));
}

bool LiveStacker::processFrame(ImageF32&& frame) {
    if (frame.empty()) return false;

    // 1. Apply Dark/Flat calibration in-place (zero extra 15MB copy)
    calibration_.calibrateInPlace(frame);

    // 2. Compute luminance & detect stars (reusing member scratch buffer)
    computeLuminance(frame, lumaScratch_);
    float medianFwhm = 0.0f;
    auto stars = detectStars(lumaScratch_, frame.width, frame.height, medianFwhm);

    stats_.lastFrameFwhm = medianFwhm;
    stats_.lastStarsFound = static_cast<int>(stars.size());

    // 3. Quality gate (star count & FWHM focus filter)
    if (static_cast<int>(stars.size()) < config_.minStarsRequired ||
        medianFwhm > config_.maxAllowedFwhm) {
        ++stats_.framesRejected;
        stats_.lastTransform = {};
        return false;
    }

    // 4. First valid frame initializes reference & stack buffer
    if (!hasReference_) {
        stackBuffer_ = std::move(frame);
        refStars_ = std::move(stars);
        hasReference_ = true;
        stats_.framesAccepted = 1;
        stats_.lastTransform = RigidTransform2D{0.0f, 0.0f, 0.0f, stats_.lastStarsFound, true};
        return true;
    }

    if (frame.width != stackBuffer_.width || frame.height != stackBuffer_.height) {
        ++stats_.framesRejected;
        return false;
    }

    // 5. Align current frame to reference frame
    RigidTransform2D tf = estimateRigidTransform(refStars_, stars);
    stats_.lastTransform = tf;
    if (!tf.valid) {
        ++stats_.framesRejected;
        return false;
    }

    // 6. Warp & incrementally accumulate into 32-bit float stack
    ++stats_.framesAccepted;
    warpAndAccumulate(frame, tf, stackBuffer_, stats_.framesAccepted);
    return true;
}

} // namespace astro
