/**
 * JNI shim for quiche — pointer forwarding only, zero data copies.
 *
 * Every function takes native addresses as jlong, casts to void*, and
 * forwards to quiche. No GetDirectBufferAddress, no byte array copies.
 *
 * Build:
 *   gcc -shared -fPIC -o libquiche_jni.so quiche_jni.c \
 *     -I${JAVA_HOME}/include -I${JAVA_HOME}/include/linux \
 *     -L/path/to/quiche/lib -lquiche
 */

#include <jni.h>
#include <quiche.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
/* Socket address types + byte-order helpers. This shim decodes sockaddr fields itself
 * (nSockAddrFamily/Port/V4/V6Hi/V6Lo) and casts caller-owned addresses for quiche's
 * sockaddr-taking entry points, so it names its own dependency rather than inheriting whatever
 * quiche.h happens to pull in. MinGW (the Windows x64 cross-build in .github/workflows/build-linux.yaml)
 * has none of the POSIX headers; the Winsock pair below declares the same set:
 *   winsock2.h  struct sockaddr, struct sockaddr_in, AF_INET, ntohs, ntohl
 *   ws2tcpip.h  struct sockaddr_in6, struct sockaddr_storage, AF_INET6, socklen_t
 * The struct layouts are identical to Linux's (sockaddr_in 16 bytes, sockaddr_in6 28, sockaddr_storage
 * 128, all fields at the same offsets), and every AF value this file compares against is supplied by
 * the platform header — Windows AF_INET6 is 23, not Linux's 10, which is exactly the value
 * hostOsSockAddrLayout() (udp) encodes into the sockaddr on a Windows JVM. Unguarded, these
 * three POSIX includes failed the MinGW cross-compile on every CI run (#515). */
#ifdef _WIN32
#include <winsock2.h>
#include <ws2tcpip.h>
#else
#include <sys/socket.h>
#include <netinet/in.h>
#include <arpa/inet.h>
#endif

/* On PE targets the Linux JDK's jni_md.h — which is what the MinGW cross-build in
 * .github/workflows/build-linux.yaml includes, there being no win32/jni_md.h in a Linux JDK — expands
 * JNIEXPORT to `__attribute__((visibility("default")))`, which PE ignores. Nothing then carries
 * dllexport, so the DLL's export table would come from GNU ld's auto-export fallback: it exports
 * every global symbol, all of quiche's and BoringSSL's included. That happens to contain the 90 JNI
 * entry points today, but ld disables auto-export entirely the moment ANY symbol is explicitly
 * exported — so one future dllexport anywhere in this file would silently empty the table of
 * Java_* names and turn every native method into an UnsatisfiedLinkError at first call. Name the
 * export set instead: exactly the 90 JNIEXPORT entry points, no fallback in the loop.
 * (Measured, same link line: 90 exported names / 4630528 bytes stripped, against 7925 / 5159424
 * under auto-export.) */
#ifdef _WIN32
#undef JNIEXPORT
#define JNIEXPORT __declspec(dllexport)
#endif

/* Windows: abort() ends the process with exit code 3 and prints nothing, from this DLL's msvcrt (BoringSSL
 * aborts on a freed object's refcount, for one) and from the JVM's UCRT alike, so a test JVM that dies
 * there says only "exit value 3". While this DLL is loaded, an abort first writes its thread and native
 * frames to stderr, each as module+offset and the nearest name the module exports (this DLL exports all of
 * quiche's and BoringSSL's). Nothing runs unless abort does.
 * CI diagnostic only: compiled when QJ_ABORT_REPORTER is defined, which build-linux.yaml does for the DLL its
 * Windows test lanes load and never for the published one (.github/scripts/assert-windows-abort-reporter.sh
 * checks both). */
#if defined(_WIN32) && defined(QJ_ABORT_REPORTER)
#include <signal.h>

typedef void (__cdecl *qj_signal_handler)(int);
typedef qj_signal_handler (__cdecl *qj_signal_fn)(int, qj_signal_handler);

static qj_signal_handler qj_prior_msvcrt_abort = SIG_DFL;
static qj_signal_handler qj_prior_ucrt_abort = SIG_DFL;

static void qj_err(const char *text, DWORD length) {
    DWORD written;
    WriteFile(GetStdHandle(STD_ERROR_HANDLE), text, length, &written, NULL);
}

static void qj_err_str(const char *text) { qj_err(text, (DWORD)strlen(text)); }

static void qj_err_hex(unsigned long long value) {
    char digits[20];
    int at = (int)sizeof(digits);
    do {
        digits[--at] = "0123456789abcdef"[value & 0xF];
        value >>= 4;
    } while (value != 0);
    digits[--at] = 'x';
    digits[--at] = '0';
    qj_err(digits + at, (DWORD)(sizeof(digits) - at));
}

/* The exported name at or below [rva] in [module]'s export table, NULL when none is; its distance in [distance]. */
static const char *qj_nearest_export(HMODULE module, DWORD rva, DWORD *distance) {
    const BYTE *base = (const BYTE *)module;
    const IMAGE_NT_HEADERS *nt = (const IMAGE_NT_HEADERS *)(base + ((const IMAGE_DOS_HEADER *)base)->e_lfanew);
    const IMAGE_DATA_DIRECTORY *table = &nt->OptionalHeader.DataDirectory[IMAGE_DIRECTORY_ENTRY_EXPORT];
    if (table->VirtualAddress == 0) return NULL;
    const IMAGE_EXPORT_DIRECTORY *exports = (const IMAGE_EXPORT_DIRECTORY *)(base + table->VirtualAddress);
    const DWORD *names = (const DWORD *)(base + exports->AddressOfNames);
    const WORD *ordinals = (const WORD *)(base + exports->AddressOfNameOrdinals);
    const DWORD *functions = (const DWORD *)(base + exports->AddressOfFunctions);
    const char *nearest = NULL;
    DWORD nearest_rva = 0;
    for (DWORD i = 0; i < exports->NumberOfNames; i++) {
        DWORD function = functions[ordinals[i]];
        if (function <= rva && function >= nearest_rva) {
            nearest = (const char *)(base + names[i]);
            nearest_rva = function;
        }
    }
    *distance = rva - nearest_rva;
    return nearest;
}

static void qj_report_abort(const char *runtime) {
    void *frames[64];
    WORD count = RtlCaptureStackBackTrace(1, 64, frames, NULL);
    qj_err_str("\nquiche_jni: abort() via ");
    qj_err_str(runtime);
    qj_err_str(" on thread ");
    qj_err_hex(GetCurrentThreadId());
    qj_err_str("; native frames as module+offset (nearest export+distance):\n");
    for (WORD i = 0; i < count; i++) {
        HMODULE module = NULL;
        char path[MAX_PATH] = "?";
        if (!GetModuleHandleExA(
                GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS | GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
                (LPCSTR)frames[i], &module)) {
            qj_err_str("  ?+");
            qj_err_hex((unsigned long long)(uintptr_t)frames[i]);
            qj_err_str("\n");
            continue;
        }
        GetModuleFileNameA(module, path, MAX_PATH);
        const char *name = strrchr(path, '\\');
        DWORD rva = (DWORD)((uintptr_t)frames[i] - (uintptr_t)module);
        DWORD distance = 0;
        const char *nearest = qj_nearest_export(module, rva, &distance);
        qj_err_str("  ");
        qj_err_str(name != NULL ? name + 1 : path);
        qj_err_str("+");
        qj_err_hex(rva);
        if (nearest != NULL) {
            qj_err_str(" (");
            qj_err_str(nearest);
            qj_err_str("+");
            qj_err_hex(distance);
            qj_err_str(")");
        }
        qj_err_str("\n");
    }
}

static void qj_chain(qj_signal_handler prior, int sig) {
    if (prior != SIG_DFL && prior != SIG_IGN && prior != SIG_ERR) prior(sig);
}

static void __cdecl qj_on_msvcrt_abort(int sig) {
    qj_report_abort("this DLL's C runtime");
    qj_chain(qj_prior_msvcrt_abort, sig);
}

static void __cdecl qj_on_ucrt_abort(int sig) {
    qj_report_abort("ucrtbase, the JVM's C runtime");
    qj_chain(qj_prior_ucrt_abort, sig);
}

BOOL WINAPI DllMain(HINSTANCE instance, DWORD reason, LPVOID reserved) {
    (void)instance;
    (void)reserved;
    if (reason == DLL_PROCESS_ATTACH) {
        qj_prior_msvcrt_abort = signal(SIGABRT, qj_on_msvcrt_abort);
        HMODULE ucrt = GetModuleHandleA("ucrtbase.dll");
        qj_signal_fn ucrt_signal = ucrt != NULL ? (qj_signal_fn)(void (*)(void))GetProcAddress(ucrt, "signal") : NULL;
        if (ucrt_signal != NULL) qj_prior_ucrt_abort = ucrt_signal(SIGABRT, qj_on_ucrt_abort);
    }
    return TRUE;
}
#endif /* _WIN32 && QJ_ABORT_REPORTER */

/* Package: com.ditchoom.quic.quiche */
/* Class: JniQuicheApi */

#define JNI_FN(name) Java_com_ditchoom_quic_quiche_JniQuicheApi_ ## name

/* --- Config --- */

JNIEXPORT jlong JNICALL JNI_FN(nConfigNew)(JNIEnv *env, jclass cls, jint version) {
    return (jlong)(uintptr_t)quiche_config_new((uint32_t)version);
}

JNIEXPORT void JNICALL JNI_FN(nConfigFree)(JNIEnv *env, jclass cls, jlong config) {
    quiche_config_free((quiche_config *)(uintptr_t)config);
}

JNIEXPORT jint JNICALL JNI_FN(nConfigSetApplicationProtos)(
    JNIEnv *env, jclass cls, jlong config, jlong protos_addr, jint protos_len) {
    return (jint)quiche_config_set_application_protos(
        (quiche_config *)(uintptr_t)config,
        (const uint8_t *)(uintptr_t)protos_addr,
        (size_t)protos_len);
}

JNIEXPORT void JNICALL JNI_FN(nConfigSetMaxIdleTimeout)(
    JNIEnv *env, jclass cls, jlong config, jlong timeout) {
    quiche_config_set_max_idle_timeout((quiche_config *)(uintptr_t)config, (uint64_t)timeout);
}

JNIEXPORT void JNICALL JNI_FN(nConfigSetMaxRecvUdpPayloadSize)(
    JNIEnv *env, jclass cls, jlong config, jlong size) {
    quiche_config_set_max_recv_udp_payload_size((quiche_config *)(uintptr_t)config, (size_t)size);
}

JNIEXPORT void JNICALL JNI_FN(nConfigSetMaxSendUdpPayloadSize)(
    JNIEnv *env, jclass cls, jlong config, jlong size) {
    quiche_config_set_max_send_udp_payload_size((quiche_config *)(uintptr_t)config, (size_t)size);
}

JNIEXPORT void JNICALL JNI_FN(nConfigSetInitialMaxData)(
    JNIEnv *env, jclass cls, jlong config, jlong v) {
    quiche_config_set_initial_max_data((quiche_config *)(uintptr_t)config, (uint64_t)v);
}

JNIEXPORT void JNICALL JNI_FN(nConfigSetActiveConnectionIdLimit)(
    JNIEnv *env, jclass cls, jlong config, jlong v) {
    quiche_config_set_active_connection_id_limit((quiche_config *)(uintptr_t)config, (uint64_t)v);
}

