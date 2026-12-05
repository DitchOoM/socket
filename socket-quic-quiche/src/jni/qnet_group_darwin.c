/*
 * qnet on Darwin: a wildcard server socket's bound members. Included by qnet_udp.c on Darwin only.
 *
 * A reply from an unconnected wildcard socket costs the kernel a source-address selection and a route lookup per
 * datagram, and those sends serialize across threads; the same reply from a socket bound to the one address costs half
 * as much and scales (measured on a LAN: 12.7 µs per datagram with sendmsg_x and PKTINFO against 6.9 µs bound). So the
 * wildcard socket heads a group: the first datagram that reaches it on an address the host has binds a member socket to
 * that address and the same port (SO_REUSEADDR lets a specific address share the wildcard's port; the kernel delivers to
 * the most specific socket, so the address's datagrams arrive on the member from then on), and every reply naming that
 * address as its source leaves by the member, with no PKTINFO. An address with no member yet, one whose bind was refused
 * and IPv6 link-local addresses (which need a scope) are served by the wildcard socket exactly as before.
 *
 * The caller sees one descriptor, the wildcard's: qn_poller_add/modify/remove on it register every member under its token,
 * and qn_udp_recv on it reads the sockets the poller last reported ready (all of them when no poller has it). Members are
 * made and retired on the thread that receives (the loop's); senders on any thread read the published member set inside
 * enter/leave, and a retired set's leaving descriptors are closed by whoever leaves it last. Sets are freed with the group.
 * A member whose address went away stays bound (an address that comes back works again) until the group is full and a
 * new address needs its place: then members whose addresses the host no longer has are retired.
 */
#include <ifaddrs.h>
#include <net/if.h>

#define QN_GROUP_MAX 32       /* members per group; an address beyond them is served by the wildcard socket */
#define QN_GROUP_TABLE 65536  /* descriptors a group's sockets may have */
#define QN_GROUP_RETRY_NS 1000000000LL /* after a refused member, the next is tried this much later */

struct qn_member {
    uint8_t key[24]; /* the address as a receive record's destination: family, port 0, hi, lo */
    int fd;
    int family; /* AF_INET or AF_INET6 */
};

/* One published member set, never changed once published. */
struct qn_members {
    struct qn_members *older; /* the set this one replaced: freed with the group */
    int users;                /* senders inside a call with this set */
    int retired;              /* replaced: its leaving descriptors close once no sender is inside */
    int closed;
    int leaving_count;
    int leaving[QN_GROUP_MAX];
    int count;
    struct qn_member m[QN_GROUP_MAX];
};

struct qn_group {
    int wild;   /* the wildcard socket: the descriptor the caller holds */
    int port;   /* its port */
    int rcvbuf; /* what each member asks of the kernel, as the wildcard did */
    int sndbuf;
    int dont_fragment; /* qn_udp_set_dont_fragment was called on the wildcard: every member gets DF */
    /* The loop poller the group's sockets are registered with (0 = none), and the token they carry. Loop thread. */
    int64_t poller;
    int32_t token;
    int write_interest;
    /* The sockets the poller reported readable and not yet read dry. Loop thread. */
    int ready_count;
    int ready[QN_GROUP_MAX + 1];
    /* When a member was last refused (its bind, its registration, or no place left): no address is admitted again until
     * QN_GROUP_RETRY_NS later, so an address that cannot have a member costs one attempt a second, not one a datagram.
     * Loop thread. */
    int64_t refused_at;
    struct qn_members *current;
};

static struct qn_group *qn_group_table[QN_GROUP_TABLE];

/* The group a descriptor heads or is a member of, NULL for any other descriptor. */
static struct qn_group *qn_group_of(int fd) {
    return fd >= 0 && fd < QN_GROUP_TABLE ? __atomic_load_n(&qn_group_table[fd], __ATOMIC_ACQUIRE) : NULL;
}

