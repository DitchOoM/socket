// A/B (v2) for zero-copy TCP send and no-copy receive on Apple (docs/perf-log.md "No-copy send A/B v2"). Prototype: no library code.
// v2 removes the biases of the first harness: (1) every arm cycles the SAME ring of source buffers in the same order (a fixed working set
// W per size), (2) the no-copy destructor cost is varied: a = first harness (Block_copy per message, mutex, global DEFAULT queue, timestamp),
// bq = dedicated serial destructor queue + atomic flag + no timestamp, bc = the connection itself on that serial queue, slab = one region
// wrapped ONCE with one destructor and every message a dispatch_data_create_subrange of it, free = malloc'd buffer + DESTRUCTOR_FREE,
// (3) memcpy cost alone (`memcpy` mode), (4) receive side: server rx modes (full verify | apply in place | memcpy to a buffer), env NCRX.
//
//   nocopy_ab run <copy|copysq|a|bq|bc|slab|free> <bulk|rt> <size> <count> [poison] [units]   one run, prints one JSON line (env NCRX, NCLAT)
//   nocopy_ab serve <bulk|rt> <size> <total_bytes>                                      (spawned by `run`; the receiver)
//   nocopy_ab memcpy <size>                                                              memcpy / dispatch_data costs alone
//
// The sender is the same Network.framework call the shim makes: nw_connection_send of a dispatch_data on a USER_INITIATED connection
// queue (bc: a serial queue), no_delay, loopback. The receiver is a second process that checks bytes against the per-message pattern
// (message m, word j = (m+1)*K1 ^ (j+1)*K2). NCRX=full checks every byte (integrity runs); NCRX=apply (default for timed runs) checks the
// first and last 8 bytes of every region in place so the receiver is not the bottleneck; NCRX=memcpy copies each region into a pooled
// buffer first (today's Kotlin receive path) then does the cheap check; NCRX=memcpyfull copies then checks every byte.
// `poison` overwrites a released buffer (slab: the whole region) with 0xDD in the destructor; `units` = ring size in buffers (slab: regions).
// Window: at most 16 sends outstanding (completion not yet seen) in every arm.
#include <Network/Network.h>
#include <Block.h>
#include <dispatch/dispatch.h>
#include <mach/mach_time.h>
#include <pthread.h>
#include <sched.h>
#include <spawn.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/resource.h>
#include <sys/wait.h>
#include <unistd.h>

extern char **environ;
#define K1 0x9E3779B97F4A7C15ULL
#define K2 0xD6E8FEB86659FD93ULL
#define WINDOW 16
static uint64_t now_ns(void) {
    static mach_timebase_info_data_t tb;
    if (tb.denom == 0) mach_timebase_info(&tb);
    return mach_absolute_time() * tb.numer / tb.denom;
}
static uint64_t cpu_ns(void) {
    struct rusage r;
    getrusage(RUSAGE_SELF, &r);
    return ((uint64_t)r.ru_utime.tv_sec + r.ru_stime.tv_sec) * 1000000000ULL + ((uint64_t)r.ru_utime.tv_usec + r.ru_stime.tv_usec) * 1000ULL;
}
static int cmp_u64(const void *a, const void *b) {
    uint64_t x = *(const uint64_t *)a, y = *(const uint64_t *)b;
    return x < y ? -1 : x > y;
}
static uint64_t pct(uint64_t *v, size_t n, double p) {
    if (n == 0) return 0;
    qsort(v, n, sizeof(uint64_t), cmp_u64);
    size_t i = (size_t)(p * (n - 1) + 0.5);
    return v[i];
}