JNIEXPORT void JNICALL JNI_FN(nConfigSetInitialMaxStreamDataBidiLocal)(
    JNIEnv *env, jclass cls, jlong config, jlong v) {
    quiche_config_set_initial_max_stream_data_bidi_local((quiche_config *)(uintptr_t)config, (uint64_t)v);
}

JNIEXPORT void JNICALL JNI_FN(nConfigSetInitialMaxStreamDataBidiRemote)(
    JNIEnv *env, jclass cls, jlong config, jlong v) {
    quiche_config_set_initial_max_stream_data_bidi_remote((quiche_config *)(uintptr_t)config, (uint64_t)v);
}

JNIEXPORT void JNICALL JNI_FN(nConfigSetInitialMaxStreamDataUni)(
    JNIEnv *env, jclass cls, jlong config, jlong v) {
    quiche_config_set_initial_max_stream_data_uni((quiche_config *)(uintptr_t)config, (uint64_t)v);
}

JNIEXPORT void JNICALL JNI_FN(nConfigSetInitialMaxStreamsBidi)(
    JNIEnv *env, jclass cls, jlong config, jlong v) {
    quiche_config_set_initial_max_streams_bidi((quiche_config *)(uintptr_t)config, (uint64_t)v);
}

JNIEXPORT void JNICALL JNI_FN(nConfigSetInitialMaxStreamsUni)(
    JNIEnv *env, jclass cls, jlong config, jlong v) {
    quiche_config_set_initial_max_streams_uni((quiche_config *)(uintptr_t)config, (uint64_t)v);
}

JNIEXPORT void JNICALL JNI_FN(nConfigSetDisableActiveMigration)(
    JNIEnv *env, jclass cls, jlong config, jboolean v) {
    quiche_config_set_disable_active_migration((quiche_config *)(uintptr_t)config, (bool)v);
}

JNIEXPORT void JNICALL JNI_FN(nConfigVerifyPeer)(
    JNIEnv *env, jclass cls, jlong config, jboolean v) {
    quiche_config_verify_peer((quiche_config *)(uintptr_t)config, (bool)v);
}

JNIEXPORT jboolean JNICALL JNI_FN(nConfigRequireClientCert)(
    JNIEnv *env, jclass cls, jlong config) {
    return (jboolean)quiche_config_require_client_cert((quiche_config *)(uintptr_t)config);
}

JNIEXPORT jboolean JNICALL JNI_FN(nConfigCollectClientChainUnjudged)(
    JNIEnv *env, jclass cls, jlong config, jboolean require) {
    return (jboolean)quiche_config_collect_client_chain_unjudged((quiche_config *)(uintptr_t)config, (bool)require);
}

JNIEXPORT jint JNICALL JNI_FN(nConfigTrustOwnRoots)(
    JNIEnv *env, jclass cls, jlong config, jlong pem_addr, jint pem_len) {
    return (jint)quiche_config_trust_own_roots(
        (quiche_config *)(uintptr_t)config, (const uint8_t *)(uintptr_t)pem_addr, (size_t)pem_len);
}

JNIEXPORT jboolean JNICALL JNI_FN(nConfigPinPeerKeys)(
    JNIEnv *env, jclass cls, jlong config, jlong hashes_addr, jint count, jboolean own_certificate_alone) {
    return (jboolean)quiche_config_pin_peer_keys(
        (quiche_config *)(uintptr_t)config, (const uint8_t *)(uintptr_t)hashes_addr, (size_t)count, (bool)own_certificate_alone);
}

JNIEXPORT void JNICALL JNI_FN(nConfigSkipServerName)(
    JNIEnv *env, jclass cls, jlong config) {
    quiche_config_skip_server_name((quiche_config *)(uintptr_t)config);
}

JNIEXPORT void JNICALL JNI_FN(nConfigEnablePacing)(
    JNIEnv *env, jclass cls, jlong config, jboolean v) {
    quiche_config_enable_pacing((quiche_config *)(uintptr_t)config, (bool)v);
}

JNIEXPORT void JNICALL JNI_FN(nConfigSetMaxPacingRate)(
    JNIEnv *env, jclass cls, jlong config, jlong v) {
    quiche_config_set_max_pacing_rate((quiche_config *)(uintptr_t)config, (uint64_t)v);
}

JNIEXPORT void JNICALL JNI_FN(nConfigSetCcAlgorithm)(
    JNIEnv *env, jclass cls, jlong config, jint algo) {
    quiche_config_set_cc_algorithm((quiche_config *)(uintptr_t)config, (enum quiche_cc_algorithm)algo);
}

JNIEXPORT void JNICALL JNI_FN(nConfigEnableHystart)(
    JNIEnv *env, jclass cls, jlong config, jboolean v) {
    quiche_config_enable_hystart((quiche_config *)(uintptr_t)config, (bool)v);
}

JNIEXPORT void JNICALL JNI_FN(nConfigSetInitialCongestionWindowPackets)(
    JNIEnv *env, jclass cls, jlong config, jlong packets) {
    quiche_config_set_initial_congestion_window_packets((quiche_config *)(uintptr_t)config, (size_t)packets);
}

JNIEXPORT void JNICALL JNI_FN(nConfigSetMaxConnectionWindow)(
    JNIEnv *env, jclass cls, jlong config, jlong v) {
    quiche_config_set_max_connection_window((quiche_config *)(uintptr_t)config, (uint64_t)v);
}

JNIEXPORT void JNICALL JNI_FN(nConfigSetMaxStreamWindow)(
    JNIEnv *env, jclass cls, jlong config, jlong v) {
    quiche_config_set_max_stream_window((quiche_config *)(uintptr_t)config, (uint64_t)v);
}

JNIEXPORT void JNICALL JNI_FN(nConfigDiscoverPmtu)(
    JNIEnv *env, jclass cls, jlong config, jboolean v) {
    quiche_config_discover_pmtu((quiche_config *)(uintptr_t)config, (bool)v);
}

JNIEXPORT void JNICALL JNI_FN(nConfigEnableEarlyData)(
    JNIEnv *env, jclass cls, jlong config) {
    quiche_config_enable_early_data((quiche_config *)(uintptr_t)config);
}

JNIEXPORT jint JNICALL JNI_FN(nConfigSetTicketKey)(
    JNIEnv *env, jclass cls, jlong config, jlong key_addr, jint key_len) {
    return (jint)quiche_config_set_ticket_key(
        (quiche_config *)(uintptr_t)config,
        (const uint8_t *)(uintptr_t)key_addr,
        (size_t)key_len);
}

JNIEXPORT void JNICALL JNI_FN(nConfigSetStatelessResetToken)(
    JNIEnv *env, jclass cls, jlong config, jlong token_addr) {
    quiche_config_set_stateless_reset_token(
        (quiche_config *)(uintptr_t)config,
        (const uint8_t *)(uintptr_t)token_addr);
}

JNIEXPORT void JNICALL JNI_FN(nConfigGrease)(
    JNIEnv *env, jclass cls, jlong config, jboolean v) {
    quiche_config_grease((quiche_config *)(uintptr_t)config, (bool)v);
}

/* --- Connection --- */

JNIEXPORT jlong JNICALL JNI_FN(nConnect)(
    JNIEnv *env, jclass cls,
    jlong server_name_addr, jint server_name_len,
    jlong scid_addr, jint scid_len,
    jlong local_addr, jint local_addr_len,
    jlong peer_addr, jint peer_addr_len,
    jlong config) {
    return (jlong)(uintptr_t)quiche_connect(
        (const char *)(uintptr_t)server_name_addr,
        (const uint8_t *)(uintptr_t)scid_addr, (size_t)scid_len,
        (const struct sockaddr *)(uintptr_t)local_addr, (socklen_t)local_addr_len,
        (const struct sockaddr *)(uintptr_t)peer_addr, (socklen_t)peer_addr_len,
        (quiche_config *)(uintptr_t)config);
}

JNIEXPORT void JNICALL JNI_FN(nConnFree)(JNIEnv *env, jclass cls, jlong conn) {
    quiche_conn_free((quiche_conn *)(uintptr_t)conn);
}

JNIEXPORT jint JNICALL JNI_FN(nConnRecv)(
    JNIEnv *env, jclass cls, jlong conn, jlong buf, jint buf_len, jlong recv_info) {
    return (jint)quiche_conn_recv(
        (quiche_conn *)(uintptr_t)conn,
        (uint8_t *)(uintptr_t)buf, (size_t)buf_len,
        (const quiche_recv_info *)(uintptr_t)recv_info);
}

JNIEXPORT jint JNICALL JNI_FN(nConnSend)(
    JNIEnv *env, jclass cls, jlong conn, jlong buf, jint buf_len, jlong send_info) {
    return (jint)quiche_conn_send(
        (quiche_conn *)(uintptr_t)conn,
        (uint8_t *)(uintptr_t)buf, (size_t)buf_len,
        (quiche_send_info *)(uintptr_t)send_info);
}

JNIEXPORT jint JNICALL JNI_FN(nConnSendFrom)(
    JNIEnv *env, jclass cls, jlong conn, jlong buf, jint buf_len, jlong from_addr, jint from_len, jlong send_info) {
    /* Only the path that leaves from from_addr, to any address of the peer's. */
    return (jint)quiche_conn_send_on_path(
        (quiche_conn *)(uintptr_t)conn,
        (uint8_t *)(uintptr_t)buf, (size_t)buf_len,
        (const struct sockaddr *)(uintptr_t)from_addr, (socklen_t)from_len,
        NULL, 0,
        (quiche_send_info *)(uintptr_t)send_info);
}

JNIEXPORT jlong JNICALL JNI_FN(nConnStreamRecv)(
    JNIEnv *env, jclass cls, jlong conn, jlong stream_id, jlong buf, jint buf_len, jlong error_out) {
    bool fin = false;
    uint64_t error_code = 0;
    ssize_t result = quiche_conn_stream_recv(
        (quiche_conn *)(uintptr_t)conn, (uint64_t)stream_id,
        (uint8_t *)(uintptr_t)buf, (size_t)buf_len,
        &fin, &error_code);
    if (result < 0) {
        /* error_code is only meaningful on STREAM_RESET (-16); quiche leaves it 0 otherwise. Write it
           big-endian into the caller's 8-byte native scratch (a buffer address, not a Java array —
           FastNative-safe), mirroring nConnStreamSend's out_error_code convention. */
        if (error_out != 0) {
            uint8_t *p = (uint8_t *)(uintptr_t)error_out;
            p[0] = (uint8_t)(error_code >> 56);
            p[1] = (uint8_t)(error_code >> 48);
            p[2] = (uint8_t)(error_code >> 40);
            p[3] = (uint8_t)(error_code >> 32);
            p[4] = (uint8_t)(error_code >> 24);
            p[5] = (uint8_t)(error_code >> 16);
            p[6] = (uint8_t)(error_code >> 8);
            p[7] = (uint8_t)(error_code);
        }
        return (jlong)result;
    }
    /* Pack fin flag into high bit of result */
    jlong packed = (jlong)result;
    if (fin) packed |= (1LL << 63);
    return packed;
}

