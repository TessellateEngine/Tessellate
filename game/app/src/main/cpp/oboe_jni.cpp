#include <jni.h>
#include <android/log.h>
#include <oboe/Oboe.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

namespace {

constexpr const char* kTag = "Tessellate.NativeOboe";

/**
 * Lock-free single-producer / single-consumer interleaved float ring buffer.
 * - Producer: Kotlin pump thread calling nativeWritePcm()
 * - Consumer: Oboe real-time audio callback thread (onAudioReady)
 * Zero allocations and zero mutexes during steady-state playback.
 */
class FloatSpscRingBuffer {
public:
    void reset(size_t frameCapacity, int channels) {
        channels_ = std::max(1, channels);
        // Reserve one sentinel frame to distinguish full from empty cleanly.
        frameCapacity_ = std::max<size_t>(1024, frameCapacity) + 1;
        storage_.assign(frameCapacity_ * static_cast<size_t>(channels_), 0.0f);
        readFrame_.store(0, std::memory_order_relaxed);
        writeFrame_.store(0, std::memory_order_relaxed);
    }

    size_t writeFrames(const float* src, size_t numFrames) {
        if (src == nullptr || numFrames == 0 || frameCapacity_ <= 1) return 0;
        const size_t w = writeFrame_.load(std::memory_order_relaxed);
        const size_t r = readFrame_.load(std::memory_order_acquire);
        const size_t used = (w >= r) ? (w - r) : (frameCapacity_ - r + w);
        const size_t freeFrames = (frameCapacity_ - 1) - used;
        const size_t toWrite = std::min(numFrames, freeFrames);
        if (toWrite == 0) return 0;

        const size_t firstPart = std::min(toWrite, frameCapacity_ - w);
        std::memcpy(
            storage_.data() + w * static_cast<size_t>(channels_),
            src,
            firstPart * static_cast<size_t>(channels_) * sizeof(float)
        );
        const size_t remaining = toWrite - firstPart;
        if (remaining > 0) {
            std::memcpy(
                storage_.data(),
                src + firstPart * static_cast<size_t>(channels_),
                remaining * static_cast<size_t>(channels_) * sizeof(float)
            );
        }
        size_t nextW = w + toWrite;
        if (nextW >= frameCapacity_) nextW -= frameCapacity_;
        writeFrame_.store(nextW, std::memory_order_release);
        return toWrite;
    }

    size_t readFrames(float* dst, size_t numFrames) {
        if (dst == nullptr || numFrames == 0 || frameCapacity_ <= 1) return 0;
        const size_t r = readFrame_.load(std::memory_order_relaxed);
        const size_t w = writeFrame_.load(std::memory_order_acquire);
        const size_t available = (w >= r) ? (w - r) : (frameCapacity_ - r + w);
        const size_t toRead = std::min(numFrames, available);
        if (toRead == 0) return 0;

        const size_t firstPart = std::min(toRead, frameCapacity_ - r);
        std::memcpy(
            dst,
            storage_.data() + r * static_cast<size_t>(channels_),
            firstPart * static_cast<size_t>(channels_) * sizeof(float)
        );
        const size_t remaining = toRead - firstPart;
        if (remaining > 0) {
            std::memcpy(
                dst + firstPart * static_cast<size_t>(channels_),
                storage_.data(),
                remaining * static_cast<size_t>(channels_) * sizeof(float)
            );
        }
        size_t nextR = r + toRead;
        if (nextR >= frameCapacity_) nextR -= frameCapacity_;
        readFrame_.store(nextR, std::memory_order_release);
        return toRead;
    }

    size_t freeFrames() const {
        if (frameCapacity_ <= 1) return 0;
        const size_t w = writeFrame_.load(std::memory_order_acquire);
        const size_t r = readFrame_.load(std::memory_order_acquire);
        const size_t used = (w >= r) ? (w - r) : (frameCapacity_ - r + w);
        return (frameCapacity_ - 1) - used;
    }

