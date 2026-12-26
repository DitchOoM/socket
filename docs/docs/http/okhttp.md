---
sidebar_position: 8
title: OkHttp, Retrofit, Coil and Apollo
---

# Send an OkHttp client's calls through our HTTP client

An app that uses OkHttp, and so Retrofit, Coil or Apollo, keeps its code and changes one line. `:http-okhttp` (JVM and Android) makes an
`OkHttpClient` from the app's own, whose network calls go through the HTTP client.

```kotlin skip="needs OkHttp and Retrofit on the classpath: the same lines run in the module's tests (RetrofitTest)"
val http = net.httpClient()
val okHttp = OkHttpClient.Builder().addInterceptor(logging).cookieJar(jar).build()

val client = okHttp.over(http)                                          // the one line; read "What cannot be seen" below first

val api = Retrofit.Builder().client(client).baseUrl("https://api.example.com/").build().create(Api::class.java)
```

What `over` answers is an `OkHttpClient`, so everything that takes one takes it: `Retrofit.Builder.client`, Coil's `OkHttpNetworkFetcherFactory`,
Apollo's `okHttpClient`, a `Call.Factory` parameter, `newWebSocket`.

The module is not published yet. Once it is, add it (`implementation("com.ditchoom:http-okhttp")`) to a project that already has OkHttp 5.5 or later. The module never brings OkHttp: yours is used, and the core
modules never see it.

## Why an interceptor and not a `Call.Factory`

Two ways to put our client under OkHttp's API: a `Call.Factory` of our own (`http.asCallFactory()`, what a trial built), or the last application
interceptor of the app's own `OkHttpClient`. What an app loses with each:

