#ifndef NW_HELPERS_H
#define NW_HELPERS_H

#include <Network/Network.h>
#include <Foundation/Foundation.h>

// ============================================================
// TLS identity (a PKCS#12 store or a PEM chain and key, in process memory only)
// ============================================================

// Why an identity could not be made: the store's own faults (the Kotlin TlsIdentityFault of the same name), or the system's.
static const int32_t IdentityFaultUnreadable = 1;
static const int32_t IdentityFaultIncomplete = 2;
static const int32_t IdentityFaultWrongPassword = 3;
// Not known to be the store's fault: the system failed, or gave no identity and no reason. The status says what it answered.
static const int32_t IdentityFaultSystem = 4;
// Of a PEM identity: the key is no RSA or EC key this system takes, it is not the leaf's, or this system has no SecIdentityCreate.
static const int32_t IdentityFaultUnsupportedKey = 5;
static const int32_t IdentityFaultKeyDoesNotMatch = 6;
static const int32_t IdentityFaultNoPem = 7;

// An identity is an opaque object (a sec_identity_t, which Kotlin never touches), reference counted by Kotlin and released
// with it. Nothing is written to any keychain: the key lives in this process only.

// An identity from a PKCS#12 store opened with [password], imported to memory only (kSecImportToMemoryOnly), or nil. [status] is what
// SecPKCS12Import answered (errSecAllocate when it gave an identity and no sec_identity_t could be made of it);
// nw_helper_identity_fault says what a nil means.
id _Nullable nw_helper_identity_from_pkcs12(NSData * _Nonnull store, NSString * _Nonnull password, int32_t * _Nonnull status);

// Why [store] gave no identity although SecPKCS12Import answered [status]: an IdentityFault.
//
// errSecSuccess does not say that the store lacks one. SecPKCS12Import evaluates the trust of the chain on its way, and when the
// trust service gives no chain it leaves the identity out and still answers errSecSuccess, exactly as for a store with no key. So the
// store is asked: Incomplete only when it shows no private key, or no certificate.
int32_t nw_helper_identity_fault(NSData * _Nonnull store, int32_t status);

// An identity from the PEM certificates of [chain], leaf first, and the one unencrypted PKCS#8 key of [key], or nil with the IdentityFault in
// [fault]. The key is made by SecKeyCreateWithData and joined to the leaf by SecIdentityCreate, which both write to no keychain.
id _Nullable nw_helper_identity_from_pem(NSData * _Nonnull chain, NSData * _Nonnull key, int32_t * _Nonnull fault);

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

// Whether the handshake goes on. Network.framework waits for it, holding no thread; it must be called exactly once, from any thread, also
// when the connection has ended meanwhile.
typedef void (^nw_helper_verdict_t)(bool accepted);

// Asked for a verdict on the server, on a queue of Security.framework, before the client's next flight and so before its certificate.
// Never called on a connection that checks nothing, resumes a session, or ends before the server's certificate came.
// status: 0 when Security.framework accepted the chain, or was not asked about it (ConnectionSecurityTlsJudged), else its status.
// sent: the certificates (DER) the server sent, its own first.
// path: those the chain was checked by (DER), the server's own first and the root last; empty when status is not 0 or nothing was checked.
typedef void (^nw_helper_judge_t)(
    int32_t status,
    NSArray<NSData *> * _Nonnull sent,
    NSArray<NSData *> * _Nonnull path,
    nw_helper_verdict_t _Nonnull verdict);

// The SHA-256 of the public key (SubjectPublicKeyInfo) of the certificate [der], or nil when it cannot be told for sure: it is no
// certificate, or the key read from its bytes is not the one Security.framework reads.
NSData * _Nullable nw_helper_key_sha256(NSData * _Nonnull der);

// The SHA-256 of [data].
NSData * _Nonnull nw_helper_sha256(NSData * _Nonnull data);

// Create a TCP connection (replaces Swift ClientSocketWrapper.init).
// No-delay (nw_tcp_options_set_no_delay) is always on: without it, sequential request/response messaging stalls on
// Nagle + delayed-ACK.
// host: the name or literal connected to. server_name: the name TLS sends (SNI) and checks the certificate against;
// it differs from host when the caller resolved the name itself, and such a connection resumes no session and offers none.
// security: one of the ConnectionSecurity constants below.
// anchor_certificates: DER certificates (NSData) the chain may lead to; nil for the system's roots alone. A connection given anchors
// resumes no session and offers none.
// system_too: whether the system's roots count beside anchor_certificates.
// keeps_sessions: whether the connection may resume a session, and leave one, among those of the connections with the same security. Only for
// a check that is [security] and nothing more: a resumed session is not judged.
// alpn: the TLS ALPN offer (NSString names, most preferred first); nil or empty offers none.
// identity: the client certificate and key to present when the server asks for one (mutual TLS); nil presents none. A connection
// given one resumes no session and offers none to others.
// min_minor: the lowest TLS version offered, as the minor of 1.x: 2 for TLS 1.2, 3 for TLS 1.3; plain connections ignore it.
// required_interface_type: the nw_interface_type_t the connection must use (1 Wi-Fi, 2 cellular, 3 wired), whatever the default route is; 0 for any.
// judge: asked for the verdict on the server.
nw_connection_t _Nullable nw_helper_create_tcp_connection(
    const char * _Nonnull host,
    uint16_t port,
    const char * _Nonnull server_name,
    int32_t security,
    NSArray<NSData *> * _Nullable anchor_certificates,
    bool system_too,
    bool keeps_sessions,
    int32_t timeout_seconds,
    NSNumber * _Nonnull keep_alive,
    NSArray<NSString *> * _Nullable alpn,
    id _Nullable identity,
    int32_t min_minor,
    int32_t required_interface_type,
    nw_helper_judge_t _Nonnull judge);

