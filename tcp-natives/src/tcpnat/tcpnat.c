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

#if defined(__linux__) || defined(__APPLE__)
#include <net/if.h>
#endif
#if defined(__APPLE__)
#include <sys/sockio.h>
#endif
#if defined(__linux__)
#include <linux/sockios.h>
#endif

#if defined(__linux__) && !defined(SO_BINDTOIFINDEX)
#define SO_BINDTOIFINDEX 62 /* asm-generic/socket.h since 5.1; a libc that predates it lacks the name */
#endif

#ifndef TCP_NOTSENT_LOWAT
#define TCP_NOTSENT_LOWAT 25 /* <netinet/tcp.h> of a libc that predates it; the kernels accept 25 */
#endif

static int32_t tn_code(int err) {
    switch (err) {
        case EBADF: return -TN_EBADF;
        case EINVAL: return -TN_EINVAL;
        case ENOPROTOOPT: return -TN_ENOPROTOOPT;
        case EPERM: return -TN_EPERM;
        case ENODEV: case ENXIO: return -TN_ENODEV;
        default: return -TN_OTHER;
    }
}

int32_t tn_abi_version(void) { return TN_ABI_VERSION; }

int32_t tn_set_unsent_lowat(int32_t fd, int32_t bytes) {
    int v = bytes;
    if (setsockopt(fd, IPPROTO_TCP, TCP_NOTSENT_LOWAT, &v, sizeof v) != 0) return tn_code(errno);
    return 0;
}

int32_t tn_put_on_interface(int32_t fd, int32_t index) {
#if defined(__linux__) || defined(__APPLE__)
    /* An index nothing has is taken by both kernels, and refused only by the connect. */
    char name[IF_NAMESIZE];
    if (index <= 0 || if_indextoname((unsigned int)index, name) == NULL) return -TN_ENODEV;
#endif
#if defined(__linux__)
    if (setsockopt(fd, SOL_SOCKET, SO_BINDTOIFINDEX, &index, sizeof index) != 0) return tn_code(errno);
    return 0;
#elif defined(__APPLE__)
    struct sockaddr_storage local;
    socklen_t l = sizeof local;
    if (getsockname(fd, (struct sockaddr *)&local, &l) != 0) return tn_code(errno);
    int six = local.ss_family == AF_INET6;
    if (setsockopt(fd, six ? IPPROTO_IPV6 : IPPROTO_IP, six ? IPV6_BOUND_IF : IP_BOUND_IF, &index, sizeof index) != 0) return tn_code(errno);
    return 0;
#else
    return -TN_ENOPROTOOPT;
#endif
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
