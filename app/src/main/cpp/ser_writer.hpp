#pragma once

#include <atomic>
#include <condition_variable>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

namespace astro {

// Official SER v3 ColorID constants (compatible with AutoStakkert!, PIPP, RegiStax, Siril)
enum class SerColorId : int32_t {
    MONO       = 0,
    BAYER_RGGB = 8,
    BAYER_GRBG = 9,
    BAYER_GBRG = 10,
    BAYER_BGGR = 11,
    RGB        = 100,
    BGR        = 101
};

struct SerConfig {
    int32_t width              = 1920;
    int32_t height             = 1080;
    int32_t pixelDepthPerPlane = 8; // 8 or 16
    SerColorId colorId         = SerColorId::RGB;
    bool littleEndian          = true;
    std::string observer       = "AndroidAstro";
    std::string instrument     = "UVC Electronic Eyepiece";
    std::string telescope      = "";
    int ringBufferSlots        = 24;          // Pre-allocated frame slots (~150 MB at 1080p RGB8)
    size_t fileIoBufferBytes   = 4 * 1024 * 1024; // 4 MB stdio write buffer
    bool writeUtcTrailer       = true;        // SER v3 per-frame UTC timestamps at EOF
};

struct SerStats {
    uint64_t framesEnqueued = 0;
    uint64_t framesWritten  = 0;
    uint64_t framesDropped  = 0;
    uint64_t bytesWritten   = 0;
    bool isRecording        = false;
};

// Exact 178-byte SER v3 binary header layout (little-endian fields)
#pragma pack(push, 1)
struct SerHeaderV3 {
    char     fileId[14];         // "LUCAM-RECORDER"
    int32_t  luId;               // 0
    int32_t  colorId;            // SerColorId
    int32_t  littleEndian;       // 0 = Big-Endian, 1 = Little-Endian
    int32_t  imageWidth;
    int32_t  imageHeight;
    int32_t  pixelDepthPerPlane; // 1..16
    int32_t  frameCount;         // Back-patched on close()
    char     observer[40];
    char     instrument[40];
    char     telescope[40];
    int64_t  dateTimeLocal;      // 100-ns ticks since 0001-01-01 00:00:00 (local)
    int64_t  dateTimeUtc;        // 100-ns ticks since 0001-01-01 00:00:00 (UTC)
};
#pragma pack(pop)

static_assert(sizeof(SerHeaderV3) == 178, "SER v3 header must be exactly 178 bytes");

/**
 * Asynchronous ring-buffer SER v3 lossless astronomy video writer.
 *
 * Threading contract:
 * - Producer (USB/ISP thread) calls enqueueRawFrame() or enqueueYuyvAsRgb8() without blocking on disk I/O.
 * - Dedicated background writer thread drains slots sequentially into a large buffered FILE*.
 * - close() drains pending frames, appends the SER v3 UTC timestamp trailer, and back-patches FrameCount.
 */
class AsyncSerWriter {
public:
    AsyncSerWriter() = default;
    ~AsyncSerWriter();

    AsyncSerWriter(const AsyncSerWriter&) = delete;
    AsyncSerWriter& operator=(const AsyncSerWriter&) = delete;

    // Open by filesystem path
    bool open(const std::string& filePath, const SerConfig& config);

    // Open by POSIX file descriptor (ideal for Android Scoped Storage / SAF ParcelFileDescriptor)
    // Takes a duplicated fd internally via dup(), so caller retains ownership of original fd.
    bool openFd(int posixFd, const SerConfig& config);

    // Non-blocking enqueue of an already formatted frame (MONO, BAYER, RGB8, RGB16, etc.)
    // Returns false and increments dropped counter if ring buffer is full.
    bool enqueueRawFrame(const uint8_t* data, size_t byteSize, int64_t utcTicks = 0);

    // Non-blocking YUYV (4:2:2) -> RGB8 direct-into-ring-slot conversion & enqueue (zero extra copy).
    // Requires config.colorId == SerColorId::RGB && config.pixelDepthPerPlane == 8.
    bool enqueueYuyvAsRgb8(const uint8_t* yuyvData, size_t yuyvByteSize, int64_t utcTicks = 0);
    bool enqueueNv21AsRgb8(const uint8_t* nv21Data, size_t nv21ByteSize, int64_t utcTicks = 0);

    // Drain remaining frames, write SER v3 UTC trailer, back-patch FrameCount, and close file.
    void close();

    SerStats stats() const;
    size_t frameByteSize() const { return frameBytes_; }

    // Convert current wall-clock UTC time to SER v3 100-ns ticks since 0001-01-01 00:00:00
    static int64_t currentUtcTicks();
    static int64_t currentLocalTicks();

private:
    struct FrameSlot {
        std::vector<uint8_t> bytes;
        int64_t utcTicks = 0;
    };

    bool startWithFile(std::FILE* fp, const SerConfig& config);
    void writerLoop();
    static int32_t channelsForColorId(SerColorId id);
    static void copyFixedAscii(char* dst, size_t dstLen, const std::string& src);

    SerConfig config_;
    size_t frameBytes_ = 0;

    std::FILE* file_ = nullptr;
    std::vector<char> ioBuffer_;

    // Fixed-capacity ring buffer
    std::vector<FrameSlot> ring_;
    size_t head_  = 0; // Next read index (writer thread)
    size_t tail_  = 0; // Next write index (producer thread)
    size_t count_ = 0; // Occupied slots

    mutable std::mutex mutex_;
    std::mutex closeMutex_;
    std::condition_variable cvNotEmpty_;
    std::thread writerThread_;

    std::atomic<bool> stopRequested_{false};
    std::atomic<bool> isRecording_{false};

    std::atomic<uint64_t> framesEnqueued_{0};
    std::atomic<uint64_t> framesWritten_{0};
    std::atomic<uint64_t> framesDropped_{0};
    std::atomic<uint64_t> bytesWritten_{0};

    std::vector<int64_t> trailerTimestamps_;
};

} // namespace astro
