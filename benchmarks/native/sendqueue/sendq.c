// Prototype: how many bytes one TCP connection may have waiting UNSENT in the kernel. No library code.
//
//   sendq send <port> <conns> <secs> <mode> [n] [lagus]   listens, accepts <conns>, streams to all from ONE event-loop thread
//   sendq recv <host> <port> <conns> <chunk> <everyms> [warm]  connects, each connection reads <chunk> bytes every <everyms> ms
//                                                         (chunk 0: as fast as it can), until the sender closes;
//                                                         the first <warm> seconds it reads as fast as it can
//   sendq cost <mode> [n] [size]                          loopback: ns per small write, and per query
//
// Modes: today            write until the kernel is full, then wait for writability
//        sndbuf <n>       SO_SNDBUF n, else as today (the fixed cap the owner rejected)
//        lowat <n>        TCP_NOTSENT_LOWAT n, else as today
//        fixed <n>        unsent limit n, never moves
//        window <n>       unsent limit = what the path takes now (min(cwnd, peer window)), at least n
//        double <n>       unsent limit starts at n, doubles when a waiting connection is found run dry, halves when slack
//        adapt <n>        unsent limit = 2 x (bytes/s this connection moved) x (time nobody was there to refill it), at least n
// lagus: the loop sleeps this long each turn before it serves anyone (a busy loop's reaction time).
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netdb.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>
#ifdef __APPLE__
#include <sys/event.h>
#else
#include <linux/sockios.h>
#include <sys/epoll.h>
#endif

#define CHUNK 65536
#define TURN 16               // writes one connection makes before the others get a turn (the library's CALLER_GATHERS)
#define CEILING (4 << 20)
#define CALM 8                // waits in a row that ended with slack before the limit halves

static double now(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec + t.tv_nsec / 1e9; }
static double cpu(void) {
  struct rusage u; getrusage(RUSAGE_SELF, &u);
  return u.ru_utime.tv_sec + u.ru_stime.tv_sec + (u.ru_utime.tv_usec + u.ru_stime.tv_usec) / 1e6;
}

enum mode { TODAY, SNDBUF, LOWAT, FIXED, WINDOW, DOUBLE, ADAPT };
enum parked { NONE, KERNEL_FULL, LIMIT };   // what a parked connection waits for

struct conn {
  int fd;
  enum parked wait;
  int ready;            // in this turn's ready list
  long limit;           // unsent bytes allowed
  long room;            // Darwin: bytes that may be handed over without asking the kernel again
  int calm;
  long sent;
  double parked, away;  // adapt: when it last began to wait; since when the kernel may have had room with nobody there
  long moved;           // adapt: bytes the kernel took since [parked]
};

struct facts { long queued, unsent, path; };   // in the send buffer; of them never sent; min(cwnd, peer window)

static enum mode mode; static long n0; static int lag;
static double turn_began, turn_before;   // this loop turn's start; how long before it the loop was busy and could not see an event
static long q_writes, q_bytes, q_queries, q_waits, q_lowats, q_grew, q_shrank;

static void facts(int fd, struct facts *f) {
#ifdef __APPLE__
  struct tcp_connection_info i; socklen_t l = sizeof i;
  if (getsockopt(fd, IPPROTO_TCP, TCP_CONNECTION_INFO, &i, &l) < 0) { f->queued = f->unsent = f->path = 0; return; }
  f->queued = i.tcpi_snd_sbbytes;
  f->path = i.tcpi_snd_cwnd < i.tcpi_snd_wnd ? i.tcpi_snd_cwnd : i.tcpi_snd_wnd;
  f->unsent = f->queued > f->path ? f->queued - f->path : 0;
#else
  int v = 0; ioctl(fd, SIOCOUTQ, &v); f->queued = v; v = 0; ioctl(fd, SIOCOUTQNSD, &v); f->unsent = v;
  f->path = 0;
  if (mode == WINDOW) {
    struct tcp_info i; memset(&i, 0, sizeof i); socklen_t l = sizeof i; getsockopt(fd, IPPROTO_TCP, TCP_INFO, &i, &l);
    f->path = (long)i.tcpi_snd_cwnd * i.tcpi_snd_mss;
  }
#endif
}

