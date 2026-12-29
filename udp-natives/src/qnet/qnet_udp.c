/* qnet UDP socket: open, capability probe, batched send and receive. Included by qnet.c. */

static int32_t qn_spec_int(int64_t spec, int offset) {
    int32_t v;
    memcpy(&v, qn_at(spec) + offset, 4);
    return v;
}

static void qn_spec_put(int64_t spec, int offset, int32_t v) { memcpy(qn_at(spec) + offset, &v, 4); }

static int64_t qn_spec_long(int64_t spec, int offset) {
    int64_t v;
    memcpy(&v, qn_at(spec) + offset, 8);
    return v;
}

#if defined(__linux__) && !defined(SO_BINDTOIFINDEX)
#define SO_BINDTOIFINDEX 62 /* asm-generic/socket.h since 5.1 */
#endif

/*
 * The unbound socket on the interface numbered [index]: it sends and receives there and nowhere else, whatever the routes say. 0, or -1 with
 * errno set. Linux: SO_BINDTOIFINDEX, which asks for no privilege since 5.7 while the socket is on none. Darwin: IP_BOUND_IF, IPV6_BOUND_IF.
 */
#if !defined(__ANDROID__)
static int qn_put_on_interface(int fd, int32_t index) {
    /* An index nothing has is taken by both kernels, and refused only by the connect. */
    char name[IF_NAMESIZE];
    if (index <= 0 || if_indextoname((unsigned int)index, name) == NULL) {
        errno = ENODEV;
        return -1;
    }
#if defined(__linux__)
    return setsockopt(fd, SOL_SOCKET, SO_BINDTOIFINDEX, &index, sizeof index);
#elif defined(__APPLE__)
    struct sockaddr_storage local;
    socklen_t l = sizeof local;
    if (getsockname(fd, (struct sockaddr *)&local, &l) != 0) return -1;
    int six = local.ss_family == AF_INET6;
    return setsockopt(fd, six ? IPPROTO_IPV6 : IPPROTO_IP, six ? IPV6_BOUND_IF : IP_BOUND_IF, &index, sizeof index);
#else
    (void)fd;
    errno = ENOPROTOOPT;
    return -1;
#endif
}
#endif

/* Puts a socket on a network by its number: 0, or -1 with errno set, as android_setsocknetwork(net_handle_t, int) answers. */
typedef int (*qn_pin_fn)(uint64_t network, int fd);

#if defined(QN_SELFTEST)
/* The selftest's own pin, which it sets: a refused pin is proved below every binding, on any host. */
static qn_pin_fn qn_selftest_pin;
static qn_pin_fn qn_pin_call(void) { return qn_selftest_pin; }
#elif defined(__ANDROID__)
/* android_setsocknetwork, looked up once in libandroid (API 23+) rather than linked, so the library loads on any API:
 * 0 = not looked up yet, 1 = absent, else its address. Two first callers find the same answer. */
static uintptr_t qn_pin_at;

static qn_pin_fn qn_pin_call(void) {
    uintptr_t at = __atomic_load_n(&qn_pin_at, __ATOMIC_ACQUIRE);
    if (at == 0) {
        void *lib = dlopen("libandroid.so", RTLD_NOW);
        void *found = lib == NULL ? NULL : dlsym(lib, "android_setsocknetwork");
        at = found == NULL ? 1 : (uintptr_t)found;
        __atomic_store_n(&qn_pin_at, at, __ATOMIC_RELEASE);
    }
    return at == 1 ? NULL : (qn_pin_fn)at;
}
#else
/* A network is an interface here, and [network] its index. */
static int qn_pin_to_interface(uint64_t network, int fd) { return qn_put_on_interface(fd, (int32_t)network); }

static qn_pin_fn qn_pin_call(void) { return qn_pin_to_interface; }
#endif

#if QN_KQUEUE
static int qn_msg_x_available(void);
#endif

QN_EXPORT int32_t qn_spec_layout(void) {
    uint32_t h = 0;
#define QN_FOLD(offset) h = h * 31u + (uint32_t)(offset);
    QN_LAYOUT(QN_FOLD)
#undef QN_FOLD
    return (int32_t)h;
}
QN_EXPORT int32_t qn_abi_version(void) { return QN_ABI_VERSION; }

/* What this socket can batch, asked of the kernel without changing the socket. A refusal of any kind
 * (ENOPROTOOPT on an old kernel, EPERM or EINVAL from a filter) is "not available". */
QN_EXPORT int32_t qn_udp_capabilities(int32_t fd) {
    int32_t caps = 0, segments = 0;
#if QN_EPOLL
    caps |= QN_CAP_MULTI;
    int value = 0;
    socklen_t len = sizeof value;
    if (getsockopt(fd, SOL_UDP, UDP_SEGMENT, &value, &len) == 0) {
        caps |= QN_CAP_GSO;
        segments = QN_GSO_MAX_SEGMENTS;
    }
    len = sizeof value;
    if (getsockopt(fd, SOL_UDP, UDP_GRO, &value, &len) == 0) caps |= QN_CAP_GRO;
#else
    (void)fd;
    caps |= QN_CAP_SIBLINGS | QN_CAP_DARWIN;
    if (qn_msg_x_available()) caps |= QN_CAP_MULTI | QN_CAP_PRIVATE;
#endif
    return caps | segments << QN_CAP_SEGMENTS_SHIFT;
}

#if QN_EPOLL
/* A GRO socket's receive scratch (QN_GRO_SCRATCH_BYTES), by descriptor, owned here: an anonymous private mapping, never
 * zeroed or touched beyond what the kernel writes, so a page is resident only where a datagram landed (about one per
 * lone datagram) and a socket that never receives costs nothing. qn_close unmaps it. */
#define QN_GRO_TABLE 65536
static void *qn_gro_scratch[QN_GRO_TABLE];

static void *qn_gro_scratch_of(int fd) {
    return fd >= 0 && fd < QN_GRO_TABLE ? __atomic_load_n(&qn_gro_scratch[fd], __ATOMIC_ACQUIRE) : NULL;
}

static void qn_gro_release(int fd) {
    if (fd < 0 || fd >= QN_GRO_TABLE) return;
    void *p = __atomic_exchange_n(&qn_gro_scratch[fd], NULL, __ATOMIC_ACQ_REL);
    if (p != NULL) munmap(p, QN_GRO_SCRATCH_BYTES);
}
#else
static void qn_gro_release(int fd) { (void)fd; }
#endif

