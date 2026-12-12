/*
 * JNI entry points of qnet for com.ditchoom.quic.quiche.JniNetShim (JDK 17-21 and Android). Each forwards its
 * integers unchanged; the FFM binding calls the qn_* functions themselves. This file is the whole of
 * libditchoom_qnet's JNI side: the library links no quiche and no BoringSSL, and has no Windows build.
 */

/* qnet needs glibc's sendmmsg/recvmmsg declarations, which only _GNU_SOURCE exposes, before any system header. */
#if defined(__linux__) && !defined(_GNU_SOURCE)
#define _GNU_SOURCE
#endif
#include <jni.h>
#ifndef _WIN32
#include "qnet.c"

#define QN_JNI(name) Java_com_ditchoom_quic_quiche_JniNetShim_ ## name

JNIEXPORT jlong JNICALL QN_JNI(nPollerOpen)(JNIEnv *env, jclass cls, jint capacity) {
    return (jlong)qn_poller_open(capacity);
}

JNIEXPORT jint JNICALL QN_JNI(nPollerAdd)(JNIEnv *env, jclass cls, jlong poller, jint fd, jint token) {
    return qn_poller_add(poller, fd, token);
}

JNIEXPORT jint JNICALL QN_JNI(nPollerModify)(JNIEnv *env, jclass cls, jlong poller, jint fd, jint token,
                                              jint writable) {
    return qn_poller_modify(poller, fd, token, writable);
}

JNIEXPORT jint JNICALL QN_JNI(nPollerRemove)(JNIEnv *env, jclass cls, jlong poller, jint fd) {
    return qn_poller_remove(poller, fd);
}

JNIEXPORT jint JNICALL QN_JNI(nPollerWait)(JNIEnv *env, jclass cls, jlong poller, jint mode, jlong nanos) {
    return qn_poller_wait(poller, mode, nanos);
}

JNIEXPORT jint JNICALL QN_JNI(nPollerReadyAt)(JNIEnv *env, jclass cls, jlong poller, jint index) {
    return qn_poller_ready_at(poller, index);
}

JNIEXPORT jint JNICALL QN_JNI(nPollerWake)(JNIEnv *env, jclass cls, jlong poller) { return qn_poller_wake(poller); }

JNIEXPORT void JNICALL QN_JNI(nPollerClose)(JNIEnv *env, jclass cls, jlong poller) { qn_poller_close(poller); }

JNIEXPORT jint JNICALL QN_JNI(nSpecLayout)(JNIEnv *env, jclass cls) { return qn_spec_layout(); }

JNIEXPORT jint JNICALL QN_JNI(nUdpOpenSocket)(JNIEnv *env, jclass cls, jlong spec) { return qn_udp_open_socket(spec); }

JNIEXPORT jint JNICALL QN_JNI(nUdpCapabilities)(JNIEnv *env, jclass cls, jint fd) { return qn_udp_capabilities(fd); }

JNIEXPORT jint JNICALL QN_JNI(nUdpSetGro)(JNIEnv *env, jclass cls, jint fd) { return qn_udp_set_gro(fd); }

JNIEXPORT jint JNICALL QN_JNI(nUdpSetDontFragment)(JNIEnv *env, jclass cls, jint fd, jint family) {
    return qn_udp_set_dont_fragment(fd, family);
}

JNIEXPORT jlong JNICALL QN_JNI(nUdpSend)(JNIEnv *env, jclass cls, jint fd, jint family, jint mode, jlong base,
                                          jint stride, jlong records, jint count, jint segments) {
    return qn_udp_send(fd, family, mode, base, stride, records, count, segments);
}

JNIEXPORT jlong JNICALL QN_JNI(nUdpRecv)(JNIEnv *env, jclass cls, jint fd, jint mode, jlong records, jint count,
                                          jint size) {
    return qn_udp_recv(fd, mode, records, count, size);
}

JNIEXPORT jlong JNICALL QN_JNI(nUdpRecvCoalesced)(JNIEnv *env, jclass cls, jint fd, jlong records, jint count, jint size) {
    return qn_udp_recv_coalesced(fd, records, count, size);
}

JNIEXPORT jint JNICALL QN_JNI(nUdpError)(JNIEnv *env, jclass cls, jint fd) { return qn_udp_error(fd); }

JNIEXPORT jint JNICALL QN_JNI(nFdBudget)(JNIEnv *env, jclass cls) { return qn_fd_budget(); }

JNIEXPORT jint JNICALL QN_JNI(nHostHas)(JNIEnv *env, jclass cls, jlong record) { return qn_host_has(record); }

JNIEXPORT jint JNICALL QN_JNI(nClose)(JNIEnv *env, jclass cls, jint fd) { return qn_close(fd); }
#endif
