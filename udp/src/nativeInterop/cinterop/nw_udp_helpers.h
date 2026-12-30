#ifndef NW_UDP_HELPERS_H
#define NW_UDP_HELPERS_H

// Before any system header: without it Darwin's <netinet6/in6.h> takes the RFC 2292 branch, where
// IPV6_PKTINFO is option 19 rather than RFC 3542's 46 and IPV6_RECVPKTINFO does not exist.
#ifndef __APPLE_USE_RFC_3542
#define __APPLE_USE_RFC_3542 1
#endif

#include <Network/Network.h>
#include <Foundation/Foundation.h>
#include <stdint.h>
#include <sys/socket.h>
#include <netinet/in.h>
#include <net/if.h>
#include <ifaddrs.h>

// ============================================================
// Network.framework UDP datapath for the Apple quiche QUIC client.
//
// quiche owns the QUIC protocol (crypto, streams, loss recovery); NWConnection in *UDP mode* is just
// the datagram pipe — chosen over a raw POSIX socket so the client keeps Apple's NWPath awareness
// (Wi-Fi<->cellular handoff, the signal that drives connection migration) and a deterministic
// cancel(). Mirrors the K/N-safe-callback style of the base module's nw_helpers.h (no C value-type
// block params; only NSData / int32_t / NSString cross the cinterop boundary). The QUIC *server*
// datapath stays POSIX recvfrom/sendto (a server binds one port and demuxes many peers by connection
// id — inherently connectionless, which NWConnection's point-to-point model does not fit).
// ============================================================

// Create a plain-UDP nw_connection to host:port. NW_PARAMETERS_DISABLE_PROTOCOL on the TLS slot =
// no DTLS (quiche provides QUIC's own TLS). Returns NULL on failure.
nw_connection_t _Nullable nw_udp_create(
    const char * _Nonnull host,
    const char * _Nonnull port);

// nw_udp_create, with DF set on every datagram (nw_ip_options_set_disable_fragmentation): one over the path's MTU is
// refused instead of fragmented, as QUIC requires (RFC 9000 section 14).
nw_connection_t _Nullable nw_udp_create_dont_fragment(
    const char * _Nonnull host,
    const char * _Nonnull port);

// nw_udp_create_dont_fragment, and the connection may only use an interface of [interface_type]
// (nw_parameters_set_required_interface_type; nw_interface_type_t: 1=wifi, 2=cellular). With no such interface NW parks
// it `waiting` on an unsatisfied path.
nw_connection_t _Nullable nw_udp_create_dont_fragment_requiring(
    const char * _Nonnull host,
    const char * _Nonnull port,
    int32_t interface_type);

// nw_udp_create, but the connection may only use an interface of [interface_type] (nw_interface_type_t:
// 1=wifi, 2=cellular). With no such interface NW parks it `waiting` on an unsatisfied path.
nw_connection_t _Nullable nw_udp_create_requiring(
    const char * _Nonnull host,
    const char * _Nonnull port,
    int32_t interface_type);

// nw_udp_create (with DF where [dont_fragment], limited to [interface_type] unless it is 0), from [local_host], an address literal of the
// peer's family: the connection leaves from that address alone, on a port of the system's choice.
nw_connection_t _Nullable nw_udp_create_from(
    const char * _Nonnull local_host,
    const char * _Nonnull host,
    const char * _Nonnull port,
    bool dont_fragment,
    int32_t interface_type);

// State handler. state (nw_connection_state_t): 0=invalid,1=waiting,2=preparing,3=ready,4=failed,
// 5=cancelled. error_domain: 0=none,1=posix,2=dns,3=tls,4=unknown. path_status (nw_path_status_t of the
// connection's current path at this change): 0=none/invalid,1=satisfied,2=unsatisfied,3=satisfiable.
// unsatisfied_reason (nw_path_unsatisfied_reason_t, read only while path_status is unsatisfied, else 0):
// 0=none given,1=cellular denied,2=Wi-Fi denied,3=local network denied,4=required VPN inactive.
// nw_entry_ns: nw_udp_now_ns() taken as NW entered the C block, before anything else ran — so the
// Kotlin side can tell how long NW took to report from how long the callback took to reach Kotlin.
typedef void (^nw_udp_state_handler_t)(
    int32_t state,
    int32_t error_domain,
    int32_t error_code,
    NSString * _Nullable error_desc,
    int32_t path_status,
    int32_t unsatisfied_reason,
    uint64_t nw_entry_ns);