static uint64_t *btab; // B_j = (j+1)*K2, j up to size/8
static void fill_msg(uint8_t *buf, size_t size, uint64_t m) {
    uint64_t a = (m + 1) * K1;
    uint64_t *w = (uint64_t *)buf;
    for (size_t j = 0; j < size / 8; j++) w[j] = a ^ btab[j];
}
static inline uint8_t expect_byte(uint64_t off, size_t size) {
    uint64_t m = off / size, pos = off % size;
    uint64_t word = ((m + 1) * K1) ^ btab[pos / 8];
    return (uint8_t)(word >> (8 * (pos % 8)));
}
// Verifies region [p, p+len) which sits at stream offset off. Returns the count of bad bytes.
static uint64_t verify(const uint8_t *p, size_t len, uint64_t off, size_t size) {
    uint64_t bad = 0;
    size_t i = 0;
    while (i < len && ((off + i) % 8) != 0) { if (p[i] != expect_byte(off + i, size)) bad++; i++; }
    while (i + 8 <= len) {
        uint64_t o = off + i, m = o / size, pos = o % size;
        uint64_t want = ((m + 1) * K1) ^ btab[pos / 8], got;
        memcpy(&got, p + i, 8);
        if (got != want) { for (int k = 0; k < 8; k++) if (p[i + k] != expect_byte(o + k, size)) bad++; }
        i += 8;
    }
    while (i < len) { if (p[i] != expect_byte(off + i, size)) bad++; i++; }
    return bad;
}


static nw_parameters_t make_params(void) {
    return nw_parameters_create_secure_tcp(NW_PARAMETERS_DISABLE_PROTOCOL, ^(nw_protocol_options_t o) { nw_tcp_options_set_no_delay(o, true); });
}

enum { RX_FULL, RX_APPLY, RX_MEMCPY, RX_MEMCPYFULL };
static int rx_mode(const char *def) {
    const char *e = getenv("NCRX"); if (!e) e = def;
    if (!strcmp(e, "apply")) return RX_APPLY;
    if (!strcmp(e, "memcpy")) return RX_MEMCPY;
    if (!strcmp(e, "memcpyfull")) return RX_MEMCPYFULL;
    return RX_FULL;
}
#define RXRING (8u << 20)
// Checks one region [b, b+n) at stream offset off the way the rx mode says; copies into dst ring first for the memcpy modes.
static uint64_t rx_region(int rx, const uint8_t *b, size_t n, uint64_t off, size_t size, uint8_t *dst, size_t *dpos) {
    const uint8_t *p = b;
    if (rx == RX_MEMCPY || rx == RX_MEMCPYFULL) {
        if (*dpos + n > RXRING) *dpos = 0;
        memcpy(dst + *dpos, b, n); p = dst + *dpos; *dpos += n;
    }
    if (rx == RX_FULL || rx == RX_MEMCPYFULL) return verify(p, n, off, size);
    if (n <= 16) return verify(p, n, off, size);
    return verify(p, 8, off, size) + verify(p + n - 8, 8, off + n - 8, size);
}

