#include "ncnn_pool_allocator.h"

#include <algorithm>
#include <cassert>
#include <cstring>
#include <new>
#include <stdexcept>
#include <tuple>

namespace zzt::qrcode {
namespace {

// Mix away the common alignment bits before masking into a power-of-two table.
size_t pointer_hash(void* ptr) noexcept {
    uintptr_t x = reinterpret_cast<uintptr_t>(ptr);
    if constexpr (sizeof(x) == 8) {
        x = (x ^ (x >> 30)) * static_cast<uintptr_t>(0xbf58476d1ce4e5b9ULL);
        x = (x ^ (x >> 27)) * static_cast<uintptr_t>(0x94d049bb133111ebULL);
        return x ^ (x >> 31);
    } else {
        x = (x ^ (x >> 16)) * 0x85ebca6bu;
        x = (x ^ (x >> 13)) * 0xc2b2ae35u;
        return x ^ (x >> 16);
    }
}

// Only retired blocks enter this list. Even the smallest allocation has
// enough padding to store the link, so returning a tensor never allocates.
struct DeferredFrees {
    void* head = nullptr;
    void push(void* ptr) noexcept {
        static_assert(sizeof(head) <= NCNN_MALLOC_OVERREAD);
        std::memcpy(ptr, &head, sizeof(head));
        head = ptr;
    }
    ~DeferredFrees() {
        while (head) {
            void* ptr = head;
            std::memcpy(&head, ptr, sizeof(head));
            ncnn::fastFree(ptr);
        }
    }
};

}  // namespace

NcnnMemoryPool::~NcnnMemoryPool() noexcept {
    assert(stats_.active_blocks == 0);
    clear();
}

NcnnMemoryPoolStats NcnnMemoryPool::stats() const noexcept {
    std::lock_guard<std::mutex> lock(mutex_);
    return stats_;
}

void NcnnMemoryPool::clear() noexcept {
    DeferredFrees retired;
    std::lock_guard<std::mutex> lock(mutex_);
    for (auto& idle : idle_by_role_) {
        for (Index i : idle) {
            retired.push(blocks_[i].ptr);
            recycle(i);
        }
        idle.clear();
    }
    fifo_head_ = fifo_tail_ = none;
    stats_.idle_blocks = stats_.idle_bytes = 0;
    stats_.idle_blob_bytes = stats_.idle_workspace_bytes = 0;
}

size_t NcnnMemoryPool::active_slot(void* ptr) const noexcept {
    const size_t mask = active_table_.size() - 1;
    size_t slot = pointer_hash(ptr) & mask;
    while (active_table_[slot] != none && blocks_[active_table_[slot]].ptr != ptr)
        slot = (slot + 1) & mask;
    return slot;
}

void NcnnMemoryPool::erase_active(size_t hole) noexcept {
    // Close a probe chain only when the hole lies between the entry's
    // home and its current slot, including chains that wrap past zero.
    const size_t mask = active_table_.size() - 1;
    for (size_t pos = (hole + 1) & mask; active_table_[pos] != none; pos = (pos + 1) & mask) {
        const Index i = active_table_[pos];
        const size_t home = pointer_hash(blocks_[i].ptr) & mask;
        if (((hole - home) & mask) < ((pos - home) & mask)) {
            active_table_[hole] = i;
            hole = pos;
        }
    }
    active_table_[hole] = none;
    --stats_.active_blocks;
}

void NcnnMemoryPool::reserve_for_miss(Role role, size_t cost) {
    // Every tracked block might be checked out at once. Reserve for that
    // case and for all cacheable blocks returning, not just today's split.
    const size_t tracked = stats_.active_blocks + stats_.idle_blocks;
    if (tracked >= none) throw std::bad_alloc();
    const size_t capacity = active_table_.size();
    if (tracked + 1 > capacity / 3 * 2) {
        if (capacity > active_table_.max_size() / 2) throw std::bad_alloc();
        std::vector<Index> old(capacity ? capacity * 2 : 32, none);
        active_table_.swap(old);
        for (Index i : old) {
            if (i != none) active_table_[active_slot(blocks_[i].ptr)] = i;
        }
    }
    auto& idle = idle_by_role_[role];
    if (cost <= stats_.max_idle_bytes && cacheable_by_role_[role] == idle.capacity()) {
        if (idle.capacity() > idle.max_size() / 2) throw std::bad_alloc();
        idle.reserve(idle.capacity() ? idle.capacity() * 2 : 16);
    }
    if (free_head_ == none) {
        blocks_.push_back(Block{});
        free_head_ = static_cast<Index>(blocks_.size() - 1);
    }
}

void NcnnMemoryPool::recycle(Index i) noexcept {
    Block& block = blocks_[i];
    if (block.cost <= stats_.max_idle_bytes) --cacheable_by_role_[block.role];
    block.ptr = nullptr;
    block.next = free_head_;
    free_head_ = i;
}

void NcnnMemoryPool::unlink_idle(Index i) noexcept {
    const Block& block = blocks_[i];
    if (block.prev == none) fifo_head_ = block.next;
    else blocks_[block.prev].next = block.next;
    if (block.next == none) fifo_tail_ = block.prev;
    else blocks_[block.next].prev = block.prev;
    --stats_.idle_blocks;
    stats_.idle_bytes -= block.cost;
    idle_bytes(block.role) -= block.cost;
}

void* NcnnMemoryPool::allocate(Role role, size_t size) noexcept {
    if (!size || size > SIZE_MAX - NCNN_MALLOC_OVERREAD) return nullptr;
    const size_t cost = size + NCNN_MALLOC_OVERREAD;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        auto& idle = idle_by_role_[role];
        const auto it = std::lower_bound(idle.begin(), idle.end(), cost,
            [this](Index i, size_t bytes) { return blocks_[i].cost < bytes; });
        if (it != idle.end()) {
            const Index i = *it;
            idle.erase(it);
            unlink_idle(i);
            void* ptr = blocks_[i].ptr;
            active_table_[active_slot(ptr)] = i;
            ++stats_.active_blocks;
            ++stats_.cache_hits;
            return ptr;
        }
        ++stats_.cache_misses;
    }