    int channels() const { return channels_; }

private:
    std::vector<float> storage_;
    size_t frameCapacity_ = 0;
    int channels_ = 2;
    std::atomic<size_t> readFrame_{0};
    std::atomic<size_t> writeFrame_{0};
};

class NativeOboeEngine : public oboe::AudioStreamDataCallback,
                         public oboe::AudioStreamErrorCallback {
public:
    bool open(int requestedSampleRate, int requestedFramesPerBuffer, int requestedChannels) {
        std::lock_guard<std::mutex> lock(lifecycleMutex_);
        closeLocked();

        disconnected_.store(false, std::memory_order_release);
        callbackCount_.store(0, std::memory_order_relaxed);
        underrunCount_.store(0, std::memory_order_relaxed);
        lastErrorCode_.store(static_cast<int>(oboe::Result::OK), std::memory_order_relaxed);

        const int channels = std::clamp(requestedChannels, 1, 2);

        oboe::AudioStreamBuilder builder;
        builder.setDirection(oboe::Direction::Output)
            ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
            ->setSharingMode(oboe::SharingMode::Shared)
            ->setFormat(oboe::AudioFormat::Float)
            ->setChannelCount(channels == 1 ? oboe::ChannelCount::Mono : oboe::ChannelCount::Stereo)
            ->setUsage(oboe::Usage::Game)
            ->setContentType(oboe::ContentType::Sonification)
            ->setDataCallback(this)
            ->setErrorCallback(this);

        if (requestedSampleRate >= 8000 && requestedSampleRate <= 192000) {
            builder.setSampleRate(requestedSampleRate);
        }
        if (requestedFramesPerBuffer >= 32 && requestedFramesPerBuffer <= 4096) {
            builder.setFramesPerDataCallback(requestedFramesPerBuffer);
        }

        std::shared_ptr<oboe::AudioStream> candidate;
        oboe::Result openResult = builder.openStream(candidate);
        if (openResult != oboe::Result::OK || !candidate) {
            // Retry letting Oboe choose default sample rate & callback frame count
            oboe::AudioStreamBuilder fallbackBuilder;
            fallbackBuilder.setDirection(oboe::Direction::Output)
                ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
                ->setSharingMode(oboe::SharingMode::Shared)
                ->setFormat(oboe::AudioFormat::Float)
                ->setChannelCount(channels == 1 ? oboe::ChannelCount::Mono : oboe::ChannelCount::Stereo)
                ->setUsage(oboe::Usage::Game)
                ->setContentType(oboe::ContentType::Sonification)
                ->setDataCallback(this)
                ->setErrorCallback(this);
            openResult = fallbackBuilder.openStream(candidate);
        }

        if (openResult != oboe::Result::OK || !candidate) {
            lastErrorCode_.store(static_cast<int>(openResult), std::memory_order_relaxed);
            lastErrorText_ = oboe::convertToText(openResult);
            __android_log_print(ANDROID_LOG_WARN, kTag, "Failed to open Oboe stream: %s", lastErrorText_.c_str());
            return false;
        }

        sampleRate_ = candidate->getSampleRate();
        framesPerBurst_ = std::max(1, candidate->getFramesPerBurst());
        channelCount_ = std::max(1, candidate->getChannelCount());
        audioApi_ = candidate->getAudioApi();
        performanceMode_ = candidate->getPerformanceMode();

        // Pre-allocate lock-free ring buffer (~12 bursts, min 8192 frames)
        const size_t ringFrames = std::max<size_t>(8192, static_cast<size_t>(framesPerBurst_) * 12);
        ringBuffer_.reset(ringFrames, channelCount_);

        // Create real Oboe LatencyTuner only when AAudio is actually active
        if (audioApi_ == oboe::AudioApi::AAudio) {
            latencyTuner_ = std::make_unique<oboe::LatencyTuner>(*candidate);
        } else {
            latencyTuner_.reset();
        }

        stream_ = std::move(candidate);
        streamOpen_.store(true, std::memory_order_release);

        const oboe::Result startResult = stream_->requestStart();
        if (startResult != oboe::Result::OK) {
            lastErrorCode_.store(static_cast<int>(startResult), std::memory_order_relaxed);
            lastErrorText_ = oboe::convertToText(startResult);
            __android_log_print(ANDROID_LOG_WARN, kTag, "Failed to start Oboe stream: %s", lastErrorText_.c_str());
            closeLocked();
            return false;
        }

        lastErrorText_.clear();
        __android_log_print(
            ANDROID_LOG_INFO,
            kTag,
            "Opened real Oboe stream: api=%d rate=%d burst=%d ch=%d perfMode=%d",
            static_cast<int>(audioApi_),
            sampleRate_,
            framesPerBurst_,
            channelCount_,
            static_cast<int>(performanceMode_)
        );
        return true;
    }

    void close() {
        std::lock_guard<std::mutex> lock(lifecycleMutex_);
        closeLocked();
    }

    int tuneLatency() {
        std::lock_guard<std::mutex> lock(lifecycleMutex_);
        if (!stream_) return 1; // ERROR_UNIMPLEMENTED
        if (audioApi_ == oboe::AudioApi::OpenSLES) return 2; // SKIPPED_OPENSL_ES
        if (audioApi_ != oboe::AudioApi::AAudio || !latencyTuner_) return 3; // SKIPPED_NON_AAUDIO
        // LatencyTuner::tune() runs exclusively on the real-time onAudioReady() thread
        // to avoid concurrent two-thread mutation inside oboe::LatencyTuner.
        return 0; // OK
    }

    int writePcm(const float* samples, int numFrames) {
        if (!samples || numFrames <= 0 || !streamOpen_.load(std::memory_order_acquire)) return 0;
        return static_cast<int>(ringBuffer_.writeFrames(samples, static_cast<size_t>(numFrames)));
    }

    int freeFrames() const {
        return static_cast<int>(ringBuffer_.freeFrames());
    }

    int getAudioApiCode() const {
        switch (audioApi_) {
            case oboe::AudioApi::AAudio: return 1;
            case oboe::AudioApi::OpenSLES: return 2;
            default: return 0;
        }
    }

    int getSampleRate() const { return sampleRate_; }
    int getFramesPerBurst() const { return framesPerBurst_; }
    int getChannelCount() const { return channelCount_; }
    int getPerformanceModeCode() const { return static_cast<int>(performanceMode_); }
    long long getCallbackCount() const { return callbackCount_.load(std::memory_order_relaxed); }
    long long getUnderrunCount() const { return underrunCount_.load(std::memory_order_relaxed); }
    bool isDisconnected() const { return disconnected_.load(std::memory_order_acquire); }

    std::string getLastErrorText() const {
        std::lock_guard<std::mutex> lock(lifecycleMutex_);
        return lastErrorText_;
    }

    // Real-time Oboe audio thread: zero locks, zero allocations, zero JNI calls
    oboe::DataCallbackResult onAudioReady(
        oboe::AudioStream* /*audioStream*/,
        void* audioData,
        int32_t numFrames
    ) override {
        callbackCount_.fetch_add(1, std::memory_order_relaxed);
        auto* out = static_cast<float*>(audioData);
        if (!out || numFrames <= 0) {
            return oboe::DataCallbackResult::Continue;
        }
        const int channels = ringBuffer_.channels();
        const size_t requested = static_cast<size_t>(numFrames);
        const size_t read = ringBuffer_.readFrames(out, requested);
        if (read < requested) {
            underrunCount_.fetch_add(1, std::memory_order_relaxed);
            const size_t zeroStart = read * static_cast<size_t>(channels);
            const size_t zeroCount = (requested - read) * static_cast<size_t>(channels);
            std::memset(out + zeroStart, 0, zeroCount * sizeof(float));
        }
        if (latencyTuner_) {
            latencyTuner_->tune();
        }
        return oboe::DataCallbackResult::Continue;
    }

    void onErrorAfterClose(oboe::AudioStream* /*audioStream*/, oboe::Result error) override {
        lastErrorCode_.store(static_cast<int>(error), std::memory_order_relaxed);
        disconnected_.store(true, std::memory_order_release);
        __android_log_print(
            ANDROID_LOG_WARN,
            kTag,
            "Oboe stream error after close: %s",
            oboe::convertToText(error)
        );
    }

private:
    void closeLocked() {
        streamOpen_.store(false, std::memory_order_release);
        if (stream_) {
            stream_->requestStop();
            stream_->close();
            stream_.reset();
        }
        // Only destroy LatencyTuner AFTER stream_->close() joins the real-time callback thread.
        latencyTuner_.reset();
        audioApi_ = oboe::AudioApi::Unspecified;
        performanceMode_ = oboe::PerformanceMode::None;
    }

    mutable std::mutex lifecycleMutex_;
    std::shared_ptr<oboe::AudioStream> stream_;
    std::unique_ptr<oboe::LatencyTuner> latencyTuner_;
    FloatSpscRingBuffer ringBuffer_;

    oboe::AudioApi audioApi_ = oboe::AudioApi::Unspecified;
    oboe::PerformanceMode performanceMode_ = oboe::PerformanceMode::None;
    int sampleRate_ = 0;
    int framesPerBurst_ = 0;
    int channelCount_ = 2;

    std::atomic<int64_t> callbackCount_{0};
    std::atomic<int64_t> underrunCount_{0};
    std::atomic<int> lastErrorCode_{0};
    std::atomic<bool> disconnected_{false};
    std::atomic<bool> streamOpen_{false};
    std::string lastErrorText_;
};

NativeOboeEngine& engine() {
    static NativeOboeEngine instance;
    return instance;
}

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_nitrous_tessellate_audio_NativeOboeBridge_nativeOpen(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jint sampleRate,
    jint framesPerBuffer,
    jint channels
) {
    return engine().open(sampleRate, framesPerBuffer, channels) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_nitrous_tessellate_audio_NativeOboeBridge_nativeClose(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    engine().close();
}

JNIEXPORT jint JNICALL
Java_com_nitrous_tessellate_audio_NativeOboeBridge_nativeGetAudioApi(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    return engine().getAudioApiCode();
}

JNIEXPORT jint JNICALL
Java_com_nitrous_tessellate_audio_NativeOboeBridge_nativeGetSampleRate(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    return engine().getSampleRate();
}

JNIEXPORT jint JNICALL
Java_com_nitrous_tessellate_audio_NativeOboeBridge_nativeGetFramesPerBurst(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    return engine().getFramesPerBurst();
}

JNIEXPORT jint JNICALL
Java_com_nitrous_tessellate_audio_NativeOboeBridge_nativeGetChannelCount(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    return engine().getChannelCount();
}

JNIEXPORT jint JNICALL
Java_com_nitrous_tessellate_audio_NativeOboeBridge_nativeGetPerformanceMode(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    return engine().getPerformanceModeCode();
}

JNIEXPORT jint JNICALL
Java_com_nitrous_tessellate_audio_NativeOboeBridge_nativeTuneLatency(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    return engine().tuneLatency();
}

JNIEXPORT jint JNICALL
Java_com_nitrous_tessellate_audio_NativeOboeBridge_nativeWritePcm(
    JNIEnv* env,
    jobject /*thiz*/,
    jfloatArray samples,
    jint numFrames
) {
    if (!samples || numFrames <= 0) return 0;
    const jsize len = env->GetArrayLength(samples);
    const int channels = std::max(1, engine().getChannelCount());
    const int maxFrames = static_cast<int>(len) / channels;
    const int safeFrames = std::min(numFrames, maxFrames);
    if (safeFrames <= 0) return 0;

    jfloat* ptr = env->GetFloatArrayElements(samples, nullptr);
    if (!ptr) return 0;
    const int written = engine().writePcm(ptr, safeFrames);
    env->ReleaseFloatArrayElements(samples, ptr, JNI_ABORT);
    return written;
}

JNIEXPORT jint JNICALL
Java_com_nitrous_tessellate_audio_NativeOboeBridge_nativeGetFreeFrames(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    return engine().freeFrames();
}

JNIEXPORT jlong JNICALL
Java_com_nitrous_tessellate_audio_NativeOboeBridge_nativeGetCallbackCount(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    return static_cast<jlong>(engine().getCallbackCount());
}

JNIEXPORT jlong JNICALL
Java_com_nitrous_tessellate_audio_NativeOboeBridge_nativeGetUnderrunCount(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    return static_cast<jlong>(engine().getUnderrunCount());
}

JNIEXPORT jboolean JNICALL
Java_com_nitrous_tessellate_audio_NativeOboeBridge_nativeIsDisconnected(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    return engine().isDisconnected() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_nitrous_tessellate_audio_NativeOboeBridge_nativeGetLastErrorText(
    JNIEnv* env,
    jobject /*thiz*/
) {
    const std::string text = engine().getLastErrorText();
    return env->NewStringUTF(text.c_str());
}

} // extern "C"
