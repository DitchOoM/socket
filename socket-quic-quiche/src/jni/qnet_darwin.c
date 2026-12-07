/*
 * qnet on Darwin: sendmsg_x / recvmsg_x, the kernel's batched calls. They are exported by libsystem_kernel but not
 * declared in the public SDK, so they are resolved at run time (dlsym) and never linked: a system without them
 * reports no QN_CAP_MULTI, and a consumer that may not use private calls (an app store build) asks for one datagram
 * per call instead. Included by qnet_udp.c on Darwin only.
 */
#if QN_PUBLIC_SDK_ONLY

static int qn_msg_x_available(void) { return 0; }

/* Never called: qn_msg_x_available() answers no, so every send and receive goes one datagram per call. */
static int64_t qn_send_x(int fd, int family, int source, uint8_t *base, int32_t stride, uint8_t *records, int32_t count) {
    return qn_send_one(fd, family, source, base, stride, records, count);
}

static int64_t qn_recv_x(int fd, uint8_t *recs, int32_t count, int32_t size) {
    (void)fd;
    (void)recs;
    (void)count;
    (void)size;
    return 0;
}

#else

#include <dlfcn.h>
#include <pthread.h>
#include <sys/time.h>

struct qn_msghdr_x {
    void *msg_name;
    socklen_t msg_namelen;
    struct iovec *msg_iov;
    int msg_iovlen;
    void *msg_control;
    socklen_t msg_controllen;
    int msg_flags;
    size_t msg_datalen;
};

typedef ssize_t (*qn_msg_x_fn)(int, const struct qn_msghdr_x *, unsigned int, int);

static qn_msg_x_fn qn_sendmsg_x;
static qn_msg_x_fn qn_recvmsg_x;
static pthread_once_t qn_msg_x_once = PTHREAD_ONCE_INIT;

/* What this process found of the batched calls, once: 0 = not looked at yet. */
#define QN_MSG_X_USABLE 1         /* connected sockets and named destinations both passed the self-test */
#define QN_MSG_X_ABSENT 2         /* not exported by this system */
#define QN_MSG_X_FAILED 3         /* exported, but the connected self-test did not get back what it sent */
#define QN_MSG_X_CONNECTED_ONLY 4 /* connected passed; named destinations did not, so they go one datagram per call */
static int qn_msg_x_state;

/* Two datagrams of different lengths and bytes through sendmsg_x on a connected loopback pair of `family`, the peer
 * named as `peer_family` sees it (an IPv4 peer of an IPv6 socket is IPv4-mapped, as on a dual-stack client), read back
 * with plain recv: 1 when both arrive whole, in order, byte for byte. */
