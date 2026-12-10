#ifndef NW_HELPERS_H
#define NW_HELPERS_H

#include <Network/Network.h>
#include <Foundation/Foundation.h>

// ============================================================
// TCP receive/send helpers (dispatch_data_t <-> NSData bridge)
// ============================================================

// Callback type with NSData instead of dispatch_data_t.
// Uses NSNumber for is_complete because Kotlin/Native cinterop
// can't bridge ObjC blocks with C value-type (bool) parameters.
typedef void (^nw_receive_nsdata_handler_t)(
    NSData * _Nullable content,
    nw_content_context_t _Nullable context,
    NSNumber * _Nonnull is_complete,
    nw_error_t _Nullable error);

// Wraps nw_connection_receive — bridges dispatch_data_t -> NSData in callback
void nw_helper_receive(
    nw_connection_t _Nonnull connection,
    uint32_t minimum_incomplete_length,
    uint32_t maximum_length,
    nw_receive_nsdata_handler_t _Nonnull handler);

// Wraps nw_connection_receive_message — same bridge
void nw_helper_receive_message(
    nw_connection_t _Nonnull connection,
    nw_receive_nsdata_handler_t _Nonnull handler);

// Send callback — uses NSError* (reference type only, K/N safe)
typedef void (^nw_helper_send_callback_t)(NSError * _Nullable error);

// Wraps nw_connection_send — bridges NSData -> dispatch_data_t
void nw_helper_send(
    nw_connection_t _Nonnull connection,
    NSData * _Nullable data,
    nw_content_context_t _Nonnull context,
    bool is_complete,
    nw_helper_send_callback_t _Nonnull completion);

// ============================================================
// Connection creation
// ============================================================

// Create a TCP connection (replaces Swift ClientSocketWrapper.init).
// no_delay maps to nw_tcp_options_set_no_delay (disables Nagle); pass false to keep
// the platform default. Without it, sequential request/response messaging stalls on
// Nagle + delayed-ACK (observed as ~12-35ms per WebSocket echo round-trip vs 1-8ms
// on the Linux/JVM paths, which honor TransportConfig.io.tcpNoDelay).
// host: the name or literal connected to. server_name: the name TLS sends (SNI) and checks the certificate against;
// it differs from host when the caller resolved the name itself, and such a connection resumes no session and offers none.
// security: one of the ConnectionSecurity constants below.
// anchor_certificates: DER certificates (NSData) the chain must lead to in place of the system's roots; nil for the
// system's. A connection given anchors resumes no session and offers none.
// alpn: the TLS ALPN offer (NSString names, most preferred first); nil or empty offers none.
nw_connection_t _Nullable nw_helper_create_tcp_connection(
    const char * _Nonnull host,
    uint16_t port,
    const char * _Nonnull server_name,
    int32_t security,
    NSArray<NSData *> * _Nullable anchor_certificates,
    int32_t timeout_seconds,
    NSNumber * _Nonnull no_delay,
    NSArray<NSString *> * _Nullable alpn);

// The application protocol a ready TLS connection's handshake settled on (ALPN), or nil for none.
NSString * _Nullable nw_helper_tls_negotiated_protocol(nw_connection_t _Nonnull conn);

// The TLS version a ready TLS connection's handshake settled on, as its wire code (0x0304 = TLS 1.3),
// or 0 when the connection has no TLS metadata.
int32_t nw_helper_tls_negotiated_version(nw_connection_t _Nonnull conn);

// Create a WebSocket connection using nw_endpoint_create_url; security is one of the ConnectionSecurity constants.
nw_connection_t _Nullable nw_helper_create_ws_connection(
    const char * _Nonnull url,
    int32_t security,
    NSNumber * _Nonnull auto_reply_ping,
    NSArray * _Nullable subprotocols,
    int32_t timeout_seconds);

// ============================================================
// Connection security (the security argument of the connection helpers)
// ============================================================

