/* Windows (MinGW) only: the first use of a PTHREAD_RWLOCK_INITIALIZER lock is made safe when two threads race to it.
 *
 * BoringSSL takes winpthreads' rwlocks under MinGW (crypto/internal.h: OPENSSL_PTHREADS when __MINGW32__) and
 * abort()s when a lock call fails (crypto/thread_pthread.c). Its global locks start as PTHREAD_RWLOCK_INITIALIZER,
 * which winpthreads up to and including 14.0.0 builds lazily and without care for a second thread: the first
 * caller writes NULL into the lock and then allocates it, while a second caller that reads the NULL, or reaches
 * the initializer after the first finished, gets EINVAL (winpthreads rwlock.c, rwl_ref and rwlock_static_init;
 * fixed upstream in mingw-w64 fcc67d0d78, in no release yet). Two TLS handshakes that free their first
 * X509_STORE_CTX together hit exactly that, and the process ends in abort() with exit code 3.
 *
 * The link wraps every winpthreads call that would build such a lock (-Wl,--wrap=..., in build-linux.yaml), and
 * these wrappers build it first: on a local, under a lock that needs no initialization of its own, and publish
 * it with one atomic store, so no thread ever sees a half-built lock and winpthreads' own lazy path never runs.
 * Forgetting a --wrap fails the link, as the __real_ symbol it names is then undefined.
 * Red test: test/win_rwlock_selftest.c. */
#ifdef _WIN32
#include <pthread.h>
#include <time.h>
#include <windows.h>

int __real_pthread_rwlock_rdlock(pthread_rwlock_t *lock);
int __real_pthread_rwlock_wrlock(pthread_rwlock_t *lock);
int __real_pthread_rwlock_tryrdlock(pthread_rwlock_t *lock);
int __real_pthread_rwlock_trywrlock(pthread_rwlock_t *lock);
int __real_pthread_rwlock_timedrdlock(pthread_rwlock_t *lock, const struct timespec *until);
int __real_pthread_rwlock_timedwrlock(pthread_rwlock_t *lock, const struct timespec *until);

static SRWLOCK qj_rwlock_first_use = SRWLOCK_INIT;

/* 0 once [lock] is a built lock; otherwise the error building it returned. */
static int qj_rwlock_built(pthread_rwlock_t *lock) {
    if (lock == NULL) return 0; /* winpthreads reports it */
    if (InterlockedCompareExchangePointer((PVOID volatile *)lock, NULL, NULL) != (PVOID)PTHREAD_RWLOCK_INITIALIZER) {
        return 0;
    }
    int result = 0;
    AcquireSRWLockExclusive(&qj_rwlock_first_use);
    if (*(PVOID volatile *)lock == (PVOID)PTHREAD_RWLOCK_INITIALIZER) {
        pthread_rwlock_t built;
        result = pthread_rwlock_init(&built, NULL);
        if (result == 0) InterlockedExchangePointer((PVOID volatile *)lock, (PVOID)built);
    }
    ReleaseSRWLockExclusive(&qj_rwlock_first_use);
    return result;
}

int __wrap_pthread_rwlock_rdlock(pthread_rwlock_t *lock) {
    int built = qj_rwlock_built(lock);
    return built != 0 ? built : __real_pthread_rwlock_rdlock(lock);
}

int __wrap_pthread_rwlock_wrlock(pthread_rwlock_t *lock) {
    int built = qj_rwlock_built(lock);
    return built != 0 ? built : __real_pthread_rwlock_wrlock(lock);
}

int __wrap_pthread_rwlock_tryrdlock(pthread_rwlock_t *lock) {
    int built = qj_rwlock_built(lock);
    return built != 0 ? built : __real_pthread_rwlock_tryrdlock(lock);
}

int __wrap_pthread_rwlock_trywrlock(pthread_rwlock_t *lock) {
    int built = qj_rwlock_built(lock);
    return built != 0 ? built : __real_pthread_rwlock_trywrlock(lock);
}

int __wrap_pthread_rwlock_timedrdlock(pthread_rwlock_t *lock, const struct timespec *until) {
    int built = qj_rwlock_built(lock);
    return built != 0 ? built : __real_pthread_rwlock_timedrdlock(lock, until);
}

int __wrap_pthread_rwlock_timedwrlock(pthread_rwlock_t *lock, const struct timespec *until) {
    int built = qj_rwlock_built(lock);
    return built != 0 ? built : __real_pthread_rwlock_timedwrlock(lock, until);
}
#endif
