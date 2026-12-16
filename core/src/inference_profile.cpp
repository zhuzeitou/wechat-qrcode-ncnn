#include "inference_profile.h"

namespace {
struct ThreadProfileState {
    zzt_qrcode_inference_profile_t* armed;
    zzt_qrcode_inference_profile_t* active;
};
thread_local ThreadProfileState g_profile_state{};
}

zzt_qrcode_inference_profile_token_t zzt_qrcode_internal_profile_push(zzt_qrcode_inference_profile_t* target) noexcept {
    const zzt_qrcode_inference_profile_token_t saved{g_profile_state.armed, g_profile_state.active};
    g_profile_state = {target, nullptr};
    return saved;
}

void zzt_qrcode_internal_profile_pop(zzt_qrcode_inference_profile_token_t token) noexcept {
    g_profile_state = {token.prev_armed, token.prev_active};
}

namespace zzt::qrcode::profile {
Profile* active_profile() noexcept { return g_profile_state.active; }

CallGuard::CallGuard() noexcept : prev_active_(g_profile_state.active), claimed_(g_profile_state.armed) {
    // Consume the request so an uninstrumented decode from a log callback
    // cannot write to its caller's profile. Sequential calls reuse the slot.
    g_profile_state = {nullptr, claimed_};
    if (claimed_) {
        *claimed_ = {};
        claimed_->struct_size = sizeof(*claimed_);
        start_ = Clock::now();
    }
}

CallGuard::~CallGuard() {
    if (claimed_) claimed_->total_ns = elapsed_ns(start_);
    g_profile_state = {claimed_, prev_active_};
}
}  // namespace zzt::qrcode::profile
