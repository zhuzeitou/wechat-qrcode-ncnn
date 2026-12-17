#include "inference_profile.h"

namespace {
struct ThreadProfileState {
    zzt_qrcode_inference_profile_t* armed;
    zzt_qrcode_inference_profile_t* active;
    uint8_t last_scale_mode;
};
thread_local ThreadProfileState g_profile_state{};
}

zzt_qrcode_inference_profile_token_t zzt_qrcode_internal_profile_push(zzt_qrcode_inference_profile_t* target) noexcept {
    const zzt_qrcode_inference_profile_token_t saved{g_profile_state.armed, g_profile_state.active};
    g_profile_state.armed = target;
    g_profile_state.active = nullptr;
    return saved;
}

void zzt_qrcode_internal_profile_pop(zzt_qrcode_inference_profile_token_t token) noexcept {
    g_profile_state.armed = token.prev_armed;
    g_profile_state.active = token.prev_active;
}

namespace zzt::qrcode::profile {
Profile* active_profile() noexcept { return g_profile_state.active; }

void set_last_scale_mode(uint8_t mode) noexcept { g_profile_state.last_scale_mode = mode; }
uint8_t last_scale_mode() noexcept { return g_profile_state.last_scale_mode; }

CallGuard::CallGuard() noexcept
    : prev_active_(g_profile_state.active), claimed_(g_profile_state.armed),
      prev_scale_mode_(g_profile_state.last_scale_mode) {
    // Consume the request so an uninstrumented decode from a log callback
    // cannot write to its caller's profile. Sequential calls reuse the slot.
    g_profile_state.armed = nullptr;
    g_profile_state.active = claimed_;
    g_profile_state.last_scale_mode = 0;
    if (claimed_) {
        *claimed_ = {};
        claimed_->struct_size = sizeof(*claimed_);
        start_ = Clock::now();
    }
}

CallGuard::~CallGuard() {
    if (claimed_) claimed_->total_ns = elapsed_ns(start_);
    g_profile_state.armed = claimed_;
    g_profile_state.active = prev_active_;
    g_profile_state.last_scale_mode = prev_scale_mode_;
}
}  // namespace zzt::qrcode::profile