// ---------------------------------------------------------------- server
static int serve(int mode_rt, size_t size, uint64_t total) {
    btab = malloc((1 << 17) * 8 + 8);
    for (size_t j = 0; j < (1 << 17); j++) btab[j] = (j + 1) * K2;
    int rx = rx_mode("full");
    uint8_t *rxdst = (rx == RX_MEMCPY || rx == RX_MEMCPYFULL) ? calloc(1, RXRING) : NULL;
    __block size_t dpos = 0;
    dispatch_queue_t q = dispatch_queue_create("srv", DISPATCH_QUEUE_SERIAL);
    __block uint64_t off = 0, bad = 0;
    __block uint8_t *resp = malloc(size);
    uint64_t cpu0 = cpu_ns();
    nw_parameters_t p = make_params();
    nw_parameters_set_local_endpoint(p, nw_endpoint_create_host("127.0.0.1", "0"));
    nw_listener_t l = nw_listener_create(p);
    nw_listener_set_queue(l, q);
    nw_listener_set_state_changed_handler(l, ^(nw_listener_state_t s, nw_error_t e) {
        if (s == nw_listener_state_ready) { printf("PORT %u\n", nw_listener_get_port(l)); fflush(stdout); }
    });
    __block void (^recv)(nw_connection_t);
    nw_listener_set_new_connection_handler(l, ^(nw_connection_t c) {
        nw_retain(c);
        nw_connection_set_queue(c, dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0));
        nw_connection_start(c);
        recv = Block_copy(^(nw_connection_t cc) {
            nw_connection_receive(cc, 1, 1 << 20, ^(dispatch_data_t content, nw_content_context_t ctx, bool done, nw_error_t err) {
                if (content) {
                    dispatch_data_apply(content, ^bool(dispatch_data_t r, size_t o, const void *b, size_t n) {
                        bad += rx_region(rx, b, n, off, size, rxdst, &dpos);
                        off += n;
                        return true;
                    });
                }
                if (mode_rt && content) {
                    static uint64_t sent_msgs = 0;
                    while ((sent_msgs + 1) * size <= off) {
                        fill_msg(resp, size, sent_msgs);
                        dispatch_data_t d = dispatch_data_create(resp, size, dispatch_get_global_queue(QOS_CLASS_DEFAULT, 0), DISPATCH_DATA_DESTRUCTOR_DEFAULT);
                        nw_connection_send(cc, d, NW_CONNECTION_DEFAULT_MESSAGE_CONTEXT, true, ^(nw_error_t e) {});
                        dispatch_release(d);
                        sent_msgs++;
                    }
                } else if (!mode_rt && content && off >= total) {
                    static int acked = 0;
                    if (!acked) {
                        acked = 1;
                        uint8_t one = 1;
                        dispatch_data_t d = dispatch_data_create(&one, 1, dispatch_get_global_queue(QOS_CLASS_DEFAULT, 0), DISPATCH_DATA_DESTRUCTOR_DEFAULT);
                        nw_connection_send(cc, d, NW_CONNECTION_DEFAULT_MESSAGE_CONTEXT, true, ^(nw_error_t e) {});
                        dispatch_release(d);
                    }
                }
                if (err != NULL || (done && content == NULL)) {
                    printf("SERVER bytes=%llu bad=%llu cpu_ms=%.1f\n", off, bad, (cpu_ns() - cpu0) / 1e6);
                    fflush(stdout);
                    exit(0);
                }
                recv(cc);
            });
        });
        recv(c);
    });
    nw_listener_start(l);
    dispatch_main();
}

