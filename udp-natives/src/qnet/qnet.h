/*
 * qnet: the native stack's readiness poller and UDP socket calls, in the same native library as quiche.
 *
 * kqueue on Darwin, epoll on Linux and Android. Every function takes and returns integers only: addresses are
 * int64, results are counts or negated QN_E* codes, so the JNI, FFM and Kotlin/Native bindings stay one line each.
 * Errors are mapped here, once, to codes that mean the same on every platform (errno numbers do not).
 *
 * Address records use the core's PathKey convention: family 4 or 6, port, and the address as two big-endian
 * halves (IPv4 in the low 32 bits of lo), and the IPv6 scope id (an interface index; 0 = none, and always for IPv4).
 * An IPv4-mapped IPv6 address is reported as family 4.
 */
#ifndef QNET_H
#define QNET_H

#include <stdint.h>

#if defined(__GNUC__) || defined(__clang__)
#define QN_EXPORT __attribute__((visibility("default")))
#else
#define QN_EXPORT
#endif

/* Error codes, returned negated. */
#define QN_EAGAIN 1
#define QN_EMSGSIZE 2
#define QN_ENETUNREACH 3
#define QN_EHOSTUNREACH 4
#define QN_ECONNREFUSED 5
#define QN_ENOBUFS 6
#define QN_EACCES 7
#define QN_EBADF 8
#define QN_EIO 9
#define QN_EADDRINUSE 10
#define QN_EADDRNOTAVAIL 11
#define QN_EAFNOSUPPORT 12
#define QN_ENOMEM 13
#define QN_EINVAL 14
#define QN_ENOPROTOOPT 15
#define QN_ENOSYS 16
#define QN_EPERM 17
#define QN_EPIPE 18
#define QN_EUNPINNABLE 19 /* QN_SPEC_NET names a network, and this platform has no call that pins a socket to one */
#define QN_EPINREFUSED 20 /* the platform refused to pin the socket to QN_SPEC_NET's network */
#define QN_EMFILE 21 /* this process has no descriptor left (RLIMIT_NOFILE) */
#define QN_ENFILE 22 /* the system's file table is full */
#define QN_ENODEV 23 /* no such interface (ENODEV, ENXIO) */
#define QN_EPROTO 24 /* a host on the way could not read a datagram's header (EPROTO: ICMP parameter problem) */
#define QN_EABORTED 25 /* the system took the socket back: ECONNABORTED, ENOTCONN, ESHUTDOWN, or a hang-up on a socket whose error has no code. It does not come back */
/* QN_EPINREFUSED carries the platform's own reason, as its QN_E* code shifted left by this. */
#define QN_CAUSE_SHIFT 8
/* An error with no code of its own: the system's errno, below QN_OS_LIMIT, added to this. */
#define QN_OS 1024
#define QN_OS_LIMIT 1024
#define QN_OTHER 99

/* qn_poller_wait modes. */
#define QN_WAIT_FOREVER 0
#define QN_WAIT_TIMED 1
#define QN_WAIT_NOW 2

/* Ready entry bits (qn_poller_ready_at returns token << 2 | bits). */
#define QN_READABLE 1
#define QN_WRITABLE 2

/* qn_poller_wait result: count << 1 | QN_WOKEN. Zero is the whole time gone by with no news: a signal ends no wait. */
#define QN_WOKEN 1

/* Send and receive modes. */
#define QN_IO_ONE 0     /* one system call per datagram, looped here */
#define QN_IO_MULTI 1   /* sendmmsg / recvmmsg */
#define QN_IO_SEGMENT 2 /* sendmmsg of UDP_SEGMENT groups */
/* A send's mode carries, above QN_SOURCE_SHIFT, how the socket treats each record's source: QN_SOURCE_NAMED names it
 * (PKTINFO, a wildcard socket), QN_SOURCE_BOUND leaves it out (the socket is bound to it), QN_SOURCE_CONNECTED leaves
 * the target out too (the socket is connected to it). */
#define QN_SOURCE_SHIFT 8
#define QN_IO_MASK ((1 << QN_SOURCE_SHIFT) - 1)
#define QN_SOURCE_NAMED 0
#define QN_SOURCE_BOUND 1
#define QN_SOURCE_CONNECTED 2
/* Send options. A send's mode carries QN_SEND_OPTIONS when any of its records asks for something besides its bytes: the traffic
 * byte at QN_SEND_TOS, the interface at QN_SEND_VIA, the hop limit and fragmentation at QN_SEND_ASKS. Without the flag they are not
 * read. QN_SEND_MAPPED says a record with no target of its own (a connected socket) reaches an IPv4 peer over an IPv6 socket.
 * A receive reports the ECN codepoint in the record's outcome word, above the outcome itself: QN_RECV_ECN_REPORTED set when the
 * message carried a TOS or traffic class (the socket asked for it: QN_TELL_MARK), and the codepoint (0 not-ECT, 1 ECT(1), 2 ECT(0),
 * 3 CE) in the two bits at QN_RECV_ECN_SHIFT. The outcome is the word & QN_RECV_OUTCOME_MASK. */
