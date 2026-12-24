/*
 * The simulation library's entropy pin, for the JVM: seven entry points over the exports only
 * libquiche_sim has. No header of the production library declares them, so they are declared here.
 */
#include <jni.h>
#include <stdbool.h>
#include <stdint.h>

void quiche_set_thread_random_state(uint64_t state);
void quiche_clear_thread_random_state(void);
uint32_t socket_quiche_sim_build(void);
void quiche_sim_set_aead_limits(uint64_t confidentiality, uint64_t integrity);
void quiche_sim_clear_aead_limits(void);
bool quiche_sim_force_key_update(void *conn);
void quiche_sim_tell_skip(uint32_t told);

#define JNI_FN(name) Java_com_ditchoom_quic_quiche_sim_QuicheSimLibrary_ ## name

JNIEXPORT void JNICALL JNI_FN(nSetThreadRandomState)(JNIEnv *env, jclass cls, jlong state) {
    quiche_set_thread_random_state((uint64_t)state);
}

JNIEXPORT void JNICALL JNI_FN(nClearThreadRandomState)(JNIEnv *env, jclass cls) {
    quiche_clear_thread_random_state();
}

JNIEXPORT jint JNICALL JNI_FN(nSimBuild)(JNIEnv *env, jclass cls) {
    return (jint)socket_quiche_sim_build();
}

JNIEXPORT void JNICALL JNI_FN(nSetAeadLimits)(JNIEnv *env, jclass cls, jlong confidentiality, jlong integrity) {
    quiche_sim_set_aead_limits((uint64_t)confidentiality, (uint64_t)integrity);
}

JNIEXPORT void JNICALL JNI_FN(nClearAeadLimits)(JNIEnv *env, jclass cls) {
    quiche_sim_clear_aead_limits();
}

JNIEXPORT jboolean JNICALL JNI_FN(nForceKeyUpdate)(JNIEnv *env, jclass cls, jlong conn) {
    return (jboolean)quiche_sim_force_key_update((void *)(uintptr_t)conn);
}

JNIEXPORT void JNICALL JNI_FN(nTellSkip)(JNIEnv *env, jclass cls, jint told) {
    quiche_sim_tell_skip((uint32_t)told);
}