QN_EXPORT int32_t qn_udp_set_gro(int32_t fd) {
#if QN_EPOLL
    if (fd >= QN_GRO_TABLE) return -QN_ENOMEM;
    void *p = mmap(NULL, QN_GRO_SCRATCH_BYTES, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
    if (p == MAP_FAILED) return -qn_code(errno);
    int on = 1;
    if (setsockopt(fd, SOL_UDP, UDP_GRO, &on, sizeof on) < 0) {
        int e = errno;
        munmap(p, QN_GRO_SCRATCH_BYTES);
        return -qn_code(e);
    }
    __atomic_store_n(&qn_gro_scratch[fd], p, __ATOMIC_RELEASE);
    return 1;
#else
    (void)fd;
    return 0;
#endif
}

/* Writes a receive record's length and outcome: QN_RECV_TRUNCATED when the datagram was larger than its slot. */
static inline void qn_put_received(uint8_t *rec, int32_t length, int truncated) {
    int32_t outcome = truncated ? QN_RECV_TRUNCATED : QN_RECV_WHOLE;
    memcpy(rec + QN_RECV_LENGTH, &length, 4);
    memcpy(rec + QN_RECV_OUTCOME, &outcome, 4);
}

/* How many datagrams a coalesced read of `total` bytes holds when the kernel cut it every `gso` bytes (the last may be
 * shorter). A read with no segment size, or one no longer than it, is one datagram; so is an empty one. */
static int32_t qn_gro_count(int32_t total, int32_t gso) {
    if (gso <= 0 || total <= gso) return 1;
    return (int32_t)(((int64_t)total + gso - 1) / gso);
}

/* Splits one coalesced read into the slots of `recs` (QN_RECV_RECORD each: slot address in, length, outcome and source
 * out), as many datagrams as fit `count`. A datagram longer than `size`, or any of a read the kernel cut
 * (`truncated`), is QN_RECV_TRUNCATED and none of its bytes are copied. Returns the datagrams written. */
static int32_t qn_gro_split(const uint8_t *data, int32_t total, int32_t gso, int truncated, uint8_t *recs, int32_t count,
                            int32_t size, const struct sockaddr_storage *from, const struct qn_facts *facts) {
    int32_t n = qn_gro_count(total, gso);
    if (n > count) n = count;
    for (int32_t i = 0; i < n; i++) {
        uint8_t *rec = recs + (size_t)i * QN_RECV_RECORD;
        int64_t address;
        memcpy(&address, rec, 8);
        int64_t start = (int64_t)i * (gso > 0 ? gso : total);
        int32_t length = total - (int32_t)start;
        if (gso > 0 && length > gso) length = gso;
        if (truncated || length > size) {
            qn_put_received(rec, 0, 1);
        } else {
            memcpy(qn_at(address), data + start, (size_t)length);
            qn_put_received(rec, length, 0);
        }
        qn_from_sockaddr(from, rec + QN_RECV_FROM);
        qn_put_facts(rec, facts);
    }
    return n;
}

/* RFC 9000 §14: a datagram is never fragmented by the sender's IP layer; one over the link's MTU is refused with
 * EMSGSIZE, which is what path MTU discovery needs. Linux/Android: PROBE sets DF and ignores the kernel's cached
 * PMTU, so only quiche's own discovery moves the size. Darwin: DONTFRAG. 0 when set, else the negated QN_E* code. */
QN_EXPORT int32_t qn_udp_set_dont_fragment(int32_t fd, int32_t family_of_socket) {
    int first = 0;
    int family = family_of_socket == 6 ? AF_INET6 : AF_INET;
#if QN_EPOLL
    int probe = IP_PMTUDISC_PROBE;
    if (setsockopt(fd, IPPROTO_IP, IP_MTU_DISCOVER, &probe, sizeof probe) < 0) first = qn_code(errno);
    if (family == AF_INET6) {
        int probe6 = IPV6_PMTUDISC_PROBE;
        if (setsockopt(fd, IPPROTO_IPV6, IPV6_MTU_DISCOVER, &probe6, sizeof probe6) < 0 && first == 0) first = qn_code(errno);
    }
#else
    int on = 1;
    if (family == AF_INET6) {
        /* A dual-stack socket sends IPv4-mapped datagrams with the IPv4 option; an IPv6-only kernel path may refuse it. */
        if (setsockopt(fd, IPPROTO_IPV6, IPV6_DONTFRAG, &on, sizeof on) < 0) first = qn_code(errno);
        setsockopt(fd, IPPROTO_IP, IP_DONTFRAG, &on, sizeof on);
    } else if (setsockopt(fd, IPPROTO_IP, IP_DONTFRAG, &on, sizeof on) < 0) {
        first = qn_code(errno);
    }
#endif
    return -first;
}

/* Reads the option back: 1 = DF is set on this socket's datagrams, 0 = not, negated QN_E* on error. */
QN_EXPORT int32_t qn_udp_dont_fragment(int32_t fd, int32_t family_of_socket) {
    int value = 0;
    socklen_t len = sizeof value;
#if QN_EPOLL
    if (getsockopt(fd, IPPROTO_IP, IP_MTU_DISCOVER, &value, &len) < 0) return -qn_code(errno);
    if (value != IP_PMTUDISC_PROBE && value != IP_PMTUDISC_DO) return 0;
    if (family_of_socket == 6) {
        len = sizeof value;
        if (getsockopt(fd, IPPROTO_IPV6, IPV6_MTU_DISCOVER, &value, &len) < 0) return -qn_code(errno);
        if (value != IPV6_PMTUDISC_PROBE && value != IPV6_PMTUDISC_DO) return 0;
    }
    return 1;
#else
    if (family_of_socket == 6) {
        if (getsockopt(fd, IPPROTO_IPV6, IPV6_DONTFRAG, &value, &len) < 0) return -qn_code(errno);
    } else if (getsockopt(fd, IPPROTO_IP, IP_DONTFRAG, &value, &len) < 0) {
        return -qn_code(errno);
    }
    return value != 0;
#endif
}

/* Whether the address `record` names is the wildcard. */
static int qn_is_wildcard(const uint8_t *record) {
    uint64_t hi, lo;
    memcpy(&hi, record + 8, 8);
    memcpy(&lo, record + 16, 8);
    return hi == 0 && lo == 0;
}

#if QN_EPOLL
#ifndef IP_MULTICAST_ALL
#define IP_MULTICAST_ALL 49
#endif
#ifndef IPV6_MULTICAST_ALL
#define IPV6_MULTICAST_ALL 29
#endif
#endif

/* Asks the kernel to report one fact (QN_TELL_*) of every datagram the socket receives: 0, or -1 with errno set. An IPv6 socket is asked
 * for its IPv4-mapped datagrams too (the packet info of those comes as IPV6_PKTINFO); one that takes no IPv4 may refuse that half. */
static int qn_ask(int fd, int family, int32_t fact) {
    int on = 1;
    int four = fact == QN_TELL_ARRIVAL ? QN_ASK_PKTINFO : fact == QN_TELL_MARK ? IP_RECVTOS : IP_RECVTTL;
    if (family == AF_INET) return setsockopt(fd, IPPROTO_IP, four, &on, sizeof on);
    int six = fact == QN_TELL_ARRIVAL ? IPV6_RECVPKTINFO : fact == QN_TELL_MARK ? IPV6_RECVTCLASS : IPV6_RECVHOPLIMIT;
    if (setsockopt(fd, IPPROTO_IPV6, six, &on, sizeof on) < 0) return -1;
    if (fact != QN_TELL_ARRIVAL) setsockopt(fd, IPPROTO_IP, four, &on, sizeof on);
    return 0;
}

QN_EXPORT int32_t qn_udp_set_option(int32_t fd, int32_t family_of_socket, int32_t option, int32_t value) {
    int six = family_of_socket == 6;
    if (option == QN_OPTION_HOPS) {
        if (value < 1 || value > 255) return -QN_EINVAL;
        uint8_t octet = (uint8_t)value;
        if (six) {
            if (setsockopt(fd, IPPROTO_IPV6, IPV6_UNICAST_HOPS, &value, sizeof value) < 0 ||
                setsockopt(fd, IPPROTO_IPV6, IPV6_MULTICAST_HOPS, &value, sizeof value) < 0)
                return -qn_code(errno);
            /* What a dual-stack socket sends to IPv4 takes the IPv4 option; a socket of IPv6 alone may refuse it. */
            setsockopt(fd, IPPROTO_IP, IP_TTL, &value, sizeof value);
            return 0;
        }
        if (setsockopt(fd, IPPROTO_IP, IP_TTL, &value, sizeof value) < 0 ||
            setsockopt(fd, IPPROTO_IP, IP_MULTICAST_TTL, &octet, sizeof octet) < 0)
            return -qn_code(errno);
        return 0;
    }
    if (option == QN_OPTION_GROUP_LOOP) {
        if (value != 0 && value != 1) return -QN_EINVAL;
        unsigned int word = (unsigned int)value;
        uint8_t octet = (uint8_t)value;
        int set = six ? setsockopt(fd, IPPROTO_IPV6, IPV6_MULTICAST_LOOP, &word, sizeof word)
                      : setsockopt(fd, IPPROTO_IP, IP_MULTICAST_LOOP, &octet, sizeof octet);
        return set < 0 ? -qn_code(errno) : 0;
    }
    return -QN_EINVAL;
}

QN_EXPORT int32_t qn_udp_group(int32_t fd, int32_t change, int64_t group, int64_t source, int32_t via) {
    char name[IF_NAMESIZE];
    /* Darwin answers EADDRNOTAVAIL both for an interface it does not have and for a group not joined: told apart here. */
    if (via != 0 && if_indextoname((unsigned)via, name) == NULL) return -QN_ENODEV;
    int32_t family;
    memcpy(&family, qn_at(group), 4);
    int six = family == 6;
    int level = six ? IPPROTO_IPV6 : IPPROTO_IP;
    int join = change == QN_GROUP_JOIN;
    int done;
    if (source == 0) {
        struct group_req g;
        memset(&g, 0, sizeof g);
        g.gr_interface = (uint32_t)via;
        if (qn_to_sockaddr(qn_at(group), six ? AF_INET6 : AF_INET, &g.gr_group) == 0) return -QN_EINVAL;
        done = setsockopt(fd, level, join ? MCAST_JOIN_GROUP : MCAST_LEAVE_GROUP, &g, sizeof g);
    } else {
        struct group_source_req g;
        memset(&g, 0, sizeof g);
        g.gsr_interface = (uint32_t)via;
        if (qn_to_sockaddr(qn_at(group), six ? AF_INET6 : AF_INET, &g.gsr_group) == 0 ||
            qn_to_sockaddr(qn_at(source), six ? AF_INET6 : AF_INET, &g.gsr_source) == 0)
            return -QN_EINVAL;
        done = setsockopt(fd, level, join ? MCAST_JOIN_SOURCE_GROUP : MCAST_LEAVE_SOURCE_GROUP, &g, sizeof g);
    }
    return done < 0 ? -qn_code(errno) : 0;
}

QN_EXPORT int32_t qn_udp_open_socket(int64_t spec) {
    uint8_t *s = qn_at(spec);
    int32_t bind_family = qn_spec_int(spec, QN_SPEC_BIND);
    int family = bind_family == 6 ? AF_INET6 : AF_INET;
    struct sockaddr_storage bind_addr, peer_addr, local;
    socklen_t bind_len = qn_to_sockaddr(s + QN_SPEC_BIND, family, &bind_addr);
    if (bind_len == 0) return -QN_EINVAL;
    int64_t network = qn_spec_long(spec, QN_SPEC_NET);
    qn_pin_fn pin = network == 0 ? NULL : qn_pin_call();
    if (network != 0 && pin == NULL) return -QN_EUNPINNABLE;
#ifdef SOCK_CLOEXEC
    int fd = qn_socket(family, SOCK_DGRAM | SOCK_CLOEXEC);
#else
    int fd = qn_socket(family, SOCK_DGRAM); /* told below: Darwin has no flag for it here */
#endif
    if (fd < 0) return -qn_code(errno);
    /* Pinned before it binds or connects: the network's routing table chooses its source address and route. */
    if (pin != NULL && pin((uint64_t)network, fd) != 0) {
        int32_t cause = qn_code(errno);
        close(fd);
        return -(QN_EPINREFUSED | cause << QN_CAUSE_SHIFT);
    }
    int e = 0;
    int32_t told = 0;
    if (fcntl(fd, F_SETFD, FD_CLOEXEC) < 0 || fcntl(fd, F_SETFL, fcntl(fd, F_GETFL) | O_NONBLOCK) < 0) goto failed;
    int32_t share = qn_spec_int(spec, QN_SPEC_SHARE), stack = qn_spec_int(spec, QN_SPEC_STACK);
    int on = 1, off = 0;
    if (share == QN_SHARE_ADDRESS) {
        /* A sibling of a wildcard socket on the same port, bound to one address: the kernel hands it that address's
         * datagrams. It is one family's alone, and knows its own address, so it asks for no PKTINFO. */
        if (setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &on, sizeof on) < 0) goto failed;
        if (family == AF_INET6 && setsockopt(fd, IPPROTO_IPV6, IPV6_V6ONLY, &on, sizeof on) < 0) goto failed;
    } else if (family == AF_INET6 && stack == QN_STACK_ONLY) {
        if (setsockopt(fd, IPPROTO_IPV6, IPV6_V6ONLY, &on, sizeof on) < 0) goto failed;
    } else if (family == AF_INET6) {
        setsockopt(fd, IPPROTO_IPV6, IPV6_V6ONLY, &off, sizeof off);
    }
    /* A port named by the caller is shared from the bind on. A port the system is to pick (0) is not: with both options already set,
     * bind(0) hands out a port another socket that shares holds (UDP counts such a port as free), and a datagram to this host then goes to
     * whichever of them the system prefers. The options are set once the system has chosen a port no socket holds. */
    int32_t named_port = qn_spec_int(spec, QN_SPEC_BIND + 4);
    if (share == QN_SHARE_GROUP_PORT && named_port != 0) {
        if (setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &on, sizeof on) < 0) goto failed;
        if (setsockopt(fd, SOL_SOCKET, SO_REUSEPORT, &on, sizeof on) < 0) goto failed;
    }