#define QN_SEND_OPTIONS (1 << 16)
#define QN_SEND_MAPPED (1 << 17)
#define QN_RECV_OUTCOME_MASK 0xff
#define QN_RECV_ECN_SHIFT 8
#define QN_RECV_ECN_REPORTED (1 << 10)

/* Capability bits returned by qn_udp_capabilities (low 8 bits; the GSO segment ceiling is above them). */
#define QN_CAP_SEGMENTS_SHIFT 8
#define QN_CAP_MULTI 1
#define QN_CAP_GSO 2
#define QN_CAP_GRO 4
#define QN_CAP_PRIVATE 8 /* QN_CAP_MULTI rides calls outside the public SDK (Darwin sendmsg_x/recvmsg_x) */
/* A sibling bound to one address of a wildcard socket's port (QN_SHARE_ADDRESS) opens beside it and takes that address's
 * datagrams: the kernel delivers to the most specific socket. Reported on Darwin, whose (BSD) bind asks SO_REUSEADDR of the
 * sibling alone; Linux would ask it of the wildcard socket too, which qnet does not set. */
#define QN_CAP_SIBLINGS 16
/* The kernel is Darwin's: its unconnected sends pay a source selection and route lookup per datagram, serialized. */
#define QN_CAP_DARWIN 32

/* Socket spec block (caller memory, QN_SPEC_BYTES) for qn_udp_open_socket: in = bind, peer, buffer sizes and network; out = granted
 * buffer sizes and the local address. Socket options are not in it: each is a call on the open descriptor with its own
 * result (qn_udp_set_gro, qn_udp_set_dont_fragment, qn_udp_capabilities). The Kotlin side checks its copy of these
 * offsets against qn_spec_layout() before it opens a socket. */
/* An address record: int32 family, int32 port, int64 hi, int64 lo, int32 scope. Every place one is kept is 8-byte aligned, and the
 * int32 after it (QN_ADDRESS_BYTES to 32) holds another field. */
#define QN_ADDRESS_BYTES 28
#define QN_ADDRESS_SCOPE 24
#define QN_SPEC_BIND 0   /* address record */
/* int32 in: how the socket holds its port. QN_SHARE_NONE opens it alone; QN_SHARE_ADDRESS binds a sibling to one address of a port a
 * wildcard socket holds (SO_REUSEADDR, IPV6_V6ONLY, no PKTINFO: its address is its own); QN_SHARE_GROUP is a socket that may join
 * multicast groups and is alone on its port; QN_SHARE_GROUP_PORT is one beside other sockets of the port (SO_REUSEADDR and
 * SO_REUSEPORT: the system's own mDNS responder holds 5353). A group socket hears only the groups it joined itself. */
#define QN_SPEC_SHARE 28
#define QN_SHARE_NONE 0
#define QN_SHARE_ADDRESS 1
#define QN_SHARE_GROUP 2
#define QN_SHARE_GROUP_PORT 3
#define QN_SPEC_PEER 32  /* address record; family 0 = unconnected */
/* int32 in: QN_STACK_DUAL, an IPv6 socket that takes IPv4 too, or QN_STACK_ONLY, one that does not (IPV6_V6ONLY). */
#define QN_SPEC_STACK 60
#define QN_STACK_DUAL 0
#define QN_STACK_ONLY 1
#define QN_SPEC_LOCAL 64 /* address record out */
/* int32 in and out: the per-datagram facts asked of the socket, then those the kernel agreed to report. An unconnected wildcard
 * socket always asks for QN_TELL_ARRIVAL: it answers from the address each datagram was sent to. */
#define QN_SPEC_TELL 92
#define QN_TELL_ARRIVAL 1 /* the address it was sent to (a group, for a multicast datagram) and the interface it came in on */
#define QN_TELL_MARK 2    /* its ECN codepoint */
#define QN_TELL_HOPS 4    /* its TTL or hop limit */
/* int64 in: the network the socket is pinned to before it binds and connects, 0 = the default route. On Android it is
 * a Network.getNetworkHandle() value, pinned with android_setsocknetwork; elsewhere the index of an interface (SO_BINDTOIFINDEX, IP_BOUND_IF). */
