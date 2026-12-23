/*
 * qnet's own red tests, below any binding: build and run on each kernel with
 *   cc -O1 -Wall -o /tmp/qnet_selftest quic-quiche/src/qnet/test/qnet_selftest.c && /tmp/qnet_selftest
 * Every mode the kernel offers is driven: a batch refused part way reports exactly how many datagrams went, a
 * segmented batch arrives as its datagrams with their own lengths and bytes, and the poller wakes and reports.
 */
#define QN_SELFTEST 1

/* What qnet.c defines before any include: the shim below includes the socket headers first. */
#if defined(__APPLE__) && !defined(__APPLE_USE_RFC_3542)
#define __APPLE_USE_RFC_3542
#endif
#if defined(__linux__) && !defined(_GNU_SOURCE)
#define _GNU_SOURCE
#endif

#include <errno.h>
#include <signal.h>
#include <sys/socket.h>
#include <sys/uio.h>

/* The send shim: every sendmsg the library makes goes through here (the real one is called until a test arms a
 * refusal), counted with its flags. A refusal is armed by naming the call, counted from zero since the last reset, that
 * fails with `shim_errno`; every later call reaches the kernel again. */
static int shim_calls, shim_dontwait_calls, shim_fail_at = -1, shim_errno;
static ssize_t shim_sendmsg(int fd, const struct msghdr *h, int flags) {
    int n = shim_calls++;
    if (flags & MSG_DONTWAIT) shim_dontwait_calls++;
    if (n == shim_fail_at) {
        errno = shim_errno;
        return -1;
    }
    return sendmsg(fd, h, flags);
}
#define sendmsg shim_sendmsg

#include "../qnet.c"

#include <ifaddrs.h>
#include <net/if.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#ifdef __linux__
#include <linux/sock_diag.h>
#endif
#include <stdio.h>
#include <time.h>

static int failures = 0;
#define CHECK(cond, ...)                                                   \
    do {                                                                   \
        if (!(cond)) {                                                     \
            failures++;                                                    \
            printf("FAIL %s:%d: ", __FILE__, __LINE__);                    \
            printf(__VA_ARGS__);                                           \
            printf("\n");                                                  \
        }                                                                  \
    } while (0)

#define STRIDE 70016
#define SLOTS 32
/* Loopback delivery is not synchronous on every kernel (WSL2 lands a datagram about a millisecond after send), so the
 * test waits for what it expects to arrive, up to this long, rather than sleeping a fixed time. */
#define WAIT_MS 1000

static int64_t now_ms(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (int64_t)t.tv_sec * 1000 + t.tv_nsec / 1000000;
}

/* Waits until what the kernel has queued for `fd` stops growing. A segmented message reaches a receiver in pieces while
 * the kernel is still delivering it, so a read that starts at the first piece sees the message split; the receive
 * queue's memory (SO_MEMINFO) holding steady for a few polls means the delivery is over. Without SO_MEMINFO the
 * caller's own wait for the expected datagrams is all there is. */
static void wait_queue_settled(int fd) {
#ifdef SO_MEMINFO
    uint32_t mem[SK_MEMINFO_VARS];
    uint32_t last = 0;
    int stable = 0;
    int64_t deadline = now_ms() + WAIT_MS;
    while (stable < 4 && now_ms() < deadline) {
        socklen_t len = sizeof mem;
        if (getsockopt(fd, SOL_SOCKET, SO_MEMINFO, mem, &len) != 0) return;
        stable = mem[SK_MEMINFO_RMEM_ALLOC] != 0 && mem[SK_MEMINFO_RMEM_ALLOC] == last ? stable + 1 : 0;
        last = mem[SK_MEMINFO_RMEM_ALLOC];
        usleep(1000);
    }
#else
    (void)fd;
#endif
}

/* Blocks until `fd` has `events` or WAIT_MS passes; returns whether it did. */
static int wait_fd(int fd, short events) {
    struct pollfd p = {fd, events, 0};
    return poll(&p, 1, WAIT_MS) > 0 && (p.revents & events);
}

static uint8_t spec_a[QN_SPEC_BYTES], spec_b[QN_SPEC_BYTES];
static uint8_t send_records[QN_SEND_RECORD * SLOTS];
static uint8_t recv_records[QN_RECV_RECORD * 64];
static uint8_t *send_base;
static uint8_t *recv_bufs[64];

static void put_record(uint8_t *r, int32_t family, int32_t port, uint64_t hi, uint64_t lo) {
    memcpy(r, &family, 4);
    memcpy(r + 4, &port, 4);
    memcpy(r + 8, &hi, 8);
    memcpy(r + 16, &lo, 8);
    memset(r + QN_ADDRESS_SCOPE, 0, 4);
}

static int32_t rec_int(const uint8_t *r, int off) {
    int32_t v;
    memcpy(&v, r + off, 4);
    return v;
}

enum { FIRST_PORT = 12000, LAST_PORT = 32000, MOST_PORTS = 64 };

/* A port no system hands out by itself (Linux starts at 32768, macOS and Windows at 49152), another one each time and in each process. An
 * ephemeral port is free only for the bind that got it: other processes are given ports by the thousand while tests run, and macOS picks a
 * wildcard's without looking at sockets bound to one address of it. */
static int32_t a_port_no_system_hands_out(void) {
    static uint32_t drawn;
    if (drawn == 0) drawn = (uint32_t)getpid() * 2654435761u ^ (uint32_t)now_ms();
    drawn = drawn * 1664525u + 1013904223u;
    return FIRST_PORT + (int32_t)((drawn >> 8) % (LAST_PORT - FIRST_PORT + 1));
}

/* Opens the wildcard `spec` asks for on a port no system hands out; one that another process holds, in either family, is passed over. */
static int open_wildcard_spec(uint8_t *spec) {
    int fd = -QN_EADDRINUSE;
    for (int tries = 0; tries < MOST_PORTS && fd == -QN_EADDRINUSE; tries++) {
        int32_t port = a_port_no_system_hands_out();
        memcpy(spec + QN_SPEC_BIND + 4, &port, 4);
        fd = qn_udp_open_socket((int64_t)(uintptr_t)spec);
    }
    return fd;
}

static int open_socket(uint8_t *spec, int family, const uint8_t *peer_local) {
    memset(spec, 0, QN_SPEC_BYTES);
    if (family == 4) put_record(spec + QN_SPEC_BIND, 4, 0, 0, 0x7f000001);
    else put_record(spec + QN_SPEC_BIND, 6, 0, 0, 1);
    if (peer_local != NULL) memcpy(spec + QN_SPEC_PEER, peer_local, QN_ADDRESS_BYTES);
    qn_spec_put((int64_t)(uintptr_t)spec, QN_SPEC_RCVBUF, 4 << 20);
    qn_spec_put((int64_t)(uintptr_t)spec, QN_SPEC_SNDBUF, 2 << 20);
    int fd = qn_udp_open_socket((int64_t)(uintptr_t)spec);
    if (fd >= 0) CHECK(qn_udp_set_dont_fragment(fd, family) == 0, "family %d: DF refused", family);
    return fd;
}

static void fill(int32_t i, int32_t length) {
    put_record(send_records + i * QN_SEND_RECORD + QN_SEND_TARGET, 0, 0, 0, 0);
    memcpy(send_records + i * QN_SEND_RECORD, &length, 4);
    memset(send_base + (size_t)i * STRIDE, 'a' + i, (size_t)length);
}

static int32_t receive_all(int poller_fd_unused, int fd, int mode, int32_t expected, int32_t *lengths) {
    (void)poller_fd_unused;
    int32_t got = 0;
    int64_t deadline = now_ms() + WAIT_MS;
    while (got < expected && now_ms() < deadline) {
        for (int i = 0; i < 64; i++) {
            int64_t a = (int64_t)(uintptr_t)recv_bufs[i];
            memcpy(recv_records + i * QN_RECV_RECORD, &a, 8);
        }
        int64_t r = qn_udp_recv(fd, mode, (int64_t)(uintptr_t)recv_records, 64, 2048);
        int32_t n = (int32_t)(r & 0xffffffff);
        for (int i = 0; i < n && got < 64; i++) {
            int32_t length = rec_int(recv_records + i * QN_RECV_RECORD, 8);
            lengths[got] = length;
            CHECK(recv_bufs[i][0] == recv_bufs[i][length - 1], "datagram %d is torn", got);
            lengths[got] |= (int32_t)recv_bufs[i][0] << 24;
            got++;
        }
        if (n == 0) usleep(1000);
    }
    return got;
}

static void batch_round_trip(int family, int mode, int segments) {
    int server = open_socket(spec_b, family, NULL);
    CHECK(server >= 0, "server open %d", server);
    int client = open_socket(spec_a, family, spec_b + QN_SPEC_LOCAL);
    CHECK(client >= 0, "client open %d", client);
    int32_t sizes[] = {1200, 1200, 1200, 1200, 1200, 700, 1200, 1200, 1200};
    int32_t n = 9;
    for (int32_t i = 0; i < n; i++) fill(i, sizes[i]);
    int64_t r = qn_udp_send(client, family, mode, (int64_t)(uintptr_t)send_base, STRIDE,
                            (int64_t)(uintptr_t)send_records, n, segments);
    CHECK((r & 0xffffffff) == n && ((r >> 32) & 0xffff) == 0, "family %d mode %d: sent %lld", family, mode,
          (long long)(r & 0xffffffff));
    int32_t lengths[64];
    int32_t got = receive_all(0, server, mode, n, lengths);
    CHECK(got == n, "family %d mode %d: received %d of %d", family, mode, got, n);
    for (int32_t i = 0; i < got && i < n; i++) {
        CHECK((lengths[i] & 0xffffff) == sizes[i] && (lengths[i] >> 24) == 'a' + i,
              "family %d mode %d: datagram %d has length %d tag %c", family, mode, i, lengths[i] & 0xffffff,
              lengths[i] >> 24);
    }
    /* The source of what arrived is the client's own local address. */
    CHECK(memcmp(recv_records + QN_RECV_FROM, spec_a + QN_SPEC_LOCAL, QN_ADDRESS_BYTES) == 0, "family %d: source differs from client", family);

    /* A refusal part way: datagram 3 goes where this socket cannot send (an IPv6 address from an IPv4 socket, port 0
     * from an IPv6 one). Exactly 3 were taken, and the refusal is named; the datagrams after it stay unsent. */
    for (int32_t i = 0; i < 6; i++) {
        fill(i, 1000);
        memcpy(send_records + i * QN_SEND_RECORD + QN_SEND_TARGET, spec_a + QN_SPEC_LOCAL, QN_ADDRESS_BYTES);
    }
    put_record(send_records + 3 * QN_SEND_RECORD + QN_SEND_TARGET, 6, family == 6 ? 0 : 4433, 0, 1);
    r = qn_udp_send(server, family, mode, (int64_t)(uintptr_t)send_base, STRIDE, (int64_t)(uintptr_t)send_records, 6,
                    segments);
    CHECK((r & 0xffffffff) == 3, "family %d mode %d: refused batch took %lld, want 3", family, mode,
          (long long)(r & 0xffffffff));
    CHECK(((r >> 32) & 0xffff) != 0, "family %d mode %d: no refusal named", family, mode);
    printf("family %d mode %d: refusal code %lld\n", family, mode, (long long)((r >> 32) & 0xffff));
    got = receive_all(0, client, mode, 3, lengths);
    CHECK(got == 3, "family %d mode %d: after refusal received %d", family, mode, got);

    /* The same on a connected socket, where the batched calls take no destinations: datagram 3 is larger than any
     * IPv4 datagram. */
    if (family == 4) {
        for (int32_t i = 0; i < 6; i++) fill(i, i == 3 ? 70000 : 1000);
        r = qn_udp_send(client, family, mode, (int64_t)(uintptr_t)send_base, STRIDE, (int64_t)(uintptr_t)send_records,
                        6, segments);
        CHECK((r & 0xffffffff) == 3 && ((r >> 32) & 0xffff) == QN_EMSGSIZE,
              "mode %d: connected refused batch took %lld code %lld, want 3 and EMSGSIZE", mode,
              (long long)(r & 0xffffffff), (long long)((r >> 32) & 0xffff));
        got = receive_all(0, server, mode, 3, lengths);
        CHECK(got == 3, "mode %d: after connected refusal received %d", mode, got);
    }

    /* Unconnected replies: one batch to the client, by its address. */
    for (int32_t i = 0; i < 4; i++) {
        fill(i, 900);
        memcpy(send_records + i * QN_SEND_RECORD + QN_SEND_TARGET, spec_a + QN_SPEC_LOCAL, QN_ADDRESS_BYTES);
    }
    r = qn_udp_send(server, family, mode, (int64_t)(uintptr_t)send_base, STRIDE, (int64_t)(uintptr_t)send_records, 4,
                    segments);
    CHECK((r & 0xffffffff) == 4, "family %d mode %d: replies sent %lld", family, mode, (long long)(r & 0xffffffff));
    got = receive_all(0, client, mode, 4, lengths);
    CHECK(got == 4, "family %d mode %d: replies received %d", family, mode, got);
    qn_close(client);
    qn_close(server);
}


#ifdef __linux__
/* A kernel that says EINVAL to a group and takes each datagram of it alone, as 4.18 to 6.13 do when the datagrams are over the device's MTU.
 * Every kernel can be made to: a socket that sends no checksums may not send groups. Each datagram goes, and groups are not given up for it. */
static void refused_group_goes_one_by_one(void) {
    int server = open_socket(spec_b, 4, NULL);
    int client = open_socket(spec_a, 4, spec_b + QN_SPEC_LOCAL);
    int on = 1;
    CHECK(setsockopt(client, SOL_SOCKET, SO_NO_CHECK, &on, sizeof on) == 0, "SO_NO_CHECK: errno %d", errno);
    for (int32_t i = 0; i < 9; i++) fill(i, 1200);
    int64_t r = qn_udp_send(client, 4, QN_IO_SEGMENT, (int64_t)(uintptr_t)send_base, STRIDE,
                            (int64_t)(uintptr_t)send_records, 9, QN_GSO_MAX_SEGMENTS);
    CHECK((r & 0xffffffff) == 9 && ((r >> 32) & 0xffff) == 0, "a group refused with EINVAL: took %lld of 9, code %lld",
          (long long)(r & 0xffffffff), (long long)((r >> 32) & 0xffff));
    CHECK((r & QN_RESULT_SEGMENT_REFUSED) == 0, "groups were given up for one refusal");
    int32_t lengths[64];
    int32_t got = receive_all(0, server, QN_IO_MULTI, 9, lengths);
    CHECK(got == 9, "received %d of 9", got);
    qn_close(client);
    qn_close(server);
}
#endif

/* A coalesced receive of `total` bytes (value i in segment i) with `gso` as the segment size: how many datagrams, and
 * the exact length and bytes of each, copied into the slots without touching anything but the slots. */