static void qn_group_mark(int fd, struct qn_group *g) {
    if (fd >= 0 && fd < QN_GROUP_TABLE) __atomic_store_n(&qn_group_table[fd], g, __ATOMIC_RELEASE);
}

/* Closes a retired set's leaving descriptors, once, when the last sender inside it has left. */
static void qn_members_settle(struct qn_members *set) {
    if (__atomic_load_n(&set->retired, __ATOMIC_SEQ_CST) && __atomic_load_n(&set->users, __ATOMIC_SEQ_CST) == 0 &&
        !__atomic_exchange_n(&set->closed, 1, __ATOMIC_SEQ_CST)) {
        for (int i = 0; i < set->leaving_count; i++) close(set->leaving[i]);
    }
}

static void qn_members_leave(struct qn_members *set) {
    __atomic_fetch_sub(&set->users, 1, __ATOMIC_SEQ_CST);
    qn_members_settle(set);
}

/* A sender's view of the member set: the set stays as read, its descriptors open, until qn_members_leave. */
static struct qn_members *qn_members_enter(struct qn_group *g) {
    for (;;) {
        struct qn_members *set = __atomic_load_n(&g->current, __ATOMIC_SEQ_CST);
        __atomic_fetch_add(&set->users, 1, __ATOMIC_SEQ_CST);
        if (__atomic_load_n(&g->current, __ATOMIC_SEQ_CST) == set) return set;
        /* Replaced between the read and the count: its descriptors may be closing. */
        qn_members_leave(set);
    }
}

/* The member bound to the address `key` names (family, hi, lo; the port is not compared), or NULL. */
static const struct qn_member *qn_member_at(const struct qn_members *set, const uint8_t *key) {
    for (int i = 0; i < set->count; i++) {
        const uint8_t *k = set->m[i].key;
        if (memcmp(k, key, 4) == 0 && memcmp(k + 8, key + 8, 16) == 0) return &set->m[i];
    }
    return NULL;
}

static int64_t qn_group_now(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (int64_t)t.tv_sec * 1000000000LL + t.tv_nsec;
}

/* Registers `fd` with the group's poller, under its token, carrying the descriptor so a wait knows which socket, or
 * takes it off: 0, or the negated QN_E* code of a registration the poller refused. */
static int32_t qn_group_watch(struct qn_group *g, int fd, int add) {
    if (g->poller == 0) return 0;
    qn_poller *p = (qn_poller *)(uintptr_t)g->poller;
    void *udata = (void *)(intptr_t)((int64_t)(uint32_t)g->token | ((int64_t)(fd + 1) << 32));
    struct kevent ev[2];
    int n = 0;
    if (add) {
        EV_SET(&ev[n++], fd, EVFILT_READ, EV_ADD, 0, 0, udata);
        if (g->write_interest) EV_SET(&ev[n++], fd, EVFILT_WRITE, EV_ADD, 0, 0, udata);
    } else {
        EV_SET(&ev[n++], fd, EVFILT_READ, EV_DELETE, 0, 0, NULL);
        EV_SET(&ev[n++], fd, EVFILT_WRITE, EV_DELETE, 0, 0, NULL);
    }
    struct kevent out[2];
    for (int i = 0; i < n; i++) ev[i].flags |= EV_RECEIPT;
    int got = kevent(p->pfd, ev, n, out, n, NULL);
    if (got < 0) return add ? -qn_code(errno) : 0;
    for (int i = 0; add && i < got; i++) {
        if ((out[i].flags & EV_ERROR) && out[i].data != 0) return -qn_code((int)out[i].data);
    }
    return 0;
}