// A monotonic clock in nanoseconds (CLOCK_UPTIME_RAW), the one nw_entry_ns is read from.
uint64_t nw_udp_now_ns(void);

void nw_udp_set_state_handler(
    nw_connection_t _Nonnull conn,
    nw_udp_state_handler_t _Nonnull handler);

// Network.framework calls this for the connection's path as it attaches it and again whenever the path updates, whether or not the
// route changed. [signature] names the route: the path's status in the upper 32 bits and the index of its first (preferred)
// interface in the lower 32, so the same route gives the same number and Wi-Fi to cellular gives another.
typedef void (^nw_udp_path_handler_t)(int64_t signature);

void nw_udp_set_path_handler(
    nw_connection_t _Nonnull conn,
    nw_udp_path_handler_t _Nonnull handler);

// A new connection to [conn]'s peer with its parameters, not started: from [conn]'s local port when [keep_port], which it is refused
// (`waiting`, EADDRINUSE) until the system has let go of [conn]'s own socket, a moment after `cancelled`; else from a port that is free. One
// that [conn] was asked to leave from (nw_udp_create_from) is the new one's address too. [conn] is not cancelled yet: its path tells the address
// family. NULL when none can be made.
nw_connection_t _Nullable nw_udp_create_in_place_of(nw_connection_t _Nonnull conn, bool keep_port);

// Has a connection that is `waiting` try at once (nw_connection_restart).
void nw_udp_try_again(nw_connection_t _Nonnull conn);

void nw_udp_start(nw_connection_t _Nonnull conn);
void nw_udp_cancel(nw_connection_t _Nonnull conn);

// Copy the connection's effective local / remote endpoint sockaddr bytes (BSD layout, sa_len set) into
// [out] (capacity [cap]). Returns the sockaddr length, or -1 if unavailable (no path yet / not an
// address endpoint / too small). Valid only once the connection is ready. quiche needs these for its
// recv_info.to/from + the quiche_connect local/peer addresses.
int32_t nw_udp_copy_local_sockaddr(nw_connection_t _Nonnull conn, void * _Nonnull out, int32_t cap);
int32_t nw_udp_copy_remote_sockaddr(nw_connection_t _Nonnull conn, void * _Nonnull out, int32_t cap);

// Receive ONE datagram (nw_connection_receive_message — preserves datagram boundaries). [content] is
// nil with error_code 0 when there is no content (NwUdpConnection decides what that is); error_code is 0 on success. The NSData bytes are only valid for the
// duration of the callback — the handler must copy them out synchronously.
typedef void (^nw_udp_receive_handler_t)(
    NSData * _Nullable content,
    int32_t error_domain,
    int32_t error_code);

void nw_udp_receive(
    nw_connection_t _Nonnull conn,
    nw_udp_receive_handler_t _Nonnull handler);

// Send ONE datagram ([bytes]/[len]). The bytes are copied into a dispatch_data buffer synchronously,
// so [bytes] need only be valid for the duration of the call. error_code is 0 on success.
typedef void (^nw_udp_send_handler_t)(
    int32_t error_domain,
    int32_t error_code);

void nw_udp_send(
    nw_connection_t _Nonnull conn,
    const void * _Nonnull bytes,
    int32_t len,
    nw_udp_send_handler_t _Nonnull handler);

// The two blocks a sender calls Kotlin by, kept as long as the caller keeps what this returns: [pass] hands over the datagrams of one
// pass, [completed] hears each of them completed. A Kotlin lambda given to Objective-C becomes a new block, and a holder of it, at every
// call it is given to: kept here it became them once, and a pass or a datagram makes neither.
NSArray * _Nonnull nw_udp_keep_sender(
    dispatch_block_t _Nonnull pass,
    nw_udp_send_handler_t _Nonnull completed);

