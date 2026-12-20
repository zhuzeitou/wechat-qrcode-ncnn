#include "ncnn_pool_allocator.h"

#include <cstdint>
#include <cstring>
#include <iostream>
#include <limits>
#include <stdexcept>
#include <string>
#include <future>
#include <vector>

namespace {
using zzt::qrcode::NcnnMemoryPool;

#define CHECK(expr) do { if (!(expr)) throw std::runtime_error( \
    std::string("line ") + std::to_string(__LINE__) + ": " #expr); } while (false)
size_t cost(size_t n) { return n + static_cast<size_t>(NCNN_MALLOC_OVERREAD); }
void fill(void *p, size_t n, unsigned char v) { std::memset(p, v, n); }
void expect_fill(const void *p, size_t n, unsigned char v) {
    const auto *b = static_cast<const unsigned char *>(p);
    for (size_t i = 0; i < n; ++i) CHECK(b[i] == v);
}

void test_default_and_edges() {
    CHECK(NcnnMemoryPool::kDefaultIdleBudgetBytes == 48u * 1024u * 1024u);
    NcnnMemoryPool pool; CHECK(pool.stats().max_idle_bytes == NcnnMemoryPool::kDefaultIdleBudgetBytes);
    auto *blob = pool.blob_allocator(); auto *ws = pool.workspace_allocator();
    CHECK(blob && ws && blob->fastMalloc(0) == nullptr && ws->fastMalloc(0) == nullptr);
    blob->fastFree(nullptr); ws->fastFree(nullptr);
    const size_t max = (std::numeric_limits<size_t>::max)();
    CHECK(blob->fastMalloc(max) == nullptr && ws->fastMalloc(max - 10) == nullptr);
    CHECK(pool.stats().active_blocks == 0 && pool.stats().idle_bytes == 0);
    NcnnMemoryPool zero(0); void *p = zero.blob_allocator()->fastMalloc(64); CHECK(p);
    zero.blob_allocator()->fastFree(p);
    auto s = zero.stats(); CHECK(s.idle_bytes == 0 && s.idle_blocks == 0 && s.active_blocks == 0);
    void *q = zero.blob_allocator()->fastMalloc(64); CHECK(zero.stats().cache_misses == s.cache_misses + 1);
    zero.blob_allocator()->fastFree(q);
}

void test_best_fit_fifo_and_capacity() {
    NcnnMemoryPool pool; auto *blob = pool.blob_allocator();
    void *p100 = blob->fastMalloc(100), *p300 = blob->fastMalloc(300), *p500 = blob->fastMalloc(500);
    CHECK(p100 && p300 && p500 && p100 != p300 && p100 != p500 && p300 != p500);
    fill(p100, 100, 0x11); fill(p300, 300, 0x33); fill(p500, 500, 0x55);
    blob->fastFree(p500); blob->fastFree(p300); blob->fastFree(p100);  // Return order 500, 300, 100.
    auto s = pool.stats();
    CHECK(s.idle_blocks == 3 && s.idle_blob_bytes == cost(100) + cost(300) + cost(500));
    void *q = blob->fastMalloc(200);
    CHECK(q == p300);  // Best fit, not first returned.
    CHECK(blob->fastMalloc(100) == p100 && blob->fastMalloc(500) == p500);
    s = pool.stats(); CHECK(s.cache_hits == 3 && s.cache_misses == 3 && s.active_blocks == 3);
    blob->fastFree(q); CHECK(pool.stats().idle_bytes == cost(300));  // Smaller reuse keeps 300 capacity.
    void *r = blob->fastMalloc(300); CHECK(r == p300);
    blob->fastFree(r); blob->fastFree(p100); blob->fastFree(p500); CHECK(pool.stats().active_blocks == 0);
    pool.clear();
    void *a = blob->fastMalloc(128), *b = blob->fastMalloc(128), *c = blob->fastMalloc(128); CHECK(a && b && c);
    blob->fastFree(a); blob->fastFree(b); blob->fastFree(c);
    CHECK(blob->fastMalloc(128) == a && blob->fastMalloc(128) == b && blob->fastMalloc(128) == c);  // FIFO tie-break.
    blob->fastFree(a); blob->fastFree(b); blob->fastFree(c);
}

void test_role_isolation() {
    NcnnMemoryPool pool; auto *blob = pool.blob_allocator(); auto *ws = pool.workspace_allocator();
    void *p = blob->fastMalloc(256); CHECK(p); fill(p, 256, 'B'); blob->fastFree(p);
    auto s = pool.stats(); CHECK(s.idle_blob_bytes == cost(256) && s.idle_workspace_bytes == 0);
    void *q = ws->fastMalloc(256); CHECK(q && q != p);  // p still idle-owned, cannot be reissued to ws.
    s = pool.stats(); CHECK(s.cache_hits == 0 && s.cache_misses == 2 && s.idle_blob_bytes == cost(256));
    fill(q, 256, 'W'); ws->fastFree(q); s = pool.stats();
    CHECK(s.idle_bytes == 2 * cost(256) && s.idle_blocks == 2);
    CHECK(blob->fastMalloc(256) == p && ws->fastMalloc(256) == q);
    blob->fastFree(p); ws->fastFree(q);
}

void test_cross_role_eviction(bool blob_first) {
    const size_t c = cost(100); NcnnMemoryPool pool(2 * c);
    auto *first = blob_first ? pool.blob_allocator() : pool.workspace_allocator();
    auto *second = blob_first ? pool.workspace_allocator() : pool.blob_allocator();
    void *a = first->fastMalloc(100), *b = second->fastMalloc(100), *d = second->fastMalloc(100);
    CHECK(a && b && d);
    first->fastFree(a);
    second->fastFree(b);
    second->fastFree(d);  // Returning d evicts a from the other role.
    auto s = pool.stats();
    CHECK(s.idle_bytes == 2 * c && s.idle_blocks == 2 && s.peak_idle_bytes <= 2 * c && s.evictions == 1);
    CHECK(s.idle_blob_bytes == (blob_first ? 0 : 2 * c));
    CHECK(s.idle_workspace_bytes == (blob_first ? 2 * c : 0));
    CHECK(second->fastMalloc(100) == b && second->fastMalloc(100) == d);
    void *e = first->fastMalloc(100);
    CHECK(e && pool.stats().cache_misses == 4);
    second->fastFree(d);
    second->fastFree(b);
    first->fastFree(e);
    CHECK(pool.stats().active_blocks == 0);
}

void test_oversized_and_clear() {
    const size_t c = cost(100); NcnnMemoryPool pool(2 * c); auto *blob = pool.blob_allocator();
    void *small = blob->fastMalloc(100); CHECK(small); blob->fastFree(small);
    void *big = blob->fastMalloc(4 * c); CHECK(big); fill(big, 4 * c, 0x77); blob->fastFree(big);
    auto s = pool.stats();
    CHECK(s.oversized_returns == 1 && s.evictions == 0 && s.idle_bytes == c && s.peak_idle_bytes <= 2 * c);
    CHECK(blob->fastMalloc(100) == small); blob->fastFree(small);  // Smaller cached block untouched.
    void *a = blob->fastMalloc(128), *b = blob->fastMalloc(128); CHECK(a && b);
    fill(a, 128, 'A'); fill(b, 128, 'B'); blob->fastFree(a); pool.clear();
    s = pool.stats(); CHECK(s.idle_bytes == 0 && s.idle_blocks == 0 && s.active_blocks == 1);
    expect_fill(b, 128, 'B'); blob->fastFree(b);  // Checked-out block survives clear(), then caches.
    CHECK(pool.stats().idle_bytes == cost(128) && blob->fastMalloc(128) == b);
    blob->fastFree(b); pool.clear(); CHECK(pool.stats().idle_bytes == 0);
}

void test_many_blocks() {
    constexpr int kN = 512; constexpr size_t kSize = 32;
    NcnnMemoryPool pool(static_cast<size_t>(kN) * cost(kSize)); auto *blob = pool.blob_allocator();
    std::vector<void *> ptrs; ptrs.reserve(kN);
    for (int i = 0; i < kN; ++i) {
        void *p = blob->fastMalloc(kSize); CHECK(p);
        for (void *prev : ptrs) CHECK(prev != p);
        fill(p, kSize, static_cast<unsigned char>(i)); ptrs.push_back(p);
    }
    for (int i = 0; i < kN; ++i) expect_fill(ptrs[i], kSize, static_cast<unsigned char>(i));
    for (void *p : ptrs) blob->fastFree(p);
    auto s = pool.stats();
    CHECK(s.idle_blocks == static_cast<size_t>(kN) && s.active_blocks == 0);
    CHECK(s.idle_bytes == static_cast<size_t>(kN) * cost(kSize) && s.peak_idle_bytes <= s.max_idle_bytes);
    for (int i = 0; i < kN; ++i) { void *p = blob->fastMalloc(kSize); CHECK(p == ptrs[i]); blob->fastFree(p); }
}

void test_concurrent_stress() {
    constexpr size_t budget = 12u * 1024u;
    NcnnMemoryPool pool(budget);
    std::future<void> workers[8];
    const size_t sizes[] = {64, 256, 1024, 4096, 8192};
    for (int t = 0; t < 8; ++t) {
        workers[t] = std::async(std::launch::async, [&, t] {
            for (int i = 0; i < 250; ++i) {
                auto *alloc = (t + i) % 2 ? pool.blob_allocator() : pool.workspace_allocator();
                const size_t size = sizes[(t * 3 + i) % 5];
                const auto v = static_cast<unsigned char>(t * 37 + i);
                void *p = alloc->fastMalloc(size);
                CHECK(p);
                fill(p, size, v);
                if (i % 37 == 0) pool.clear();
                expect_fill(p, size, v);
                alloc->fastFree(p);
            }
        });
    }
    for (auto &worker : workers) worker.get();
    auto s = pool.stats();
    CHECK(s.active_blocks == 0 && s.idle_bytes <= budget && s.peak_idle_bytes <= budget);
    CHECK(s.idle_blob_bytes + s.idle_workspace_bytes == s.idle_bytes);
}
}  // namespace
int main() try {
    test_default_and_edges();
    test_best_fit_fifo_and_capacity();
    test_role_isolation();
    test_cross_role_eviction(true);
    test_cross_role_eviction(false);
    test_oversized_and_clear();
    test_many_blocks();
    test_concurrent_stress();
    std::cout << "All ncnn memory pool tests passed.\n";
    return 0;
} catch (const std::exception &e) {
    std::cerr << "FAIL: " << e.what() << '\n';
    return 1;
}
