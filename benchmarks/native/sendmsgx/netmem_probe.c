// Does a datagram send sleep in the kernel when the network memory is scarce? Prototype: no library code.
//
//   netmem_probe <ceiling_mb> <seconds>
//
// A filler holds network memory the way the soak did: loopback TCP connections whose receivers never read, so each sender's data stays
// queued in the kernel as mbufs and clusters. Three UDP senders, each in its own thread so one that sleeps does not hide the others, send
// a datagram every few milliseconds through the call under test and time each call:
//
//   named   an UNCONNECTED socket, sendmsg_x naming the peer in each message    (the call the client wants)
//   plain   an UNCONNECTED socket, sendmsg with MSG_DONTWAIT naming the peer      (what a connected socket is sent with today)
//   control a CONNECTED socket, sendmsg_x                                           (xnu uipc_syscalls.c sendmsg_x -> sendit_x -> mbuf_allocpacket(MBUF_WAITOK))
//
// The filler grows by one connection at a time and stops at the first of: <ceiling_mb> of network memory in use (netstat -m's
// mbufs, 2 KB, 4 KB and 16 KB clusters in use), HALF of the pool (kern.ipc.nmbclusters x 2 KB) whatever the ceiling says, or the time
// running out. Closing the filler's sockets gives the memory back, which also lets a sleeping call return. Result: one line of JSON.
//
// What the source says (apple-oss-distributions/xnu, tag xnu-12377.121.6):
//   bsd/kern/uipc_syscalls.c   sendmsg_x: the batch path sendit_x is taken only for SOCK_DGRAM, sosendallatonce and SS_ISCONNECTED; an
//                              unconnected socket loops sendit() per message, which is the ordinary sosend.
//   bsd/kern/uipc_syscalls.c   sendit_x -> mbuf_packet_from_uio -> mbuf_allocpacket(MBUF_WAITOK) (bsd/kern/kpi_mbuf.c): the allocation
//                              of a connected batch waits for memory (m_allocpacket_internal with wantall=1).
//   bsd/kern/uipc_socket.c     sosend allocates with m_getpackets_internal(wantall=0): "if (!wantall || MCR_NOSLEEP) mcflags |= MCR_TRYHARD"
//                              (bsd/kern/uipc_mbuf_mcache.c), a try-hard allocation that does not block.
// What it measured here (kern.ipc.nmbclusters 262144, filler stopped at 200 MB of the 512 MB pool): the connected control slept 5.05-5.10 s
// in every run; the unconnected named batch and the unconnected plain send stayed under 45 ms. Under that pressure the kernel also
// defuncts a datagram socket now and then (EPIPE, SO_ERROR EBADF; xnu sodefunct): the probe opens a new socket and goes on, and
// ENOBUFS itself was not seen in any run.
#include <arpa/inet.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <pthread.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/resource.h>
#include <sys/sysctl.h>
#include <sys/uio.h>
#include <time.h>
#include <unistd.h>

struct msghdr_x {
    void *msg_name;
    socklen_t msg_namelen;
    struct iovec *msg_iov;
    int msg_iovlen;
    void *msg_control;
    socklen_t msg_controllen;
    int msg_flags;
    size_t msg_datalen;
};
typedef ssize_t (*sendmsg_x_fn)(int, const struct msghdr_x *, unsigned int, int);
static sendmsg_x_fn sendmsg_x_call;

static double now(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1e3 + t.tv_nsec / 1e6; // milliseconds
}

static atomic_int stop;
static atomic_int released; // the filler has let go of its memory

// netstat -m, read the way netmem.sh reads it: KB in use, and the count of requests denied so far.
static long in_use_kb(long *denied) {
    FILE *p = popen("netstat -m", "r");
    if (!p) return -1;
    char line[256];
    long kb = 0, d = 0, a, b;
    while (fgets(line, sizeof line, p)) {
        if (sscanf(line, "%ld/%ld mbufs in use", &a, &b) == 2) kb += a / 2;
        else if (strstr(line, "2KB clusters in use") && sscanf(line, "%ld/%ld", &a, &b) == 2) kb += a * 2;
        else if (strstr(line, "4KB clusters in use") && sscanf(line, "%ld/%ld", &a, &b) == 2) kb += a * 4;
        else if (strstr(line, "16KB clusters in use") && sscanf(line, "%ld/%ld", &a, &b) == 2) kb += a * 16;
        else if (strstr(line, "requests for memory denied") && sscanf(line, "%ld", &a) == 1) d = a;
    }
    pclose(p);
    if (denied) *denied = d;
    return kb;
}

