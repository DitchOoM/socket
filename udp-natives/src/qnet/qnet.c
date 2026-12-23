/*
 * qnet: readiness and UDP socket calls of the native stack. See qnet.h for the contract.
 *
 * Compiled into libquiche_jni (included at the end of quiche_jni.c) for the JVM and Android, and into the
 * Kotlin/Native cinterop of the same name. Not compiled on Windows: the JDK stack serves it.
 */
#ifndef _WIN32

#if defined(__APPLE__) && !defined(__APPLE_USE_RFC_3542)
#define __APPLE_USE_RFC_3542
#endif
#if defined(__linux__) && !defined(_GNU_SOURCE)
#define _GNU_SOURCE
#endif

#include "qnet.h"

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <ifaddrs.h>
#include <net/if.h>
#include <netinet/in.h>
#if defined(__APPLE__) && !defined(IPV6_PKTINFO)
/* <netinet6/in6.h> names these only under __APPLE_USE_RFC_3542, which an includer's earlier include may have skipped:
 * the RFC 3542 numbers, not RFC 2292's IPV6_PKTINFO (19). */
#define IPV6_RECVPKTINFO 61
#define IPV6_PKTINFO 46
#endif
#include <stdlib.h>
#include <poll.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <sys/types.h>
#include <sys/uio.h>
#include <time.h>
#include <unistd.h>

#if defined(__APPLE__)
#include <TargetConditionals.h>
#include <sys/event.h>
#define QN_KQUEUE 1
#if TARGET_OS_IPHONE
/* iOS, tvOS, watchOS: an app may call only the public SDK, so the batched calls are not even looked up by name. */
#define QN_PUBLIC_SDK_ONLY 1
#endif
#else
#include <sys/epoll.h>
#include <sys/eventfd.h>
#include <sys/syscall.h>
#define QN_EPOLL 1
#if defined(__ANDROID__)
#include <dlfcn.h>
#endif
#endif

#ifndef SOL_UDP
#define SOL_UDP 17
#endif
#ifndef UDP_SEGMENT
#define UDP_SEGMENT 103
#endif
#ifndef UDP_GRO
#define UDP_GRO 104
#endif

#define QN_MAX_BATCH 64
#define QN_GSO_MAX_SEGMENTS 64
#define QN_GSO_MAX_BYTES 65000

static int32_t qn_code(int e) {
    switch (e) {
    case EAGAIN:
#if EWOULDBLOCK != EAGAIN
    case EWOULDBLOCK:
#endif
        return QN_EAGAIN;
    case EMSGSIZE: return QN_EMSGSIZE;
    case ENETUNREACH: case ENETDOWN: return QN_ENETUNREACH;
    case EHOSTUNREACH: case EHOSTDOWN:
#ifdef ENONET
    case ENONET: /* Linux: ICMP "source host isolated" */
#endif
        return QN_EHOSTUNREACH;
    case ECONNREFUSED: return QN_ECONNREFUSED;
    case ENOBUFS: return QN_ENOBUFS;
    case EACCES: return QN_EACCES;
    case EPERM: return QN_EPERM;
    case EPIPE: return QN_EPIPE;
    case EBADF: case ENOTSOCK: return QN_EBADF;
    case EIO: return QN_EIO;
    case EADDRINUSE: return QN_EADDRINUSE;
    case EADDRNOTAVAIL: return QN_EADDRNOTAVAIL;
    case EAFNOSUPPORT: return QN_EAFNOSUPPORT;
    case ENOMEM: return QN_ENOMEM;
    case EINVAL: return QN_EINVAL;
    case ENOPROTOOPT: return QN_ENOPROTOOPT;
    case ENOSYS: return QN_ENOSYS;
    case EMFILE: return QN_EMFILE;
    case ENFILE: return QN_ENFILE;
    case ENODEV: case ENXIO: return QN_ENODEV;
    case EPROTO: return QN_EPROTO;
    case ECONNABORTED: case ENOTCONN: case ESHUTDOWN: return QN_EABORTED;
    default: return e > 0 && e < QN_OS_LIMIT ? QN_OS + e : QN_OTHER;
    }
}

/* Every socket qnet makes comes from here. On Darwin a send on a socket the system took back (iOS does it to suspended apps) or one whose
 * peer is gone raises SIGPIPE, which ends the whole process unless the socket asks for the error instead (SO_NOSIGPIPE, and
 * MSG_NOSIGNAL is not there). On Linux and Android a send names MSG_NOSIGNAL, which QN_NOSIGNAL is. */