static void mark(struct conn *c) {   // tell the kernel when to wake us: at half the limit, so a wake has room to fill
#ifdef __APPLE__
  int v = (int)(c->limit / 2);
#else
  int v = (int)c->limit;             // Linux wakes at half the value itself, and stops the write at it
#endif
  setsockopt(c->fd, IPPROTO_TCP, TCP_NOTSENT_LOWAT, &v, sizeof v); q_lowats++;
}

static void setup(struct conn *c) {
  int on = 1; setsockopt(c->fd, IPPROTO_TCP, TCP_NODELAY, &on, sizeof on);
#ifdef SO_NOSIGPIPE
  setsockopt(c->fd, SOL_SOCKET, SO_NOSIGPIPE, &on, sizeof on);
#endif
  int v = (int)n0;
  if (mode == SNDBUF) setsockopt(c->fd, SOL_SOCKET, SO_SNDBUF, &v, sizeof v);
  if (mode == LOWAT) setsockopt(c->fd, IPPROTO_TCP, TCP_NOTSENT_LOWAT, &v, sizeof v);
  c->limit = n0; c->room = n0; c->wait = NONE; c->calm = 0; c->parked = c->away = 0; c->moved = 0;
  if (mode >= FIXED) mark(c);
  fcntl(c->fd, F_SETFL, fcntl(c->fd, F_GETFL) | O_NONBLOCK);
}

static void set_limit(struct conn *c, long to) { if (to != c->limit) { c->limit = to; mark(c); } }

// A connection begins to wait. Over the cycle since it last did, [moved] bytes left at the path's speed, and for [away] of it nobody was
// there to refill: the kernel must hold what leaves in that time when it wakes us, and it wakes us at half the limit. Grows at once, gives
// back an eighth at a time.
static void park(struct conn *c, enum parked why) {
  c->wait = why; q_waits++;
  if (mode != ADAPT) return;
  double t = now();
  if (c->parked > 0 && c->away > 0 && t > c->parked) {
    double cycle = t - c->parked, away = t - c->away; if (away > cycle) away = cycle;
    long need = (long)(2.0 * c->moved * (away / cycle)), gentle = c->limit - c->limit / 8;
    if (need < gentle) need = gentle;
    if (need < n0) need = n0;
    if (need > CEILING) need = CEILING;
    if (need > c->limit) q_grew++; else if (need < c->limit) q_shrank++;
    set_limit(c, need);
  }
  c->parked = t; c->away = 0; c->moved = 0;
}

// The waiting connection was woken (or the window rule looks again): learn from how full the queue still was.
static void woken(struct conn *c) {
  if (mode == ADAPT) {
    if (c->wait == LIMIT) c->room = c->limit / 2;   // the kernel woke us at half: the other half is free, no need to ask
    c->away = turn_began - turn_before; c->wait = NONE; return;
  }
  if (mode < FIXED || c->wait != LIMIT) { c->wait = NONE; return; }
  c->wait = NONE;
  struct facts f; facts(c->fd, &f); q_queries++;
  if (mode == FIXED) { } else if (mode == WINDOW) { long w = f.path > n0 ? f.path : n0; if (w > CEILING) w = CEILING; if (w > c->limit * 5 / 4 || w < c->limit * 3 / 4) set_limit(c, w); }
  else if (f.unsent == 0) { c->calm = 0; if (c->limit < CEILING) { set_limit(c, c->limit * 2); q_grew++; } }
  else if (f.unsent >= c->limit / 4) { if (++c->calm >= CALM && c->limit > n0) { c->calm = 0; set_limit(c, c->limit / 2); q_shrank++; } }
  else c->calm = 0;
#ifdef __APPLE__
  // The kernel just said at most half is left, so at least the other half is free whatever the estimate says: no spin.
  c->room = c->limit - f.unsent > c->limit / 2 ? c->limit - f.unsent : c->limit / 2;
#endif
}

// How many of [want] bytes may go to the kernel now. No system call while the room lasts.
static long may(struct conn *c, long want) {
#ifdef __APPLE__
  if (mode < FIXED) return want;
  if (c->room <= 0) {
    struct facts f; facts(c->fd, &f); q_queries++;
    c->room = c->limit - f.unsent;
    if (c->room <= c->limit / 2) return 0;   // the very line the kernel wakes at, so a wait is never answered at once
  }
  return c->room < want ? c->room : want;
#else
  (void)c; return want;                      // the kernel stops the write itself
#endif
}

