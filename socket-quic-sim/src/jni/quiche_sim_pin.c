/*
 * The simulation library's entropy pin, for the JVM: three entry points over the exports only
 * libquiche_sim has. No header of the production library declares them, so they are declared here.
 */
#include <jni.h>
#include <stdint.h>

void quiche_set_thread_random_state(uint64_t state);
void quiche_clear_thread_random_state(void);
uint32_t socket_quiche_sim_build(void);

#define JNI_FN(name) Java_com_ditchoom_socket_quic_sim_QuicheSimLibrary_ ## name

JNIEXPORT void JNICALL JNI_FN(nSetThreadRandomState)(JNIEnv *env, jclass cls, jlong state) {
    quiche_set_thread_random_state((uint64_t)state);
}

JNIEXPORT void JNICALL JNI_FN(nClearThreadRandomState)(JNIEnv *env, jclass cls) {
    quiche_clear_thread_random_state();
}

JNIEXPORT jint JNICALL JNI_FN(nSimBuild)(JNIEnv *env, jclass cls) {
    return (jint)socket_quiche_sim_build();
}
