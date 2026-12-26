#include "ser_writer.hpp"

#include <algorithm>
#include <chrono>
#include <cstring>
#include <ctime>
#include <unistd.h>

namespace astro {

namespace {

// 100-nanosecond ticks between 0001-01-01 00:00:00 and 1970-01-01 00:00:00 (719,162 days)
constexpr int64_t kTicksUnixEpochOffset = 621355968000000000LL;
constexpr int64_t kTicksPerSecond       = 10000000LL;

inline uint8_t clampByte(int v) {
    return static_cast<uint8_t>(v < 0 ? 0 : (v > 255 ? 255 : v));
}

// Fast integer BT.601 Full-Range YUYV (4:2:2) -> RGB8 conversion directly into destination buffer
void convertYuyvToRgb8(const uint8_t* src, uint8_t* dst, int width, int height) {
    const int pairsPerRow = width / 2;
    for (int y = 0; y < height; ++y) {
        const uint8_t* rowSrc = src + static_cast<size_t>(y) * width * 2;
        uint8_t* rowDst = dst + static_cast<size_t>(y) * width * 3;
        for (int p = 0; p < pairsPerRow; ++p) {
            const int y0 = rowSrc[p * 4 + 0];
            const int u  = rowSrc[p * 4 + 1] - 128;
            const int y1 = rowSrc[p * 4 + 2];
            const int v  = rowSrc[p * 4 + 3] - 128;

            const int rOff = (359 * v) >> 8;
            const int gOff = (-88 * u - 183 * v) >> 8;
            const int bOff = (454 * u) >> 8;

            uint8_t* d = rowDst + static_cast<size_t>(p) * 6;
            d[0] = clampByte(y0 + rOff);
            d[1] = clampByte(y0 + gOff);
            d[2] = clampByte(y0 + bOff);
            d[3] = clampByte(y1 + rOff);
            d[4] = clampByte(y1 + gOff);
            d[5] = clampByte(y1 + bOff);
        }
    }
}


void convertNv21ToRgb8(const uint8_t* nv21, uint8_t* dst, int width, int height) {
    const uint8_t* vuPlane = nv21 + static_cast<size_t>(width) * height;
    for (int y = 0; y < height; ++y) {
        const uint8_t* yRow = nv21 + static_cast<size_t>(y) * width;
        const uint8_t* vuRow = vuPlane + static_cast<size_t>(y >> 1) * width;
        uint8_t* dstRow = dst + static_cast<size_t>(y) * width * 3;
        for (int x = 0; x < width; ++x) {
            const int yv = yRow[x];
            const int uvIdx = x & ~1;
            const int v = vuRow[uvIdx] - 128;
            const int u = vuRow[uvIdx + 1] - 128;
            uint8_t* d = dstRow + static_cast<size_t>(x) * 3;
            d[0] = clampByte(yv + ((359 * v) >> 8));
            d[1] = clampByte(yv + ((-88 * u - 183 * v) >> 8));
            d[2] = clampByte(yv + ((454 * u) >> 8));
        }
    }
}

} // namespace

AsyncSerWriter::~AsyncSerWriter() {
    close();
}

int32_t AsyncSerWriter::channelsForColorId(SerColorId id) {
    return (id == SerColorId::RGB || id == SerColorId::BGR) ? 3 : 1;
}

void AsyncSerWriter::copyFixedAscii(char* dst, size_t dstLen, const std::string& src) {
    std::memset(dst, 0, dstLen);
    const size_t n = std::min(dstLen, src.size());
    std::memcpy(dst, src.data(), n);
}

int64_t AsyncSerWriter::currentUtcTicks() {
    using namespace std::chrono;
    const auto now = system_clock::now().time_since_epoch();
    const int64_t ns = duration_cast<nanoseconds>(now).count();
    return kTicksUnixEpochOffset + (ns / 100);
}

int64_t AsyncSerWriter::currentLocalTicks() {
    using namespace std::chrono;
    const auto now = system_clock::now();
    const std::time_t tt = system_clock::to_time_t(now);
    std::tm localTm{};
    localtime_r(&tt, &localTm);
    const int64_t utcOffsetSec = static_cast<int64_t>(localTm.tm_gmtoff);
    return currentUtcTicks() + utcOffsetSec * kTicksPerSecond;
}

bool AsyncSerWriter::open(const std::string& filePath, const SerConfig& config) {
    close();
    std::FILE* fp = std::fopen(filePath.c_str(), "wb");
    if (!fp) return false;
    return startWithFile(fp, config);
}

bool AsyncSerWriter::openFd(int posixFd, const SerConfig& config) {
    close();
    if (posixFd < 0) return false;
    int dupFd = ::dup(posixFd);
    if (dupFd < 0) return false;
    std::FILE* fp = ::fdopen(dupFd, "wb");
    if (!fp) {
        ::close(dupFd);
        return false;
    }
    return startWithFile(fp, config);
}

bool AsyncSerWriter::startWithFile(std::FILE* fp, const SerConfig& config) {
    if (config.width <= 0 || config.height <= 0 || config.ringBufferSlots < 2) {
        std::fclose(fp);
        return false;
    }

    const int32_t bytesPerSample = (config.pixelDepthPerPlane <= 8) ? 1 : 2;
    const int32_t channels = channelsForColorId(config.colorId);
    frameBytes_ = static_cast<size_t>(config.width) * config.height * channels * bytesPerSample;
    config_ = config;
    file_ = fp;

    // Attach large user-space stdio buffer to absorb flash write latency spikes
    if (config_.fileIoBufferBytes >= 4096) {
        ioBuffer_.resize(config_.fileIoBufferBytes);
        std::setvbuf(file_, ioBuffer_.data(), _IOFBF, ioBuffer_.size());
    }

    // Write initial 178-byte SER v3 header (FrameCount = 0; back-patched on close)
    SerHeaderV3 hdr{};
    std::memcpy(hdr.fileId, "LUCAM-RECORDER", 14);
    hdr.luId               = 0;
    hdr.colorId            = static_cast<int32_t>(config_.colorId);
    hdr.littleEndian       = config_.littleEndian ? 1 : 0;
    hdr.imageWidth         = config_.width;
    hdr.imageHeight        = config_.height;
    hdr.pixelDepthPerPlane = config_.pixelDepthPerPlane;
    hdr.frameCount         = 0;
    copyFixedAscii(hdr.observer,   sizeof(hdr.observer),   config_.observer);
    copyFixedAscii(hdr.instrument, sizeof(hdr.instrument), config_.instrument);
    copyFixedAscii(hdr.telescope,  sizeof(hdr.telescope),  config_.telescope);
    hdr.dateTimeLocal      = currentLocalTicks();
    hdr.dateTimeUtc        = currentUtcTicks();

    if (std::fwrite(&hdr, 1, sizeof(hdr), file_) != sizeof(hdr)) {
        std::fclose(file_);
        file_ = nullptr;
        return false;
    }

    // Pre-allocate ring buffer slots so recording path does zero heap allocation
    ring_.resize(static_cast<size_t>(config_.ringBufferSlots));
    for (auto& slot : ring_) {
        slot.bytes.resize(frameBytes_);
        slot.utcTicks = 0;
    }
    head_ = tail_ = count_ = 0;
    trailerTimestamps_.clear();
    trailerTimestamps_.reserve(4096);

    framesEnqueued_.store(0);
    framesWritten_.store(0);
    framesDropped_.store(0);
    bytesWritten_.store(sizeof(SerHeaderV3));
    stopRequested_.store(false);
    isRecording_.store(true);

    writerThread_ = std::thread(&AsyncSerWriter::writerLoop, this);
    return true;
}

bool AsyncSerWriter::enqueueRawFrame(const uint8_t* data, size_t byteSize, int64_t utcTicks) {
    if (!isRecording_.load(std::memory_order_acquire) || !data || byteSize < frameBytes_) {
        return false;
    }

    size_t writeIdx = 0;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        if (!isRecording_.load(std::memory_order_acquire) ||
            stopRequested_.load(std::memory_order_acquire) ||
            ring_.empty()) {
            return false;
        }
        if (count_ == ring_.size()) {
            framesDropped_.fetch_add(1, std::memory_order_relaxed);
            return false;
        }
        writeIdx = tail_;
        // Copy into slot while ring slot is reserved; advance tail after copy
        std::memcpy(ring_[writeIdx].bytes.data(), data, frameBytes_);
        ring_[writeIdx].utcTicks = (utcTicks != 0) ? utcTicks : currentUtcTicks();
        tail_ = (tail_ + 1) % ring_.size();
        ++count_;
    }