#if QN_EPOLL
    if (share == QN_SHARE_GROUP || share == QN_SHARE_GROUP_PORT) {
        /* Without this a Linux socket on a wildcard hears every group any socket of the host joined (ip(7), IP_MULTICAST_ALL). The IPv6
         * twin is Linux 4.20's; an older kernel hears too much, and the group each datagram reports still says which it was. */
        if (family == AF_INET && setsockopt(fd, IPPROTO_IP, IP_MULTICAST_ALL, &off, sizeof off) < 0) goto failed;
        if (family == AF_INET6) setsockopt(fd, IPPROTO_IPV6, IPV6_MULTICAST_ALL, &off, sizeof off);
    }
#else
    if (family == AF_INET6 && (share == QN_SHARE_GROUP || share == QN_SHARE_GROUP_PORT)) {
        /* A Darwin IPv6 socket that never set a multicast option hears every group of its port; one that has (here: the loop, to the
         * default it has already) is held to the groups it joined, none at first. */
        unsigned int loop = 1;
        if (setsockopt(fd, IPPROTO_IPV6, IPV6_MULTICAST_LOOP, &loop, sizeof loop) < 0) goto failed;
    }
#endif
    int rcv = qn_spec_int(spec, QN_SPEC_RCVBUF), snd = qn_spec_int(spec, QN_SPEC_SNDBUF);
    if (rcv > 0) setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &rcv, sizeof rcv);
    if (snd > 0) setsockopt(fd, SOL_SOCKET, SO_SNDBUF, &snd, sizeof snd);
    if (bind(fd, (struct sockaddr *)&bind_addr, bind_len) < 0) goto failed;
    if (share == QN_SHARE_GROUP_PORT && named_port == 0) {
        if (setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &on, sizeof on) < 0) goto failed;
        if (setsockopt(fd, SOL_SOCKET, SO_REUSEPORT, &on, sizeof on) < 0) goto failed;
    }
    if (qn_spec_int(spec, QN_SPEC_PEER) == 0 && qn_is_wildcard(s + QN_SPEC_BIND)) {
        /* A wildcard socket answers on every address the host has: each datagram reports the one it was sent to, and
         * each reply names it as its source, or the kernel picks one the peer never sent to. */
        if (qn_ask(fd, family, QN_TELL_ARRIVAL) < 0) goto failed;
        told |= QN_TELL_ARRIVAL;
    }
    int32_t asked = qn_spec_int(spec, QN_SPEC_TELL);
    if ((asked & QN_TELL_MARK) && qn_ask(fd, family, QN_TELL_MARK) == 0) told |= QN_TELL_MARK;
    if ((asked & QN_TELL_HOPS) && qn_ask(fd, family, QN_TELL_HOPS) == 0) told |= QN_TELL_HOPS;
    qn_spec_put(spec, QN_SPEC_TELL, told);
    if (qn_spec_int(spec, QN_SPEC_PEER) != 0) {
        socklen_t peer_len = qn_to_sockaddr(s + QN_SPEC_PEER, family, &peer_addr);
        if (peer_len == 0) {
            errno = EINVAL;
            goto failed;
        }
        if (connect(fd, (struct sockaddr *)&peer_addr, peer_len) < 0) goto failed;
    }
    socklen_t len = sizeof rcv;
    getsockopt(fd, SOL_SOCKET, SO_RCVBUF, &rcv, &len);
    len = sizeof snd;
    getsockopt(fd, SOL_SOCKET, SO_SNDBUF, &snd, &len);
    qn_spec_put(spec, QN_SPEC_GRANTED_RCV, rcv);
    qn_spec_put(spec, QN_SPEC_GRANTED_SND, snd);
    socklen_t local_len = sizeof local;
    memset(&local, 0, sizeof local);
    if (getsockname(fd, (struct sockaddr *)&local, &local_len) < 0) goto failed;
    qn_from_sockaddr(&local, s + QN_SPEC_LOCAL);
    return fd;
