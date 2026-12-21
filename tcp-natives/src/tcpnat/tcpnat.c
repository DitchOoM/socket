#if defined(__linux__) && !defined(_GNU_SOURCE)
#define _GNU_SOURCE /* strerror_r: glibc's GNU variant (returns char *) is the one exported under it */
#endif
#include "tcpnat.h"

#include <errno.h>
#include <string.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <sys/ioctl.h>
#include <sys/socket.h>

#if defined(__APPLE__)
#include <sys/sockio.h>
#endif
#if defined(__linux__)
#include <linux/sockios.h>
#endif

#ifndef TCP_NOTSENT_LOWAT
#define TCP_NOTSENT_LOWAT 25 /* <netinet/tcp.h> of a libc that predates it; the kernels accept 25 */
#endif

static int32_t tn_code(int err) {
    switch (err) {
        case EBADF: return -TN_EBADF;
        case EINVAL: return -TN_EINVAL;
        case ENOPROTOOPT: return -TN_ENOPROTOOPT;
        default: return -TN_OTHER;
    }
}

int32_t tn_abi_version(void) { return TN_ABI_VERSION; }

int32_t tn_set_unsent_lowat(int32_t fd, int32_t bytes) {
    int v = bytes;
    if (setsockopt(fd, IPPROTO_TCP, TCP_NOTSENT_LOWAT, &v, sizeof v) != 0) return tn_code(errno);
    return 0;
}

int64_t tn_unsent_lowat(int32_t fd) {
    int v = 0;
    socklen_t l = sizeof v;
    if (getsockopt(fd, IPPROTO_TCP, TCP_NOTSENT_LOWAT, &v, &l) != 0) return tn_code(errno);
    return v;
}

int64_t tn_unsent(int32_t fd) {
#if defined(__APPLE__)
    struct tcp_connection_info i;
    socklen_t l = sizeof i;
    if (getsockopt(fd, IPPROTO_TCP, TCP_CONNECTION_INFO, &i, &l) != 0) return tn_code(errno);
    int64_t path = i.tcpi_snd_cwnd < i.tcpi_snd_wnd ? i.tcpi_snd_cwnd : i.tcpi_snd_wnd;
    int64_t queued = i.tcpi_snd_sbbytes;
    return queued > path ? queued - path : 0;
#elif defined(__linux__)
    int v = 0;
    if (ioctl(fd, SIOCOUTQNSD, &v) != 0) return tn_code(errno);
    return v;
#else
    return -TN_ENOPROTOOPT;
#endif
}

int32_t tn_strerror(int32_t err, char *buf, int32_t len) {
    if (buf == NULL || len < 1) return -TN_EINVAL;
    buf[0] = '\0';
#if defined(__GLIBC__) && defined(_GNU_SOURCE)
    /* glibc under _GNU_SOURCE: char *strerror_r(int, char *, size_t); the text may be a static string, not [buf]. */
    const char *text = strerror_r(err, buf, (size_t)len);
    if (text == NULL) return -TN_OTHER;
    if (text != buf) {
        strncpy(buf, text, (size_t)len - 1);
        buf[len - 1] = '\0';
    }
#else
    /* XSI variant (musl, Darwin): int strerror_r(int, char *, size_t). */
    if (strerror_r(err, buf, (size_t)len) != 0) return -TN_OTHER;
#endif
    return (int32_t)strlen(buf);
}

int64_t tn_round_trip_nanos(int32_t fd) {
#if defined(__APPLE__)
    struct tcp_connection_info i;
    socklen_t l = sizeof i;
    if (getsockopt(fd, IPPROTO_TCP, TCP_CONNECTION_INFO, &i, &l) != 0) return 0;
    return (int64_t)i.tcpi_srtt * 1000000LL;
#elif defined(__linux__)
    struct tcp_info i;
    socklen_t l = sizeof i;
    if (getsockopt(fd, IPPROTO_TCP, TCP_INFO, &i, &l) != 0) return 0;
    return (int64_t)i.tcpi_rtt * 1000LL;
#else
    return 0;
#endif
}