static int qn_msg_x_pair_works(int family, int peer_family) {
    int ok = 0;
    int receiver = socket(peer_family, SOCK_DGRAM, 0), sender = socket(family, SOCK_DGRAM, 0);
    struct sockaddr_storage at;
    memset(&at, 0, sizeof at);
    socklen_t at_len;
    if (receiver < 0 || sender < 0) goto done;
    if (peer_family == AF_INET) {
        struct sockaddr_in *a = (struct sockaddr_in *)&at;
        a->sin_len = sizeof *a;
        a->sin_family = AF_INET;
        a->sin_addr.s_addr = htonl(INADDR_LOOPBACK);
        at_len = sizeof *a;
    } else {
        struct sockaddr_in6 *a = (struct sockaddr_in6 *)&at;
        a->sin6_len = sizeof *a;
        a->sin6_family = AF_INET6;
        a->sin6_addr = in6addr_loopback;
        at_len = sizeof *a;
    }
    if (bind(receiver, (struct sockaddr *)&at, at_len) < 0 || getsockname(receiver, (struct sockaddr *)&at, &at_len) < 0) goto done;
    struct sockaddr_storage to;
    socklen_t to_len = at_len;
    memcpy(&to, &at, sizeof to);
    if (family == AF_INET6 && peer_family == AF_INET) {
        int off = 0;
        setsockopt(sender, IPPROTO_IPV6, IPV6_V6ONLY, &off, sizeof off);
        struct sockaddr_in6 *m = (struct sockaddr_in6 *)&to;
        uint16_t port = ((struct sockaddr_in *)&at)->sin_port;
        memset(&to, 0, sizeof to);
        m->sin6_len = sizeof *m;
        m->sin6_family = AF_INET6;
        m->sin6_port = port;
        m->sin6_addr.s6_addr[10] = 0xff;
        m->sin6_addr.s6_addr[11] = 0xff;
        memcpy(&m->sin6_addr.s6_addr[12], &((struct sockaddr_in *)&at)->sin_addr, 4);
        to_len = sizeof *m;
    }
    if (connect(sender, (struct sockaddr *)&to, to_len) < 0) goto done;
    struct timeval wait = {1, 0};
    setsockopt(receiver, SOL_SOCKET, SO_RCVTIMEO, &wait, sizeof wait);
    uint8_t first[97], second[1201], got[1300];
    memset(first, 0xa5, sizeof first);
    for (size_t i = 0; i < sizeof second; i++) second[i] = (uint8_t)i;
    struct iovec iov[2] = {{first, sizeof first}, {second, sizeof second}};
    struct qn_msghdr_x msgs[2];
    memset(msgs, 0, sizeof msgs);
    for (int i = 0; i < 2; i++) {
        msgs[i].msg_iov = &iov[i];
        msgs[i].msg_iovlen = 1;
    }
    if (qn_sendmsg_x(sender, msgs, 2, 0) != 2) goto done;
    if (recv(receiver, got, sizeof got, 0) != (ssize_t)sizeof first || memcmp(got, first, sizeof first) != 0) goto done;
    if (recv(receiver, got, sizeof got, 0) != (ssize_t)sizeof second || memcmp(got, second, sizeof second) != 0) goto done;
    ok = 1;
done:
    if (receiver >= 0) close(receiver);
    if (sender >= 0) close(sender);
    return ok;
}

/* Two datagrams of different lengths and bytes through sendmsg_x from an unconnected wildcard socket of `family`, each
 * naming its destination (a loopback receiver of `peer_family`, IPv4-mapped on an IPv6 socket) and its source with the
 * PKTINFO message a server reply carries, read back with recvfrom: 1 when both arrive whole, in order, byte for byte,
 * from loopback and the sender's port. Darwin's header says sendmsg_x takes no address or ancillary data; its kernel
 * sends such a batch a datagram at a time inside the call (sendit per message), which this proves on the running one. */