JNIEXPORT jint JNICALL JNI_FN(nConnStreamSend)(
    JNIEnv *env, jclass cls,
    jlong conn, jlong stream_id, jlong buf, jint buf_len, jboolean fin, jlong error_out) {
    uint64_t error_code = 0;
    jint result = (jint)quiche_conn_stream_send(
        (quiche_conn *)(uintptr_t)conn, (uint64_t)stream_id,
        (const uint8_t *)(uintptr_t)buf, (size_t)buf_len,
        (bool)fin, &error_code);
    /* error_code is only meaningful on STREAM_STOPPED / STREAM_RESET; quiche leaves it 0 otherwise.
       Write it big-endian into the caller's 8-byte native scratch (a buffer address, not a Java array —
       FastNative-safe) so the JVM reads it back order-independently. */
    if (error_out != 0) {
        uint8_t *p = (uint8_t *)(uintptr_t)error_out;
        p[0] = (uint8_t)(error_code >> 56);
        p[1] = (uint8_t)(error_code >> 48);
        p[2] = (uint8_t)(error_code >> 40);
        p[3] = (uint8_t)(error_code >> 32);
        p[4] = (uint8_t)(error_code >> 24);
        p[5] = (uint8_t)(error_code >> 16);
        p[6] = (uint8_t)(error_code >> 8);
        p[7] = (uint8_t)(error_code);
    }
    return result;
}

/* Bytes the stream can take now: > 0 writable, 0 flow-control full, < 0 quiche error (no longer writable). */
JNIEXPORT jlong JNICALL JNI_FN(nConnStreamCapacity)(
    JNIEnv *env, jclass cls, jlong conn, jlong stream_id) {
    return (jlong)quiche_conn_stream_capacity((quiche_conn *)(uintptr_t)conn, (uint64_t)stream_id);
}

/* Streams of each kind the peer's MAX_STREAMS still lets this endpoint open. */
JNIEXPORT jlong JNICALL JNI_FN(nConnPeerStreamsLeftBidi)(JNIEnv *env, jclass cls, jlong conn) {
    return (jlong)quiche_conn_peer_streams_left_bidi((const quiche_conn *)(uintptr_t)conn);
}

JNIEXPORT jlong JNICALL JNI_FN(nConnPeerStreamsLeftUni)(JNIEnv *env, jclass cls, jlong conn) {
    return (jlong)quiche_conn_peer_streams_left_uni((const quiche_conn *)(uintptr_t)conn);
}

/* Shut down one direction of a stream with an application error code:
   direction 0 = QUICHE_SHUTDOWN_READ (STOP_SENDING), 1 = QUICHE_SHUTDOWN_WRITE (RESET_STREAM). */
JNIEXPORT jint JNICALL JNI_FN(nConnStreamShutdown)(
    JNIEnv *env, jclass cls,
    jlong conn, jlong stream_id, jint direction, jlong err) {
    return (jint)quiche_conn_stream_shutdown(
        (quiche_conn *)(uintptr_t)conn, (uint64_t)stream_id,
        (enum quiche_shutdown)direction, (uint64_t)err);
}

/* Sets a stream's scheduling priority: urgency (lower first) and whether it is interleaved with its urgency's other
   incremental streams. */
JNIEXPORT jint JNICALL JNI_FN(nConnStreamPriority)(
    JNIEnv *env, jclass cls,
    jlong conn, jlong stream_id, jint urgency, jboolean incremental) {
    return (jint)quiche_conn_stream_priority(
        (quiche_conn *)(uintptr_t)conn, (uint64_t)stream_id,
        (uint8_t)urgency, incremental == JNI_TRUE);
}

/* Shared body for quiche's `(const quiche_conn *, const uint8_t **out, size_t *out_len)` readers,
   honouring the snprintf-style two-pass contract: copy only when the value fits, and ALWAYS return
   the true length so a caller that under-allocated can re-allocate and call again. Returns 0 when
   quiche has no value to give. The bytes quiche hands back point into conn-owned memory valid for
   the connection's lifetime, so they are copied out before returning.

   Factored because four accessors (peer cert, ALPN, trace id, source id) differ only in which
   quiche function they call. Mirrors FfmQuicheApi.copyConnBytes, which factored the same contract
   for the same reason: one implementation cannot drift from itself. */
typedef void (*quiche_conn_bytes_reader)(const quiche_conn *, const uint8_t **, size_t *);

static jint copy_conn_bytes(
    quiche_conn_bytes_reader reader, jlong conn, jlong buf, jint buf_len) {
    const uint8_t *out = NULL;
    size_t out_len = 0;
    reader((quiche_conn *)(uintptr_t)conn, &out, &out_len);
    if (out == NULL || out_len == 0) return 0;
    if ((jlong)out_len <= (jlong)buf_len) {
        memcpy((void *)(uintptr_t)buf, out, out_len);
    }
    return (jint)out_len;
}

/* serverCertificateHashes leaf-pinning: the peer's TLS leaf certificate DER. 0 = peer presented no
   certificate. */
JNIEXPORT jint JNICALL JNI_FN(nConnPeerCert)(
    JNIEnv *env, jclass cls, jlong conn, jlong buf, jint buf_len) {
    return copy_conn_bytes(quiche_conn_peer_cert, conn, buf, buf_len);
}

/* Certificate `index` of the peer's chain, leaf first. 0 = past the end, or no certificate.
   Same copy-when-it-fits contract as copy_conn_bytes. */
JNIEXPORT jint JNICALL JNI_FN(nConnPeerCertChainAt)(
    JNIEnv *env, jclass cls, jlong conn, jint index, jlong buf, jint buf_len) {
    const uint8_t *out = NULL;
    size_t out_len = 0;
    if (index < 0) return 0;
    quiche_conn_peer_cert_chain_at((const quiche_conn *)(uintptr_t)conn, (size_t)index, &out, &out_len);
    if (out == NULL || out_len == 0) return 0;
    if ((jlong)out_len <= (jlong)buf_len) {
        memcpy((void *)(uintptr_t)buf, out, out_len);
    }
    return (jint)out_len;
}

/* Why the peer's certificate was refused in the handshake. 0 = it was not. Copied when it fits. */
JNIEXPORT jint JNICALL JNI_FN(nConnPeerRefusal)(
    JNIEnv *env, jclass cls, jlong conn, jlong buf, jint buf_len) {
    return (jint)quiche_conn_peer_refusal(
        (const quiche_conn *)(uintptr_t)conn, (uint8_t *)(uintptr_t)buf, (size_t)buf_len);
}

/* Negotiated ALPN protocol (RFC 7301). 0 = no protocol negotiated. */
JNIEXPORT jint JNICALL JNI_FN(nConnApplicationProto)(
    JNIEnv *env, jclass cls, jlong conn, jlong buf, jint buf_len) {
    return copy_conn_bytes(quiche_conn_application_proto, conn, buf, buf_len);
}

/* quiche's STABLE connection trace id — "a string uniquely representing the connection". Does not
   rotate, which is what makes it usable as the identifier you follow a connection by across a
   migration. 0 = unavailable. */
JNIEXPORT jint JNICALL JNI_FN(nConnTraceId)(
    JNIEnv *env, jclass cls, jlong conn, jlong buf, jint buf_len) {
    return copy_conn_bytes(quiche_conn_trace_id, conn, buf, buf_len);
}

/* The connection's CURRENT source connection ID. This CHANGES over the connection's life — CIDs
   rotate, and migration issues a fresh one by design (RFC 9000 section 9.5) — so it must be read at
   the moment it is needed; a cached value stops matching the wire. 0 = unavailable. */
JNIEXPORT jint JNICALL JNI_FN(nConnSourceId)(
    JNIEnv *env, jclass cls, jlong conn, jlong buf, jint buf_len) {
    return copy_conn_bytes(quiche_conn_source_id, conn, buf, buf_len);
}

/*
 * The peer's (peer=JNI_TRUE) or our local (peer=JNI_FALSE) CONNECTION_CLOSE reason.
 * Returns JNI_FALSE when no close frame applies (still open / we closed first). On JNI_TRUE
 * it writes out[0]=is_app (1/0) and out[1]=code (the uint64 wire code, reinterpreted as jlong)
 * so JniQuicheApi can map it to QuicError.ApplicationError vs QuicError.fromTransportCode.
 * Mirrors FfmQuicheApi.readConnError; the peer's reason phrase is read by nConnPeerClose.
 */
JNIEXPORT jboolean JNICALL JNI_FN(nConnError)(
    JNIEnv *env, jclass cls, jlong conn, jboolean peer, jlongArray out) {
    bool is_app = false;
    uint64_t code = 0;
    const uint8_t *reason = NULL;
    size_t reason_len = 0;
    bool present = peer
        ? quiche_conn_peer_error((quiche_conn *)(uintptr_t)conn, &is_app, &code, &reason, &reason_len)
        : quiche_conn_local_error((quiche_conn *)(uintptr_t)conn, &is_app, &code, &reason, &reason_len);
    if (!present) return JNI_FALSE;
    jlong vals[2];
    vals[0] = (jlong)(is_app ? 1 : 0);
    vals[1] = (jlong)code;
    (*env)->SetLongArrayRegion(env, out, 0, 2, vals);
    return JNI_TRUE;
}

/*
 * What the peer's CONNECTION_CLOSE said besides its code. JNI_FALSE while the peer has not closed. On JNI_TRUE the
 * first reason_cap bytes of its reason phrase are copied to reason_out, and out[0] = is_app (1/0), out[1] = its code,
 * out[2] = 1 when it named a frame type, out[3] = that type, out[4] = the phrase's whole length. A contract with
 * JniQuicheApi.connPeerClose.
 */
JNIEXPORT jboolean JNICALL JNI_FN(nConnPeerClose)(
    JNIEnv *env, jclass cls, jlong conn, jlong reason_out, jint reason_cap, jlongArray out) {
    bool is_app = false;
    uint64_t code = 0;
    const uint8_t *reason = NULL;
    size_t reason_len = 0;
    const quiche_conn *c = (const quiche_conn *)(uintptr_t)conn;
    if (!quiche_conn_peer_error(c, &is_app, &code, &reason, &reason_len)) return JNI_FALSE;
    size_t copied = reason_len < (size_t)reason_cap ? reason_len : (size_t)reason_cap;
    if (copied > 0) memcpy((void *)(uintptr_t)reason_out, reason, copied);
    uint64_t frame_type = 0;
    bool named = quiche_conn_peer_close_frame_type(c, &frame_type) && frame_type != 0;
    jlong vals[5];
    vals[0] = (jlong)(is_app ? 1 : 0);
    vals[1] = (jlong)code;
    vals[2] = (jlong)(named ? 1 : 0);
    vals[3] = (jlong)frame_type;
    vals[4] = (jlong)reason_len;
    (*env)->SetLongArrayRegion(env, out, 0, 5, vals);
    return JNI_TRUE;
}

/*
 * Stats bindings (RFC_DETERMINISTIC_SIMULATION.md §5.1 item 5), same out-array pattern as
 * nConnError. Slot layouts are a contract with JniQuicheApi.connStats/connPathStats — keep both
 * sides in sync.
 *
 * nConnStats slots (13): recv, sent, lost, spurious_lost, retrans, sent_bytes, recv_bytes,
 * acked_bytes, lost_bytes, stream_retrans_bytes, dgram_recv, dgram_sent, paths_count.
 */