static char buf[CHUNK];

// The kernel took less than offered. Linux stops a write at the limit itself, so there it is the limit that was met.
static enum parked full(void) {
#ifdef __APPLE__
  return KERNEL_FULL;
#else
  return mode >= FIXED ? LIMIT : KERNEL_FULL;
#endif
}

// One turn: true when it still may write (gives way to the others), false when it parked or ended.
static int turn(struct conn *c) {
  for (int i = 0; i < TURN; i++) {
    long k = may(c, CHUNK);
    if (k <= 0) { park(c, LIMIT); return 0; }
    ssize_t w = write(c->fd, buf, k); q_writes++;
    if (w < 0) { if (errno == EAGAIN) { park(c, full()); return 0; } close(c->fd); c->fd = -1; return 0; }
    c->sent += w; c->moved += w; c->room -= w; q_bytes += w;
    if (w < k) { park(c, full()); return 0; }
  }
  return 1;
}

static void arm(int q, struct conn *c, int first) {
#ifdef __APPLE__
  struct kevent e; EV_SET(&e, c->fd, EVFILT_WRITE, EV_ADD | EV_ONESHOT, 0, 0, c); kevent(q, &e, 1, 0, 0, 0); (void)first;
#else
  struct epoll_event e = {.events = EPOLLOUT | EPOLLONESHOT, .data.ptr = c}; epoll_ctl(q, first ? EPOLL_CTL_ADD : EPOLL_CTL_MOD, c->fd, &e);
#endif
}

static int cmpl(const void *a, const void *b) { long x = *(long *)a, y = *(long *)b; return x < y ? -1 : x > y; }

static int run_send(int port, int conns, double secs) {
  int ls = socket(AF_INET6, SOCK_STREAM, 0), on = 1, off = 0;
  setsockopt(ls, SOL_SOCKET, SO_REUSEADDR, &on, sizeof on); setsockopt(ls, IPPROTO_IPV6, IPV6_V6ONLY, &off, sizeof off);
  struct sockaddr_in6 a = {.sin6_family = AF_INET6, .sin6_addr = in6addr_any, .sin6_port = htons(port)};
  if (bind(ls, (void *)&a, sizeof a) < 0) { perror("bind"); return 1; }
  listen(ls, 256);
  struct conn *cs = calloc(conns, sizeof *cs), **run = malloc(conns * sizeof *run);
  alarm(60);                                         // never outlive a receiver that did not come
  for (int i = 0; i < conns; i++) { cs[i].fd = accept(ls, 0, 0); setup(&cs[i]); }
  alarm(0); close(ls);
#ifdef __APPLE__
  int q = kqueue();
#else
  int q = epoll_create1(0);
#endif
  int nrun = 0; for (int i = 0; i < conns; i++) run[nrun++] = &cs[i];
  char *armed = calloc(conns, 1);
  turn_began = now();
  double t0 = now(), c0 = cpu(), next = t0 + 0.25, half = t0 + secs / 2; long at_half = 0; int past = 0;
  long peak_queued = 0, peak_unsent = 0; double sum_q = 0, sum_u = 0; long samples = 0;
  for (;;) {
    double t = now(); if (t - t0 >= secs) break;
    if (!past && t >= half) { past = 1; for (int i = 0; i < conns; i++) at_half += cs[i].sent; }
    if (t >= next) {
      next = t + 0.25; long qd = 0, un = 0; enum mode m = mode;
      for (int i = 0; i < conns; i++) if (cs[i].fd >= 0) { struct facts f; facts(cs[i].fd, &f); qd += f.queued; un += f.unsent; }
      mode = m; if (qd > peak_queued) peak_queued = qd; if (un > peak_unsent) peak_unsent = un; sum_q += qd; sum_u += un; samples++;
    }
    int k; double asleep = now(), busy = asleep - turn_began;
#ifdef __APPLE__
    struct kevent ev[64]; struct timespec w = {0, nrun ? 0 : 50000000}; k = kevent(q, 0, 0, ev, 64, &w);
#else
    struct epoll_event ev[64]; k = epoll_wait(q, ev, 64, nrun ? 0 : 50);
#endif
    turn_began = now(); turn_before = turn_began - asleep > busy ? 0 : busy;   // it slept longer than it was busy: the event found it waiting
    if (lag) { struct timespec l = {0, lag * 1000L}; nanosleep(&l, 0); }
    for (int i = 0; i < k; i++) {
#ifdef __APPLE__
      struct conn *c = ev[i].udata;
#else
      struct conn *c = ev[i].data.ptr;
#endif
      woken(c); run[nrun++] = c;
    }
    int keep = 0;
    for (int i = 0; i < nrun; i++) {
      struct conn *c = run[i];
      if (turn(c)) run[keep++] = c; else if (c->fd >= 0) { int id = (int)(c - cs); arm(q, c, !armed[id]); armed[id] = 1; }
    }
    nrun = keep;
  }
  double dt = now() - t0, used = cpu() - c0; long all = 0; long *l = malloc(conns * sizeof *l);
  for (int i = 0; i < conns; i++) { all += cs[i].sent; l[i] = cs[i].limit; }
  qsort(l, conns, sizeof *l, cmpl);
  printf("{\"mode\":\"%s\",\"n\":%ld,\"lag\":%d,\"conns\":%d,\"mbps\":%.2f,\"mbps2\":%.2f,\"cpu_s_per_gb\":%.3f,\"peak_queued_kb\":%ld,\"peak_unsent_kb\":%ld,"
         "\"mean_queued_kb\":%.0f,\"mean_unsent_kb\":%.0f,\"writes\":%ld,\"queries\":%ld,\"waits\":%ld,\"lowats\":%ld,\"grew\":%ld,\"shrank\":%ld,\"limit_kb\":[%ld,%ld,%ld]}\n",
         (char *[]){"today", "sndbuf", "lowat", "fixed", "window", "double", "adapt"}[mode], n0, lag, conns, all * 8 / 1e6 / dt, (all - at_half) * 8 / 1e6 / (dt / 2),
         used / (all / 1e9), peak_queued / 1024, peak_unsent / 1024, sum_q / samples / 1024, sum_u / samples / 1024, q_writes, q_queries, q_waits, q_lowats, q_grew,
         q_shrank, l[0] / 1024, l[conns / 2] / 1024, l[conns - 1] / 1024);
  fflush(stdout);
  // Reset, not FIN: what a slow reader still owes must leave the kernel at once.
  struct linger lg = {1, 0}; for (int i = 0; i < conns; i++) if (cs[i].fd >= 0) { setsockopt(cs[i].fd, SOL_SOCKET, SO_LINGER, &lg, sizeof lg); close(cs[i].fd); }
  return 0;
}