static int qn_msg_x_named_works(int family, int peer_family) {
    int ok = 0;
    int receiver = socket(peer_family, SOCK_DGRAM, 0), sender = socket(family, SOCK_DGRAM, 0);
    struct sockaddr_storage at, wild, mine;
    memset(&at, 0, sizeof at);
    memset(&wild, 0, sizeof wild);
    socklen_t at_len, mine_len = sizeof mine;
    if (receiver < 0 || sender < 0) goto done;
    uint8_t target[24];
    int32_t record_family = peer_family == AF_INET ? 4 : 6;
    uint64_t hi = 0, lo = 1; /* ::1 */
    if (peer_family == AF_INET) {
        struct sockaddr_in *a = (struct sockaddr_in *)&at;
        a->sin_len = sizeof *a;
        a->sin_family = AF_INET;
        a->sin_addr.s_addr = htonl(INADDR_LOOPBACK);
        at_len = sizeof *a;
        lo = INADDR_LOOPBACK;
    } else {
        struct sockaddr_in6 *a = (struct sockaddr_in6 *)&at;
        a->sin6_len = sizeof *a;
        a->sin6_family = AF_INET6;
        a->sin6_addr = in6addr_loopback;
        at_len = sizeof *a;
    }
    if (bind(receiver, (struct sockaddr *)&at, at_len) < 0 || getsockname(receiver, (struct sockaddr *)&at, &at_len) < 0) goto done;
    int32_t port = ntohs(peer_family == AF_INET ? ((struct sockaddr_in *)&at)->sin_port : ((struct sockaddr_in6 *)&at)->sin6_port);
    memcpy(target, &record_family, 4);
    memcpy(target + 4, &port, 4);
    memcpy(target + 8, &hi, 8);
    memcpy(target + 16, &lo, 8);
    if (family == AF_INET6) {
        int off = 0;
        setsockopt(sender, IPPROTO_IPV6, IPV6_V6ONLY, &off, sizeof off);
        wild.ss_len = sizeof(struct sockaddr_in6);
    } else {
        wild.ss_len = sizeof(struct sockaddr_in);
    }
    wild.ss_family = (sa_family_t)family;
    if (bind(sender, (struct sockaddr *)&wild, wild.ss_len) < 0 || getsockname(sender, (struct sockaddr *)&mine, &mine_len) < 0) goto done;
    struct sockaddr_storage to;
    socklen_t to_len = qn_to_sockaddr(target, family, &to);
    union {
        char buf[QN_PKTINFO_SPACE];
        struct cmsghdr align;
    } control;
    socklen_t used = qn_put_source(control.buf, 0, target);
    if (to_len == 0 || used == 0) goto done;
    struct timeval wait = {1, 0};
    setsockopt(receiver, SOL_SOCKET, SO_RCVTIMEO, &wait, sizeof wait);
    uint8_t first[97], second[1201], got[1300];
    memset(first, 0x5a, sizeof first);
    for (size_t i = 0; i < sizeof second; i++) second[i] = (uint8_t)(i * 7);
    struct iovec iov[2] = {{first, sizeof first}, {second, sizeof second}};
    struct qn_msghdr_x msgs[2];
    memset(msgs, 0, sizeof msgs);
    for (int i = 0; i < 2; i++) {
        msgs[i].msg_iov = &iov[i];
        msgs[i].msg_iovlen = 1;
        msgs[i].msg_name = &to;
        msgs[i].msg_namelen = to_len;
        msgs[i].msg_control = control.buf;
        msgs[i].msg_controllen = used;
    }
    if (qn_sendmsg_x(sender, msgs, 2, 0) != 2) goto done;
    int32_t sender_port = ntohs(family == AF_INET ? ((struct sockaddr_in *)&mine)->sin_port : ((struct sockaddr_in6 *)&mine)->sin6_port);
    for (int i = 0; i < 2; i++) {
        struct sockaddr_storage from;
        socklen_t from_len = sizeof from;
        size_t want = i == 0 ? sizeof first : sizeof second;
        if (recvfrom(receiver, got, sizeof got, 0, (struct sockaddr *)&from, &from_len) != (ssize_t)want ||
            memcmp(got, i == 0 ? first : second, want) != 0)
            goto done;
        uint8_t seen[24];
        int32_t seen_port;
        qn_from_sockaddr(&from, seen);
        memcpy(&seen_port, seen + 4, 4);
        if (memcmp(seen + 8, target + 8, 16) != 0 || seen_port != sender_port) goto done;
    }
    ok = 1;
done:
    if (receiver >= 0) close(receiver);
    if (sender >= 0) close(sender);
    return ok;
}

/* The batched calls are used only if exported and only once the self-test proved they deliver what they are given on
 * every connected shape a client opens: IPv4, IPv6, and an IPv6 socket to an IPv4-mapped peer. Anything else and the
 * whole process sends and receives one datagram per call. */