// ---------------------------------------------------------------- memcpy costs alone
static int memcpy_mode(size_t size) {
    size_t W = (size >= (1u << 20) ? 20u : 8u) << 20;
    uint8_t *ring, *dst;
    posix_memalign((void **)&ring, 16384, W); posix_memalign((void **)&dst, 16384, size < 16 ? 16 : size);
    memset(ring, 1, W); memset(dst, 2, size);
    size_t nb = W / size;
    uint64_t iters = (size >= (1u << 20)) ? 4000 : size >= 65536 ? 60000 : size >= 1024 ? 600000 : 2000000;
    volatile uint8_t sink = 0;
    uint64_t t0 = now_ns();
    for (uint64_t i = 0; i < iters; i++) { memcpy(dst, ring, size); sink += dst[i & 7]; }
    double hot = (now_ns() - t0) / 1e3 / iters;
    t0 = now_ns();
    for (uint64_t i = 0; i < iters; i++) { memcpy(dst, ring + (i % nb) * size, size); sink += dst[i & 7]; }
    double cyc = (now_ns() - t0) / 1e3 / iters;
    // dispatch_data_create(DEFAULT) copy, then release (what the copy arm adds per send, no network)
    dispatch_queue_t gq = dispatch_get_global_queue(QOS_CLASS_DEFAULT, 0);
    t0 = now_ns();
    for (uint64_t i = 0; i < iters; i++) { dispatch_data_t d = dispatch_data_create(ring + (i % nb) * size, size, gq, DISPATCH_DATA_DESTRUCTOR_DEFAULT); dispatch_release(d); }
    double ddcopy = (now_ns() - t0) / 1e3 / iters;
    // dispatch_data_create with a destructor block on the global queue, then release (per-message block cost, a-arm shape)
    uint64_t n2 = iters > 300000 ? 300000 : iters;
    __block _Atomic int done_ctr = 0;
    t0 = now_ns();
    for (uint64_t i = 0; i < n2; i++) { dispatch_data_t d = dispatch_data_create(ring + (i % nb) * size, size, gq, ^{ atomic_fetch_add(&done_ctr, 1); }); dispatch_release(d); }
    double ddblock = (now_ns() - t0) / 1e3 / n2;
    while (atomic_load(&done_ctr) < (int)n2) usleep(1000);
    // subrange of one wrapped region (refcounted view)
    dispatch_data_t slab = dispatch_data_create(ring, W, gq, ^{});
    size_t per = W / size;
    t0 = now_ns();
    for (uint64_t i = 0; i < iters; i++) { dispatch_data_t d = dispatch_data_create_subrange(slab, (i % per) * size, size); dispatch_release(d); }
    double ddsub = (now_ns() - t0) / 1e3 / iters;
    dispatch_release(slab);
    printf("{\"size\":%zu,\"memcpy_hot_us\":%.3f,\"memcpy_ring_us\":%.3f,\"dd_create_copy_us\":%.3f,\"dd_create_block_dtor_us\":%.3f,\"dd_subrange_us\":%.3f}\n",
           size, hot, cyc, ddcopy, ddblock, ddsub);
    return sink == 99;
}

// ---------------------------------------------------------------- client
enum { ARM_COPY, ARM_A, ARM_BQ, ARM_BC, ARM_SLAB, ARM_FREE, ARM_COPYSQ };
static pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;
static uint64_t *dlat; static size_t ndlat; static int outstanding, peak_out;
static void wait_free(atomic_int *f) {
    int n = 0;
    while (atomic_load_explicit(f, memory_order_acquire)) { if (++n < 64) sched_yield(); else usleep(5); }
}