static int dial(const char *host, int port) {
  char p[16]; snprintf(p, sizeof p, "%d", port);
  struct addrinfo h = {.ai_socktype = SOCK_STREAM}, *r; if (getaddrinfo(host, p, &h, &r)) return -1;
  int s = socket(r->ai_family, SOCK_STREAM, 0); if (connect(s, r->ai_addr, r->ai_addrlen) < 0) { close(s); s = -1; } freeaddrinfo(r); return s;
}

struct reader { int fd; long got; };
static long r_chunk; static int r_every; static double r_warm;
static void *reader(void *v) {
  struct reader *r = v; static __thread char b[1 << 18]; double began = now();
  for (;;) {
    if (r_chunk == 0 || now() - began < r_warm) { ssize_t k = read(r->fd, b, sizeof b); if (k <= 0) break; r->got += k; continue; }
    struct pollfd gone = {r->fd, 0, 0}; if (poll(&gone, 1, 0) > 0) break;   // reset by the sender: do not drain what is left
    double t = now(); long left = r_chunk; int dead = 0;
    while (left > 0) {
      ssize_t k = recv(r->fd, b, left < (long)sizeof b ? left : (long)sizeof b, MSG_DONTWAIT);
      if (k > 0) { r->got += k; left -= k; } else if (k == 0 || (errno != EAGAIN && errno != EINTR)) { dead = 1; break; } else break;
    }
    if (dead) break;
    double rest = r_every / 1e3 - (now() - t); if (rest > 0) usleep((useconds_t)(rest * 1e6));
  }
  close(r->fd); return 0;
}
static int run_recv(const char *host, int port, int conns) {
  pthread_t *t = malloc(conns * sizeof *t); struct reader *r = calloc(conns, sizeof *r); long all = 0;
  for (int i = 0; i < conns; i++) {
    for (int tries = 0; (r[i].fd = dial(host, port)) < 0 && tries < 50; tries++) usleep(100000);
    if (r[i].fd < 0) { perror("connect"); return 1; }
  }
  for (int i = 0; i < conns; i++) pthread_create(&t[i], 0, reader, &r[i]);
  for (int i = 0; i < conns; i++) { pthread_join(t[i], 0); all += r[i].got; }
  fprintf(stderr, "recv %.1f MB\n", all / 1e6); return 0;
}