// The application protocol a ready TLS connection's handshake settled on (ALPN), or nil for none.
NSString * _Nullable nw_helper_tls_negotiated_protocol(nw_connection_t _Nonnull conn);

// The DER certificates (leaf first) the peer of a ready TLS connection presented, or nil when it presented none.
NSArray<NSData *> * _Nullable nw_helper_tls_peer_certificates(nw_connection_t _Nonnull conn);

// The TLS version a ready TLS connection's handshake settled on, as its wire code (0x0304 = TLS 1.3),
// or 0 when the connection has no TLS metadata.
int32_t nw_helper_tls_negotiated_version(nw_connection_t _Nonnull conn);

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
// TLS whose judge alone decides: Security.framework is not asked about the chain.
static const int32_t ConnectionSecurityTlsJudged = 4;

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

// Gives the connection its queue and its state handler: once, before nw_helper_start. `failed` is told only after every answer
// (send, receive) that Network.framework gave before it has been handled; `failed` with ENETDOWN is also how it reports a
// connection whose two directions both ended in order.
void nw_helper_set_state_handler(
    nw_connection_t _Nonnull conn,
    nw_helper_state_handler_t _Nonnull handler);

// After nw_helper_set_state_handler, which gives the connection its queue.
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

// The peer's IP address: 4 (its 32 bits in *hi, host order) or 6 (*hi and *lo, host order), or 0 when the system does not tell it.
int32_t nw_helper_remote_address(nw_connection_t _Nonnull conn, uint64_t *_Nonnull hi, uint64_t *_Nonnull lo);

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

// A send of no bytes with the default context: puts nothing on the wire. Under TLS a send with bytes completes while its last
// records are still inside Network.framework, where a cancel drops them; this one, sent after it, completes once they are out.
void nw_helper_send_nothing(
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

// keep_alive: the TCP option every accepted connection takes, as a dialled one does (no-delay is always on).
nw_listener_t _Nullable nw_helper_create_listener(int32_t port, bool keep_alive, const char * _Nullable host, int32_t ip_version);

// With a [host] (an address literal; empty means none) the port is drawn from, or proven free on, that one address; without one:
// a port for a dual-stack listener whose IPv4 half is free too: [port], or for 0 one drawn from the
// IPv6 table. Probes with throwaway sockets it closes again. Returns the port, or -errno when its
// IPv4 half (or, for 0, any IPv6 port) cannot be had. See NWTcpListener.portOwnedForIpv4.
// [drawn] is the port the probe was working on and [step] the step it ended at, for a refusal's report:
// 1 the IPv6 draw, 2 the IPv4 wildcard bind, 3 the IPv4 loopback bind, 0 none refused.
// [candidate], read only when [port] is 0: the port to try in place of the system's draw, held to the same proofs; 0 lets the system draw.
int32_t nw_helper_listen_port_probe(int32_t port, int32_t candidate, const char * _Nullable host, int32_t * _Nonnull drawn, int32_t * _Nonnull step);

// Client authentication of a TLS listener.
static const int32_t ServerClientAuthNone = 0;
// A certificate is required; one the trust refuses, or none, fails the handshake.
static const int32_t ServerClientAuthRequired = 2;

// A listener whose every connection completes a TLS handshake before it is ready: it presents [identity], picks from [alpn]
// (NSString names, most preferred first), refuses TLS older than 1.[min_minor] (2 or 3), and asks the client for a
// certificate as [client_auth] says. [client_anchors]: the roots (DER) a client certificate must lead to, and
// with [system_too] the system's beside them; nil trusts the system's.
nw_listener_t _Nullable nw_helper_create_tls_listener(
    int32_t port,
    id _Nonnull identity,
    NSArray<NSString *> * _Nullable alpn,
    int32_t min_minor,
    int32_t client_auth,
    NSArray<NSData *> * _Nullable client_anchors,
    bool system_too,
    bool keep_alive,
    const char * _Nullable host,
    int32_t ip_version);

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
// header is exactly what :socket still calls: TCP/TLS connections and the listener.

#endif /* NW_HELPERS_H */