static void split_case(int32_t total, int32_t gso, int32_t want_count, int32_t want_last) {
    static uint8_t data[70000];
    for (int32_t i = 0; i < total; i++) data[i] = (uint8_t)(gso > 0 ? i / gso : 0);
    struct sockaddr_storage from;
    memset(&from, 0, sizeof from);
    struct sockaddr_in *a = (struct sockaddr_in *)&from;
    a->sin_family = AF_INET;
    a->sin_port = htons(4433);
    a->sin_addr.s_addr = htonl(0x7f000001);
    memset(recv_records, 0, sizeof recv_records);
    for (int i = 0; i < 64; i++) {
        memset(recv_bufs[i], 0xEE, 2048);
        int64_t addr = (int64_t)(uintptr_t)recv_bufs[i];
        memcpy(recv_records + i * QN_RECV_RECORD, &addr, 8);
    }
    int32_t n = qn_gro_count(total, gso);
    CHECK(n == want_count, "total %d gso %d: %d datagrams, want %d", total, gso, n, want_count);
    struct qn_facts facts = {.hops = -1};
    int32_t written = qn_gro_split(data, total, gso, 0, recv_records, 64, 2048, &from, &facts);
    CHECK(written == want_count, "total %d gso %d: wrote %d, want %d", total, gso, written, want_count);
    for (int32_t i = 0; i < written; i++) {
        int32_t length = rec_int(recv_records + i * QN_RECV_RECORD, 8);
        int32_t want = i == want_count - 1 ? want_last : gso;
        CHECK(length == want, "total %d gso %d: datagram %d has length %d, want %d", total, gso, i, length, want);
        CHECK(rec_int(recv_records + i * QN_RECV_RECORD, QN_RECV_OUTCOME) == QN_RECV_WHOLE, "total %d gso %d: datagram %d not whole",
              total, gso, i);
        for (int32_t b = 0; b < length; b++) {
            if (recv_bufs[i][b] != (uint8_t)i) {
                CHECK(0, "total %d gso %d: datagram %d byte %d is %d", total, gso, i, b, recv_bufs[i][b]);
                break;
            }
        }
        CHECK(length >= 2048 || recv_bufs[i][length] == 0xEE, "total %d gso %d: datagram %d overran its length", total,
              gso, i);
        CHECK(rec_int(recv_records + i * QN_RECV_RECORD, 16) == 4 && rec_int(recv_records + i * QN_RECV_RECORD, 20) == 4433,
              "datagram %d lost its source", i);
    }
    CHECK(written >= want_count || written == 64, "total %d gso %d: slots", total, gso);
}

static void gro_split(void) {
    split_case(1200 * 5, 1200, 5, 1200);   /* all full */
    split_case(1200 * 4 + 700, 1200, 5, 700); /* short last segment */
    split_case(1200, 1200, 1, 1200);       /* gso == length: no split */
    split_case(700, 1200, 1, 700);         /* shorter than gso: one datagram */
    split_case(900, 0, 1, 900);            /* no gso reported: one datagram */
    split_case(0, 0, 1, 0);                /* an empty datagram is a datagram */
    split_case(64 * 1000, 1000, 64, 1000); /* the kernel's most segments */
    split_case(64, 1, 64, 1);              /* one byte each */
}

/* A coalesced read split into 1,500-byte slots: `truncated` is the kernel's MSG_TRUNC; `want` each datagram's outcome. */
static void split_truncated_case(int32_t total, int32_t gso, int truncated, int32_t want_count, const int32_t *want) {
    static uint8_t data[70000];
    for (int32_t i = 0; i < total; i++) data[i] = (uint8_t)(gso > 0 ? i / gso : 0);
    struct sockaddr_storage from;
    memset(&from, 0, sizeof from);
    struct qn_facts facts = {.hops = -1};
    memset(recv_records, 0, sizeof recv_records);
    for (int i = 0; i < 64; i++) {
        memset(recv_bufs[i], 0xEE, 2048);
        int64_t addr = (int64_t)(uintptr_t)recv_bufs[i];
        memcpy(recv_records + i * QN_RECV_RECORD, &addr, 8);
    }
    int32_t written = qn_gro_split(data, total, gso, truncated, recv_records, 64, 1500, &from, &facts);
    CHECK(written == want_count, "truncated split total %d gso %d: wrote %d, want %d", total, gso, written, want_count);
    for (int32_t i = 0; i < written && i < want_count; i++) {
        int32_t outcome = rec_int(recv_records + i * QN_RECV_RECORD, QN_RECV_OUTCOME);
        CHECK(outcome == want[i], "truncated split total %d gso %d: datagram %d outcome %d, want %d", total, gso, i, outcome,
              want[i]);
        if (outcome == QN_RECV_TRUNCATED) CHECK(recv_bufs[i][0] == 0xEE, "a truncated datagram %d was copied", i);
    }
}

static void gro_split_truncated(void) {
    const int32_t four_long_one_short[] = {QN_RECV_TRUNCATED, QN_RECV_TRUNCATED, QN_RECV_TRUNCATED, QN_RECV_TRUNCATED,
                                           QN_RECV_WHOLE};
    split_truncated_case(1600 * 4 + 900, 1600, 0, 5, four_long_one_short); /* segments longer than a slot */
    const int32_t one_long[] = {QN_RECV_TRUNCATED};
    split_truncated_case(2000, 0, 0, 1, one_long); /* a lone datagram longer than a slot */
    split_truncated_case(1500, 0, 1, 1, one_long); /* the kernel cut it: never whole, whatever fits */
    const int32_t exact[] = {QN_RECV_WHOLE, QN_RECV_WHOLE};
    split_truncated_case(3000, 1500, 0, 2, exact); /* exactly a slot each */
}

static int open_gro_server(int family, int want);

/* Datagrams a byte and far past a 1,500-byte slot arrive QN_RECV_TRUNCATED at every batching; whole ones keep their
 * bytes; and with UDP_GRO, a segmented run longer than a slot is truncated datagram by datagram. Over ::1, which is on
 * lo everywhere: WSL2 routes 127.0.0.1 through a 1,500-byte device that refuses them with DF and loses their fragments. */
static void oversized(int family, int mode, int coalesced) {
    int server = coalesced ? open_gro_server(family, 1) : open_socket(spec_b, family, NULL);
    CHECK(server >= 0, "oversized server open %d", server);
    int client = open_socket(spec_a, family, spec_b + QN_SPEC_LOCAL);
    int32_t sizes[] = {1200, 2000, 1500, 1501, 700, 1600, 1600, 1600, 900};
    int32_t want[] = {QN_RECV_WHOLE,     QN_RECV_TRUNCATED, QN_RECV_WHOLE,     QN_RECV_TRUNCATED, QN_RECV_WHOLE,
                      QN_RECV_TRUNCATED, QN_RECV_TRUNCATED, QN_RECV_TRUNCATED, QN_RECV_WHOLE};
    int32_t n = 9;
    for (int32_t i = 0; i < n; i++) fill(i, sizes[i]);
    int send_mode = coalesced ? QN_IO_SEGMENT : mode;
    int64_t r = qn_udp_send(client, family, send_mode, (int64_t)(uintptr_t)send_base, STRIDE,
                            (int64_t)(uintptr_t)send_records, n, coalesced ? QN_GSO_MAX_SEGMENTS : 1);
    CHECK((r & 0xffffffff) == n, "oversized family %d mode %d: sent %lld, refused with %lld", family, mode,
          (long long)(r & 0xffffffff), (long long)((r >> 32) & 0xffff));
    int32_t got = 0;
    int64_t deadline = now_ms() + WAIT_MS;
    while (got < n && now_ms() < deadline) {
        for (int i = 0; i < 64; i++) {
            int64_t a = (int64_t)(uintptr_t)recv_bufs[i];
            memcpy(recv_records + i * QN_RECV_RECORD, &a, 8);
            int32_t stale = -1;
            memcpy(recv_records + i * QN_RECV_RECORD + QN_RECV_OUTCOME, &stale, 4);
        }
        r = coalesced ? qn_udp_recv_coalesced(server, (int64_t)(uintptr_t)recv_records, 64, 1500)
                      : qn_udp_recv(server, mode, (int64_t)(uintptr_t)recv_records, 64, 1500);
        int32_t k = (int32_t)(r & 0xffffffff);
        for (int32_t i = 0; i < k && got < n; i++, got++) {
            const uint8_t *rec = recv_records + i * QN_RECV_RECORD;
            int32_t outcome = rec_int(rec, QN_RECV_OUTCOME), length = rec_int(rec, 8);
            CHECK(outcome == want[got], "oversized family %d mode %d gro %d: datagram %d (%d bytes) outcome %d, want %d",
                  family, mode, coalesced, got, sizes[got], outcome, want[got]);
            if (outcome == QN_RECV_WHOLE)
                CHECK(length == sizes[got] && recv_bufs[i][0] == 'a' + got, "oversized: datagram %d has length %d tag %c",
                      got, length, recv_bufs[i][0]);
            CHECK(length <= 1500, "oversized: datagram %d reports %d bytes in a 1,500-byte slot", got, length);
        }
        if (k == 0) usleep(1000);
    }
    CHECK(got == n, "oversized family %d mode %d gro %d: received %d of %d", family, mode, coalesced, got, n);
    qn_close(client);
    qn_close(server);
}

/* Reads what `socket` has with the coalescing receive into the 64 slots; appends each datagram's length and tag to
 * `lengths`. Returns the datagrams read, and the most one call returned in `*widest`. */
static int32_t coalesced_all(int fd, int32_t slots, int32_t expected, int32_t *lengths, int32_t got,
                             int32_t *widest) {
    int64_t deadline = now_ms() + WAIT_MS;
    while (got < expected && now_ms() < deadline) {
        for (int i = 0; i < 64; i++) {
            int64_t a = (int64_t)(uintptr_t)recv_bufs[i];
            memcpy(recv_records + i * QN_RECV_RECORD, &a, 8);
        }
        int64_t r = qn_udp_recv_coalesced(fd, (int64_t)(uintptr_t)recv_records, slots, 2048);
        CHECK(((r >> 32) & 0xffff) == 0, "coalesced receive refused with %lld", (long long)((r >> 32) & 0xffff));
        int32_t n = (int32_t)(r & 0xffffffff);
        if (n > *widest) *widest = n;
        for (int i = 0; i < n; i++) {
            int32_t length = rec_int(recv_records + i * QN_RECV_RECORD, 8);
            CHECK(recv_bufs[i][0] == recv_bufs[i][length - 1], "coalesced datagram %d is torn", got);
            lengths[got++] = length | ((int32_t)recv_bufs[i][0] << 24);
        }
        if (n == 0) usleep(1000);
    }
    return got;
}

/* The sender's UDP_SEGMENT groups reach a UDP_GRO receiver coalesced, and come out of the split as the datagrams that
 * were sent: every one byte-exact and in order, from the sender's address; a message that does not fit the free slots
 * stays queued. */
static int open_gro_server(int family, int want);
static void gro_round_trip(int family) {
    memset(spec_b, 0, QN_SPEC_BYTES);
    if (family == 4) put_record(spec_b + QN_SPEC_BIND, 4, 0, 0, 0x7f000001);
    else put_record(spec_b + QN_SPEC_BIND, 6, 0, 0, 1);
    qn_spec_put((int64_t)(uintptr_t)spec_b, QN_SPEC_RCVBUF, 4 << 20);
    int server = open_gro_server(family, 1);
    CHECK(server >= 0, "gro server open %d", server);
    CHECK(qn_udp_dont_fragment(server, family) == 1, "family %d: a UDP_GRO socket has no DF", family);
    int client = open_socket(spec_a, family, spec_b + QN_SPEC_LOCAL);
    /* 16 datagrams of 1200 plus a short last one, twice, as UDP_SEGMENT groups, then one lone datagram. */
    int32_t sent_total = 0, lengths[256], got = 0, widest = 0;
    int32_t want_lengths[256];
    for (int round = 0; round < 3; round++) {
        int32_t k = round == 2 ? 1 : 17;
        /* each datagram its own tag so a misplaced one shows */
        for (int32_t i = 0; i < k; i++) {
            int32_t length = (round < 2 && i == 16) ? 500 : 1200;
            fill(i, length);
            memset(send_base + (size_t)i * STRIDE, 'a' + ((sent_total + i) % 26), (size_t)length);
            want_lengths[sent_total + i] = length | ((int32_t)('a' + ((sent_total + i) % 26)) << 24);
        }
        int64_t r = qn_udp_send(client, family, QN_IO_SEGMENT, (int64_t)(uintptr_t)send_base, STRIDE,
                                (int64_t)(uintptr_t)send_records, k, QN_GSO_MAX_SEGMENTS);
        CHECK((r & 0xffffffff) == k && ((r >> 32) & 0xffff) == 0, "gro: sent %lld of %d", (long long)(r & 0xffffffff), k);
        sent_total += k;
        if (round == 0) {
            /* With 8 free slots a read takes whole messages that fit; one with more datagrams than the slots (the 17 one,
             * unless the kernel delivered it in smaller pieces) comes 8 at a time, or the socket would be deaf for good. */
            CHECK(wait_fd(server, POLLIN), "gro: the 17-datagram message never arrived");
            wait_queue_settled(server);
            int32_t w = 0;
            int32_t before = got;
            (void)before;
            got = coalesced_all(server, 8, 1, lengths, got, &w);
#ifdef __linux__
            struct qn_gro_state *st = (struct qn_gro_state *)(uintptr_t)qn_udp_gro_scratch(server);
            int32_t taken = got - before;
            CHECK(taken > 0 && taken <= 8, "gro: 8 free slots took %d datagrams", taken);
            if (st->count > 0) {
                int32_t next = qn_gro_count(st->length[st->first], st->segment[st->first]);
                CHECK(taken + next > 8, "gro: a waiting %d-datagram message fits the %d free slots yet stayed", next, 8 - taken);
            }
#endif
        }
    }
    got = coalesced_all(server, 64, sent_total, lengths, got, &widest);
    CHECK(got == sent_total, "family %d: received %d of %d", family, got, sent_total);
    for (int32_t i = 0; i < got && i < sent_total; i++)
        CHECK(lengths[i] == want_lengths[i], "family %d: datagram %d is length %d tag %c, want length %d tag %c", family,
              i, lengths[i] & 0xffffff, lengths[i] >> 24, want_lengths[i] & 0xffffff, want_lengths[i] >> 24);
    CHECK(memcmp(recv_records + QN_RECV_FROM, spec_a + QN_SPEC_LOCAL, QN_ADDRESS_BYTES) == 0, "family %d: source differs from the sender", family);
    CHECK(widest > 1, "family %d: no read held more than one datagram: UDP_GRO did not coalesce", family);
    printf("family %d: %d datagrams, widest single read %d\n", family, got, widest);
    qn_close(client);
    qn_close(server);
}

#ifdef __linux__
/* One message of 128 datagrams, twice a batch: kernels since 6.9 let a sender on this host or on a virtual machine beside
 * it make one, and pass it here whole. Every datagram comes, in order, and so does the lone one sent after it. */
static void gro_over_a_batch(int family) {
    int server = open_gro_server(family, 1);
    CHECK(server >= 0, "over a batch: server open %d", server);
    int client = open_socket(spec_a, family, spec_b + QN_SPEC_LOCAL);
    enum { N = 128, BYTES = 100 };
    static uint8_t data[N * BYTES];
    for (int i = 0; i < N; i++) memset(data + i * BYTES, 'a' + i % 26, BYTES);
    struct iovec iov = {.iov_base = data, .iov_len = sizeof data};
    union {
        char buf[CMSG_SPACE(sizeof(uint16_t))];
        struct cmsghdr align;
    } control;
    memset(&control, 0, sizeof control);
    struct msghdr m = {.msg_iov = &iov, .msg_iovlen = 1, .msg_control = control.buf, .msg_controllen = sizeof control.buf};
    struct cmsghdr *c = CMSG_FIRSTHDR(&m);
    c->cmsg_level = SOL_UDP;
    c->cmsg_type = UDP_SEGMENT;
    c->cmsg_len = CMSG_LEN(sizeof(uint16_t));
    uint16_t segment = BYTES;
    memcpy(CMSG_DATA(c), &segment, sizeof segment);
    if (sendmsg(client, &m, 0) < 0) {
        printf("family %d: this kernel sends no %d datagrams at once (errno %d): not tested\n", family, N, errno);
    } else {
        CHECK(sendto(client, data, BYTES, 0, NULL, 0) == BYTES, "over a batch: the lone datagram was not sent");
        static int32_t lengths[N + 64];
        int32_t widest = 0, got = coalesced_all(server, 64, N + 1, lengths, 0, &widest);
        CHECK(got == N + 1, "family %d: %d of %d datagrams came from a message larger than a batch", family, got, N + 1);
        for (int32_t i = 0; i < got && i < N; i++)
            CHECK(lengths[i] == (BYTES | ((int32_t)('a' + i % 26) << 24)), "over a batch: datagram %d is out of place", i);
    }
    qn_close(client);
    qn_close(server);
}
#endif