// Runs the sender's pass, whose sends Network.framework takes as one batch.
void nw_udp_send_pass(nw_connection_t _Nonnull conn, NSArray * _Nonnull sender);

// As nw_udp_send, for the sender's completed.
void nw_udp_send_kept(
    nw_connection_t _Nonnull conn,
    const void * _Nonnull bytes,
    int32_t len,
    NSArray * _Nonnull sender);


// ============================================================
// IP multicast control plane (POSIX setsockopt) for the bind()/POSIX datapath.
//
// Uniform, struct-free-at-the-Kotlin-boundary helpers: the group is passed as a filled `sockaddr`
// (from AppleSocketAddress.writeSockaddr) and the C side pulls in_addr / in6_addr out by family. The
// interface is named by an already-network-order IPv4 s_addr ([iface_v4_be], `0` = INADDR_ANY, used for
// IPv4) OR an interface index ([ifindex], `0` = default, used for IPv6). Each returns `0` on success and
// `-1` on failure (errno set) — no multicast struct crosses the cinterop boundary.
// ============================================================

// IP_ADD_MEMBERSHIP / IPV6_JOIN_GROUP for [group] on the given interface.
int socket_mc_join(int fd, const struct sockaddr * _Nonnull group, uint32_t iface_v4_be, unsigned int ifindex);
// IP_DROP_MEMBERSHIP / IPV6_LEAVE_GROUP.
int socket_mc_leave(int fd, const struct sockaddr * _Nonnull group, uint32_t iface_v4_be, unsigned int ifindex);
// IP_MULTICAST_TTL / IPV6_MULTICAST_HOPS (outbound hop limit).
int socket_mc_set_ttl(int fd, int ipv6, int ttl);
// IP_MULTICAST_LOOP / IPV6_MULTICAST_LOOP.
int socket_mc_set_loop(int fd, int ipv6, int on);
// IP_MULTICAST_IF (in_addr) / IPV6_MULTICAST_IF (ifindex).
int socket_mc_set_if(int fd, int ipv6, uint32_t iface_v4_be, unsigned int ifindex);
// if_nametoindex — 0 on failure (no such interface).
unsigned int socket_if_index(const char * _Nonnull name);
// First AF_INET address (network-order s_addr) of the interface at [ifindex]; 0 if none / not found.
uint32_t socket_if_ipv4_be(unsigned int ifindex);

// ============================================================
// Destination address on receive, source address on send (IP_PKTINFO / IPV6_PKTINFO) for the
// bind()/POSIX datapath. Lengths and results are int32_t so the Kotlin side is width-independent.
// ============================================================

// Ask the kernel to report each datagram's destination address: IPV6_RECVPKTINFO on an AF_INET6 socket
// (a dual-stack socket reports IPv4 traffic as an IPv4-mapped IPV6_PKTINFO; IP_RECVPKTINFO is EINVAL
// there), IP_RECVPKTINFO on AF_INET. 0, or -1 with errno set.
int udp_report_destination(int fd, int ipv6);

// recvmsg one datagram with MSG_DONTWAIT. [peer] receives the source; [destination] the address the
// datagram was sent to, as a sockaddr with port 0 — or ss_family 0 when the kernel attached none.
// Returns the byte count, -1 with errno set, or UDP_RECV_CUT for a datagram [cap] had no room for: its rest is gone.
#define UDP_RECV_CUT (-2)
int32_t udp_recv_with_destination(int fd, void * _Nonnull buf, int32_t cap,
    struct sockaddr_storage * _Nonnull peer, struct sockaddr_storage * _Nonnull destination);

// sendmsg one datagram to [dest], leaving from [source]: [source_family] AF_INET puts the 4 bytes at
// [source] in an IP_PKTINFO ipi_spec_dst, AF_INET6 puts the 16 bytes in an IPV6_PKTINFO ipi6_addr
// (interface 0: the route's). Returns the byte count, or -1 with errno set.
int32_t udp_send_from(int fd, const void * _Nonnull buf, int32_t len,
    const struct sockaddr * _Nonnull dest, uint32_t dest_len,
    int source_family, const uint8_t * _Nonnull source);

#endif /* NW_UDP_HELPERS_H */
