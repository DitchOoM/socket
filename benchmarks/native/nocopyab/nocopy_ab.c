// A/B for zero-copy TCP send on Apple (owner-gated step 1, docs/perf-log.md "No-copy send A/B"). Prototype: no library code.
//
//   nocopy_ab run <copy|nocopy> <bulk|rt> <size> <count> [poison] [pool]   one run, prints one JSON line
//   nocopy_ab serve <bulk|rt> <size> <total_bytes>                         (spawned by `run`; the receiver, in its own process)
//
// The sender is the same Network.framework call the shim makes (nw_helper_send_tcp, NWHelpers.def): nw_connection_send of a
// dispatch_data on a USER_INITIATED connection queue, no_delay set, loopback. Arm "copy" is today's
// dispatch_data_create(.., DISPATCH_DATA_DESTRUCTOR_DEFAULT) (copies synchronously, the source is free on return). Arm "nocopy" hands
// a pooled buffer to dispatch_data_create with a destructor block (no copy); the block stamps the release time and returns the
// buffer to the pool. The receiver is a second process and checks EVERY byte against the per-message pattern (message m, word j =
// (m+1)*K1 ^ (j+1)*K2); the sender refills a buffer with the next message's pattern before each send, so a buffer reused before
// the OS released it shows up as a mismatch. `poison` also overwrites a buffer with 0xDD in the destructor (before it goes back
// to the pool): a destructor that fired before the kernel took the bytes would then corrupt the stream.
// Window: at most 16 sends outstanding (completion not yet seen) in both arms; the no-copy pool is `pool` buffers (default 32).
#include <Network/Network.h>
#include <Block.h>
#include <dispatch/dispatch.h>
#include <mach/mach_time.h>
#include <pthread.h>
#include <spawn.h>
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