#define QN_SPEC_NET 96
#define QN_SPEC_RCVBUF 104 /* int32 in */
#define QN_SPEC_SNDBUF 108 /* int32 in */
#define QN_SPEC_GRANTED_RCV 112
#define QN_SPEC_GRANTED_SND 116
#define QN_SPEC_BYTES 120

/* Send record, one per datagram (QN_SEND_RECORD bytes): int32 length; the traffic byte (int32 at QN_SEND_TOS: DSCP above, ECN in the
 * low two bits; 0 = the socket's own); the target's address record at QN_SEND_TARGET (family 0 = the connected peer); the interface it
 * leaves by (int32 at QN_SEND_VIA, 0 = the system chooses; a target whose scope is another interface is the caller's to refuse: Linux
 * answers QN_EINVAL, Darwin sends it out of one of the two); the source's address record at QN_SEND_SOURCE: the local address it leaves
 * from (family 0 or the wildcard = the kernel chooses); and at QN_SEND_ASKS an int32: the hop limit in the low 16 bits (0 = the
 * socket's own), above QN_ASK_FRAGMENT_SHIFT whether a router may cut it (QN_FRAGMENT_*, 0 = the socket's own). */
#define QN_SEND_RECORD 72
#define QN_SEND_TOS 4
#define QN_SEND_TARGET 8
#define QN_SEND_VIA 36
#define QN_SEND_SOURCE 40
#define QN_SEND_ASKS 68
#define QN_ASK_HOPS_MASK 0xffff
#define QN_ASK_FRAGMENT_SHIFT 16
#define QN_FRAGMENT_FORBIDDEN 1
#define QN_FRAGMENT_ALLOWED 2
/* Receive record, one per slot (QN_RECV_RECORD bytes): int64 buffer address (in), int32 length (out) at QN_RECV_LENGTH, the int32
 * outcome (out) at QN_RECV_OUTCOME, the source's address record at QN_RECV_FROM, the interface it came in on (int32 at QN_RECV_VIA,
 * 0 = not reported), then at QN_RECV_DEST the address it was sent to, port 0 (family 0 = not reported; a multicast address for a
 * datagram sent to a group), and its TTL or hop limit (int32 at QN_RECV_HOPS, -1 = not reported). */
#define QN_RECV_RECORD 80
#define QN_RECV_LENGTH 8
#define QN_RECV_OUTCOME 12
#define QN_RECV_FROM 16
#define QN_RECV_VIA 44
#define QN_RECV_DEST 48
#define QN_RECV_HOPS 76
/* Outcomes: the slot holds the whole datagram, or the datagram was larger than the slot (its bytes are not the
 * datagram's; the length is what the slot got). */
#define QN_RECV_WHOLE 0
#define QN_RECV_TRUNCATED 1

/* qn_spec_layout(): a fingerprint of every offset above, in the order of QN_LAYOUT, folded as h = h * 31 + offset from h = 0. The one
 * list each side folds: a caller whose own table differs in any place is told before it opens a socket. */
#define QN_LAYOUT(X)                                                                                                       \
    X(QN_ADDRESS_BYTES) X(QN_ADDRESS_SCOPE) X(QN_SPEC_BIND) X(QN_SPEC_SHARE) X(QN_SPEC_PEER) X(QN_SPEC_STACK)              \
    X(QN_SPEC_LOCAL) X(QN_SPEC_TELL) X(QN_SPEC_NET) X(QN_SPEC_RCVBUF) X(QN_SPEC_SNDBUF) X(QN_SPEC_GRANTED_RCV)             \
    X(QN_SPEC_GRANTED_SND) X(QN_SPEC_BYTES) X(QN_SEND_RECORD) X(QN_SEND_TOS) X(QN_SEND_TARGET) X(QN_SEND_VIA)              \
    X(QN_SEND_SOURCE) X(QN_SEND_ASKS) X(QN_RECV_RECORD) X(QN_RECV_LENGTH) X(QN_RECV_OUTCOME) X(QN_RECV_FROM)               \
    X(QN_RECV_VIA) X(QN_RECV_DEST) X(QN_RECV_HOPS) X(QN_MTU_BYTES) X(QN_MTU_LOOPBACK) X(QN_MTU_RECORD)