#if defined(SO_NOSIGPIPE)
#define QN_NOSIGNAL 0
#elif defined(MSG_NOSIGNAL)
#define QN_NOSIGNAL MSG_NOSIGNAL
#else
#define QN_NOSIGNAL 0
#endif

static int qn_socket(int family, int type) {
    int fd = socket(family, type, 0);
#if defined(SO_NOSIGPIPE)
    if (fd >= 0) {
        int on = 1;
        setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &on, sizeof on);
    }
#endif
    if (fd >= 0) fcntl(fd, F_SETFD, FD_CLOEXEC); /* Darwin has no flag on socket(2); where the type names SOCK_CLOEXEC this only repeats it */
    return fd;
}

/* The code of a failed read of `fd`. An error the table has no code for is no word on the socket's life, so the socket is asked:
 * a hang-up or an invalid descriptor is its end (the system took it back), which no later read will undo. A path's error
 * (ICMP) sets neither, so it never ends a socket here. */
static int32_t qn_code_of_read(int fd, int e) {
    int32_t code = qn_code(e);
    if (code != QN_OTHER && code < QN_OS) return code;
    struct pollfd asked;
    asked.fd = fd;
    asked.events = POLLIN; /* asked for, so Darwin reports a hang-up (it reports none for no events) */
    asked.revents = 0;
    if (poll(&asked, 1, 0) > 0) {
        if (asked.revents & POLLNVAL) return QN_EBADF;
        if (asked.revents & POLLHUP) return QN_EABORTED;
    }
    return code;
}

/* ---------------------------------------------------------------- addresses */

static inline uint8_t *qn_at(int64_t address) { return (uint8_t *)(uintptr_t)address; }

/* Address record -> sockaddr for a socket of family `sock_family` (an IPv4 target on an IPv6
 * socket becomes IPv4-mapped). Returns the length, or 0 for a record that names no address. */
static socklen_t qn_to_sockaddr(const uint8_t *record, int sock_family, struct sockaddr_storage *out) {
    int32_t family, port;
    uint64_t hi, lo;
    memcpy(&family, record, 4);
    memcpy(&port, record + 4, 4);
    memcpy(&hi, record + 8, 8);
    memcpy(&lo, record + 16, 8);
    memset(out, 0, sizeof(*out));
    if (family == 4 && sock_family == AF_INET) {
        struct sockaddr_in *a = (struct sockaddr_in *)out;
        a->sin_family = AF_INET;
        a->sin_port = htons((uint16_t)port);
        a->sin_addr.s_addr = htonl((uint32_t)lo);
#ifdef __APPLE__
        a->sin_len = sizeof(*a);
#endif
        return sizeof(*a);
    }
    if (family == 4 || family == 6) {
        struct sockaddr_in6 *a = (struct sockaddr_in6 *)out;
        a->sin6_family = AF_INET6;
        a->sin6_port = htons((uint16_t)port);
        uint8_t *b = a->sin6_addr.s6_addr;
        if (family == 4) {
            b[10] = 0xff;
            b[11] = 0xff;
            for (int i = 0; i < 4; i++) b[12 + i] = (uint8_t)(lo >> (24 - 8 * i));
        } else {
            for (int i = 0; i < 8; i++) b[i] = (uint8_t)(hi >> (56 - 8 * i));
            for (int i = 0; i < 8; i++) b[8 + i] = (uint8_t)(lo >> (56 - 8 * i));
            uint32_t scope;
            memcpy(&scope, record + QN_ADDRESS_SCOPE, 4);
            a->sin6_scope_id = scope;
        }
#ifdef __APPLE__
        a->sin6_len = sizeof(*a);
#endif
        return sizeof(*a);
    }
    return 0;
}

static inline void qn_put_address(uint8_t *record, int32_t family, int32_t port, uint64_t hi, uint64_t lo, uint32_t scope) {
    memcpy(record, &family, 4);
    memcpy(record + 4, &port, 4);
    memcpy(record + 8, &hi, 8);
    memcpy(record + 16, &lo, 8);
    memcpy(record + QN_ADDRESS_SCOPE, &scope, 4);
}