    framesEnqueued_.fetch_add(1, std::memory_order_relaxed);
    cvNotEmpty_.notify_one();
    return true;
}

bool AsyncSerWriter::enqueueYuyvAsRgb8(const uint8_t* yuyvData, size_t yuyvByteSize, int64_t utcTicks) {
    const size_t expectedYuyv = static_cast<size_t>(config_.width) * config_.height * 2;
    if (!isRecording_.load(std::memory_order_acquire) ||
        config_.colorId != SerColorId::RGB ||
        config_.pixelDepthPerPlane != 8 ||
        !yuyvData || yuyvByteSize < expectedYuyv) {
        return false;
    }

    std::lock_guard<std::mutex> lock(mutex_);
    if (!isRecording_.load(std::memory_order_acquire) ||
        stopRequested_.load(std::memory_order_acquire) ||
        ring_.empty()) {
        return false;
    }
    if (count_ == ring_.size()) {
        framesDropped_.fetch_add(1, std::memory_order_relaxed);
        return false;
    }

    auto& slot = ring_[tail_];
    convertYuyvToRgb8(yuyvData, slot.bytes.data(), config_.width, config_.height);
    slot.utcTicks = (utcTicks != 0) ? utcTicks : currentUtcTicks();
    tail_ = (tail_ + 1) % ring_.size();
    ++count_;

    framesEnqueued_.fetch_add(1, std::memory_order_relaxed);
    cvNotEmpty_.notify_one();
    return true;
}