static void qn_msg_x_resolve(void) {
    qn_sendmsg_x = (qn_msg_x_fn)dlsym(RTLD_DEFAULT, "sendmsg_x");
    qn_recvmsg_x = (qn_msg_x_fn)dlsym(RTLD_DEFAULT, "recvmsg_x");
    if (qn_sendmsg_x == NULL || qn_recvmsg_x == NULL) {
        qn_msg_x_state = QN_MSG_X_ABSENT;
        return;
    }
    int works = qn_msg_x_pair_works(AF_INET, AF_INET) && qn_msg_x_pair_works(AF_INET6, AF_INET6) &&
                qn_msg_x_pair_works(AF_INET6, AF_INET);
    int named = works && qn_msg_x_named_works(AF_INET, AF_INET) && qn_msg_x_named_works(AF_INET6, AF_INET6) &&
                qn_msg_x_named_works(AF_INET6, AF_INET);
    qn_msg_x_state = named ? QN_MSG_X_USABLE : works ? QN_MSG_X_CONNECTED_ONLY : QN_MSG_X_FAILED;
}

static int qn_msg_x_available(void) {
    pthread_once(&qn_msg_x_once, qn_msg_x_resolve);
    return qn_msg_x_state == QN_MSG_X_USABLE || qn_msg_x_state == QN_MSG_X_CONNECTED_ONLY;
}

/* Whether a batch naming its destination (an unconnected server socket's replies) may ride sendmsg_x. */
static int qn_msg_x_named(void) {
    pthread_once(&qn_msg_x_once, qn_msg_x_resolve);
    return qn_msg_x_state == QN_MSG_X_USABLE;
}

/* Same target and same source: the target record at +8 and the source record right after it. */
static int qn_same_target(const uint8_t *a, const uint8_t *b) { return memcmp(a + 8, b + 8, 48) == 0; }

/* sendmsg_x, one call per run of datagrams to the same target from the same source (at most QN_MAX_BATCH). A connected
 * socket's records name no target: its batch is one run, which the kernel sends as one list. A named target (an
 * unconnected server socket's reply) carries its address and source PKTINFO in each message, and the kernel sends those
 * a datagram at a time inside the call: that saves a system call per datagram, not the kernel's per-datagram work.
 * One call per run keeps the count taken exact: the kernel says how many went only when the call stops at a full
 * buffer or a datagram too large, and returns any other refusal alone; a run's datagrams share destination and source,
 * so that refusal is its first datagram's. (A route that vanishes in the middle of a call is the exception: what the call
 * sent before is counted as not taken, and the QUIC peer drops the duplicates.) A named run on a kernel whose named form
 * failed the self-test, or a target this socket cannot name, goes one datagram per call. */
static int64_t qn_send_x(int fd, int family, int source, uint8_t *base, int32_t stride, uint8_t *records, int32_t count) {
    struct qn_msghdr_x msgs[QN_MAX_BATCH];
    struct iovec iov[QN_MAX_BATCH];
    struct sockaddr_storage to;
    union {
        char buf[QN_PKTINFO_SPACE];
        struct cmsghdr align;
    } control;
    int32_t taken = 0;
    while (taken < count) {
        uint8_t *first = records + (size_t)taken * QN_SEND_RECORD;
        int n = 1;
        while (taken + n < count && n < QN_MAX_BATCH && qn_same_target(first, records + (size_t)(taken + n) * QN_SEND_RECORD)) n++;
        int32_t target_family;
        memcpy(&target_family, first + 8, 4);
        socklen_t to_len = target_family == 0 ? 0 : qn_to_sockaddr(first + 8, family, &to);
        if (target_family != 0 && (to_len == 0 || !qn_msg_x_named())) {
            int64_t r = qn_send_one(fd, family, source, base + (size_t)taken * stride, stride, first, n);
            taken += (int32_t)(r & 0xffffffff);
            int32_t code = (int32_t)((r >> 32) & 0xffff);
            if (code != 0) return qn_result(taken, code, 0);
            continue;
        }
        socklen_t used = target_family == 0 || source != QN_SOURCE_NAMED ? 0 : qn_put_source(control.buf, 0, first + QN_SEND_SOURCE);
        memset(msgs, 0, sizeof(struct qn_msghdr_x) * (size_t)n);
        for (int i = 0; i < n; i++) {
            int32_t length;
            memcpy(&length, records + (size_t)(taken + i) * QN_SEND_RECORD, 4);
            iov[i].iov_base = base + (size_t)(taken + i) * stride;
            iov[i].iov_len = (size_t)length;
            msgs[i].msg_iov = &iov[i];
            msgs[i].msg_iovlen = 1;
            if (to_len != 0) {
                msgs[i].msg_name = &to;
                msgs[i].msg_namelen = to_len;
            }
            if (used > 0) {
                msgs[i].msg_control = control.buf;
                msgs[i].msg_controllen = used;
            }
        }
        ssize_t r;
        do {
            r = qn_sendmsg_x(fd, msgs, (unsigned)n, 0);
        } while (r < 0 && errno == EINTR);
        if (r < 0) return qn_result(taken, qn_code(errno), 0);
        if (r == 0) return qn_result(taken, QN_EAGAIN, 0);
        taken += (int32_t)r;
    }
    return qn_result(taken, 0, 0);
}

