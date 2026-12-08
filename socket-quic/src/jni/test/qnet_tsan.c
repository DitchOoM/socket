/*
 * qnet under ThreadSanitizer: the threads that really share qnet's state, driven the way the loops drive them.
 *
 *   cc -fsanitize=thread -O1 -g -o /tmp/qnet_tsan qnet_tsan.c -lpthread && /tmp/qnet_tsan          (clean: exit 0, no report)
 *   /tmp/qnet_tsan --control                                         (must report a race: the lane's own red test)
 * scripts/tsan-native.sh builds, runs both and checks that the control is reported and the clean run is not.
 *
 * What it models (the rules the JVM/Native loops keep, see qnet.h):
 *   - one thread waits on a poller (qn_poller_wait / qn_poller_ready_at); any other thread may add, modify, remove and
 *     wake it; the poller is closed only after the waiter has stopped;
 *   - one thread reads a UDP socket (qn_udp_recv / qn_udp_recv_coalesced, which read and write that socket's scratch
 *     with plain accesses); any thread may open sockets, enable GRO, close other sockets, read qn_udp_recv_syscalls;
 *   - a socket is closed only after its reader has stopped.
 * What it does not model: the JVM (its synchronisation and JIT code are invisible to TSan), quiche, BoringSSL.
 * The control breaks the first rule: two waiters on one poller.
 */
#define QN_SELFTEST 1
#include "../qnet.c"

#include <arpa/inet.h>
#include <pthread.h>
#include <stdio.h>
#include <string.h>

#define ROUNDS 2000
#define SENDERS 2

static volatile int stop; /* a plain flag is itself a race: every read/write goes through these two */
static int stopped(void) { return __atomic_load_n(&stop, __ATOMIC_ACQUIRE); }
static void stop_now(void) { __atomic_store_n(&stop, 1, __ATOMIC_RELEASE); }

static int udp_socket(struct sockaddr_in *at) {
    int fd = socket(AF_INET, SOCK_DGRAM, 0);
    memset(at, 0, sizeof *at);
    at->sin_family = AF_INET;
    at->sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    if (fd < 0 || bind(fd, (struct sockaddr *)at, sizeof *at) < 0) return -1;
    socklen_t len = sizeof *at;
    getsockname(fd, (struct sockaddr *)at, &len);
    fcntl(fd, F_SETFL, O_NONBLOCK);
    return fd;
}

/* ---- poller: one waiter, other threads add / modify / remove / wake ---------------------------------------------- */

static int64_t poller;

static void *poller_waiter(void *arg) {
    (void)arg;
    while (!stopped()) {
        int32_t r = qn_poller_wait(poller, QN_WAIT_TIMED, 2000000LL);
        for (int i = 0; i < (r >> 1); i++) (void)qn_poller_ready_at(poller, i);
    }
    return NULL;
}

static void *poller_mutator(void *arg) {
    int base = (int)(intptr_t)arg;
    struct sockaddr_in at;
    int fd = udp_socket(&at);
    for (int i = 0; i < ROUNDS; i++) {
        qn_poller_add(poller, fd, base + 1);
        qn_poller_modify(poller, fd, base + 1, i & 1);
        qn_poller_wake(poller);
        qn_poller_remove(poller, fd);
    }
    qn_close(fd);
    return NULL;
}

static void poller_scenario(void) {
    poller = qn_poller_open(64);
    pthread_t waiter, mutators[3];
    pthread_create(&waiter, NULL, poller_waiter, NULL);
    for (int i = 0; i < 3; i++) pthread_create(&mutators[i], NULL, poller_mutator, (void *)(intptr_t)(i * 10));
    for (int i = 0; i < 3; i++) pthread_join(mutators[i], NULL);
    stop_now();
    qn_poller_wake(poller);
    pthread_join(waiter, NULL);
    qn_poller_close(poller);
}

/* ---- UDP: one reader per socket; senders, a counter reader, and socket opens/closes on other threads -------------- */