JNIEXPORT void JNICALL JNI_FN(nConnStats)(
    JNIEnv *env, jclass cls, jlong conn, jlongArray out) {
    quiche_stats stats;
    memset(&stats, 0, sizeof(stats));
    quiche_conn_stats((const quiche_conn *)(uintptr_t)conn, &stats);
    jlong vals[13];
    vals[0]  = (jlong)stats.recv;
    vals[1]  = (jlong)stats.sent;
    vals[2]  = (jlong)stats.lost;
    vals[3]  = (jlong)stats.spurious_lost;
    vals[4]  = (jlong)stats.retrans;
    vals[5]  = (jlong)stats.sent_bytes;
    vals[6]  = (jlong)stats.recv_bytes;
    vals[7]  = (jlong)stats.acked_bytes;
    vals[8]  = (jlong)stats.lost_bytes;
    vals[9]  = (jlong)stats.stream_retrans_bytes;
    vals[10] = (jlong)stats.dgram_recv;
    vals[11] = (jlong)stats.dgram_sent;
    vals[12] = (jlong)stats.paths_count;
    (*env)->SetLongArrayRegion(env, out, 0, 13, vals);
}

/* Writes an address into four slots: its family (4, 6, or 0 for none), port, and address, the high half first, as nSockAddrV6Hi and nSockAddrV6Lo read them. */
static void put_sockaddr(jlong *slots, const struct sockaddr_storage *address) {
    memset(slots, 0, 4 * sizeof(jlong));
    if (address->ss_family == AF_INET) {
        const struct sockaddr_in *v4 = (const struct sockaddr_in *)address;
        slots[0] = 4;
        slots[1] = (jlong)ntohs(v4->sin_port);
        slots[3] = (jlong)(uint32_t)ntohl(v4->sin_addr.s_addr);
    } else if (address->ss_family == AF_INET6) {
        const struct sockaddr_in6 *v6 = (const struct sockaddr_in6 *)address;
        slots[0] = 6;
        slots[1] = (jlong)ntohs(v6->sin6_port);
        for (int half = 0; half < 2; half++) {
            uint64_t bits = 0;
            for (int i = 0; i < 8; i++) bits = (bits << 8) | v6->sin6_addr.s6_addr[half * 8 + i];
            slots[2 + half] = (jlong)bits;
        }
    }
}

/*
 * nConnPathStats slots (26): validation_state, active(0/1), recv, sent, lost, retrans,
 * total_pto_count, rtt, min_rtt, max_rtt, rttvar, cwnd, sent_bytes, recv_bytes, lost_bytes,
 * stream_retrans_bytes, pmtu, delivery_rate, then the local and the peer address, each as put_sockaddr writes it. Returns 0 on success or the negative quiche error
 * (QUICHE_ERR_DONE when no path exists at path_idx) with the array untouched.
 */
JNIEXPORT jint JNICALL JNI_FN(nConnPathStats)(
    JNIEnv *env, jclass cls, jlong conn, jlong path_idx, jlongArray out) {
    quiche_path_stats stats;
    memset(&stats, 0, sizeof(stats));
    int rc = quiche_conn_path_stats((const quiche_conn *)(uintptr_t)conn, (size_t)path_idx, &stats);
    if (rc < 0) return (jint)rc;
    jlong vals[26];
    vals[0]  = (jlong)stats.validation_state;
    vals[1]  = (jlong)(stats.active ? 1 : 0);
    vals[2]  = (jlong)stats.recv;
    vals[3]  = (jlong)stats.sent;
    vals[4]  = (jlong)stats.lost;
    vals[5]  = (jlong)stats.retrans;
    vals[6]  = (jlong)stats.total_pto_count;
    vals[7]  = (jlong)stats.rtt;
    vals[8]  = (jlong)stats.min_rtt;
    vals[9]  = (jlong)stats.max_rtt;
    vals[10] = (jlong)stats.rttvar;
    vals[11] = (jlong)stats.cwnd;
    vals[12] = (jlong)stats.sent_bytes;
    vals[13] = (jlong)stats.recv_bytes;
    vals[14] = (jlong)stats.lost_bytes;
    vals[15] = (jlong)stats.stream_retrans_bytes;
    vals[16] = (jlong)stats.pmtu;
    vals[17] = (jlong)stats.delivery_rate;
    put_sockaddr(vals + 18, &stats.local_addr);
    put_sockaddr(vals + 22, &stats.peer_addr);
    (*env)->SetLongArrayRegion(env, out, 0, 26, vals);
    return 0;
}

/*
 * nConnActivePathProbes: the active path's index in the top 16 bits and its total_pto_count in the low 48, packed in
 * one jlong (QuicheApi.connActivePathProbes), or -1 when no path is active. One crossing and no Java array, so a
 * timer wake that samples the path allocates nothing on either side.
 */
JNIEXPORT jlong JNICALL JNI_FN(nConnActivePathProbes)(JNIEnv *env, jclass cls, jlong conn) {
    quiche_path_stats stats;
    for (size_t index = 0;; index++) {
        memset(&stats, 0, sizeof(stats));
        if (quiche_conn_path_stats((const quiche_conn *)(uintptr_t)conn, index, &stats) < 0) return (jlong)-1;
        if (stats.active) {
            return (jlong)(((uint64_t)index << 48) | ((uint64_t)stats.total_pto_count & 0xFFFFFFFFFFFFULL));
        }
    }
}

/*
 * nConnPeerTransportParams slots (13), in quiche_transport_params declaration order:
 *   peer_max_idle_timeout, peer_max_udp_payload_size, peer_initial_max_data,
 *   peer_initial_max_stream_data_bidi_local, peer_initial_max_stream_data_bidi_remote,
 *   peer_initial_max_stream_data_uni, peer_initial_max_streams_bidi, peer_initial_max_streams_uni,
 *   peer_ack_delay_exponent, peer_max_ack_delay, peer_disable_active_migration(0/1),
 *   peer_active_conn_id_limit, peer_max_datagram_frame_size (signed; -1 == peer sent no
 *   max_datagram_frame_size, i.e. no DATAGRAM support).
 *
 * Returns JNI_FALSE with the array untouched when the handshake has not processed the peer's
 * transport parameters yet (PeerTransportParams.NotYetNegotiated).
 *
 * NOTE: reads the WHOLE struct, not just the disable_active_migration bool the migration path
 * dispatches on. Upstream quiche declares `TransportParams` without `#[repr(C)]` (its neighbours
 * `Stats` and `PathStats` both have it), so rustc reorders it and sinks that 1-byte bool past the two
 * fields following it — with sizeof unchanged at 104, which is why it went unnoticed for three
 * releases and silently disabled active migration on every backend that trusted this header. The
 * module's build patches `#[repr(C)]` on (0012-transport-params-repr.patch); exposing the neighbours is
 * what lets a Kotlin test assert them against configured values and catch a regression here.
 */
JNIEXPORT jboolean JNICALL JNI_FN(nConnPeerTransportParams)(
    JNIEnv *env, jclass cls, jlong conn, jlongArray out) {
    quiche_transport_params tp;
    memset(&tp, 0, sizeof(tp));
    if (!quiche_conn_peer_transport_params((const quiche_conn *)(uintptr_t)conn, &tp)) {
        return JNI_FALSE;
    }
    jlong vals[13];
    vals[0]  = (jlong)tp.peer_max_idle_timeout;
    vals[1]  = (jlong)tp.peer_max_udp_payload_size;
    vals[2]  = (jlong)tp.peer_initial_max_data;
    vals[3]  = (jlong)tp.peer_initial_max_stream_data_bidi_local;
    vals[4]  = (jlong)tp.peer_initial_max_stream_data_bidi_remote;
    vals[5]  = (jlong)tp.peer_initial_max_stream_data_uni;
    vals[6]  = (jlong)tp.peer_initial_max_streams_bidi;
    vals[7]  = (jlong)tp.peer_initial_max_streams_uni;
    vals[8]  = (jlong)tp.peer_ack_delay_exponent;
    vals[9]  = (jlong)tp.peer_max_ack_delay;
    vals[10] = (jlong)(tp.peer_disable_active_migration ? 1 : 0);
    vals[11] = (jlong)tp.peer_active_conn_id_limit;
    vals[12] = (jlong)tp.peer_max_datagram_frame_size;
    (*env)->SetLongArrayRegion(env, out, 0, 13, vals);
    return JNI_TRUE;
}

/* --- Unreliable datagrams (RFC 9221) --- */

JNIEXPORT void JNICALL JNI_FN(nConfigEnableDgram)(
    JNIEnv *env, jclass cls,
    jlong config, jboolean enabled, jlong recv_queue_len, jlong send_queue_len) {
    quiche_config_enable_dgram(
        (quiche_config *)(uintptr_t)config, (bool)enabled,
        (size_t)recv_queue_len, (size_t)send_queue_len);
}

JNIEXPORT jint JNICALL JNI_FN(nConnDgramSend)(
    JNIEnv *env, jclass cls, jlong conn, jlong buf, jint buf_len) {
    return (jint)quiche_conn_dgram_send(
        (quiche_conn *)(uintptr_t)conn,
        (const uint8_t *)(uintptr_t)buf, (size_t)buf_len);
}

JNIEXPORT jlong JNICALL JNI_FN(nConnDgramRecv)(
    JNIEnv *env, jclass cls, jlong conn, jlong buf, jint buf_len) {
    return (jlong)quiche_conn_dgram_recv(
        (quiche_conn *)(uintptr_t)conn,
        (uint8_t *)(uintptr_t)buf, (size_t)buf_len);
}

/* Every queued datagram matches: dgram_purge_outgoing drops them all. */
static bool purge_every_dgram(uint8_t *buf, size_t len) {
    (void)buf;
    (void)len;
    return true;
}

/* The datagrams quiche's send queue holds, not yet written into a packet. */
JNIEXPORT jlong JNICALL JNI_FN(nConnDgramSendQueueLen)(JNIEnv *env, jclass cls, jlong conn) {
    (void)env; (void)cls;
    return (jlong)quiche_conn_dgram_send_queue_len((quiche_conn *)(uintptr_t)conn);
}

/* Drops every datagram quiche's send queue holds; returns how many it held. */
JNIEXPORT jlong JNICALL JNI_FN(nConnDgramPurgeOutgoing)(JNIEnv *env, jclass cls, jlong conn) {
    (void)env; (void)cls;
    quiche_conn *c = (quiche_conn *)(uintptr_t)conn;
    ssize_t held = quiche_conn_dgram_send_queue_len(c);
    quiche_conn_dgram_purge_outgoing(c, purge_every_dgram);
    return (jlong)held;
}

/* The datagrams quiche's receive queue holds, not yet read. */
JNIEXPORT jlong JNICALL JNI_FN(nConnDgramRecvQueueLen)(JNIEnv *env, jclass cls, jlong conn) {
    (void)env; (void)cls;
    return (jlong)quiche_conn_dgram_recv_queue_len((quiche_conn *)(uintptr_t)conn);
}

JNIEXPORT jlong JNICALL JNI_FN(nConnDgramRecvFrontLen)(JNIEnv *env, jclass cls, jlong conn) {
    /* quiche FFI returns ssize_t -1 when the recv queue is empty, else the front datagram length. */
    return (jlong)quiche_conn_dgram_recv_front_len((quiche_conn *)(uintptr_t)conn);
}

JNIEXPORT jlong JNICALL JNI_FN(nConnDgramMaxWritableLen)(JNIEnv *env, jclass cls, jlong conn) {
    /* quiche FFI returns ssize_t -1 when datagrams are not negotiated, else the max writable length. */
    return (jlong)quiche_conn_dgram_max_writable_len((quiche_conn *)(uintptr_t)conn);
}

JNIEXPORT jboolean JNICALL JNI_FN(nConnIsEstablished)(JNIEnv *env, jclass cls, jlong conn) {
    return (jboolean)quiche_conn_is_established((const quiche_conn *)(uintptr_t)conn);
}