// No TLS.
static const int32_t ConnectionSecurityPlain = 0;
// TLS accepting any certificate.
static const int32_t ConnectionSecurityTlsUnchecked = 1;
// TLS checking that the chain leads to a trusted root, whatever name the certificate holds.
static const int32_t ConnectionSecurityTlsChainOnly = 2;
// TLS checking the chain and that the certificate names the server.
static const int32_t ConnectionSecurityTlsChainAndName = 3;

// ============================================================
// Socket error type constants (error_domain values)
// ============================================================

static const int32_t SocketErrorTypeNone  = 0;
static const int32_t SocketErrorTypePosix = 1;
static const int32_t SocketErrorTypeDns   = 2;
static const int32_t SocketErrorTypeTls   = 3;

// ============================================================
// Connection state handler + lifecycle
// ============================================================

// State handler callback.
// Connection state (nw_connection_state_t): 0=invalid, 1=waiting, 2=preparing, 3=ready, 4=failed, 5=cancelled
// error_domain: 0=none, 1=posix, 2=dns, 3=tls
// nw_entry_ns: nw_helper_now_ns() read as NW entered the C block, before anything else ran, so a
// diagnostic can tell how long NW took to report a state from how long the report took to reach Kotlin.
typedef void (^nw_helper_state_handler_t)(
    int32_t state,
    int32_t error_domain,
    int32_t error_code,
    NSString * _Nullable error_desc,
    uint64_t nw_entry_ns);

// A monotonic clock in nanoseconds (CLOCK_UPTIME_RAW), the one nw_entry_ns is read from.
uint64_t nw_helper_now_ns(void);

void nw_helper_set_state_handler(
    nw_connection_t _Nonnull conn,
    nw_helper_state_handler_t _Nonnull handler);

void nw_helper_start(nw_connection_t _Nonnull conn);
void nw_helper_cancel(nw_connection_t _Nonnull conn);
void nw_helper_force_cancel(nw_connection_t _Nonnull conn);

// ============================================================
// Connection info
// ============================================================

// Why the connection's current path is unsatisfied (nw_path_unsatisfied_reason_t): 1=cellular denied,
// 2=Wi-Fi denied, 3=local network denied, 4=a required VPN is inactive. 0 when the path is not
// unsatisfied, gives no reason, or the system predates the reason (macOS 11 / iOS 14.2).
int32_t nw_helper_unsatisfied_reason(nw_connection_t _Nonnull conn);

int32_t nw_helper_local_port(nw_connection_t _Nonnull conn);
int32_t nw_helper_remote_port(nw_connection_t _Nonnull conn);

// ============================================================
// TCP-specific receive/send (K/N-safe callbacks only)
// ============================================================

// TCP receive callback — K/N-safe types only, no nw_content_context_t or nw_error_t.
// error_domain: 0=none, 1=posix, 2=dns, 3=tls, 4=unknown
typedef void (^nw_helper_tcp_receive_handler_t)(
    NSData * _Nullable content,
    NSNumber * _Nonnull is_complete,
    int32_t error_domain,
    int32_t error_code,
    NSString * _Nullable error_desc);

// TCP receive — wraps nw_connection_receive with K/N-safe callback
void nw_helper_tcp_receive(
    nw_connection_t _Nonnull connection,
    uint32_t minimum_incomplete_length,
    uint32_t maximum_length,
    nw_helper_tcp_receive_handler_t _Nonnull handler);

// TCP send callback — K/N-safe types, same error decomposition as receive.
// error_domain: 0=none (success), 1=posix, 2=dns, 3=tls, 4=unknown
typedef void (^nw_helper_tcp_send_handler_t)(
    int32_t error_domain,
    int32_t error_code,
    NSString * _Nullable error_desc);

// TCP send — wraps nw_connection_send with default message context
void nw_helper_send_tcp(
    nw_connection_t _Nonnull connection,
    NSData * _Nullable data,
    nw_helper_tcp_send_handler_t _Nonnull completion);

// TCP half-close — a send of no bytes with the final-message context: once every earlier send is out, a FIN.
// Receives go on until the peer's end. Plain TCP only: under TLS it completes but sends nothing (see shutdownWrite).
void nw_helper_send_tcp_final(
    nw_connection_t _Nonnull connection,
    nw_helper_tcp_send_handler_t _Nonnull completion);

