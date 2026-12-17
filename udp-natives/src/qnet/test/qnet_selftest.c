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
}

static int32_t rec_int(const uint8_t *r, int off) {
    int32_t v;
    memcpy(&v, r + off, 4);
    return v;
}

static int open_socket(uint8_t *spec, int family, const uint8_t *peer_local) {
    memset(spec, 0, QN_SPEC_BYTES);
    if (family == 4) put_record(spec + QN_SPEC_BIND, 4, 0, 0, 0x7f000001);
    else put_record(spec + QN_SPEC_BIND, 6, 0, 0, 1);
    if (peer_local != NULL) memcpy(spec + QN_SPEC_PEER, peer_local, 24);
    qn_spec_put((int64_t)(uintptr_t)spec, QN_SPEC_RCVBUF, 4 << 20);
    qn_spec_put((int64_t)(uintptr_t)spec, QN_SPEC_SNDBUF, 2 << 20);
    int fd = qn_udp_open_socket((int64_t)(uintptr_t)spec);
    if (fd >= 0) CHECK(qn_udp_set_dont_fragment(fd, family) == 0, "family %d: DF refused", family);
    return fd;
}

static void fill(int32_t i, int32_t length) {
    put_record(send_records + i * QN_SEND_RECORD + 8, 0, 0, 0, 0);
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
    CHECK(memcmp(recv_records + 16, spec_a + QN_SPEC_LOCAL, 24) == 0, "family %d: source differs from client", family);

    /* A refusal part way: datagram 3 goes where this socket cannot send (an IPv6 address from an IPv4 socket, port 0
     * from an IPv6 one). Exactly 3 were taken, and the refusal is named; the datagrams after it stay unsent. */
    for (int32_t i = 0; i < 6; i++) {
        fill(i, 1000);
        memcpy(send_records + i * QN_SEND_RECORD + 8, spec_a + QN_SPEC_LOCAL, 24);
    }
    put_record(send_records + 3 * QN_SEND_RECORD + 8, 6, family == 6 ? 0 : 4433, 0, 1);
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
        memcpy(send_records + i * QN_SEND_RECORD + 8, spec_a + QN_SPEC_LOCAL, 24);
    }
    r = qn_udp_send(server, family, mode, (int64_t)(uintptr_t)send_base, STRIDE, (int64_t)(uintptr_t)send_records, 4,
                    segments);
    CHECK((r & 0xffffffff) == 4, "family %d mode %d: replies sent %lld", family, mode, (long long)(r & 0xffffffff));
    got = receive_all(0, client, mode, 4, lengths);
    CHECK(got == 4, "family %d mode %d: replies received %d", family, mode, got);
    qn_close(client);
    qn_close(server);
}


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
    uint8_t dest[24] = {0};
    int32_t written = qn_gro_split(data, total, gso, 0, recv_records, 64, 2048, &from, dest, 0);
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
    uint8_t dest[24] = {0};
    memset(recv_records, 0, sizeof recv_records);
    for (int i = 0; i < 64; i++) {
        memset(recv_bufs[i], 0xEE, 2048);
        int64_t addr = (int64_t)(uintptr_t)recv_bufs[i];
        memcpy(recv_records + i * QN_RECV_RECORD, &addr, 8);
    }
    int32_t written = qn_gro_split(data, total, gso, truncated, recv_records, 64, 1500, &from, dest, 0);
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
    CHECK(memcmp(recv_records + 16, spec_a + QN_SPEC_LOCAL, 24) == 0, "family %d: source differs from the sender", family);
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