/* A socket bound to the address `key` names, on the group's port, or -1. */
static int qn_group_bind(struct qn_group *g, const uint8_t *key, int *family_out) {
    int32_t key_family;
    memcpy(&key_family, key, 4);
    int family = key_family == 4 ? AF_INET : AF_INET6;
    uint8_t record[24];
    memcpy(record, key, 24);
    memcpy(record + 4, &g->port, 4);
    struct sockaddr_storage at;
    socklen_t at_len = qn_to_sockaddr(record, family, &at);
    if (at_len == 0) return -1;
    int fd = socket(family, SOCK_DGRAM, 0);
    if (fd < 0) return -1;
    if (fd >= QN_GROUP_TABLE) goto failed;
    int on = 1;
    if (fcntl(fd, F_SETFD, FD_CLOEXEC) < 0 || fcntl(fd, F_SETFL, fcntl(fd, F_GETFL) | O_NONBLOCK) < 0) goto failed;
    if (setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &on, sizeof on) < 0) goto failed;
    if (family == AF_INET6 && setsockopt(fd, IPPROTO_IPV6, IPV6_V6ONLY, &on, sizeof on) < 0) goto failed;
    if (g->rcvbuf > 0) setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &g->rcvbuf, sizeof g->rcvbuf);
    if (g->sndbuf > 0) setsockopt(fd, SOL_SOCKET, SO_SNDBUF, &g->sndbuf, sizeof g->sndbuf);
    if (g->dont_fragment) {
        if (family == AF_INET6 && setsockopt(fd, IPPROTO_IPV6, IPV6_DONTFRAG, &on, sizeof on) < 0) goto failed;
        if (family == AF_INET && setsockopt(fd, IPPROTO_IP, IP_DONTFRAG, &on, sizeof on) < 0) goto failed;
    }
    if (bind(fd, (struct sockaddr *)&at, at_len) < 0) goto failed;
    *family_out = family;
    return fd;
failed:
    close(fd);
    return -1;
}

/* Whether the host has the address `key` names on an interface that is up. */
static int qn_group_host_has(struct ifaddrs *all, const uint8_t *key) {
    for (struct ifaddrs *a = all; a != NULL; a = a->ifa_next) {
        if (a->ifa_addr == NULL || !(a->ifa_flags & IFF_UP)) continue;
        if (a->ifa_addr->sa_family != AF_INET && a->ifa_addr->sa_family != AF_INET6) continue;
        struct sockaddr_storage s;
        memset(&s, 0, sizeof s);
        memcpy(&s, a->ifa_addr, a->ifa_addr->sa_family == AF_INET ? sizeof(struct sockaddr_in) : sizeof(struct sockaddr_in6));
        uint8_t k[24];
        qn_from_sockaddr(&s, k);
        if (memcmp(k, key, 4) == 0 && memcmp(k + 8, key + 8, 16) == 0) return 1;
    }
    return 0;
}

/* Publishes `next` in place of the current set, which retires: what it holds and `next` does not closes once its last
 * sender leaves. Loop thread. */
static void qn_group_publish(struct qn_group *g, struct qn_members *next) {
    struct qn_members *old = g->current;
    next->older = old;
    old->leaving_count = 0;
    for (int i = 0; i < old->count; i++) {
        int kept = 0;
        for (int j = 0; j < next->count; j++) kept |= next->m[j].fd == old->m[i].fd;
        if (kept) continue;
        old->leaving[old->leaving_count++] = old->m[i].fd;
        qn_group_watch(g, old->m[i].fd, 0);
        qn_group_mark(old->m[i].fd, NULL);
        for (int r = 0; r < g->ready_count; r++) {
            if (g->ready[r] == old->m[i].fd) g->ready[r] = g->ready[--g->ready_count];
        }
    }
    for (int j = 0; j < next->count; j++) {
        if (qn_member_at(old, next->m[j].key) == NULL) qn_group_mark(next->m[j].fd, g); /* watched as it was admitted */
    }
    __atomic_store_n(&g->current, next, __ATOMIC_SEQ_CST);
    __atomic_store_n(&old->retired, 1, __ATOMIC_SEQ_CST);
    qn_members_settle(old);
}

