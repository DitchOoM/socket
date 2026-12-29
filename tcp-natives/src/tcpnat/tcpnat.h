/*
 * tcpnat: the socket calls a JVM cannot make on a TCP connection's descriptor: the unsent limit (TCP_NOTSENT_LOWAT), how many
 * bytes the kernel holds that were never sent, and the path's round trip. Integers only, as qnet does it: a negative result
 * is a negated errno-free code (TN_E*), so the JNI and FFM bindings stay one line each.
 *
 * Linux: TCP_NOTSENT_LOWAT stops a write at the value and wakes the writer below half of it; the unsent bytes are
 * SIOCOUTQNSD. Darwin: TCP_NOTSENT_LOWAT only moves the writable event, and the unsent bytes come from TCP_CONNECTION_INFO.
 */
#ifndef TCPNAT_H
#define TCPNAT_H

#include <stdint.h>

#if defined(__GNUC__) || defined(__clang__)
#define TN_EXPORT __attribute__((visibility("default")))
#else
#define TN_EXPORT
#endif

#define TN_ABI_VERSION 2

#define TN_EBADF 1
#define TN_EINVAL 2
#define TN_ENOPROTOOPT 3
#define TN_EPERM 4
#define TN_ENODEV 5 /* no interface has that index */
#define TN_OTHER 99

TN_EXPORT int32_t tn_abi_version(void);

/* Stop writes (Linux) or the writable event (Darwin) at [bytes] unsent: TCP_NOTSENT_LOWAT. 0, or a negated TN_E*. */
TN_EXPORT int32_t tn_set_unsent_lowat(int32_t fd, int32_t bytes);

/*
 * Put the unconnected socket on the interface numbered [index]: it sends and receives there and nowhere else, whatever the routes say. Linux:
 * SO_BINDTOIFINDEX, which asks for no privilege since 5.7 while the socket is on none. Darwin: IP_BOUND_IF or IPV6_BOUND_IF. 0, or a negated TN_E*.
 */
TN_EXPORT int32_t tn_put_on_interface(int32_t fd, int32_t index);

/* What TCP_NOTSENT_LOWAT is now: bytes, or a negated TN_E*. */
TN_EXPORT int64_t tn_unsent_lowat(int32_t fd);

/*
 * The bytes in the kernel's send queue that were never sent (not counting what was sent and awaits an acknowledgement), or a
 * negated TN_E*. Linux: SIOCOUTQNSD. Darwin: tcpi_snd_sbbytes less the lesser of the congestion and the peer's window.
 */
TN_EXPORT int64_t tn_unsent(int32_t fd);

/*
 * strerror_r(err) into [buf] (at most [len] bytes, NUL included), in this process's locale and libc: the text the JDK puts in a
 * socket exception's message (jni_util_md.c getErrorString). The number of bytes written without the NUL, or a negated TN_E*.
 */
TN_EXPORT int32_t tn_strerror(int32_t err, char *buf, int32_t len);

/* The smoothed round trip in nanoseconds (Linux: microsecond precision, Darwin: millisecond), 0 when the kernel has none yet. */
TN_EXPORT int64_t tn_round_trip_nanos(int32_t fd);

#endif