static void poller(void) {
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
        put_record(send_records + 8, family, rec_int(spec_b + QN_SPEC_LOCAL, 4), 0, family == 4 ? 0x7f000001 : 1);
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
    uint32_t h = QN_SPEC_BYTES;
    const int32_t fields[] = {QN_SPEC_BIND,   QN_SPEC_PEER,   QN_SPEC_RCVBUF, QN_SPEC_SNDBUF, QN_SPEC_GRANTED_RCV,
                              QN_SPEC_GRANTED_SND, QN_SPEC_LOCAL, QN_SPEC_NET,   QN_SPEC_SHARE, QN_SPEC_ALONGSIDE, QN_SEND_RECORD, QN_SEND_SOURCE,
                              QN_RECV_RECORD, QN_RECV_DEST,   QN_RECV_OUTCOME};
    for (size_t i = 0; i < sizeof fields / sizeof fields[0]; i++) h = h * 31u + (uint32_t)fields[i];
    CHECK(qn_abi_version() == QN_ABI_VERSION && QN_ABI_VERSION > 0, "abi version %d, the header says %d", qn_abi_version(), QN_ABI_VERSION);
    CHECK(qn_spec_layout() == (int32_t)h, "spec layout %d, the offsets fold to %d", qn_spec_layout(), (int32_t)h);
    /* every field sits inside the block, in order, without overlap */
    CHECK(QN_SPEC_PEER == QN_SPEC_BIND + 24 && QN_SPEC_RCVBUF == QN_SPEC_PEER + 24 && QN_SPEC_SNDBUF == QN_SPEC_RCVBUF + 4 &&
              QN_SPEC_GRANTED_RCV == QN_SPEC_SNDBUF + 4 && QN_SPEC_GRANTED_SND == QN_SPEC_GRANTED_RCV + 4 &&
              QN_SPEC_LOCAL == QN_SPEC_GRANTED_SND + 4 && QN_SPEC_NET == QN_SPEC_LOCAL + 24 && QN_SPEC_SHARE == QN_SPEC_NET + 8 &&
              QN_SPEC_ALONGSIDE == QN_SPEC_SHARE + 4 && QN_SPEC_BYTES == QN_SPEC_ALONGSIDE + 4,
          "spec fields overlap or leave a gap");
    CHECK(QN_SEND_SOURCE == 8 + 24 && QN_SEND_RECORD == QN_SEND_SOURCE + 24 && QN_RECV_OUTCOME == 8 + 4 &&
              QN_RECV_DEST == 16 + 24 && QN_RECV_RECORD == QN_RECV_DEST + 24,
          "record fields overlap or leave a gap");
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
    return qn_udp_open_socket((int64_t)(uintptr_t)spec_b);
}

/* Opens a sibling bound to the loopback address of `family` on `port` (QN_SHARE_ADDRESS), connected to `peer` when
 * it is not NULL. */
static int open_sibling(int family, int32_t port, const uint8_t *peer) {
    memset(spec_a, 0, QN_SPEC_BYTES);
    put_record(spec_a + QN_SPEC_BIND, family, port, 0, family == 4 ? 0x7f000001 : 1);
    if (peer != NULL) memcpy(spec_a + QN_SPEC_PEER, peer, 24);
    qn_spec_put((int64_t)(uintptr_t)spec_a, QN_SPEC_SHARE, QN_SHARE_ADDRESS);
    return qn_udp_open_socket((int64_t)(uintptr_t)spec_a);
}

/* Opens a wildcard server whose port is also free on the loopback address of `family`, where its siblings bind. The kernel
 * picks a wildcard's ephemeral port knowing nothing of another process's socket bound to one address of that port, so a
 * busy host sometimes hands out a port a sibling cannot take (EADDRINUSE). That is the host's, not the library's: the
 * port is probed with the sibling's own bind (QN_SHARE_ADDRESS), and a port a foreign socket holds is given up for the
 * next one the kernel offers. Anything else a probe meets is a failure. */