static void qn_from_sockaddr(const struct sockaddr_storage *in, uint8_t *record) {
    int32_t family = 0, port = 0;
    uint32_t scope = 0;
    uint64_t hi = 0, lo = 0;
    if (in->ss_family == AF_INET) {
        const struct sockaddr_in *a = (const struct sockaddr_in *)in;
        family = 4;
        port = ntohs(a->sin_port);
        lo = (uint32_t)ntohl(a->sin_addr.s_addr);
    } else if (in->ss_family == AF_INET6) {
        const struct sockaddr_in6 *a = (const struct sockaddr_in6 *)in;
        const uint8_t *b = a->sin6_addr.s6_addr;
        port = ntohs(a->sin6_port);
        if (IN6_IS_ADDR_V4MAPPED(&a->sin6_addr)) {
            family = 4;
            lo = ((uint64_t)b[12] << 24) | ((uint64_t)b[13] << 16) | ((uint64_t)b[14] << 8) | b[15];
        } else {
            family = 6;
            for (int i = 0; i < 8; i++) hi = (hi << 8) | b[i];
            for (int i = 0; i < 8; i++) lo = (lo << 8) | b[8 + i];
            scope = a->sin6_scope_id;
        }
    }
    qn_put_address(record, family, port, hi, lo, scope);
}

/* Control space for the IP_PKTINFO / IPV6_PKTINFO message that reports a datagram's destination or names its source. */
#define QN_PKTINFO_SPACE CMSG_SPACE(sizeof(struct in6_pktinfo))
/* What a receive's control buffer holds: the packet info, the TOS or traffic class (ECN), and the TTL or hop limit. */
#define QN_RECV_CONTROL_SPACE (QN_PKTINFO_SPACE + 2 * CMSG_SPACE(sizeof(int)))
/* What a send's holds: the packet info, the TOS or traffic class, the hop limit, and whether it may be cut. */
#define QN_SEND_CONTROL_SPACE (QN_PKTINFO_SPACE + 3 * CMSG_SPACE(sizeof(int)))

#ifndef IPV6_DONTFRAG
#define IPV6_DONTFRAG 62 /* the same number on Linux, whose older headers (Kotlin/Native's sysroot) do not name it, and on Darwin */
#endif
#if defined(__APPLE__)
#ifndef IPV6_HOPLIMIT /* <netinet6/in6.h> exposes these only under __APPLE_USE_RFC_3542, which a caller's earlier include may have skipped */
#define IPV6_HOPLIMIT 47
#endif
#ifndef IPV6_RECVHOPLIMIT
#define IPV6_RECVHOPLIMIT 37
#endif
#ifndef IPV6_RECVTCLASS
#define IPV6_RECVTCLASS 35
#endif
#ifndef IPV6_TCLASS
#define IPV6_TCLASS 36
#endif
/* Darwin names the messages it delivers after the options that ask for them, one byte each. */
#define QN_CMSG_TOS IP_RECVTOS
#define QN_CMSG_TTL IP_RECVTTL
#define QN_ASK_PKTINFO IP_RECVPKTINFO
#else
#define QN_CMSG_TOS IP_TOS
#define QN_CMSG_TTL IP_TTL
#define QN_ASK_PKTINFO IP_PKTINFO
#endif

/* The integer a control message of `c` carries, whichever width the kernel wrote it in. */
static int32_t qn_cmsg_int(const struct cmsghdr *c) {
    if (c->cmsg_len < CMSG_LEN(sizeof(int32_t))) return *(const uint8_t *)CMSG_DATA(c);
    int32_t v;
    memcpy(&v, CMSG_DATA(c), sizeof v);
    return v;
}

/* What a received message says of its datagram: the address it was sent to (port 0, an IPv4-mapped one as IPv4; family 0 when it reports
 * none), the interface it came in on (0 none), its hop limit (-1 none), and its ECN bits for the outcome word (0 none). */
struct qn_facts {
    uint8_t dest[QN_ADDRESS_BYTES];
    int32_t via;
    int32_t hops;
    int32_t ecn;
};

/* fe80::/10 and the multicast groups of one interface or link (ff01::/16, ff02::/16): an address that means nothing without its interface. */
static int qn_needs_scope(const struct in6_addr *a) {
    return IN6_IS_ADDR_LINKLOCAL(a) || IN6_IS_ADDR_MC_LINKLOCAL(a) || IN6_IS_ADDR_MC_NODELOCAL(a);
}