/* A datagram reached the wildcard socket on the address `key` names: bind a member there, if it may have one. Loop
 * thread. */
static void qn_group_admit(struct qn_group *g, const uint8_t *key) {
    int32_t family;
    memcpy(&family, key, 4);
    if (family != 4 && family != 6) return;
    uint64_t hi, lo;
    memcpy(&hi, key + 8, 8);
    memcpy(&lo, key + 16, 8);
    if (hi == 0 && lo == 0) return;
    if (family == 6 && (hi >> 54) == 0x3fa) return; /* fe80::/10 needs a scope a member is not bound with */
    struct qn_members *set = g->current;
    if (qn_member_at(set, key) != NULL) return;
    int64_t now = qn_group_now();
    if (g->refused_at != 0 && now - g->refused_at < QN_GROUP_RETRY_NS) return;
    struct qn_members *next = calloc(1, sizeof *next);
    if (next == NULL) return;
    if (set->count == QN_GROUP_MAX) {
        /* Full: members whose addresses the host no longer has give their places up. */
        struct ifaddrs *all = NULL;
        if (getifaddrs(&all) != 0) {
            free(next);
            return;
        }
        for (int i = 0; i < set->count; i++) {
            if (qn_group_host_has(all, set->m[i].key)) next->m[next->count++] = set->m[i];
        }
        freeifaddrs(all);
        if (next->count == QN_GROUP_MAX) {
            free(next);
            g->refused_at = now;
            return;
        }
    } else {
        memcpy(next->m, set->m, sizeof(struct qn_member) * (size_t)set->count);
        next->count = set->count;
    }
    int member_family;
    int fd = qn_group_bind(g, key, &member_family);
    if (fd < 0) {
        g->refused_at = now;
        if (next->count == set->count) {
            free(next);
            return;
        }
    } else if (qn_group_watch(g, fd, 1) != 0) {
        /* A member the poller cannot watch would hold its address's datagrams unread: the wildcard keeps them. */
        close(fd);
        g->refused_at = now;
        if (next->count == set->count) {
            free(next);
            return;
        }
    } else {
        struct qn_member *m = &next->m[next->count++];
        memcpy(m->key, key, 24);
        m->fd = fd;
        m->family = member_family;
    }
    qn_group_publish(g, next);
}

/* Makes the wildcard socket `fd` (bound to `port`) the head of a group. Without memory for one, it serves alone. */
static void qn_group_open(int fd, int port, int rcvbuf, int sndbuf) {
    if (fd >= QN_GROUP_TABLE) return;
    struct qn_group *g = calloc(1, sizeof *g);
    struct qn_members *empty = calloc(1, sizeof *empty);
    if (g == NULL || empty == NULL) {
        free(g);
        free(empty);
        return;
    }
    g->wild = fd;
    g->port = port;
    g->rcvbuf = rcvbuf;
    g->sndbuf = sndbuf;
    g->current = empty;
    qn_group_mark(fd, g);
}

/* Closes the group `fd` heads: its members and its sets. No sender is inside a call on `fd` any more. */
static void qn_group_close(int fd) {
    struct qn_group *g = qn_group_of(fd);
    if (g == NULL || g->wild != fd) return;
    qn_group_mark(fd, NULL);
    struct qn_members *set = g->current;
    for (int i = 0; i < set->count; i++) {
        qn_group_mark(set->m[i].fd, NULL);
        close(set->m[i].fd);
    }
    while (set != NULL) {
        struct qn_members *older = set->older;
        if (set != g->current && !__atomic_exchange_n(&set->closed, 1, __ATOMIC_SEQ_CST)) {
            for (int i = 0; i < set->leaving_count; i++) close(set->leaving[i]);
        }
        free(set);
        set = older;
    }
    free(g);
}