static int udp_socket(struct sockaddr_in *sink, int connect_it) {
    int fd = socket(AF_INET, SOCK_DGRAM, 0);
    int flags = fcntl(fd, F_GETFL);
    fcntl(fd, F_SETFL, flags | O_NONBLOCK);
    struct sockaddr_in any = {.sin_family = AF_INET, .sin_addr.s_addr = htonl(INADDR_LOOPBACK)};
    bind(fd, (struct sockaddr *)&any, sizeof any);
    if (connect_it) connect(fd, (struct sockaddr *)sink, sizeof *sink);
    return fd;
}

struct sender {
    const char *name;
    int kind; // 0 named sendmsg_x, 1 plain sendmsg DONTWAIT, 2 connected sendmsg_x
    int fd;
    struct sockaddr_in to;
    int size;
    long calls, ok, nobufs, other, slow;
    long other_after_release, ok_after_release, reopened;
    int last_other; // the errno of the last call that failed with something but ENOBUFS
    double worst;
    pthread_t thread;
};

static void *send_loop(void *arg) {
    struct sender *s = arg;
    char *payload = calloc(1, 9216);
    struct iovec iov = {payload, (size_t)s->size};
    while (!atomic_load(&stop)) {
        double t0 = now();
        ssize_t r;
        if (s->kind == 0 || s->kind == 2) {
            struct msghdr_x m;
            memset(&m, 0, sizeof m);
            m.msg_iov = &iov;
            m.msg_iovlen = 1;
            if (s->kind == 0) {
                m.msg_name = &s->to;
                m.msg_namelen = sizeof s->to;
            }
            r = sendmsg_x_call(s->fd, &m, 1, 0);
        } else {
            struct msghdr m;
            memset(&m, 0, sizeof m);
            m.msg_name = &s->to;
            m.msg_namelen = sizeof s->to;
            m.msg_iov = &iov;
            m.msg_iovlen = 1;
            r = sendmsg(s->fd, &m, MSG_DONTWAIT);
        }
        int err = errno;
        double took = now() - t0;
        s->calls++;
        int after = atomic_load(&released);
        if (r > 0) { s->ok++; s->ok_after_release += after; }
        else if (err == ENOBUFS) s->nobufs++;
        else { s->other++; s->last_other = err; s->other_after_release += after; }
        if (took > 20.0) s->slow++;
        if (took > s->worst) s->worst = took;
        if (r < 0 && (err == EPIPE || err == EBADF) && !atomic_load(&released)) {
            // The kernel defuncts a socket under this pressure (SOF_DEFUNCT: EPIPE, SO_ERROR EBADF): take a new one and go on.
            close(s->fd);
            s->fd = udp_socket(&s->to, s->kind == 2);
            s->reopened++;
        }
        struct timespec nap = {0, 3 * 1000 * 1000};
        nanosleep(&nap, NULL);
    }
    free(payload);
    return NULL;
}