static void *drain(void *v) { int fd = *(int *)v; static char b[1 << 18]; while (read(fd, b, sizeof b) > 0) {} return 0; }
static int run_cost(long size) {
  int ls = socket(AF_INET6, SOCK_STREAM, 0); struct sockaddr_in6 a = {.sin6_family = AF_INET6, .sin6_addr = in6addr_loopback}; socklen_t l = sizeof a;
  bind(ls, (void *)&a, sizeof a); listen(ls, 1); getsockname(ls, (void *)&a, &l);
  int p = socket(AF_INET6, SOCK_STREAM, 0); connect(p, (void *)&a, sizeof a);
  struct conn c = {.fd = accept(ls, 0, 0)}; setup(&c); pthread_t t; pthread_create(&t, 0, drain, &p);
#ifdef __APPLE__
  int q = kqueue();
#else
  int q = epoll_create1(0);
#endif
  long m = 400000; int armed = 0; double best = 1e9;
  for (int r = 0; r < 5; r++) {
    q_queries = q_waits = 0; double t0 = now();
    for (long i = 0; i < m; i++) {
      long left = size;
      while (left > 0) {
        long k = may(&c, left); ssize_t w = k > 0 ? write(c.fd, buf, k) : -1;
        if (w > 0) { c.room -= w; c.moved += w; left -= w; continue; }
        turn_began = now(); park(&c, k > 0 ? KERNEL_FULL : LIMIT); arm(q, &c, !armed); armed = 1;
#ifdef __APPLE__
        struct kevent e; kevent(q, 0, 0, &e, 1, 0);
#else
        struct epoll_event e; epoll_wait(q, &e, 1, -1);
#endif
        turn_began = now(); woken(&c);
      }
    }
    double ns = (now() - t0) * 1e9 / m; if (ns < best) best = ns;
  }
  struct facts f; double t0 = now(); for (int i = 0; i < 1000000; i++) facts(c.fd, &f); double qn = (now() - t0) * 1e3;
  t0 = now(); for (int i = 0; i < 1000000; i++) mark(&c); double ln = (now() - t0) * 1e3;
  printf("{\"cost\":%d,\"size\":%ld,\"ns_per_write\":%.0f,\"queries_per_1000\":%.2f,\"waits_per_1000\":%.2f,\"query_ns\":%.0f,\"set_lowat_ns\":%.0f,\"limit_kb\":%ld}\n", mode,
         size, best, q_queries * 1000.0 / m, q_waits * 1000.0 / m, qn, ln, c.limit / 1024);
  return 0;
}

static enum mode parse(const char *s) {
  const char *m[] = {"today", "sndbuf", "lowat", "fixed", "window", "double", "adapt"};
  for (int i = 0; i < 7; i++) if (!strcmp(s, m[i])) return i;
  fprintf(stderr, "unknown mode %s\n", s); exit(2);
}

int main(int c, char **v) {
  signal(SIGPIPE, SIG_IGN);
  if (c >= 6 && !strcmp(v[1], "send")) { mode = parse(v[5]); n0 = c > 6 ? atol(v[6]) : 131072; lag = c > 7 ? atoi(v[7]) : 0; return run_send(atoi(v[2]), atoi(v[3]), atof(v[4])); }
  if (c >= 7 && !strcmp(v[1], "recv")) { r_warm = c > 7 ? atof(v[7]) : 0; r_chunk = atol(v[5]); r_every = atoi(v[6]); return run_recv(v[2], atoi(v[3]), atoi(v[4])); }
  if (c >= 3 && !strcmp(v[1], "cost")) { mode = parse(v[2]); n0 = c > 3 ? atol(v[3]) : 131072; return run_cost(c > 4 ? atol(v[4]) : 64); }
  fprintf(stderr, "see the header\n"); return 2;
}
