// cat_oboe_engine.cpp
// 按 kb/02 与 kb/05 第二节实现 Android C++17 Oboe (AAudio) 全双工低延迟音频管线：
// 1. 48kHz 双声道采集与播放双流 (LowLatency, USB 声卡模式自动尝试 Exclusive + Usage::Media)；
// 2. 人声轨独立 80Hz 二阶巴特沃斯高通滤波 (voice_chat 开启) + 包络 AGC + 单帧 >6ms 温控自动降级；
// 3. 伴奏轨 (BGM) 环形缓冲绕过一切 3A 直接立体声双总线混音；
// 4. 8 路并发本地小游戏音效池 (SFX, publish=false 仅入本地监听 Playout Bus)；
// 5. [-0.85, 0.85] -> 0.99 Tanh 软限幅防爆音与 0~255 实时音量电平计算。

#include <jni.h>
#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#if __has_include(<android/log.h>)
#include <android/log.h>
#define CAT_LOGI(...) __android_log_print(ANDROID_LOG_INFO, "CatRTC-Oboe", __VA_ARGS__)
#define CAT_LOGW(...) __android_log_print(ANDROID_LOG_WARN, "CatRTC-Oboe", __VA_ARGS__)
#else
#define CAT_LOGI(...)
#define CAT_LOGW(...)
#endif

#if __has_include(<oboe/Oboe.h>)
#include <oboe/Oboe.h>
#define CATRTC_HAS_OBOE 1
#else
#define CATRTC_HAS_OBOE 0
#endif

namespace catrtc {

constexpr int kSampleRate = 48000;
constexpr int kStereoChannels = 2;
constexpr float kSoftLimitKnee = 0.85f;
constexpr float kSoftLimitCeiling = 0.99f;
constexpr double kMaxAiNsBudgetMs = 6.0;
constexpr float kPi = 3.14159265358979323846f;

inline float SoftClipSample(float x) noexcept {
    const float abs_x = std::fabs(x);
    if (abs_x <= kSoftLimitKnee) {
        return x;
    }
    constexpr float headroom = kSoftLimitCeiling - kSoftLimitKnee; // 0.14f
    const float compressed = kSoftLimitKnee + headroom * std::tanh((abs_x - kSoftLimitKnee) / headroom);
    return x >= 0.0f ? std::min(compressed, kSoftLimitCeiling) : std::max(-compressed, -kSoftLimitCeiling);
}

// 二阶巴特沃斯 80Hz 高通滤波器 (仅在 voice_chat 档位启用)
class BiquadHPF80Hz {
public:
    BiquadHPF80Hz() {
        const float omega = 2.0f * kPi * 80.0f / static_cast<float>(kSampleRate);
        const float cos_w = std::cos(omega);
        const float alpha = std::sin(omega) / std::sqrt(2.0f);
        const float a0 = 1.0f + alpha;
        b0_ = ((1.0f + cos_w) * 0.5f) / a0;
        b1_ = -(1.0f + cos_w) / a0;
        b2_ = ((1.0f + cos_w) * 0.5f) / a0;
        a1_ = (-2.0f * cos_w) / a0;
        a2_ = (1.0f - alpha) / a0;
    }

    void Reset() noexcept {
        x1_l_ = x2_l_ = y1_l_ = y2_l_ = 0.0f;
        x1_r_ = x2_r_ = y1_r_ = y2_r_ = 0.0f;
    }

    void ProcessStereo(float* interleaved_stereo, int frames) noexcept {
        for (int i = 0; i < frames; ++i) {
            const float xl = interleaved_stereo[i * 2];
            const float yl = b0_ * xl + b1_ * x1_l_ + b2_ * x2_l_ - a1_ * y1_l_ - a2_ * y2_l_;
            x2_l_ = x1_l_; x1_l_ = xl; y2_l_ = y1_l_; y1_l_ = yl;
            interleaved_stereo[i * 2] = yl;

            const float xr = interleaved_stereo[i * 2 + 1];
            const float yr = b0_ * xr + b1_ * x1_r_ + b2_ * x2_r_ - a1_ * y1_r_ - a2_ * y2_r_;
            x2_r_ = x1_r_; x1_r_ = xr; y2_r_ = y1_r_; y1_r_ = yr;
            interleaved_stereo[i * 2 + 1] = yr;
        }
    }

private:
    float b0_{1.0f}, b1_{0.0f}, b2_{0.0f}, a1_{0.0f}, a2_{0.0f};
    float x1_l_{0.0f}, x2_l_{0.0f}, y1_l_{0.0f}, y2_l_{0.0f};
    float x1_r_{0.0f}, x2_r_{0.0f}, y1_r_{0.0f}, y2_r_{0.0f};
};

// 单生产者单消费者 (SPSC) 无锁浮点环形缓冲区，严禁在实时音频回调中发生互斥锁阻塞或堆内存分配
class LockFreeFloatRing {
public:
    explicit LockFreeFloatRing(size_t capacity_floats)
        : buf_(capacity_floats, 0.0f), cap_(capacity_floats) {}