/* qn_udp_set_dont_fragment on the wildcard: every member, now and later, sets DF as well. */
static void qn_group_dont_fragment(int fd) {
    struct qn_group *g = qn_group_of(fd);
    if (g == NULL || g->wild != fd) return;
    g->dont_fragment = 1;
    int on = 1;
    struct qn_members *set = g->current;
    for (int i = 0; i < set->count; i++) {
        if (set->m[i].family == AF_INET6) setsockopt(set->m[i].fd, IPPROTO_IPV6, IPV6_DONTFRAG, &on, sizeof on);
        else setsockopt(set->m[i].fd, IPPROTO_IP, IP_DONTFRAG, &on, sizeof on);
    }
}

/* qn_poller_add / modify / remove of a group's wildcard: the same for every member. 1 when `fd` heads a group. */
static int qn_group_poll_remove(int fd) {
    struct qn_group *g = qn_group_of(fd);
    if (g == NULL || g->wild != fd) return 0;
    qn_group_watch(g, fd, 0);
    for (int i = 0; i < g->current->count; i++) qn_group_watch(g, g->current->m[i].fd, 0);
    g->poller = 0;
    g->ready_count = 0;
    return 1;
}

static int qn_group_poll_add(qn_poller *p, int fd, int32_t token, int32_t *result) {
    struct qn_group *g = qn_group_of(fd);
    if (g == NULL || g->wild != fd) return 0;
    g->poller = (int64_t)(uintptr_t)p;
    g->token = token;
    g->write_interest = 0;
    g->ready_count = 0;
    *result = qn_group_watch(g, fd, 1);
    for (int i = 0; i < g->current->count && *result == 0; i++) *result = qn_group_watch(g, g->current->m[i].fd, 1);
    if (*result != 0) qn_group_poll_remove(fd);
    return 1;
}

static int qn_group_poll_modify(int fd, int writable) {
    struct qn_group *g = qn_group_of(fd);
    if (g == NULL || g->wild != fd || g->poller == 0) return 0;
    g->write_interest = writable;
    qn_poller *p = (qn_poller *)(uintptr_t)g->poller;
    struct qn_members *set = g->current;
    for (int i = -1; i < set->count; i++) {
        int member = i < 0 ? fd : set->m[i].fd;
        void *udata = (void *)(intptr_t)((int64_t)(uint32_t)g->token | ((int64_t)(member + 1) << 32));
        struct kevent ev, out;
        EV_SET(&ev, member, EVFILT_WRITE, (writable ? EV_ADD : EV_DELETE) | EV_RECEIPT, 0, 0, udata);
        kevent(p->pfd, &ev, 1, &out, 1, NULL);
    }
    return 1;
}


/* A wait reported a group socket readable: note it for the next receive. */
static void qn_group_readable(int fd) {
    struct qn_group *g = qn_group_of(fd);
    if (g == NULL) return;
    for (int i = 0; i < g->ready_count; i++) {
        if (g->ready[i] == fd) return;
    }
    if (g->ready_count < QN_GROUP_MAX + 1) g->ready[g->ready_count++] = fd;
}

/* Receives from socket `fd` of the group into `count` records; a member's records get its address as destination, and
 * a datagram that reached the wildcard on an address with no member yet admits one. */
static int64_t qn_group_recv_from(struct qn_group *g, int fd, const struct qn_member *member, int mode, uint8_t *recs,
                                  int32_t count, int32_t size) {
    int64_t r = mode != QN_IO_ONE && qn_msg_x_available() ? qn_recv_x(fd, recs, count, size) : qn_recv_each(fd, recs, count, size);
    int32_t n = (int32_t)(r & 0xffffffff);
    for (int32_t i = 0; i < n; i++) {
        uint8_t *dest = recs + (size_t)i * QN_RECV_RECORD + QN_RECV_DEST;
        if (member != NULL) memcpy(dest, member->key, 24);
        else qn_group_admit(g, dest);
    }
    return r;
}

/* qn_udp_recv on a group: the sockets the poller reported ready, each read dry before the next; every socket when no
 * poller has the group. */