int main(int argc, char **argv) {
    if (argc >= 5 && !strcmp(argv[1], "serve")) return serve(!strcmp(argv[2], "rt"), atol(argv[3]), strtoull(argv[4], 0, 10));
    if (argc >= 3 && !strcmp(argv[1], "memcpy")) return memcpy_mode(atol(argv[2]));
    if (argc < 6 || strcmp(argv[1], "run")) { fprintf(stderr, "usage\n"); return 2; }
    const char *an = argv[2];
    int arm = !strcmp(an, "copy") ? ARM_COPY : !strcmp(an, "a") ? ARM_A : !strcmp(an, "bq") ? ARM_BQ : !strcmp(an, "bc") ? ARM_BC : !strcmp(an, "slab") ? ARM_SLAB : !strcmp(an, "free") ? ARM_FREE : !strcmp(an, "copysq") ? ARM_COPYSQ : -1;
    if (arm < 0) { fprintf(stderr, "bad arm\n"); return 2; }
    int rt = !strcmp(argv[3], "rt");
    size_t size = atol(argv[4]);
    uint64_t count = strtoull(argv[5], 0, 10);
    int poison = argc > 6 && !strcmp(argv[6], "poison");
    int units_arg = argc > 7 ? atoi(argv[7]) : 0;
    int lat = getenv("NCLAT") != NULL;
    int rx = rx_mode("apply");
    uint64_t total = count * size;
    btab = malloc((1 << 17) * 8 + 8);
    for (size_t j = 0; j < (1 << 17); j++) btab[j] = (j + 1) * K2;

    // working set: W bytes cycled by every arm. slab arm: nslab regions of SLAB bytes; others: W/size buffers (units_arg overrides)
    size_t SLAB = size >= (1u << 20) ? (4u << 20) : (2u << 20);
    int nslab = units_arg && arm == ARM_SLAB ? units_arg : (size >= (1u << 20) ? 5 : 4);
    size_t W = (size >= (1u << 20) ? 5 : 4) * SLAB; // same W for every arm unless units_arg shrinks it
    int nunits = arm == ARM_SLAB ? nslab : (units_arg ? units_arg : (int)(W / size));
    if (arm != ARM_SLAB && units_arg) W = (size_t)units_arg * size;
    if (arm == ARM_SLAB) W = (size_t)nslab * SLAB;
    size_t per = SLAB / size;

    // spawn the receiver
    int pfd[2]; pipe(pfd);
    posix_spawn_file_actions_t fa; posix_spawn_file_actions_init(&fa);
    posix_spawn_file_actions_adddup2(&fa, pfd[1], 1);
    posix_spawn_file_actions_addclose(&fa, pfd[0]);
    char sz[32], tot[32];
    snprintf(sz, sizeof sz, "%zu", size); snprintf(tot, sizeof tot, "%llu", total);
    char *sargv[] = { argv[0], "serve", rt ? "rt" : "bulk", sz, tot, NULL };
    pid_t spid;
    if (posix_spawn(&spid, argv[0], &fa, NULL, sargv, environ)) { perror("spawn"); return 3; }
    close(pfd[1]);
    FILE *sf = fdopen(pfd[0], "r");
    char line[256]; unsigned port = 0;
    if (!fgets(line, sizeof line, sf) || sscanf(line, "PORT %u", &port) != 1) { fprintf(stderr, "no port\n"); kill(spid, 9); return 4; }

    uint8_t *ring; posix_memalign((void **)&ring, 16384, W);
    memset(ring, 0, W);
    atomic_int *busy = calloc(nunits + 1, sizeof(atomic_int));
    uint64_t *ts = calloc(nunits + 1, sizeof(uint64_t));
    dlat = calloc(count + count / 10 + 256, sizeof(uint64_t));
    uint8_t *dummy = NULL; (void)dummy;

    dispatch_queue_t gq = dispatch_get_global_queue(QOS_CLASS_DEFAULT, 0);
    dispatch_queue_t sq = dispatch_queue_create("dtor", DISPATCH_QUEUE_SERIAL); // bq: destructors; bc: also the connection queue; slab: destructors
    dispatch_queue_t dq = arm == ARM_A ? gq : sq;
    nw_connection_t c = nw_connection_create(nw_endpoint_create_host("127.0.0.1", ({ char b[16]; snprintf(b, 16, "%u", port); strdup(b); })), make_params());
    nw_connection_set_queue(c, (arm == ARM_BC || arm == ARM_COPYSQ) ? sq : dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0));
    dispatch_semaphore_t ready = dispatch_semaphore_create(0);
    nw_connection_set_state_changed_handler(c, ^(nw_connection_state_t s, nw_error_t e) { if (e) fprintf(stderr, "state %d err %d\n", s, nw_error_get_error_code(e)); if (s == nw_connection_state_ready) dispatch_semaphore_signal(ready); });
    nw_connection_start(c);
    if (dispatch_semaphore_wait(ready, dispatch_time(DISPATCH_TIME_NOW, 10 * NSEC_PER_SEC))) { fprintf(stderr, "connect timeout\n"); kill(spid, 9); return 5; }

    dispatch_semaphore_t win = dispatch_semaphore_create(WINDOW);
    __block uint64_t client_bad = 0;
    __block size_t cdpos = 0;
    uint8_t *cdst = (rx == RX_MEMCPY || rx == RX_MEMCPYFULL) ? calloc(1, RXRING) : NULL;
    dispatch_semaphore_t rdone = dispatch_semaphore_create(0);
    uint64_t *rtl = rt ? calloc(count, sizeof(uint64_t)) : NULL;
    __block dispatch_data_t cur_d = NULL;
    __block int cur_si = 0;

    void (^send_msg)(uint64_t) = ^(uint64_t m) {
        dispatch_semaphore_wait(win, DISPATCH_TIME_FOREVER);
        dispatch_data_t d = NULL;
        size_t i = (size_t)(m % (uint64_t)nunits);
        uint8_t *b = ring + i * size;
        switch (arm) {
        case ARM_COPY: case ARM_COPYSQ:
            fill_msg(b, size, m);
            d = dispatch_data_create(b, size, gq, DISPATCH_DATA_DESTRUCTOR_DEFAULT);
            break;
        case ARM_A: {
            wait_free(&busy[i]); atomic_store(&busy[i], 1);
            pthread_mutex_lock(&mu); int o = ++outstanding; if (o > peak_out) peak_out = o; pthread_mutex_unlock(&mu);
            fill_msg(b, size, m);
            ts[i] = now_ns();
            d = dispatch_data_create(b, size, dq, ^{
                uint64_t t = now_ns();
                if (poison) memset(b, 0xDD, size);
                pthread_mutex_lock(&mu);
                dlat[ndlat++] = t - ts[i];
                outstanding--;
                pthread_mutex_unlock(&mu);
                atomic_store_explicit(&busy[i], 0, memory_order_release);
            });
            break; }
        case ARM_BQ: case ARM_BC:
            wait_free(&busy[i]); atomic_store(&busy[i], 1);
            fill_msg(b, size, m);
            if (lat) ts[i] = now_ns();
            d = dispatch_data_create(b, size, dq, ^{
                if (lat) dlat[ndlat++] = now_ns() - ts[i]; // serial queue: single writer
                if (poison) memset(b, 0xDD, size);
                atomic_store_explicit(&busy[i], 0, memory_order_release);
            });
            break;
        case ARM_FREE: {
            uint8_t *fb = malloc(size); // fresh allocation per message (no pool)
            fill_msg(fb, size, m);
            d = dispatch_data_create(fb, size, NULL, DISPATCH_DATA_DESTRUCTOR_FREE);
            break; }
        case ARM_SLAB: {
            size_t j = (size_t)(m % per);
            if (j == 0) {
                int si = (int)((m / per) % (uint64_t)nslab);
                wait_free(&busy[si]); atomic_store(&busy[si], 1);
                cur_si = si;
                uint8_t *base = ring + (size_t)si * SLAB;
                if (lat) ts[si] = now_ns();
                cur_d = dispatch_data_create(base, SLAB, dq, ^{
                    if (lat) dlat[ndlat++] = now_ns() - ts[si];
                    if (poison) memset(base, 0xDD, SLAB);
                    atomic_store_explicit(&busy[si], 0, memory_order_release);
                });
            }
            fill_msg(ring + (size_t)cur_si * SLAB + j * size, size, m);
            d = dispatch_data_create_subrange(cur_d, j * size, size);
            if (j == per - 1) { dispatch_release(cur_d); cur_d = NULL; }
            break; }
        }
        nw_connection_send(c, d, NW_CONNECTION_DEFAULT_MESSAGE_CONTEXT, true, ^(nw_error_t e) {
            if (e) { static int once = 0; if (!once++) fprintf(stderr, "send error %d\n", nw_error_get_error_code(e)); }
            dispatch_semaphore_signal(win);
        });
        dispatch_release(d);
    };

    uint64_t cpu0, t0, t1, cpu1;
    if (!rt) {
        nw_connection_receive(c, 1, 1, ^(dispatch_data_t content, nw_content_context_t ctx, bool done, nw_error_t err) { dispatch_semaphore_signal(rdone); });
        cpu0 = cpu_ns(); t0 = now_ns();
        for (uint64_t m = 0; m < count; m++) send_msg(m);
        if (dispatch_semaphore_wait(rdone, dispatch_time(DISPATCH_TIME_NOW, 120 * NSEC_PER_SEC))) { fprintf(stderr, "ack timeout\n"); kill(spid, 9); return 6; }
        t1 = now_ns(); cpu1 = cpu_ns();
    } else {
        uint64_t warm = count / 10; if (warm < 50) warm = 50;
        uint64_t n = count;
        uint64_t m = 0;
        __block uint64_t roff = 0;
        for (uint64_t k = 0; k < warm + n; k++, m++) {
            if (k == warm) { cpu0 = cpu_ns(); t0 = now_ns(); }
            uint64_t tsn = now_ns();
            nw_connection_receive(c, size, size, ^(dispatch_data_t content, nw_content_context_t ctx, bool done, nw_error_t err) {
                if (content) {
                    dispatch_data_apply(content, ^bool(dispatch_data_t r, size_t o, const void *bb, size_t nb) {
                        client_bad += rx_region(rx, bb, nb, roff, size, cdst, &cdpos); roff += nb; return true;
                    });
                }
                dispatch_semaphore_signal(rdone);
            });
            send_msg(m);
            dispatch_semaphore_wait(rdone, DISPATCH_TIME_FOREVER);
            if (k >= warm) rtl[k - warm] = now_ns() - tsn;
        }
        t1 = now_ns(); cpu1 = cpu_ns();
        count = n; total = n * size;
    }
    if (cur_d) { dispatch_release(cur_d); cur_d = NULL; }
    // let the last destructors fire: every ring flag must clear
    if (arm != ARM_COPY && arm != ARM_COPYSQ && arm != ARM_FREE) {
        for (int w = 0; w < 500; w++) {
            int any = 0; for (int i = 0; i < nunits; i++) if (atomic_load(&busy[i])) any = 1;
            if (!any) break; usleep(10000);
        }
    }
    nw_connection_cancel(c);
    char sline[256] = ""; unsigned long long sb = 0, sbad = 0; double scpu = 0;
    while (fgets(sline, sizeof sline, sf)) if (sscanf(sline, "SERVER bytes=%llu bad=%llu cpu_ms=%lf", &sb, &sbad, &scpu) == 3) break;
    int st; waitpid(spid, &st, 0);
    double secs = (t1 - t0) / 1e9, mb = (double)total / 1e6;
    const char *rxn = getenv("NCRX") ? getenv("NCRX") : "default";
    printf("{\"arm\":\"%s\",\"mode\":\"%s\",\"size\":%zu,\"count\":%llu,\"poison\":%d,\"units\":%d,\"rx\":\"%s\",\"mbps\":%.1f,\"cpu_ms_per_mb\":%.4f,\"client_cpu_s\":%.3f,\"server_cpu_ms\":%.1f,\"server_cpu_ms_per_mb\":%.4f,",
           an, rt ? "rt" : "bulk", size, count, poison, nunits, rxn, mb / secs, (cpu1 - cpu0) / 1e6 / mb, (cpu1 - cpu0) / 1e9, scpu, scpu / ((double)(count * size) / 1e6));
    if (rt) printf("\"p50_us\":%.2f,\"p99_us\":%.2f,\"cpu_us_per_rt\":%.2f,", pct(rtl, count, 0.50) / 1e3, pct(rtl, count, 0.99) / 1e3, (cpu1 - cpu0) / 1e3 / count);
    if (ndlat) printf("\"dtor_p50_us\":%.2f,\"dtor_p99_us\":%.2f,\"dtor_max_us\":%.2f,\"dtor_n\":%zu,\"peak_out\":%d,", pct(dlat, ndlat, 0.5) / 1e3, pct(dlat, ndlat, 0.99) / 1e3, pct(dlat, ndlat, 1.0) / 1e3, ndlat, peak_out);
    printf("\"server_bytes\":%llu,\"server_bad\":%llu,\"client_bad\":%llu}\n", sb, sbad, (unsigned long long)client_bad);
    return (sbad || client_bad) ? 1 : 0;
}