static void qn_facts_of(struct msghdr *h, struct qn_facts *f) {
    memset(f->dest, 0, sizeof f->dest);
    f->via = 0;
    f->hops = -1;
    f->ecn = 0;
    for (struct cmsghdr *c = CMSG_FIRSTHDR(h); c != NULL; c = CMSG_NXTHDR(h, c)) {
        if (c->cmsg_level == IPPROTO_IP) {
            if (c->cmsg_type == IP_PKTINFO) {
                struct in_pktinfo info;
                memcpy(&info, CMSG_DATA(c), sizeof info);
                qn_put_address(f->dest, 4, 0, 0, (uint32_t)ntohl(info.ipi_addr.s_addr), 0);
                f->via = (int32_t)info.ipi_ifindex;
            } else if (c->cmsg_type == QN_CMSG_TOS) {
                f->ecn = QN_RECV_ECN_REPORTED | ((qn_cmsg_int(c) & 3) << QN_RECV_ECN_SHIFT);
            } else if (c->cmsg_type == QN_CMSG_TTL) {
                f->hops = qn_cmsg_int(c);
            }
        } else if (c->cmsg_level == IPPROTO_IPV6) {
            if (c->cmsg_type == IPV6_PKTINFO) {
                struct in6_pktinfo info;
                struct sockaddr_storage at;
                struct sockaddr_in6 *six = (struct sockaddr_in6 *)&at;
                memcpy(&info, CMSG_DATA(c), sizeof info);
                memset(&at, 0, sizeof at);
                six->sin6_family = AF_INET6;
                six->sin6_addr = info.ipi6_addr;
                if (qn_needs_scope(&info.ipi6_addr)) six->sin6_scope_id = (uint32_t)info.ipi6_ifindex;
                qn_from_sockaddr(&at, f->dest);
                f->via = (int32_t)info.ipi6_ifindex;
            } else if (c->cmsg_type == IPV6_TCLASS) {
                f->ecn = QN_RECV_ECN_REPORTED | ((qn_cmsg_int(c) & 3) << QN_RECV_ECN_SHIFT);
            } else if (c->cmsg_type == IPV6_HOPLIMIT) {
                f->hops = qn_cmsg_int(c);
            }
        }
    }
}

/* Writes a receive record's facts; its outcome word is already there. */
static inline void qn_put_facts(uint8_t *rec, const struct qn_facts *f) {
    int32_t word;
    memcpy(&word, rec + QN_RECV_OUTCOME, 4);
    word |= f->ecn;
    memcpy(rec + QN_RECV_OUTCOME, &word, 4);
    memcpy(rec + QN_RECV_DEST, f->dest, QN_ADDRESS_BYTES);
    memcpy(rec + QN_RECV_VIA, &f->via, 4);
    memcpy(rec + QN_RECV_HOPS, &f->hops, 4);
}

static socklen_t qn_put_int(char *control, socklen_t used, int level, int type, int value) {
    struct cmsghdr *c = (struct cmsghdr *)(void *)(control + used);
    c->cmsg_level = level;
    c->cmsg_type = type;
    c->cmsg_len = CMSG_LEN(sizeof value);
    memcpy(CMSG_DATA(c), &value, sizeof value);
    return used + (socklen_t)CMSG_SPACE(sizeof value);
}

/* Appends to `control`, `used` bytes in, the message that makes a datagram leave from the source `record` names and by the interface
 * `via` (0 = none named): IP_PKTINFO where it goes out as IPv4 (`v4`; on an IPv6 socket too, which both Linux and Darwin honour for an
 * IPv4-mapped destination, where Darwin ignores an IPv4-mapped IPV6_PKTINFO), IPV6_PKTINFO for IPv6. A record of family 0 or the
 * wildcard names no source; an IPv6 source of one link brings its interface with it. Returns the bytes used. */
