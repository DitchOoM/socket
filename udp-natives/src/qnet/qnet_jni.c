/*
 * JNI side of qnet for com.ditchoom.udp.natives.JniQnet (JDK 17-21 and Android). Each native forwards its integers
 * unchanged; the FFM binding calls the qn_* functions themselves. This file is the whole of libditchoom_qnet's JNI
 * side: the library links no quiche and no BoringSSL, and has no Windows build.
 *
 * Every native is bound by RegisterNatives in JNI_OnLoad, one entry at a time, and not by the short name the JVM would
 * look up at the first call. A name or a descriptor that disagrees with the Kotlin class then shows at load: the entry
 * is left unbound and named in the report JniQnet.loadReport() returns, which the loader turns into a typed refusal.
 * Short-name lookup would resolve a stale library's function without ever comparing the descriptor, and a changed
 * return type would hand back garbage.
 */

/* JNI_VERSION_1_6: the newest version Android accepts (GetEnv with a later one fails there and JNI_OnLoad returns JNI_ERR). */
/* qnet needs glibc's sendmmsg/recvmmsg declarations, which only _GNU_SOURCE exposes, before any system header. */
#if defined(__linux__) && !defined(_GNU_SOURCE)
#define _GNU_SOURCE
#endif
#include <jni.h>
#ifndef _WIN32
#include "qnet.c"

#define QN_JNI_CLASS "com/ditchoom/udp/natives/JniQnet"
#define QN_JNI(name) qnj_##name

/* The names of the natives the JVM refused to bind, comma separated, for loadReport. */
static char qnj_missing[512];

static jstring QN_JNI(loadReport)(JNIEnv *env, jclass cls) { return (*env)->NewStringUTF(env, qnj_missing); }

static jint QN_JNI(abiVersion)(JNIEnv *env, jclass cls) { return qn_abi_version(); }

static jlong QN_JNI(pollerOpen)(JNIEnv *env, jclass cls, jint capacity) { return (jlong)qn_poller_open(capacity); }

static jint QN_JNI(pollerAdd)(JNIEnv *env, jclass cls, jlong poller, jint fd, jint token) {
    return qn_poller_add(poller, fd, token);
}

static jint QN_JNI(pollerModify)(JNIEnv *env, jclass cls, jlong poller, jint fd, jint token, jint watch) {
    return qn_poller_modify(poller, fd, token, watch);
}

static jint QN_JNI(pollerRemove)(JNIEnv *env, jclass cls, jlong poller, jint fd) {
    return qn_poller_remove(poller, fd);
}

static jint QN_JNI(pollerWait)(JNIEnv *env, jclass cls, jlong poller, jint mode, jlong nanos) {
    return qn_poller_wait(poller, mode, nanos);
}

static jint QN_JNI(pollerReadyAt)(JNIEnv *env, jclass cls, jlong poller, jint index) {
    return qn_poller_ready_at(poller, index);
}

static jint QN_JNI(pollerWake)(JNIEnv *env, jclass cls, jlong poller) { return qn_poller_wake(poller); }

static void QN_JNI(pollerClose)(JNIEnv *env, jclass cls, jlong poller) { qn_poller_close(poller); }

static jint QN_JNI(specLayout)(JNIEnv *env, jclass cls) { return qn_spec_layout(); }

static jint QN_JNI(udpOpenSocket)(JNIEnv *env, jclass cls, jlong spec) { return qn_udp_open_socket(spec); }

static jint QN_JNI(udpCapabilities)(JNIEnv *env, jclass cls, jint fd) { return qn_udp_capabilities(fd); }

static jint QN_JNI(udpSetGro)(JNIEnv *env, jclass cls, jint fd) { return qn_udp_set_gro(fd); }

static jint QN_JNI(udpSetDontFragment)(JNIEnv *env, jclass cls, jint fd, jint family) {
    return qn_udp_set_dont_fragment(fd, family);
}

static jint QN_JNI(udpSetOption)(JNIEnv *env, jclass cls, jint fd, jint family, jint option, jint value) {
    return qn_udp_set_option(fd, family, option, value);
}

static jint QN_JNI(udpGroup)(JNIEnv *env, jclass cls, jint fd, jint change, jlong group, jlong source, jint via) {
    return qn_udp_group(fd, change, group, source, via);
}

/* The unbound java.nio.channels.DatagramChannel (sun.nio.ch.DatagramChannelImpl.fdVal) on one interface: 0, or a negated QN_E* code. */
static jint QN_JNI(channelOnInterface)(JNIEnv *env, jclass cls, jobject channel, jint index) {
#if defined(__ANDROID__)
    return -QN_EUNPINNABLE;
#else
    if (channel == NULL) return -QN_EUNPINNABLE;
    jclass c = (*env)->GetObjectClass(env, channel);
    jfieldID f = (*env)->GetFieldID(env, c, "fdVal", "I");
    (*env)->DeleteLocalRef(env, c);
    if (f == NULL) {
        (*env)->ExceptionClear(env);
        return -QN_EUNPINNABLE;
    }
    return qn_put_on_interface((*env)->GetIntField(env, channel, f), index) == 0 ? 0 : -qn_code(errno);
#endif
}

static jlong QN_JNI(udpSend)(JNIEnv *env, jclass cls, jint fd, jint family, jint mode, jlong base, jint stride,
                             jlong records, jint count, jint segments) {
    return qn_udp_send(fd, family, mode, base, stride, records, count, segments);
}