failed:
    e = errno;
    close(fd);
    return -qn_code(e);
}

static inline int64_t qn_result(int32_t count, int32_t code, int64_t flags) {
    return (int64_t)(uint32_t)count | ((int64_t)code << 32) | flags;
}

#if QN_KQUEUE
/* Darwin takes no control message for the hop limit of an IPv4 datagram, nor for the interface of one to a group unless that interface has
 * a multicast route. Both are the socket's options there, set before the send and put back after it: what one datagram asks for is not
 * the next one's. An IPv4 datagram of an IPv6 socket has neither: the hop limit such a socket can be given for it cannot be put back to
 * the system's own (-1 sends 255), so a link on one says that it does not vary it. */
struct qn_darwin_hops {
    int option; /* the hop limit's, or 0 = nothing to put back */
    int own;    /* the socket's own value */
    int via;    /* whether the group interface was set */
};

static int qn_darwin_set_hops(int fd, int option, int hops) {
    uint8_t octet = (uint8_t)hops;
    if (option == IP_MULTICAST_TTL) return setsockopt(fd, IPPROTO_IP, option, &octet, sizeof octet);
    return setsockopt(fd, IPPROTO_IP, option, &hops, sizeof hops);
}

static int qn_darwin_own_hops(int fd, int option, int *own) {
    uint8_t octet = 0;
    int one_octet = option == IP_MULTICAST_TTL;
    socklen_t len = one_octet ? sizeof octet : sizeof *own;
    if (getsockopt(fd, IPPROTO_IP, option, one_octet ? (void *)&octet : (void *)own, &len) < 0) return -1;
    if (one_octet) *own = octet;
    return 0;
}

/* Interface 0 is the system's choice: the unspecified address says so, an index of 0 is refused. */
static int qn_darwin_leaves_by(int fd, int32_t via) {
    struct in_addr any = {INADDR_ANY};
    if (via == 0) return setsockopt(fd, IPPROTO_IP, IP_MULTICAST_IF, &any, sizeof any);
    struct ip_mreqn at;
    memset(&at, 0, sizeof at);
    at.imr_ifindex = via;
    return setsockopt(fd, IPPROTO_IP, IP_MULTICAST_IF, &at, sizeof at);
}

static void qn_darwin_after(int fd, const struct qn_darwin_hops *kept) {
    if (kept->option == 0 && !kept->via) return;
    int e = errno;
    if (kept->option != 0) qn_darwin_set_hops(fd, kept->option, kept->own);
    if (kept->via) qn_darwin_leaves_by(fd, 0);
    errno = e;
}