JNIEXPORT jboolean JNICALL JNI_FN(nConnIsClosed)(JNIEnv *env, jclass cls, jlong conn) {
    return (jboolean)quiche_conn_is_closed((const quiche_conn *)(uintptr_t)conn);
}

JNIEXPORT jboolean JNICALL JNI_FN(nConnIsDraining)(JNIEnv *env, jclass cls, jlong conn) {
    return (jboolean)quiche_conn_is_draining((const quiche_conn *)(uintptr_t)conn);
}

JNIEXPORT jboolean JNICALL JNI_FN(nConnIsTimedOut)(JNIEnv *env, jclass cls, jlong conn) {
    return (jboolean)quiche_conn_is_timed_out((const quiche_conn *)(uintptr_t)conn);
}

/* --- Session resumption and 0-RTT --- */

JNIEXPORT jint JNICALL JNI_FN(nConnSetSession)(
    JNIEnv *env, jclass cls, jlong conn, jlong buf, jint buf_len) {
    return (jint)quiche_conn_set_session(
        (quiche_conn *)(uintptr_t)conn, (const uint8_t *)(uintptr_t)buf, (size_t)buf_len);
}

/* The serialized session from the server's latest NewSessionTicket. 0 = none has arrived. */
JNIEXPORT jint JNICALL JNI_FN(nConnSession)(
    JNIEnv *env, jclass cls, jlong conn, jlong buf, jint buf_len) {
    return copy_conn_bytes(quiche_conn_session, conn, buf, buf_len);
}

/* --- NEW_TOKEN (patched-in exports, RFC 9000 §8.1.3) --- */

JNIEXPORT jint JNICALL JNI_FN(nConnSetToken)(
    JNIEnv *env, jclass cls, jlong conn, jlong buf, jint buf_len) {
    return (jint)quiche_conn_set_token(
        (quiche_conn *)(uintptr_t)conn, (const uint8_t *)(uintptr_t)buf, (size_t)buf_len);
}

JNIEXPORT jint JNICALL JNI_FN(nConnTakeNewToken)(
    JNIEnv *env, jclass cls, jlong conn, jlong buf, jint buf_len) {
    return (jint)quiche_conn_take_new_token(
        (quiche_conn *)(uintptr_t)conn, (uint8_t *)(uintptr_t)buf, (size_t)buf_len);
}

JNIEXPORT jint JNICALL JNI_FN(nConnSendNewToken)(
    JNIEnv *env, jclass cls, jlong conn, jlong buf, jint buf_len) {
    return (jint)quiche_conn_send_new_token(
        (quiche_conn *)(uintptr_t)conn, (const uint8_t *)(uintptr_t)buf, (size_t)buf_len);
}

JNIEXPORT jint JNICALL JNI_FN(nConnSetPeerAddressValidated)(JNIEnv *env, jclass cls, jlong conn) {
    return (jint)quiche_conn_set_peer_address_validated((quiche_conn *)(uintptr_t)conn);
}

JNIEXPORT jboolean JNICALL JNI_FN(nConnIsResumed)(JNIEnv *env, jclass cls, jlong conn) {
    return (jboolean)quiche_conn_is_resumed((const quiche_conn *)(uintptr_t)conn);
}

JNIEXPORT jboolean JNICALL JNI_FN(nConnIsInEarlyData)(JNIEnv *env, jclass cls, jlong conn) {
    return (jboolean)quiche_conn_is_in_early_data((const quiche_conn *)(uintptr_t)conn);
}

JNIEXPORT jint JNICALL JNI_FN(nConnEarlyDataReason)(JNIEnv *env, jclass cls, jlong conn) {
    return (jint)quiche_conn_early_data_reason((const quiche_conn *)(uintptr_t)conn);
}

JNIEXPORT void JNICALL JNI_FN(nConnResetStreamsOnEarlyDataReject)(JNIEnv *env, jclass cls, jlong conn) {
    quiche_conn_reset_streams_on_early_data_reject((quiche_conn *)(uintptr_t)conn);
}

JNIEXPORT jboolean JNICALL JNI_FN(nConnIsHandshakeConfirmed)(JNIEnv *env, jclass cls, jlong conn) {
    return (jboolean)quiche_conn_is_handshake_confirmed((const quiche_conn *)(uintptr_t)conn);
}

JNIEXPORT jboolean JNICALL JNI_FN(nConnInitiateKeyUpdate)(JNIEnv *env, jclass cls, jlong conn) {
    return (jboolean)quiche_conn_initiate_key_update((quiche_conn *)(uintptr_t)conn);
}

JNIEXPORT jlong JNICALL JNI_FN(nConnKeyUpdates)(JNIEnv *env, jclass cls, jlong conn) {
    return (jlong)quiche_conn_key_updates((const quiche_conn *)(uintptr_t)conn);
}

JNIEXPORT jboolean JNICALL JNI_FN(nConnStreamDataUnacknowledged)(JNIEnv *env, jclass cls, jlong conn) {
    return (jboolean)quiche_conn_stream_data_unacknowledged((const quiche_conn *)(uintptr_t)conn);
}

JNIEXPORT jlong JNICALL JNI_FN(nConnStreamSendCount)(JNIEnv *env, jclass cls, jlong conn, jlong stream, jint which) {
    return (jlong)quiche_conn_stream_send_count((const quiche_conn *)(uintptr_t)conn, (uint64_t)stream, (uint32_t)which);
}

JNIEXPORT jlong JNICALL JNI_FN(nConnRecvGaps)(JNIEnv *env, jclass cls, jlong conn) {
    return (jlong)quiche_conn_recv_gaps((const quiche_conn *)(uintptr_t)conn);
}

JNIEXPORT jlong JNICALL JNI_FN(nConnSkippedNumbers)(JNIEnv *env, jclass cls, jlong conn) {
    return (jlong)quiche_conn_skipped_numbers((const quiche_conn *)(uintptr_t)conn);
}

JNIEXPORT jlong JNICALL JNI_FN(nConnRecvRoom)(JNIEnv *env, jclass cls, jlong conn) {
    return (jlong)quiche_conn_recv_room((const quiche_conn *)(uintptr_t)conn);
}

JNIEXPORT jlong JNICALL JNI_FN(nConnTimeoutAsNanos)(JNIEnv *env, jclass cls, jlong conn) {
    return (jlong)quiche_conn_timeout_as_nanos((const quiche_conn *)(uintptr_t)conn);
}

JNIEXPORT void JNICALL JNI_FN(nConnOnTimeout)(JNIEnv *env, jclass cls, jlong conn) {
    quiche_conn_on_timeout((quiche_conn *)(uintptr_t)conn);
}

/* Caller-clock (RFC §6.1): pin/release this thread's virtual clock in the patched libquiche. Thread-local,
   no conn handle. Simulation-only — never called on production paths. */
JNIEXPORT void JNICALL JNI_FN(nSetVirtualTimeNanos)(JNIEnv *env, jclass cls, jlong nanos) {
    quiche_set_virtual_time_nanos((uint64_t)nanos);
}

JNIEXPORT void JNICALL JNI_FN(nClearVirtualTime)(JNIEnv *env, jclass cls) {
    quiche_clear_virtual_time();
}

/* Monotonic pin: production. The loop's one clock read per pass becomes libquiche's clock on this thread. */
JNIEXPORT jint JNICALL JNI_FN(nPinMonotonicTimeNanos)(JNIEnv *env, jclass cls, jlong nanos) {
    return (jint)quiche_pin_monotonic_time_nanos((uint64_t)nanos);
}

JNIEXPORT jlong JNICALL JNI_FN(nConnSendAckEliciting)(JNIEnv *env, jclass cls, jlong conn) {
    /* Schedules a PING on the active path; emitted by the next send(). Returns 0 on success or a
       negative quiche error code. */
    return (jlong)quiche_conn_send_ack_eliciting((quiche_conn *)(uintptr_t)conn);
}

JNIEXPORT void JNICALL JNI_FN(nConfigSetInitialRtt)(
    JNIEnv *env, jclass cls, jlong config, jlong nanos) {
    /* patched-in export */
    quiche_config_set_initial_rtt((quiche_config *)(uintptr_t)config, (uint64_t)nanos);
}

JNIEXPORT void JNICALL JNI_FN(nConnSetHandshakePtoCeiling)(
    JNIEnv *env, jclass cls, jlong conn, jlong first_nanos, jint growth, jlong max_nanos) {
    /* patched-in export; a first ceiling of 0 removes the ceiling */
    quiche_conn_set_handshake_pto_ceiling(
        (quiche_conn *)(uintptr_t)conn, (uint64_t)first_nanos, (uint32_t)growth, (uint64_t)max_nanos);
}

JNIEXPORT jboolean JNICALL JNI_FN(nConnHandshakePtoCeilingHeld)(JNIEnv *env, jclass cls, jlong conn) {
    /* patched-in export */
    return (jboolean)quiche_conn_handshake_pto_ceiling_held((const quiche_conn *)(uintptr_t)conn);
}

JNIEXPORT jlong JNICALL JNI_FN(nConnProbeNow)(JNIEnv *env, jclass cls, jlong conn) {
    /* Queues the PTO's probes for the next send(), past the congestion window (patched-in export).
       Returns 0 on success or a negative quiche error code. */
    return (jlong)quiche_conn_probe_now((quiche_conn *)(uintptr_t)conn);
}

JNIEXPORT jlong JNICALL JNI_FN(nConnPathAnswers)(JNIEnv *env, jclass cls, jlong conn, jint which) {
    return (jlong)quiche_conn_path_answers((const quiche_conn *)(uintptr_t)conn, (uint32_t)which);
}

JNIEXPORT jlong JNICALL JNI_FN(nConnRequeuePath)(
    JNIEnv *env, jclass cls,
    jlong conn, jlong local_addr, jint local_len,
    jlong peer_addr, jint peer_len) {
    /* The path carries nothing more: what it owes is resent from the active path (patched-in export).
       Returns the number of frames moved or a negative quiche error code. */
    return (jlong)quiche_conn_requeue_path(
        (quiche_conn *)(uintptr_t)conn,
        (const struct sockaddr *)(uintptr_t)local_addr, (socklen_t)local_len,
        (const struct sockaddr *)(uintptr_t)peer_addr, (socklen_t)peer_len);
}

JNIEXPORT jint JNICALL JNI_FN(nConnPathState)(
    JNIEnv *env, jclass cls,
    jlong conn, jlong local_addr, jint local_len,
    jlong peer_addr, jint peer_len) {
    /* What quiche holds of the path at local/peer (patched-in export); see quiche.h for the values. */
    return (jint)quiche_conn_path_state(
        (const quiche_conn *)(uintptr_t)conn,
        (const struct sockaddr *)(uintptr_t)local_addr, (socklen_t)local_len,
        (const struct sockaddr *)(uintptr_t)peer_addr, (socklen_t)peer_len);
}

JNIEXPORT jint JNICALL JNI_FN(nConnRetirePathDcid)(
    JNIEnv *env, jclass cls,
    jlong conn, jlong local_addr, jint local_len,
    jlong peer_addr, jint peer_len) {
    /* Retires the destination id the path at local/peer uses now (patched-in export).
       Returns 0, QUICHE_ERR_DONE when the path holds none, or a negative quiche error code. */
    return (jint)quiche_conn_retire_path_dcid(
        (quiche_conn *)(uintptr_t)conn,
        (const struct sockaddr *)(uintptr_t)local_addr, (socklen_t)local_len,
        (const struct sockaddr *)(uintptr_t)peer_addr, (socklen_t)peer_len);
}