/* Sends `k` datagrams numbered from `seq` (tag = seq + i, 1200 bytes, the last `last` bytes) and records what must arrive. */
static int32_t send_run(int client, int family, int mode, int32_t k, int32_t seq, int32_t last, int32_t *want,
                        int32_t at) {
    for (int32_t i = 0; i < k; i++) {
        int32_t length = i == k - 1 ? last : 1200;
        fill(i, length);
        memset(send_base + (size_t)i * STRIDE, 'a' + ((seq + i) % 26), (size_t)length);
        want[at + i] = length | ((int32_t)('a' + ((seq + i) % 26)) << 24);
    }
    /* A send buffer still holding undelivered datagrams reports would-block: wait for it to drain and send the rest. */
    int32_t sent = 0;
    int64_t deadline = now_ms() + WAIT_MS;
    int64_t r = 0;
    while (sent < k) {
        r = qn_udp_send(client, family, mode, (int64_t)(uintptr_t)(send_base + (size_t)sent * STRIDE), STRIDE,
                        (int64_t)(uintptr_t)(send_records + (size_t)sent * QN_SEND_RECORD), k - sent, QN_GSO_MAX_SEGMENTS);
        sent += (int32_t)(r & 0xffffffff);
        int32_t code = (int32_t)((r >> 32) & 0xffff);
        if (sent == k) break;
        if (code != QN_EAGAIN || now_ms() >= deadline) break;
        wait_fd(client, POLLOUT);
    }
    CHECK(sent == k && ((r >> 32) & 0xffff) == 0, "run: sent %d of %d, code %lld", sent, k, (long long)((r >> 32) & 0xffff));
    return at + k;
}

static int open_gro_server(int family, int want) {
    memset(spec_b, 0, QN_SPEC_BYTES);
    if (family == 4) put_record(spec_b + QN_SPEC_BIND, 4, 0, 0, 0x7f000001);
    else put_record(spec_b + QN_SPEC_BIND, 6, 0, 0, 1);
    qn_spec_put((int64_t)(uintptr_t)spec_b, QN_SPEC_RCVBUF, 4 << 20);
    int fd = qn_udp_open_socket((int64_t)(uintptr_t)spec_b);
    if (fd >= 0 && want) CHECK(qn_udp_set_gro(fd) == 1, "family %d: UDP_GRO not on", family);
    if (fd >= 0) CHECK(qn_udp_set_dont_fragment(fd, family) == 0, "family %d: DF refused", family);
    return fd;
}

/* One recvmmsg batch that holds lone datagrams and coalesced messages together: everything arrives in order, byte-exact,
 * with the lone ones neither merged nor lost. */
static void gro_mixed(int family) {
    int server = open_gro_server(family, 1);
    CHECK(server >= 0, "mixed server open %d", server);
    int client = open_socket(spec_a, family, spec_b + QN_SPEC_LOCAL);
    int32_t want[256], lengths[256], at = 0, widest = 0, got = 0;
    int32_t plan[][3] = {{3, QN_IO_ONE, 700}, {10, QN_IO_SEGMENT, 400}, {2, QN_IO_ONE, 1200}, {5, QN_IO_SEGMENT, 900},
                         {1, QN_IO_ONE, 64},  {12, QN_IO_SEGMENT, 1200}, {4, QN_IO_ONE, 333}};
    for (unsigned p = 0; p < sizeof plan / sizeof plan[0]; p++) {
        at = send_run(client, family, plan[p][1], plan[p][0], at, plan[p][2], want, at);
    }
    got = coalesced_all(server, 64, at, lengths, got, &widest);
    CHECK(got == at, "family %d mixed: received %d of %d", family, got, at);
    for (int32_t i = 0; i < got && i < at; i++)
        CHECK(lengths[i] == want[i], "family %d mixed: datagram %d is length %d tag %c, want length %d tag %c", family, i,
              lengths[i] & 0xffffff, lengths[i] >> 24, want[i] & 0xffffff, want[i] >> 24);
    printf("family %d mixed: %d datagrams, widest single read %d\n", family, got, widest);
    qn_close(client);
    qn_close(server);
}

/* Reads until `expected` datagrams have arrived (waiting up to WAIT_MS for stragglers) and a call then returns nothing;
 * returns the receive calls that delivered something, plus the final empty one. */
static int64_t drain_calls(int fd, int coalesced, int32_t *datagrams, int32_t expected) {
    int64_t calls = 1, deadline = now_ms() + WAIT_MS;
    *datagrams = 0;
    for (;;) {
        for (int i = 0; i < 64; i++) {
            int64_t a = (int64_t)(uintptr_t)recv_bufs[i];
            memcpy(recv_records + i * QN_RECV_RECORD, &a, 8);
        }
        int64_t r = coalesced ? qn_udp_recv_coalesced(fd, (int64_t)(uintptr_t)recv_records, 64, 2048)
                              : qn_udp_recv(fd, QN_IO_MULTI, (int64_t)(uintptr_t)recv_records, 64, 2048);
        int32_t n = (int32_t)(r & 0xffffffff);
        if (n > 0) {
            calls++;
            *datagrams += n;
            continue;
        }
        if (*datagrams >= expected || now_ms() >= deadline) break;
        wait_fd(fd, POLLIN);
    }
    return calls;
}

/* Lone datagrams (no GSO from the sender) must cost a GRO socket no more receive syscalls than the per-datagram path. */
static void gro_lone_syscalls(int family) {
    int64_t calls[2];
    for (int coalesced = 0; coalesced <= 1; coalesced++) {
        int server = open_gro_server(family, coalesced);
        int client = open_socket(spec_a, family, spec_b + QN_SPEC_LOCAL);
        int32_t want[256];
        for (int round = 0; round < 4; round++) send_run(client, family, QN_IO_ONE, 16, round * 16, 1200, want, 0);
        int32_t datagrams;
        wait_fd(server, POLLIN);
        wait_queue_settled(server);
        calls[coalesced] = drain_calls(server, coalesced, &datagrams, 64);
        CHECK(datagrams == 64, "family %d lone (%s): received %d of 64", family, coalesced ? "gro" : "plain", datagrams);
        qn_close(client);
        qn_close(server);
    }
    printf("family %d: 64 lone datagrams cost %lld receive syscalls per-datagram, %lld with GRO on\n", family,
           (long long)calls[0], (long long)calls[1]);
    CHECK(calls[1] <= calls[0], "family %d: GRO on made %lld receive syscalls for lone datagrams, per-datagram %lld", family,
          (long long)calls[1], (long long)calls[0]);
}

#ifdef __linux__
/* Pages of [addr, addr + bytes) the kernel holds in memory (mincore), and the process's resident set in KiB. */
static int64_t resident_pages(int64_t addr, size_t bytes) {
    size_t pages = bytes / 4096;
    unsigned char *vec = malloc(pages);
    int64_t n = 0;
    if (mincore((void *)(uintptr_t)addr, bytes, vec) != 0) {
        free(vec);
        return -1;
    }
    for (size_t i = 0; i < pages; i++) n += vec[i] & 1;
    free(vec);
    return n;
}

static long process_rss_kb(void) {
    long size = 0, rss = 0;
    FILE *f = fopen("/proc/self/statm", "r");
    if (f == NULL) return -1;
    if (fscanf(f, "%ld %ld", &size, &rss) != 2) rss = -1;
    fclose(f);
    return rss * 4;
}

/* The release policy, read straight off a fresh socket's scratch after one read: every message longer than
 * QN_GRO_RELEASE_ABOVE has its pages given back, and one at or below it may stay resident but only for the pages its
 * own bytes need. The kernel may deliver a segmented send as several smaller messages, so this reports whether the
 * read held a message over the bound; a read that did not proves nothing about release. */
static int gro_release_policy(void) {
    int server = open_gro_server(4, 1);
    int client = open_socket(spec_a, 4, spec_b + QN_SPEC_LOCAL);
    int32_t want[256];
    send_run(client, 4, QN_IO_SEGMENT, 32, 0, 1200, want, 0);
    wait_fd(server, POLLIN);
    wait_queue_settled(server);
    uint8_t *scratch = (uint8_t *)(uintptr_t)qn_udp_gro_scratch(server);
    struct qn_gro_state *st = (struct qn_gro_state *)scratch;
    for (int i = 0; i < 64; i++) {
        int64_t a = (int64_t)(uintptr_t)recv_bufs[i];
        memcpy(recv_records + i * QN_RECV_RECORD, &a, 8);
    }
    int64_t r = qn_udp_recv_coalesced(server, (int64_t)(uintptr_t)recv_records, 64, 2048);
    int32_t datagrams = (int32_t)(r & 0xffffffff), messages = st->first;
    int exercised = 0;
    if (datagrams != 32 || st->count != 0) {
        /* Part of the send had not arrived when the read started: not a read the policy can be judged on. */
        int32_t rest;
        drain_calls(server, 1, &rest, 0);
    } else {
        for (int j = 0; j < messages; j++) {
            int32_t length = st->length[j];
            int64_t bytes = ((int64_t)length + 4095) & ~4095LL;
            int64_t resident = resident_pages((int64_t)(uintptr_t)scratch + QN_GRO_HEADER_BYTES + (int64_t)j * QN_GRO_MESSAGE_BYTES,
                                              QN_GRO_MESSAGE_BYTES);
            if (length > QN_GRO_RELEASE_ABOVE) {
                exercised = 1;
                CHECK(resident == 0, "a delivered %d-byte message (slot %d) kept %lld pages", length, j, (long long)resident);
            } else {
                CHECK(resident <= bytes / 4096 + 1, "a delivered %d-byte message (slot %d) holds %lld pages, its bytes need %lld",
                      length, j, (long long)resident, (long long)(bytes / 4096));
            }
        }
        printf("a 32-datagram read held %d messages%s\n", messages, exercised ? ", one over the release bound" : "");
    }
    qn_close(client);
    qn_close(server);
    return exercised;
}

/* The release policy on its own, independent of how this host's kernel coalesces: a message over QN_GRO_RELEASE_ABOVE,
 * placed in a scratch the way a read leaves it, gives its pages back once its datagrams are copied out, and those
 * datagrams arrive whole and in order. */