static int qn_darwin_before(int fd, int family, const uint8_t *r, int32_t options, struct qn_darwin_hops *kept) {
    memset(kept, 0, sizeof *kept);
    if (family != AF_INET || !(options & QN_SEND_OPTIONS)) return 0;
    int32_t via, asks;
    memcpy(&via, r + QN_SEND_VIA, 4);
    memcpy(&asks, r + QN_SEND_ASKS, 4);
    int group = qn_to_v4_group(r);
    if (group && via != 0) {
        if (qn_darwin_leaves_by(fd, via) < 0) {
            /* An interface that is not there is EINVAL here, which is no fault of the socket: say what it is. */
            char name[IF_NAMESIZE];
            if (if_indextoname((unsigned)via, name) == NULL) errno = ENXIO;
            return -1;
        }
        kept->via = 1;
    }
    int hops = asks & QN_ASK_HOPS_MASK, own = 0;
    if (hops == 0) return 0;
    int option = group ? IP_MULTICAST_TTL : IP_TTL;
    if (qn_darwin_own_hops(fd, option, &own) < 0 || (own != hops && qn_darwin_set_hops(fd, option, hops) < 0)) {
        qn_darwin_after(fd, kept);
        return -1;
    }
    if (own != hops) {
        kept->option = option;
        kept->own = own;
    }
    return 0;
}
#endif

/* Same target, same source and the same asks: everything of a send record after its length. */
static int qn_same_target(const uint8_t *a, const uint8_t *b, int32_t options) {
    if (options & QN_SEND_OPTIONS) return memcmp(a + 4, b + 4, QN_SEND_RECORD - 4) == 0;
    return memcmp(a + QN_SEND_TARGET, b + QN_SEND_TARGET, QN_ADDRESS_BYTES) == 0 &&
           memcmp(a + QN_SEND_SOURCE, b + QN_SEND_SOURCE, QN_ADDRESS_BYTES) == 0;
}

/* One datagram per system call, each from the source its record names. */
static int64_t qn_send_one(int fd, int family, int source, int32_t options, uint8_t *base, int32_t stride, uint8_t *records, int32_t count) {
    for (int32_t i = 0; i < count; i++) {
        uint8_t *r = records + (size_t)i * QN_SEND_RECORD;
        int32_t length;
        memcpy(&length, r, 4);
        struct sockaddr_storage to;
        socklen_t to_len = qn_to_sockaddr(r + QN_SEND_TARGET, family, &to);
        union {
            char buf[QN_SEND_CONTROL_SPACE];
            struct cmsghdr align;
        } control;
        struct iovec iov = {base + (size_t)i * stride, (size_t)length};
        struct msghdr h;
        memset(&h, 0, sizeof h);
        h.msg_iov = &iov;
        h.msg_iovlen = 1;
        if (to_len != 0) {
            h.msg_name = &to;
            h.msg_namelen = to_len;
        }
        socklen_t used = qn_put_controls(control.buf, 0, r, family, source, options);
        if (used > 0) {
            h.msg_control = control.buf;
            h.msg_controllen = used;
        }
#if QN_KQUEUE
        struct qn_darwin_hops kept;
        if (qn_darwin_before(fd, family, r, options, &kept) < 0) return qn_result(i, qn_code(errno), 0);
#endif
        ssize_t sent;
        do {
            sent = sendmsg(fd, &h, MSG_DONTWAIT | QN_NOSIGNAL);
        } while (sent < 0 && errno == EINTR);
#if QN_KQUEUE
        qn_darwin_after(fd, &kept);
#endif
        if (sent < 0) return qn_result(i, qn_code(errno), 0);
    }
    return qn_result(count, 0, 0);
}

#if QN_EPOLL
/* sendmmsg, each message one datagram or (with `segments` > 1) one UDP_SEGMENT group: consecutive datagrams to the
 * same target, all of one length but the last, which may be shorter. A message the kernel took is taken whole, so
 * the count of datagrams taken is exact. */
static int64_t qn_send_multi(int fd, int family, int source, int32_t options, uint8_t *base, int32_t stride, uint8_t *records, int32_t count,
                             int32_t segments) {
    struct mmsghdr msgs[QN_MAX_BATCH];
    struct iovec iov[QN_MAX_BATCH];
    struct sockaddr_storage to[QN_MAX_BATCH];
    union {
        char buf[CMSG_SPACE(sizeof(uint16_t)) + QN_SEND_CONTROL_SPACE];
        struct cmsghdr align;
    } control[QN_MAX_BATCH];
    int32_t datagrams_in[QN_MAX_BATCH];
    int64_t flags = 0;
    int32_t taken = 0;
    while (taken < count) {
        int nmsgs = 0, used_iov = 0;
        int32_t at = taken;
        while (at < count && nmsgs < QN_MAX_BATCH && used_iov < QN_MAX_BATCH) {
            uint8_t *first = records + (size_t)at * QN_SEND_RECORD;
            int32_t size;
            memcpy(&size, first, 4);
            int32_t group = 1;
            if (segments > 1) {
                while (at + group < count && group < segments && used_iov + group < QN_MAX_BATCH &&
                       (int64_t)(group + 1) * size <= QN_GSO_MAX_BYTES) {
                    uint8_t *next = records + (size_t)(at + group) * QN_SEND_RECORD;
                    int32_t next_size;
                    memcpy(&next_size, next, 4);
                    if (next_size > size || !qn_same_target(first, next, options)) break;
                    group++;
                    if (next_size < size) break; /* a shorter datagram ends its group */
                }
            }
            struct msghdr *h = &msgs[nmsgs].msg_hdr;
            memset(h, 0, sizeof *h);
            for (int32_t g = 0; g < group; g++) {
                int32_t length;
                memcpy(&length, records + (size_t)(at + g) * QN_SEND_RECORD, 4);
                iov[used_iov + g].iov_base = base + (size_t)(at + g) * stride;
                iov[used_iov + g].iov_len = (size_t)length;
            }
            h->msg_iov = &iov[used_iov];
            h->msg_iovlen = (size_t)group;
            socklen_t to_len = qn_to_sockaddr(first + QN_SEND_TARGET, family, &to[nmsgs]);
            if (to_len != 0) {
                h->msg_name = &to[nmsgs];
                h->msg_namelen = to_len;
            }
            socklen_t used = 0;
            if (group > 1) {
                struct cmsghdr *c = (struct cmsghdr *)(void *)control[nmsgs].buf;
                c->cmsg_level = SOL_UDP;
                c->cmsg_type = UDP_SEGMENT;
                c->cmsg_len = CMSG_LEN(sizeof(uint16_t));
                uint16_t gso = (uint16_t)size;
                memcpy(CMSG_DATA(c), &gso, sizeof gso);
                used = (socklen_t)CMSG_SPACE(sizeof(uint16_t));
            }
            used = qn_put_controls(control[nmsgs].buf, used, first, family, source, options);
            if (used > 0) {
                h->msg_control = control[nmsgs].buf;
                h->msg_controllen = used;
            }
            datagrams_in[nmsgs] = group;
            used_iov += group;
            at += group;
            nmsgs++;
        }
        int r;
        do {
            r = sendmmsg(fd, msgs, (unsigned)nmsgs, QN_NOSIGNAL);
        } while (r < 0 && errno == EINTR);
        if (r < 0) {
            int e = errno;
            /* A device without checksum offload refuses a segmented send with EIO: send without it from now on. */
            if (e == EIO && segments > 1 && datagrams_in[0] > 1) {
                segments = 1;
                flags |= QN_RESULT_SEGMENT_REFUSED;
                continue;
            }
            /* Linux 4.18 to 6.13 say EINVAL to a group whose datagrams are over the device's MTU, where a lone one is EMSGSIZE (6.14 says it
             * to both). The rest of this call goes without groups, so each datagram gets the answer that is its own. */
            if (e == EINVAL && segments > 1 && datagrams_in[0] > 1) {
                segments = 1;
                continue;
            }
            return qn_result(taken, qn_code(e), flags);
        }
        for (int i = 0; i < r; i++) taken += datagrams_in[i];
    }
    return qn_result(taken, 0, flags);
}
#endif