    void* ptr = ncnn::fastMalloc(size);
    if (!ptr) return nullptr;
    try {
        std::lock_guard<std::mutex> lock(mutex_);
        reserve_for_miss(role, cost);
        const Index i = free_head_;
        free_head_ = blocks_[i].next;
        blocks_[i] = Block{ptr, cost, role};
        if (cost <= stats_.max_idle_bytes) ++cacheable_by_role_[role];
        active_table_[active_slot(ptr)] = i;
        ++stats_.active_blocks;
        return ptr;
    } catch (const std::bad_alloc&) {
        ncnn::fastFree(ptr);
        return nullptr;
    } catch (const std::length_error&) {
        ncnn::fastFree(ptr);
        return nullptr;
    }
}

void NcnnMemoryPool::release([[maybe_unused]] Role role, void* ptr) noexcept {
    if (!ptr) return;
    DeferredFrees retired;  // Destroy after unlocking, including on early return.
    std::lock_guard<std::mutex> lock(mutex_);
    const size_t slot = active_table_.empty() ? 0 : active_slot(ptr);
    if (active_table_.empty() || active_table_[slot] == none) {
        assert(false && "return of an inactive ncnn buffer");
        for (const auto& block : blocks_) {
            if (block.ptr == ptr) return;
        }
        retired.push(ptr);
        return;
    }
    const Index i = active_table_[slot];
    Block& block = blocks_[i];
    assert(block.role == role);
    erase_active(slot);
    if (block.cost > stats_.max_idle_bytes) {
        ++stats_.oversized_returns;
        recycle(i);
        retired.push(ptr);
        return;
    }

    while (stats_.idle_bytes > stats_.max_idle_bytes - block.cost) {
        const Index oldest = fifo_head_;
        const Block& victim = blocks_[oldest];
        auto& idle = idle_by_role_[victim.role];
        const auto it = std::lower_bound(idle.begin(), idle.end(), victim, [this](Index j, const Block& b) {
            return std::tie(blocks_[j].cost, blocks_[j].idle_seq) < std::tie(b.cost, b.idle_seq);
        });
        assert(it != idle.end() && *it == oldest);
        idle.erase(it);
        unlink_idle(oldest);
        retired.push(victim.ptr);
        recycle(oldest);
        ++stats_.evictions;
    }

    // Newest in its size group, and newest in the cross-role FIFO.
    auto& idle = idle_by_role_[block.role];
    const auto pos = std::upper_bound(idle.begin(), idle.end(), block.cost,
        [this](size_t bytes, Index j) { return bytes < blocks_[j].cost; });
    idle.insert(pos, i);
    block.idle_seq = next_seq_++;
    block.prev = fifo_tail_;
    block.next = none;
    if (fifo_tail_ == none) fifo_head_ = i;
    else blocks_[fifo_tail_].next = i;
    fifo_tail_ = i;
    ++stats_.idle_blocks;
    stats_.idle_bytes += block.cost;
    idle_bytes(block.role) += block.cost;
    stats_.peak_idle_bytes = (std::max)(stats_.peak_idle_bytes, stats_.idle_bytes);
}

}  // namespace zzt::qrcode