static void gro_release_deterministic(void) {
    size_t bytes = QN_GRO_HEADER_BYTES + QN_GRO_MESSAGE_BYTES;
    uint8_t *scratch = mmap(NULL, bytes, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    CHECK(scratch != MAP_FAILED, "mmap a scratch");
    if (scratch == MAP_FAILED) return;
    struct qn_gro_state *st = (struct qn_gro_state *)scratch;
    uint8_t *message = scratch + QN_GRO_HEADER_BYTES;
    int32_t segment = 1200, length = QN_GRO_RELEASE_ABOVE + 7 * segment;
    for (int32_t i = 0; i < length; i++) message[i] = (uint8_t)(i / segment + 1);
    st->first = 0;
    st->count = 1;
    st->length[0] = length;
    st->segment[0] = segment;
    st->truncated[0] = 0;
    int32_t want = qn_gro_count(length, segment);
    CHECK(want <= 64, "the message splits into %d datagrams, more than the records", want);
    for (int i = 0; i < 64; i++) {
        int64_t a = (int64_t)(uintptr_t)recv_bufs[i];
        memcpy(recv_records + i * QN_RECV_RECORD, &a, 8);
    }
    CHECK(resident_pages((int64_t)(uintptr_t)message, QN_GRO_MESSAGE_BYTES) > 0, "the message's pages were written");
    int32_t filled = qn_gro_deliver(st, message, recv_records, 0, 64, 2048);
    CHECK(filled == want, "delivered %d of %d datagrams", filled, want);
    CHECK(st->count == 0, "%d messages left waiting", st->count);
    for (int32_t d = 0; d < filled; d++)
        CHECK(recv_bufs[d][0] == (uint8_t)(d + 1), "datagram %d starts with %d", d, recv_bufs[d][0]);
    int64_t resident = resident_pages((int64_t)(uintptr_t)message, QN_GRO_MESSAGE_BYTES);
    CHECK(resident == 0, "a delivered %d-byte message kept %lld pages", length, (long long)resident);
    munmap(scratch, bytes);
}

/* The receive scratch costs what the kernel writes into it: a page or so per lone datagram's buffer, not its 4 MiB. */
static void gro_resident(void) {
    int server = open_gro_server(4, 1);
    int client = open_socket(spec_a, 4, spec_b + QN_SPEC_LOCAL);
    int64_t scratch = qn_udp_gro_scratch(server);
    CHECK(scratch != 0, "a GRO socket has a scratch");
    int64_t total = QN_GRO_SCRATCH_BYTES / 4096;
    int64_t a = resident_pages(scratch, QN_GRO_SCRATCH_BYTES);
    long rss_a = process_rss_kb();
    int32_t want[256], datagrams, widest = 0, lengths[256];
    for (int round = 0; round < 313; round++) {
        send_run(client, 4, QN_IO_ONE, 32, 0, 1200, want, 0);
        drain_calls(server, 1, &datagrams, 32);
        CHECK(datagrams == 32, "lone round %d: %d of 32", round, datagrams);
    }
    int64_t b = resident_pages(scratch, QN_GRO_SCRATCH_BYTES);
    long rss_b = process_rss_kb();
    for (int g = 0; g < 4; g++) send_run(client, 4, QN_IO_SEGMENT, 17, 0, 500, want, 0);
    int32_t got = coalesced_all(server, 64, 68, lengths, 0, &widest);
    int32_t more;
    drain_calls(server, 1, &more, 0);
    CHECK(got + more == 68, "coalesced burst delivered %d of 68 datagrams", got + more);
    int64_t c = resident_pages(scratch, QN_GRO_SCRATCH_BYTES);
    long rss_c = process_rss_kb();
    printf("scratch %lld pages virtual: resident %lld after open, %lld after 10016 lone datagrams, %lld after a coalesced burst\n",
           (long long)total, (long long)a, (long long)b, (long long)c);
    printf("process RSS KiB: %ld after open, %ld after 10016 lone datagrams, %ld after a coalesced burst\n", rss_a, rss_b,
           rss_c);
    CHECK(a >= 0 && a <= 4, "open touched %lld scratch pages", (long long)a);
    CHECK(b > 0 && b <= total / 8, "10016 lone datagrams left %lld of %lld scratch pages resident", (long long)b,
          (long long)total);
    /* The release itself is proven by gro_release_deterministic; whether this kernel ever coalesces past the bound
     * depends on its GRO timing, so here it is reported, not required. */
    int exercised = 0;
    for (int attempt = 0; attempt < 8 && !exercised; attempt++) exercised = gro_release_policy();
    if (!exercised)
        printf("info: no 32-datagram segmented send in 8 arrived as a message over %d bytes on this host; the release is "
               "covered by gro_release_deterministic\n", QN_GRO_RELEASE_ABOVE);
    (void)got;
    qn_close(client);
    qn_close(server);
    CHECK(qn_udp_gro_scratch(server) == 0, "closing the socket unmaps its scratch");
}
#endif

/* A socket that takes no more and holds something unread, watched for room alone: the wait sleeps, wakes for the room, and both are told again
 * once it is read again. A socket pair, as a UDP socket is never full for longer than its interface takes. */
static void poller_full_and_unread(void) {
    int ends[2];
    CHECK(socketpair(AF_UNIX, SOCK_STREAM, 0, ends) == 0, "socketpair: %d", errno);
    for (int i = 0; i < 2; i++) fcntl(ends[i], F_SETFL, fcntl(ends[i], F_GETFL) | O_NONBLOCK);
    char block[4096] = {0};
    while (write(ends[0], block, sizeof block) > 0) { }
    CHECK(write(ends[1], block, 1) == 1, "nothing to read");
    int64_t p = qn_poller_open(8);
    CHECK(qn_poller_add(p, ends[0], 3) == 0, "add");
    CHECK(qn_poller_modify(p, ends[0], 3, QN_WATCH_BOTH) == 0, "watch both");
    CHECK(qn_poller_wait(p, QN_WAIT_TIMED, 1000000000LL) >> 1 == 1 && qn_poller_ready_at(p, 0) == ((3 << 2) | QN_READABLE), "unread, not told");
    CHECK(qn_poller_modify(p, ends[0], 3, QN_WATCH_WRITE) == 0, "watch for room alone");
    CHECK(qn_poller_modify(p, ends[0], 3, QN_WATCH_WRITE) == 0, "watch for room alone, twice");
    CHECK(qn_poller_wait(p, QN_WAIT_TIMED, 50000000LL) == 0, "a full socket ended the wait for what it holds unread");
    while (read(ends[1], block, sizeof block) > 0) { }
    CHECK(qn_poller_wait(p, QN_WAIT_TIMED, 1000000000LL) >> 1 == 1 && qn_poller_ready_at(p, 0) == ((3 << 2) | QN_WRITABLE), "room, not told");
    CHECK(qn_poller_modify(p, ends[0], 3, QN_WATCH_READ) == 0, "watch for reading");
    CHECK(qn_poller_wait(p, QN_WAIT_TIMED, 1000000000LL) >> 1 == 1 && qn_poller_ready_at(p, 0) == ((3 << 2) | QN_READABLE), "read again, not told");
    CHECK(qn_poller_remove(p, ends[0]) == 0, "remove");
    qn_poller_close(p);
    close(ends[0]);
    close(ends[1]);
}

static void on_signal(int number) { (void)number; }

typedef struct {
    pthread_t waiter;
    int write_to; /* what the waiter watches: written after the last signal */
} signaller;

/* Signals the waiting thread three times, then gives it something to read. */
static void *signals_then_news(void *arg) {
    signaller *s = arg;
    for (int i = 0; i < 3; i++) {
        usleep(5000);
        pthread_kill(s->waiter, SIGUSR2);
    }
    usleep(5000);
    if (write(s->write_to, "x", 1) != 1) { }
    return NULL;
}

/* A signal (a profiler samples a JVM's threads with one) is no news and no deadline: a wait goes on, for what was left of its time.
 * Without that, zero told a caller that its time had passed after a few milliseconds of thirty seconds. */
static void poller_wait_outlasts_signals(void) {
    struct sigaction ours = {0}, before;
    ours.sa_handler = on_signal;
    sigaction(SIGUSR2, &ours, &before);
    int modes[2] = {QN_WAIT_TIMED, QN_WAIT_FOREVER};
    for (int i = 0; i < 2; i++) {
        int ends[2];
        CHECK(socketpair(AF_UNIX, SOCK_STREAM, 0, ends) == 0, "socketpair: %d", errno);
        int64_t p = qn_poller_open(8);
        CHECK(qn_poller_add(p, ends[0], 3) == 0, "add");
        signaller s = {pthread_self(), ends[1]};
        pthread_t t;
        pthread_create(&t, NULL, signals_then_news, &s);
        int32_t r = qn_poller_wait(p, modes[i], 30000000000LL);
        pthread_join(t, NULL);
        CHECK(r >> 1 == 1 && qn_poller_ready_at(p, 0) == ((3 << 2) | QN_READABLE), "a signal ended a wait of mode %d with %d", modes[i], r);
        qn_poller_close(p);
        close(ends[0]);
        close(ends[1]);
    }
    /* The time is not started again by a signal, and does not end early. */
    int64_t p = qn_poller_open(8);
    int nowhere[2];
    CHECK(pipe(nowhere) == 0, "pipe: %d", errno);
    signaller s = {pthread_self(), nowhere[1]};
    pthread_t t;
    struct timespec t0, t1;
    clock_gettime(CLOCK_MONOTONIC, &t0);
    pthread_create(&t, NULL, signals_then_news, &s);
    CHECK(qn_poller_wait(p, QN_WAIT_TIMED, 60000000LL) == 0, "an idle poller reported something");
    clock_gettime(CLOCK_MONOTONIC, &t1);
    pthread_join(t, NULL);
    int64_t waited = (t1.tv_sec - t0.tv_sec) * 1000000000LL + (t1.tv_nsec - t0.tv_nsec);
    CHECK(waited >= 60000000LL, "a signalled wait of 60 ms ended after %lld ns", (long long)waited);
    qn_poller_close(p);
    close(nowhere[0]);
    close(nowhere[1]);
    sigaction(SIGUSR2, &before, NULL);
}

static int64_t wake_in_handler;
static void wake_on_signal(int number) {
    (void)number;
    qn_poller_wake(wake_in_handler);
}

static void *one_signal(void *arg) {
    usleep(5000);
    pthread_kill(*(pthread_t *)arg, SIGUSR2);
    return NULL;
}

/* The wake is written by the handler of the signal that interrupts the wait, so it lies between the two kernel calls, and still ends the wait. */
static void poller_wake_during_an_interruption(void) {
    struct sigaction ours = {0}, before;
    ours.sa_handler = wake_on_signal;
    wake_in_handler = qn_poller_open(8);
    sigaction(SIGUSR2, &ours, &before);
    int modes[2] = {QN_WAIT_TIMED, QN_WAIT_FOREVER};
    for (int i = 0; i < 2; i++) {
        pthread_t self = pthread_self(), t;
        pthread_create(&t, NULL, one_signal, &self);
        int32_t r = qn_poller_wait(wake_in_handler, modes[i], 30000000000LL);
        CHECK(r == QN_WOKEN, "a wake during an interrupted wait of mode %d gave %d", modes[i], r);
        pthread_join(t, NULL);
    }
    sigaction(SIGUSR2, &before, NULL);
    qn_poller_close(wake_in_handler);
}

typedef struct {
    pthread_t waiter;
    int over;    /* the wait has ended: set by the waiter */
    int outlived; /* the storm blew itself out first: set by the storm */
} storm;

/* A signal every 0.2 ms until the wait is over, or 5 s: a wait that starts its time again at each signal ends only with the storm. */
static void *signal_storm(void *arg) {
    storm *s = arg;
    for (int i = 0; i < 25000; i++) {
        if (__atomic_load_n(&s->over, __ATOMIC_ACQUIRE)) return NULL;
        pthread_kill(s->waiter, SIGUSR2);
        usleep(200);
    }
    __atomic_store_n(&s->outlived, 1, __ATOMIC_RELEASE);
    return NULL;
}

/* The end of a timed wait is one moment, fixed when it begins: no number of signals moves it, neither way. */
static void poller_wait_in_a_signal_storm(void) {
    struct sigaction ours = {0}, before;
    ours.sa_handler = on_signal;
    sigaction(SIGUSR2, &ours, &before);
    int64_t p = qn_poller_open(8);
    storm s = {pthread_self(), 0, 0};
    pthread_t t;
    pthread_create(&t, NULL, signal_storm, &s);
    int64_t began = qn_poll_clock();
    int32_t r = qn_poller_wait(p, QN_WAIT_TIMED, 60000000LL);
    int64_t waited = qn_poll_clock() - began;
    int outlived = __atomic_load_n(&s.outlived, __ATOMIC_ACQUIRE);
    __atomic_store_n(&s.over, 1, __ATOMIC_RELEASE);
    pthread_join(t, NULL);
    CHECK(r == 0 && waited >= 60000000LL, "a wait of 60 ms in a storm gave %d after %lld ns", r, (long long)waited);
    CHECK(!outlived, "the signals stretched a wait of 60 ms to %lld ns", (long long)waited);
    qn_poller_close(p);
    sigaction(SIGUSR2, &before, NULL);
}

static void poller(void) {
    poller_full_and_unread();
    poller_wait_outlasts_signals();
    poller_wake_during_an_interruption();
    poller_wait_in_a_signal_storm();
    int64_t p = qn_poller_open(8);
    CHECK(p > 0, "poller open %lld", (long long)p);
    CHECK(qn_poller_wait(p, QN_WAIT_NOW, 0) == 0, "an idle poller reported something");
    qn_poller_wake(p);
    CHECK(qn_poller_wait(p, QN_WAIT_TIMED, 1000000000LL) == QN_WOKEN, "wake not seen");
    CHECK(qn_poller_wait(p, QN_WAIT_NOW, 0) == 0, "wake seen twice");
    int server = open_socket(spec_b, 6, NULL);
    int client = open_socket(spec_a, 6, spec_b + QN_SPEC_LOCAL);
    CHECK(qn_poller_add(p, server, 5) == 0, "add");
    CHECK(qn_poller_add(p, client, 7) == 0, "add client");
    CHECK(qn_poller_modify(p, client, 7, 1) == 0, "write interest");
    fill(0, 100);
    int64_t sent = qn_udp_send(client, 6, QN_IO_ONE, (int64_t)(uintptr_t)send_base, STRIDE, (int64_t)(uintptr_t)send_records, 1, 1);
    CHECK(sent == 1, "poller probe datagram: %lld", (long long)sent);
    int32_t r = 0;
    int found_read = 0, found_write = 0;
    for (int attempt = 0; attempt < 50 && !(found_read && found_write); attempt++) {
        r = qn_poller_wait(p, QN_WAIT_TIMED, 100000000LL);
        usleep(2000); /* loopback delivery is asynchronous on Darwin; a writable socket returns at once */
        for (int i = 0; i < (r >> 1); i++) {
            int32_t e = qn_poller_ready_at(p, i);
            if ((e >> 2) == 5 && (e & QN_READABLE)) found_read = 1;
            if ((e >> 2) == 7 && (e & QN_WRITABLE)) found_write = 1;
        }
    }
    CHECK(found_read && found_write, "ready: read %d write %d (r=%d)", found_read, found_write, r);
    CHECK(qn_poller_modify(p, client, 7, 0) == 0, "drop write interest");
    CHECK(qn_poller_remove(p, client) == 0 && qn_poller_remove(p, server) == 0, "remove");
    struct timespec t0, t1;
    clock_gettime(CLOCK_MONOTONIC, &t0);
    CHECK(qn_poller_wait(p, QN_WAIT_TIMED, 20000000LL) == 0, "removed sockets reported");
    clock_gettime(CLOCK_MONOTONIC, &t1);
    int64_t waited = (t1.tv_sec - t0.tv_sec) * 1000000000LL + (t1.tv_nsec - t0.tv_nsec);
    CHECK(waited >= 20000000LL, "timed wait returned early after %lld ns", (long long)waited);
    qn_close(client);
    qn_close(server);
    qn_poller_close(p);
}

/* RFC 9000 section 14: every socket opens with DF set, read back from the kernel; where the link is smaller than the
 * datagram, the send is refused instead of fragmented. */
static void dont_fragment(void) {
    for (int family = 4; family <= 6; family += 2) {
        int fd = open_socket(spec_a, family, NULL);
        CHECK(fd >= 0, "family %d: open %d", family, fd);
        CHECK(qn_udp_dont_fragment(fd, family) == 1, "family %d: DF not set on the socket", family);
#if QN_KQUEUE
        /* lo0's MTU is 16384: a datagram over it is refused with DF, fragmented without. */
        int server = open_socket(spec_b, family, NULL);
        fill(0, 20000);
        put_record(send_records + QN_SEND_TARGET, family, rec_int(spec_b + QN_SPEC_LOCAL, 4), 0, family == 4 ? 0x7f000001 : 1);
        int64_t r = qn_udp_send(fd, family, QN_IO_ONE, (int64_t)(uintptr_t)send_base, STRIDE, (int64_t)(uintptr_t)send_records, 1, 1);
        CHECK((r & 0xffffffff) == 0 && ((r >> 32) & 0xffff) == QN_EMSGSIZE, "family %d: oversize send %llx", family, (long long)r);
        qn_close(server);
#endif
        qn_close(fd);
    }
}

/* A spec naming a network is refused typed where no socket can be pinned to one (every platform this test runs on but
 * Android), and no descriptor is left open; 0 is the default route. */
/* A pin that refuses as android_setsocknetwork does: -1, with errno set. */
static int refusing_pin(uint64_t network, int fd) {
    (void)network;
    (void)fd;
    errno = EPERM;
    return -1;
}

/* How many descriptors this process has open, below the first 4096. */
static int open_descriptors(void) {
    int open = 0;
    for (int fd = 0; fd < 4096; fd++) open += fcntl(fd, F_GETFD) != -1;
    return open;
}

static void spec_network(void) {
    uint8_t spec[QN_SPEC_BYTES];
    int64_t network = 0x100000064LL;
    memset(spec, 0, QN_SPEC_BYTES);
    put_record(spec + QN_SPEC_BIND, 4, 0, 0, 0x7f000001);
    memcpy(spec + QN_SPEC_NET, &network, 8);
    int before = open_descriptors();
    int32_t fd = qn_udp_open_socket((int64_t)(uintptr_t)spec);
    CHECK(fd == -QN_EUNPINNABLE, "a pinned spec opened %d, not -QN_EUNPINNABLE", fd);
    CHECK(open_descriptors() == before, "an unpinnable spec left a descriptor open (%d, %d before)", open_descriptors(), before);
    qn_selftest_pin = refusing_pin;
    fd = qn_udp_open_socket((int64_t)(uintptr_t)spec);
    qn_selftest_pin = NULL;
    CHECK(fd == -(QN_EPINREFUSED | QN_EPERM << QN_CAUSE_SHIFT), "a refused pin answered %d, not -QN_EPINREFUSED carrying QN_EPERM", fd);
    CHECK(open_descriptors() == before, "a refused pin left its socket open (%d, %d before)", open_descriptors(), before);
    network = 0;
    memcpy(spec + QN_SPEC_NET, &network, 8);
    fd = qn_udp_open_socket((int64_t)(uintptr_t)spec);
    CHECK(fd >= 0, "the default route refused %d", fd);
    if (fd >= 0) qn_close(fd);
}

/* The offsets this file and every binding read the spec block by are the ones the library was built with. */
static void spec_layout(void) {
    /* The numbers written out a second time: an offset that moves in the header alone, or in a caller's table alone, folds apart. */
    const int32_t fields[] = {28, 24, 0, 28, 32, 60, 64, 92, 96, 104, 108, 112, 116, 120, 72, 4, 8, 36, 40, 68, 80, 8, 12, 16, 44, 48, 76, 28, 32, 40};
    uint32_t h = 0;
    for (size_t i = 0; i < sizeof fields / sizeof fields[0]; i++) h = h * 31u + (uint32_t)fields[i];
    CHECK(qn_abi_version() == QN_ABI_VERSION && QN_ABI_VERSION > 0, "abi version %d, the header says %d", qn_abi_version(), QN_ABI_VERSION);
    CHECK(qn_spec_layout() == (int32_t)h, "spec layout %d, the offsets fold to %d", qn_spec_layout(), (int32_t)h);
    /* every field of a block sits inside it, in order, without overlap: each is written with its own byte and read back */
    struct { int at, bytes; } spec[] = {{QN_SPEC_BIND, 28}, {QN_SPEC_SHARE, 4}, {QN_SPEC_PEER, 28}, {QN_SPEC_STACK, 4}, {QN_SPEC_LOCAL, 28},
                                        {QN_SPEC_TELL, 4}, {QN_SPEC_NET, 8}, {QN_SPEC_RCVBUF, 4}, {QN_SPEC_SNDBUF, 4},
                                        {QN_SPEC_GRANTED_RCV, 4}, {QN_SPEC_GRANTED_SND, 4}},
      send[] = {{0, 4}, {QN_SEND_TOS, 4}, {QN_SEND_TARGET, 28}, {QN_SEND_VIA, 4}, {QN_SEND_SOURCE, 28}, {QN_SEND_ASKS, 4}},
      recv[] = {{0, 8}, {QN_RECV_LENGTH, 4}, {QN_RECV_OUTCOME, 4}, {QN_RECV_FROM, 28}, {QN_RECV_VIA, 4}, {QN_RECV_DEST, 28}, {QN_RECV_HOPS, 4}};
#define TILES(fields, size)                                                                                                    \
    do {                                                                                                                       \
        int next = 0;                                                                                                          \
        for (size_t i = 0; i < sizeof fields / sizeof fields[0]; i++) {                                                         \
            CHECK(fields[i].at == next, #fields " field %d is at %d, the one before it ends at %d", (int)i, fields[i].at, next); \
            next = fields[i].at + fields[i].bytes;                                                                             \
        }                                                                                                                      \
        CHECK(next == size, #fields " ends at %d, its block is %d", next, size);                                                 \
    } while (0)
    TILES(spec, QN_SPEC_BYTES);
    TILES(send, QN_SEND_RECORD);
    TILES(recv, QN_RECV_RECORD);
}


/* An IPv4 address of this host other than 127.0.0.1, as a host-order integer: 127.0.0.2 where it can be bound (every
 * Linux host, a Mac with the alias), else the first address of an interface that is up and neither loopback nor
 * point-to-point; 0 when there is none. */
static uint32_t other_local_v4(void) {
    int probe = socket(AF_INET, SOCK_DGRAM, 0);
    struct sockaddr_in alias;
    memset(&alias, 0, sizeof alias);
    alias.sin_family = AF_INET;
    alias.sin_addr.s_addr = htonl(0x7f000002);
    int aliased = bind(probe, (struct sockaddr *)&alias, sizeof alias) == 0;
    close(probe);
    if (aliased) return 0x7f000002;
    struct ifaddrs *all;
    uint32_t found = 0;
    if (getifaddrs(&all) != 0) return 0;
    for (struct ifaddrs *i = all; i != NULL && found == 0; i = i->ifa_next) {
        if (i->ifa_addr == NULL || i->ifa_addr->sa_family != AF_INET) continue;
        if (!(i->ifa_flags & IFF_UP) || (i->ifa_flags & (IFF_LOOPBACK | IFF_POINTOPOINT))) continue;
        found = ntohl(((struct sockaddr_in *)i->ifa_addr)->sin_addr.s_addr);
    }
    freeifaddrs(all);
    return found;
}

/* A wildcard server reports the address each datagram was sent to, and a reply that names it as its source reaches a
 * client connected to it, though the client sends from another of the host's addresses. */
#if QN_KQUEUE
/* Opens a wildcard server on IPv6 (dual stack), as a listener is: its port is the siblings'. */
static int open_wildcard(void) {
    memset(spec_b, 0, QN_SPEC_BYTES);
    put_record(spec_b + QN_SPEC_BIND, 6, 0, 0, 0);
    return open_wildcard_spec(spec_b);
}

/* Opens a sibling bound to the loopback address of `family` on `port` (QN_SHARE_ADDRESS), connected to `peer` when
 * it is not NULL. */
static int open_sibling(int family, int32_t port, const uint8_t *peer) {
    memset(spec_a, 0, QN_SPEC_BYTES);
    put_record(spec_a + QN_SPEC_BIND, family, port, 0, family == 4 ? 0x7f000001 : 1);
    if (peer != NULL) memcpy(spec_a + QN_SPEC_PEER, peer, QN_ADDRESS_BYTES);
    qn_spec_put((int64_t)(uintptr_t)spec_a, QN_SPEC_SHARE, QN_SHARE_ADDRESS);
    return qn_udp_open_socket((int64_t)(uintptr_t)spec_a);
}

/* Opens a wildcard server whose port is also free on the loopback address of `family`, where its siblings bind: the port is probed with
 * the sibling's own bind (QN_SHARE_ADDRESS), and one a foreign socket holds (EADDRINUSE) is given up for another. Anything else a probe
 * meets is a failure. */
static int open_wildcard_with_free_address(int family, int32_t *port) {
    for (int tries = 0; tries < MOST_PORTS; tries++) {
        int server = open_wildcard();
        CHECK(server >= 0, "siblings family %d: wildcard open %d", family, server);
        *port = rec_int(spec_b + QN_SPEC_LOCAL, 4);
        int probe = open_sibling(family, *port, NULL);
        if (probe >= 0) {
            qn_close(probe);
            return server;
        }
        qn_close(server);
        if (probe != -QN_EADDRINUSE) {
            CHECK(0, "siblings family %d: the sibling was refused %d", family, probe);
            return -1;
        }
    }
    CHECK(0, "siblings family %d: no wildcard port was free on its loopback address in %d tries", family, MOST_PORTS);
    return -1;
}

/* A client of `family` on loopback, connected to `port` on loopback; its own local record is written to `local`. */
static int open_client(int family, int32_t port, uint8_t *local) {
    static uint8_t spec_c[QN_SPEC_BYTES];
    memset(spec_c, 0, QN_SPEC_BYTES);
    put_record(spec_c + QN_SPEC_BIND, family, 0, 0, family == 4 ? 0x7f000001 : 1);
    put_record(spec_c + QN_SPEC_PEER, family, port, 0, family == 4 ? 0x7f000001 : 1);
    int fd = qn_udp_open_socket((int64_t)(uintptr_t)spec_c);
    memcpy(local, spec_c + QN_SPEC_LOCAL, QN_ADDRESS_BYTES);
    return fd;
}

static void client_sends(int client, int family) {
    fill(0, 100);
    int64_t r = qn_udp_send(client, family, QN_IO_ONE, (int64_t)(uintptr_t)send_base, STRIDE, (int64_t)(uintptr_t)send_records, 1, 1);
    CHECK((r & 0xffffffff) == 1, "family %d: a client's send was refused", family);
}

/* Kernel semantics the core's PerLocalAddress planner relies on: a sibling bound to one address of a wildcard socket's
 * port takes that address's datagrams (they never reach the wildcard), reports no destination (it asked for no
 * PKTINFO: the core stamps its own address), and replies from it with the source left out (QN_SOURCE_BOUND) reach a
 * client connected to that address. Once it closes, the address's datagrams reach the wildcard again. */
static void sibling_takes_its_address(int family) {
    int32_t port;
    int server = open_wildcard_with_free_address(family, &port);
    int sibling = open_sibling(family, port, NULL);
    CHECK(sibling >= 0, "siblings family %d: the sibling was refused %d", family, sibling);
    uint8_t local[QN_ADDRESS_BYTES];
    int client = open_client(family, port, local);
    client_sends(client, family);
    int32_t lengths[64];
    CHECK(receive_all(0, sibling, QN_IO_ONE, 1, lengths) == 1, "siblings family %d: the sibling did not get its address's datagram", family);
    CHECK(rec_int(recv_records + QN_RECV_DEST, 0) == 0, "siblings family %d: a sibling reported a destination", family);
    CHECK(receive_all(0, server, QN_IO_MULTI, 1, lengths) == 0, "siblings family %d: the wildcard got the sibling's datagram", family);
    uint8_t peer[QN_ADDRESS_BYTES];
    memcpy(peer, recv_records + QN_RECV_FROM, QN_ADDRESS_BYTES);
    for (int mode = QN_IO_ONE; mode <= QN_IO_MULTI; mode++) {
        fill(0, 100);
        memcpy(send_records + QN_SEND_TARGET, peer, QN_ADDRESS_BYTES);
        put_record(send_records + QN_SEND_SOURCE, family, 0, 0, family == 4 ? 0x7f000001 : 1);
        int64_t r = qn_udp_send(sibling, family, mode | QN_SOURCE_BOUND << QN_SOURCE_SHIFT, (int64_t)(uintptr_t)send_base, STRIDE,
                                (int64_t)(uintptr_t)send_records, 1, 1);
        CHECK((r & 0xffffffff) == 1, "siblings family %d mode %d: a bound reply was refused %lld", family, mode, (long long)((r >> 32) & 0xffff));
        memset(send_records + QN_SEND_SOURCE, 0, QN_ADDRESS_BYTES);
        CHECK(receive_all(0, client, QN_IO_ONE, 1, lengths) == 1, "siblings family %d mode %d: the connected client missed the reply",
              family, mode);
    }
    qn_close(sibling);
    client_sends(client, family);
    CHECK(receive_all(0, server, QN_IO_MULTI, 1, lengths) == 1, "siblings family %d: a closed sibling's address did not return to the wildcard",
          family);
    CHECK(rec_int(recv_records + QN_RECV_DEST, 0) == family, "siblings family %d: the wildcard did not report the destination", family);
    qn_close(client);
    qn_close(server);
}

/* A sibling bound and connected to one peer takes every datagram of that 4-tuple; another client on the same address
 * still reaches the wildcard. */
static void connected_sibling_takes_its_tuple(int family) {
    int32_t port;
    int server = open_wildcard_with_free_address(family, &port);
    uint8_t first_local[QN_ADDRESS_BYTES], other_local[QN_ADDRESS_BYTES];
    int first = open_client(family, port, first_local);
    int other = open_client(family, port, other_local);
    int connected = open_sibling(family, port, first_local);
    CHECK(connected >= 0, "tuple family %d: the connected sibling was refused %d", family, connected);
    int32_t lengths[64];
    client_sends(first, family);
    CHECK(receive_all(0, connected, QN_IO_ONE, 1, lengths) == 1, "tuple family %d: the connected sibling missed its peer", family);
    client_sends(other, family);
    CHECK(receive_all(0, server, QN_IO_MULTI, 1, lengths) == 1, "tuple family %d: another peer did not reach the wildcard", family);
    CHECK(receive_all(0, connected, QN_IO_ONE, 1, lengths) == 0, "tuple family %d: the connected sibling took another peer's", family);
    qn_close(connected);
    qn_close(first);
    qn_close(other);
    qn_close(server);
}

/* The bind-to-connect window: a datagram from another peer that reached a sibling after its bind and before its
 * connect. Reported, not asserted: the core reads a new socket dry before it publishes it, so either outcome is
 * delivered to the right connection. */
static void bind_to_connect_stray(void) {
    int32_t port;
    int server = open_wildcard_with_free_address(6, &port);
    uint8_t first_local[QN_ADDRESS_BYTES], other_local[QN_ADDRESS_BYTES];
    int first = open_client(6, port, first_local);
    int other = open_client(6, port, other_local);
    int sibling = socket(AF_INET6, SOCK_DGRAM, 0);
    int on = 1;
    setsockopt(sibling, SOL_SOCKET, SO_REUSEADDR, &on, sizeof on);
    setsockopt(sibling, IPPROTO_IPV6, IPV6_V6ONLY, &on, sizeof on);
    fcntl(sibling, F_SETFL, fcntl(sibling, F_GETFL) | O_NONBLOCK);
    struct sockaddr_storage at;
    uint8_t bound[QN_ADDRESS_BYTES];
    put_record(bound, 6, port, 0, 1);
    socklen_t len = qn_to_sockaddr(bound, AF_INET6, &at);
    CHECK(bind(sibling, (struct sockaddr *)&at, len) == 0, "stray: bind");
    client_sends(other, 6); /* lands in the bound, not yet connected, sibling */
    wait_fd(sibling, POLLIN);
    len = qn_to_sockaddr(first_local, AF_INET6, &at);
    CHECK(connect(sibling, (struct sockaddr *)&at, len) == 0, "stray: connect");
    int32_t lengths[64];
    int32_t kept = receive_all(0, sibling, QN_IO_ONE, 1, lengths);
    if (kept == 1) {
        CHECK(memcmp(recv_records + QN_RECV_FROM + 8, other_local + 8, 16) == 0 && rec_int(recv_records + QN_RECV_FROM, 4) == rec_int(other_local, 4),
              "stray: a kept stray reports another source than its sender's");
    }
    printf("bind-to-connect stray: %s\n", kept == 1 ? "kept in the connected socket, with its own source" : "dropped at connect");
    close(sibling);
    qn_close(first);
    qn_close(other);
    qn_close(server);
}

/* The descriptor budget is the soft limit less what is open, and one more socket takes one from it; the host has its
 * loopback address and not a documentation one. */
static void budget_and_host(void) {
    int32_t before = qn_fd_budget();
    CHECK(before > 0, "fd budget %d", before);
    int fd = open_socket(spec_a, 6, NULL);
    int32_t after = qn_fd_budget();
    CHECK(after == before - 1, "fd budget %d after one more socket, was %d", after, before);
    qn_close(fd);
    uint8_t record[QN_ADDRESS_BYTES];
    put_record(record, 6, 0, 0, 1);
    CHECK(qn_host_has((int64_t)(uintptr_t)record) == 1, "the host has no ::1");
    put_record(record, 6, 0, 0x20010db800000000ULL, 0xdeadULL);
    CHECK(qn_host_has((int64_t)(uintptr_t)record) == 0, "the host has 2001:db8::dead");
}
#endif

static void reply_source(int mode) {
    uint32_t dialed = other_local_v4();
    if (dialed == 0) {
        printf("SKIP reply_source: no IPv4 address but 127.0.0.1\n");
        return;
    }
    memset(spec_b, 0, QN_SPEC_BYTES);
    put_record(spec_b + QN_SPEC_BIND, 6, 0, 0, 0);
    int server = open_wildcard_spec(spec_b);
    CHECK(server >= 0, "reply_source: wildcard open %d", server);
    uint8_t target[QN_ADDRESS_BYTES];
    put_record(target, 4, rec_int(spec_b + QN_SPEC_LOCAL, 4), 0, dialed);
    memset(spec_a, 0, QN_SPEC_BYTES);
    put_record(spec_a + QN_SPEC_BIND, 4, 0, 0, 0x7f000001);
    memcpy(spec_a + QN_SPEC_PEER, target, QN_ADDRESS_BYTES);
    int client = qn_udp_open_socket((int64_t)(uintptr_t)spec_a);
    CHECK(client >= 0, "reply_source: client open %d", client);
    fill(0, 100);
    int64_t r = qn_udp_send(client, 4, QN_IO_ONE, (int64_t)(uintptr_t)send_base, STRIDE, (int64_t)(uintptr_t)send_records, 1, 1);
    CHECK((r & 0xffffffff) == 1, "reply_source: client send refused %lld", (long long)((r >> 32) & 0xffff));
    int32_t lengths[64];
    CHECK(receive_all(0, server, mode, 1, lengths) == 1, "reply_source mode %d: server received nothing", mode);
    uint8_t *dest = recv_records + QN_RECV_DEST;
    CHECK(rec_int(dest, 0) == 4 && memcmp(dest + 16, &(uint64_t){dialed}, 8) == 0,
          "reply_source mode %d: destination reported as family %d", mode, rec_int(dest, 0));
    fill(0, 100);
    memcpy(send_records + QN_SEND_TARGET, recv_records + QN_RECV_FROM, QN_ADDRESS_BYTES);
    memcpy(send_records + QN_SEND_SOURCE, dest, QN_ADDRESS_BYTES);
    r = qn_udp_send(server, 6, mode, (int64_t)(uintptr_t)send_base, STRIDE, (int64_t)(uintptr_t)send_records, 1, 1);
    CHECK((r & 0xffffffff) == 1, "reply_source mode %d: reply refused %lld", mode, (long long)((r >> 32) & 0xffff));
    memset(send_records + QN_SEND_SOURCE, 0, QN_ADDRESS_BYTES);
    CHECK(receive_all(0, client, QN_IO_ONE, 1, lengths) == 1, "reply_source mode %d: the connected client missed the reply", mode);
    qn_close(client);
    qn_close(server);
}

/* Every errno the senders see that means "this datagram could not leave" has its own code; one with none carries its number. */
static void errno_codes(void) {
    static const struct {
        int err;
        int32_t code;
        const char *name;
    } table[] = {
        {EAGAIN, QN_EAGAIN, "EAGAIN"},
        {EMSGSIZE, QN_EMSGSIZE, "EMSGSIZE"},
        {ENETUNREACH, QN_ENETUNREACH, "ENETUNREACH"},
        {EHOSTUNREACH, QN_EHOSTUNREACH, "EHOSTUNREACH"},
        {ECONNREFUSED, QN_ECONNREFUSED, "ECONNREFUSED"},
        {EACCES, QN_EACCES, "EACCES"},
        {EPERM, QN_EPERM, "EPERM"},
        {EADDRNOTAVAIL, QN_EADDRNOTAVAIL, "EADDRNOTAVAIL"},
        {EPIPE, QN_EPIPE, "EPIPE"},
        {ENOTCONN, QN_EABORTED, "ENOTCONN (a read on a socket the system took back)"},
        {ECONNABORTED, QN_EABORTED, "ECONNABORTED"},
        {ESHUTDOWN, QN_EABORTED, "ESHUTDOWN"},
        {EHOSTDOWN, QN_EHOSTUNREACH, "EHOSTDOWN"},
#ifdef ENONET
        {ENONET, QN_EHOSTUNREACH, "ENONET"},
#endif
        {ENOPROTOOPT, QN_ENOPROTOOPT, "ENOPROTOOPT"},
        {EPROTO, QN_EPROTO, "EPROTO"},
        {EMFILE, QN_EMFILE, "EMFILE"},
        {ENFILE, QN_ENFILE, "ENFILE"},
        {EDOM, QN_OS + EDOM, "EDOM (unmapped, so its own number)"},
        {QN_OS_LIMIT, QN_OTHER, "a number past what a code carries"},
    };
    for (size_t i = 0; i < sizeof table / sizeof table[0]; i++)
        CHECK(qn_code(table[i].err) == table[i].code, "%s maps to %d, want %d", table[i].name, qn_code(table[i].err),
              table[i].code);
}

/* A read that failed with an error no code names asks the socket: a hang-up is its end, a live one stays what the error said. A path's
 * error (an ICMP answer, which sets neither) never ends it. */
static void failed_read_asks_the_socket(void) {
    int server = qn_socket(AF_INET, SOCK_DGRAM);
    struct sockaddr_in at;
    memset(&at, 0, sizeof at);
    at.sin_family = AF_INET;
    at.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    CHECK(server >= 0 && bind(server, (struct sockaddr *)&at, sizeof at) == 0, "a loopback socket binds");
    socklen_t at_len = sizeof at;
    CHECK(getsockname(server, (struct sockaddr *)&at, &at_len) == 0, "its address is known");
    int client = qn_socket(AF_INET, SOCK_DGRAM);
    CHECK(client >= 0 && connect(client, (struct sockaddr *)&at, sizeof at) == 0, "a client connects");
    CHECK(qn_code_of_read(client, EDOM) == QN_OS + EDOM, "a live socket keeps the error's own number");
    CHECK(qn_code_of_read(client, ECONNREFUSED) == QN_ECONNREFUSED, "a named error is not asked about");
    CHECK(shutdown(client, SHUT_RDWR) == 0, "the client is shut down");
    CHECK(qn_code_of_read(client, EDOM) == QN_EABORTED, "an unnamed error on a socket that hung up is its end, got %d", qn_code_of_read(client, EDOM));
    close(client);
    CHECK(qn_code_of_read(client, EDOM) == QN_EBADF, "an unnamed error on a descriptor that is none is its end");
    close(server);
}

/* The socket qnet makes does not raise SIGPIPE on a send that cannot go (Darwin: the socket asks for EPIPE; elsewhere the send says so). */
static void send_to_a_gone_socket_is_an_error_not_a_signal(void) {
    int fd = qn_socket(AF_INET, SOCK_DGRAM);
    struct sockaddr_in at;
    memset(&at, 0, sizeof at);
    at.sin_family = AF_INET;
    at.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    at.sin_port = htons(9);
    CHECK(fd >= 0 && connect(fd, (struct sockaddr *)&at, sizeof at) == 0, "a datagram socket connects");
    CHECK(shutdown(fd, SHUT_RDWR) == 0, "it is shut down");
    struct sigaction ignore, before;
    memset(&ignore, 0, sizeof ignore);
    ignore.sa_handler = SIG_DFL; /* the default would end this process, which is what the flag is for */
    sigaction(SIGPIPE, &ignore, &before);
    char one = 1;
    ssize_t sent = send(fd, &one, 1, QN_NOSIGNAL);
    CHECK(sent < 0 && errno == EPIPE, "a send on a shut socket says EPIPE (got %zd, errno %d)", sent, errno);
    sigaction(SIGPIPE, &before, NULL);
    close(fd);
}

#if QN_KQUEUE && !QN_PUBLIC_SDK_ONLY
static qn_msg_x_fn real_sendmsg_x;

/* A sendmsg_x that says it sent both datagrams but sent only the first. */
static ssize_t short_sendmsg_x(int fd, const struct qn_msghdr_x *msgs, unsigned int count, int flags) {
    (void)count;
    return real_sendmsg_x(fd, msgs, 1, flags) < 0 ? -1 : 2;
}

/* A sendmsg_x that delivers the second datagram's bytes torn. */
static ssize_t torn_sendmsg_x(int fd, const struct qn_msghdr_x *msgs, unsigned int count, int flags) {
    struct qn_msghdr_x copy[2];
    struct iovec iov;
    memcpy(copy, msgs, sizeof copy);
    iov = *copy[1].msg_iov;
    iov.iov_len -= 1;
    copy[1].msg_iov = &iov;
    return real_sendmsg_x(fd, copy, count, flags);
}

/* A sendmsg_x that sends to the socket's own idea of a destination: every message's address and PKTINFO dropped. */
static ssize_t nameless_sendmsg_x(int fd, const struct qn_msghdr_x *msgs, unsigned int count, int flags) {
    struct qn_msghdr_x copy[QN_MAX_BATCH];
    memcpy(copy, msgs, sizeof(struct qn_msghdr_x) * count);
    for (unsigned int i = 0; i < count; i++) {
        copy[i].msg_name = NULL;
        copy[i].msg_namelen = 0;
        copy[i].msg_control = NULL;
        copy[i].msg_controllen = 0;
    }
    return real_sendmsg_x(fd, copy, count, flags);
}

static int msg_x_calls;

/* The real sendmsg_x, counted. */
static ssize_t counted_sendmsg_x(int fd, const struct qn_msghdr_x *msgs, unsigned int count, int flags) {
    msg_x_calls++;
    return real_sendmsg_x(fd, msgs, count, flags);
}

/* A wildcard server's replies, which name their destination and source, ride sendmsg_x: one call per run of datagrams to
 * one client from one source, every datagram arriving whole and in order at the client it names. */
static void named_batches(void) {
    memset(spec_b, 0, QN_SPEC_BYTES);
    put_record(spec_b + QN_SPEC_BIND, 6, 0, 0, 0);
    int server = open_wildcard_spec(spec_b);
    CHECK(server >= 0, "named_batches: wildcard open %d", server);
    uint8_t at_server[QN_ADDRESS_BYTES];
    put_record(at_server, 4, rec_int(spec_b + QN_SPEC_LOCAL, 4), 0, 0x7f000001);
    int client_a = open_socket(spec_a, 4, at_server);
    uint8_t local_a[QN_ADDRESS_BYTES];
    memcpy(local_a, spec_a + QN_SPEC_LOCAL, QN_ADDRESS_BYTES);
    int client_b = open_socket(spec_a, 4, at_server);
    uint8_t local_b[QN_ADDRESS_BYTES];
    memcpy(local_b, spec_a + QN_SPEC_LOCAL, QN_ADDRESS_BYTES);
    CHECK(client_a >= 0 && client_b >= 0, "named_batches: client open %d %d", client_a, client_b);
    uint8_t source[QN_ADDRESS_BYTES];
    put_record(source, 4, 0, 0, 0x7f000001);
    /* Two to A, three to B, one to A: three runs. */
    const int to_b[] = {0, 0, 1, 1, 1, 0};
    for (int32_t i = 0; i < 6; i++) {
        fill(i, 300 + 100 * i);
        memcpy(send_records + i * QN_SEND_RECORD + QN_SEND_TARGET, to_b[i] ? local_b : local_a, QN_ADDRESS_BYTES);
        memcpy(send_records + i * QN_SEND_RECORD + QN_SEND_SOURCE, source, QN_ADDRESS_BYTES);
    }
    msg_x_calls = 0;
    real_sendmsg_x = qn_sendmsg_x;
    qn_sendmsg_x = counted_sendmsg_x;
    int64_t r = qn_udp_send(server, 6, QN_IO_MULTI, (int64_t)(uintptr_t)send_base, STRIDE, (int64_t)(uintptr_t)send_records, 6, 1);
    qn_sendmsg_x = real_sendmsg_x;
    CHECK((r & 0xffffffff) == 6 && ((r >> 32) & 0xffff) == 0, "named_batches: took %lld code %lld", (long long)(r & 0xffffffff),
          (long long)((r >> 32) & 0xffff));
    CHECK(msg_x_calls == 3, "named_batches: %d sendmsg_x calls for three runs, want 3", msg_x_calls);
    int32_t lengths[64];
    CHECK(receive_all(0, client_a, QN_IO_ONE, 3, lengths) == 3, "named_batches: A missed datagrams");
    CHECK((lengths[0] & 0xffffff) == 300 && (lengths[1] & 0xffffff) == 400 && (lengths[2] & 0xffffff) == 800,
          "named_batches: A got %d %d %d", lengths[0] & 0xffffff, lengths[1] & 0xffffff, lengths[2] & 0xffffff);
    CHECK(receive_all(0, client_b, QN_IO_ONE, 3, lengths) == 3, "named_batches: B missed datagrams");
    CHECK((lengths[0] & 0xffffff) == 500 && (lengths[1] & 0xffffff) == 600 && (lengths[2] & 0xffffff) == 700,
          "named_batches: B got %d %d %d", lengths[0] & 0xffffff, lengths[1] & 0xffffff, lengths[2] & 0xffffff);
    for (int32_t i = 0; i < 6; i++) memset(send_records + i * QN_SEND_RECORD + QN_SEND_SOURCE, 0, QN_ADDRESS_BYTES);
    qn_close(client_a);
    qn_close(client_b);
    qn_close(server);
}

/* The batched calls are used only after the self-test saw them deliver; one that miscounts or tears is caught by it. */
static void msg_x_self_test(void) {
    int usable = qn_msg_x_available();
    printf("sendmsg_x: %s\n", qn_msg_x_state == QN_MSG_X_USABLE        ? "usable for named destinations"
                              : qn_msg_x_state == QN_MSG_X_RECEIVE_ONLY ? "not used for sending (named self-test failed)"
                                                                        : "absent");
    if (!usable) return;
    real_sendmsg_x = qn_sendmsg_x;
    qn_sendmsg_x = short_sendmsg_x;
    CHECK(!qn_msg_x_named_works(AF_INET, AF_INET), "a sendmsg_x that sends less than it says passed the named self-test");
    qn_sendmsg_x = torn_sendmsg_x;
    CHECK(!qn_msg_x_named_works(AF_INET6, AF_INET), "a sendmsg_x that tears a datagram passed the named self-test");
    qn_sendmsg_x = nameless_sendmsg_x;
    CHECK(!qn_msg_x_named_works(AF_INET6, AF_INET6), "a sendmsg_x that drops each destination passed the named self-test");
    qn_sendmsg_x = real_sendmsg_x;
    CHECK(qn_msg_x_named_works(AF_INET, AF_INET) && qn_msg_x_named_works(AF_INET6, AF_INET6) && qn_msg_x_named_works(AF_INET6, AF_INET),
          "the real sendmsg_x failed the named self-test");
    if (qn_msg_x_state == QN_MSG_X_USABLE) named_batches();
}
#endif

#if !(QN_KQUEUE && !QN_PUBLIC_SDK_ONLY)
static int msg_x_calls;
#endif
/* A connected socket's batch goes one plain sendmsg per datagram, each MSG_DONTWAIT, whatever batching mode the socket
 * has: on Darwin the kernel's batched send on a connected socket sleeps in its packet allocation when network memory is
 * short, and no flag reaches that wait. A refusal for want of memory (ENOBUFS) or of room (EAGAIN) part way takes the
 * datagrams before it, names the refusal and sends nothing after it; the caller counts the refused datagram lost and
 * sends the rest: every datagram is then either received or counted refused, none twice. */
static void connected_batch_never_sleeps(void) {
#if QN_KQUEUE && !QN_PUBLIC_SDK_ONLY
    real_sendmsg_x = qn_sendmsg_x;
    qn_sendmsg_x = counted_sendmsg_x;
#endif
#if QN_KQUEUE
    const int on_darwin = 1;
#else
    const int on_darwin = 0;
#endif
    const int refusals[2] = {ENOBUFS, EAGAIN};
    const int named[2] = {QN_ENOBUFS, QN_EAGAIN};
    for (int family = 4; family <= 6; family += 2) {
        int server = open_socket(spec_b, family, NULL);
        int client = open_socket(spec_a, family, spec_b + QN_SPEC_LOCAL);
        CHECK(server >= 0 && client >= 0, "connected batch family %d: open %d %d", family, server, client);
        for (int32_t i = 0; i < 6; i++) fill(i, 400 + 100 * i);
        for (int mode = QN_IO_ONE; mode <= QN_IO_MULTI; mode++) {
            /* Linux's batched call (sendmmsg) is its own path with its own tests; only Darwin's is held to one sendmsg per datagram. */
            if (mode == QN_IO_MULTI && (!on_darwin || !(qn_udp_capabilities(client) & QN_CAP_MULTI))) continue;
            int32_t lengths[64];
            shim_calls = shim_dontwait_calls = 0;
            shim_fail_at = -1;
            msg_x_calls = 0;
            int64_t r = qn_udp_send(client, family, mode, (int64_t)(uintptr_t)send_base, STRIDE,
                                    (int64_t)(uintptr_t)send_records, 6, 1);
            CHECK((r & 0xffffffff) == 6 && ((r >> 32) & 0xffff) == 0, "connected batch family %d mode %d: took %lld", family, mode,
                  (long long)(r & 0xffffffff));
            CHECK(shim_calls == 6 && shim_dontwait_calls == 6, "connected batch family %d mode %d: %d sendmsg calls, %d MSG_DONTWAIT, want 6 and 6",
                  family, mode, shim_calls, shim_dontwait_calls);
            CHECK(msg_x_calls == 0, "connected batch family %d mode %d: %d sendmsg_x calls on a connected socket", family, mode, msg_x_calls);
            CHECK(receive_all(0, server, QN_IO_ONE, 6, lengths) == 6, "connected batch family %d mode %d: not all 6 arrived", family, mode);
            for (int k = 0; k < 2; k++) {
                /* The 3rd datagram is refused: 2 taken, the refusal named, nothing after it sent. */
                shim_calls = shim_dontwait_calls = 0;
                shim_fail_at = 2;
                shim_errno = refusals[k];
                r = qn_udp_send(client, family, mode, (int64_t)(uintptr_t)send_base, STRIDE, (int64_t)(uintptr_t)send_records, 6, 1);
                int32_t taken = (int32_t)(r & 0xffffffff);
                CHECK(taken == 2 && ((r >> 32) & 0xffff) == named[k], "connected batch family %d mode %d errno %d: took %d code %lld, want 2 and %d",
                      family, mode, refusals[k], taken, (long long)((r >> 32) & 0xffff), named[k]);
                CHECK(shim_calls == 3, "connected batch family %d mode %d: %d calls up to a refusal at the 3rd, want 3", family, mode, shim_calls);
                /* The caller counts that datagram refused and sends what follows it. */
                int32_t refused = 1, from = taken + refused;
                shim_fail_at = -1;
                r = qn_udp_send(client, family, mode, (int64_t)(uintptr_t)(send_base + (size_t)from * STRIDE), STRIDE,
                                (int64_t)(uintptr_t)(send_records + (size_t)from * QN_SEND_RECORD), 6 - from, 1);
                CHECK((r & 0xffffffff) == (uint32_t)(6 - from) && ((r >> 32) & 0xffff) == 0, "connected batch family %d mode %d: the rest took %lld",
                      family, mode, (long long)(r & 0xffffffff));
                taken += (int32_t)(r & 0xffffffff);
                CHECK(taken + refused == 6, "connected batch family %d mode %d: %d taken and %d refused, not 6", family, mode, taken, refused);
                CHECK(receive_all(0, server, QN_IO_ONE, taken, lengths) == taken, "connected batch family %d mode %d errno %d: %d datagrams did not all arrive",
                      family, mode, refusals[k], taken);
            }
        }
        qn_close(client);
        qn_close(server);
    }
    shim_fail_at = -1;
#if QN_KQUEUE && !QN_PUBLIC_SDK_ONLY
    qn_sendmsg_x = real_sendmsg_x;
#endif
}

/* ---------------------------------------------------------------- facts, options, groups */

/* One datagram of the socket into slot 0's record, whatever batching mode; 0 when none came. */
static int receive_one(int fd, int mode) {
    memset(recv_records, 0, QN_RECV_RECORD);
    int64_t a = (int64_t)(uintptr_t)recv_bufs[0];
    memcpy(recv_records, &a, 8);
    if (!wait_fd(fd, POLLIN)) return 0;
    return (int)(qn_udp_recv(fd, mode, (int64_t)(uintptr_t)recv_records, 1, 2048) & 0xffffffff);
}

/* Record 0: one byte `value` to `target`, asking nothing. */
static void ask_plain(uint8_t value, const uint8_t *target) {
    int32_t one = 1;
    memset(send_records, 0, QN_SEND_RECORD);
    memcpy(send_records, &one, 4);
    memcpy(send_records + QN_SEND_TARGET, target, QN_ADDRESS_BYTES);
    send_base[0] = value;
}

static void ask_int(int at, int32_t value) { memcpy(send_records + at, &value, 4); }

/* Sends record 0 with its options; the QN_E* code of its refusal, 0 when it went. */
static int32_t send_asked(int fd, int family, int mode) {
    int64_t r = qn_udp_send(fd, family, mode | QN_SEND_OPTIONS, (int64_t)(uintptr_t)send_base, STRIDE, (int64_t)(uintptr_t)send_records, 1, 1);
    return (int32_t)((r >> 32) & 0xffff);
}

/* A wildcard on `port`; 0: on one nobody else holds. A shared one takes the kernel's, as two runs that shared a port would hear each other. */
static int open_wild(uint8_t *spec, int family, int32_t port, int32_t share, int32_t stack, int32_t tell) {
    memset(spec, 0, QN_SPEC_BYTES);
    put_record(spec + QN_SPEC_BIND, family, port, 0, 0);
    qn_spec_put((int64_t)(uintptr_t)spec, QN_SPEC_SHARE, share);
    qn_spec_put((int64_t)(uintptr_t)spec, QN_SPEC_STACK, stack);
    qn_spec_put((int64_t)(uintptr_t)spec, QN_SPEC_TELL, tell);
    if (port == 0 && share == QN_SHARE_NONE) return open_wildcard_spec(spec);
    return qn_udp_open_socket((int64_t)(uintptr_t)spec);
}

#define TELL_ALL (QN_TELL_ARRIVAL | QN_TELL_MARK | QN_TELL_HOPS)

/* The whole TOS or traffic class of the next datagram, read past the library, which reports its ECN bits alone; -1 = none. */
static int32_t traffic_byte(int fd) {
    char data[8];
    union {
        char buf[QN_RECV_CONTROL_SPACE];
        struct cmsghdr align;
    } control;
    struct iovec iov = {data, sizeof data};
    struct msghdr h;
    memset(&h, 0, sizeof h);
    h.msg_iov = &iov;
    h.msg_iovlen = 1;
    h.msg_control = control.buf;
    h.msg_controllen = sizeof control.buf;
    if (!wait_fd(fd, POLLIN) || recvmsg(fd, &h, 0) < 0) return -1;
    for (struct cmsghdr *c = CMSG_FIRSTHDR(&h); c != NULL; c = CMSG_NXTHDR(&h, c))
        if ((c->cmsg_level == IPPROTO_IP && c->cmsg_type == QN_CMSG_TOS) || (c->cmsg_level == IPPROTO_IPV6 && c->cmsg_type == IPV6_TCLASS)) return qn_cmsg_int(c);
    return -1;
}

/* An address record through a sockaddr and back is itself, its scope included; an IPv4-mapped one comes back as IPv4 with none. */
static void address_round_trip(void) {
    uint8_t in[QN_ADDRESS_BYTES], out[QN_ADDRESS_BYTES];
    struct sockaddr_storage at;
    uint32_t scope = 7;
    put_record(in, 6, 5353, 0xfe80000000000000ULL, 0x0123456789abcdefULL);
    memcpy(in + QN_ADDRESS_SCOPE, &scope, 4);
    CHECK(qn_to_sockaddr(in, AF_INET6, &at) == sizeof(struct sockaddr_in6), "a link-local record made no sockaddr_in6");
    CHECK(((struct sockaddr_in6 *)&at)->sin6_scope_id == 7, "the scope did not reach the sockaddr");
    qn_from_sockaddr(&at, out);
    CHECK(memcmp(in, out, sizeof in) == 0, "a link-local record changed on its way through a sockaddr");
    put_record(in, 4, 9, 0, 0x01020304);
    CHECK(qn_to_sockaddr(in, AF_INET6, &at) != 0, "an IPv4 record made no mapped sockaddr");
    qn_from_sockaddr(&at, out);
    CHECK(memcmp(in, out, sizeof in) == 0, "an IPv4 record changed on its way through a mapped sockaddr");
}

/* What one datagram asks of the network arrives with it, and the next one that asks nothing carries the socket's own again. */
static void asks_arrive(int family, int mode) {
    int server = open_wild(spec_b, family, 0, QN_SHARE_NONE, QN_STACK_ONLY, TELL_ALL);
    CHECK(server >= 0 && qn_spec_int((int64_t)(uintptr_t)spec_b, QN_SPEC_TELL) == TELL_ALL, "asks family %d: open %d, tells %d", family, server,
          qn_spec_int((int64_t)(uintptr_t)spec_b, QN_SPEC_TELL));
    int client = open_socket(spec_a, family, NULL);
    CHECK(qn_udp_set_option(client, family, QN_OPTION_HOPS, 200) == 0, "asks family %d: the hop limit was refused", family);
    uint8_t to[QN_ADDRESS_BYTES];
    put_record(to, family, rec_int(spec_b + QN_SPEC_LOCAL, 4), 0, family == 4 ? 0x7f000001 : 1);
    ask_plain('q', to);
    ask_int(QN_SEND_TOS, 46 << 2 | 2); /* DSCP EF, ECT(0) */
    ask_int(QN_SEND_ASKS, 7);
    CHECK(send_asked(client, family, mode) == 0, "asks family %d mode %d: refused", family, mode);
    CHECK(receive_one(server, mode) == 1, "asks family %d mode %d: nothing came", family, mode);
    CHECK(rec_int(recv_records, QN_RECV_HOPS) == 7, "asks family %d mode %d: hop limit %d, want 7", family, mode, rec_int(recv_records, QN_RECV_HOPS));
    CHECK(rec_int(recv_records, QN_RECV_OUTCOME) == (QN_RECV_ECN_REPORTED | 2 << QN_RECV_ECN_SHIFT), "asks family %d mode %d: outcome word %x", family,
          mode, rec_int(recv_records, QN_RECV_OUTCOME));
    CHECK(rec_int(recv_records + QN_RECV_DEST, 0) == family, "asks family %d mode %d: no destination", family, mode);
    CHECK(rec_int(recv_records, QN_RECV_VIA) > 0, "asks family %d mode %d: no interface", family, mode);
    CHECK(send_asked(client, family, mode) == 0 && traffic_byte(server) == (46 << 2 | 2), "asks family %d mode %d: the DSCP did not arrive", family, mode);
    ask_plain('p', to);
    CHECK(send_asked(client, family, mode) == 0 && receive_one(server, mode) == 1, "asks family %d mode %d: the plain one did not arrive", family, mode);
    CHECK(rec_int(recv_records, QN_RECV_HOPS) == 200, "asks family %d mode %d: hop limit %d after one that asked, want the socket's 200", family, mode,
          rec_int(recv_records, QN_RECV_HOPS));
    CHECK(rec_int(recv_records, QN_RECV_OUTCOME) == QN_RECV_ECN_REPORTED, "asks family %d mode %d: outcome word %x after one that asked", family, mode,
          rec_int(recv_records, QN_RECV_OUTCOME));
    ask_plain('n', to);
    ask_int(QN_SEND_VIA, 0x7ffffff0);
    int32_t code = send_asked(client, family, mode);
    CHECK(code == QN_ENODEV, "asks family %d mode %d: an interface that is not there answered %d, want QN_ENODEV", family, mode, code);
    qn_close(client);
    qn_close(server);
}

#ifdef __linux__
/* The hop limit one IPv4 datagram of a dual-stack socket asks for arrives with it, and the next one has the system's again. */
static void asks_of_a_dual_stack_socket(int mode) {
    int server = open_wild(spec_b, 4, 0, QN_SHARE_NONE, QN_STACK_ONLY, TELL_ALL);
    int client = open_wild(spec_a, 6, 0, QN_SHARE_NONE, QN_STACK_DUAL, 0);
    CHECK(server >= 0 && client >= 0, "asks dual: open %d %d", server, client);
    uint8_t to[QN_ADDRESS_BYTES];
    put_record(to, 4, rec_int(spec_b + QN_SPEC_LOCAL, 4), 0, 0x7f000001);
    ask_plain('b', to);
    CHECK(send_asked(client, 6, mode) == 0 && receive_one(server, mode) == 1, "asks dual mode %d: the first plain one did not arrive", mode);
    int32_t system = rec_int(recv_records, QN_RECV_HOPS);
    ask_plain('q', to);
    ask_int(QN_SEND_ASKS, 7);
    CHECK(send_asked(client, 6, mode) == 0 && receive_one(server, mode) == 1, "asks dual mode %d: did not arrive", mode);
    CHECK(rec_int(recv_records, QN_RECV_HOPS) == 7, "asks dual mode %d: hop limit %d, want 7", mode, rec_int(recv_records, QN_RECV_HOPS));
    ask_plain('p', to);
    CHECK(send_asked(client, 6, mode) == 0 && receive_one(server, mode) == 1, "asks dual mode %d: the plain one did not arrive", mode);
    CHECK(rec_int(recv_records, QN_RECV_HOPS) == system, "asks dual mode %d: hop limit %d after one that asked, want the system's %d", mode,
          rec_int(recv_records, QN_RECV_HOPS), system);
    qn_close(client);
    qn_close(server);
}
#endif

/* A datagram above the loopback's MTU over IPv6, on one socket whose own setting is the system's: refused when it may not be cut, sent
 * when it may. */
static void ask_fragmentation(void) {
    int client = open_wild(spec_a, 6, 0, QN_SHARE_NONE, QN_STACK_ONLY, 0);
    int server = open_wild(spec_b, 6, 0, QN_SHARE_NONE, QN_STACK_ONLY, 0);
    int big = 65500, room = 1 << 20; /* above a loopback's 16384, and above 65536 less the headers */
    setsockopt(client, SOL_SOCKET, SO_SNDBUF, &room, sizeof room);
    setsockopt(server, SOL_SOCKET, SO_RCVBUF, &room, sizeof room);
    uint8_t to[QN_ADDRESS_BYTES];
    put_record(to, 6, rec_int(spec_b + QN_SPEC_LOCAL, 4), 0, 1);
    ask_plain('f', to);
    memcpy(send_records, &big, 4);
    ask_int(QN_SEND_ASKS, QN_FRAGMENT_FORBIDDEN << QN_ASK_FRAGMENT_SHIFT);
    int32_t code = send_asked(client, 6, QN_IO_ONE);
    CHECK(code == QN_EMSGSIZE, "a datagram that may not be cut answered %d, want QN_EMSGSIZE", code);
    ask_int(QN_SEND_ASKS, QN_FRAGMENT_ALLOWED << QN_ASK_FRAGMENT_SHIFT);
    code = send_asked(client, 6, QN_IO_ONE);
    CHECK(code == 0, "a datagram that may be cut answered %d", code);
    CHECK(receive_one(server, QN_IO_ONE) == 1, "a datagram that may be cut did not arrive");
    qn_close(client);
    qn_close(server);
}

/* The interfaces a group can be tried on: up, multicast, with an address of `family`; the loopback first. */
static int group_interfaces(int family, int32_t *out, int room) {
    struct ifaddrs *all = NULL;
    int n = 0;
    if (getifaddrs(&all) != 0) return 0;
    for (int loop = 1; loop >= 0; loop--) {
        for (struct ifaddrs *a = all; a != NULL && n < room; a = a->ifa_next) {
            if (a->ifa_addr == NULL || a->ifa_addr->sa_family != (family == 4 ? AF_INET : AF_INET6)) continue;
            if (!(a->ifa_flags & IFF_UP) || !!(a->ifa_flags & IFF_LOOPBACK) != loop) continue;
            if (!loop && !(a->ifa_flags & IFF_MULTICAST)) continue;
            int32_t index = (int32_t)if_nametoindex(a->ifa_name);
            int seen = 0;
            for (int i = 0; i < n; i++) seen |= out[i] == index;
            if (!seen) out[n++] = index;
        }
    }
    freeifaddrs(all);
    return n;
}

static int32_t group_call(int fd, int change, const uint8_t *group, int32_t via) {
    return qn_udp_group(fd, change, (int64_t)(uintptr_t)group, 0, via);
}

/* Whether an interface had no buffer for a datagram: a VPN tunnel can take one and refuse the next, which says nothing about this code. */
static int queue_full;

/* One byte `value` to `group` on `via`, hop limit 1; the refusal's code. */
static int32_t send_group(int fd, int family, uint8_t value, const uint8_t *group, int32_t via) {
    ask_plain(value, group);
    ask_int(QN_SEND_VIA, via);
    ask_int(QN_SEND_ASKS, 1);
    int32_t code = send_asked(fd, family, QN_IO_ONE);
    if (code == QN_ENOBUFS) queue_full = 1;
    return code;
}

/* The next datagram the socket holds is `value`. */
static void hears(int fd, int family, const char *who, uint8_t value) {
    CHECK(receive_one(fd, QN_IO_ONE) == 1 && recv_bufs[0][0] == value, "group family %d: %s heard '%c', want '%c'", family, who, recv_bufs[0][0], value);
}

/* A group on one interface: two sockets of one port both hear it, each datagram names the group, the interface and its hop limit, a
 * group nobody joined and one that was left are not heard, and every refusal has its own code. The group is one this test made up
 * (administratively scoped, hop limit 1), so nothing on a network answers it. Returns 0 when the interface carries no such datagram, or has no
 * buffer for one of them. */
static int group_on(int family, int32_t via) {
    uint8_t spec_c[QN_SPEC_BYTES], group[QN_ADDRESS_BYTES], other[QN_ADDRESS_BYTES];
    int first = open_wild(spec_b, family, 0, QN_SHARE_GROUP_PORT, QN_STACK_ONLY, TELL_ALL);
    int32_t port = rec_int(spec_b + QN_SPEC_LOCAL, 4);
    int second = open_wild(spec_c, family, port, QN_SHARE_GROUP_PORT, QN_STACK_ONLY, TELL_ALL);
    int alone = open_wild(spec_a, family, port, QN_SHARE_GROUP, QN_STACK_ONLY, TELL_ALL);
    CHECK(first >= 0 && second >= 0, "group family %d: open %d %d", family, first, second);
    CHECK(alone == -QN_EADDRINUSE, "group family %d: a socket that shares nothing took a shared port: %d", family, alone);
    put_record(group, family, port, family == 4 ? 0 : 0xff12000000000000ULL, family == 4 ? 0xefff0d47 : 0xd4747);
    put_record(other, family, port, family == 4 ? 0 : 0xff12000000000000ULL, family == 4 ? 0xefff0d48 : 0xd4748);
    if (family == 6) {
        memcpy(group + QN_ADDRESS_SCOPE, &via, 4);
        memcpy(other + QN_ADDRESS_SCOPE, &via, 4);
    }
    int sender = open_wild(spec_a, family, 0, QN_SHARE_NONE, QN_STACK_ONLY, 0);
    queue_full = 0;
    CHECK(group_call(first, QN_GROUP_JOIN, group, via) == 0, "group family %d if %d: join refused", family, via);
    int carried = send_group(sender, family, 'g', group, via) == 0 && receive_one(first, QN_IO_ONE) == 1;
    if (carried) {
        CHECK(memcmp(recv_records + QN_RECV_DEST + 8, group + 8, 16) == 0, "group family %d if %d: the destination is not the group", family, via);
        CHECK(family == 4 || memcmp(recv_records + QN_RECV_DEST + QN_ADDRESS_SCOPE, &via, 4) == 0, "group family 6 if %d: the group has no scope", via);
        CHECK(rec_int(recv_records, QN_RECV_VIA) == via, "group family %d: came in on %d, want %d", family, rec_int(recv_records, QN_RECV_VIA), via);
        CHECK(rec_int(recv_records, QN_RECV_HOPS) == 1, "group family %d: hop limit %d", family, rec_int(recv_records, QN_RECV_HOPS));
        CHECK(group_call(first, QN_GROUP_JOIN, group, via) == -QN_EADDRINUSE, "group family %d: a second join was not told apart", family);
        CHECK(group_call(first, QN_GROUP_LEAVE, other, via) == -QN_EADDRNOTAVAIL, "group family %d: left a group not joined", family);
        CHECK(group_call(first, QN_GROUP_JOIN, other, 0x7ffffff0) == -QN_ENODEV, "group family %d: joined on no interface", family);
        /* The address names the same missing interface: one that names another is the caller's to refuse (qnet.h), as systems differ on it. */
        uint8_t gone[QN_ADDRESS_BYTES];
        int32_t missing = 0x7ffffff0;
        memcpy(gone, group, sizeof gone);
        if (family == 6) memcpy(gone + QN_ADDRESS_SCOPE, &missing, 4);
        int32_t nowhere = send_group(sender, family, 'n', gone, missing);
        CHECK(nowhere == QN_ENODEV, "group family %d: sent out of no interface: %d", family, nowhere);
        CHECK(group_call(second, QN_GROUP_JOIN, other, via) == 0 && group_call(second, QN_GROUP_JOIN, group, via) == 0,
              "group family %d: the second socket's joins refused", family);
        /* To the second one's group, then to both: the first hears only the second datagram, the second hears both in order. */
        int both = send_group(sender, family, 'o', other, via) == 0 && send_group(sender, family, 'b', group, via) == 0;
        if (queue_full) goto full;
        CHECK(both, "group family %d: refused", family);
        hears(first, family, "the first", 'b');
        hears(second, family, "the second", 'o');
        hears(second, family, "the second", 'b');
        /* Left: the next one the first hears is of the group it joins then. */
        CHECK(group_call(first, QN_GROUP_LEAVE, group, via) == 0, "group family %d: leave refused", family);
        int sent_x = send_group(sender, family, 'x', group, via) == 0;
        if (queue_full) goto full;
        CHECK(sent_x, "group family %d: refused", family);
        hears(second, family, "the second", 'x');
        CHECK(group_call(first, QN_GROUP_JOIN, other, via) == 0, "group family %d: join refused", family);
        int sent_l = send_group(sender, family, 'l', other, via) == 0;
        if (queue_full) goto full;
        CHECK(sent_l, "group family %d: refused", family);
        hears(first, family, "the first, after it left,", 'l');
    }
full:
    qn_close(first);
    qn_close(second);
    qn_close(sender);
    return carried && !queue_full;
}

static void groups(int family) {
    int32_t at[16];
    int n = group_interfaces(family, at, 16), carried = 0;
    for (int i = 0; i < n; i++) {
        int here = group_on(family, at[i]);
        /* Every kernel gives an IPv4 group sent out of the loopback back to its members there; the other interfaces depend on the host. */
        CHECK(here || i > 0 || family == 6, "group family 4: the loopback (if %d) did not carry", at[i]);
        carried += here;
    }
    if (carried == 0) printf("SKIPPED group family %d: none of this host's %d interfaces carries a datagram to a group\n", family, n);
    else printf("group family %d: %d of %d interfaces\n", family, carried, n);
}

#if defined(__APPLE__)
/* The interface one datagram to a group names is not the next one's: the socket has none of its own again. */
static void a_group_interface_is_one_datagrams(void) {
    int32_t at[16];
    if (group_interfaces(4, at, 16) == 0) return;
    int sender = open_wild(spec_a, 4, 0, QN_SHARE_NONE, QN_STACK_ONLY, 0);
    uint8_t group[QN_ADDRESS_BYTES];
    put_record(group, 4, 9, 0, 0xefff0d49);
    CHECK(send_group(sender, 4, 'g', group, at[0]) == 0, "group interface: refused on %d", at[0]);
    struct ip_mreqn left;
    memset(&left, 0xff, sizeof left);
    socklen_t len = sizeof left;
    CHECK(getsockopt(sender, IPPROTO_IP, IP_MULTICAST_IF, &left, &len) == 0 && len == sizeof left && left.imr_ifindex == 0,
          "group interface: the socket kept %d", left.imr_ifindex);
    qn_close(sender);
}
#endif

/* A link-local address is one address per interface: a socket on it hears what is sent to it with that interface's scope, names the
 * sender with the scope, and the same bits with another interface's scope are another address, which this host does not have. */
static void link_local(void) {
    struct ifaddrs *all = NULL;
    int tried = 0, delivered = 0, crossed = 0;
    if (getifaddrs(&all) != 0) return;
    int32_t others[16];
    int n = group_interfaces(6, others, 16);
    for (struct ifaddrs *a = all; a != NULL; a = a->ifa_next) {
        if (a->ifa_addr == NULL || a->ifa_addr->sa_family != AF_INET6 || !(a->ifa_flags & IFF_UP)) continue;
        const struct sockaddr_in6 *six = (const struct sockaddr_in6 *)(const void *)a->ifa_addr;
        if (!IN6_IS_ADDR_LINKLOCAL(&six->sin6_addr)) continue;
        if (a->ifa_flags & IFF_POINTOPOINT) continue; /* a tunnel carries even its own address's datagrams away */
        int32_t via = (int32_t)if_nametoindex(a->ifa_name);
        struct sockaddr_storage at;
        memset(&at, 0, sizeof at);
        memcpy(&at, six, sizeof *six);
        ((struct sockaddr_in6 *)&at)->sin6_scope_id = (uint32_t)via;
        uint8_t local[QN_ADDRESS_BYTES];
        qn_from_sockaddr(&at, local);
        memset(spec_b, 0, QN_SPEC_BYTES);
        memcpy(spec_b + QN_SPEC_BIND, local, sizeof local);
        int server = qn_udp_open_socket((int64_t)(uintptr_t)spec_b);
        if (server < 0) continue; /* tentative or gone */
        CHECK(memcmp(spec_b + QN_SPEC_LOCAL + QN_ADDRESS_SCOPE, &via, 4) == 0, "link-local if %d: bound with scope %d", via,
              rec_int(spec_b + QN_SPEC_LOCAL, QN_ADDRESS_SCOPE));
        memset(spec_a, 0, QN_SPEC_BYTES);
        memcpy(spec_a + QN_SPEC_BIND, local, sizeof local);
        int client = qn_udp_open_socket((int64_t)(uintptr_t)spec_a);
        ask_plain('s', spec_b + QN_SPEC_LOCAL);
        int32_t code = send_asked(client, 6, QN_IO_ONE);
        CHECK(code == 0, "link-local if %d: refused (%d)", via, code);
        /* An interface that carries even its own address's datagrams away (Apple's awdl) proves nothing here. */
        int came = receive_one(server, QN_IO_ONE) == 1;
        delivered += came;
        CHECK(!came || memcmp(recv_records + QN_RECV_FROM, spec_a + QN_SPEC_LOCAL, QN_ADDRESS_BYTES) == 0, "link-local if %d: the sender's scope is %d", via,
              rec_int(recv_records + QN_RECV_FROM, QN_ADDRESS_SCOPE));
        qn_close(client);
        qn_close(server);
        tried++;
        for (int i = 0; i < n; i++) {
            int held = others[i] == via;
            for (struct ifaddrs *b = all; b != NULL; b = b->ifa_next) {
                if (b->ifa_addr == NULL || b->ifa_addr->sa_family != AF_INET6 || (int32_t)if_nametoindex(b->ifa_name) != others[i]) continue;
                held |= memcmp(((const struct sockaddr_in6 *)(const void *)b->ifa_addr)->sin6_addr.s6_addr + 8, six->sin6_addr.s6_addr + 8, 8) == 0;
            }
            if (held) continue;
            memset(spec_a, 0, QN_SPEC_BYTES);
            memcpy(spec_a + QN_SPEC_BIND, local, sizeof local);
            memcpy(spec_a + QN_SPEC_BIND + QN_ADDRESS_SCOPE, &others[i], 4);
            int stranger = qn_udp_open_socket((int64_t)(uintptr_t)spec_a);
            CHECK(stranger < 0, "link-local: interface %d's address was bound with interface %d's scope", via, others[i]);
            if (stranger >= 0) qn_close(stranger);
            crossed++;
            break;
        }
    }
    freeifaddrs(all);
    /* Some hosts give none back (a filter that keeps every local-network datagram from an unattended process): said, not assumed. */
    if (tried > 0 && delivered == 0) printf("SKIPPED link-local delivery: none of %d interfaces gave a datagram back to its own address\n", tried);
    if (tried == 0) printf("SKIPPED link-local: no interface of this host has a link-local address\n");
    if (crossed == 0) printf("SKIPPED link-local between two interfaces: this host has no second one\n");
    if (crossed > 0) printf("link-local: %d addresses, %d delivered, %d against another interface's scope\n", tried, delivered, crossed);
}

/* An IPv6 socket of its own family leaves the IPv4 half of its port free. The first port tried is one whose IPv4 half a foreign socket
 * holds, as a busy host's ports may be: it is passed over. A socket that took both halves would hold the IPv4 one of every port. */
static void one_stack(void) {
    int foreign = open_wild(spec_a, 4, 0, QN_SHARE_NONE, QN_STACK_ONLY, 0);
    int32_t port = rec_int(spec_a + QN_SPEC_LOCAL, 4);
    CHECK(foreign >= 0, "one stack: the foreign socket was refused %d", foreign);
    int only = -1, four = -QN_EADDRINUSE;
    for (int tries = 0; tries < MOST_PORTS && four == -QN_EADDRINUSE; tries++) {
        if (only >= 0) qn_close(only);
        only = open_wild(spec_b, 6, port, QN_SHARE_NONE, QN_STACK_ONLY, 0);
        if (only >= 0) four = open_wild(spec_a, 4, port, QN_SHARE_NONE, QN_STACK_DUAL, 0);
        else if (only != -QN_EADDRINUSE) break;
        port = a_port_no_system_hands_out();
    }
    qn_close(foreign);
    CHECK(only >= 0 && four >= 0, "an IPv6-only wildcard and an IPv4 one on its port: %d %d", only, four);
    int value = 0;
    socklen_t len = sizeof value;
    CHECK(getsockopt(only, IPPROTO_IPV6, IPV6_V6ONLY, &value, &len) == 0 && value != 0, "the IPv6-only socket says it is dual");
    if (four >= 0) qn_close(four);
    if (only >= 0) qn_close(only);
}

/* The interface table: 127.0.0.1 with its loopback's MTU, and a table larger than the room is counted whole and written only as far as it goes. */
static void interface_mtus(void) {
    static uint8_t table[512 * QN_MTU_RECORD];
    int32_t there = qn_interface_mtus((int64_t)(uintptr_t)table, 512);
    CHECK(there > 0 && there <= 512, "the interface table has %d addresses", there);
    int found = 0;
    for (int32_t i = 0; i < there && i < 512; i++) {
        uint8_t *r = table + (size_t)i * QN_MTU_RECORD;
        int64_t lo;
        memcpy(&lo, r + 16, 8);
        CHECK(rec_int(r, QN_MTU_BYTES) >= 576, "address %d has an MTU of %d", i, rec_int(r, QN_MTU_BYTES));
        if (rec_int(r, 0) == 4 && lo == 0x7F000001) found += rec_int(r, QN_MTU_LOOPBACK) == 1 && rec_int(r, 4) == 0;
    }
    CHECK(found == 1, "127.0.0.1 is in the table %d times", found);
    memset(table, 0xA5, sizeof table);
    CHECK(qn_interface_mtus((int64_t)(uintptr_t)table, 1) == there, "a table with room for one counts another number of addresses");
    CHECK(table[0] != 0xA5 && table[QN_MTU_RECORD] == 0xA5, "a table with room for one wrote %d and %d", table[0], table[QN_MTU_RECORD]);
    CHECK(qn_interface_mtus(0, 0) == there, "a table with no room is not counted");
}

int main(void) {
    errno_codes();
    failed_read_asks_the_socket();
    send_to_a_gone_socket_is_an_error_not_a_signal();
    interface_mtus();
    spec_layout();
    spec_network();
    send_base = calloc(SLOTS, STRIDE);
    for (int i = 0; i < 64; i++) recv_bufs[i] = calloc(1, 2048);
    gro_split();
    gro_split_truncated();
    poller();
    dont_fragment();
#if QN_KQUEUE && !QN_PUBLIC_SDK_ONLY
    msg_x_self_test();
#endif
    connected_batch_never_sleeps();
    int caps = 0;
    int probe = open_socket(spec_a, 6, NULL);
    caps = qn_udp_capabilities(probe);
    qn_close(probe);
    caps &= (1 << QN_CAP_SEGMENTS_SHIFT) - 1;
    printf("capabilities: multi=%d gso=%d gro=%d\n", !!(caps & QN_CAP_MULTI), !!(caps & QN_CAP_GSO),
           !!(caps & QN_CAP_GRO));
#if QN_KQUEUE
    sibling_takes_its_address(4);
    sibling_takes_its_address(6);
    connected_sibling_takes_its_tuple(4);
    connected_sibling_takes_its_tuple(6);
    bind_to_connect_stray();
    budget_and_host();
#endif
    address_round_trip();
    one_stack();
#ifdef __linux__
    asks_of_a_dual_stack_socket(QN_IO_ONE);
    if (caps & QN_CAP_MULTI) asks_of_a_dual_stack_socket(QN_IO_MULTI);
#endif
#ifdef __APPLE__
    a_group_interface_is_one_datagrams();
#endif
    ask_fragmentation();
    link_local();
    for (int family = 4; family <= 6; family += 2) {
        asks_arrive(family, QN_IO_ONE);
        if (caps & QN_CAP_MULTI) asks_arrive(family, QN_IO_MULTI);
        groups(family);
    }
    reply_source(QN_IO_ONE);
    if (caps & QN_CAP_MULTI) reply_source(QN_IO_MULTI);
    for (int family = 4; family <= 6; family += 2) {
        batch_round_trip(family, QN_IO_ONE, 1);
        if (family == 6) {
            oversized(family, QN_IO_ONE, 0);
            if (caps & QN_CAP_MULTI) oversized(family, QN_IO_MULTI, 0);
            if ((caps & QN_CAP_GSO) && (caps & QN_CAP_GRO)) oversized(family, QN_IO_MULTI, 1);
        }
        if (caps & QN_CAP_MULTI) batch_round_trip(family, QN_IO_MULTI, 1);
        if (caps & QN_CAP_GSO) batch_round_trip(family, QN_IO_SEGMENT, QN_GSO_MAX_SEGMENTS);
#ifdef __linux__
        if (family == 4 && (caps & QN_CAP_GSO)) refused_group_goes_one_by_one();
#endif
        if ((caps & QN_CAP_GSO) && (caps & QN_CAP_GRO)) {
            gro_round_trip(family);
            gro_mixed(family);
#ifdef __linux__
            gro_over_a_batch(family);
#endif
            gro_lone_syscalls(family);
#ifdef __linux__
            if (family == 4) {
                gro_release_deterministic();
                gro_resident();
            }
#endif
        }
    }
    printf(failures == 0 ? "qnet selftest: all passed\n" : "qnet selftest: %d failed\n", failures);
    return failures == 0 ? 0 : 1;
}