/* One datagram per system call into each record's slot, until the socket has no more: the count received. */
static int64_t qn_recv_each(int fd, uint8_t *recs, int32_t count, int32_t size) {
    for (int32_t i = 0; i < count; i++) {
        uint8_t *rec = recs + (size_t)i * QN_RECV_RECORD;
        int64_t address;
        memcpy(&address, rec, 8);
        struct sockaddr_storage from;
        memset(&from, 0, sizeof from);
        union {
            char buf[QN_RECV_CONTROL_SPACE];
            struct cmsghdr align;
        } control;
        struct iovec iov = {qn_at(address), (size_t)size};
        struct msghdr h;
        memset(&h, 0, sizeof h);
        h.msg_name = &from;
        h.msg_namelen = sizeof from;
        h.msg_iov = &iov;
        h.msg_iovlen = 1;
        h.msg_control = control.buf;
        h.msg_controllen = sizeof control.buf;
        ssize_t got;
        do {
            got = recvmsg(fd, &h, MSG_DONTWAIT);
        } while (got < 0 && errno == EINTR);
        if (got < 0) {
            if (errno == EAGAIN || errno == EWOULDBLOCK) return qn_result(i, 0, 0);
            return qn_result(i, qn_code_of_read(fd, errno), 0);
        }
        qn_put_received(rec, (int32_t)got, (h.msg_flags & MSG_TRUNC) != 0);
        qn_from_sockaddr(&from, rec + QN_RECV_FROM);
        struct qn_facts facts;
        qn_facts_of(&h, &facts);
        qn_put_facts(rec, &facts);
    }
    return qn_result(count, 0, 0);
}

#if QN_KQUEUE
#include "qnet_darwin.c"
#endif

QN_EXPORT int64_t qn_udp_send(int32_t fd, int32_t family_of_socket, int32_t mode, int64_t base, int32_t stride,
                              int64_t records, int32_t count, int32_t segments) {
    int family = family_of_socket == 6 ? AF_INET6 : AF_INET;
    int source = (mode >> QN_SOURCE_SHIFT) & QN_IO_MASK;
    int32_t options = mode & (QN_SEND_OPTIONS | QN_SEND_MAPPED);
    mode &= QN_IO_MASK;
#if QN_EPOLL
    if (mode == QN_IO_MULTI) return qn_send_multi(fd, family, source, options, qn_at(base), stride, qn_at(records), count, 1);
    if (mode == QN_IO_SEGMENT) return qn_send_multi(fd, family, source, options, qn_at(base), stride, qn_at(records), count, segments);
#else
    (void)segments;
    if (mode != QN_IO_ONE && qn_msg_x_available()) return qn_send_x(fd, family, source, options, qn_at(base), stride, qn_at(records), count);
#endif
    return qn_send_one(fd, family, source, options, qn_at(base), stride, qn_at(records), count);
}

#if QN_EPOLL
/* Counts the receive syscalls the batched UDP paths make on Linux, so a test can compare them. */
static int64_t qn_recv_syscalls;

QN_EXPORT int64_t qn_udp_recv_syscalls(void) { return __atomic_load_n(&qn_recv_syscalls, __ATOMIC_RELAXED); }
#else
QN_EXPORT int64_t qn_udp_recv_syscalls(void) { return 0; }
#endif

QN_EXPORT int64_t qn_udp_recv(int32_t fd, int32_t mode, int64_t records, int32_t count, int32_t size) {
    uint8_t *recs = qn_at(records);
    if (count > QN_MAX_BATCH) count = QN_MAX_BATCH;
#if QN_EPOLL
    if (mode != QN_IO_ONE) {
        struct mmsghdr msgs[QN_MAX_BATCH];
        struct iovec iov[QN_MAX_BATCH];
        struct sockaddr_storage from[QN_MAX_BATCH];
        union {
            char buf[QN_RECV_CONTROL_SPACE];
            struct cmsghdr align;
        } control[QN_MAX_BATCH];
        memset(msgs, 0, sizeof(struct mmsghdr) * (size_t)count);
        for (int32_t i = 0; i < count; i++) {
            int64_t address;
            memcpy(&address, recs + (size_t)i * QN_RECV_RECORD, 8);
            iov[i].iov_base = qn_at(address);
            iov[i].iov_len = (size_t)size;
            msgs[i].msg_hdr.msg_iov = &iov[i];
            msgs[i].msg_hdr.msg_iovlen = 1;
            msgs[i].msg_hdr.msg_name = &from[i];
            msgs[i].msg_hdr.msg_namelen = sizeof from[i];
            msgs[i].msg_hdr.msg_control = control[i].buf;
            msgs[i].msg_hdr.msg_controllen = sizeof control[i].buf;
        }
        int r;
        do {
            __atomic_fetch_add(&qn_recv_syscalls, 1, __ATOMIC_RELAXED);
            r = recvmmsg(fd, msgs, (unsigned)count, MSG_DONTWAIT, NULL);
        } while (r < 0 && errno == EINTR);
        if (r < 0) return errno == EAGAIN || errno == EWOULDBLOCK ? 0 : qn_result(0, qn_code_of_read(fd, errno), 0);
        for (int i = 0; i < r; i++) {
            uint8_t *rec = recs + (size_t)i * QN_RECV_RECORD;
            qn_put_received(rec, (int32_t)msgs[i].msg_len, (msgs[i].msg_hdr.msg_flags & MSG_TRUNC) != 0);
            qn_from_sockaddr(&from[i], rec + QN_RECV_FROM);
            struct qn_facts facts;
            qn_facts_of(&msgs[i].msg_hdr, &facts);
            qn_put_facts(rec, &facts);
        }
        return qn_result(r, 0, 0);
    }
#else
    if (mode != QN_IO_ONE && qn_msg_x_available()) return qn_recv_x(fd, recs, count, size);
#endif
    return qn_recv_each(fd, recs, count, size);
}