    size_t AvailableToRead() const noexcept {
        const size_t w = write_idx_.load(std::memory_order_acquire);
        const size_t r = read_idx_.load(std::memory_order_relaxed);
        return (w >= r) ? (w - r) : (cap_ - r + w);
    }

    size_t AvailableToWrite() const noexcept {
        return cap_ - 1 - AvailableToRead();
    }

    size_t Write(const float* src, size_t count) noexcept {
        const size_t writable = std::min(count, AvailableToWrite());
        size_t w = write_idx_.load(std::memory_order_relaxed);
        for (size_t i = 0; i < writable; ++i) {
            buf_[w] = src[i];
            w = (w + 1 == cap_) ? 0 : (w + 1);
        }
        write_idx_.store(w, std::memory_order_release);
        return writable;
    }

    size_t Read(float* dst, size_t count) noexcept {
        const size_t readable = std::min(count, AvailableToRead());
        size_t r = read_idx_.load(std::memory_order_relaxed);
        for (size_t i = 0; i < readable; ++i) {
            dst[i] = buf_[r];
            r = (r + 1 == cap_) ? 0 : (r + 1);
        }
        if (readable < count) {
            std::memset(dst + readable, 0, sizeof(float) * (count - readable));
        }
        read_idx_.store(r, std::memory_order_release);
        return readable;
    }

