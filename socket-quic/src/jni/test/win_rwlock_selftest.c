/*
 * Red test for qj_win_rwlock.c: a second thread's first use of a PTHREAD_RWLOCK_INITIALIZER lock, made while the
 * first thread is still building it, must lock it, not fail. Built for Windows with MinGW and statically linked
 * winpthreads, the way quiche_jni.dll is (.github/scripts/win-rwlock-selftest.sh builds and runs both variants):
 *   wrapped  -DQJ_RWLOCK_WRAPPED + the DLL's --wrap flags: exits 0
 *   control  winpthreads as shipped: exits 1, the second thread having got EINVAL
 * The interleaving is forced, not hoped for: the build also wraps pthread_mutex_init, which winpthreads'
 * pthread_rwlock_init calls after it has written NULL into the lock and before it publishes the built one. There
 * the first thread lets the second make its first use and waits for it to return or to wait.
 */
#include <errno.h>
#include <pthread.h>
#include <stdio.h>
#include <windows.h>

#ifdef QJ_RWLOCK_WRAPPED
#include "../qj_win_rwlock.c"
#endif

/* How long the builder waits for the second thread to return before taking it to be waiting: the control's
 * second thread returns at once without blocking, so this bounds only the wrapped run's pause. */
#define SECOND_USE_WAIT_MS 10000

static pthread_rwlock_t shared = PTHREAD_RWLOCK_INITIALIZER;
static HANDLE builder_inside;
static HANDLE second_returned;
static DWORD builder_thread;
static volatile LONG gate_armed;
static volatile LONG second_result = -1;
static volatile LONG second_returned_while_building = 0;

int __real_pthread_mutex_init(pthread_mutex_t *mutex, const pthread_mutexattr_t *attr);

int __wrap_pthread_mutex_init(pthread_mutex_t *mutex, const pthread_mutexattr_t *attr) {
    if (GetCurrentThreadId() == builder_thread && InterlockedExchange(&gate_armed, 0)) {
        SetEvent(builder_inside);
        if (WaitForSingleObject(second_returned, SECOND_USE_WAIT_MS) == WAIT_OBJECT_0) {
            second_returned_while_building = 1;
        }
    }
    return __real_pthread_mutex_init(mutex, attr);
}

static DWORD WINAPI second_use(LPVOID unused) {
    (void)unused;
    WaitForSingleObject(builder_inside, INFINITE);
    int result = pthread_rwlock_rdlock(&shared);
    if (result == 0) pthread_rwlock_unlock(&shared);
    InterlockedExchange(&second_result, result);
    SetEvent(second_returned);
    return 0;
}

int main(void) {
    builder_inside = CreateEventA(NULL, TRUE, FALSE, NULL);
    second_returned = CreateEventA(NULL, TRUE, FALSE, NULL);
    builder_thread = GetCurrentThreadId();
    InterlockedExchange(&gate_armed, 1);
    HANDLE second = CreateThread(NULL, 0, second_use, NULL, 0, NULL);

    int first = pthread_rwlock_rdlock(&shared);
    if (first == 0) pthread_rwlock_unlock(&shared);
    WaitForSingleObject(second, INFINITE);

    int gated = gate_armed == 0;
    int failures = 0;
    if (!gated) {
        printf("FAIL: the first use never built the lock through pthread_mutex_init, so nothing was interleaved\n");
        failures++;
    }
    if (first != 0) {
        printf("FAIL: the first use of the lock returned %d\n", first);
        failures++;
    }
    if (second_result != 0) {
        printf("FAIL: the second thread's first use, made while the first was building the lock, returned %ld%s\n",
               (long)second_result, second_result == EINVAL ? " (EINVAL)" : "");
        failures++;
    }
    printf("%s: first use %d; second use %ld, %s\n", failures ? "RED" : "GREEN", first, (long)second_result,
           second_returned_while_building ? "returned while the lock was being built" : "waited until it was built");
    return failures ? 1 : 0;
}