static int open_wildcard_with_free_address(int family, int32_t *port) {
    enum { MOST_PORTS = 64 };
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
    memcpy(local, spec_c + QN_SPEC_LOCAL, 24);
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
    uint8_t local[24];
    int client = open_client(family, port, local);
    client_sends(client, family);
    int32_t lengths[64];
    CHECK(receive_all(0, sibling, QN_IO_ONE, 1, lengths) == 1, "siblings family %d: the sibling did not get its address's datagram", family);
    CHECK(rec_int(recv_records + QN_RECV_DEST, 0) == 0, "siblings family %d: a sibling reported a destination", family);
    CHECK(receive_all(0, server, QN_IO_MULTI, 1, lengths) == 0, "siblings family %d: the wildcard got the sibling's datagram", family);
    uint8_t peer[24];
    memcpy(peer, recv_records + 16, 24);
    for (int mode = QN_IO_ONE; mode <= QN_IO_MULTI; mode++) {
        fill(0, 100);
        memcpy(send_records + 8, peer, 24);
        put_record(send_records + QN_SEND_SOURCE, family, 0, 0, family == 4 ? 0x7f000001 : 1);
        int64_t r = qn_udp_send(sibling, family, mode | QN_SOURCE_BOUND << QN_SOURCE_SHIFT, (int64_t)(uintptr_t)send_base, STRIDE,
                                (int64_t)(uintptr_t)send_records, 1, 1);
        CHECK((r & 0xffffffff) == 1, "siblings family %d mode %d: a bound reply was refused %lld", family, mode, (long long)((r >> 32) & 0xffff));
        memset(send_records + QN_SEND_SOURCE, 0, 24);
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
    uint8_t first_local[24], other_local[24];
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
    uint8_t first_local[24], other_local[24];
    int first = open_client(6, port, first_local);
    int other = open_client(6, port, other_local);
    int sibling = socket(AF_INET6, SOCK_DGRAM, 0);
    int on = 1;
    setsockopt(sibling, SOL_SOCKET, SO_REUSEADDR, &on, sizeof on);
    setsockopt(sibling, IPPROTO_IPV6, IPV6_V6ONLY, &on, sizeof on);
    fcntl(sibling, F_SETFL, fcntl(sibling, F_GETFL) | O_NONBLOCK);
    struct sockaddr_storage at;
    uint8_t bound[24];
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
        CHECK(memcmp(recv_records + 16 + 8, other_local + 8, 16) == 0 && rec_int(recv_records + 16, 4) == rec_int(other_local, 4),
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
    uint8_t record[24];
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
    int server = qn_udp_open_socket((int64_t)(uintptr_t)spec_b);
    CHECK(server >= 0, "reply_source: wildcard open %d", server);
    uint8_t target[24];
    put_record(target, 4, rec_int(spec_b + QN_SPEC_LOCAL, 4), 0, dialed);
    memset(spec_a, 0, QN_SPEC_BYTES);
    put_record(spec_a + QN_SPEC_BIND, 4, 0, 0, 0x7f000001);
    memcpy(spec_a + QN_SPEC_PEER, target, 24);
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
    memcpy(send_records + 8, recv_records + 16, 24);
    memcpy(send_records + QN_SEND_SOURCE, dest, 24);
    r = qn_udp_send(server, 6, mode, (int64_t)(uintptr_t)send_base, STRIDE, (int64_t)(uintptr_t)send_records, 1, 1);
    CHECK((r & 0xffffffff) == 1, "reply_source mode %d: reply refused %lld", mode, (long long)((r >> 32) & 0xffff));
    memset(send_records + QN_SEND_SOURCE, 0, 24);
    CHECK(receive_all(0, client, QN_IO_ONE, 1, lengths) == 1, "reply_source mode %d: the connected client missed the reply", mode);
    qn_close(client);
    qn_close(server);
}

#ifdef __linux__
static void alongside_sends(int client, int family) {
    fill(0, 100);
    int64_t r = qn_udp_send(client, family, QN_IO_ONE, (int64_t)(uintptr_t)send_base, STRIDE, (int64_t)(uintptr_t)send_records, 1, 1);
    CHECK((r & 0xffffffff) == 1, "family %d: a send was refused", family);
}

/* The sharing option a socket carries now (SO_REUSEADDR). */
static int sharing_of(int fd) {
    int addr = -1;
    socklen_t len = sizeof addr;
    getsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &addr, &len);
    return addr;
}

/* A socket opened alongside an open one (QN_SPEC_ALONGSIDE) holds its address and port while the old one is still open,
 * and shares nothing once bound; the old one is closed after. One that is refused leaves the old one open, as it was,
 * sharing nothing, and still sending. */
static void reopen_alongside(int family) {
    int server = open_socket(spec_b, family, NULL);
    CHECK(server >= 0, "alongside family %d: server open %d", family, server);
    uint8_t peer[24];
    memcpy(peer, spec_b + QN_SPEC_LOCAL, 24);
    int old = open_socket(spec_a, family, peer);
    CHECK(old >= 0, "alongside family %d: old open %d", family, old);
    uint8_t local[24];
    memcpy(local, spec_a + QN_SPEC_LOCAL, 24);
    static uint8_t spec_c[QN_SPEC_BYTES];
    memset(spec_c, 0, QN_SPEC_BYTES);
    memcpy(spec_c + QN_SPEC_BIND, local, 24);
    memcpy(spec_c + QN_SPEC_PEER, peer, 24);
    int32_t alongside = old + 1;
    memcpy(spec_c + QN_SPEC_ALONGSIDE, &alongside, 4);
    int fresh = qn_udp_open_socket((int64_t)(uintptr_t)spec_c);
    CHECK(fresh >= 0 && fresh != old, "alongside family %d: the shared bind was refused %d", family, fresh);
    CHECK(memcmp(spec_c + QN_SPEC_LOCAL, local, 24) == 0, "alongside family %d: the new socket holds another address", family);
    CHECK(sharing_of(fresh) == 0, "alongside family %d: the new socket still shares its port", family);
    qn_close(old);
    int32_t lengths[64];
    alongside_sends(fresh, family);
    CHECK(receive_all(0, server, QN_IO_ONE, 1, lengths) == 1, "alongside family %d: the new socket does not send", family);
    /* Refused: another socket holds the address, sharing nothing. */
    int blocker = open_socket(spec_a, family, NULL);
    CHECK(blocker >= 0, "alongside family %d: blocker open", family);
    memset(spec_c, 0, QN_SPEC_BYTES);
    memcpy(spec_c + QN_SPEC_BIND, spec_a + QN_SPEC_LOCAL, 24);
    alongside = fresh + 1;
    memcpy(spec_c + QN_SPEC_ALONGSIDE, &alongside, 4);
    int refused = qn_udp_open_socket((int64_t)(uintptr_t)spec_c);
    CHECK(refused == -QN_EADDRINUSE, "alongside family %d: a taken address answered %d", family, refused);
    CHECK(sharing_of(fresh) == 0, "alongside family %d: the old socket kept sharing after a refusal", family);
    alongside_sends(fresh, family);
    CHECK(receive_all(0, server, QN_IO_ONE, 1, lengths) == 1, "alongside family %d: the old socket stopped sending", family);
    qn_close(blocker);
    qn_close(fresh);
    qn_close(server);
}

#endif /* __linux__ */

/* Every errno the senders see that means "this datagram could not leave" has its own code, not QN_OTHER. */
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
        {EMFILE, QN_EMFILE, "EMFILE"},
        {ENFILE, QN_ENFILE, "ENFILE"},
        {EDOM, QN_OTHER, "EDOM (unmapped)"},
    };
    for (size_t i = 0; i < sizeof table / sizeof table[0]; i++)
        CHECK(qn_code(table[i].err) == table[i].code, "%s maps to %d, want %d", table[i].name, qn_code(table[i].err),
              table[i].code);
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
    int server = qn_udp_open_socket((int64_t)(uintptr_t)spec_b);
    CHECK(server >= 0, "named_batches: wildcard open %d", server);
    uint8_t at_server[24];
    put_record(at_server, 4, rec_int(spec_b + QN_SPEC_LOCAL, 4), 0, 0x7f000001);
    int client_a = open_socket(spec_a, 4, at_server);
    uint8_t local_a[24];
    memcpy(local_a, spec_a + QN_SPEC_LOCAL, 24);
    int client_b = open_socket(spec_a, 4, at_server);
    uint8_t local_b[24];
    memcpy(local_b, spec_a + QN_SPEC_LOCAL, 24);
    CHECK(client_a >= 0 && client_b >= 0, "named_batches: client open %d %d", client_a, client_b);
    uint8_t source[24];
    put_record(source, 4, 0, 0, 0x7f000001);
    /* Two to A, three to B, one to A: three runs. */
    const int to_b[] = {0, 0, 1, 1, 1, 0};
    for (int32_t i = 0; i < 6; i++) {
        fill(i, 300 + 100 * i);
        memcpy(send_records + i * QN_SEND_RECORD + 8, to_b[i] ? local_b : local_a, 24);
        memcpy(send_records + i * QN_SEND_RECORD + QN_SEND_SOURCE, source, 24);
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
    for (int32_t i = 0; i < 6; i++) memset(send_records + i * QN_SEND_RECORD + QN_SEND_SOURCE, 0, 24);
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

int main(void) {
    errno_codes();
    spec_layout();
    spec_network();
    send_base = calloc(SLOTS, STRIDE);
    for (int i = 0; i < 64; i++) recv_bufs[i] = calloc(1, 2048);
#ifdef __linux__
    reopen_alongside(4);
    reopen_alongside(6);
#endif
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