// ---------------------------------------------------------------- server
static int serve(int mode_rt, size_t size, uint64_t total) {
    btab = malloc((1 << 17) * 8 + 8);
    for (size_t j = 0; j < (1 << 17); j++) btab[j] = (j + 1) * K2;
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
        if (getenv("NCDEBUG")) nw_connection_set_state_changed_handler(c, ^(nw_connection_state_t st, nw_error_t e) { fprintf(stderr, "srv conn state %d err %d\n", st, e ? nw_error_get_error_code(e) : 0); });
        nw_connection_set_queue(c, dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0));
        nw_connection_start(c);
        recv = Block_copy(^(nw_connection_t cc) {
            nw_connection_receive(cc, 1, 1 << 20, ^(dispatch_data_t content, nw_content_context_t ctx, bool done, nw_error_t err) {
                if (content) {
                    dispatch_data_apply(content, ^bool(dispatch_data_t r, size_t o, const void *b, size_t n) {
                        bad += verify(b, n, off, size);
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

// ---------------------------------------------------------------- client
typedef struct { uint8_t *buf; uint64_t t_send; int id; } slot_t;
static slot_t *slots;
static int nslots, *freestack, nfree;
static pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;
static dispatch_semaphore_t pool_sem;
static uint64_t *dlat; static size_t ndlat; static int outstanding, peak_out;

int main(int argc, char **argv) {
    if (argc >= 5 && !strcmp(argv[1], "serve")) return serve(!strcmp(argv[2], "rt"), atol(argv[3]), strtoull(argv[4], 0, 10));
    if (argc < 6 || strcmp(argv[1], "run")) { fprintf(stderr, "usage\n"); return 2; }
    int nocopy = !strcmp(argv[2], "nocopy"), rt = !strcmp(argv[3], "rt");
    size_t size = atol(argv[4]);
    uint64_t count = strtoull(argv[5], 0, 10);
    int poison = argc > 6 && !strcmp(argv[6], "poison");
    nslots = argc > 7 ? atoi(argv[7]) : 32;
    uint64_t total = count * size;
    btab = malloc((1 << 17) * 8 + 8);
    for (size_t j = 0; j < (1 << 17); j++) btab[j] = (j + 1) * K2;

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

    slots = calloc(nslots, sizeof(slot_t)); freestack = calloc(nslots, sizeof(int));
    for (int i = 0; i < nslots; i++) { posix_memalign((void **)&slots[i].buf, 16384, size < 16 ? 16 : size); slots[i].id = i; freestack[nfree++] = i; }
    pool_sem = dispatch_semaphore_create(nslots);
    uint8_t *scratch = malloc(size);
    dlat = calloc(count + count / 10 + 128, sizeof(uint64_t)); // rt also records the warm-up sends

    dispatch_queue_t gq = dispatch_get_global_queue(QOS_CLASS_DEFAULT, 0);
    nw_connection_t c = nw_connection_create(nw_endpoint_create_host("127.0.0.1", ({ char b[16]; snprintf(b, 16, "%u", port); strdup(b); })), make_params());
    nw_connection_set_queue(c, dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0));
    dispatch_semaphore_t ready = dispatch_semaphore_create(0);
    nw_connection_set_state_changed_handler(c, ^(nw_connection_state_t s, nw_error_t e) { if (e) fprintf(stderr, "state %d err %d\n", s, nw_error_get_error_code(e)); if (s == nw_connection_state_ready) dispatch_semaphore_signal(ready); });
    nw_connection_start(c);
    if (dispatch_semaphore_wait(ready, dispatch_time(DISPATCH_TIME_NOW, 10 * NSEC_PER_SEC))) { fprintf(stderr, "connect timeout\n"); kill(spid, 9); return 5; }

    dispatch_semaphore_t win = dispatch_semaphore_create(WINDOW);
    __block uint64_t client_bad = 0;
    dispatch_semaphore_t rdone = dispatch_semaphore_create(0);
    uint64_t *rtl = rt ? calloc(count, sizeof(uint64_t)) : NULL;

    // one send of message m
    void (^send_msg)(uint64_t) = ^(uint64_t m) {
        dispatch_semaphore_wait(win, DISPATCH_TIME_FOREVER);
        dispatch_data_t d;
        if (nocopy) {
            dispatch_semaphore_wait(pool_sem, DISPATCH_TIME_FOREVER);
            pthread_mutex_lock(&mu);
            slot_t *s = &slots[freestack[--nfree]];
            int o = ++outstanding; if (o > peak_out) peak_out = o;
            pthread_mutex_unlock(&mu);
            fill_msg(s->buf, size, m);
            s->t_send = now_ns();
            d = dispatch_data_create(s->buf, size, gq, ^{
                uint64_t t = now_ns();
                if (poison) memset(s->buf, 0xDD, size);
                pthread_mutex_lock(&mu);
                dlat[ndlat++] = t - s->t_send;
                freestack[nfree++] = s->id; outstanding--;
                pthread_mutex_unlock(&mu);
                dispatch_semaphore_signal(pool_sem);
            });
        } else {
            fill_msg(scratch, size, m);
            d = dispatch_data_create(scratch, size, gq, DISPATCH_DATA_DESTRUCTOR_DEFAULT);
        }
        nw_connection_send(c, d, NW_CONNECTION_DEFAULT_MESSAGE_CONTEXT, true, ^(nw_error_t e) {
            if (e) { static int once = 0; if (!once++) fprintf(stderr, "send error %d\n", nw_error_get_error_code(e)); }
            dispatch_semaphore_signal(win);
        });
        dispatch_release(d); // we own the +1 from dispatch_data_create (the shim's ARC does this); NW holds its own reference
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
        // warm-up (not timed) then timed; message index continues so patterns stay on stream offsets
        uint64_t m = 0;
        __block uint64_t roff = 0;
        for (uint64_t k = 0; k < warm + n; k++, m++) {
            if (k == warm) { cpu0 = cpu_ns(); t0 = now_ns(); }
            uint64_t ts = now_ns();
            nw_connection_receive(c, size, size, ^(dispatch_data_t content, nw_content_context_t ctx, bool done, nw_error_t err) {
                if (content) {
                    dispatch_data_apply(content, ^bool(dispatch_data_t r, size_t o, const void *b, size_t nb) {
                        client_bad += verify(b, nb, roff, size); roff += nb; return true;
                    });
                }
                dispatch_semaphore_signal(rdone);
            });
            send_msg(m);
            dispatch_semaphore_wait(rdone, DISPATCH_TIME_FOREVER);
            if (k >= warm) rtl[k - warm] = now_ns() - ts;
        }
        t1 = now_ns(); cpu1 = cpu_ns();
        count = n; total = n * size;
    }
    // let the last destructors fire
    if (nocopy) { for (int i = 0; i < 200; i++) { pthread_mutex_lock(&mu); int o = outstanding; pthread_mutex_unlock(&mu); if (!o) break; usleep(10000); } }
    if (getenv("NCDEBUG")) { pthread_mutex_lock(&mu); fprintf(stderr, "before cancel: outstanding=%d released=%zu\n", outstanding, ndlat); pthread_mutex_unlock(&mu); }
    nw_connection_cancel(c);
    if (getenv("NCDEBUG")) { sleep(2); pthread_mutex_lock(&mu); fprintf(stderr, "2s after cancel: outstanding=%d released=%zu\n", outstanding, ndlat); pthread_mutex_unlock(&mu); }
    char sline[256] = ""; unsigned long long sb = 0, sbad = 0; double scpu = 0;
    while (fgets(sline, sizeof sline, sf)) if (sscanf(sline, "SERVER bytes=%llu bad=%llu cpu_ms=%lf", &sb, &sbad, &scpu) == 3) break;
    int st; waitpid(spid, &st, 0);
    double secs = (t1 - t0) / 1e9, mb = (double)total / 1e6;
    printf("{\"arm\":\"%s\",\"mode\":\"%s\",\"size\":%zu,\"count\":%llu,\"poison\":%d,\"pool\":%d,\"mbps\":%.1f,\"cpu_ms_per_mb\":%.4f,\"client_cpu_s\":%.3f,\"server_cpu_ms\":%.1f,",
           nocopy ? "nocopy" : "copy", rt ? "rt" : "bulk", size, count, poison, nslots, mb / secs, (cpu1 - cpu0) / 1e6 / mb, (cpu1 - cpu0) / 1e9, scpu);
    if (rt) printf("\"p50_us\":%.2f,\"p99_us\":%.2f,\"cpu_us_per_rt\":%.2f,", pct(rtl, count, 0.50) / 1e3, pct(rtl, count, 0.99) / 1e3, (cpu1 - cpu0) / 1e3 / count);
    if (nocopy) printf("\"dtor_p50_us\":%.2f,\"dtor_p99_us\":%.2f,\"dtor_max_us\":%.2f,\"dtor_n\":%zu,\"peak_out\":%d,", pct(dlat, ndlat, 0.5) / 1e3, pct(dlat, ndlat, 0.99) / 1e3, pct(dlat, ndlat, 1.0) / 1e3, ndlat, peak_out);
    printf("\"server_bytes\":%llu,\"server_bad\":%llu,\"client_bad\":%llu}\n", sb, sbad, (unsigned long long)client_bad);
    return (sbad || client_bad) ? 1 : 0;
}
