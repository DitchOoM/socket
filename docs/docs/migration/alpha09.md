---
sidebar_position: 1
title: Migrating from 5.0.0-alpha08 to 5.0.0-alpha09
---

# Migrating from 5.0.0-alpha08 to 5.0.0-alpha09

alpha09 changes the shape of every connect and bind. Nothing here is a behavior rewrite, but almost every call site that opens a
socket needs a mechanical edit, and some imports move. This page lists each change with the alpha08 code and the alpha09 code, then a
[find and replace table](#find-and-replace) for the edits you can script.

**Do you need to do anything?** Yes, if your code calls `connect`, `bind`, `withHttp3Connection`, `withHttp3Server`, `UdpSocket`
with a host `String`, reads a `TransportConfig` TLS or option setting, or imports a TCP, TLS or trace type from `com.ditchoom.transport`.
Everything else is unchanged. The compiler finds every site: no runtime behavior depends on an edit you forget.

The change in one line: **every connect and bind takes one typed value that says where (`Dial`, `BindTo`), runs on an owner
(`ConnectionScope`) that ends it, and takes its TCP and TLS settings as arguments of the call, not as fields of `TransportConfig`.**

## Contents

1. [Artifacts and the BOM](#artifacts-and-the-bom)
2. [The connection owner](#the-connection-owner)
3. [Typed dial and bind](#typed-dial-and-bind)
4. [Where a failure happened](#where-a-failure-happened)
5. [Packages and modules that moved](#packages-and-modules-that-moved)
6. [TCP and TLS settings are arguments](#tcp-and-tls-settings-are-arguments)
7. [QUIC on datagram links](#quic-on-datagram-links)
8. [Reads that copy are gone](#reads-that-copy-are-gone)
9. [Removed and internal declarations](#removed-and-internal-declarations)
10. [Find and replace](#find-and-replace)
11. [Known limits](#known-limits)

## Artifacts and the BOM

One new artifact, `address`, holds the typed address values. It has no dependencies. Every module that takes a `Dial` or a `BindTo`
brings it in with `api`, so you add it yourself only if you build these values in a module that depends on nothing else.

```kotlin skip="Gradle build script"
dependencies {
    implementation(platform("com.ditchoom:socket-bom:5.0.0-alpha09"))
    implementation("com.ditchoom:tcp")      // TCP and TLS; brings address, transport, io, outcome
    implementation("com.ditchoom:address")  // only if you build Dial / BindTo values in a module that has no other socket dependency
}
```

The BOM lists every published artifact at one version: `address`, `file`, `http`, `http-core`, `http-json`, `http-ksp`, `http1`, `http2`,
`http3`, `io`, `io-loop`, `io-testkit`, `network-monitor`, `outcome`, `quic`, `quic-quiche`, the `quic-quiche-natives-*` set,
`quic-trace-tools`, `sans-io`, `sans-io-call`, `sans-io-testkit`, `tcp`, the `tcp-natives-*` set, `testkit`, `testsuite`, `trace`,
`transport`, `transport-network`, `udp`, the `udp-natives-*` set and `webtransport`. Only `address` is new in this release. The `trace`
and `tcp` artifacts already existed; what changed is the code they hold ([see below](#packages-and-modules-that-moved)).

## The connection owner

Every socket now belongs to an owner, `ConnectionScope`. The owner ends what it holds: gracefully (a FIN, `close_notify` under TLS, a
QUIC `CONNECTION_CLOSE`, an HTTP/3 GOAWAY) or immediately (a reset). When it ends it answers a `ShutdownReport` that says what did not
arrive. A connection that ends by itself leaves its owner.

There are three forms of each `connect*` and `bind*`:

| form | the connection or listener is | ends |
|---|---|---|
| `scope.connectTcp(...)` | yours to use, answered as `Outcome<TcpConnection>` | with the owner, or earlier through `close(how)` |
| `scope.connectTcp(...) { }` | the block's receiver | when the block ends |
| `connectTcp(...) { }` (no owner named) | the block's receiver | when the block ends; it has an owner of its own |

The no-owner block form is the closest to alpha08's `connect`. Most one-shot code only needs the call renamed.

### TCP

```kotlin skip="alpha08 API: the code this page replaces"
// alpha08
val text = TcpConnection.connect("example.com", 80, config) { read { readString() } }
    .orReturn { return Outcome.failed(it) }

TcpListener.bind(7000, config) {
    serve { readEach { write(this) } }
}.orReturn { return Outcome.failed(it) }
```

```kotlin
// alpha09
val text = connectTcp(Dial("example.com", 80), ClientTls.Plaintext) { read { readString() } }
    .orReturn { return Outcome.failed(it) }

bindTcp(BindTo.anyAddress(Port(7000)), ServerTls.Plaintext) {
    serve { readEach { write(this) } }
}.orReturn { return Outcome.failed(it) }
```

`TcpListener.bind` answered a `BoundServer`. `bindTcp` answers the `TcpListener` itself.

A long-lived server, bound on an owner you keep:

```kotlin
suspend fun ConnectionScope.run(): Outcome<Unit, Failure> {
    val server = bindTcp(BindTo.anyAddress(Port(8080)), ServerTls.Plaintext, backlog = Backlog.OsDefault)
        .orReturn { return Outcome.failed(it) }
    println("listening on ${server.port}")
    server.serve { readEach { write(this) } }   // returns once the server stopped accepting and every handler returned
    return Outcome.Ok
}
```

### Shutdown, ShutdownReport and Unfinished

```kotlin skip="the shape of the real types, shown for reading"
sealed interface Shutdown {
    data class Graceful(val within: Duration = 10.seconds) : Shutdown   // finish what was written, say goodbye; what is left at `within` is cut
    data object Immediate : Shutdown                                    // drop the queues, one goodbye, close
}

sealed interface ShutdownReport {
    sealed interface Clean : ShutdownReport {             // nothing is known to be missing (from alpha23 on: Confirmed or HandedOver)
        data object Confirmed : Clean
        class HandedOver(val connections: Int) : Clean
    }
    class Incomplete(val unfinished: List<Unfinished>, val unseen: Int) : ShutdownReport
}
```

- `owner.shutdown(how)` ends everything the owner holds and answers the report. Called twice, you get one shutdown and the same
  report; `Shutdown.Immediate` overtakes a graceful one that is running.
- `connection.close(how)` (`TcpConnection`, `QuicConnection`, datagram links, `Http3Connection`) ends one connection and answers its own report.
- `Unfinished` is one connection, server or link that ended with something missing. Each protocol has its own type worded in its own
  delivery words: `TcpUnfinished`, `QuicUnfinished` (per stream: `notSent`, `sentNoAck`, `acked`), `Http3Unfinished`, `HttpUnfinished`,
  `WebTransportUnfinished`, `LinkUnfinished`. `unseen` counts the connections whose last bytes the system took, where nobody can see
  whether they arrived (TCP on JVM, Android and Node).
- A throw out of a handler ends the smallest unit that threw. `OnThrow.Cut` (the default) resets that connection; `OnThrow.Finish`
  ends it as if the handler had returned. Set it per owner with `connectionScope(onThrow = ...)` or `owner.group(onThrow = ...)`.

```kotlin given="owner: ConnectionScope"
val report = owner.shutdown(Shutdown.Graceful(30.seconds))
when (report) {
    is ShutdownReport.Clean -> println("nothing is missing")
    is ShutdownReport.Incomplete -> report.unfinished.forEach { println(it) }
}
```

### Drain and onDrain

A rolling deploy asks clients to go elsewhere before the server dies. `owner.drain(over, each)` ends every connection gracefully,
spread evenly over `over` (oldest first), each within `each`'s limit; new opens are refused at once. `onDrain` is what a connection
runs right before its graceful end: your own "please move" for raw TCP. A throw out of `onDrain` is told to the observer as
`ScopeDrainThrew` and changes nothing else; the goodbye follows.

```kotlin
suspend fun ConnectionScope.serveAndDrain(): Outcome<Unit, Failure> {
    val server = bindTcp(BindTo.anyAddress(Port(7000)), ServerTls.Plaintext).orReturn { return Outcome.failed(it) }
    server.serve(onDrain = { write { writeText("MOVE\n") } }) { readEach { write(this) } }
    return Outcome.Ok
}

suspend fun rollingDeploy(owner: ConnectionScope) {
    val report = owner.drain(over = 30.seconds, each = Shutdown.Graceful(10.seconds))
    println(report)
}
```

QUIC takes the same `serve(group, onDrain, handler)`. For HTTP/3 the drain is the GOAWAY pair of RFC 9114 section 5.2; see
[HTTP/3](../http3/intro#going-away-goaway-twice-requests-finish).

### Stopping a listener: `QuicListener.close()` is gone

alpha08's `QuicListener.close()` stopped accepting and closed every connection in one call. That is two decisions and now has two names:

```kotlin skip="alpha08 API: the code this page replaces"
// alpha08
listener.close()
```

```kotlin given="listener: QuicListener<QuicConnection>, owner: ConnectionScope"
listener.stopAccepting()              // refuse new clients; the connections it has go on, the port stays bound for them
owner.shutdown(Shutdown.Graceful())   // end the connections the owner holds, then the listener's socket
```

`TcpListener`, `Http3Server` and `QuicListener` all have `stopAccepting()`. Binding with the block form calls it when the block ends.

### QUIC, HTTP/3, HTTP and WebTransport

```kotlin skip="alpha08 API: the code this page replaces"
// alpha08
QuicConnection.connect(Quiche, "example.com", 443, Alpn("myproto")) { ... }
QuicListener.bind(Quiche, 4433, Alpn("myproto"), tls) { serve { ... } }
withHttp3Connection(Quiche, "example.com", port = 443) { request(...) }
withHttp3Server(Quiche, port = 4433, tls = tls, onRequest = { ... }) { awaitCancellation() }
connection.connectWebTransport(WebTransportRequest(authority = "example.com", path = "/wt")) { ... }
Http(TcpConnection.transport("example.com", 443, config), Authority("example.com:443"))
```

```kotlin given="identity: TlsIdentity"
// alpha09
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.h3.client.connectHttp3
import com.ditchoom.http.h3.server.bindHttp3
import com.ditchoom.http.h3.webtransport.Http3WebTransport
import com.ditchoom.sansio.Fields
import com.ditchoom.webtransport.connectWebTransport

connectQuic(Quiche, Dial("example.com", 443), Alpn("myproto")) { /* this: QuicConnection */ }
bindQuic(Quiche, BindTo.anyAddress(Port(4433)), Alpn("myproto"), QuicTlsConfig.of(identity)) { serve { } }
connectHttp3(Quiche, Origin.Https("example.com", 443)) { /* this: Http3Connection */ }
bindHttp3(Quiche, BindTo.Ephemeral, QuicTlsConfig.of(identity)) { serve { respond(ResponseHead(Status.Ok, HttpVersion.Http3, Fields.Empty)) } }
connectWebTransport(Http3WebTransport(Quiche), Url.Https("https://example.com/wt")) { /* this: WebTransportSession */ }
```

HTTP/1.1 and HTTP/2 clients live on an owner and take an `Origin`:

```kotlin skip="the alpha09 entry point; since alpha11 a client is made with httpClient(), see the HTTP client page"
import com.ditchoom.http.client.http
import com.ditchoom.sansio.ExperimentalSansIoApi

@OptIn(ExperimentalSansIoApi::class)
suspend fun httpClient(owner: ConnectionScope): ShutdownReport {
    val origin = Origin.Https("example.com", 443)
    val client = owner.http(TcpConnection.transport(origin.dial, TransportConfig.Default, tls = TlsConfig.Default), origin)
    return client.shutdown()   // the pooled connections end with the owner, or here
}
```

- The WebTransport session, and the HTTP/3 connection under it, belong to the owner and end with it. Sessions the connection's end
  cut are named in the report as `WebTransportUnfinished`.
- `Http3Connection.close(how)` and `Http3Server.stopAccepting()` send the GOAWAY pair; in-flight requests finish, and a request
  that did not finish by the limit comes back as `Http3Unfinished` (`NotSent` or `SentNoAck`).
- A request body that throws resets its stream with `H3_INTERNAL_ERROR` (HTTP/3) or `INTERNAL_ERROR` (HTTP/2); a cancel stays
  `H3_REQUEST_CANCELLED`, so the server never reads a cut upload as a whole one.

### UDP

```kotlin skip="alpha08 API: the code this page replaces"
// alpha08
val ch = UdpSocket.bind(localPort = 5000)
val out = UdpSocket.connect("time.example", 123)
val mc = UdpSocket.bindMulticast(5353, AddressFamily.IPv4)
```

```kotlin
// alpha09
import com.ditchoom.udp.bindUdp
import com.ditchoom.udp.bindUdpMulticast
import com.ditchoom.udp.openUdp

connectionScope {
    val ch = bindUdp(BindTo.anyAddress(Port(5000))).orReturn { return@connectionScope Outcome.failed(it) }
    val out = openUdp(Dial("time.example", 123)).orReturn { return@connectionScope Outcome.failed(it) }
    val mc = bindUdpMulticast(Port(5353), IpFamily.V4).orReturn { return@connectionScope Outcome.failed(it) }
}
```

Channels belong to the owner like connections do. `openUdp` takes a `Dial.HostPort` only: opening one has no handshake, so
it has nothing to race across endpoints.

## Typed dial and bind

Where a connect goes, and where a bind listens, are values. They live in the new `address` module, package `com.ditchoom.address`, and
depend on nothing.

| type | what it is |
|---|---|
| `Port` | a port, 1 to 65535 (a value class). A connect takes a `Port`, so the compiler refuses a dial to port 0 |
| `LocalPort` | a bind's port: `LocalPort.Ephemeral` (the system picks) or `LocalPort.At(port)` |
| `Host` | what a connect names: `Host.Name` (a DNS name, lower case, IDN as its A-label) or `Host.Literal(ip)` |
| `IpAddress` | `IpAddress.V4` or `IpAddress.V6` (with its zone); every spelling of one address is one value |
| `SocketAddress(ip, port)` | one resolved endpoint |
| `Dial` | where a connect goes: `Dial.HostPort(host, port)`, or `Dial.Endpoints(first, more, identity)` |
| `BindTo` | where a bind listens: an address (`anyAddress`, `loopback`, `at`) and a `LocalPort` |
| `Backlog` | `Backlog.OsDefault` or `Backlog.AtMost.of(n)` |
| `Origin`, `Url` | in `http-core` (`com.ditchoom.http`): scheme, host and port, and a request target. `Origin.Https` and `Url.Https` for HTTP/3 and WebTransport |

### Writing one in code, and parsing one from text

Two doors, one validator. A value written in code **throws** a typed fault for a wrong literal (`PortOutOfRange`, `InvalidHost`,
`InvalidDial`, `InvalidUrl`). Text from outside (user input, a config file) goes through `parse`, which **never throws** and answers a
sealed result you handle with `when`.

```kotlin
val a = Dial("example.com", 443)              // HostPort(Host.Name, Port(443)); throws InvalidDial on a bad host or port
val b = Dial.loopback(Port(8080))             // 127.0.0.1:8080; the local-server and test case
val c = Dial(Host("api.internal"), Port(443))

when (val parsed = Dial.parse("[::1]:8443")) {
    is DialParse.Parsed -> println("dial ${parsed.dial}")
    is DialParse.Invalid -> println("not an address: ${parsed.problem}")
}

val bind = BindTo.anyAddress(Port(7000))      // every local address, both families where the platform can
val local = BindTo.loopback(LocalPort.Ephemeral, IpFamily.V6)
val where = BindTo.at(IpAddress("192.0.2.7"), Port(9000))
val tests = BindTo.Ephemeral                  // read the port back from the listener: it is a Port, never 0
```

### Dial an address and verify a name

alpha08 could not say "connect to this address, check the certificate for that name". `Dial.Endpoints` does, for TCP and QUIC:

```kotlin
val dial = Dial.Endpoints(
    first = SocketAddress(IpAddress("10.0.0.5"), Port(443)),
    more = listOf(SocketAddress(IpAddress("2001:db8::5"), Port(4433))),   // each endpoint has its own port
    identity = Host("api.internal"),                                      // the SNI and the certificate's reference name
)
```

The TLS server name comes from `Dial.identity` and nowhere else (`TlsConfig` has no server-name override). A `Host.Name` sends its
A-label as SNI and is the certificate's reference identity; a `Host.Literal` sends no SNI and is matched against IP SANs.

`QuicPeer.Named` is `Dial.HostPort`; `QuicPeer.Candidates` is `Dial.Endpoints`, now non-empty by type.

### Wildcard binds say which families they take

The `"::"` string sentinel for "every address" is gone. `BindTo.anyAddress(port, stack)` takes `Stack.Dual` (the default),
`Stack.V4Only` or `Stack.V6Only`, because the platforms differ in what a dual-stack wildcard does.

### HTTP and WebTransport

```kotlin skip="alpha08 API: the code this page replaces"
// alpha08
connectWebTransport("https://example.com:4433/wt") { ... }    // a bad URL failed at run time as InvalidUrl
```

```kotlin skip="the alpha09 entry point; since alpha17 it is connectWebTransport(Http3WebTransport(Quiche), url), see the WebTransport page"
// alpha09
import com.ditchoom.http.UrlParse
import com.ditchoom.http.h3.webtransport.connectWebTransport

connectWebTransport(Quiche, Url.Https("https://example.com:4433/wt")) { /* this: WebTransportSession */ }

suspend fun fromUserInput(input: String): Outcome<Unit> {
    when (val parsed = Url.parse(input)) {
        is UrlParse.Parsed ->
            when (val url = parsed.url) {
                is Url.Https -> connectWebTransport(Quiche, url) { }.orReturn { return Outcome.failed(it) }
                is Url.Http -> println("WebTransport needs https")
            }
        is UrlParse.Invalid -> println(parsed.problem)
    }
    return Outcome.Ok
}
```

An invalid URL can no longer reach a connect. `Origin.authority` gives the `host[:port]` text with brackets for IPv6 and the port left
out when it is the scheme's default, so you no longer assemble it by hand. `Origin` and `Url` are `@ExperimentalHttpApi` until the
HTTP family's 1.0: opt in once in your build.

## Where a failure happened

Failures that carried `host: String?` and `port: Int = -1` now carry a typed value. `Dialed` is sealed and has two cases, because a
failure knows exactly one of two things:

```kotlin skip="the shape of the real type, shown for reading"
sealed interface Dialed {
    class Target(val dial: Dial) : Dialed                                  // the connect's own target: the platform raced the endpoints, or none was reached yet
    class Endpoint(val address: SocketAddress, val target: Dial) : Dialed  // one resolved endpoint failed
}
```

```kotlin skip="alpha08 API: the code this page replaces"
// alpha08
catch (e: SocketConnectionException.Refused) { log("refused ${e.host ?: "?"}:${e.port}") }
is Unreachable -> println("retry later: ${why.why}")           // where? unknown
```

```kotlin skip="alpha09 API: SocketConnectionException is gone in alpha10, see the failure tree there"
println("retry later: ${why.why} at ${why.dialed}")
println("${e.reason} at ${e.dialed}")

when (val d = why.dialed) {
    is Dialed.Endpoint -> println("${d.address} refused (dialing ${d.target.identity})")
    is Dialed.Target -> println("no endpoint of ${d.dial.identity} answered")
}
```

| alpha08 | alpha09 |
|---|---|
| `Unreachable(why)` | `Unreachable(why, dialed: Dialed)` |
| `NotBound(port: Int, why)` | `NotBound(at: BindTo, why)` |
| `SocketConnectionException.Refused(host, port, cause, platformError)` | `Refused(dialed, platform, cause)`; every subtype has `dialed` |
| `SocketTimeoutException(context, localStall, host, port, cause)` | `SocketTimeoutException(context, localStall, cause)`; the connect's `TimeoutContext.Connect(deadline, dialed)` carries where |
| `SocketUnknownHostException(hostname: String?, ...)` | `SocketUnknownHostException(name: Host.Name, answer, cause)` |
| `UdpBindException(host, port, error)`, `UdpNotBound(host, port, error)` | `UdpBindException(at: BindTo, error)`, `UdpNotBound(at: BindTo, error)` |
| `TraceEvent.PathState(at, phase, localHost, localPort)` | `PathState(at, phase, local: LocalAddress)` |
| `OpenCall(kind, target: String, replay)` (interceptors) | `OpenCall(kind, target: OpenTarget, replay)`; `OpenTarget` is `Dial(dial)` or `Bind(at)`, so an interceptor no longer parses text |

New: `SocketResourceException` is what the platform raises when it runs out of a resource (descriptors, memory) in a place that names
no connect target: an accept, an open, a read. A connect that ran out of one is a `SocketConnectionException.Other`, which names where it
was going.

Trace lines and `describe()` facts print `Dialed` as the text they printed before (`example.com:443`), so recorded traces stay readable.
The trace format version went up by one because the field changed shape.

## Packages and modules that moved

The root `transport` module held three things most users never touch. They moved out, so a UDP or QUIC user no longer compiles TCP.

| what | alpha08 | alpha09 |
|---|---|---|
| TCP code: `TcpConnection`, `TcpClientConnection`, `TcpListener`, `TcpOption`, `TcpOptions`, `KernelBuffer`, `SocketController`, `MemoryLink`, `LinkStats`, `AdaptiveReadSize`, `ReadBufferSource`, `OrderedWrites` and the frame handler types | `com.ditchoom.transport` (and `.io`), root module | `com.ditchoom.tcp`, module `:tcp` |
| TLS settings: `TlsConfig`, `TlsServerConfig` | `com.ditchoom.transport` | `com.ditchoom.tcp`, module `:tcp` |
| TLS vocabulary shared with QUIC: `ApplicationProtocol`, `CertificateCheck`, `ClientAuth`, `ClientTrust`, `HostnameCheck`, `TlsIdentity`, `TlsVersion`, `Tls` and the rest | `com.ditchoom.transport` | `com.ditchoom.transport.tls` (same module) |
| Trace model: `TraceEvent`, `TraceSink`, `TracePath` and friends | `com.ditchoom.transport.trace` | `com.ditchoom.trace`, module `:trace` |
| Network facts: `Traced*` | `com.ditchoom.transport.trace.net` | `com.ditchoom.trace.net` |
| OS network readings: `Cellular*`, `OsLink`, `OsNetwork*` | `com.ditchoom.transport.trace.osnet` | `com.ditchoom.trace.osnet` |
| `SocketAddress`, `IpFamily`, `InterfaceIndex` | `com.ditchoom.transport`, `com.ditchoom.network` | `com.ditchoom.address` |
| `BindingPlatform` | `com.ditchoom.transport` | `com.ditchoom.transport.network` |
| `Authority` | `com.ditchoom.http.client` | `com.ditchoom.http` |

Stays in `com.ditchoom.transport` (module `:transport`): `TransportConfig`, `ConnectionScope`, `Shutdown`, `ShutdownReport`, the
dial failures (`Unreachable`, `Untrusted`, `NotBound`, `NoCommonProtocol`), the socket exceptions, interception and the observer.

New imports for the common case:

```kotlin skip="the imports a file now needs"
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.tcp.bindTcp
import com.ditchoom.tcp.connectTcp
import com.ditchoom.trace.TraceEvent
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Shutdown
```

A build that only used UDP or QUIC and named no TCP or TLS-config type needs no new dependency and no import change except
`SocketAddress`, `IpFamily` and the trace packages.

## TCP and TLS settings are arguments

`TransportConfig` no longer names a TCP or TLS type. It holds what every transport shares: the clock set, the buffer factory,
timeouts (`connectTimeout`, `readPolicy`, `writePolicy`), `io` (`IoTuning`), `nameResolution`, `connectPacing`, interceptors, the observer
and its `disclosure`, `slowStep`, `redialHints`, `heldBytes`, `maxFrameBytes`, `sendBudget`, `descriptorLimit`, and the new `endWork` (what
runs an owner's ending work).

What came out of it becomes a typed argument of `connectTcp`, `bindTcp` and `TcpConnection.transport`:

| alpha08, on `TransportConfig` | alpha09, argument of the call |
|---|---|
| `withTls(TlsConfig.Default)`, `withoutTls()` | `tls: ClientTls = ClientTls.Plaintext`; pass a `TlsConfig` |
| `withServerTls(TlsServerConfig(...))` | `tls: ServerTls = ServerTls.Plaintext` on `bindTcp`; pass a `TlsServerConfig` |
| `withNoDelay()`, the socket options of `IoTuning` | `options: TcpOptions = TcpOptions.Default`, then `.withKeepAlive()`, `.withReceiveBuffer(...)`; no-delay is always on since alpha14, so leave `withNoDelay()` out |
| `withNetwork(fakeNetwork)` | not a parameter: call `fakeNetwork.connectTcp(...)` / `fakeNetwork.bindTcp(...)` from `:testkit` |

```kotlin skip="alpha08 API: the code this page replaces"
// alpha08
val config = TransportConfig.Default.withTls(TlsConfig.Default).withConnectTimeout(5.seconds).withNoDelay()
TcpConnection.connect("example.com", 443, config) { ... }
```

```kotlin
// alpha09
val config = TransportConfig.Default.withConnectTimeout(5.seconds)
connectTcp(
    Dial("example.com", 443),
    TlsConfig.Default,
    config = config,
) { read { readString() } }.orReturn { return Outcome.failed(it) }
```

A server:

```kotlin given="tlsServer: TlsServerConfig"
bindTcp(BindTo.anyAddress(Port(8443)), tls = tlsServer, options = TcpOptions.Default.withKeepAlive()) {
    serve { readEach { write(this) } }
}.orReturn { return Outcome.failed(it) }
```

A test against the in-process network:

```kotlin skip="needs :testkit, which the docs samples do not build against"
network.connectTcp(Dial("example.com", 80)) { read { readString() } }
    .orReturn { return Outcome.failed(it) }
```

Why: `TransportConfig` is shared by TCP, UDP and QUIC. Putting TCP and TLS types in it made every UDP and QUIC build compile them. The
`tls` and `options` arguments are also checked per call, so a server's `tls` cannot be handed to a client.

## QUIC on datagram links

This is behavior, not API. In alpha08 QUIC had two ways to reach the network: a direct socket path and the datagram link. alpha09
deletes the direct path. **QUIC runs on a `DatagramLink` on every platform and every engine**, and the link's engine is chosen for the host:

| host | engine |
|---|---|
| JVM and Android with natives | the qnet native engine (JNI or FFM), watched by qnet's own poller |
| JVM and Android without natives, and Windows | the JDK engine; the native-first engine tells once which `udp-natives-*` artifact to add |
| Apple | a Network.framework connection for clients (pinned radios, path awareness) and a POSIX UDP socket for servers, both through the Darwin engine |
| Linux native | the POSIX UDP engine, one socket per link, its descriptor watched by the loop's own poller |

What you may notice:

- The `-PquicheIo=direct` switch, the client net-stack switch and the Network.framework refusal are gone. There is one socket kind.
- A QUIC server's port is one dual-stack link; the IPv4 half is asked of the engine, which says when it cannot give one.
- `connectQuic` and `bindQuic` take a `Dial` and a `BindTo`. Six overloads are now three.
- **An early refusal from the OS (for example an ICMP port unreachable) is a hint**, not a verdict. Engines that report one
  speed up the timers; none of them end the connection. The handshake and idle timeouts are the guarantee on every engine, so a
  dead peer is always found, and found by the same clock on every platform. This matches the rule that OS network signals never close a
  socket.
- `openDatagramLink` (the link, as an owner-held handle) now exists on Apple as well as JVM, Android and Linux. It is an internal-IO
  API (`@InternalIoApi`); UDP users stay on `bindUdp` and `openUdp`.

## Reads that copy are gone

TCP, QUIC and HTTP/3 already lent every read to a block. alpha09 removes the verbs that were left over from before, the ones that
copied a read into a buffer you owned and had to free. Nothing here changes the bytes on the wire; each removed form has one that
already existed.

| removed | use |
|---|---|
| `ByteSource` (`read()`, `read(deadline)`), `ByteStream`, `HalfCloseable` | `ByteIn` and `ByteOut`: `read { }`, `readEach { }`, `receive`. `Resettable` stays. (`ByteSink` stayed until alpha17: write with `write { }` and `write(buffer)`.) |
| `ByteStreamMux`, `WebTransportByteStreamMux` | `WebTransportSession.openBidiStream()`, `openUniStream()`, `incomingBidiStreams` and `incomingUniStreams` |
| `ByteSource.readBuffer`, `readString`, `readInto`, `readFlow`, `readFlowString`, `readFlowLines`, `Outcome<ReadBuffer>.freeIfData` | `read { readString() }`, `read { readInto(buffer) }`, `read { copy() }` (a buffer you free), `readEach { }` |
| `ByteSink.writeString(text, charset, deadline)` | `write(Deadline.Within(deadline)) { writeText(text) }`; `write { writeText(text) }` for the connection's own deadline |
| `SuspendingSocketInputStream` | `connection.byteStream(StreamProcessor.builder(pool).buildSuspending())`, below |
| `MemoryLink.read(deadline)` and `write(bytes, deadline)` (the testkit's fake connection) | `read { }` and `write(bytes)` |
| `DatagramSource.receiveBatch(max)` | `receive()` in a loop; QUIC's `datagrams.receiveBatch { }` is unchanged |

**WebTransport.** The neutral session no longer hands out a buffer. Its streams are `WebTransportBidi`, `WebTransportIn` and
`WebTransportOut`, and a datagram is received in a block:

```kotlin skip="alpha08 code: the types it uses are gone"
val stream = session.openBidiStream()
val reply: ReadBuffer = stream.readBuffer() // a buffer you owned
reply.freeIfNeeded()
val datagram: ReadBuffer = session.datagrams.first()
```

```kotlin skip="alpha09 API: the session's streams are the io stream halves since alpha10 (open(), acceptEach { }; see the WebTransport page)"
import com.ditchoom.webtransport.receiveEachDatagram

val stream = session.openBidiStream()
val reply: String = stream.read { readString() }.orReturn { return Outcome.failed(it) }
val datagram = session.receiveDatagram { readString() }.orReturn { return Outcome.failed(it) }
session.receiveEachDatagram { println(readString()) } // until the session ends
```

The bytes are lent to the block: `copy()` keeps them, `retain()` keeps them without a copy where the stream can let them go. A browser
session lends the `Uint8Array` the page received, which is the one copy of that boundary. `stream.finishWriting()` finishes the send
side; `reset(code)` and `close()` are as before.

**Reading a connection as a stream of bytes.** `SuspendingSocketInputStream` copied every read twice. Its replacement is the buffer
module's `SuspendingStreamProcessor`, refilled from the connection without a copy (see
[TCP Connection](../core-concepts/tcp-connection#reading-it-as-a-stream-of-bytes)):

```kotlin skip="alpha08 code: the types it uses are gone"
val input = SuspendingSocketInputStream(5.seconds, socket)
val length = input.readByte().toInt()
val body = input.readBuffer(length) // a copy
```

```kotlin given="socket: TcpConnection, pool: BufferPool"
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.buffer.stream.builder

val stream = socket.byteStream(StreamProcessor.builder(pool).buildSuspending(), Deadline.Within(5.seconds))
val length = stream.readByte().toInt()
val text = stream.readBufferScoped(length) { readText(length) } // read where the connection left it
stream.release()
```

**Kept.** `copy()` and `readInto` on a lent read, `Bodies.Bytes` and `Evidence.body`, stay: they are the explicit "give me a copy" verbs.

**Reading a whole HTTP/3 body.** `Http3Response.readFullBody()` and `Http3ServerRequest.readFullBody()` copied every chunk twice and
returned a buffer you owned. They are deleted. Read the body with `readAll` on its `ByteIn`, stating the most bytes you accept:

```kotlin skip="needs a live HTTP/3 response"
// alpha08
val body = response.readFullBody()
val text = body.readText(body.remaining())
body.freeIfNeeded()

// alpha09
val text = response.body.readAll(1.MiB) { all -> all.copy().readText() }.orReturn { return Outcome.failed(it) }
```

The block sees every chunk held for its length (`all.forEachRun { }`, `all.size`), and the chunks are released when it ends; `all.copy()` is
the only way to keep the bytes. A body over the limit fails the read with `End.Overrun` (`Limit.MessageBytes`) and the rest stays
unread: close or cancel the response. A body the peer got wrong throws as its reads do. `Evidence.body` copies the evidence in one write. UDP `receive()` and `DatagramReadResult` are unchanged in this release.

## Removed and internal declarations

**Deleted** (use the replacement):

| removed | use |
|---|---|
| `TcpConnection.connect`, `TcpListener.bind`, `BoundServer` | `connectTcp`, `bindTcp`, `TcpListener` |
| `QuicConnection.connect`, `QuicListener.bind`, `QuicListener.close()` | `connectQuic`, `bindQuic`, `QuicListener.stopAccepting()` and the owner's `shutdown` |
| `withHttp3Connection`, `withHttp3Server` | `connectHttp3`, `bindHttp3` |
| `WebTransportSupport`, `MultiplexedWebTransport`, `connectWebTransport(url: String)` | `connectWebTransport(Url.Https)` |
| `QuicPeer`, `QuicPeer.Named`, `QuicPeer.Candidates`, `QuicCandidate` | `Dial.HostPort`, `Dial.Endpoints` |
| `ResolvedAddress`, network-monitor `NumericAddress` and `ParsedAddress`, `AddressFamily` | `IpAddress`, `IpParse`, `IpFamily` |
| `SocketAddress.host`, `.family`, `ofLiteral`, `resolve`, `installResolver`, `SocketAddressResolver` | `SocketAddress(ip, port)`; resolve through `TransportConfig.nameResolution` |
| `ANY_ADDRESS`, `host: String? = null`, `localPort: Int = 0`, `port: Int = 0`, `backlog: Int = 0` | `BindTo`, `Backlog` |
| `tlsServerName`, `certificateHost`, `dnsNameOf`, `isIpLiteral` as `String` functions | `Host.sni`, and the `Host` types |
| `TcpFrameCallback` | `receiveFrames` with a suspend frame handler (see [TCP Connection](../core-concepts/tcp-connection)) |
| `QuicCloseChoice`, `QuicCloseOutcome` | `close(Shutdown)` answering a `ShutdownReport` |
| `Refused.host`, `.port`, `.platformError`; `SocketTimeoutException.host`, `.port`; `SocketUnknownHostException.hostname`, `.extraMessage`; `UdpBindException.host`, `.port`; `NotBound.port` | the `Dialed` and `BindTo` fields above |

**Now internal** (public API set 4). Nothing outside this repository's own modules used these, so they left the ABI dumps, about 2,900
lines across macOS and Linux:

- the Network.framework and Node TCP platform classes, and the JS Node bindings;
- 60 declarations that carried an `@Internal*Api` opt-in and that no other module used: in `io-loop` (21), `io` (16), `udp` (11), the root
  module (4), `quic` (3), `udp-natives` (2), `tcp` (1), `transport-network` (1) and `tcp-natives` (1), among them held-chunk, read-turn,
  consumer-scan and deadline types.

If you used one through an opt-in, copy what you need or ask for a public home for it. The `SockAddr` layout types stay public behind
`@InternalDatagramLoopApi`, because `quic-quiche` encodes addresses with them.

## Find and replace

Run these in order over your sources, then let the compiler list what is left. The patterns assume the usual alpha08 spellings.

`scripts/reorg/migrate-consumer.py DIR` does the call rows of this table for you: the TCP connect and bind, `QuicPeer.Named`, QUIC
connect and bind, `withHttp3Connection`, `withHttp3Server` and `connectWebTransport("https://...")`, and it takes `withTls`,
`withServerTls` out of a `TransportConfig` into the call's `tls` argument. No-delay is not a setting any more (TCP always sends at once), so it
drops `withNoDelay()`, `setNoDelay(true)`, `IoTuning(tcpNoDelay = true)`, `TransportConfig.LOW_LATENCY` (it becomes `TransportConfig.Default`) and
`TcpOptions...withNoDelay()` of an alpha, and lists a no-delay you had turned off, which no longer exists. What it
cannot decide it leaves as it was, with a `// TODO(migrate alpha09): ...` line above it that names the section of this page to read:
a host and port whose order the text does not show, a host name or a variable a bind would listen on, a `QuicPeer` held in a
variable, a connect with no block (it needs an owner, see "The connection owner"), a network seam, and a TLS or socket setting held
in a config that is built elsewhere. Search your sources for `TODO(migrate alpha09)` when it is done, then run `ktlintFormat`: the
imports it adds are not sorted.

| find | replace with |
|---|---|
| `TcpConnection.connect(<host>, <port>, <config>)` | `connectTcp(Dial(<host>, <port>), <config>)` |
| `TcpListener.bind(<port>, <config>)` | `bindTcp(BindTo.anyAddress(Port(<port>)), <config>)` |
| `TcpListener.bind(0)` | `bindTcp(BindTo.Ephemeral)` |
| `TcpListener.bind(<port>, backlog = <n>)` | `bindTcp(BindTo.anyAddress(Port(<port>)), backlog = Backlog.AtMost.of(<n>))` |
| `connectTcp("127.0.0.1", <port>)` | `connectTcp(Dial.loopback(<port>))` |
| `<config>.withTls(<tls>)` | pass `tls = <tls>` to the connect |
| `<config>.withServerTls(<tls>)` | pass `tls = <tls>` to the bind |
| `<config>.withNoDelay()`, `IoTuning(tcpNoDelay = true)`, `setNoDelay(true)`, `TransportConfig.LOW_LATENCY` | nothing (`LOW_LATENCY` is `TransportConfig.Default`): no-delay is always on since alpha14; turning it off no longer exists |
| `<config>.withNetwork(<net>)` | `<net>.connectTcp(...)` / `<net>.bindTcp(...)` from `:testkit`'s `FakeNetwork` |
| `BoundServer` | `TcpListener` |
| `server.close()` (TCP, QUIC) | `server.stopAccepting()`, and `owner.shutdown(...)` to end its connections |
| `QuicConnection.connect(<engine>, <host>, <port>, <alpn>)` | `connectQuic(<engine>, Dial(<host>, <port>), <alpn>)` |
| `QuicListener.bind(<engine>, <port>, <alpn>, <tls>)` | `bindQuic(<engine>, BindTo.anyAddress(Port(<port>)), <alpn>, <tls>)` |
| `QuicPeer.Named(<host>, <port>)` | `Dial(<host>, <port>)` |
| `withHttp3Connection(<engine>, <host>, port = <p>)` | `connectHttp3(<engine>, Origin.Https(<host>, <p>))` |
| `withHttp3Server(<engine>, port = <p>, ...)` | `bindHttp3(<engine>, at = BindTo.anyAddress(Port(<p>)), ...)` |
| `UdpSocket.bind(localPort = <p>)` | `bindUdp(BindTo.anyAddress(Port(<p>)))` |
| `UdpSocket.connect(<host>, <port>)` | `openUdp(Dial(<host>, <port>))` |
| `UdpSocket.bindMulticast(<port>, AddressFamily.IPv4)` | `bindUdpMulticast(Port(<port>), IpFamily.V4)` |
| `AddressFamily.IPv4` / `AddressFamily.IPv6` | `IpFamily.V4` / `IpFamily.V6` |
| `import com.ditchoom.transport.TcpConnection` (and other TCP types) | `import com.ditchoom.tcp.TcpConnection` |
| `import com.ditchoom.transport.TlsConfig`, `TlsServerConfig` | `import com.ditchoom.tcp.TlsConfig` |
| `import com.ditchoom.transport.ApplicationProtocol` (and `Tls`, `TlsIdentity`, `ClientTrust`) | `import com.ditchoom.transport.tls.<Name>` |
| `import com.ditchoom.transport.trace.` | `import com.ditchoom.trace.` |
| `import com.ditchoom.transport.SocketAddress` | `import com.ditchoom.address.SocketAddress` |

A literal port written as an `Int` variable needs `Port(<variable>)`; if it can be wrong at run time, use `Port.parse` or `Dial.parse`
instead.

## Known limits

- **Windows QUIC:** the Windows QUIC native library (`libquiche` DLL) is blocked on machines where Smart App Control is on. QUIC does
  not load there until the DLL is signed in a way that policy accepts. Windows issues do not gate alphas and are fixed before beta.
- **Our own UDP engine on Windows:** the native UDP engine is not built for Windows. The four test classes that need one are left out
  of the Windows test run by the build, and a separate test checks that Windows answers the typed refusal and falls back to the JDK
  engine.
- **Apple tvOS and watchOS simulators:** compiled for every Apple target, but the tvOS and watchOS simulator test runs were not
  run locally for this release; CI covers macOS, iOS simulator and the Linux hosts.
- **Facades:** the Swift, JavaScript and Java facades over `Port`, `Host`, `Dial` and `Dialed` come before beta. Until then Java callers
  see mangled names on value-class parameters and should call from Kotlin or wait for the facade.