// TCP gather send — copies [count] byte ranges, in order, into one block now and sends it with ONE
// nw_connection_send (the caller's memory is free again on return). Returns 0, or -1 when the block
// could not be allocated (nothing was sent and the completion is not called).
int32_t nw_helper_send_tcp_gather(
    nw_connection_t _Nonnull connection,
    const uint8_t * _Nonnull const * _Nonnull pointers,
    const size_t * _Nonnull lengths,
    int32_t count,
    nw_helper_tcp_send_handler_t _Nonnull completion);

// ============================================================
// Server listener
// ============================================================

// Listener callback types
typedef void (^nw_helper_listener_new_connection_t)(nw_connection_t _Nonnull connection);
typedef void (^nw_helper_listener_state_handler_t)(
    int32_t state,
    int32_t error_domain,
    int32_t error_code,
    NSString * _Nullable error_desc,
    uint64_t nw_entry_ns);

nw_listener_t _Nullable nw_helper_create_listener(int32_t port, int32_t backlog);

// A port for a dual-stack listener whose IPv4 half is free too: [port], or for 0 one drawn from the
// IPv6 table. Probes with throwaway sockets it closes again. Returns the port, or -errno when its
// IPv4 half (or, for 0, any IPv6 port) cannot be had. See NWServerWrapper.portOwnedForIpv4.
int32_t nw_helper_listen_port_probe(int32_t port);

void nw_helper_listener_set_new_connection_handler(
    nw_listener_t _Nonnull listener,
    nw_helper_listener_new_connection_t _Nonnull handler);

void nw_helper_listener_set_state_handler(
    nw_listener_t _Nonnull listener,
    nw_helper_listener_state_handler_t _Nonnull handler);

void nw_helper_listener_start(nw_listener_t _Nonnull listener);
void nw_helper_listener_cancel(nw_listener_t _Nonnull listener);
int32_t nw_helper_listener_port(nw_listener_t _Nonnull listener);

// ============================================================
// WebSocket send/receive
// ============================================================

// WebSocket-aware receive callback — all NW types resolved in C.
// Only K/N-safe types cross the boundary: NSData, int32_t, NSNumber, NSError.
typedef void (^nw_ws_receive_handler_t)(
    NSData * _Nullable content,
    int32_t opcode,
    int32_t close_code,
    NSNumber * _Nonnull is_complete,
    NSError * _Nullable error);

// Wraps nw_connection_receive_message for WebSocket —
// extracts opcode and close_code from context metadata in C.
void nw_helper_ws_receive_message(
    nw_connection_t _Nonnull connection,
    nw_ws_receive_handler_t _Nonnull handler);

// Send completion callback
typedef void (^nw_helper_send_completion_t)(NSError * _Nullable error);

// WebSocket-aware async send — creates WS metadata + context in C
void nw_helper_ws_send(
    nw_connection_t _Nonnull connection,
    NSData * _Nullable data,
    int32_t opcode,
    int32_t close_code,
    nw_helper_send_completion_t _Nonnull completion);

// ============================================================
// Port availability check
// ============================================================

NSNumber * _Nonnull nw_helper_is_port_available(int32_t port);

// ============================================================
// Network awareness — MOVED OUT (issue #269)
// ============================================================
//
// The NWPathMonitor bridge (nw_helper_create_path_monitor + set_update_handler/start/cancel) and the
// getifaddrs scan (nw_helper_enumerate_interfaces), with their block typedefs, now live in
// network-monitor/src/nativeInterop/cinterop/nm_network_helpers.h alongside their only callers —
// AppleNetworkMonitor and listNetworkInterfaces(), which moved to :network-monitor together so
// they can share LinuxNetworkMonitor.classifyLinkKind without it becoming public API.
//
// Two cinterops on one classpath must not both declare the same helper, so they are declared THERE and
// not here. :socket reaches all of it through `api(project(":network-monitor"))`. What remains in this
// header is exactly what :socket still calls: TCP/TLS connections, WebSocket, and the listener.

#endif /* NW_HELPERS_H */