JNIEXPORT jint JNICALL JNI_FN(nConnClose)(
    JNIEnv *env, jclass cls,
    jlong conn, jboolean app, jlong err, jlong reason_addr, jint reason_len) {
    return (jint)quiche_conn_close(
        (quiche_conn *)(uintptr_t)conn, (bool)app, (uint64_t)err,
        (const uint8_t *)(uintptr_t)reason_addr, (size_t)reason_len);
}

/* Enable qlog tracing to a file (diagnostics only, env-gated by the driver). The three jstrings
 * are read with GetStringUTFChars and released after the call; a NULL from GetStringUTFChars
 * (OOM, with a pending exception) fails closed (returns false) after releasing what was acquired. */
JNIEXPORT jboolean JNICALL JNI_FN(nConnSetQlogPath)(
    JNIEnv *env, jclass cls,
    jlong conn, jstring path, jstring title, jstring desc) {
    const char *c_path = (*env)->GetStringUTFChars(env, path, NULL);
    const char *c_title = (*env)->GetStringUTFChars(env, title, NULL);
    const char *c_desc = (*env)->GetStringUTFChars(env, desc, NULL);
    jboolean result = JNI_FALSE;
    if (c_path != NULL && c_title != NULL && c_desc != NULL) {
        result = quiche_conn_set_qlog_path(
            (quiche_conn *)(uintptr_t)conn, c_path, c_title, c_desc)
            ? JNI_TRUE : JNI_FALSE;
    }
    if (c_desc != NULL) (*env)->ReleaseStringUTFChars(env, desc, c_desc);
    if (c_title != NULL) (*env)->ReleaseStringUTFChars(env, title, c_title);
    if (c_path != NULL) (*env)->ReleaseStringUTFChars(env, path, c_path);
    return result;
}

/* Install the TLS key-log callback on a config. Writes nothing until a connection names a file. */
JNIEXPORT void JNICALL JNI_FN(nConfigLogKeys)(
    JNIEnv *env, jclass cls, jlong config) {
    quiche_config_log_keys((quiche_config *)(uintptr_t)config);
}

JNIEXPORT jlong JNICALL JNI_FN(nConnQlogBytes)(JNIEnv *env, jclass cls, jlong conn) {
    return (jlong)quiche_conn_qlog_bytes((const quiche_conn *)(uintptr_t)conn);
}

JNIEXPORT void JNICALL JNI_FN(nConnQlogWriteThrough)(JNIEnv *env, jclass cls, jlong conn) {
    quiche_conn_qlog_write_through((quiche_conn *)(uintptr_t)conn);
}

JNIEXPORT jboolean JNICALL JNI_FN(nQlogSync)(JNIEnv *env, jclass cls) {
    return quiche_qlog_sync() ? JNI_TRUE : JNI_FALSE;
}

/* Append a connection's TLS secrets (SSLKEYLOGFILE format) to a file. Same string contract as
 * nConnSetQlogPath: a NULL from GetStringUTFChars fails closed. */
JNIEXPORT jboolean JNICALL JNI_FN(nConnSetKeylogPath)(
    JNIEnv *env, jclass cls, jlong conn, jstring path) {
    const char *c_path = (*env)->GetStringUTFChars(env, path, NULL);
    if (c_path == NULL) return JNI_FALSE;
    jboolean result = quiche_conn_set_keylog_path((quiche_conn *)(uintptr_t)conn, c_path)
        ? JNI_TRUE : JNI_FALSE;
    (*env)->ReleaseStringUTFChars(env, path, c_path);
    return result;
}

/* --- Path migration --- */

/* Packs quiche_conn_probe_path's (seq, rc) pair into a single jlong exactly as nConnMigrate does
   below: on success the result is (jlong)seq (>= 0), on failure it is (jlong)rc (< 0). The sequence
   number is the DCID quiche just linked to the probed path, and the caller owes it a
   quiche_conn_retire_dcid once that path stops being used — see ProbeOutcome (#447). */
JNIEXPORT jlong JNICALL JNI_FN(nConnProbePath)(
    JNIEnv *env, jclass cls,
    jlong conn, jlong local_addr, jint local_len,
    jlong peer_addr, jint peer_len) {
    uint64_t seq = 0;
    int rc = quiche_conn_probe_path(
        (quiche_conn *)(uintptr_t)conn,
        (const struct sockaddr *)(uintptr_t)local_addr, (socklen_t)local_len,
        (const struct sockaddr *)(uintptr_t)peer_addr, (socklen_t)peer_len,
        &seq);
    if (rc == 0) return (jlong)seq;
    return (jlong)rc;
}

/* Multipath (RFC 10069): each a plain forward. The ones that answer a jlong answer a number from 0 up or a negative quiche error. */
JNIEXPORT jint JNICALL JNI_FN(nConfigOfferMultipath)(
    JNIEnv *env, jclass cls,
    jlong config, jint largest) {
    return (jint)quiche_config_offer_multipath(
        (quiche_config *)(uintptr_t)config,
        (uint32_t)largest);
}

JNIEXPORT jlong JNICALL JNI_FN(nConnMaxPathId)(
    JNIEnv *env, jclass cls,
    jlong conn) {
    return (jlong)quiche_conn_max_path_id(
        (const quiche_conn *)(uintptr_t)conn);
}

JNIEXPORT jlong JNICALL JNI_FN(nConnScidsLeftOnPath)(
    JNIEnv *env, jclass cls,
    jlong conn, jint path) {
    return (jlong)quiche_conn_scids_left_on_path(
        (const quiche_conn *)(uintptr_t)conn,
        (uint32_t)path);
}

JNIEXPORT jlong JNICALL JNI_FN(nConnNewScidOnPath)(
    JNIEnv *env, jclass cls,
    jlong conn, jint path, jlong scid_addr, jint scid_len, jlong reset_token_addr) {
    return (jlong)quiche_conn_new_scid_on_path(
        (quiche_conn *)(uintptr_t)conn,
        (uint32_t)path,
        (const uint8_t *)(uintptr_t)scid_addr,
        (size_t)scid_len,
        (const uint8_t *)(uintptr_t)reset_token_addr);
}

JNIEXPORT jlong JNICALL JNI_FN(nConnOpenPath)(
    JNIEnv *env, jclass cls,
    jlong conn, jlong local_addr, jint local_len, jlong peer_addr, jint peer_len, jlong initial_rtt_nanos) {
    return (jlong)quiche_conn_open_path(
        (quiche_conn *)(uintptr_t)conn,
        (const struct sockaddr *)(uintptr_t)local_addr,
        (socklen_t)local_len,
        (const struct sockaddr *)(uintptr_t)peer_addr,
        (socklen_t)peer_len,
        (uint64_t)initial_rtt_nanos);
}

JNIEXPORT jint JNICALL JNI_FN(nConnCarryOnPath)(
    JNIEnv *env, jclass cls,
    jlong conn, jlong path) {
    return (jint)quiche_conn_carry_on_path(
        (quiche_conn *)(uintptr_t)conn,
        (int64_t)path);
}

JNIEXPORT jint JNICALL JNI_FN(nConnAbandonPath)(
    JNIEnv *env, jclass cls,
    jlong conn, jint path, jlong error_code) {
    return (jint)quiche_conn_abandon_path(
        (quiche_conn *)(uintptr_t)conn,
        (uint32_t)path,
        (uint64_t)error_code);
}

JNIEXPORT jint JNICALL JNI_FN(nConnSetPathWish)(
    JNIEnv *env, jclass cls,
    jlong conn, jint path, jboolean backup) {
    return (jint)quiche_conn_set_path_backup(
        (quiche_conn *)(uintptr_t)conn,
        (uint32_t)path,
        (bool)backup);
}

JNIEXPORT jint JNICALL JNI_FN(nConnAnswerWhereAsked)(
    JNIEnv *env, jclass cls, jlong conn) {
    return (jint)quiche_conn_answer_where_asked((quiche_conn *)(uintptr_t)conn);
}

JNIEXPORT jint JNICALL JNI_FN(nConnPaths)(
    JNIEnv *env, jclass cls,
    jlong conn, jlong out, jint max_paths) {
    return (jint)quiche_conn_paths(
        (const quiche_conn *)(uintptr_t)conn,
        (uint64_t *)(uintptr_t)out,
        (size_t)max_paths);
}

/* quiche_conn_probe_path_with, packed as nConnProbePath: (jlong)seq on success, (jlong)rc on failure. */
JNIEXPORT jlong JNICALL JNI_FN(nConnProbePathWith)(
    JNIEnv *env, jclass cls,
    jlong conn, jlong local_addr, jint local_len,
    jlong peer_addr, jint peer_len, jlong initial_rtt_ns) {
    uint64_t seq = 0;
    int rc = quiche_conn_probe_path_with(
        (quiche_conn *)(uintptr_t)conn,
        (const struct sockaddr *)(uintptr_t)local_addr, (socklen_t)local_len,
        (const struct sockaddr *)(uintptr_t)peer_addr, (socklen_t)peer_len,
        (uint64_t)initial_rtt_ns, &seq);
    if (rc == 0) return (jlong)seq;
    return (jlong)rc;
}

JNIEXPORT jint JNICALL JNI_FN(nConnNewScid)(
    JNIEnv *env, jclass cls,
    jlong conn, jlong scid_addr, jint scid_len,
    jlong reset_token_addr, jboolean retire_if_needed, jlong seq_out) {
    return (jint)quiche_conn_new_scid(
        (quiche_conn *)(uintptr_t)conn,
        (const uint8_t *)(uintptr_t)scid_addr, (size_t)scid_len,
        (const uint8_t *)(uintptr_t)reset_token_addr,
        (bool)retire_if_needed,
        (uint64_t *)(uintptr_t)seq_out);
}

/* Packs the (seq, rc) pair quiche_conn_migrate returns via out-param + return code into a
   single jlong: on success (rc == 0) the result is (jlong)seq (always >= 0 — a u64 in principle,
   but real DCID sequence numbers are tiny in practice, so a negative jlong is unambiguously the
   rc < 0 error case below); on failure the result is (jlong)rc (< 0). Mirrors nConnStreamRecv's
   single-value packing above, just without needing a bit to spare. */
JNIEXPORT jlong JNICALL JNI_FN(nConnMigrate)(
    JNIEnv *env, jclass cls,
    jlong conn, jlong local_addr, jint local_len,
    jlong peer_addr, jint peer_len) {
    uint64_t seq = 0;
    int rc = quiche_conn_migrate(
        (quiche_conn *)(uintptr_t)conn,
        (const struct sockaddr *)(uintptr_t)local_addr, (socklen_t)local_len,
        (const struct sockaddr *)(uintptr_t)peer_addr, (socklen_t)peer_len,
        &seq);
    if (rc == 0) return (jlong)seq;
    return (jlong)rc;
}

JNIEXPORT jint JNICALL JNI_FN(nConnMigrateSource)(
    JNIEnv *env, jclass cls,
    jlong conn, jlong local_addr, jint local_len, jlong seq_out) {
    return (jint)quiche_conn_migrate_source(
        (quiche_conn *)(uintptr_t)conn,
        (const struct sockaddr *)(uintptr_t)local_addr, (socklen_t)local_len,
        (uint64_t *)(uintptr_t)seq_out);
}