/* qn_udp_recv_coalesced's scratch block, which qnet owns (an anonymous mapping made when UDP_GRO is turned on, resident
 * only where the kernel wrote, unmapped by qn_close): a header holding the whole messages that did not fit the caller's
 * slots, then one buffer per message (a UDP_GRO message is at most 64 KiB),
 * as many messages as a batch has slots (QN_GRO_MAX_DATAGRAMS). A message may hold more datagrams: UDP_MAX_SEGMENTS is 128
 * since Linux 6.9. */
#define QN_GRO_HEADER_BYTES 16384
#define QN_GRO_MESSAGE_BYTES 65536
#define QN_GRO_MAX_DATAGRAMS 64
/* Messages longer than this return their pages to the kernel once delivered (madvise DONTNEED). */
#define QN_GRO_RELEASE_ABOVE 32768
#define QN_GRO_SCRATCH_BYTES (QN_GRO_HEADER_BYTES + QN_GRO_MAX_DATAGRAMS * QN_GRO_MESSAGE_BYTES)

/* Send/receive result: low 32 bits = datagrams taken or received; bits 32..47 = QN_E* code of the refusal that
 * stopped it (0 = none); bit 48 = UDP_SEGMENT refused by the device, the batch was sent without it. */
#define QN_RESULT_SEGMENT_REFUSED (1LL << 48)
/* qn_udp_recv_coalesced: whole messages wait inside qnet, where the poller cannot see them: read again before sleeping. */
#define QN_RESULT_BACKLOG (1LL << 49)

/* The poller's address, or a negated QN_E* code (always in -4095..-1: an address may read as negative, since Android
 * tags the top byte of its heap pointers). */
QN_EXPORT int64_t qn_poller_open(int32_t capacity);
QN_EXPORT int32_t qn_poller_add(int64_t poller, int32_t fd, int32_t token);
/* What a socket the poller has is reported for from here on: one of QN_WATCH_*. qn_poller_add watches for reading. */
#define QN_WATCH_READ 0
#define QN_WATCH_BOTH 1
#define QN_WATCH_WRITE 2 /* its owner reads nothing until there is room: what waits to be read must not end every wait */
QN_EXPORT int32_t qn_poller_modify(int64_t poller, int32_t fd, int32_t token, int32_t watch);
QN_EXPORT int32_t qn_poller_remove(int64_t poller, int32_t fd);
QN_EXPORT int32_t qn_poller_wait(int64_t poller, int32_t mode, int64_t nanos);
QN_EXPORT int32_t qn_poller_ready_at(int64_t poller, int32_t index);
QN_EXPORT int32_t qn_poller_wake(int64_t poller);
QN_EXPORT void qn_poller_close(int64_t poller);

/* The version of this library's exported surface: its function set and their signatures. Bumped whenever either changes, and
 * compared by every binding at load with the version that binding was written against. */
#define QN_ABI_VERSION 2
QN_EXPORT int32_t qn_abi_version(void);

/* The fold of QN_LAYOUT as this library was built, for the caller to compare with its own copy. */
QN_EXPORT int32_t qn_spec_layout(void);
/* The descriptor of a non-blocking, close-on-exec UDP socket opened from the spec block, or a negated QN_E* code
 * (QN_EUNPINNABLE and QN_EPINREFUSED, with its cause, for a QN_SPEC_NET pin that cannot be or was not made: no socket
 * is left open). */
QN_EXPORT int32_t qn_udp_open_socket(int64_t spec);
/* What the socket can batch, asked of the kernel without changing it: QN_CAP_* bits, and the GSO segment ceiling
 * shifted by QN_CAP_SEGMENTS_SHIFT. */
QN_EXPORT int32_t qn_udp_capabilities(int32_t fd);
/* Turns UDP_GRO on and gives the socket its receive scratch: 1 on, 0 this platform has none, negated QN_E* when refused.
 * Call again on a socket reopened from the same spec. */
QN_EXPORT int32_t qn_udp_set_gro(int32_t fd);
/* Sets DF on the socket's datagrams (RFC 9000 section 14): 0 when set, else the negated QN_E* code of the refusal. */
QN_EXPORT int32_t qn_udp_set_dont_fragment(int32_t fd, int32_t family_of_socket);
/* 1 when the socket's own option says it sets DF on its datagrams (the family's option), 0 when not, negated QN_E* on error. */
QN_EXPORT int32_t qn_udp_dont_fragment(int32_t fd, int32_t family_of_socket);
/* Sets one option of an open socket (family_of_socket 4 or 6): 0 when set, else the negated QN_E* code of the refusal.
 * QN_OPTION_HOPS: the TTL or hop limit of what it sends, to one host and to a group, 1..255. QN_OPTION_GROUP_LOOP: whether what it sends
 * to a group is also given to this host's own members of that group (1, the systems' default) or not (0). On Linux and Darwin that is the
 * sender's choice, for every socket of the host. */