static int reader_fd;
static struct sockaddr_in reader_at;

static void *udp_reader(void *arg) {
    (void)arg;
    static uint8_t records[64 * QN_RECV_RECORD];
    static uint8_t slots[64 * 2048];
    (void)slots;
    while (!stopped()) {
#if QN_EPOLL
        qn_udp_recv_coalesced(reader_fd, (int64_t)(uintptr_t)records, 64, 2048);
#else
        qn_udp_recv(reader_fd, QN_IO_ONE, (int64_t)(uintptr_t)records, 1, 2048);
#endif
        (void)qn_udp_recv_syscalls();
    }
    return NULL;
}

static void *udp_sender(void *arg) {
    (void)arg;
    int fd = socket(AF_INET, SOCK_DGRAM, 0);
    char payload[1200];
    memset(payload, 'x', sizeof payload);
    for (int i = 0; i < ROUNDS; i++) sendto(fd, payload, sizeof payload, 0, (struct sockaddr *)&reader_at, sizeof reader_at);
    close(fd);
    return NULL;
}

/* Other sockets come and go (each takes and gives back its own scratch slot) while the reader reads its own. */
static void *udp_churn(void *arg) {
    (void)arg;
    for (int i = 0; i < ROUNDS / 4; i++) {
        struct sockaddr_in at;
        int fd = udp_socket(&at);
        (void)qn_udp_capabilities(fd);
        qn_udp_set_gro(fd);
        (void)qn_udp_gro_scratch(fd);
        (void)qn_udp_recv_syscalls();
        qn_close(fd);
    }
    return NULL;
}

static void udp_scenario(void) {
    reader_fd = udp_socket(&reader_at);
    printf("reader socket: gro scratch %s\n", qn_udp_set_gro(reader_fd) == 1 ? "on (coalesced path driven)" : "off (plain path driven)");
    pthread_t reader, senders[SENDERS], churn[2];
    pthread_create(&reader, NULL, udp_reader, NULL);
    for (int i = 0; i < SENDERS; i++) pthread_create(&senders[i], NULL, udp_sender, NULL);
    for (int i = 0; i < 2; i++) pthread_create(&churn[i], NULL, udp_churn, NULL);
    for (int i = 0; i < SENDERS; i++) pthread_join(senders[i], NULL);
    for (int i = 0; i < 2; i++) pthread_join(churn[i], NULL);
    stop_now();
    pthread_join(reader, NULL);
    qn_close(reader_fd);
}

/* ---- Darwin: the batched-call probe runs once, whoever asks first ------------------------------------------------ */

static void *caps_thread(void *arg) {
    (void)arg;
    struct sockaddr_in at;
    int fd = udp_socket(&at);
    (void)qn_udp_capabilities(fd);
    qn_close(fd);
    return NULL;
}

static void capabilities_scenario(void) {
    pthread_t t[8];
    for (int i = 0; i < 8; i++) pthread_create(&t[i], NULL, caps_thread, NULL);
    for (int i = 0; i < 8; i++) pthread_join(t[i], NULL);
}

/* ---- the control: two waiters on one poller, which the rule above forbids; qn_poller_wait writes p->count ------------ */

static void *control_waiter(void *arg) {
    (void)arg;
    for (int i = 0; i < 200; i++) qn_poller_wait(poller, QN_WAIT_NOW, 0);
    return NULL;
}

static void control_scenario(void) {
    poller = qn_poller_open(8);
    pthread_t a, b;
    pthread_create(&a, NULL, control_waiter, NULL);
    pthread_create(&b, NULL, control_waiter, NULL);
    pthread_join(a, NULL);
    pthread_join(b, NULL);
    qn_poller_close(poller);
}

int main(int argc, char **argv) {
    if (argc > 1 && strcmp(argv[1], "--control") == 0) {
        control_scenario();
        printf("control finished\n");
        return 0;
    }
    poller_scenario();
    udp_scenario();
    capabilities_scenario();
    printf("qnet tsan scenarios finished\n");
    return 0;
}
