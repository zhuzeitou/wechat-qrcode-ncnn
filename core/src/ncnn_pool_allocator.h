#ifndef ZZT_QRCODE_NCNN_POOL_ALLOCATOR_H
#define ZZT_QRCODE_NCNN_POOL_ALLOCATOR_H

#include <cstddef>
#include <cstdint>
#include <mutex>
#include <vector>

#include "allocator.h"

namespace zzt::qrcode {

struct NcnnMemoryPoolStats {
    size_t max_idle_bytes;
    size_t idle_bytes = 0;
    size_t idle_blob_bytes = 0;
    size_t idle_workspace_bytes = 0;
    size_t peak_idle_bytes = 0;
    size_t active_blocks = 0;
    size_t idle_blocks = 0;
    uint64_t cache_hits = 0;
    uint64_t cache_misses = 0;
    uint64_t evictions = 0;
    uint64_t oversized_returns = 0;
};

// Both allocator views must outlive their tensors. Only idle storage counts
// against the shared budget; a live inference can always request more memory.
class NcnnMemoryPool {
public:
    static constexpr size_t kDefaultIdleBudgetBytes = 48u * 1024u * 1024u;
    explicit NcnnMemoryPool(size_t max_idle_bytes = kDefaultIdleBudgetBytes) noexcept
        : stats_{max_idle_bytes} {}
    ~NcnnMemoryPool() noexcept;
    NcnnMemoryPool(const NcnnMemoryPool&) = delete;
    NcnnMemoryPool& operator=(const NcnnMemoryPool&) = delete;

    ncnn::Allocator* blob_allocator() noexcept { return &blob_; }
    ncnn::Allocator* workspace_allocator() noexcept { return &workspace_; }
    NcnnMemoryPoolStats stats() const noexcept;
    void clear() noexcept;

private:
    enum Role : uint8_t { Blob, Workspace };
    class View final : public ncnn::Allocator {
    public:
        View(NcnnMemoryPool& pool, Role role) noexcept : pool_(pool), role_(role) {}
        void* fastMalloc(size_t size) noexcept override { return pool_.allocate(role_, size); }
        void fastFree(void* ptr) noexcept override { pool_.release(role_, ptr); }
    private:
        NcnnMemoryPool& pool_;
        Role role_;
    };

    using Index = uint32_t;
    static constexpr Index none = UINT32_MAX;
    struct Block {
        void* ptr;
        size_t cost;  // Original capacity plus ncnn's overread padding, even on smaller hits.
        Role role;
        Index prev = none;
        Index next = none;  // Also links recycled slots.
        uint64_t idle_seq = 0;
    };

    void* allocate(Role role, size_t size) noexcept;
    void release(Role role, void* ptr) noexcept;
    // Locked operations. Indices, not pointers, survive growth of blocks_.
    void reserve_for_miss(Role role, size_t cost);
    size_t active_slot(void* ptr) const noexcept;
    void erase_active(size_t slot) noexcept;
    void recycle(Index index) noexcept;
    void unlink_idle(Index index) noexcept;
    size_t& idle_bytes(Role role) noexcept {
        return role == Blob ? stats_.idle_blob_bytes : stats_.idle_workspace_bytes;
    }

    mutable std::mutex mutex_;
    NcnnMemoryPoolStats stats_;
    std::vector<Block> blocks_;
    std::vector<Index> active_table_;
    std::vector<Index> idle_by_role_[2];
    size_t cacheable_by_role_[2] = {};
    Index free_head_ = none;
    Index fifo_head_ = none;
    Index fifo_tail_ = none;
    uint64_t next_seq_ = 1;
    View blob_{*this, Blob};
    View workspace_{*this, Workspace};
};

}  // namespace zzt::qrcode
#endif