#define QN_OPTION_HOPS 1
#define QN_OPTION_GROUP_LOOP 2
QN_EXPORT int32_t qn_udp_set_option(int32_t fd, int32_t family_of_socket, int32_t option, int32_t value);
/* Joins (`change` QN_GROUP_JOIN) or leaves the group whose address record is at `group`, on the interface with index `via` (0 = the
 * system's choice); `source` is 0 for any sender, else the address record of the one sender heard (RFC 4607). 0, or a negated QN_E* code:
 * QN_ENODEV no such interface, QN_EADDRINUSE joined already, QN_EADDRNOTAVAIL not joined, QN_ENOBUFS no room for another. */
#define QN_GROUP_LEAVE 0
#define QN_GROUP_JOIN 1
QN_EXPORT int32_t qn_udp_group(int32_t fd, int32_t change, int64_t group, int64_t source, int32_t via);
/* The host's interface table, read once: a record for each address of an interface that is up, as many as `capacity` holds. How many there
 * are, which may be more than that (ask again with room for them), or a negated QN_E* code. A record is the address (QN_ADDRESS_BYTES, its
 * port 0), the interface's MTU, and 1 when it is a loopback. */
#define QN_MTU_BYTES 28
#define QN_MTU_LOOPBACK 32
#define QN_MTU_RECORD 40
QN_EXPORT int32_t qn_interface_mtus(int64_t out, int32_t capacity);
QN_EXPORT int64_t qn_udp_send(int32_t fd, int32_t family, int32_t mode, int64_t base, int32_t stride, int64_t records,
                              int32_t count, int32_t segments);
/* Receive into the records' slots of `size` bytes each: a datagram longer than its slot (MSG_TRUNC, or past the slot
 * where the batched call reports no MSG_TRUNC) is QN_RECV_TRUNCATED in its record, counted in the result like any. */
QN_EXPORT int64_t qn_udp_recv(int32_t fd, int32_t mode, int64_t records, int32_t count, int32_t size);
/* Receive on a socket opened with qn_udp_set_gro: one recvmmsg of up to a message per free slot, each message split by
 * its own UDP_GRO segment size (none: a single datagram) into the receive records' slots exactly as separately received
 * datagrams would be, each record carrying its message's source. Lone datagrams therefore cost what qn_udp_recv's
 * QN_IO_MULTI costs. A message that does not fit the slots left waits in the
 * scratch and is delivered first by the next call (which reads nothing new until the waiting ones are out), whole unless it
 * holds more datagrams than `count`: that one comes `count` at a time. A datagram
 * longer than `size` is QN_RECV_TRUNCATED, as in qn_udp_recv. The result has QN_RESULT_BACKLOG set while messages still wait inside. The result is qn_udp_recv's. Only Linux and
 * Android coalesce; elsewhere this refuses with QN_ENOSYS. */
QN_EXPORT int64_t qn_udp_recv_coalesced(int32_t fd, int64_t records, int32_t count, int32_t size);
/* The address of the socket's receive scratch (0 if it has none): a diagnostic, for measuring what is resident. */
QN_EXPORT int64_t qn_udp_gro_scratch(int32_t fd);
/* Receive syscalls made so far by the batched qn_udp_recv and qn_udp_recv_coalesced on Linux (0 elsewhere): a diagnostic. */
QN_EXPORT int64_t qn_udp_recv_syscalls(void);
QN_EXPORT int32_t qn_udp_error(int32_t fd);
/* Descriptors this process may still open: the RLIMIT_NOFILE soft limit less those open now (capped at INT32_MAX), or a
 * negated QN_E* code. Read only: the limit is never raised here. */
QN_EXPORT int32_t qn_fd_budget(void);
/* 1 when the host has the address the record at `record` names on an interface that is up (the port is not compared),
 * 0 when not, a negated QN_E* code when the interfaces could not be listed. */
QN_EXPORT int32_t qn_host_has(int64_t record);
QN_EXPORT int32_t qn_close(int32_t fd);
/* The C library's text for errno `err`, in this process's libc and locale, written NUL-terminated into the `capacity` bytes at
 * `out`. Returns the text's length, or a negated QN_E* code (QN_EINVAL for no room). The JDK words a socket exception with this
 * same call, so a translated libc's phrases can be told from their errno. */
QN_EXPORT int32_t qn_strerror(int32_t err, int64_t out, int32_t capacity);

#endif