    void Clear() noexcept {
        read_idx_.store(0, std::memory_order_relaxed);
        write_idx_.store(0, std::memory_order_release);
    }

private:
    std::vector<float> buf_;
    size_t cap_;
    std::atomic<size_t> write_idx_{0};
    std::atomic<size_t> read_idx_{0};
};

struct SfxSlot {
    std::string key;
    std::vector<float> stereo_pcm;
    size_t cursor{0};
    int remaining_loops{0}; // -1 infinite
    int volume_percent{100};
    bool active{false};
};

class CatOboeAudioEngine
#if CATRTC_HAS_OBOE
    : public oboe::AudioStreamDataCallback
#endif
{
public:
    CatOboeAudioEngine()
        : mic_capture_ring_(kSampleRate * kStereoChannels),       // 1s mic ring
          bgm_ring_(kSampleRate * kStereoChannels * 2),           // 2s BGM ring
          remote_downlink_ring_(kSampleRate * kStereoChannels),   // 1s downlink ring
          publish_out_ring_(kSampleRate * kStereoChannels) {}     // 1s mixed uplink ring

    ~CatOboeAudioEngine() { Stop(); }

    bool Start(int profileCode, bool exclusiveUsbMode) {
        Stop();
        profile_code_.store(profileCode, std::memory_order_relaxed);
        hpf80_.Reset();
        mic_capture_ring_.Clear();
        publish_out_ring_.Clear();
        running_.store(true, std::memory_order_release);

#if CATRTC_HAS_OBOE
        const auto sharing = exclusiveUsbMode ? oboe::SharingMode::Exclusive : oboe::SharingMode::Shared;
        const auto usage = (profileCode == 2) ? oboe::Usage::Media : oboe::Usage::VoiceCommunication;

        oboe::AudioStreamBuilder playBuilder;
        playBuilder.setDirection(oboe::Direction::Output)
            ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
            ->setSharingMode(sharing)
            ->setSampleRate(kSampleRate)
            ->setChannelCount(kStereoChannels)
            ->setFormat(oboe::AudioFormat::Float)
            ->setUsage(usage)
            ->setDataCallback(this);

        if (playBuilder.openStream(playout_stream_) != oboe::Result::OK || !playout_stream_) {
            CAT_LOGW("Failed to open Oboe playout stream");
            running_.store(false, std::memory_order_release);
            return false;
        }

        oboe::AudioStreamBuilder capBuilder;
        capBuilder.setDirection(oboe::Direction::Input)
            ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
            ->setSharingMode(sharing)
            ->setSampleRate(kSampleRate)
            ->setChannelCount(kStereoChannels)
            ->setFormat(oboe::AudioFormat::Float)
            ->setInputPreset(profileCode == 2 ? oboe::InputPreset::Unprocessed : oboe::InputPreset::VoiceCommunication);

        if (capBuilder.openStream(capture_stream_) == oboe::Result::OK && capture_stream_) {
            capture_session_id_.store(static_cast<int>(capture_stream_->getSessionId()), std::memory_order_relaxed);
            capture_stream_->requestStart();
        }
        playout_stream_->requestStart();
#else
        (void)exclusiveUsbMode;
#endif
        return true;
    }

    void Stop() {
        running_.store(false, std::memory_order_release);
#if CATRTC_HAS_OBOE
        if (capture_stream_) {
            capture_stream_->requestStop();
            capture_stream_->close();
            capture_stream_.reset();
        }
        if (playout_stream_) {
            playout_stream_->requestStop();
            playout_stream_->close();
            playout_stream_.reset();
        }
#endif
        bgm_ring_.Clear();
        remote_downlink_ring_.Clear();
        StopAllEffects();
    }

    int GetCaptureAudioSessionId() const noexcept {
        return capture_session_id_.load(std::memory_order_relaxed);
    }

    void SetProfile(int profileCode) noexcept {
        profile_code_.store(profileCode, std::memory_order_relaxed);
    }

    void SetMicMuted(bool muted) noexcept {
        mic_muted_.store(muted, std::memory_order_relaxed);
    }

    void SetRemoteMuted(bool muted) noexcept {
        remote_muted_.store(muted, std::memory_order_relaxed);
    }

    void SetBgmPaused(bool paused) noexcept {
        bgm_paused_.store(paused, std::memory_order_relaxed);
    }

    void ClearBgmBuffer() noexcept {
        bgm_ring_.Clear();
    }

    size_t GetBgmWritableFloats() const noexcept {
        return bgm_ring_.AvailableToWrite();
    }

    size_t WriteBgmStereoFloats(const float* pcm, size_t floatCount) noexcept {
        return bgm_ring_.Write(pcm, floatCount);
    }

    size_t WriteRemoteDownlinkStereoFloats(const float* pcm, size_t floatCount) noexcept {
        return remote_downlink_ring_.Write(pcm, floatCount);
    }

    size_t ReadMixedPublishInt16(int16_t* dst, size_t sampleCount) noexcept {
        std::vector<float> tmp(sampleCount, 0.0f);
        const size_t got = publish_out_ring_.Read(tmp.data(), sampleCount);
        for (size_t i = 0; i < got; ++i) {
            const float clamped = std::clamp(tmp[i], -1.0f, 1.0f);
            dst[i] = static_cast<int16_t>(clamped * 32767.0f);
        }
        return got;
    }

    void SetBgmVolumes(int playoutVol, int publishVol) noexcept {
        bgm_playout_vol_.store(std::clamp(playoutVol, 0, 100), std::memory_order_relaxed);
        bgm_publish_vol_.store(std::clamp(publishVol, 0, 100), std::memory_order_relaxed);
    }

    void SetForceLightNsFallback(bool forceLight) noexcept {
        force_light_ns_.store(forceLight, std::memory_order_relaxed);
    }

    int GetLocalVolume0To255() const noexcept {
        return local_volume_255_.load(std::memory_order_relaxed);
    }

    void LoadAndPlayEffect(const std::string& key, const float* stereoPcm, size_t floatCount, int loops, int volume) {
        if (key.empty() || !stereoPcm || floatCount == 0) return;
        std::lock_guard<std::mutex> lk(sfx_mu_);
        int targetIdx = -1;
        for (int i = 0; i < static_cast<int>(sfx_slots_.size()); ++i) {
            if (sfx_slots_[i].active && sfx_slots_[i].key == key) {
                targetIdx = i;
                break;
            }
            if (!sfx_slots_[i].active && targetIdx < 0) {
                targetIdx = i;
            }
        }
        if (targetIdx < 0) targetIdx = 0;

        auto& slot = sfx_slots_[targetIdx];
        slot.key = key;
        slot.stereo_pcm.assign(stereoPcm, stereoPcm + floatCount);
        slot.cursor = 0;
        slot.remaining_loops = (loops < 0) ? -1 : ((loops <= 1) ? 0 : (loops - 1));
        slot.volume_percent = std::clamp(volume, 0, 100);
        slot.active = true;
    }

    void SetEffectVolume(const std::string& key, int volume) {
        std::lock_guard<std::mutex> lk(sfx_mu_);
        for (auto& slot : sfx_slots_) {
            if (slot.active && slot.key == key) {
                slot.volume_percent = std::clamp(volume, 0, 100);
            }
        }
    }

    void StopEffect(const std::string& key) {
        std::lock_guard<std::mutex> lk(sfx_mu_);
        for (auto& slot : sfx_slots_) {
            if (slot.active && slot.key == key) {
                slot.active = false;
                slot.stereo_pcm.clear();
            }
        }
    }

    void StopAllEffects() {
        std::lock_guard<std::mutex> lk(sfx_mu_);
        for (auto& slot : sfx_slots_) {
            slot.active = false;
            slot.stereo_pcm.clear();
        }
    }

    // 供 Oboe 实时音频回调或离线单元测试直接驱动一个完整双总线音频周期
    void ProcessRealtimeBlock(float* outPlayoutStereo, int numFrames) {
        const auto t0 = std::chrono::steady_clock::now();
        const int totalFloats = numFrames * kStereoChannels;
        if (totalFloats <= 0 || totalFloats > static_cast<int>(scratch_voice_.size())) {
            std::memset(outPlayoutStereo, 0, sizeof(float) * static_cast<size_t>(std::max(0, totalFloats)));
            return;
        }

        // 1. 读取麦克风采集帧 (Oboe 非阻塞读取)
        std::memset(scratch_voice_.data(), 0, sizeof(float) * static_cast<size_t>(totalFloats));
#if CATRTC_HAS_OBOE
        if (capture_stream_) {
            capture_stream_->read(scratch_voice_.data(), numFrames, 0);
        }
#else
        mic_capture_ring_.Read(scratch_voice_.data(), static_cast<size_t>(totalFloats));
#endif

        // 2. 仅针对麦克风人声轨运行 3A (80Hz HPF + 底噪门限 + AGC)；studio_direct (profile==2) 100% 旁路！
        const int profile = profile_code_.load(std::memory_order_relaxed);
        const bool micMuted = mic_muted_.load(std::memory_order_relaxed);
        if (micMuted) {
            std::memset(scratch_voice_.data(), 0, sizeof(float) * static_cast<size_t>(totalFloats));
        } else if (profile != 2) {
            if (profile == 0) {
                hpf80_.ProcessStereo(scratch_voice_.data(), numFrames);
            }
            float sumSq = 0.0f;
            for (int i = 0; i < totalFloats; ++i) {
                sumSq += scratch_voice_[i] * scratch_voice_[i];
            }
            const float rms = std::sqrt(sumSq / static_cast<float>(totalFloats));
            const bool lightNs = force_light_ns_.load(std::memory_order_relaxed);
            const float gateThresh = lightNs ? 0.0020f : 0.0038f;
            if (rms < gateThresh) {
                for (int i = 0; i < totalFloats; ++i) scratch_voice_[i] *= 0.22f;
            } else if (rms > 0.005f) {
                const float desired = std::clamp(0.22f / rms, 0.4f, 2.6f);
                agc_gain_ += ((desired < agc_gain_) ? 0.25f : 0.04f) * (desired - agc_gain_);
                for (int i = 0; i < totalFloats; ++i) scratch_voice_[i] *= agc_gain_;
            }
        }

        // 3. 读取未过 3A 的立体声伴奏轨与远端下行音频轨
        if (bgm_paused_.load(std::memory_order_relaxed)) {
            std::memset(scratch_bgm_.data(), 0, sizeof(float) * static_cast<size_t>(totalFloats));
        } else {
            bgm_ring_.Read(scratch_bgm_.data(), static_cast<size_t>(totalFloats));
        }
        remote_downlink_ring_.Read(scratch_remote_.data(), static_cast<size_t>(totalFloats));

        // 4. 混合上行推流总线 (Publish Bus = 人声 + 伴奏*publishVol + Tanh 软限幅；绝不含本地小游戏音效!)
        const float bgmPubGain = static_cast<float>(bgm_publish_vol_.load(std::memory_order_relaxed)) / 100.0f;
        const float bgmPlayGain = static_cast<float>(bgm_playout_vol_.load(std::memory_order_relaxed)) / 100.0f;
        const bool remoteMuted = remote_muted_.load(std::memory_order_relaxed);

        double pubSumSq = 0.0;
        for (int i = 0; i < totalFloats; ++i) {
            const float pubSample = SoftClipSample(scratch_voice_[i] + scratch_bgm_[i] * bgmPubGain);
            scratch_publish_[i] = pubSample;
            pubSumSq += static_cast<double>(pubSample) * static_cast<double>(pubSample);

            float playSample = scratch_bgm_[i] * bgmPlayGain;
            if (!remoteMuted) {
                playSample += scratch_remote_[i];
            }
            outPlayoutStereo[i] = playSample;
        }
        publish_out_ring_.Write(scratch_publish_.data(), static_cast<size_t>(totalFloats));

        // 5. 混合 SudGIP 本地小游戏音效到监听总线 (try_lock 零阻塞)
        if (sfx_mu_.try_lock()) {
            for (auto& slot : sfx_slots_) {
                if (!slot.active || slot.stereo_pcm.empty()) continue;
                const float fxGain = static_cast<float>(slot.volume_percent) / 100.0f;
                for (int i = 0; i < totalFloats; ++i) {
                    if (slot.cursor >= slot.stereo_pcm.size()) {
                        if (slot.remaining_loops == -1) {
                            slot.cursor = 0;
                        } else if (slot.remaining_loops > 0) {
                            slot.remaining_loops--;
                            slot.cursor = 0;
                        } else {
                            slot.active = false;
                            break;
                        }
                    }
                    outPlayoutStereo[i] += slot.stereo_pcm[slot.cursor++] * fxGain;
                }
            }
            sfx_mu_.unlock();
        }

        for (int i = 0; i < totalFloats; ++i) {
            outPlayoutStereo[i] = SoftClipSample(outPlayoutStereo[i]);
        }

        // 6. 更新 0~255 实时说话光圈电平与 6ms 预算温控监测
        const double pubRms = std::sqrt(pubSumSq / static_cast<double>(totalFloats));
        int vol255 = 0;
        if (pubRms >= 1e-5) {
            const double db = std::clamp(20.0 * std::log10(pubRms), -60.0, 0.0);
            vol255 = std::clamp(static_cast<int>(((db + 60.0) / 60.0) * 255.0), 0, 255);
        }
        local_volume_255_.store(vol255, std::memory_order_relaxed);

        const double elapsedMs = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
        if (elapsedMs > kMaxAiNsBudgetMs) {
            force_light_ns_.store(true, std::memory_order_relaxed);
        }
    }

#if CATRTC_HAS_OBOE
    oboe::DataCallbackResult onAudioReady(
        oboe::AudioStream* /*audioStream*/,
        void* audioData,
        int32_t numFrames) override {
        if (!running_.load(std::memory_order_acquire)) {
            return oboe::DataCallbackResult::Stop;
        }
        ProcessRealtimeBlock(static_cast<float*>(audioData), static_cast<int>(numFrames));
        return oboe::DataCallbackResult::Continue;
    }
#endif

private:
    std::atomic<bool> running_{false};
    std::atomic<int> profile_code_{1}; // 0=voice_chat, 1=music_stereo, 2=studio_direct
    std::atomic<bool> mic_muted_{true};
    std::atomic<bool> remote_muted_{false};
    std::atomic<bool> bgm_paused_{false};
    std::atomic<int> bgm_playout_vol_{80};
    std::atomic<int> bgm_publish_vol_{80};
    std::atomic<bool> force_light_ns_{false};
    std::atomic<int> local_volume_255_{0};
    std::atomic<int> capture_session_id_{0};

    BiquadHPF80Hz hpf80_;
    float agc_gain_{1.0f};

    LockFreeFloatRing mic_capture_ring_;
    LockFreeFloatRing bgm_ring_;
    LockFreeFloatRing remote_downlink_ring_;
    LockFreeFloatRing publish_out_ring_;

    std::array<float, 4096 * kStereoChannels> scratch_voice_{};
    std::array<float, 4096 * kStereoChannels> scratch_bgm_{};
    std::array<float, 4096 * kStereoChannels> scratch_remote_{};
    std::array<float, 4096 * kStereoChannels> scratch_publish_{};

    std::mutex sfx_mu_;
    std::array<SfxSlot, 8> sfx_slots_{};

#if CATRTC_HAS_OBOE
    std::shared_ptr<oboe::AudioStream> playout_stream_;
    std::shared_ptr<oboe::AudioStream> capture_stream_;
#endif
};

} // namespace catrtc

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_keke_catrtc_audio_CatNativeOboeBridge_nativeCreate(JNIEnv* /*env*/, jobject /*thiz*/) {
    auto* engine = new catrtc::CatOboeAudioEngine();
    return reinterpret_cast<jlong>(engine);
}

