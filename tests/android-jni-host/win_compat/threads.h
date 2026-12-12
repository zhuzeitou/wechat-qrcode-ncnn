#pragma once
// Older MSVC releases do not ship C11 threads.h. Only used by the host test.
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#define thread_local __declspec(thread)
typedef CRITICAL_SECTION mtx_t;
typedef CONDITION_VARIABLE cnd_t;
enum { thrd_success = 0, mtx_plain = 0 };
static inline int mtx_init(mtx_t *m, int type) {
    (void) type;
    InitializeCriticalSection(m);
    return thrd_success;
}
static inline void mtx_lock(mtx_t *m) { EnterCriticalSection(m); }
static inline void mtx_unlock(mtx_t *m) { LeaveCriticalSection(m); }
static inline void mtx_destroy(mtx_t *m) { DeleteCriticalSection(m); }
static inline int cnd_init(cnd_t *c) { InitializeConditionVariable(c); return thrd_success; }
static inline void cnd_wait(cnd_t *c, mtx_t *m) { SleepConditionVariableCS(c, m, INFINITE); }
static inline void cnd_broadcast(cnd_t *c) { WakeAllConditionVariable(c); }
// Windows condition variables require no explicit teardown.
static inline void cnd_destroy(cnd_t *c) { (void) c; }