#if QN_EPOLL
/* The UDP_GRO segment size of a received message: 0 when the kernel did not coalesce it. The kernel writes an int; an
 * older one wrote the 16 bits it had. */
static int32_t qn_gro_segment_size(struct msghdr *h) {
    for (struct cmsghdr *c = CMSG_FIRSTHDR(h); c != NULL; c = CMSG_NXTHDR(h, c)) {
        if (c->cmsg_level != SOL_UDP || c->cmsg_type != UDP_GRO) continue;
        size_t bytes = c->cmsg_len - CMSG_LEN(0);
        if (bytes >= sizeof(int32_t)) {
            int32_t v;
            memcpy(&v, CMSG_DATA(c), sizeof v);
            return v;
        }
        uint16_t v;
        memcpy(&v, CMSG_DATA(c), sizeof v);
        return v;
    }
    return 0;
}
#endif

#if QN_EPOLL


/* What a coalescing socket keeps between reads, at the start of its scratch block: the whole messages one recvmmsg took
 * that did not all fit the caller's slots. What did not fit waits here and the next read delivers it first, whole unless it
 * holds more datagrams than a read has slots: that one comes a read's worth at a time, or it would wait for good and the
 * socket read nothing more. `start` is how much of the first waiting message went. The caller zeroes the header once. Message i's bytes are at
 * QN_GRO_HEADER_BYTES + i * QN_GRO_MESSAGE_BYTES. */
struct qn_gro_state {
    int32_t first;
    int32_t count;
    int32_t start;
    int32_t length[QN_GRO_MAX_DATAGRAMS];
    int32_t segment[QN_GRO_MAX_DATAGRAMS];
    int32_t truncated[QN_GRO_MAX_DATAGRAMS];
    struct sockaddr_storage from[QN_GRO_MAX_DATAGRAMS];
    struct qn_facts facts[QN_GRO_MAX_DATAGRAMS];
};
_Static_assert(sizeof(struct qn_gro_state) <= QN_GRO_HEADER_BYTES, "the coalescing state outgrew its header");

/* Delivers the waiting messages in order, whole, while their datagrams fit the slots left; one that no read could hold fills
 * this one's slots when it is the read's first. Returns the filled total. */
static int32_t qn_gro_deliver(struct qn_gro_state *st, uint8_t *messages, uint8_t *recs, int32_t filled, int32_t count,
                              int32_t size) {
    while (st->count > 0) {
        int32_t j = st->first;
        int32_t left = st->length[j] - st->start;
        int32_t n = qn_gro_count(left, st->segment[j]);
        if (filled > 0 && filled + n > count) break;
        filled += qn_gro_split(messages + (size_t)j * QN_GRO_MESSAGE_BYTES + st->start, left, st->segment[j], st->truncated[j],
                               recs + (size_t)filled * QN_RECV_RECORD, count - filled, size, &st->from[j], &st->facts[j]);
        if (n > count) {
            st->start += count * st->segment[j];
            break;
        }
        /* A message that took many pages gives them back once its datagrams are copied out: the buffer is free again. */
        if (st->length[j] > QN_GRO_RELEASE_ABOVE)
            madvise(messages + (size_t)j * QN_GRO_MESSAGE_BYTES, ((size_t)st->length[j] + 4095) & ~(size_t)4095, MADV_DONTNEED);
        st->start = 0;
        st->first++;
        st->count--;
    }
    return filled;
}
#endif

QN_EXPORT int64_t qn_udp_gro_scratch(int32_t fd) {
#if QN_EPOLL
    return (int64_t)(uintptr_t)qn_gro_scratch_of(fd);
#else
    (void)fd;
    return 0;
#endif
}

QN_EXPORT int64_t qn_udp_recv_coalesced(int32_t fd, int64_t records, int32_t count, int32_t size) {
#if QN_EPOLL
    if (count > QN_MAX_BATCH) count = QN_MAX_BATCH;
    uint8_t *scratch = qn_gro_scratch_of(fd);
    if (scratch == NULL) return qn_result(0, QN_EBADF, 0);
    struct qn_gro_state *st = (struct qn_gro_state *)scratch;
    uint8_t *messages = scratch + QN_GRO_HEADER_BYTES;
    uint8_t *recs = qn_at(records);
    int32_t filled = qn_gro_deliver(st, messages, recs, 0, count, size);
    /* Waiting messages hold the buffers: read no more until they are all delivered. */
    if (st->count > 0 || filled >= count) return qn_result(filled, 0, st->count > 0 ? QN_RESULT_BACKLOG : 0);
    /* One recvmmsg takes up to a message per free slot, so lone datagrams cost what the per-datagram path costs, and
     * every coalesced message adds its segments on top. */
    int32_t vlen = count - filled;
    struct mmsghdr msgs[QN_MAX_BATCH];
    struct iovec iov[QN_MAX_BATCH];
    union {
        char buf[CMSG_SPACE(sizeof(int32_t)) + QN_RECV_CONTROL_SPACE];
        struct cmsghdr align;
    } control[QN_MAX_BATCH];
    memset(msgs, 0, sizeof(struct mmsghdr) * (size_t)vlen);
    for (int32_t i = 0; i < vlen; i++) {
        iov[i].iov_base = messages + (size_t)i * QN_GRO_MESSAGE_BYTES;
        iov[i].iov_len = QN_GRO_MESSAGE_BYTES;
        msgs[i].msg_hdr.msg_iov = &iov[i];
        msgs[i].msg_hdr.msg_iovlen = 1;
        msgs[i].msg_hdr.msg_name = &st->from[i];
        msgs[i].msg_hdr.msg_namelen = sizeof st->from[i];
        msgs[i].msg_hdr.msg_control = control[i].buf;
        msgs[i].msg_hdr.msg_controllen = sizeof control[i].buf;
    }
    int r;
    do {
        __atomic_fetch_add(&qn_recv_syscalls, 1, __ATOMIC_RELAXED);
        r = recvmmsg(fd, msgs, (unsigned)vlen, MSG_DONTWAIT, NULL);
    } while (r < 0 && errno == EINTR);
    if (r < 0) {
        if (errno == EAGAIN || errno == EWOULDBLOCK) return qn_result(filled, 0, 0);
        return qn_result(filled, qn_code_of_read(fd, errno), 0);
    }
    for (int i = 0; i < r; i++) {
        st->length[i] = (int32_t)msgs[i].msg_len;
        st->segment[i] = qn_gro_segment_size(&msgs[i].msg_hdr);
        st->truncated[i] = (msgs[i].msg_hdr.msg_flags & MSG_TRUNC) != 0;
        qn_facts_of(&msgs[i].msg_hdr, &st->facts[i]);
    }
    st->first = 0;
    st->count = r;
    filled = qn_gro_deliver(st, messages, recs, filled, count, size);
    return qn_result(filled, 0, st->count > 0 ? QN_RESULT_BACKLOG : 0);
#else
    (void)fd, (void)records, (void)count, (void)size;
    return qn_result(0, QN_ENOSYS, 0);
#endif
}