JNIEXPORT jboolean JNICALL
Java_com_keke_catrtc_audio_CatNativeOboeBridge_nativeStart(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong handle, jint profileCode, jboolean exclusiveUsb) {
    auto* engine = reinterpret_cast<catrtc::CatOboeAudioEngine*>(handle);
    if (!engine) return JNI_FALSE;
    return engine->Start(static_cast<int>(profileCode), exclusiveUsb == JNI_TRUE) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_keke_catrtc_audio_CatNativeOboeBridge_nativeStop(JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    auto* engine = reinterpret_cast<catrtc::CatOboeAudioEngine*>(handle);
    if (engine) engine->Stop();
}

JNIEXPORT jint JNICALL
Java_com_keke_catrtc_audio_CatNativeOboeBridge_nativeGetCaptureSessionId(JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    auto* engine = reinterpret_cast<catrtc::CatOboeAudioEngine*>(handle);
    return engine ? static_cast<jint>(engine->GetCaptureAudioSessionId()) : 0;
}

JNIEXPORT void JNICALL
Java_com_keke_catrtc_audio_CatNativeOboeBridge_nativeSetProfile(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong handle, jint profileCode) {
    auto* engine = reinterpret_cast<catrtc::CatOboeAudioEngine*>(handle);
    if (engine) engine->SetProfile(static_cast<int>(profileCode));
}

JNIEXPORT void JNICALL
Java_com_keke_catrtc_audio_CatNativeOboeBridge_nativeSetMicMuted(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong handle, jboolean muted) {
    auto* engine = reinterpret_cast<catrtc::CatOboeAudioEngine*>(handle);
    if (engine) engine->SetMicMuted(muted == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_keke_catrtc_audio_CatNativeOboeBridge_nativeSetRemoteMuted(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong handle, jboolean muted) {
    auto* engine = reinterpret_cast<catrtc::CatOboeAudioEngine*>(handle);
    if (engine) engine->SetRemoteMuted(muted == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_keke_catrtc_audio_CatNativeOboeBridge_nativeSetBgmPaused(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong handle, jboolean paused) {
    auto* engine = reinterpret_cast<catrtc::CatOboeAudioEngine*>(handle);
    if (engine) engine->SetBgmPaused(paused == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_keke_catrtc_audio_CatNativeOboeBridge_nativeClearBgmBuffer(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    auto* engine = reinterpret_cast<catrtc::CatOboeAudioEngine*>(handle);
    if (engine) engine->ClearBgmBuffer();
}

JNIEXPORT jint JNICALL
Java_com_keke_catrtc_audio_CatNativeOboeBridge_nativeGetBgmWritableFloats(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    auto* engine = reinterpret_cast<catrtc::CatOboeAudioEngine*>(handle);
    return engine ? static_cast<jint>(engine->GetBgmWritableFloats()) : 0;
}

JNIEXPORT jint JNICALL
Java_com_keke_catrtc_audio_CatNativeOboeBridge_nativeWriteBgmStereoFloats(
    JNIEnv* env, jobject /*thiz*/, jlong handle, jfloatArray pcmArray, jint floatCount) {
    auto* engine = reinterpret_cast<catrtc::CatOboeAudioEngine*>(handle);
    if (!engine || !pcmArray || floatCount <= 0) return 0;
    jfloat* ptr = env->GetFloatArrayElements(pcmArray, nullptr);
    if (!ptr) return 0;
    const size_t written = engine->WriteBgmStereoFloats(ptr, static_cast<size_t>(floatCount));
    env->ReleaseFloatArrayElements(pcmArray, ptr, JNI_ABORT);
    return static_cast<jint>(written);
}

JNIEXPORT jint JNICALL
Java_com_keke_catrtc_audio_CatNativeOboeBridge_nativeReadMixedPublishInt16(
    JNIEnv* env, jobject /*thiz*/, jlong handle, jshortArray dstArray, jint sampleCount) {
    auto* engine = reinterpret_cast<catrtc::CatOboeAudioEngine*>(handle);
    if (!engine || !dstArray || sampleCount <= 0) return 0;
    jshort* ptr = env->GetShortArrayElements(dstArray, nullptr);
    if (!ptr) return 0;
    const size_t got = engine->ReadMixedPublishInt16(reinterpret_cast<int16_t*>(ptr), static_cast<size_t>(sampleCount));
    env->ReleaseShortArrayElements(dstArray, ptr, 0);
    return static_cast<jint>(got);
}

JNIEXPORT void JNICALL
Java_com_keke_catrtc_audio_CatNativeOboeBridge_nativeSetBgmVolumes(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong handle, jint playoutVol, jint publishVol) {
    auto* engine = reinterpret_cast<catrtc::CatOboeAudioEngine*>(handle);
    if (engine) engine->SetBgmVolumes(static_cast<int>(playoutVol), static_cast<int>(publishVol));
}

JNIEXPORT void JNICALL
Java_com_keke_catrtc_audio_CatNativeOboeBridge_nativeSetBatterySaverFallback(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong handle, jboolean lowBatteryOrThermal) {
    auto* engine = reinterpret_cast<catrtc::CatOboeAudioEngine*>(handle);
    if (engine) engine->SetForceLightNsFallback(lowBatteryOrThermal == JNI_TRUE);
}

JNIEXPORT jint JNICALL
Java_com_keke_catrtc_audio_CatNativeOboeBridge_nativeGetLocalVolume0To255(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    auto* engine = reinterpret_cast<catrtc::CatOboeAudioEngine*>(handle);
    return engine ? static_cast<jint>(engine->GetLocalVolume0To255()) : 0;
}

JNIEXPORT void JNICALL
Java_com_keke_catrtc_audio_CatNativeOboeBridge_nativeLoadAndPlayEffect(
    JNIEnv* env, jobject /*thiz*/, jlong handle, jstring keyStr, jfloatArray pcmArray, jint floatCount, jint loops, jint volume) {
    auto* engine = reinterpret_cast<catrtc::CatOboeAudioEngine*>(handle);
    if (!engine || !keyStr || !pcmArray || floatCount <= 0) return;
    const char* rawKey = env->GetStringUTFChars(keyStr, nullptr);
    jfloat* ptr = env->GetFloatArrayElements(pcmArray, nullptr);
    if (rawKey && ptr) {
        engine->LoadAndPlayEffect(std::string(rawKey), ptr, static_cast<size_t>(floatCount), static_cast<int>(loops), static_cast<int>(volume));
    }
    if (ptr) env->ReleaseFloatArrayElements(pcmArray, ptr, JNI_ABORT);
    if (rawKey) env->ReleaseStringUTFChars(keyStr, rawKey);
}

JNIEXPORT void JNICALL
Java_com_keke_catrtc_audio_CatNativeOboeBridge_nativeSetEffectVolume(
    JNIEnv* env, jobject /*thiz*/, jlong handle, jstring keyStr, jint volume) {
    auto* engine = reinterpret_cast<catrtc::CatOboeAudioEngine*>(handle);
    if (!engine || !keyStr) return;
    const char* rawKey = env->GetStringUTFChars(keyStr, nullptr);
    if (rawKey) {
        engine->SetEffectVolume(std::string(rawKey), static_cast<int>(volume));
        env->ReleaseStringUTFChars(keyStr, rawKey);
    }
}

JNIEXPORT void JNICALL
Java_com_keke_catrtc_audio_CatNativeOboeBridge_nativeStopEffect(
    JNIEnv* env, jobject /*thiz*/, jlong handle, jstring keyStr) {
    auto* engine = reinterpret_cast<catrtc::CatOboeAudioEngine*>(handle);
    if (!engine || !keyStr) return;
    const char* rawKey = env->GetStringUTFChars(keyStr, nullptr);
    if (rawKey) {
        engine->StopEffect(std::string(rawKey));
        env->ReleaseStringUTFChars(keyStr, rawKey);
    }
}

JNIEXPORT void JNICALL
Java_com_keke_catrtc_audio_CatNativeOboeBridge_nativeDestroy(JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    auto* engine = reinterpret_cast<catrtc::CatOboeAudioEngine*>(handle);
    delete engine;
}

} // extern "C"