int main(int argc, char **argv) {
    long ceiling_kb = (argc > 1 ? atol(argv[1]) : 100) * 1024;
    double seconds = argc > 2 ? atof(argv[2]) : 20;
    struct rlimit nofile = {4096, 4096}; // two descriptors per filler connection
    setrlimit(RLIMIT_NOFILE, &nofile);
    signal(SIGPIPE, SIG_IGN);
    sendmsg_x_call = (sendmsg_x_fn)dlsym(RTLD_DEFAULT, "sendmsg_x");
    if (!sendmsg_x_call) { fprintf(stderr, "no sendmsg_x\n"); return 2; }
    int pool_clusters = 0;
    size_t len = sizeof pool_clusters;
    sysctlbyname("kern.ipc.nmbclusters", &pool_clusters, &len, NULL, 0);
    long half_pool_kb = (long)pool_clusters * 2 / 2;
    if (ceiling_kb > half_pool_kb) ceiling_kb = half_pool_kb;

    // The sink every sender sends to, never read: its receive buffer fills and later datagrams are dropped there.
    int sink = socket(AF_INET, SOCK_DGRAM, 0);
    struct sockaddr_in at = {.sin_family = AF_INET, .sin_addr.s_addr = htonl(INADDR_LOOPBACK)};
    bind(sink, (struct sockaddr *)&at, sizeof at);
    socklen_t al = sizeof at;
    getsockname(sink, (struct sockaddr *)&at, &al);

    struct sender senders[3] = {{.name = "named_sendmsg_x", .kind = 0}, {.name = "plain_dontwait", .kind = 1}, {.name = "connected_sendmsg_x", .kind = 2}};
    for (int i = 0; i < 3; i++) {
        senders[i].to = at;
        senders[i].size = 1200;
        senders[i].fd = udp_socket(&at, senders[i].kind == 2);
    }

    // The filler: a listener, and connections that never read.
    int lst = socket(AF_INET, SOCK_STREAM, 0);
    int big = 4 << 20; // a receiver that never reads holds this much, and so does the sender's queue behind it
    setsockopt(lst, SOL_SOCKET, SO_RCVBUF, &big, sizeof big);
    struct sockaddr_in la = {.sin_family = AF_INET, .sin_addr.s_addr = htonl(INADDR_LOOPBACK)};
    bind(lst, (struct sockaddr *)&la, sizeof la);
    listen(lst, 128);
    al = sizeof la;
    getsockname(lst, (struct sockaddr *)&la, &al);
    int cs[512], as[512], n = 0;
    char *chunk = calloc(1, 1 << 16);

    long denied0 = 0, denied = 0;
    long base_kb = in_use_kb(&denied0), peak_kb = base_kb;
    for (int i = 0; i < 3; i++) pthread_create(&senders[i].thread, NULL, send_loop, &senders[i]);

    double start = now();
    const char *why = "time";
    while (now() - start < seconds * 1000) {
        if (n < 512) { // one more connection, whose receiver will not read
            cs[n] = socket(AF_INET, SOCK_STREAM, 0);
            setsockopt(cs[n], SOL_SOCKET, SO_SNDBUF, &big, sizeof big);
            setsockopt(cs[n], SOL_SOCKET, SO_RCVBUF, &big, sizeof big);
            connect(cs[n], (struct sockaddr *)&la, sizeof la);
            as[n] = accept(lst, NULL, NULL);
            fcntl(cs[n], F_SETFL, fcntl(cs[n], F_GETFL) | O_NONBLOCK);
            n++;
        }
        for (int k = 0; k < n; k++) // fill every sender until the kernel says wait
            for (int w = 0; w < 64 && write(cs[k], chunk, 1 << 16) > 0; w++) {}
        long kb = in_use_kb(&denied);
        if (getenv("PROBE_TRACE")) fprintf(stderr, "t=%.1fs connections=%d in_use_kb=%ld denied=%ld\n", (now() - start) / 1e3, n, kb, denied - denied0);
        if (kb > peak_kb) peak_kb = kb;
        if (kb >= ceiling_kb) { why = "ceiling"; break; }
        struct timespec nap = {0, 50 * 1000 * 1000};
        nanosleep(&nap, NULL);
    }
    // Hold the pressure a moment at the top, then let go: closing gives the memory back and releases any call asleep in the kernel.
    if (why[0] == 'c') { struct timespec hold = {2, 0}; nanosleep(&hold, NULL); }
    long end_kb = in_use_kb(&denied);
    if (end_kb > peak_kb) peak_kb = end_kb;
    for (int k = 0; k < n; k++) { close(cs[k]); close(as[k]); }
    atomic_store(&released, 1);
    { struct timespec settle = {1, 0}; nanosleep(&settle, NULL); }
    {
        // A fresh socket after the release: is the failure the process's, or those sockets'?
        int fresh = udp_socket(&at, 0);
        char one[1200] = {0};
        ssize_t fr = sendto(fresh, one, sizeof one, 0, (struct sockaddr *)&at, sizeof at);
        fprintf(stderr, "fresh socket after release: sendto=%zd errno=%d fd=%d\n", fr, fr < 0 ? errno : 0, fresh);
        int se = 0; socklen_t sl = sizeof se; getsockopt(senders[0].fd, SOL_SOCKET, SO_ERROR, &se, &sl);
        fprintf(stderr, "named sender fd=%d SO_ERROR=%d\n", senders[0].fd, se);
    }
    atomic_store(&stop, 1);
    for (int i = 0; i < 3; i++) pthread_join(senders[i].thread, NULL);
    in_use_kb(&denied);

    printf("{\"connections\":%d,\"stopped_by\":\"%s\",\"base_kb\":%ld,\"peak_kb\":%ld,\"ceiling_kb\":%ld,\"pool_kb\":%ld,\"denied_delta\":%ld,\"senders\":[", n, why,
           base_kb, peak_kb, ceiling_kb, (long)pool_clusters * 2, denied - denied0);
    for (int i = 0; i < 3; i++) {
        struct sender *s = &senders[i];
        printf("%s{\"name\":\"%s\",\"calls\":%ld,\"ok\":%ld,\"enobufs\":%ld,\"other_errors\":%ld,\"other_errno\":%d,\"reopened_after_epipe\":%ld,\"ok_after_release\":%ld,\"errors_after_release\":%ld,\"calls_over_20ms\":%ld,\"worst_ms\":%.2f}", i ? "," : "", s->name, s->calls,
               s->ok, s->nobufs, s->other, s->last_other, s->reopened, s->ok_after_release, s->other_after_release, s->slow, s->worst);
    }
    printf("]}\n");
    return 0;
}