/* The socket's pending error, cleared by reading it: 0 when it has none, a QN code otherwise; -QN_EBADF when the
 * descriptor is no longer a socket. */
QN_EXPORT int32_t qn_udp_error(int32_t fd) {
    int value = 0;
    socklen_t len = sizeof value;
    if (getsockopt(fd, SOL_SOCKET, SO_ERROR, &value, &len) < 0) return -qn_code(errno);
    return value == 0 ? 0 : qn_code(value);
}

QN_EXPORT int32_t qn_fd_budget(void) {
    struct rlimit limit;
    if (getrlimit(RLIMIT_NOFILE, &limit) < 0) return -qn_code(errno);
    int64_t soft = limit.rlim_cur == RLIM_INFINITY ? INT32_MAX : (int64_t)limit.rlim_cur;
    /* /dev/fd lists this process's open descriptors on Darwin and (as /proc/self/fd) on Linux and Android. */
    DIR *dir = opendir("/dev/fd");
    if (dir == NULL) return -qn_code(errno);
    int64_t open_now = -1; /* the listing's own descriptor */
    struct dirent *entry;
    while ((entry = readdir(dir)) != NULL) {
        if (entry->d_name[0] != '.') open_now++;
    }
    closedir(dir);
    int64_t left = soft - open_now;
    return left < 0 ? 0 : (int32_t)(left > INT32_MAX ? INT32_MAX : left);
}

#if QN_KQUEUE
QN_EXPORT int32_t qn_host_has(int64_t record) {
    const uint8_t *key = qn_at(record);
    struct ifaddrs *all = NULL;
    if (getifaddrs(&all) != 0) return -qn_code(errno);
    int has = 0;
    for (struct ifaddrs *a = all; a != NULL && !has; a = a->ifa_next) {
        if (a->ifa_addr == NULL || !(a->ifa_flags & IFF_UP)) continue;
        if (a->ifa_addr->sa_family != AF_INET && a->ifa_addr->sa_family != AF_INET6) continue;
        struct sockaddr_storage s;
        memset(&s, 0, sizeof s);
        memcpy(&s, a->ifa_addr, a->ifa_addr->sa_family == AF_INET ? sizeof(struct sockaddr_in) : sizeof(struct sockaddr_in6));
        uint8_t k[QN_ADDRESS_BYTES];
        qn_from_sockaddr(&s, k);
        has = memcmp(k, key, 4) == 0 && memcmp(k + 8, key + 8, 16) == 0;
    }
    freeifaddrs(all);
    return has;
}
#else
/* Only Darwin opens siblings bound to an address (QN_CAP_SIBLINGS), so only Darwin asks after one. */
QN_EXPORT int32_t qn_host_has(int64_t record) {
    (void)record;
    return -QN_ENOSYS;
}
#endif

QN_EXPORT int32_t qn_strerror(int32_t err, int64_t out, int32_t capacity) {
    char *buf = (char *)qn_at(out);
    if (buf == NULL || capacity < 1) return -QN_EINVAL;
    buf[0] = '\0';
#if defined(_GNU_SOURCE) && (defined(__GLIBC__) || defined(__BIONIC__))
    /* glibc and bionic (API 23 and newer) under _GNU_SOURCE: char *strerror_r(int, char *, size_t); the text may be a static string,
     * not [buf]. */
    const char *text = strerror_r(err, buf, (size_t)capacity);
    if (text == NULL) return -QN_OTHER;
    if (text != buf) {
        strncpy(buf, text, (size_t)capacity - 1);
        buf[capacity - 1] = '\0';
    }
#else
    /* XSI variant (musl, Darwin): int strerror_r(int, char *, size_t). */
    int failed = strerror_r(err, buf, (size_t)capacity);
    if (failed == ERANGE) return -QN_EINVAL; /* no room for the whole text */
    if (failed != 0) return -QN_OTHER;
#endif
    return (int32_t)strlen(buf);
}

QN_EXPORT int32_t qn_close(int32_t fd) {
    qn_gro_release(fd);
    return close(fd) < 0 ? -qn_code(errno) : 0;
}

/* Linux asks SIOCGIFMTU; Darwin reads the interface's link entry. */
QN_EXPORT int32_t qn_interface_mtus(int64_t out, int32_t capacity) {
    struct ifaddrs *all = NULL;
    if (getifaddrs(&all) != 0) return -qn_code(errno);
#if !defined(__APPLE__)
    int probe = qn_socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC);
#endif
    int32_t n = 0;
    for (struct ifaddrs *a = all; a != NULL; a = a->ifa_next) {
        if (a->ifa_addr == NULL || !(a->ifa_flags & IFF_UP)) continue;
        if (a->ifa_addr->sa_family != AF_INET && a->ifa_addr->sa_family != AF_INET6) continue;
        int32_t mtu = -1;
#if defined(__APPLE__)
        for (struct ifaddrs *l = all; l != NULL; l = l->ifa_next) {
            if (l->ifa_addr != NULL && l->ifa_addr->sa_family == AF_LINK && l->ifa_data != NULL && strcmp(l->ifa_name, a->ifa_name) == 0) {
                mtu = (int32_t)((struct if_data *)l->ifa_data)->ifi_mtu;
                break;
            }
        }
#else
        struct ifreq req;
        memset(&req, 0, sizeof req);
        strncpy(req.ifr_name, a->ifa_name, IFNAMSIZ - 1);
        if (probe >= 0 && ioctl(probe, SIOCGIFMTU, &req) == 0) mtu = req.ifr_mtu;
#endif
        if (mtu <= 0) continue;
        if (n < capacity) {
            uint8_t *r = (uint8_t *)qn_at(out) + (size_t)n * QN_MTU_RECORD;
            struct sockaddr_storage s;
            memset(&s, 0, sizeof s);
            memcpy(&s, a->ifa_addr, a->ifa_addr->sa_family == AF_INET ? sizeof(struct sockaddr_in) : sizeof(struct sockaddr_in6));
            memset(r, 0, QN_MTU_RECORD);
            qn_from_sockaddr(&s, r);
            int32_t loopback = (a->ifa_flags & IFF_LOOPBACK) ? 1 : 0;
            memcpy(r + QN_MTU_BYTES, &mtu, 4);
            memcpy(r + QN_MTU_LOOPBACK, &loopback, 4);
        }
        n++;
    }
#if !defined(__APPLE__)
    if (probe >= 0) close(probe);
#endif
    freeifaddrs(all);
    return n;
}