bool AsyncSerWriter::enqueueNv21AsRgb8(const uint8_t* nv21Data, size_t nv21ByteSize, int64_t utcTicks) {
    const size_t expected = static_cast<size_t>(config_.width) * config_.height * 3 / 2;
    if (!isRecording_.load(std::memory_order_acquire) ||
        config_.colorId != SerColorId::RGB ||
        config_.pixelDepthPerPlane != 8 ||
        !nv21Data || nv21ByteSize < expected) {
        return false;
    }
    std::lock_guard<std::mutex> lock(mutex_);
    if (!isRecording_.load(std::memory_order_acquire) ||
        stopRequested_.load(std::memory_order_acquire) ||
        ring_.empty()) {
        return false;
    }
    if (count_ == ring_.size()) {
        framesDropped_.fetch_add(1, std::memory_order_relaxed);
        return false;
    }
    auto& slot = ring_[tail_];
    convertNv21ToRgb8(nv21Data, slot.bytes.data(), config_.width, config_.height);
    slot.utcTicks = (utcTicks != 0) ? utcTicks : currentUtcTicks();
    tail_ = (tail_ + 1) % ring_.size();
    ++count_;
    framesEnqueued_.fetch_add(1, std::memory_order_relaxed);
    cvNotEmpty_.notify_one();
    return true;
}

void AsyncSerWriter::writerLoop() {
    while (true) {
        size_t readIdx = 0;
        {
            std::unique_lock<std::mutex> lock(mutex_);
            cvNotEmpty_.wait(lock, [this]() {
                return count_ > 0 || stopRequested_.load(std::memory_order_acquire);
            });
            if (count_ == 0 && stopRequested_.load(std::memory_order_acquire)) {
                break;
            }
            readIdx = head_;
        }

        // Write frame outside mutex so producer never stalls on disk I/O
        const auto& slot = ring_[readIdx];
        const size_t written = std::fwrite(slot.bytes.data(), 1, frameBytes_, file_);
        if (written == frameBytes_) {
            if (config_.writeUtcTrailer) {
                trailerTimestamps_.push_back(slot.utcTicks);
            }
            framesWritten_.fetch_add(1, std::memory_order_relaxed);
            bytesWritten_.fetch_add(written, std::memory_order_relaxed);
        }

        {
            std::lock_guard<std::mutex> lock(mutex_);
            head_ = (head_ + 1) % ring_.size();
            --count_;
        }
    }
}

void AsyncSerWriter::close() {
    std::lock_guard<std::mutex> closeLock(closeMutex_);
    if (!file_) return;

    {
        std::lock_guard<std::mutex> lock(mutex_);
        isRecording_.store(false, std::memory_order_release);
        stopRequested_.store(true, std::memory_order_release);
    }
    cvNotEmpty_.notify_all();

    if (writerThread_.joinable()) {
        writerThread_.join();
    }

    // 1. Append SER v3 UTC timestamp trailer (8 bytes per frame)
    if (config_.writeUtcTrailer && !trailerTimestamps_.empty()) {
        const size_t trailerBytes = trailerTimestamps_.size() * sizeof(int64_t);
        const size_t written = std::fwrite(trailerTimestamps_.data(), 1, trailerBytes, file_);
        bytesWritten_.fetch_add(written, std::memory_order_relaxed);
    }

    // 2. Back-patch FrameCount at offset 38 in the 178-byte header (64-bit fseeko for >2GB SER files)
    const int32_t finalFrames = static_cast<int32_t>(framesWritten_.load(std::memory_order_acquire));
    std::fflush(file_);
    if (::fseeko(file_, static_cast<off_t>(offsetof(SerHeaderV3, frameCount)), SEEK_SET) == 0) {
        std::fwrite(&finalFrames, sizeof(int32_t), 1, file_);
    }

    std::fflush(file_);
    std::fclose(file_);
    file_ = nullptr;

    {
        std::lock_guard<std::mutex> lock(mutex_);
        ring_.clear();
        ring_.shrink_to_fit();
        head_ = tail_ = count_ = 0;
    }
    ioBuffer_.clear();
    ioBuffer_.shrink_to_fit();
    trailerTimestamps_.clear();
}

SerStats AsyncSerWriter::stats() const {
    return SerStats{
        framesEnqueued_.load(std::memory_order_relaxed),
        framesWritten_.load(std::memory_order_relaxed),
        framesDropped_.load(std::memory_order_relaxed),
        bytesWritten_.load(std::memory_order_relaxed),
        isRecording_.load(std::memory_order_relaxed)
    };
}

} // namespace astro
