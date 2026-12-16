#ifndef ZZT_QRCODE_INFERENCE_PROFILE_H
#define ZZT_QRCODE_INFERENCE_PROFILE_H

#ifdef ZZT_ENABLE_INFERENCE_PROFILING
#include <chrono>
#include <cstdint>
#include "zzt_qrcode/qrcode.h"

// Private to matching instrumented builds of the library and benchmark.
extern "C" {
typedef struct zzt_qrcode_inference_profile_t {
    uint32_t struct_size;
    uint32_t reserved;
    uint64_t prep_ns;
    uint64_t ssd_resize_ns;
    uint64_t ssd_infer_ns;
    uint64_t ssd_postprocess_ns;
    uint64_t crop_ns;
    uint64_t scale_ns;
    uint64_t sr_prepare_ns;
    uint64_t sr_infer_ns;
    uint64_t sr_output_ns;
    uint64_t zxing_ns;
    uint64_t result_ns;
    uint64_t total_ns;
    int32_t ssd_input_width;
    int32_t ssd_input_height;
    uint32_t ssd_candidate_count;
    uint32_t scale_attempts;
    uint32_t sr_calls;
    uint32_t zxing_calls;
    uint32_t binarizer_attempts;
    uint32_t decoded_count;
    uint64_t crop_pixels;
    uint64_t sr_input_pixels;
} zzt_qrcode_inference_profile_t;

typedef struct zzt_qrcode_inference_profile_token_t {
    zzt_qrcode_inference_profile_t* prev_armed;
    zzt_qrcode_inference_profile_t* prev_active;
} zzt_qrcode_inference_profile_token_t;

ZZT_QRCODE_API zzt_qrcode_inference_profile_token_t
zzt_qrcode_internal_profile_push(zzt_qrcode_inference_profile_t* target) noexcept;
ZZT_QRCODE_API void zzt_qrcode_internal_profile_pop(zzt_qrcode_inference_profile_token_t token) noexcept;
}

namespace zzt::qrcode::profile {
using Profile = zzt_qrcode_inference_profile_t;
using Clock = std::chrono::steady_clock;

inline double ns_to_ms(uint64_t ns) noexcept { return ns / 1000000.0; }
inline uint64_t sum_stage_ns(const Profile& p) noexcept {
    return p.prep_ns + p.ssd_resize_ns + p.ssd_infer_ns + p.ssd_postprocess_ns + p.crop_ns +
           p.scale_ns + p.sr_prepare_ns + p.sr_infer_ns + p.sr_output_ns + p.zxing_ns + p.result_ns;
}

class CaptureScope {
    zzt_qrcode_inference_profile_token_t saved_;
public:
    explicit CaptureScope(Profile* target) noexcept : saved_(zzt_qrcode_internal_profile_push(target)) {}
    ~CaptureScope() { zzt_qrcode_internal_profile_pop(saved_); }
    CaptureScope(const CaptureScope&) = delete;
    CaptureScope& operator=(const CaptureScope&) = delete;
};

Profile* active_profile() noexcept;

class CallGuard {
    Profile* prev_active_;
    Profile* claimed_;
    Clock::time_point start_;
public:
    CallGuard() noexcept;
    ~CallGuard();
    CallGuard(const CallGuard&) = delete;
    CallGuard& operator=(const CallGuard&) = delete;
};

inline uint64_t elapsed_ns(Clock::time_point start) noexcept {
    return std::chrono::duration_cast<std::chrono::nanoseconds>(Clock::now() - start).count();
}

class StageTimer {
    uint64_t* counter_ = nullptr;
    Clock::time_point start_;
public:
    explicit StageTimer(uint64_t Profile::*field) noexcept {
        if (auto* p = active_profile()) {
            counter_ = &(p->*field);
            start_ = Clock::now();
        }
    }
    ~StageTimer() { if (counter_) *counter_ += elapsed_ns(start_); }
    StageTimer(const StageTimer&) = delete;
    StageTimer& operator=(const StageTimer&) = delete;
};
}  // namespace zzt::qrcode::profile

#define ZZT_PROFILE_CALL_GUARD() ::zzt::qrcode::profile::CallGuard profile_call_guard
#define ZZT_PROFILE_STAGE(field) ::zzt::qrcode::profile::StageTimer profile_stage_##field(&zzt_qrcode_inference_profile_t::field)
#define ZZT_PROFILE_INC(field) ZZT_PROFILE_ADD(field, 1)
#define ZZT_PROFILE_ADD(field, delta) \
    do { if (auto* p_ = ::zzt::qrcode::profile::active_profile()) p_->field += (delta); } while (false)
#define ZZT_PROFILE_SET(field, value) \
    do { if (auto* p_ = ::zzt::qrcode::profile::active_profile()) p_->field = (value); } while (false)
#else
#define ZZT_PROFILE_CALL_GUARD() ((void)0)
#define ZZT_PROFILE_STAGE(field) ((void)0)
#define ZZT_PROFILE_INC(field) ((void)0)
#define ZZT_PROFILE_ADD(field, delta) ((void)0)
#define ZZT_PROFILE_SET(field, value) ((void)0)
#endif
#endif
