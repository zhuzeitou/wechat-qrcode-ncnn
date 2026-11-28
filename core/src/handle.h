#ifndef ZZT_HANDLE_H
#define ZZT_HANDLE_H

#include <atomic>
#include <chrono>
#include <cstdint>
#include <limits>
#include <memory>
#include <mutex>
#include <shared_mutex>
#include <stdexcept>
#include <type_traits>
#include <unordered_map>
#include <utility>

namespace zzt::qrcode {
template <typename HandleT, typename = void>
struct HandleTraits {
    using key_t = std::uintptr_t;
    static_assert(std::is_pointer_v<HandleT> || std::is_integral_v<HandleT>,
                  "HandleT must be a pointer or integral type");
    static_assert(sizeof(HandleT) >= sizeof(key_t),
                  "HandleT must be at least as wide as std::uintptr_t");
    static key_t to_key(HandleT handle) { return static_cast<key_t>(handle); }
    static HandleT from_key(key_t handle) { return static_cast<HandleT>(handle); }
};

template <typename HandleT>
struct HandleTraits<HandleT, std::enable_if_t<std::is_pointer_v<HandleT>>> {
    using key_t = std::uintptr_t;
    static_assert(std::is_pointer_v<HandleT> || std::is_integral_v<HandleT>,
                  "HandleT must be a pointer or integral type");
    static_assert(sizeof(HandleT) >= sizeof(key_t),
                  "HandleT must be at least as wide as std::uintptr_t");
    static key_t to_key(HandleT handle) { return reinterpret_cast<key_t>(handle); }
    static HandleT from_key(key_t handle) { return reinterpret_cast<HandleT>(handle); }
};

template <typename T, typename HandleT = std::intptr_t>
class Handle {
public:
    using handle_t = HandleT;
    using traits = HandleTraits<handle_t>;
    using key_t = typename traits::key_t;

    template <typename... Args>
    static std::pair<handle_t, std::shared_ptr<T>> create_handle_with_ptr(Args&&... args) {
        auto ptr = std::make_shared<T>(std::forward<Args>(args)...);

        const key_t index = generate_handle();
        auto& reg = registry();
        std::unique_lock g(reg.mutex);
        auto [it, success] = reg.map.try_emplace(index, ptr);
        if (!success) {
            throw std::runtime_error("handle collision");
        }
        return {traits::from_key(index), std::move(ptr)};
    }

    template <typename... Args>
    static handle_t create_handle(Args&&... args) {
        auto ptr = std::make_shared<T>(std::forward<Args>(args)...);

        const key_t index = generate_handle();
        auto& reg = registry();
        std::unique_lock g(reg.mutex);
        auto [it, success] = reg.map.try_emplace(index, std::move(ptr));
        if (!success) {
            throw std::runtime_error("handle collision");
        }
        return traits::from_key(index);
    }

    static std::shared_ptr<T> take_handle(handle_t handle) {
        const auto key = traits::to_key(handle);
        if (key == 0) {
            return nullptr;
        }
        std::shared_ptr<T> released;
        auto& reg = registry();
        {
            std::unique_lock g(reg.mutex);
            auto it = reg.map.find(key);
            if (it == reg.map.end()) {
                return nullptr;
            }
            released = std::move(it->second);
            reg.map.erase(it);
        }
        return released;
    }

    static bool release_handle(handle_t handle) {
        return take_handle(handle) != nullptr;
    }

    static std::shared_ptr<T> get(handle_t handle) {
        const auto key = traits::to_key(handle);
        if (key == 0) {
            return nullptr;
        }
        auto& reg = registry();
        std::shared_lock g(reg.mutex);
        const auto iter = reg.map.find(key);
        if (iter == reg.map.end()) {
            return nullptr;
        }
        return iter->second;
    }

private:
    static key_t generate_handle() {
        static std::atomic<key_t> counter{0};
        static const key_t seed = []() -> key_t {
            auto now = std::chrono::steady_clock::now().time_since_epoch();
            auto count = std::chrono::duration_cast<std::chrono::nanoseconds>(now).count();
            return static_cast<key_t>(count);
        }();

        key_t current = counter.load(std::memory_order_relaxed);
        for (;;) {
            if (current == std::numeric_limits<key_t>::max()) {
                throw std::overflow_error("handle ID exhausted");
            }
            if (!counter.compare_exchange_weak(current, current + 1, std::memory_order_relaxed)) {
                continue;
            }
            key_t x = current + 1;
            // SplitMix-style bijective permutation
            if constexpr (sizeof(key_t) == 8) {
                x = (x ^ (x >> 30)) * static_cast<key_t>(0xbf58476d1ce4e5b9ULL);
                x = (x ^ (x >> 27)) * static_cast<key_t>(0x94d049bb133111ebULL);
                x = x ^ (x >> 31);
            } else {
                x = (x ^ (x >> 16)) * static_cast<key_t>(0x85ebca6bUL);
                x = (x ^ (x >> 13)) * static_cast<key_t>(0xc2b2ae35UL);
                x = x ^ (x >> 16);
            }
            key_t handle = x ^ seed;
            if (handle != 0) return handle;
        }
    }

    struct Registry {
        std::shared_mutex mutex;
        std::unordered_map<key_t, std::shared_ptr<T>> map;
    };

    static Registry& registry() {
        static auto* instance = new Registry();
        return *instance;
    }
};
}  // namespace zzt::qrcode

#endif  // ZZT_HANDLE_H