/* recvmsg_x reports no MSG_TRUNC and clips msg_datalen to the buffers: each message gets a second, one-byte buffer
 * past its slot, so a datagram longer than the slot shows as msg_datalen > size. */
static int64_t qn_recv_x(int fd, uint8_t *recs, int32_t count, int32_t size) {
    struct qn_msghdr_x msgs[QN_MAX_BATCH];
    struct iovec iov[QN_MAX_BATCH][2];
    uint8_t past[QN_MAX_BATCH];
    struct sockaddr_storage from[QN_MAX_BATCH];
    union {
        char buf[QN_PKTINFO_SPACE];
        struct cmsghdr align;
    } control[QN_MAX_BATCH];
    memset(msgs, 0, sizeof(struct qn_msghdr_x) * (size_t)count);
    for (int32_t i = 0; i < count; i++) {
        int64_t address;
        memcpy(&address, recs + (size_t)i * QN_RECV_RECORD, 8);
        iov[i][0].iov_base = qn_at(address);
        iov[i][0].iov_len = (size_t)size;
        iov[i][1].iov_base = &past[i];
        iov[i][1].iov_len = 1;
        msgs[i].msg_iov = iov[i];
        msgs[i].msg_iovlen = 2;
        msgs[i].msg_name = &from[i];
        msgs[i].msg_namelen = sizeof from[i];
        msgs[i].msg_control = control[i].buf;
        msgs[i].msg_controllen = sizeof control[i].buf;
    }
    ssize_t r;
    do {
        r = qn_recvmsg_x(fd, msgs, (unsigned)count, MSG_DONTWAIT);
    } while (r < 0 && errno == EINTR);
    if (r < 0) return errno == EAGAIN || errno == EWOULDBLOCK ? 0 : qn_result(0, qn_code(errno), 0);
    for (ssize_t i = 0; i < r; i++) {
        uint8_t *rec = recs + (size_t)i * QN_RECV_RECORD;
        size_t got = msgs[i].msg_datalen;
        int truncated = got > (size_t)size || (msgs[i].msg_flags & MSG_TRUNC) != 0;
        qn_put_received(rec, (int32_t)(got > (size_t)size ? (size_t)size : got), truncated);
        qn_from_sockaddr(&from[i], rec + 16);
        struct msghdr h;
        memset(&h, 0, sizeof h);
        h.msg_control = msgs[i].msg_control;
        h.msg_controllen = msgs[i].msg_controllen;
        qn_dest_of(&h, rec + QN_RECV_DEST);
    }
    return qn_result((int32_t)r, 0, 0);
}

#endif /* QN_PUBLIC_SDK_ONLY */