JNIEXPORT jlong JNICALL JNI_FN(nConnAvailableDcids)(JNIEnv *env, jclass cls, jlong conn) {
    return (jlong)quiche_conn_available_dcids((const quiche_conn *)(uintptr_t)conn);
}

JNIEXPORT jint JNICALL JNI_FN(nConnRetireDcid)(JNIEnv *env, jclass cls, jlong conn, jlong dcid_seq) {
    return (jint)quiche_conn_retire_dcid((quiche_conn *)(uintptr_t)conn, (uint64_t)dcid_seq);
}

JNIEXPORT jlong JNICALL JNI_FN(nConnScidsLeft)(JNIEnv *env, jclass cls, jlong conn) {
    return (jlong)quiche_conn_scids_left((quiche_conn *)(uintptr_t)conn);
}

JNIEXPORT jint JNICALL JNI_FN(nConnRetiredScids)(JNIEnv *env, jclass cls, jlong conn) {
    return (jint)quiche_conn_retired_scids((const quiche_conn *)(uintptr_t)conn);
}

/* Drains quiche's retired source connection IDs into `out` as `max_ids` slots of
   1 + QUICHE_MAX_CONN_ID_LEN bytes: length byte, then that many id bytes. Returns the count written.

   quiche_conn_retired_scid_iter DRAINS -- every id it yields is gone from quiche's list -- so the
   loop must run to completion even once the buffer is full, or the iterator's remaining ids would be
   freed without this side ever seeing them.

   Returns the number the iterator YIELDED, not the number written: `min(returned, max_ids)` slots are
   valid, and a return greater than `max_ids` says exactly how many were lost. One non-negative count
   with one meaning -- the caller sizes `out` from nConnRetiredScids on the same (single) connection
   thread, so a short buffer is unreachable, and this makes it inspectable rather than silent if that
   assumption ever breaks. */
JNIEXPORT jint JNICALL JNI_FN(nConnDrainRetiredScids)(
    JNIEnv *env, jclass cls,
    jlong conn, jlong out, jint max_ids) {
    quiche_connection_id_iter *it =
        quiche_conn_retired_scid_iter((quiche_conn *)(uintptr_t)conn);
    if (it == NULL) return 0;

    uint8_t *dst = (uint8_t *)(uintptr_t)out;
    const uint8_t *cid = NULL;
    size_t cid_len = 0;
    jint yielded = 0;

    while (quiche_connection_id_iter_next(it, &cid, &cid_len)) {
        if (yielded < max_ids && cid != NULL && cid_len <= QUICHE_MAX_CONN_ID_LEN) {
            uint8_t *slot = dst + (size_t)yielded * (1 + QUICHE_MAX_CONN_ID_LEN);
            slot[0] = (uint8_t)cid_len;
            memcpy(slot + 1, cid, cid_len);
        }
        yielded++;
    }

    quiche_connection_id_iter_free(it);
    return yielded;
}

/* How many source connection IDs quiche currently considers active (quiche_conn_active_scids).

   The READ counterpart to nConnRetiredScids. Together with nConnReadSourceIds this is the half of
   quiche's CID API this project never called: we issue CIDs and learn about retirements, but never
   ask quiche what it believes the live set IS -- so our routing table could diverge from it with
   nothing to notice (DitchOoM/socket#437, #395, #447). */
JNIEXPORT jint JNICALL JNI_FN(nConnActiveScids)(JNIEnv *env, jclass cls, jlong conn) {
    return (jint)quiche_conn_active_scids((quiche_conn *)(uintptr_t)conn);
}

/* The facts a client's push-out of its own ids is decided on (patched-in quiche_conn_socket_own_ids), packed in
   one jlong: see quiche.h. */
JNIEXPORT jlong JNICALL JNI_FN(nConnOwnIds)(JNIEnv *env, jclass cls, jlong conn) {
    return (jlong)quiche_conn_socket_own_ids((const quiche_conn *)(uintptr_t)conn);
}

/* Copies quiche's CURRENT source connection IDs into `out` as `max_ids` slots of
   1 + QUICHE_MAX_CONN_ID_LEN bytes: length byte, then that many id bytes. Returns the count yielded.

   Unlike nConnDrainRetiredScids this does NOT drain -- quiche_conn_source_ids is a plain read, so
   calling it is side-effect free and repeatable. That difference is the whole point of the separate
   name: a caller that treated this as draining would be wrong in the safe direction, but a caller
   that treated the drain as a read would silently lose ids forever.

   Same "return what was YIELDED, not what was written" contract as the drain, for the same reason:
   `min(returned, max_ids)` slots are valid, and a larger return says exactly how many did not fit. */
JNIEXPORT jint JNICALL JNI_FN(nConnReadSourceIds)(
    JNIEnv *env, jclass cls,
    jlong conn, jlong out, jint max_ids) {
    quiche_connection_id_iter *it =
        quiche_conn_source_ids((quiche_conn *)(uintptr_t)conn);
    if (it == NULL) return 0;

    uint8_t *dst = (uint8_t *)(uintptr_t)out;
    const uint8_t *cid = NULL;
    size_t cid_len = 0;
    jint yielded = 0;

    while (quiche_connection_id_iter_next(it, &cid, &cid_len)) {
        if (yielded < max_ids && cid != NULL && cid_len <= QUICHE_MAX_CONN_ID_LEN) {
            uint8_t *slot = dst + (size_t)yielded * (1 + QUICHE_MAX_CONN_ID_LEN);
            slot[0] = (uint8_t)cid_len;
            memcpy(slot + 1, cid, cid_len);
        }
        yielded++;
    }

    quiche_connection_id_iter_free(it);
    return yielded;
}

JNIEXPORT jint JNICALL JNI_FN(nConnPathEventNext)(
    JNIEnv *env, jclass cls,
    jlong conn, jlong local_out, jlong local_len_out,
    jlong peer_out, jlong peer_len_out) {
    quiche_path_event *ev = quiche_conn_path_event_next((quiche_conn *)(uintptr_t)conn);
    if (!ev) return -1;
    int t = quiche_path_event_type(ev);
    switch (t) {
        case 0:
            quiche_path_event_new(ev,
                (struct sockaddr_storage *)(uintptr_t)local_out, (socklen_t *)(uintptr_t)local_len_out,
                (struct sockaddr_storage *)(uintptr_t)peer_out, (socklen_t *)(uintptr_t)peer_len_out);
            break;
        case 1:
            quiche_path_event_validated(ev,
                (struct sockaddr_storage *)(uintptr_t)local_out, (socklen_t *)(uintptr_t)local_len_out,
                (struct sockaddr_storage *)(uintptr_t)peer_out, (socklen_t *)(uintptr_t)peer_len_out);
            break;
        case 2:
            quiche_path_event_failed_validation(ev,
                (struct sockaddr_storage *)(uintptr_t)local_out, (socklen_t *)(uintptr_t)local_len_out,
                (struct sockaddr_storage *)(uintptr_t)peer_out, (socklen_t *)(uintptr_t)peer_len_out);
            break;
        case 3:
            quiche_path_event_closed(ev,
                (struct sockaddr_storage *)(uintptr_t)local_out, (socklen_t *)(uintptr_t)local_len_out,
                (struct sockaddr_storage *)(uintptr_t)peer_out, (socklen_t *)(uintptr_t)peer_len_out);
            break;
        case 5:
            quiche_path_event_peer_migrated(ev,
                (struct sockaddr_storage *)(uintptr_t)local_out, (socklen_t *)(uintptr_t)local_len_out,
                (struct sockaddr_storage *)(uintptr_t)peer_out, (socklen_t *)(uintptr_t)peer_len_out);
            break;
        case 4:
            /* ReusedSourceConnectionId: extra old/new-tuple + CID-seq fields out of scope; surface no addresses. */
            *(socklen_t *)(uintptr_t)local_len_out = 0;
            *(socklen_t *)(uintptr_t)peer_len_out = 0;
            break;
        case 6: {
            /* PmtuUpdated: the new PMTU is not surfaced; quiche already sizes its own sends by it. */
            size_t pmtu;
            quiche_path_event_pmtu_updated(ev,
                (struct sockaddr_storage *)(uintptr_t)local_out, (socklen_t *)(uintptr_t)local_len_out,
                (struct sockaddr_storage *)(uintptr_t)peer_out, (socklen_t *)(uintptr_t)peer_len_out,
                &pmtu);
            break;
        }
    }
    quiche_path_event_free(ev);
    return (jint)t;
}

/* --- Server-side --- */

JNIEXPORT jint JNICALL JNI_FN(nConfigLoadCertChainFromPemFile)(
    JNIEnv *env, jclass cls, jlong config, jlong path_addr) {
    return (jint)quiche_config_load_cert_chain_from_pem_file(
        (quiche_config *)(uintptr_t)config,
        (const char *)(uintptr_t)path_addr);
}

JNIEXPORT jint JNICALL JNI_FN(nConfigLoadPrivKeyFromPemFile)(
    JNIEnv *env, jclass cls, jlong config, jlong path_addr) {
    return (jint)quiche_config_load_priv_key_from_pem_file(
        (quiche_config *)(uintptr_t)config,
        (const char *)(uintptr_t)path_addr);
}

JNIEXPORT jint JNICALL JNI_FN(nConfigUsePemIdentity)(
    JNIEnv *env, jclass cls, jlong config, jlong chain_addr, jint chain_len,
    jlong key_addr, jint key_len) {
    return (jint)quiche_config_use_pem_identity(
        (quiche_config *)(uintptr_t)config,
        (const uint8_t *)(uintptr_t)chain_addr, (size_t)chain_len,
        (const uint8_t *)(uintptr_t)key_addr, (size_t)key_len);
}

JNIEXPORT jint JNICALL JNI_FN(nConfigUsePkcs12Identity)(
    JNIEnv *env, jclass cls, jlong config, jlong store_addr, jint store_len,
    jlong password_addr) {
    return (jint)quiche_config_use_pkcs12_identity(
        (quiche_config *)(uintptr_t)config,
        (const uint8_t *)(uintptr_t)store_addr, (size_t)store_len,
        (const char *)(uintptr_t)password_addr);
}

JNIEXPORT jint JNICALL JNI_FN(nConfigLoadVerifyLocationsFromFile)(
    JNIEnv *env, jclass cls, jlong config, jlong path_addr) {
    return (jint)quiche_config_load_verify_locations_from_file(
        (quiche_config *)(uintptr_t)config,
        (const char *)(uintptr_t)path_addr);
}

JNIEXPORT jint JNICALL JNI_FN(nConfigLoadVerifyLocationsFromDirectory)(
    JNIEnv *env, jclass cls, jlong config, jlong path_addr) {
    return (jint)quiche_config_load_verify_locations_from_directory(
        (quiche_config *)(uintptr_t)config,
        (const char *)(uintptr_t)path_addr);
}

JNIEXPORT jint JNICALL JNI_FN(nHeaderInfo)(
    JNIEnv *env, jclass cls,
    jlong buf, jint buf_len, jint dcil,
    jlong version_out, jlong type_out,
    jlong scid_out, jlong scid_len_out,
    jlong dcid_out, jlong dcid_len_out,
    jlong token_out, jlong token_len_out) {
    return (jint)quiche_header_info(
        (const uint8_t *)(uintptr_t)buf, (size_t)buf_len, (size_t)dcil,
        (uint32_t *)(uintptr_t)version_out, (uint8_t *)(uintptr_t)type_out,
        (uint8_t *)(uintptr_t)scid_out, (size_t *)(uintptr_t)scid_len_out,
        (uint8_t *)(uintptr_t)dcid_out, (size_t *)(uintptr_t)dcid_len_out,
        (uint8_t *)(uintptr_t)token_out, (size_t *)(uintptr_t)token_len_out);
}