static socklen_t qn_put_source(char *control, socklen_t used, const uint8_t *record, int32_t via, int v4) {
    int32_t family;
    uint32_t scope;
    uint64_t hi, lo;
    memcpy(&family, record, 4);
    memcpy(&hi, record + 8, 8);
    memcpy(&lo, record + 16, 8);
    memcpy(&scope, record + QN_ADDRESS_SCOPE, 4);
    if ((family != 4 && family != 6) || (hi == 0 && lo == 0)) {
        if (via == 0) return used;
        family = v4 ? 4 : 6;
        hi = lo = 0;
        scope = 0;
    }
    struct cmsghdr *c = (struct cmsghdr *)(void *)(control + used);
    if (family == 4) {
        struct in_pktinfo info;
        memset(&info, 0, sizeof info);
        info.ipi_spec_dst.s_addr = htonl((uint32_t)lo);
        info.ipi_ifindex = via;
        c->cmsg_level = IPPROTO_IP;
        c->cmsg_type = IP_PKTINFO;
        c->cmsg_len = CMSG_LEN(sizeof info);
        memcpy(CMSG_DATA(c), &info, sizeof info);
        return used + (socklen_t)CMSG_SPACE(sizeof info);
    }
    struct in6_pktinfo info;
    memset(&info, 0, sizeof info);
    for (int i = 0; i < 8; i++) info.ipi6_addr.s6_addr[i] = (uint8_t)(hi >> (56 - 8 * i));
    for (int i = 0; i < 8; i++) info.ipi6_addr.s6_addr[8 + i] = (uint8_t)(lo >> (56 - 8 * i));
    info.ipi6_ifindex = via != 0 ? (unsigned)via : scope;
    c->cmsg_level = IPPROTO_IPV6;
    c->cmsg_type = IPV6_PKTINFO;
    c->cmsg_len = CMSG_LEN(sizeof info);
    memcpy(CMSG_DATA(c), &info, sizeof info);
    return used + (socklen_t)CMSG_SPACE(sizeof info);
}

/* Whether a send record's datagram goes out as IPv4: its target is IPv4 (the record's family), or it has none and the socket is IPv4 or
 * the connected peer is (`mapped`). */
static int qn_goes_v4(const uint8_t *r, int family, int mapped) {
    int32_t target_family;
    memcpy(&target_family, r + QN_SEND_TARGET, 4);
    if (target_family == 4) return 1;
    if (target_family == 6) return 0;
    return family == AF_INET || mapped;
}

#if defined(__APPLE__)
/* Whether a send record's target is an IPv4 multicast group. */
static int qn_to_v4_group(const uint8_t *r) {
    int32_t family;
    uint64_t lo;
    memcpy(&family, r + QN_SEND_TARGET, 4);
    memcpy(&lo, r + QN_SEND_TARGET + 16, 8);
    return family == 4 && (lo >> 28) == 0xe;
}
#endif

/* Every control message send record `r` needs, into `control` (QN_SEND_CONTROL_SPACE) from `used` on: its source when the socket names
 * one (`source` QN_SOURCE_NAMED), and what it asks when the pass has options. What the kernel takes no message for is not here: the
 * don't-fragment bit of IPv4 (both kernels; Linux answers EINVAL to a message it does not know, net/ipv4/ip_sockglue.c ip_cmsg_send)
 * is the socket's alone, and Darwin's IPv4 hop limit and group interface are set around the send (qn_darwin_before). */
static socklen_t qn_put_controls(char *control, socklen_t used, const uint8_t *r, int family, int source, int32_t options) {
    static const uint8_t nowhere[QN_ADDRESS_BYTES];
    int32_t via = 0, tos = 0, asks = 0;
    int v4 = qn_goes_v4(r, family, (options & QN_SEND_MAPPED) != 0);
    if (options & QN_SEND_OPTIONS) {
        memcpy(&via, r + QN_SEND_VIA, 4);
        memcpy(&tos, r + QN_SEND_TOS, 4);
        memcpy(&asks, r + QN_SEND_ASKS, 4);
    }
#if defined(__APPLE__)
    if (via != 0 && qn_to_v4_group(r)) via = 0; /* IP_MULTICAST_IF carries it: the message needs a multicast route Darwin may not have */
#endif
    used = qn_put_source(control, used, source == QN_SOURCE_NAMED ? r + QN_SEND_SOURCE : nowhere, via, v4);
    if (tos != 0) used = qn_put_int(control, used, v4 ? IPPROTO_IP : IPPROTO_IPV6, v4 ? IP_TOS : IPV6_TCLASS, tos & 0xff);
    int hops = asks & QN_ASK_HOPS_MASK, fragment = asks >> QN_ASK_FRAGMENT_SHIFT;
#if defined(__APPLE__)
    if (hops != 0 && !v4) used = qn_put_int(control, used, IPPROTO_IPV6, IPV6_HOPLIMIT, hops);
#else
    if (hops != 0) used = qn_put_int(control, used, v4 ? IPPROTO_IP : IPPROTO_IPV6, v4 ? IP_TTL : IPV6_HOPLIMIT, hops);
#endif
    if (fragment != 0 && !v4) used = qn_put_int(control, used, IPPROTO_IPV6, IPV6_DONTFRAG, fragment == QN_FRAGMENT_FORBIDDEN);
    return used;
}

#include "qnet_poll.c"
#include "qnet_udp.c"

#endif /* _WIN32 */
