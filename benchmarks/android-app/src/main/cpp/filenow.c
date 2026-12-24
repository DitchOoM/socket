// preadv2 and pwritev2 with RWF_NOWAIT, for the measurement of FileActivity only: what the kernel answers, or the negative errno.
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <sys/syscall.h>
#include <sys/uio.h>
#include <unistd.h>

#define RWF_NOWAIT_FLAG 8

static jint answer(long got) { return got < 0 ? -errno : (jint)got; }

JNIEXPORT jint JNICALL Java_com_ditchoom_benchmark_app_FileNow_read(JNIEnv *env, jclass cls, jint fd, jlong into, jint count, jlong at) {
    struct iovec part = {(void *)into, (size_t)count};
    return answer(syscall(__NR_preadv2, fd, &part, 1L, (long)at, 0L, RWF_NOWAIT_FLAG));
}

// The same function under a second name: declared @FastNative on the Kotlin side.
JNIEXPORT jint JNICALL Java_com_ditchoom_benchmark_app_FileNow_readFast(JNIEnv *env, jclass cls, jint fd, jlong into, jint count, jlong at) {
    return Java_com_ditchoom_benchmark_app_FileNow_read(env, cls, fd, into, count, at);
}

JNIEXPORT jint JNICALL Java_com_ditchoom_benchmark_app_FileNow_write(JNIEnv *env, jclass cls, jint fd, jlong from, jint count, jlong at) {
    struct iovec part = {(void *)from, (size_t)count};
    return answer(syscall(__NR_pwritev2, fd, &part, 1L, (long)at, 0L, RWF_NOWAIT_FLAG));
}

JNIEXPORT jlong JNICALL Java_com_ditchoom_benchmark_app_FileNow_addressOf(JNIEnv *env, jclass cls, jobject buffer) {
    return (jlong)(*env)->GetDirectBufferAddress(env, buffer);
}

JNIEXPORT jint JNICALL Java_com_ditchoom_benchmark_app_FileNow_cpu(JNIEnv *env, jclass cls) {
    unsigned cpu = 0;
    syscall(__NR_getcpu, &cpu, 0L, 0L);
    return (jint)cpu;
}

// Puts the range out of the page cache, as far as the kernel does it: the file has to be on the drive.
JNIEXPORT jint JNICALL Java_com_ditchoom_benchmark_app_FileNow_evict(JNIEnv *env, jclass cls, jint fd, jlong at, jlong count) {
    fsync(fd);
    return posix_fadvise(fd, (off_t)at, (off_t)count, POSIX_FADV_DONTNEED);
}