JNIEXPORT jlong JNICALL JNI_FN(nAccept)(
    JNIEnv *env, jclass cls,
    jlong scid_addr, jint scid_len,
    jlong odcid_addr, jint odcid_len,
    jlong local_addr, jint local_addr_len,
    jlong peer_addr, jint peer_addr_len,
    jlong config) {
    return (jlong)(uintptr_t)quiche_accept(
        (const uint8_t *)(uintptr_t)scid_addr, (size_t)scid_len,
        odcid_addr ? (const uint8_t *)(uintptr_t)odcid_addr : NULL, (size_t)odcid_len,
        (const struct sockaddr *)(uintptr_t)local_addr, (socklen_t)local_addr_len,
        (const struct sockaddr *)(uintptr_t)peer_addr, (socklen_t)peer_addr_len,
        (quiche_config *)(uintptr_t)config);
}

JNIEXPORT jint JNICALL JNI_FN(nNegotiateVersion)(
    JNIEnv *env, jclass cls,
    jlong scid_addr, jint scid_len,
    jlong dcid_addr, jint dcid_len,
    jlong out_addr, jint out_len) {
    return (jint)quiche_negotiate_version(
        (const uint8_t *)(uintptr_t)scid_addr, (size_t)scid_len,
        (const uint8_t *)(uintptr_t)dcid_addr, (size_t)dcid_len,
        (uint8_t *)(uintptr_t)out_addr, (size_t)out_len);
}

JNIEXPORT jint JNICALL JNI_FN(nRetry)(
    JNIEnv *env, jclass cls,
    jlong scid_addr, jint scid_len,
    jlong dcid_addr, jint dcid_len,
    jlong new_scid_addr, jint new_scid_len,
    jlong token_addr, jint token_len,
    jint version,
    jlong out_addr, jint out_len) {
    return (jint)quiche_retry(
        (const uint8_t *)(uintptr_t)scid_addr, (size_t)scid_len,
        (const uint8_t *)(uintptr_t)dcid_addr, (size_t)dcid_len,
        (const uint8_t *)(uintptr_t)new_scid_addr, (size_t)new_scid_len,
        (const uint8_t *)(uintptr_t)token_addr, (size_t)token_len,
        (uint32_t)version,
        (uint8_t *)(uintptr_t)out_addr, (size_t)out_len);
}

JNIEXPORT jint JNICALL JNI_FN(nRefuse)(
    JNIEnv *env, jclass cls,
    jlong scid_addr, jint scid_len,
    jlong dcid_addr, jint dcid_len,
    jint version, jlong error_code,
    jlong out_addr, jint out_len) {
    return (jint)quiche_refuse(
        (const uint8_t *)(uintptr_t)scid_addr, (size_t)scid_len,
        (const uint8_t *)(uintptr_t)dcid_addr, (size_t)dcid_len,
        (uint32_t)version, (uint64_t)error_code,
        (uint8_t *)(uintptr_t)out_addr, (size_t)out_len);
}

/* --- Stream iteration --- */

JNIEXPORT jlong JNICALL JNI_FN(nConnReadable)(JNIEnv *env, jclass cls, jlong conn) {
    return (jlong)(uintptr_t)quiche_conn_readable((const quiche_conn *)(uintptr_t)conn);
}

JNIEXPORT jlong JNICALL JNI_FN(nConnWritable)(JNIEnv *env, jclass cls, jlong conn) {
    return (jlong)(uintptr_t)quiche_conn_writable((const quiche_conn *)(uintptr_t)conn);
}

JNIEXPORT jlong JNICALL JNI_FN(nConnStreamWritableNext)(JNIEnv *env, jclass cls, jlong conn) {
    return (jlong)quiche_conn_stream_writable_next((quiche_conn *)(uintptr_t)conn);
}

JNIEXPORT jlong JNICALL JNI_FN(nStreamIterNext)(
    JNIEnv *env, jclass cls, jlong iter) {
    uint64_t stream_id;
    bool has_next = quiche_stream_iter_next(
        (quiche_stream_iter *)(uintptr_t)iter, &stream_id);
    return has_next ? (jlong)stream_id : -1;
}

JNIEXPORT void JNICALL JNI_FN(nStreamIterFree)(JNIEnv *env, jclass cls, jlong iter) {
    quiche_stream_iter_free((quiche_stream_iter *)(uintptr_t)iter);
}

/* --- RecvInfo / SendInfo helpers --- */

/* The struct OWNS its sockaddr bytes: we allocate the quiche_recv_info followed by inline
 * storage for the `from` and `to` sockaddrs and copy the caller's bytes in, so quiche_conn_recv
 * dereferences memory this allocation owns — NOT the caller's separately-managed buffers. On the
 * JVM those `from`/`to` buffers are DirectByteBuffers that the GC's Cleaner (or an explicit free
 * during cache eviction / connection teardown) can release while a queued packet still references
 * the recv_info, which made quiche read freed/unmapped memory in std_addr_from_c (intermittent
 * SIGSEGV under connection churn). from/to are immutable for a given recv_info, so copying once at
 * creation is sufficient. The struct (32 bytes, 8-aligned) is followed by 4-aligned sockaddr copies
 * (from_len/to_len are 16 or 28). nRecvInfoFree frees the single allocation. */
JNIEXPORT jlong JNICALL JNI_FN(nRecvInfoNew)(
    JNIEnv *env, jclass cls,
    jlong from_addr, jint from_len, jlong to_addr, jint to_len) {
    size_t total = sizeof(quiche_recv_info) + (size_t)from_len + (size_t)to_len;
    quiche_recv_info *info = (quiche_recv_info *)calloc(1, total);
    if (!info) return 0;
    unsigned char *storage = (unsigned char *)info + sizeof(quiche_recv_info);
    memcpy(storage, (const void *)(uintptr_t)from_addr, (size_t)from_len);
    memcpy(storage + from_len, (const void *)(uintptr_t)to_addr, (size_t)to_len);
    info->from = (struct sockaddr *)storage;
    info->from_len = (socklen_t)from_len;
    info->to = (struct sockaddr *)(storage + from_len);
    info->to_len = (socklen_t)to_len;
    return (jlong)(uintptr_t)info;
}

JNIEXPORT void JNICALL JNI_FN(nRecvInfoFree)(JNIEnv *env, jclass cls, jlong ptr) {
    free((void *)(uintptr_t)ptr);
}

JNIEXPORT jlong JNICALL JNI_FN(nSendInfoNew)(JNIEnv *env, jclass cls) {
    quiche_send_info *info = (quiche_send_info *)calloc(1, sizeof(quiche_send_info));
    return (jlong)(uintptr_t)info;
}

JNIEXPORT void JNICALL JNI_FN(nSendInfoFree)(JNIEnv *env, jclass cls, jlong ptr) {
    free((void *)(uintptr_t)ptr);
}

JNIEXPORT jlong JNICALL JNI_FN(nSendInfoToAddr)(JNIEnv *env, jclass cls, jlong ptr) {
    quiche_send_info *info = (quiche_send_info *)(uintptr_t)ptr;
    return (jlong)(uintptr_t)&info->to;
}

JNIEXPORT jint JNICALL JNI_FN(nSendInfoToAddrLen)(JNIEnv *env, jclass cls, jlong ptr) {
    quiche_send_info *info = (quiche_send_info *)(uintptr_t)ptr;
    return (jint)info->to_len;
}

JNIEXPORT jlong JNICALL JNI_FN(nSendInfoFromAddr)(JNIEnv *env, jclass cls, jlong ptr) {
    quiche_send_info *info = (quiche_send_info *)(uintptr_t)ptr;
    return (jlong)(uintptr_t)&info->from;
}

JNIEXPORT jint JNICALL JNI_FN(nSendInfoFromAddrLen)(JNIEnv *env, jclass cls, jlong ptr) {
    quiche_send_info *info = (quiche_send_info *)(uintptr_t)ptr;
    return (jint)info->from_len;
}

JNIEXPORT jlong JNICALL JNI_FN(nSendInfoAtNanos)(JNIEnv *env, jclass cls, jlong ptr) {
    quiche_send_info *info = (quiche_send_info *)(uintptr_t)ptr;
    return (jlong)info->at.tv_sec * 1000000000LL + (jlong)info->at.tv_nsec;
}

/* --- sockaddr decode (slice 3 migration) ---
 * Native code knows the platform's sockaddr layout (sa_family value, field
 * offsets), so the JVM side never branches on OS for the JNI backend. The
 * returned address bits are an opaque identity (network byte order, as stored)
 * — only ever compared, never reconstructed. */

JNIEXPORT jint JNICALL JNI_FN(nSockAddrFamily)(JNIEnv *env, jclass cls, jlong addr) {
    struct sockaddr *sa = (struct sockaddr *)(uintptr_t)addr;
    if (!sa) return 0;
    if (sa->sa_family == AF_INET) return 4;
    if (sa->sa_family == AF_INET6) return 6;
    return 0;
}

JNIEXPORT jint JNICALL JNI_FN(nSockAddrPort)(JNIEnv *env, jclass cls, jlong addr) {
    struct sockaddr *sa = (struct sockaddr *)(uintptr_t)addr;
    if (sa->sa_family == AF_INET) return (jint)ntohs(((struct sockaddr_in *)sa)->sin_port);
    if (sa->sa_family == AF_INET6) return (jint)ntohs(((struct sockaddr_in6 *)sa)->sin6_port);
    return 0;
}

// Canonical decode: address bytes are returned in network order interpreted
// big-endian, matching FfmQuicheApi (the reference). This gives PeerKey one
// meaning across backends, so an address made of it is the same one everywhere (V4 127.0.0.1 -> 0x7F000001; V6 halves big-endian).
JNIEXPORT jlong JNICALL JNI_FN(nSockAddrV4)(JNIEnv *env, jclass cls, jlong addr) {
    struct sockaddr_in *sa = (struct sockaddr_in *)(uintptr_t)addr;
    return (jlong)(uint32_t)ntohl(sa->sin_addr.s_addr);
}

JNIEXPORT jlong JNICALL JNI_FN(nSockAddrV6Hi)(JNIEnv *env, jclass cls, jlong addr) {
    struct sockaddr_in6 *sa = (struct sockaddr_in6 *)(uintptr_t)addr;
    const uint8_t *b = (const uint8_t *)&sa->sin6_addr.s6_addr[0];
    uint64_t hi = 0;
    for (int i = 0; i < 8; i++) hi = (hi << 8) | b[i];
    return (jlong)hi;
}

JNIEXPORT jlong JNICALL JNI_FN(nSockAddrV6Lo)(JNIEnv *env, jclass cls, jlong addr) {
    struct sockaddr_in6 *sa = (struct sockaddr_in6 *)(uintptr_t)addr;
    const uint8_t *b = (const uint8_t *)&sa->sin6_addr.s6_addr[8];
    uint64_t lo = 0;
    for (int i = 0; i < 8; i++) lo = (lo << 8) | b[i];
    return (jlong)lo;
}

/* Windows: BoringSSL's global rwlocks survive two threads' first use at once (winpthreads alone aborts the process). */
#include "qj_win_rwlock.c"
