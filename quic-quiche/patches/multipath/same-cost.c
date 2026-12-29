// What a packet costs a connection that does not offer multipath, counted in instructions: `same-cost.sh` links this with the static library of
// two trees, one with the patches of this folder and one without, and compares.
//
//   same-cost <bulk|duo|small|dgram> <rounds> <send|receive>
//
// It calls the C functions, as our bindings do. The clock is the caller's, so both libraries send the same packets at the same times. On Linux
// callgrind counts from outside (sending or receiving, as the last argument says). On a Mac the kernel does, for the four steps of
// a round, and this prints instructions a packet and nanoseconds.
#include <assert.h>
#include <arpa/inet.h>
#include <quiche.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/resource.h>
#include <sys/time.h>
#ifdef __APPLE__
#include <libproc.h>
#include <malloc/malloc.h>
#include <unistd.h>
static uint64_t counted(void) {
    struct rusage_info_v4 r;
    assert(proc_pid_rusage(getpid(), RUSAGE_INFO_V4, (rusage_info_t *)&r) == 0);
    return r.ri_instructions;
}
static size_t live(void) {
    malloc_statistics_t s;
    malloc_zone_statistics(NULL, &s);
    return s.size_in_use;
}
#else
#include <malloc.h>
static uint64_t counted(void) { return 0; }
static size_t live(void) { return mallinfo2().uordblks; }
#endif

#define FLIGHT 64
#define WARM 2000
static struct flight {
    uint8_t bytes[FLIGHT][1500];
    ssize_t len[FLIGHT];
    quiche_send_info info[FLIGHT];
    int count;
} flight;

static inline __attribute__((always_inline)) void send_flight(quiche_conn *from, int most) {
    int n = 0;
    while (n < most && (flight.len[n] = quiche_conn_send(from, flight.bytes[n], 1500, &flight.info[n])) > 0) n++;
    flight.count = n;
}

static inline __attribute__((always_inline)) void receive_flight(quiche_conn *to) {
    for (int i = 0; i < flight.count; i++) {
        quiche_recv_info info = {(struct sockaddr *)&flight.info[i].from, flight.info[i].from_len, (struct sockaddr *)&flight.info[i].to,
                                 flight.info[i].to_len};
        quiche_conn_recv(to, flight.bytes[i], flight.len[i], &info);
    }
}

// Callgrind counts only between these, for the step of a round it is asked for, and so sees nothing of the handshake, whose arithmetic is
// never twice as long.
#ifdef __linux__
#include <valgrind/callgrind.h>
#define TOGGLE CALLGRIND_TOGGLE_COLLECT
#else
#define TOGGLE
#endif
static bool count_sending;

static void counted_send(quiche_conn *from, int most) {
    if (count_sending) { TOGGLE; }
    send_flight(from, most);
    if (count_sending) { TOGGLE; }
}

static void counted_receive(quiche_conn *to) {
    if (!count_sending) { TOGGLE; }
    receive_flight(to);
    if (!count_sending) { TOGGLE; }
}

static bool counting;
static quiche_conn *client, *server;
static uint64_t now = 1000000000, spent[4], packets[4], overhead;

static void turn(int most) {
    uint64_t at[5];
    int sent, answers;
    at[0] = counted();
    counting ? counted_send(client, most) : send_flight(client, most), sent = flight.count;
    at[1] = counted();
    counting ? counted_receive(server) : receive_flight(server);
    at[2] = counted();
    counting ? counted_send(server, FLIGHT) : send_flight(server, FLIGHT), answers = flight.count;
    at[3] = counted();
    counting ? counted_receive(client) : receive_flight(client);
    at[4] = counted();
    for (int i = 0; i < 4; i++) {
        uint64_t step = at[i + 1] - at[i];
        spent[i] += step > overhead ? step - overhead : 0;
        packets[i] += i < 2 ? sent : answers;
    }
    now += 2000000;
    quiche_set_virtual_time_nanos(now);
}

static void timers(void) {
    if (quiche_conn_timeout_as_nanos(client) == 0) quiche_conn_on_timeout(client);
    if (quiche_conn_timeout_as_nanos(server) == 0) quiche_conn_on_timeout(server);
}

