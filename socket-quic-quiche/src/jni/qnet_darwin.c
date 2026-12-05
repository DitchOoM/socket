/*
 * qnet on Darwin: sendmsg_x / recvmsg_x, the kernel's batched calls. They are exported by libsystem_kernel but not
 * declared in the public SDK, so they are resolved at run time (dlsym) and never linked: a system without them
 * reports no QN_CAP_MULTI, and a consumer that may not use private calls (an app store build) asks for one datagram
 * per call instead. Included by qnet_udp.c on Darwin only.
 */
#if QN_PUBLIC_SDK_ONLY

static int qn_msg_x_available(void) { return 0; }

/* Never called: qn_msg_x_available() answers no, so every send and receive goes one datagram per call. */
static int64_t qn_send_x(int fd, int family, uint8_t *base, int32_t stride, uint8_t *records, int32_t count) {
    return qn_send_one(fd, family, base, stride, records, count);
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
#define QN_MSG_X_USABLE 1
#define QN_MSG_X_ABSENT 2  /* not exported by this system */
#define QN_MSG_X_FAILED 3  /* exported, but the self-test below did not get back what it sent */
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
    qn_msg_x_state = works ? QN_MSG_X_USABLE : QN_MSG_X_FAILED;
}

static int qn_msg_x_available(void) {
    pthread_once(&qn_msg_x_once, qn_msg_x_resolve);
    return qn_msg_x_state == QN_MSG_X_USABLE;
}

/* sendmsg_x on a connected socket: every record targets the connected peer (sendmsg_x takes no destination).
 * A batch naming destinations goes one datagram per call. */
static int64_t qn_send_x(int fd, int family, uint8_t *base, int32_t stride, uint8_t *records, int32_t count) {
    for (int32_t i = 0; i < count; i++) {
        int32_t target_family;
        memcpy(&target_family, records + (size_t)i * QN_SEND_RECORD + 8, 4);
        if (target_family != 0) return qn_send_one(fd, family, base, stride, records, count);
    }
    struct qn_msghdr_x msgs[QN_MAX_BATCH];
    struct iovec iov[QN_MAX_BATCH];
    int32_t taken = 0;
    while (taken < count) {
        int n = count - taken > QN_MAX_BATCH ? QN_MAX_BATCH : count - taken;
        memset(msgs, 0, sizeof(struct qn_msghdr_x) * (size_t)n);
        for (int i = 0; i < n; i++) {
            int32_t length;
            memcpy(&length, records + (size_t)(taken + i) * QN_SEND_RECORD, 4);
            iov[i].iov_base = base + (size_t)(taken + i) * stride;
            iov[i].iov_len = (size_t)length;
            msgs[i].msg_iov = &iov[i];
            msgs[i].msg_iovlen = 1;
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
