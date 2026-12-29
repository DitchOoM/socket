/*
 * JNI side of tcpnat for com.ditchoom.tcp.natives.JniTcpNat (JDK 17-20). Each native forwards its integers unchanged; the FFM
 * binding (JDK 21+) calls the tn_* functions themselves. fdOf is JNI's alone: a SocketChannel's descriptor is its private field
 * fdVal, which neither Java nor FFM can read without --add-opens, and no user is asked to pass a JVM flag.
 *
 * Every native is bound by RegisterNatives in JNI_OnLoad, one entry at a time, so a name or descriptor that disagrees with the
 * Kotlin class shows at load, named in JniTcpNat.loadReport(), the way libditchoom_qnet reports it.
 */
#if defined(__linux__) && !defined(_GNU_SOURCE)
#define _GNU_SOURCE
#endif
#include <jni.h>
#include <string.h>
#ifndef _WIN32
#include "tcpnat.c"

#define TN_JNI_CLASS "com/ditchoom/tcp/natives/JniTcpNat"
#define TN_JNI(name) tnj_##name

static char tnj_missing[512];

static jstring TN_JNI(loadReport)(JNIEnv *env, jclass cls) { return (*env)->NewStringUTF(env, tnj_missing); }
static jint TN_JNI(abiVersion)(JNIEnv *env, jclass cls) { return tn_abi_version(); }

/* The descriptor of a java.nio.channels.SocketChannel (sun.nio.ch.SocketChannelImpl.fdVal), or -1 when it is not that. */
static jint TN_JNI(fdOf0)(JNIEnv *env, jclass cls, jobject channel) {
    if (channel == NULL) return -1;
    jclass c = (*env)->GetObjectClass(env, channel);
    jfieldID f = (*env)->GetFieldID(env, c, "fdVal", "I");
    (*env)->DeleteLocalRef(env, c);
    if (f == NULL) {
        (*env)->ExceptionClear(env);
        return -1;
    }
    return (*env)->GetIntField(env, channel, f);
}

static jint TN_JNI(setUnsentLowat0)(JNIEnv *env, jclass cls, jint fd, jint bytes) { return tn_set_unsent_lowat(fd, bytes); }
static jint TN_JNI(putOnInterface0)(JNIEnv *env, jclass cls, jint fd, jint index) { return tn_put_on_interface(fd, index); }
static jlong TN_JNI(unsentLowat0)(JNIEnv *env, jclass cls, jint fd) { return tn_unsent_lowat(fd); }
static jlong TN_JNI(unsent0)(JNIEnv *env, jclass cls, jint fd) { return tn_unsent(fd); }
/* [into] is a direct java.nio.ByteBuffer: the text lands in its memory, so no byte array is made. */
static jint TN_JNI(strerror0)(JNIEnv *env, jclass cls, jint err, jobject into, jint len) {
    char *buf = (char *)(*env)->GetDirectBufferAddress(env, into);
    if (buf == NULL) return -TN_EINVAL;
    return tn_strerror(err, buf, len);
}
static jlong TN_JNI(roundTripNanos0)(JNIEnv *env, jclass cls, jint fd) { return tn_round_trip_nanos(fd); }

#define TN_ENTRY(name, descriptor) {#name, descriptor, (void *)TN_JNI(name)}

static const JNINativeMethod tnj_natives[] = {
    TN_ENTRY(loadReport, "()Ljava/lang/String;"),
    TN_ENTRY(abiVersion, "()I"),
    TN_ENTRY(fdOf0, "(Ljava/lang/Object;)I"),
    TN_ENTRY(setUnsentLowat0, "(II)I"),
    TN_ENTRY(putOnInterface0, "(II)I"),
    TN_ENTRY(unsentLowat0, "(I)J"),
    TN_ENTRY(unsent0, "(I)J"),
    TN_ENTRY(strerror0, "(ILjava/nio/ByteBuffer;I)I"),
    TN_ENTRY(roundTripNanos0, "(I)J"),
};

static void tnj_note_missing(const char *name) {
    size_t used = strlen(tnj_missing);
    size_t need = strlen(name) + 2;
    if (used + need >= sizeof tnj_missing) return;
    if (used > 0) tnj_missing[used++] = ',';
    memcpy(tnj_missing + used, name, strlen(name) + 1);
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    JNIEnv *env;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    jclass cls = (*env)->FindClass(env, TN_JNI_CLASS);
    if (cls == NULL) {
        (*env)->ExceptionClear(env);
        return JNI_ERR;
    }
    tnj_missing[0] = '\0';
    for (size_t i = 0; i < sizeof tnj_natives / sizeof tnj_natives[0]; i++) {
        if ((*env)->RegisterNatives(env, cls, &tnj_natives[i], 1) != 0) {
            (*env)->ExceptionClear(env);
            tnj_note_missing(tnj_natives[i].name);
        }
    }
    (*env)->DeleteLocalRef(env, cls);
    return JNI_VERSION_1_6;
}
#endif