static double cpu(void) {
    struct rusage u;
    getrusage(RUSAGE_SELF, &u);
    return (u.ru_utime.tv_sec + u.ru_stime.tv_sec) * 1e9 + (u.ru_utime.tv_usec + u.ru_stime.tv_usec) * 1e3;
}

static struct sockaddr_in address(int port) {
    struct sockaddr_in a = {.sin_family = AF_INET, .sin_port = htons(port), .sin_addr.s_addr = htonl(INADDR_LOOPBACK)};
    return a;
}

int main(int argc, char **argv) {
    if (argc != 4) return 2;
    count_sending = !strcmp(argv[3], "send");
    const char *what = argv[1];
    int rounds = atoi(argv[2]), warm = rounds < WARM ? rounds : WARM;
    bool dgram = !strcmp(what, "dgram"), small = !strcmp(what, "small"), duo = !strcmp(what, "duo");
    if (!dgram && !small && !duo && strcmp(what, "bulk")) return 2;
    int most = duo ? 2 : dgram || small ? 1 : FLIGHT;
    size_t size = dgram || small ? 100 : 1 << 18;

    quiche_config *config = quiche_config_new(1);
    if (quiche_config_load_cert_chain_from_pem_file(config, "examples/cert.crt") ||
        quiche_config_load_priv_key_from_pem_file(config, "examples/cert.key"))
        return 3;
    quiche_config_set_application_protos(config, (const uint8_t *)"\1b", 2);
    quiche_config_verify_peer(config, false);
    quiche_config_set_initial_max_data(config, 1 << 24);
    quiche_config_set_initial_max_streams_bidi(config, 100);
    quiche_config_set_initial_max_stream_data_bidi_local(config, 1 << 23);
    quiche_config_set_initial_max_stream_data_bidi_remote(config, 1 << 23);
    quiche_config_set_active_connection_id_limit(config, 4);
    quiche_config_set_max_recv_udp_payload_size(config, 1350);
    quiche_config_set_max_send_udp_payload_size(config, 1350);
    quiche_config_enable_dgram(config, true, 1000, 1000);

    quiche_set_virtual_time_nanos(now);
    struct sockaddr_in a = address(1000), b = address(2000);
    uint8_t one[16], two[16];
    memset(one, 1, 16), memset(two, 2, 16);
    size_t before = live();
    client = quiche_connect("x", one, 16, (struct sockaddr *)&a, sizeof a, (struct sockaddr *)&b, sizeof b, config);
    server = quiche_accept(two, 16, NULL, 0, (struct sockaddr *)&b, sizeof b, (struct sockaddr *)&a, sizeof a, config);
    for (int i = 0; i < 200; i++) turn(FLIGHT), timers();
    if (!quiche_conn_is_established(client) || !quiche_conn_is_established(server)) return 4;
    size_t heap = live() - before;

    overhead = UINT64_MAX;
    for (int i = 0; i < 100; i++) {
        uint64_t from = counted(), to = counted();
        if (to - from < overhead) overhead = to - from;
    }

    static uint8_t data[1 << 18], in[1 << 16];
    bool fin;
    uint64_t code;
    double start = 0;
    for (int round = 0; round < rounds + warm; round++) {
        if (round == warm) memset(spent, 0, sizeof spent), memset(packets, 0, sizeof packets), start = cpu(), counting = true;
        if (dgram)
            quiche_conn_dgram_send(client, data, size);
        else
            quiche_conn_stream_send(client, 4, data, size, false, &code);
        turn(most);
        if (small) {
            quiche_conn_stream_send(server, 4, data, size, false, &code);
            turn(most);
            while (quiche_conn_stream_recv(client, 4, in, sizeof in, &fin, &code) > 0) {}
        }
        if (dgram)
            while (quiche_conn_dgram_recv(server, in, sizeof in) > 0) {}
        else
            while (quiche_conn_stream_recv(server, 4, in, sizeof in, &fin, &code) > 0) {}
        timers();
    }
    double nanos = cpu() - start;
    printf("%s packets %llu %llu send %.1f receive %.1f send-ack %.1f receive-ack %.1f ns %.1f heap %zu\n", what,
           (unsigned long long)packets[0], (unsigned long long)packets[2], (double)spent[0] / packets[0], (double)spent[1] / packets[1],
           (double)spent[2] / packets[2], (double)spent[3] / packets[3], nanos / packets[0], heap);
    return 0;
}