| The app's | `Call.Factory` of our own | Last application interceptor (what `over` is) |
|---|---|---|
| Application interceptors | Lost: the factory never meets them. The app must rebuild its chain | Kept: they run before ours and see the request and the response |
| Cookie jar | Lost | Kept: the jar is read before each request and written after each response, hop by hop, as OkHttp's own does |
| Authenticator (401) | Lost | Kept: asked after a 401, once for each follow-up, up to 20 |
| Redirects | Ours (policy of the HTTP client) | OkHttp's rules, made here: `followRedirects`, `followSslRedirects`, the method of a 301/302/303 turned into GET, a 307/308 sends the content again, `Authorization` left behind on another origin, 20 at most |
| `Cache` | Lost | Refused when set: OkHttp's cache is below the application interceptors |
| `EventListener` | Lost, or made up | Kept for what happens in the call: `callStart`, `requestHeadersStart/End`, `requestBodyStart/End`, `responseHeadersStart/End`, `responseBodyStart/End`, `responseFailed`, `canceled`, `callEnd`, `callFailed`. Not reported: DNS, proxy, connect, secure connect and connection events (the pool is ours) |
| Timeouts | `callTimeout` made up in the factory | `callTimeout` kept: OkHttp's own timer, and ours for the time while the content is read. `readTimeout` and `writeTimeout` become the call's `Silence` (see below). `connectTimeout` is `HttpSettings.withConnect` of the client |
| `Call.cancel()`, `Response.close()`, `isCanceled` | Written again | Kept: `cancel` ends our call (stream reset on HTTP/2 and HTTP/3, connection closed on HTTP/1.1), and so does closing a response early |
| `CertificatePinner`, `HostnameVerifier`, `sslSocketFactory`, `Dns`, `SocketFactory`, `Proxy`, network interceptors | Lost | Refused when set: `over` throws (see [below](#what-over-refuses)) |
| Connection pool, connect timeout, `fastFallback`, pings | Lost | Not used: the connections are the HTTP client's (`HttpSettings`: pool, versions, TLS, connect limit). `Dispatcher` still runs `enqueue` |
| `newWebSocket` | Not a `Call.Factory` method: lost | Kept: a request with `Upgrade` is passed on to OkHttp's own stack, with OkHttp's connection |
| `newBuilder()` of the result | Not an `OkHttpClient` | An `OkHttpClient` that keeps the adapter and loses what only the adapter saw: network interceptors never run, `connectionSpecs` and `protocols` are those of `over` time, interceptors added after it are never reached. Call `over` last. A subclass of `OkHttpClient` is refused (its `newCall` would be lost) |

The interceptor wins on every row but one that matters: `Cache` is lost in both. It also costs the app nothing to leave: drop the one line.

## What `over` refuses

A setting that says who is talked to, what is trusted or what is stored, and that the HTTP client cannot carry out, is refused: `over` throws an
`IllegalArgumentException` that names every one. Nothing is left out in silence. A client with nothing set, or set to OkHttp's own defaults, is
always taken.

| The OkHttp client's | Here |
|---|---|
| `certificatePinner` with a pin | Refused |
| `hostnameVerifier` | Refused unless it is OkHttp's own |
| `sslSocketFactory` and its trust manager | Refused unless they are the platform's, with the platform's roots and the platform's enabled TLS protocols (an `SSLContext("TLSv1.2")` is refused). A factory without a trust manager, or the reverse, is refused |
| `connectionSpecs` | `MODERN_TLS` and `CLEARTEXT` are carried out. Without `CLEARTEXT`, an `http` request fails with `UnknownServiceException`, a redirect's too. Any other spec is refused |
| `proxy` | Refused, but for `Proxy.NO_PROXY`, which is what the HTTP client does |
| `proxySelector`, the system's too | Asked for each request, redirects included. A request that must go by a proxy fails with an `IOException` and is not sent directly |
| `dns`, `socketFactory`, `cache`, `networkInterceptors` | Refused when set |
| Android's network security policy (`usesCleartextTraffic`, `domain-config`) | Asked for each `http` request, redirects included, with OkHttp's own exception |
| `retryOnConnectionFailure(false)` | A request that the server may have read is not sent again. One it certainly did not act on may be |
| `connectTimeout`, `connectionPool`, `fastFallback`, `pingInterval` | Tuning: the HTTP client's `HttpSettings` decide |

An interceptor can set most of these for one call (`chain.withCertificatePinner(...)`), and so can `newBuilder()` of the adapted client. Each
call looks at them again and fails with an `IOException` before anything is sent (so does `withSslSocketFactory` with one argument null, or with none
when the client had TLS). What a call cannot look at is what only the rebuilt client holds: network interceptors, `connectionSpecs`, `protocols`
and interceptors added after `over` on a client made with `newBuilder()` are lost without a message, and a subclass of `OkHttpClient` is refused
by `over`. Set all of it before `over`, and call `over` last.

A network interceptor on the client is refused with the message that the app can use its OkHttp client without `over` for the calls that need it.
Tracing libraries that add a network interceptor (OpenTelemetry, Datadog) are among them. A request that must go by a proxy fails the same way.

:::caution What cannot be seen
A client certificate or a revocation check put into an `SSLContext` that has the platform's own trust roots looks exactly like the
platform's `SSLContext`: neither the JDK nor Android has a public function that tells. The same holds for a socket factory with a pinning
trust manager inside, given with the platform's own trust manager as the second argument (`sslSocketFactory(pinning, platformTrust)`): the
pin is not seen, and not carried out. Give a client certificate to the HTTP client (`HttpSettings.withTls` with `TlsConfig.withClientIdentity`).
Do not use `over` for a client that relies on such a pin or revocation check: keep those calls on the OkHttp client without `over`.
:::

## What the adapter does

- **Request bodies stream.** The app's `RequestBody.writeTo` runs on a thread of its own while the caller waits. Each write waits until the connection has taken the bytes,
  so a slow server holds the app's writer back and nothing is held whole. The content length is declared when `contentLength()` is known.
  `isDuplex()` bodies (gRPC) work on HTTP/2: the content ends when the app closes its sink.
- **Response bodies stream with back pressure.** A 2xx is read as it arrives. The HTTP client lends a response to a block only, so one coroutine
  stays in that block for as long as the body is open and hands each piece to the reader; it waits there until the app has read it, and the
  connection holds the server back. A reader that stops costs the server its progress; `Response.close()` ends the stream.
- **Cancel, both ways.** `Call.cancel()` and `Response.close()` end the HTTP call. A failure of the call, or the client's shutdown, ends the
  app's reads with an `IOException`; a body that the app's `writeTo` fails to write ends the call and its exception is the one thrown.
- **Threads.** `enqueue` runs on OkHttp's dispatcher, `execute` blocks only its caller (on Android's main thread it throws `NetworkOnMainThreadException`, as OkHttp's does; use `enqueue` there). What a call waits for never needs a thread that callers may
  hold: `execute` works on every thread of `Dispatchers.Default`, `Dispatchers.IO` or an executor of your own at the same time, and inside
  interceptors and request bodies. The price is one more thread for each request body while it is being written.
- **Gzip is unpacked once.** The app's request goes as it is: an app that said nothing gets `Accept-Encoding: gzip` and the unpacked content from the
  HTTP client, without `Content-Encoding` and `Content-Length`, as OkHttp gives it; an app that asked for `gzip` itself gets the packed bytes.
- **Protocol, headers, trailers.** `Response.protocol` is `HTTP_1_1`, `HTTP_2` (`H2_PRIOR_KNOWLEDGE` when the client's protocols say so) or
  `HTTP_3`; field names come as the version sends them; `Response.trailers()` waits for the end of the content.
  The `protocols` of the OkHttp client choose the versions of its calls: `[HTTP_1_1]` is HTTP/1.1 only, `[H2_PRIOR_KNOWLEDGE]` is HTTP/2 without TLS.
- **Timeouts.** `readTimeout` and `writeTimeout` are one limit in the HTTP client, time without progress (`Silence`): the larger of the two, or none when either is 0.
  `callTimeout` ends the call, the reading of its body included, as `InterruptedIOException("timeout")`.

- **User-Agent.** A request that names none says `okhttp/<version>`, as it did before `over`: a server's rules that know the app by it go on
  working. The `userAgent` of `HttpSettings` is not used for these calls. Set the header in an interceptor to say something else.
- **Requests are OkHttp's.** A `Content-Type` on a request without content and header values in UTF-8 are sent. A user and password in the URL are left
  out, as OkHttp does.

## What is thrown

Everything that leaves the adapter is an `IOException`; what your own interceptors, cookie jar or authenticator throw goes through as it is.
Our typed failure is the `cause` of what an app catches, and an `HttpCallFailure` (an `IOException`) is thrown itself where OkHttp's world has no class.

| OkHttp's exception | Our failure |
|---|---|
| `UnknownHostException` | `Unreachable(TransportFailure.UnknownHost)` |
| `ConnectException`, `NoRouteToHostException` | `Unreachable(TransportFailure.Connect.*)` |
| `SocketTimeoutException("timeout")` | `Silent` (read/write time without progress), `TransportFailure.Timeout.*`, `End.Lost(CallSilent)` |
| `SSLPeerUnverifiedException` | a certificate that names another host, a pin that did not match |
| `SSLHandshakeException` | every other TLS failure (`Untrusted`, `TransportFailure.Tls.*`) |
| `SocketException` | a reset or a lost connection |
| `IOException("unexpected end of stream on ...")` | the connection ended before the answer: the server may have acted on the request |
| `UnknownServiceException` | cleartext that the client's specs or Android's policy do not allow |
| `ProtocolException` | content cut short, a length that was not what was declared, a peer that broke the protocol |
| `IOException("Canceled")` | the call or the stream was ended from our side |
| `InterruptedIOException("timeout")` | `callTimeout` |
| `HttpCallFailure` | anything else; `failure` is the typed value. `HttpCallFailure.NotSent` never reached the server, after `HttpCallFailure.NoResponse` it may have acted on the request |

## What differs from OkHttp (and what to do)

- **An answer that is no 2xx is held in memory whole before `execute` returns**, up to `HttpSettings.maxContentBytes` (8 MiB by default). A longer one
  reads to that bound and then the read fails with `ProtocolException` instead of ending quietly. A 2xx streams without a bound.
- **HTTP/1.1 connections are bounded.** A client has at most `PoolLimits.maxConnections` (6) of them for one origin, and a call waits for a free one, for as long as its `callTimeout` allows. OkHttp's `execute`
  has no such bound. An app that holds many responses open, or makes a call while it writes the body of another, sets it higher
  (`HttpSettings.withPool`). HTTP/2 and HTTP/3 share one connection.
- **`|`, `{`, `}`, `^`, a backtick, `\`, `"`, `<`, `>`, and a `%` with no two digits after it (`%zz`)** are percent-encoded in a query and in a path, where OkHttp may send them raw. A server decodes the same
  value; a signature over the raw text of the query does not match.
- **The reason phrase** is the standard one of the status, not the server's own words. Field names arrive in lower case.
- **A request body with no media type** is sent as `application/octet-stream` (HTTP's own assumption for content without a type): the
  HTTP client has no way to send content without one.
- **A caller's own `Host`** (other than the URL's) cannot be sent: the call fails with `FieldReserved` as the cause. `Connection: close`, `Keep-Alive`, `Content-Length` and `Transfer-Encoding` set by the app are the connection's to say and are left out.
- **`Response.handshake` is null**, `sentRequestAtMillis` and `receivedResponseAtMillis` are 0, and `connectStart` and its kin are not reported (the HTTP client does not tell a call its connection yet).
- **A 408 and a `503` with `Retry-After: 0` are not retried by the adapter**; the HTTP client sends a request again by itself in the cases it can prove safe.
- **callEnd comes with the head of the response**, as OkHttp's does for a call that has no exchange; the body is read after it.
- **An app that never closes a response it did not read to its end** keeps that call's stream or connection, as with OkHttp's own connections.