static int64_t qn_group_recv(struct qn_group *g, int mode, uint8_t *recs, int32_t count, int32_t size) {
    int32_t filled = 0;
    if (g->poller == 0) {
        struct qn_members *set = g->current;
        for (int i = -1; i < set->count && filled < count; i++) {
            const struct qn_member *member = i < 0 ? NULL : &set->m[i];
            int64_t r = qn_group_recv_from(g, i < 0 ? g->wild : member->fd, member, mode, recs + (size_t)filled * QN_RECV_RECORD,
                                           count - filled, size);
            filled += (int32_t)(r & 0xffffffff);
            int32_t code = (int32_t)((r >> 32) & 0xffff);
            if (code != 0) return qn_result(filled, code, 0);
            set = g->current; /* an admit may have published a new set: the loop thread's own */
        }
        return qn_result(filled, 0, 0);
    }
    while (filled < count && g->ready_count > 0) {
        int fd = g->ready[0];
        const struct qn_member *member = NULL;
        if (fd != g->wild) {
            struct qn_members *set = g->current;
            for (int i = 0; i < set->count && member == NULL; i++) {
                if (set->m[i].fd == fd) member = &set->m[i];
            }
            if (member == NULL) { /* retired since the wait */
                g->ready[0] = g->ready[--g->ready_count];
                continue;
            }
        }
        int32_t want = count - filled;
        int64_t r = qn_group_recv_from(g, fd, member, mode, recs + (size_t)filled * QN_RECV_RECORD, want, size);
        int32_t n = (int32_t)(r & 0xffffffff);
        int32_t code = (int32_t)((r >> 32) & 0xffff);
        filled += n;
        if (code != 0) return qn_result(filled, code, 0);
        if (n < want) {
            /* Read dry. An admit may have reordered the list, so find it again. */
            for (int i = 0; i < g->ready_count; i++) {
                if (g->ready[i] == fd) {
                    g->ready[i] = g->ready[--g->ready_count];
                    break;
                }
            }
        }
    }
    return qn_result(filled, 0, 0);
}

/* qn_udp_send on a group: each run of datagrams from one source leaves by the member bound to it, naming no source,
 * or by the wildcard socket with the source named, as without a group. */
static int64_t qn_group_send(struct qn_group *g, int family, int mode, uint8_t *base, int32_t stride, uint8_t *records,
                             int32_t count) {
    struct qn_members *set = qn_members_enter(g);
    int32_t taken = 0;
    int64_t result = 0;
    while (taken < count) {
        uint8_t *first = records + (size_t)taken * QN_SEND_RECORD;
        int n = 1;
        while (taken + n < count && memcmp(first + QN_SEND_SOURCE, records + (size_t)(taken + n) * QN_SEND_RECORD + QN_SEND_SOURCE, 24) == 0)
            n++;
        int32_t target_family, source_family;
        memcpy(&target_family, first + 8, 4);
        memcpy(&source_family, first + QN_SEND_SOURCE, 4);
        const struct qn_member *m = target_family != 0 && target_family == source_family ? qn_member_at(set, first + QN_SEND_SOURCE) : NULL;
        int fd = m != NULL ? m->fd : g->wild;
        int out_family = m != NULL ? m->family : family;
        int source = m != NULL ? QN_SOURCE_BOUND : QN_SOURCE_NAMED;
        int64_t r = mode != QN_IO_ONE && qn_msg_x_available()
                        ? qn_send_x(fd, out_family, source, base + (size_t)taken * stride, stride, first, n)
                        : qn_send_one(fd, out_family, source, base + (size_t)taken * stride, stride, first, n);
        taken += (int32_t)(r & 0xffffffff);
        int32_t code = (int32_t)((r >> 32) & 0xffff);
        if (code != 0) {
            result = qn_result(taken, code, 0);
            break;
        }
    }
    qn_members_leave(set);
    return result != 0 ? result : qn_result(taken, 0, 0);
}