static jlong QN_JNI(udpRecv)(JNIEnv *env, jclass cls, jint fd, jint mode, jlong records, jint count, jint size) {
    return qn_udp_recv(fd, mode, records, count, size);
}

static jlong QN_JNI(udpRecvCoalesced)(JNIEnv *env, jclass cls, jint fd, jlong records, jint count, jint size) {
    return qn_udp_recv_coalesced(fd, records, count, size);
}

static jint QN_JNI(udpError)(JNIEnv *env, jclass cls, jint fd) { return qn_udp_error(fd); }

static jint QN_JNI(fdBudget)(JNIEnv *env, jclass cls) { return qn_fd_budget(); }

static jint QN_JNI(hostHas)(JNIEnv *env, jclass cls, jlong record) { return qn_host_has(record); }

static jint QN_JNI(interfaceMtus)(JNIEnv *env, jclass cls, jlong out, jint capacity) { return qn_interface_mtus(out, capacity); }

static jint QN_JNI(strerror)(JNIEnv *env, jclass cls, jint err, jlong out, jint capacity) { return qn_strerror(err, out, capacity); }

static jint QN_JNI(close)(JNIEnv *env, jclass cls, jint fd) { return qn_close(fd); }

#define QN_ENTRY(name, descriptor) {#name, descriptor, (void *)QN_JNI(name)}

/* loadReport first: it is the one entry the loader cannot do without. */
static const JNINativeMethod qnj_natives[] = {
    QN_ENTRY(loadReport, "()Ljava/lang/String;"),
    QN_ENTRY(abiVersion, "()I"),
    QN_ENTRY(pollerOpen, "(I)J"),
    QN_ENTRY(pollerAdd, "(JII)I"),
    QN_ENTRY(pollerModify, "(JIII)I"),
    QN_ENTRY(pollerRemove, "(JI)I"),
    QN_ENTRY(pollerWait, "(JIJ)I"),
    QN_ENTRY(pollerReadyAt, "(JI)I"),
    QN_ENTRY(pollerWake, "(J)I"),
    QN_ENTRY(pollerClose, "(J)V"),
    QN_ENTRY(specLayout, "()I"),
    QN_ENTRY(udpOpenSocket, "(J)I"),
    QN_ENTRY(udpCapabilities, "(I)I"),
    QN_ENTRY(udpSetGro, "(I)I"),
    QN_ENTRY(udpSetDontFragment, "(II)I"),
    QN_ENTRY(udpSetOption, "(IIII)I"),
    QN_ENTRY(udpGroup, "(IIJJI)I"),
    QN_ENTRY(channelOnInterface, "(Ljava/lang/Object;I)I"),
    QN_ENTRY(interfaceMtus, "(JI)I"),
    QN_ENTRY(udpSend, "(IIIJIJII)J"),
    QN_ENTRY(udpRecv, "(IIJII)J"),
    QN_ENTRY(udpRecvCoalesced, "(IJII)J"),
    QN_ENTRY(udpError, "(I)I"),
    QN_ENTRY(fdBudget, "()I"),
    QN_ENTRY(hostHas, "(J)I"),
    QN_ENTRY(close, "(I)I"),
    QN_ENTRY(strerror, "(IJI)I"),
};

#ifdef QN_JNI_TEST_FAULTS
/* Only the library the load-check tests build: QN_JNI_FAULT=name binds a native the Kotlin class does not declare,
 * QN_JNI_FAULT=signature binds close with the wrong descriptor. */
static const JNINativeMethod qnj_fault_name[] = {{"noSuchNative", "()I", (void *)QN_JNI(fdBudget)}};
static const JNINativeMethod qnj_fault_signature[] = {{"close", "(J)I", (void *)QN_JNI(close)}};
#endif

static void qnj_note_missing(const char *name) {
    size_t used = strlen(qnj_missing);
    size_t need = strlen(name) + 2;
    if (used + need >= sizeof qnj_missing) return;
    if (used > 0) qnj_missing[used++] = ',';
    memcpy(qnj_missing + used, name, strlen(name) + 1);
}

static void qnj_bind(JNIEnv *env, jclass cls, const JNINativeMethod *entry) {
    if ((*env)->RegisterNatives(env, cls, entry, 1) != 0) {
        /* RegisterNatives leaves NoSuchMethodError pending: the entry is reported, the load carries on to name the rest. */
        (*env)->ExceptionClear(env);
        qnj_note_missing(entry->name);
    }
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    JNIEnv *env;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    jclass cls = (*env)->FindClass(env, QN_JNI_CLASS);
    if (cls == NULL) {
        (*env)->ExceptionClear(env);
        return JNI_ERR;
    }
    qnj_missing[0] = '\0';
    for (size_t i = 0; i < sizeof qnj_natives / sizeof qnj_natives[0]; i++) qnj_bind(env, cls, &qnj_natives[i]);
#ifdef QN_JNI_TEST_FAULTS
    const char *fault = getenv("QN_JNI_FAULT");
    if (fault != NULL && strcmp(fault, "name") == 0) qnj_bind(env, cls, &qnj_fault_name[0]);
    if (fault != NULL && strcmp(fault, "signature") == 0) qnj_bind(env, cls, &qnj_fault_signature[0]);
#endif
    (*env)->DeleteLocalRef(env, cls);
    return JNI_VERSION_1_6;
}
#endif
