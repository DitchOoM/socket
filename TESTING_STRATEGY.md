# Testing Strategy: A Deterministic, Non-Flaky Multiplatform Test Suite

Status: **LIVING REFERENCE — phases 0–5 and §8 are implemented and shipped.** Originally written as a
design proposal (research pass, 2026-05-22); the harness, cert matrix, toxiproxy/netem fault injection,
shared conformance suites, CI fold-in and the QUIC fuzzing lanes of §8 all landed. §6 records the
migration history; the rest describes what the suite does today. The follow-on design for the
harness's next generation is `RFC_UNIFIED_NETWORK_TEST_HARNESS.md`.
Author: research pass, 2026-05-22. Status refreshed 2026-08-09.
Scope: `com.ditchoom:socket` + the QUIC modules, all targets (JVM, Android, JS Node, JS browser/Karma, wasmJs browser, Linux native, Apple).

---

## 0. Problem statement

`./gradlew allTests` is flaky. Two consecutive runs failed a disjoint set of tests. The root causes, confirmed by reading the test source:

1. **Public-internet dependency.** ~35 test methods connect to `google.com`, `www.cloudflare.com`, `example.com`, `httpbin.org`, `nginx.org`, `*.badssl.com`, `cloudflare-quic.com`. These fail on DNS hiccups, rate limiting, captive portals, IPv6-only CI, or simply when a remote endpoint changes its TLS config / HTTP body.
2. **Wall-clock timing assertions.** `ClientCancellationTests`, `IoUringCancelTests`, `IoUringManagerTests`, `ServerCancellationTests` assert `elapsed < 500ms` / `< 200ms`. Under WSL2 load these blow past the threshold (observed `9901ms`).
3. **OS/kernel socket-state timing.** `SimpleSocketTests.checkPort()` shells out to `lsof` and asserts zero sockets in `CLOSE_WAIT`. TCP teardown is asynchronous; a `CLOSE_WAIT` socket from a *just-finished* test is a race, not a bug.
4. **TCP-boundary decode races.** `tlsWithSni` decodes a live HTTP response as a strict UTF-8 string; a multi-byte char split across two TCP reads makes strict decoding throw.

The fix is a **local fault-injection harness** plus **assertion discipline** (observable state, not wall-clock budgets). The harness maps onto the three-layer model the user already settled on:

| Layer | Tool | Granularity | Fixes |
|-------|------|-------------|-------|
| **L3** | `tc qdisc … netem` | IP packet | latency, loss, jitter, reordering, connect-timeout |
| **L4** | `toxiproxy` | TCP connection | peer-close races, partial read/write, half-open, RST, slow-close, bandwidth throttle |
| **L6** | `badssl`-style cert matrix | TLS handshake | every `TlsErrorTests` scenario |
| **L0** | plain local server | in-process / container | everything that just needs *a* reachable peer |

---

## 1. Inventory

Legend for "Fix layer":
- **L0** = plain local TCP/HTTP server (the harness echo/http container, or an in-process `TcpListener`).
- **L3** = netem (packet drop/delay).
- **L4** = toxiproxy (connection-level fault).
- **L6** = TLS cert matrix.
- **STATE** = not a network problem; rewrite the assertion to check observable state.

### 1a. Tests that reach a public host

| Test (file:line) | Host:port | Needs | Fix layer |
|---|---|---|---|
| `SimpleSocketTests.httpRawSocketExampleDomain` (`SimpleSocketTests.kt:117`) | example.com:80 | plain HTTP, body contains `<html>` | **L0** (HTTP container) |
| `SimpleSocketTests.httpRawSocketGoogleDomain` (`SimpleSocketTests.kt:120`) | google.com:80 | plain HTTP | **L0** |
| `SimpleSocketTests.httpsRawSocketGoogleDomain` (`SimpleSocketTests.kt:122`) | google.com:443 | HTTPS — already `@Ignore` | **L0 + L6** (valid-cert TLS), then un-ignore |
| `SimpleNioBlockingSocketTests` / `SimpleNioNonBlockingSocketTests` `httpRawSocket*` / `httpsRawSocket*` | delegate to above | — | inherits the fix |
| `NetworkIntegrationTests.tcp_connectToPublicServer` (`NetworkIntegrationTests.kt:17`) | example.com:80 | HTTP `HTTP/1.` prefix | **L0** |
| `NetworkIntegrationTests.tls_connectToPublicServer` (`:31`) | example.com:443 | TLS + HTTP | **L0 + L6** |
| `NetworkIntegrationTests.tls_connectToCloudflare` (`:45`) | cloudflare.com:443 | TLS + HTTP, SNI-strict | **L0 + L6** |
| `NetworkIntegrationTests.tcp_readWriteRoundtrip` (`:60`) | httpbin.org:443 | TLS + HTTP `200` | **L0 + L6** |
| `TlsErrorTests.tlsWithValidCertificate` (`TlsErrorTests.kt:62`) | www.google.com:443 | valid cert handshake | **L6** (valid) |
| `TlsErrorTests.tlsConnectionReuse` (`:87`) | www.google.com:443 ×3 | repeated valid handshake | **L6** (valid) |
| `TlsErrorTests.tlsWithSni` (`:113`) | www.cloudflare.com:443 | SNI-strict + **UTF-8 decode race** | **L6** (SNI vhost) + STATE (decode) |
| `TlsErrorTests.tlsToExampleDotCom` (`:172`) | www.example.com:443 | valid cert | **L6** |
| `TlsErrorTests.tlsToNginx` (`:196`) | nginx.org:443 | valid cert | **L6** |
| `TlsErrorTests.tlsToHttpbin` (`:220`) | httpbin.org:443 | valid cert + `/get` | **L6** |
| `TlsErrorTests.tlsConcurrentConnections` (`:244`) | httpbin.org:443 ×5 | 5 concurrent TLS | **L6** |
| `TlsErrorTests.tlsLargerResponse` (`:277`) | www.google.com:443 | >1KB response | **L6** (HTTP body sized by harness) |
| `TlsErrorTests.tlsJsonApi` (`:307`) | httpbin.org:443 | `/json` route | **L6** (harness serves `/json`) |
| `TlsErrorTests.tlsExpiredCertificateShouldFail` (`:338`) | expired.badssl.com:443 | expired cert rejected | **L6** (expired vhost) |
| `TlsErrorTests.tlsWrongHostShouldFail` (`:368`) | wrong.host.badssl.com:443 | wrong-host cert rejected | **L6** (wrong-host vhost) |
| `TlsErrorTests.tlsSelfSignedShouldFail` (`:398`) | self-signed.badssl.com:443 | self-signed rejected | **L6** (self-signed vhost) |
| `TlsErrorTests.tlsInsecureModeAllowsSelfSigned` (`:430`) | self-signed.badssl.com:443 | self-signed accepted w/ insecure | **L6** |
| `TlsErrorTests.tlsInsecureModeAllowsExpired` (`:454`) | expired.badssl.com:443 | expired accepted w/ insecure | **L6** |
| `TlsErrorTests.tlsDefaultOptionsRejectSelfSigned` (`:477`) | self-signed.badssl.com:443 | self-signed rejected | **L6** |
| `TlsErrorTests.tlsReconnectAfterClose` (`:509`) | httpbin.org:443 ×2 | TLS reconnect | **L6** |
| `TlsErrorTests.tlsReadIntoWriteBuffer` (`:551`) | example.com:443 | TLS WriteBuffer read path | **L6** |
| `TlsErrorTests.tlsFirstReadReturnsData` (`:593`) | example.com:443 | TLS 1.3 NewSessionTicket retry | **L6** (force TLS 1.3 vhost) |
| `TlsErrorTests.tlsBothReadOverloadsReturnSameData` (`:625`) | example.com:443 ×2 | both read overloads equal | **L6** |
| `TlsErrorTests.tlsMultipleSequentialReads` (`:686`) | www.google.com:443 | multi-read until EOF | **L6** |
| `TlsErrorTests.tlsToNonTlsPort` (`:29`) | example.com:80 | TLS to plain port → fail | **L0** (harness plain port) |
| `TlsErrorTests.nonTlsConnectionToTlsPort` (`:139`) | google.com:443 — currently commented out | plain to TLS port | **L6** |
| `SniStrictHostsTest.handshakeSucceedsAgainstSniStrictHosts` (`SniStrictHostsTest.kt:24`) | example.com / cloudflare.com / badssl.com :443 | SNI extension regression guard | **L6** (multi-vhost on one IP — *the* SNI test) |
| `LinuxTlsTests.tlsConnectionRequiresCACertificates` (`LinuxTlsTests.kt:12`) | www.google.com:443 | BoringSSL CA load works | **L6** (valid, harness root in trust store) |
| `QuicIntegrationTests.*` (`QuicIntegrationTests.kt:40`) | cloudflare-quic.com:443 | H3 QUIC handshake/streams | **L0** QUIC echo container (harness already has `QuicEchoTestServer`) |

**Count: 33 distinct public-host test methods** in the base module + **6** in `QuicIntegrationTests`. (`SimpleNio*` classes add 6 more *delegating* methods each, so the raw failing-surface is larger, but they all collapse onto the inventory above.)

Note `WrapJvmExceptionTests.kt:161` references `"example.com"` only as a *string argument* to a pure mapping function — **no network**, leave it alone.

### 1b. Tests that assert a wall-clock timing threshold

| Test (file:line) | Assertion | Fix |
|---|---|---|
| `ClientCancellationTests.cancelReadCompletesQuickly` (`SimpleSocketTests.kt:447`) | `elapsed < 500ms` | **STATE** — assert `readJob` completed + socket observably done; drop the budget (or CI-aware bound) |
| `ClientCancellationTests.cancelWriteCompletesQuickly` (`:510`) | `elapsed < 500ms` | **STATE** |
| `ClientCancellationTests.multipleCancellationsDontCrash` (`:617`) | `elapsed < 500ms` ×3 | **STATE** — keep the "doesn't crash / no leak" intent, drop the budget |
| `ServerCancellationTests.serverClosesQuickly` (`:384`) | `elapsed < 500ms` | **STATE** — assert `serverJob` joined + `!server.isListening()` |
| `IoUringCancelTests.cancelCompletesQuickly` (`IoUringCancelTests.kt:60`) | `< 200ms` | **STATE** (keep generous `< 5s` watchdog only) |
| `IoUringCancelTests.multipleCancelCyclesNoLeaks` (`:111`) | `< 500ms` ×5 | **STATE** — leak check is the real intent |
| `IoUringManagerTests.shutdownCompletesQuickly` (`IoUringManagerTests.kt:58`) | `< 500ms` | **STATE** — assert NOP-wakeup *happened* (poller thread state), not duration |
| `IoUringManagerTests.cleanupAndReinitializeWorks` (`:238`) | `< 500ms` ×3 | **STATE** — functional reuse is the intent |
| `IoUringManagerTests.cleanupCancelsPendingOperations` (`:299`) | `< 500ms` | **STATE** — `readException != null` is the intent |
| `IoUringManagerTests.rapidCleanupReinitializeCycles` (`:350`) | `< 500ms` ×10 | **STATE** |
| `IoUringManagerTests.rapidOpenCloseCycles` (`:178`) | `successCount >= 80%` | **borderline** — under WSL2 a ratio assertion is also flaky; see §5 |

### 1c. Tests that depend on OS/kernel socket-state timing

| Test (file:line) | Dependency | Fix |
|---|---|---|
| `SimpleSocketTests.checkPort()` → called by `readHttp`, `serverEcho`, `clientEcho`, `suspendingInputStream` (`SimpleSocketTests.kt:275-282`) | `lsof` post-test, asserts 0 sockets in `CLOSE_WAIT` | **STATE** — poll-with-timeout for `CLOSE_WAIT` to drain (kernel teardown is async), not a single-shot assert. This is the **exact** Run-1 `httpsRawSocketGoogleDomain` failure. |
| `ExceptionIntegrationTests.writeAfterPeerClose_producesSocketClosedException` (`ExceptionIntegrationTests.kt:147`) | races to overflow kernel send buffer (`100 × 8KB`) before peer-close is observed; raw `IOException: Broken pipe` escapes wrapping | **L4** — toxiproxy `down`/RST after the connect makes the peer-close *deterministic and immediate*; also a wrapper bug to fix (see §5) |
| `JvmExceptionSubtypeTests.brokenPipeOrReset_isSocketClosedSubtype` (`JvmExceptionSubtypeTests.kt:95`) | same `200 × 8KB` race | **L4** + wrapper fix |
| `ExceptionIntegrationTests.serverImmediateClose_clientReadProducesSocketClosedException` (`:108`) | `delay(100)` hope that RST landed | **L4** — toxiproxy deterministic close |
| `ExceptionIntegrationTests.readAfterPeerClose_producesSocketClosedException` (`:67`) | in-process server, fairly safe | **L0** (keep, but can use L4 for determinism) |
| `ResourceCleanupTests.coroutineCancellationCleansUpSocket` (`ResourceCleanupTests.kt:146`) | `withTimeout(30s)` wrapper expired under load — Run-2 failure | **STATE** — see §5; the test logic is fine, the parent `runTestNoTimeSkipping` 30s budget is what blew |
| `ResourceCleanupTests.timeoutDoesNotLeakResources` (`:229`) | `withTimeout(100ms)` on a read — tight, but the assertion is `!isOpen()` which is fine | low risk; keep |
| `WrapNodeErrorTests.connectionTimeout_producesSocketTimeoutException` (`WrapNodeErrorTests.kt:137`) | connects `10.255.255.1` non-routable; already catches alternative outcomes | low risk; keep (or **L3** netem `loss 100%` for a deterministic connect-timeout) |
| `SimpleSocketTests.connectTimeoutWorks` / `closeWorks` (`:26`,`:55`) | `10.255.255.1` non-routable, 1s timeout | **L3** — netem `loss 100%` on a harness port gives a *deterministic* connect timeout instead of relying on a magic IP |
| QUIC `*` server-suite tests with `delay(100)`/`delay(2.seconds)` "let it settle" | in-process, localhost UDP under WSL2 | mostly OK; flag for STATE review if they flake (use deferred/signals not sleeps) |

---

## 2. Harness design — local Docker Compose stack

A single `test-harness/docker-compose.yml`. All services on a user-defined bridge network `socketnet`. The design principle: **scenario = port**. A test picks behavior by connecting to a different port; no control API needed for the common path (control API only for dynamic netem changes — see §2c).

### 2a. Services

```yaml
# test-harness/docker-compose.yml
name: socket-test-harness
networks:
  socketnet: { driver: bridge }

services:
  # ---- L0: plain TCP echo ---------------------------------------------------
  echo:
    build: ./echo            # tiny Go/Rust binary: read -> write back, verbatim
    networks: [socketnet]
    ports:
      - "14000:14000"        # raw TCP echo

  # ---- L0: HTTP/1.1 server --------------------------------------------------
  http:
    image: nginx:1.27-alpine
    networks: [socketnet]
    volumes:
      - ./http/conf.d:/etc/nginx/conf.d:ro
      - ./http/www:/usr/share/nginx/html:ro   # /, /get, /json, a >1KB body for tlsLargerResponse
    ports:
      - "14080:80"

  # ---- L6: TLS cert matrix --------------------------------------------------
  # ONE container, ONE IP, MULTIPLE SNI vhosts + multiple ports.
  # This is the local 'badssl.com'. nginx with one server{} block per cert.
  tls:
    image: nginx:1.27-alpine
    networks:
      socketnet:
        aliases:                       # SNI test needs distinct names on one IP
          - valid.test
          - self-signed.test
          - expired.test
          - wrong-host.test
          - untrusted-root.test
    volumes:
      - ./tls/conf.d:/etc/nginx/conf.d:ro
      - ./tls/certs:/etc/nginx/certs:ro
    ports:
      - "14443:443"      # valid cert         (SNI: valid.test)
      - "14444:443"      # -> via SNI routing, see note
      # simpler: one listener per scenario on distinct ports:
      - "14443->443"     # valid
      - "14453"          # self-signed   (server block 2, listen 453)
      - "14463"          # expired       (server block 3, listen 463)
      - "14473"          # wrong-host    (server block 4, listen 473)
      - "14483"          # untrusted-root(server block 5, listen 483)
      - "14493"          # TLS-1.3-only  (ssl_protocols TLSv1.3)

  # ---- L4: toxiproxy --------------------------------------------------------
  toxiproxy:
    image: ghcr.io/shopify/toxiproxy:2.12.0
    networks: [socketnet]
    cap_add: [NET_ADMIN]   # also lets us run netem INSIDE this container (L3)
    ports:
      - "8474:8474"        # toxiproxy control API (HTTP/JSON)
      - "15000:15000"      # proxy -> echo        (faulted TCP echo)
      - "15080:15080"      # proxy -> http
      - "15443:15443"      # proxy -> tls:valid

  # ---- L0: QUIC echo (quic) -----------------------------------------
  quic-echo:
    build: ./quic           # wraps the existing QuicEchoTestServer (jvmTest)
    networks: [socketnet]
    ports:
      - "14433:14433/udp"
```

**Port plan (host side):**

| Port | Service | Used by |
|---|---|---|
| `14000` | plain TCP echo | clientEcho/serverEcho-style L0 tests |
| `14080` | HTTP/1.1 | `httpRawSocket*`, `tcp_connectToPublicServer`, `tlsToNonTlsPort` |
| `14443` | TLS valid | `tlsWithValidCertificate`, `NetworkIntegrationTests.tls_*`, `LinuxTlsTests`, `httpsRawSocketGoogleDomain` |
| `14453` | TLS self-signed | `tlsSelfSigned*`, `tlsInsecureModeAllowsSelfSigned`, `tlsDefaultOptionsRejectSelfSigned` |
| `14463` | TLS expired | `tlsExpired*`, `tlsInsecureModeAllowsExpired` |
| `14473` | TLS wrong-host | `tlsWrongHostShouldFail` |
| `14483` | TLS untrusted-root | new coverage |
| `14493` | TLS-1.3-only | `tlsFirstReadReturnsData` |
| `15000` | toxiproxy → echo | partial-read/write, slow-close, RST tests |
| `15443` | toxiproxy → tls | `writeAfterPeerClose`, `brokenPipeOrReset` (toxiproxy `down`) |
| `8474` | toxiproxy API | dynamic L4 fault config |
| `14433/udp` | QUIC echo | `QuicIntegrationTests` |

> **SNI routing vs distinct ports.** Both are kept: distinct ports are the simplest (a test = a port, zero ambiguity). But `SniStrictHostsTest` specifically exists to verify the client *sends an SNI extension*. That test must hit **one IP, one port (14443), and rely on SNI hostname** to route to different vhosts — otherwise it does not test SNI at all. So the `tls` container runs nginx with `server_name`-based vhosts on `:443` **and** the per-scenario `listen` ports above. The SNI test connects to `14443` with hostnames `valid.test` / `wrong-host.test` etc.; everything else uses the per-scenario port.

### 2b. The cert matrix (L6)

Generated once by `test-harness/tls/gen-certs.sh` (committed script, generated certs **not** committed — built by a Gradle task, see §3d):

| Cert | CN / SAN | Signed by | Validity | Purpose |
|---|---|---|---|---|
| `valid` | `valid.test`, `localhost`, `127.0.0.1` | `harness-root` CA | now → +10y | success path |
| `self-signed` | `self-signed.test` | itself | now → +10y | self-signed rejection |
| `expired` | `expired.test` | `harness-root` CA | -2y → -1y | expiry rejection |
| `wrong-host` | CN `other.test` only | `harness-root` CA | now → +10y | hostname-mismatch rejection |
| `untrusted-root` | `untrusted-root.test` | a *different* CA not in trust store | now → +10y | unknown-CA rejection |

The `harness-root` CA cert must be injectable into each platform's trust store (see §3c) so the *valid* path actually validates. `self-signed` / `expired` / `wrong-host` / `untrusted-root` must **fail** with default `SocketOptions.tlsDefault()` and **pass** with `tlsInsecure()`.

### 2c. L3 — netem

netem is applied **inside the toxiproxy container** (it already has `cap_add: NET_ADMIN`) against its egress interface, or inside a dedicated `netem` sidecar. Two ways a test triggers it:

1. **Static, compose-time:** a separate compose profile / a second proxy port pre-configured with a fixed `tc` rule baked into the container entrypoint — e.g. port `15001` is "echo with 100% packet loss" for deterministic connect-timeout.
2. **Dynamic, test-time:** the toxiproxy container also runs a tiny HTTP `netem-control` shim (10 lines of shell behind `socat`, or reuse the *exact pattern* already in `quic-quiche/src/jvmTest/.../netctrl/NetworkControlServer.kt` — that file is a TCP command server that runs network commands; generalize it). A test POSTs `{ "dev": "eth0", "rule": "delay 200ms" }` and the shim runs `tc qdisc replace …`.

Recommendation: **start with static** (profiles + fixed ports). Only build the dynamic control shim when a test genuinely needs to *change* conditions mid-connection. The `netctrl` protocol in `quic-quiche/src/sharedJvmTestProtocol/` is the proven blueprint — it already has typed `AddLatency` / `BlockUdp` commands and a codec; lift it to a shared harness module rather than reinventing.

### 2d. L4 — toxiproxy usage

toxiproxy is configured per-test via its JSON API on `:8474`. A test (or a `@BeforeTest`) creates a proxy and attaches *toxics*:

- `writeAfterPeerClose` / `brokenPipeOrReset`: create proxy `tls→tls`, connect, then `POST /proxies/tls/toxics` a `down`/`reset_peer` toxic → the peer close is **immediate and deterministic**, no `100×8KB` send-buffer race.
- partial reads: `slicer` toxic (split a write into N pieces with `delay` between) → exercises the read-loop reassembly path deterministically (also covers the `tlsWithSni` UTF-8-straddle bug *on purpose*).
- half-open: `timeout` toxic.
- bandwidth: `bandwidth` toxic → exercises slow-transfer paths without netem.

This is the layer the WSL2-flaky `ExceptionIntegrationTests` need most: it converts "hope the kernel produced a broken pipe" into "the proxy *will* send a RST".

---

## 3. Multiplatform reachability — the hard part

The same `commonTest` assertions must run on JVM, JS Node, JS browser (Karma), wasmJs browser, Linux native, and Apple. The harness is a set of `host:port`s; every platform must (a) **discover** those endpoints and (b) **physically reach** them.

### 3a. Endpoint discovery — generated config, single source of truth

One file, `test-harness/harness.env`, is the source of truth:

```
HARNESS_HOST=127.0.0.1
ECHO_PORT=14000
HTTP_PORT=14080
TLS_VALID_PORT=14443
TLS_SELF_SIGNED_PORT=14453
TLS_EXPIRED_PORT=14463
TLS_WRONG_HOST_PORT=14473
TLS_UNTRUSTED_PORT=14483
TLS_TLS13_PORT=14493
TOXIPROXY_API=8474
TOXIPROXY_ECHO_PORT=15000
QUIC_ECHO_PORT=14433
```

A Gradle task `generateHarnessConfig` reads `harness.env` and **generates a Kotlin file into `commonTest`**:

```kotlin
// build/generated/harness/commonTest/.../HarnessConfig.kt   (generated, git-ignored)
package com.ditchoom.tcp.harness
object HarnessConfig {
    const val host = "127.0.0.1"
    const val echoPort = 14000
    const val httpPort = 14080
    const val tlsValidPort = 14443
    // ...
}
```

Wire it into every test source set:

```kotlin
// build.gradle.kts
val generateHarnessConfig by tasks.registering(GenerateHarnessConfigTask::class) {
    envFile.set(layout.projectDirectory.file("test-harness/harness.env"))
    outputDir.set(layout.buildDirectory.dir("generated/harness/commonTest"))
}
kotlin.sourceSets.commonTest {
    kotlin.srcDir(generateHarnessConfig.map { it.outputDir })
}
tasks.withType<AbstractTestTask>().configureEach { dependsOn(generateHarnessConfig) }
```

Why a generated Kotlin object and not Gradle system properties:
- K/N (`linuxX64`, Apple) and wasmJs **cannot read JVM system properties**. `expect/actual` for "what port" would mean 7 hand-maintained actuals — fragile.
- A generated `commonMain`-of-`commonTest` object is visible to **every** target identically. Zero `expect/actual`.
- The host value still needs a per-platform override for browsers (see §3c) — handle that with **one** `expect fun harnessHost()` whose Linux/JVM/Apple actual returns `HarnessConfig.host` and whose browser actual returns `window.location.hostname`. That is the *only* expect/actual the harness needs.

### 3b. Browser / Karma reachability

This is the genuinely hard part. Karma launches a headless browser; `commonTest` runs *inside* the browser sandbox.

- **Raw TCP/TLS/QUIC are impossible in a browser.** The codebase already knows this — `getNetworkCapabilities()` returns `WEBSOCKETS_ONLY` for browser/wasmJs and `runTestNoTimeSkipping` swallows `UnsupportedOperationException`. So **browser/wasmJs targets never exercise the socket harness directly.** Do not try to make them. The conformance suite (§4) must keep the `WEBSOCKETS_ONLY` early-return so browser runs stay green by skipping socket scenarios.
- **What browsers *can* reach:** the `http` container, over `fetch`/WebSocket, IF served same-origin or CORS-permitted. Karma serves test assets from `http://localhost:<karma-port>`. A browser test hitting `http://127.0.0.1:14080` is a **cross-origin** request → needs `Access-Control-Allow-Origin: *` on the `http` container (one nginx `add_header` line — already in `./http/conf.d`).
- **Mixed content:** Karma serves over plain `http://`, so reaching `http://…:14080` is fine (no mixed-content block). Reaching the TLS container at `https://…:14443` from an `http://` Karma page is *not* blocked (https-from-http is allowed; only http-from-https is blocked). But the browser will reject the harness root CA unless it is in the OS trust store — and you cannot inject a CA into a CI headless Chrome cleanly. **Conclusion: browser targets validate only against the plain `http` container, only for WebSocket-shaped behavior, and skip all TLS/raw-TCP scenarios.** That is consistent with what the library actually supports in browsers.
- **CI mechanics:** the harness containers and the Karma browser run on the *same* GitHub Actions runner; `127.0.0.1:14080` resolves directly (Karma's Chrome is not itself containerized on `ubuntu-latest`). No `host.docker.internal` gymnastics needed on Linux CI.

### 3c. macOS / Apple reachability — Docker runs in a VM

On macOS, Docker Desktop runs the engine in a Linux VM. Containers are reachable from the host at `127.0.0.1:<published-port>` because Docker Desktop port-forwards published ports to the macOS host. K/N Apple tests run as native macOS/iOS-sim processes on the host → `127.0.0.1:14443` works **as long as the port is `published`** in compose (it is). iOS Simulator shares the host network stack, so `127.0.0.1` reaches the forwarded port too.

CA trust on Apple: Network.framework validates against the **system keychain**. For the *valid* TLS path to pass on Apple, the harness root CA must be added to the login keychain as trusted (`security add-trusted-cert`). This is a CI step (see §3d). For tests that use `SocketOptions.tlsInsecure()` no trust injection is needed.

Apple targets **only build on macOS CI** — the harness must therefore come up on the macOS runner too. Docker Desktop is preinstalled on GitHub `macos-*` runners *but is not started by default and is slow*; Colima is the lighter alternative. Recommendation: use **Colima** on macOS CI (`colima start`, then plain `docker compose up`). GitHub `macos-latest` is itself Apple Silicon (arm64), so Colima runs an arm64 Linux VM and the harness images build/run arm64-native — no QEMU.

**Apple `container` — considered, not adopted.** Apple's native containerization tool runs Linux containers in per-container lightweight VMs and is fast on Apple Silicon; it is attractive for *local development*. It is **not** the right choice for the harness *orchestrator*: (1) it is `container run`–oriented — multi-service `docker compose` orchestration, and especially container-to-container networking (our toxiproxy-fronts-backends topology), is immature; (2) running `container` on macOS while Linux CI runs Docker Compose **forks the harness runtime** — different networking semantics, different bugs — defeating the goal of a bit-identical stack everywhere; (3) it is unproven on GitHub `macos-*` runners, where Colima has a known `brew` + `colima start` path. The Apple-Silicon speed-up `container` would buy is instead obtained by building the images arm64-native under Colima (§3f). Revisit `container` later strictly as a local-dev convenience, never as a second CI orchestrator.

### 3d. CI: bringing the stack up/down

**Recommendation: Testcontainers on JVM/Android, raw `docker compose` (Gradle-managed) for K/N + JS.**

Reason: Testcontainers is a JVM library — it cannot manage containers for a `linuxX64` or `wasmJs` test process. A K/N test binary has no way to talk to the Docker daemon. So:

- **JVM & Android tests:** use Testcontainers (`org.testcontainers:testcontainers`). A JUnit `@BeforeClass` / a shared `ComposeContainer` starts the stack, and Testcontainers maps the dynamic ports. *But* — to keep the **shared `commonTest` assertions identical**, do not let Testcontainers pick random ports for the common path; pin the published ports in compose so JVM and K/N see the *same* numbers. Testcontainers is then used only for lifecycle (up/down/health), not port discovery.
- **K/N (Linux, Apple) & JS tests:** Gradle brings the stack up before the test task and down after:

```kotlin
// build.gradle.kts
val harnessUp by tasks.registering(Exec::class) {
    workingDir = file("test-harness")
    commandLine("docker", "compose", "up", "-d", "--wait")   // --wait blocks on healthchecks
}
val harnessDown by tasks.registering(Exec::class) {
    workingDir = file("test-harness")
    commandLine("docker", "compose", "down", "-v")
}
// gate every non-JVM real-network test task
listOf("linuxX64Test", "jsNodeTest", "macosArm64Test", "iosSimulatorArm64Test").forEach { name ->
    tasks.matching { it.name == name }.configureEach {
        dependsOn(harnessUp)
        finalizedBy(harnessDown)
    }
}
```

`--wait` (Compose v2.17+) blocks until every service's healthcheck passes — that eliminates the "container not ready yet" flake class entirely. Each service gets a `healthcheck:` (nginx: `curl -f localhost`; echo: a TCP probe; toxiproxy: `GET /version`).

CI gating: the harness is heavy. Keep the current split — fast PR check (`review.yaml`, **no harness**, runs only the deterministic in-process + pure-logic tests) and a harness-backed job. Convert `integration.yaml` (currently label-gated, hits the real internet) into the **harness** job: it brings the stack up and runs the conformance suite against `127.0.0.1`, so it can run on *every* PR, not just labeled ones, because it no longer depends on flaky public hosts.

### 3e. arm64 Linux — an existing target that bypasses Gradle

`linuxArm64` is a real target (`build.gradle.kts:504`; `src/linuxMain` is shared with `linuxX64`) and CI already runs it: `build-linux.yaml`'s `test-arm64` job on an `ubuntu-24.04-arm` runner. That job is structured unlike every other test task — it does **not** invoke Gradle. The x64 `build` job cross-compiles the K/N arm64 test binary and uploads it as an artifact; the arm64 runner downloads and executes the raw `.kexe` directly (`./build/bin/linuxArm64/debugTest/test.kexe`).

Consequence: the Gradle `dependsOn(harnessUp)` / `finalizedBy(harnessDown)` wiring from §3d **cannot** reach this job. The harness must be brought up at the workflow-step level instead:

```yaml
- name: Start harness
  working-directory: test-harness
  run: docker compose up -d --wait
- name: Run ARM64 tests (base module)
  run: ./build/bin/linuxArm64/debugTest/test.kexe
- name: Run ARM64 tests (quic)
  run: ./quic-quiche/build/bin/linuxArm64/debugTest/test.kexe
- name: Stop harness
  if: always()
  working-directory: test-harness
  run: docker compose down -v
```

This works cleanly because **`HarnessConfig` is compile-time** — it is generated from `harness.env` and compiled *into* the binary on the x64 build host. With `harness.env` static (`127.0.0.1` + the pinned ports §3a/§3d already mandate), the cross-compiled arm64 binary carries the correct endpoints; no runtime lookup. `harnessHost()` → `127.0.0.1` is correct because the harness and the binary share the arm64 runner. Docker is available on `ubuntu-24.04-arm` runners, and the images build arm64-native there (§3f).

### 3f. No emulation — an arch-matched runner matrix

Hard rule for a *determinism* harness: **never run the containers under QEMU emulation.** Emulation adds unpredictable scheduling latency — reintroducing exactly the timing jitter the harness exists to remove. The harness CI therefore runs as an arch-matched matrix:

| Test tasks | Runner | Harness arch |
|---|---|---|
| JVM, Android, JS, `linuxX64Test` | `ubuntu-24.04` | `linux/amd64` native |
| `linuxArm64Test` (raw `.kexe`, §3e) | `ubuntu-24.04-arm` | `linux/arm64` native |
| `macos*Test`, `ios*Test` | `macos-latest` (arm64) | `linux/arm64` under Colima |

Because §7.6 chose "build images per run," each runner builds the harness for its *own* architecture — so **no `buildx` cross-builds and no multi-arch registry are needed**. The only requirement on the Dockerfiles: pin base images that publish both `linux/amd64` and `linux/arm64` (nginx, toxiproxy, alpine, golang all do).

---

## 4. Consistent multiplatform API — one shared conformance suite

### 4a. Structure

Replace the scattered host-specific tests with a **parameterized conformance suite in `commonTest`**, driven by a sealed `Scenario` model:

```kotlin
// commonTest/.../harness/Scenario.kt
sealed interface Scenario {
    val host: String get() = harnessHost()       // the one expect/actual
    val port: Int

    data object PlainEcho        : Scenario { override val port = HarnessConfig.echoPort }
    data object Http             : Scenario { override val port = HarnessConfig.httpPort }
    data object TlsValid         : Scenario { override val port = HarnessConfig.tlsValidPort }
    data object TlsSelfSigned    : Scenario { override val port = HarnessConfig.tlsSelfSignedPort }
    data object TlsExpired       : Scenario { override val port = HarnessConfig.tlsExpiredPort }
    data object TlsWrongHost     : Scenario { override val port = HarnessConfig.tlsWrongHostPort }
    data object TlsUntrustedRoot : Scenario { override val port = HarnessConfig.tlsUntrustedPort }
    // L4 faults:
    data object PeerCloseImmediate : Scenario { override val port = HarnessConfig.toxiEchoPort }
    // ...
}
```

The conformance tests iterate scenarios and assert identical behavior. Each test still honors `getNetworkCapabilities()` — browser/wasmJs skip socket scenarios, exactly as today's `runTestNoTimeSkipping` already does.

```kotlin
// commonTest/.../ConformanceTests.kt
class TlsConformanceTests {
    @Test fun validCert_handshakeSucceeds() = harnessTest(Scenario.TlsValid) { socket ->
        assertTrue(socket.isOpen())
        socket.write { writeText(getRequest("/")) }
        assertHttpResponse(socket)          // shared helper, lenient UTF-8 (see §5)
    }
    @Test fun selfSigned_rejectedByDefault()  = harnessExpectFailure(Scenario.TlsSelfSigned)
    @Test fun expired_rejectedByDefault()     = harnessExpectFailure(Scenario.TlsExpired)
    @Test fun wrongHost_rejectedByDefault()   = harnessExpectFailure(Scenario.TlsWrongHost)
    @Test fun selfSigned_acceptedWhenInsecure() =
        harnessTest(Scenario.TlsSelfSigned, SocketOptions.tlsInsecure()) { assertTrue(it.isOpen()) }
}
```

`harnessTest` is a single `commonTest` helper wrapping `runTestNoTimeSkipping` + connect + `WEBSOCKETS_ONLY` skip + cleanup. The whole `TlsErrorTests` / `NetworkIntegrationTests` / `SniStrictHostsTest` collapse into this.

### 4b. Tests that should MOVE to `commonTest`

| Currently in | Should move to | Why |
|---|---|---|
| `SniStrictHostsTest` (`commonJvmTest`) | `commonTest` | SNI is a cross-platform contract; with the multi-vhost `tls` container every platform can run it |
| `LinuxTlsTests.tlsConnectionRequiresCACertificates` (`linuxTest`) | `commonTest` (the valid-cert conformance test) | "TLS handshake against a valid cert works" is not Linux-specific |
| `JvmExceptionSubtypeTests.brokenPipeOrReset_*`, `readAfterPeerClose_*` | keep JVM-strict subtype assertion in `commonJvmTest`, but the **scenario** (peer-close via L4) moves to a shared `harness` helper both use | de-dup the toxiproxy setup |
| `IoUringCancelTests` cancellation *intent* | the cancellation-correctness assertions belong in a `commonTest` `CancellationConformanceTests`; only the io_uring-specific syscall-count check stays in `linuxTest` | cancellation is a cross-platform contract |

Tests that should **stay platform-specific** (correctly so): `AppleExceptionMappingTests`, `WrapJvmExceptionTests`, `WrapNodeErrorMappingTests`, `LinuxExceptionMappingTests`, `LinuxQuicAddressMarshallingTest`, `IoUringManagerTests` (io_uring is Linux-only), `NodeBufferPoolTests` — these test platform-internal mapping/marshalling, not observable socket behavior.

---

## 5. Timing flakes — concrete per-test fixes

No container fixes a wall-clock assertion. The principle: **assert observable state, not duration.** Cancellation correctness means "the operation returned promptly *relative to the work it was avoiding*" — assert that the job is `isCompleted` after `join()` returned, and that you did **not** wait for the 30s read timeout. Use a generous *watchdog* (`withTimeout`) as the real bound; the `< 500ms` micro-budget is the bug.

| Test | Current | Fix |
|---|---|---|
| `cancelReadCompletesQuickly` | `assertTrue(elapsed < 500)` | Wrap the `readJob.cancel(); readJob.join()` in `withTimeout(5.seconds)`. If `join()` returns, cancellation worked. Assert `readJob.isCancelled`. The *real* regression (waiting the full 30s read timeout) is caught because the 5s watchdog throws. Optionally keep a **soft** check: `if (elapsed > 2000) println("WARN slow cancel ${elapsed}ms")` — diagnostic, non-failing. |
| `cancelWriteCompletesQuickly` | `elapsed < 500` | same pattern; `withTimeout(5.seconds)` watchdog + `assertTrue(writeJob.isCancelled)`. |
| `multipleCancellationsDontCrash` | `elapsed < 500` ×3 | drop the budget entirely — the test name says the intent is "don't crash / don't leak". Keep the loop, assert no exception escaped + `client` closed cleanly. Watchdog `withTimeout(10.seconds)` for the whole loop. |
| `ServerCancellationTests.serverClosesQuickly` | `elapsed < 500` | `withTimeout(5.seconds) { server.close(); serverJob.join() }` then `assertFalse(server.isListening())`. |
| `IoUringCancelTests.cancelCompletesQuickly` | `< 200ms` | `withTimeout(5.seconds)` watchdog; assert job cancelled. 200ms is meaningless under WSL2 scheduling jitter. |
| `IoUringCancelTests.multipleCancelCyclesNoLeaks` | `< 500ms` ×5 | the intent is *no leak* — pair it with an fd-count / `readStats` check before & after, drop the per-cycle budget. |
| `IoUringManagerTests.shutdownCompletesQuickly` | `< 500ms` | the real assertion: "NOP wakeup fired so we did NOT wait the 1s poll timeout". Make `IoUringManager` expose a test hook (e.g. `lastShutdownWokenByNop: Boolean`) and assert *that*. If a hook is too invasive: `withTimeout(3.seconds)` watchdog (still well under the 1s×N degenerate case you're guarding against — actually use a tighter bound only if you can prove the CI floor; otherwise 3s). |
| `IoUringManagerTests.cleanupAndReinitializeWorks` | `< 500ms` ×3 | functional reuse is the intent — the `response.contains(testMessage)` assert already proves it. Delete the `cleanupTime` assert. |
| `IoUringManagerTests.cleanupCancelsPendingOperations` | `< 500ms` | `readException != null || !client.isOpen()` is the real assertion and it is good. Delete the `cleanupTime` budget; keep a `withTimeout` watchdog. |
| `IoUringManagerTests.rapidCleanupReinitializeCycles` | `< 500ms` ×10 | delete budget; the fact that 10 cycles complete inside the outer `runTestNoTimeSkipping(30s)` is enough. |
| `IoUringManagerTests.rapidOpenCloseCycles` | `successCount >= 80%` | under WSL2 even 80% can flake. Make it deterministic: server must `accept` every connection (raise backlog), and assert **100%** success with a per-connection `withTimeout`. A ratio assertion hides real bugs. |
| `ResourceCleanupTests.coroutineCancellationCleansUpSocket` | Run-2 failure: outer `withTimeout(30s)` expired | The body has `delay(60000)` on the *server* side and a client `read(60.seconds)`. The 30s `runTestNoTimeSkipping` budget is *smaller* than the 60s delays — if the cancel timing slips, the watchdog fires. Fix: drop the server `delay(60000)` to `delay(5.seconds)`, drop client `read(60.seconds)` to `read(5.seconds)`; the test cancels long before either fires, so shorter values change nothing functionally but make the 30s outer budget comfortably large. |
| `SimpleSocketTests.checkPort()` CLOSE_WAIT | single-shot `lsof` assert (Run-1 failure) | TCP teardown is asynchronous. Replace the one-shot assert with a **poll-with-timeout**: `withTimeout(5.seconds) { while (readStats(port,"CLOSE_WAIT").isNotEmpty()) delay(50) }`. A socket that never drains is a real leak (test fails); a socket that drains in 200ms is normal kernel behavior (test passes). This single change kills the most-cited flake. |
| `tlsWithSni` UTF-8 decode | `readString()` strict-decodes a TCP-fragmented response | The bug: a multi-byte UTF-8 char split across two `read()` calls makes strict decoding throw. Fix in the **test helper**: read the full HTTP response into one buffer (loop until `Connection: close` EOF) *then* decode once; or assert on the byte-level status line (`HTTP/`) without full-body string decoding. Add a dedicated `harness` test that *deliberately* fragments a multi-byte payload via a toxiproxy `slicer` toxic — that turns this latent bug into a deterministic regression test. |

**Wrapper bug to file (not a flake — a real defect surfaced by the flake):** `ExceptionIntegrationTests.writeAfterPeerClose` and `JvmExceptionSubtypeTests.brokenPipeOrReset` saw a **raw** `java.io.IOException: Broken pipe` from `SocketDispatcher.write0` escape unwrapped. Even with a deterministic L4 close, the JVM write path must wrap that `IOException` into `SocketClosedException.BrokenPipe`. The harness makes the scenario reproducible; the fix is in `commonJvmMain`'s write error mapping. Track separately.

---

### 5a. Enforced: a gating test does not depend on machine speed

`scripts/CoreDefaultsCheck.java` rule X (run by `--rules=all`, in CI and `scripts/prepush.sh`) fails the build for a test that
asserts on real time it measured (`elapsedNow()`, `measureTime`, `System.nanoTime()`, `currentTimeMillis()`), or that follows a bare
real sleep (`Thread.sleep`, a real-time `delay`) with an exact `assertEquals`/`assertTrue`/`assertFalse`. A hang guard (`withTimeout`)
is fine: it only stops a stuck test, and nothing asserts how long anything took. Classes the build already runs outside the gating
lanes (`timingSensitive` in `build.gradle.kts`) and benchmark source sets are exempt; a file that defines its own `Clock` or uses
virtual clocks reads time it drives and is skipped.

Use instead: a clock the test drives, and an order the test forces. The example is `TcpFramePlacementTests` and
`CoreDecodePlacementTests`: whether a decode overran its class is measured on the link's configured clock, so the test hands the link
a clock that only the codec moves (`TransportConfig.withClocks`, `ServerConfig(clocks = ...)`), and "no decode overran" and "three
overran, so the decoder is the reader's" are two tests with exact assertions, true on any machine. Existing hits are in
`scripts/test-speed-baseline.txt`; a new hit fails, and a baseline line that no longer matches fails too, so the list only shrinks.
What the rule cannot see: an exact count that depends on speed without a clock being read (the placement test's old
`assertEquals(0L, placed.demoted)`), a time value that reaches an assertion through a function call, a sleep with its assertion more
than two lines later, and a poll loop.

## 6. Migration path — phased, suite stays green throughout

**Phase 0 — stop the bleeding (no harness, ~1 day). ✅ DONE — commit `5421d42`.** Pure assertion fixes, mergeable immediately:
- ✅ Rewrote all `elapsed < Nms` assertions per §5 (watchdog + state).
- ✅ Converted `checkPort()` to poll-with-timeout.
- ✅ Fixed `coroutineCancellationCleansUpSocket` delay values.
- ✅ Fixed the `tlsWithSni` decode (and `SniStrictHostsTest`, found failing during verification — same UTF-8 straddle) to check the ASCII status line from raw bytes.
- Result: the timing/CLOSE_WAIT/decode flake classes are gone before the harness exists. Verified `jvmTest` 224 green, `linuxX64Test` green. Note: `tlsWithSni`/`SniStrictHostsTest` still reach the public internet — that dependency is removed in Phase 2; the broader public-host TLS tests share the latent decode fragility until then.

**Phase 1 — harness skeleton. ✅ DONE — commit `e3569a5`.** `test-harness/` with `echo` + `http` containers, `docker-compose.yml` (healthchecks on `127.0.0.1` — `localhost` resolves to `::1` and bites), `harness.env`, `generateHarnessConfig` Gradle task generating a single `HarnessConfig` object onto `commonTest`, the single `expect fun harnessHost()` + 5 actuals, `isHarnessAvailable()` probe for graceful skip, `harnessUp`/`harnessDown` Exec tasks (no-op on Windows / missing Docker / `HARNESS_DISABLED=true`) wired to `jvmTest` + `linuxX64Test`. `HarnessConformanceTests` covers the L0 TCP echo round-trip and the L0 HTTP status-line. Verified on JVM and `linuxX64`. The public-host `httpRawSocket*` / `NetworkIntegrationTests.tcp_*` migrations land as part of the Phase-2 work (the harness exists; the tests just need to be rewritten against it).

**Phase 2 — TLS cert matrix (L6). ✅ INFRASTRUCTURE + partial migration — commits `9d55cd3`, `0450fd0`.**
- ✅ `tls` container, `gen-certs.sh` (harness-root + untrusted CA + 5 leaf certs, `openssl ca` backdating for the expired cert), 5 nginx server-blocks on 5 ports, `generateHarnessCerts` Gradle task wired before `harnessUp`, 5 new ports exposed via `HarnessConfig`.
- ✅ `TlsConformanceTests` (10 tests): valid-handshake + valid-GET smoke, four cert-rejection scenarios with strict `assertFailsWith<SSLSocketException>`, four insecure-mode acceptance scenarios. Verified on both JVM and `linuxX64` (BoringSSL) — multiplatform TLS error mapping is now provable.
- ✅ Migrated the six cert-validation tests in `TlsErrorTests` (`badssl.com` family) to `@Ignore` with pointer comments to their harness equivalents.
- 🔶 **CA-trust CI injection (§3c/§3d/§7.3) deferred** — the valid-path test uses `tlsInsecure()` for now; once CI injects the harness root CA into JVM `cacerts` / Linux CA bundle / Apple keychain, switch it to `tlsDefault()`. Tracked in issue #311.
- 🔶 **Remaining migrations deferred** — `NetworkIntegrationTests.tls_*`, `SniStrictHostsTest`, `LinuxTlsTests`, plus the read-shape / concurrent-connection variants in `TlsErrorTests`. All have direct harness equivalents now; sweep is mechanical, tracked in issue #311.

**Phase 3 — toxiproxy (L4). ✅ DONE — commits `0bff529`, `3f9c917`, `a0d3962`.**
- ✅ `toxiproxy` service (ghcr.io/shopify/toxiproxy:2.12.0, distroless image — healthcheck via `/toxiproxy-cli list`). 4 ports: 8474 API + 15000/15080/15443 proxies to echo/http/tls.
- ✅ `Toxiproxy` helper in `commonJvmTest` (HttpURLConnection-only, no new deps). API: `ensureDefaultProxies`, `isToxiproxyAvailable`, `clearToxics`, `addDownToxic` (via proxy `enabled:false` — toxiproxy 2.12 dropped the `down` toxic type), `addResetPeerToxic`, `addSlicerToxic`.
- ✅ `ExceptionConformanceTests` (writeAfterProxyDown + writeAfterPeerReset) — the deterministic regression for the JVM broken-pipe wrapper fix in `1561478`. 5/5 consecutive passes. Originals `@Ignore`'d.
- ✅ `PartialReadConformanceTests` (slicer-driven, asserts UTF-8 round-trip + `readCount ≥ 2` so a regressed slicer fails loud).
- ✅ Remaining `TlsErrorTests` sweep (12 tests → `TlsValidPathConformanceTests` + collapsed dups → existing `TlsConformanceTests`).

**Phase 4 — netem (L3) + QUIC. ✅ DONE — commits `d520030`, `3ea5887`.**
- ✅ `netem-blackhole` service (Alpine + iproute2 + socat, `NET_ADMIN`, `tc qdisc add ... netem loss 100%`). Replaces the magic `10.255.255.1` IP in `SimpleSocketTests.{connectTimeoutWorks,closeWorks}`. Uses a pinned bridge IP (172.30.0.99/24) — docker-proxy on a 127.0.0.1 publish would complete the connect() locally and defeat the blackhole.
- ✅ TLS-1.3-only sixth nginx vhost on port 493 (host 14493); `tlsHarnessFirstReadReturnsData` migrated. `/json` and `/large` routes also added to the valid (443) vhost so the Phase-3 sweep's softened assertions can be tightened back to content-type + ≥ 8 KB body.
- ✅ `quic-echo` container (`eclipse-temurin:21-jre-noble` — alpine/jammy fail the quiche JNI shim's glibc check). Built per-CI-run by new `:quic-quiche:quicEchoJar` task. `QuicHarnessIntegrationTests` (5 tests) on 14433 with `verifyPeer=false` against the harness self-signed cert; originals `@Ignore`'d.
- ✅ `LinuxQuicSmokeTest` — cloudflare-quic.com → 127.0.0.1 (the smoke tests never send packets; only DNS + bind correctness).
- 🔶 **IPv6-only / multi-address DNS coverage deferred** — `LinuxTcpConnection.kt`'s addrinfo iteration is inside a `memScoped` cinterop block with no injection seam, and a real dnsmasq fixture would need root to edit /etc/resolv.conf on the test runner. Tracked in issue #310; ships when the iteration grows a seam or container-side test execution lands.

**Phase 5 — browser/wasmJs + cleanup. ✅ DONE — commits `7c44876`, `20313af`.**
- ✅ CORS headers already in `test-harness/http/conf.d/default.conf` (`Access-Control-Allow-Origin/Methods/Headers: *` with `always`). Browser target itself stays skipped (decision §7.4 / `WEBSOCKETS_ONLY`); headers stand ready for a future browser source set.
- ✅ `integration.yaml` deleted; its content is now part of the always-on `review.yaml` harness arch-matrix job (`ubuntu-24.04` / `ubuntu-24.04-arm` / `macos-latest` with Colima).
- ✅ Per-platform CA-trust injection wired in each CI workflow that runs the harness: Linux `update-ca-certificates` + JVM `keytool -importcert`; macOS `security add-trusted-cert` + JVM `keytool`. `tlsHarnessValid*` family flipped from `tlsInsecure()` → `tlsDefault()` so the default validation path is now exercised against the harness root CA. Cert-rejection family stays on `tlsInsecure()` (their assertion target is leniency).
- ✅ `jsNodeTest` added to the harness up/down wrap. Node TLS implementation now gets cert-matrix coverage on every CI runner.
- ✅ `ktlintCheck` wired as a fast-fail step in `review.yaml` (closes the Phase-1 TODO bullet).
- 🔶 **Public-host originals (`@Ignore`'d throughout Phases 2–4) not yet deleted.** The HANDOFF green-throughout rule keeps them in place until Apple CI has run the harness equivalents at least once. After the first green PR run, sweep with a follow-up PR.

**Green-throughout rule:** at each phase, the new harness test lands and passes *before* the corresponding public-host test is deleted. Never delete-then-add.

---

## 7. Resolved decisions

Settled with the user (2026-05-22):

1. **CI Docker on macOS — Colima.** `macos-*` runners use Colima so Apple targets exercise the full harness; no public-host fallback for Apple.
2. **netem control — static profiles.** Fixed faulty-port profiles; no test currently needs to change conditions mid-connection. Revisit only if a dynamic scenario appears.
3. **CA trust injection — inject per platform in CI.** A CI step adds the harness root CA to each trust store (Apple keychain, Linux CA bundle for BoringSSL, JVM `cacerts`) so the *valid* TLS path keeps real default-path coverage.
4. **Browser scope — confirmed skip.** Browser/wasmJs targets do not exercise the socket harness; the existing `WEBSOCKETS_ONLY` skip stands.
5. **`integration.yaml` — fold into `review.yaml`.** The harness runs as an always-on job on every PR; the label-gated public-internet job is removed.
6. **Harness location — in-repo `test-harness/`.** Committed into this repo for the simplest `docker compose` task wiring; CI builds images per run.
7. **Apple `container` — not adopted; Colima stands.** Apple's native containerization tool is fast on Apple Silicon but immature for multi-service compose + container-to-container networking, and adopting it would fork the harness runtime from Linux CI. macOS CI uses Colima; the Apple-Silicon speed-up comes from arm64-native images, not a second runtime. See §3c.
8. **arm64 — first-class, no emulation.** `linuxArm64` is an existing target with an existing `ubuntu-24.04-arm` CI job that runs the raw `.kexe` (not Gradle). The harness CI runs as an arch-matched matrix (`ubuntu-24.04` / `ubuntu-24.04-arm` / `macos-latest`); each runner builds the harness for its own arch — no QEMU, no `buildx`. The arm64 job brings the stack up/down at the workflow-step level since it bypasses Gradle. See §3e, §3f.

## 8. QUIC robustness — malformed input, fuzzing, and heap-corruption checks

The deterministic harness above proves *correctness under impairment*; this section covers the
three layers that hunt for *crashes and memory corruption* on the QUIC recv path — the highest-risk
surface, because a single unchecked parse of an attacker-controlled datagram takes down the whole
process (the K/N sockaddr / cinterop SIGABRT history, and the 3.2.12 JNI use-after-free).

### 8a. Deterministic malformed-packet floor

`QuicMalformedPacketTestSuite` (commonTest; per-platform concrete + a self-contained Android copy)
blasts a fixed, hand-written list of malformed datagrams at the server's UDP port — truncated/garbage
headers, every long-header packet type (Initial/0-RTT/Handshake/Retry), Version-Negotiation and GREASE
versions, illegal connection-id lengths, oversized token-length varints, and coalesced packets — then
asserts a legitimate client still connects and echoes. A crash takes the test binary down; a parse that
wrongly mutated connection state fails the post-blast echo. This is the regression floor: fixed vectors,
no randomness (no `Math.random`, unavailable on K/N).

### 8b. Coverage-guided fuzzing (Jazzer)

`HeaderInfoFuzzer` (jvmTest) drives the same `quiche_header_info` entry point under Jazzer/libFuzzer via
the `quicHeaderFuzz` Gradle task (`-PquicFuzzSeconds=<n>`, default 60). The committed seed corpus lives
in `quic-quiche/fuzz/corpus/header-info/` (the §8a vectors as binary files); libFuzzer writes discovered
inputs and `crash-*` repros under `build/fuzz/` (gitignored).

- **Why it's worth it despite native parsing.** JVM Jazzer cannot instrument the native quiche parser, so
  coverage feedback (`cov:`) plateaus immediately — this is primarily a **crash/robustness** fuzzer, not a
  coverage-maximizer. Its value is libFuzzer's signal handlers: a native SIGSEGV/SIGABRT becomes a saved
  repro input. A local 25 s run executes ~31 M datagrams through `headerInfo` at ~1.2 M exec/s.
- **No new test dependency.** The target uses the `byte[]` entry-point form, so nothing in jvmTest compiles
  against Jazzer; the driver is pulled into a dedicated, runtime-only `jazzer` configuration.
### 8b′. Native ASAN + coverage-guided fuzzing (cargo-fuzz)

The depth the JVM lane can't reach. `quic-quiche/fuzz/native/` is a cargo-fuzz crate that builds **quiche
itself** with SanitizerCoverage + AddressSanitizer. Two targets, both from the **same** committed seed
corpus, both calling only quiche's *public Rust API*:

- **`header_info`** — `quiche::Header::from_slice`, the public-header parse on every datagram (behind the
  same `quiche_header_info` FFI). `cov: 162 ft: 288`, ~477 k exec/s.
- **`conn_recv`** — `quiche::accept` + `Connection::recv`, the full server recv state machine (the pre-auth
  bytes-from-anyone surface). ~5× deeper (`cov: 835 ft: 1363`); its discovered dictionary surfaces X.509
  cert-DN strings, i.e. the recv path genuinely reaching TLS/cert parsing.

Run via `:quic-quiche:quicHeaderFuzzNative` / `:quic-quiche:quicConnRecvFuzzNative` (`-PquicFuzzSeconds=<n>`).
Both are time-boxed, gating CI lanes on `build-linux`.

- **Real coverage, not a plateau.** Because quiche is instrumented, libFuzzer's `cov:` counter moves — the
  feedback the JVM lane can't produce (it can't instrument native quiche).
- **ASAN catches the memory-error class** (heap-overflow / UAF) in quiche's Rust path directly — see §8c for
  why the JVM/JNI lane can only *approximate* this with glibc malloc-check.
- **Opt-in prereqs:** nightly Rust + `cargo install cargo-fuzz` (not auto-installed, like the Android NDK
  tasks). quiche pinned to the shipped version; `Cargo.lock` committed for reproducibility.
- **BoringSSL-C ASAN (`-PquicFuzzBoringSslAsan`).** By default these targets ASAN quiche's **Rust** only.
  The flag also ASAN-builds the vendored BoringSSL **C** (`CC=clang` + `-fsanitize=address,fuzzer-no-link`)
  so a memory bug in the crypto code `conn_recv` exercises is caught too. It needs **clang** (gcc's libasan
  won't coexist with cargo-fuzz's LLVM ASAN runtime) and is **not yet verified** — kept opt-in and out of
  the gating lane until proven on a clang host.

### 8c. Heap-corruption / UAF guard (glibc malloc check)

The worst QUIC bug class — the 3.2.12 JNI stream-command use-after-free that corrupted the glibc
free-list — does **not** reproduce under ASAN (libquiche.a is non-instrumented); it reproduces under
glibc's own malloc consistency checks. `-PquicMallocCheck` sets `MALLOC_CHECK_=3` +
`MALLOC_PERTURB_` + `glibc.malloc.check=3` on the forked jvmTest worker (set on the Test task, not via
shell env, so it survives Gradle daemon reuse). CI re-runs the recv-path + concurrency-soak suites under
it (`build-linux.yaml`), so a regression aborts the JVM with a diagnostic instead of silently corrupting
state.

### 8d. Third-party interop (existing)

Crash-resistance is necessary but not sufficient; protocol correctness is proven against external stacks:
real handshakes to Cloudflare/Google production QUIC (`QuicPublicEndpointInteropTests`, skip-on-
unreachable) and an aioquic/lsqpack Docker interop for the HTTP/3 QPACK encoder
(`http3/docker-interop`). The wire protocol underneath is Cloudflare's quiche.

h3spec's 86 cases are ported into our own tests (`quic-quiche/src/coreTest/.../conformance/H3SpecLedger.kt` accounts for each
one): 44 rows over a real quiche pair on virtual time, in process, with no socket (a peer that really seals each
malformed packet: QUIC transport frames, TLS alerts, 0-RTT), and 42 HTTP/3 and QPACK tests. Each row also runs in every
connection state (fresh, after a move, while a path is validated, after a move back, closing) and against our client where
the RFC binds a client too. The external h3spec run in CI is a cross-check of the same list, not the proof.

## 9. Allocation gates

A gate counts what one operation of the core allocates, after warm-up, in rounds, and holds the least round
to a pin measured on that platform. The operations are those the public path repeats: a 64 B echo on one
stream, a 64 B datagram echo, a 1 KiB lent write, and the copy of a caller's buffer that has neither an
address nor an array (the by-index fallback of `NativeBytes.copyBuffer`, behind a `slice()`). Each also
reports its time per operation, ungated.

| Platform | Task | Counter | Counts | Cannot see |
|---|---|---|---|---|
| JVM | `:quic-quiche:coreAllocationTest` | HotSpot `ThreadMXBean.getThreadAllocatedBytes` | exact bytes, per thread (caller, loop) | malloc |
| Android | `:quic-quiche:androidAllocationGate -PandroidSerial=<serial>` | ART `Debug.startAllocCounting` | exact bytes, the caller's thread and the whole process | malloc; timings run with the counter off, in a debuggable APK |
| Kotlin/Native | `:quic-quiche:nativeAllocationGate` (macOS arm64, `-opt` test binary) | the collector's account of two collections with none between (`GC.lastGCInfo`) | exact object count, the whole process; bytes only by 256 KiB page | malloc; a thread's share; object sizes |

The JVM gates live in `src/jvmTest` (`*AllocationTests`). The Android and Kotlin/Native gates share one
source, `src/allocationGateTest` (`CoreAllocationGates`); each platform's test source set supplies
`platformAllocationGate()`, which counts and holds the pins. `connectedAndroidTest` and every native test
task leave `CoreAllocationGates` out. `androidAllocationGate` installs the test APK on the one device named,
runs the gates, prints each gate's line, and uninstalls the APK if the device did not have it before.

Where they run: `coreAllocationTest` on CI. `nativeAllocationGate` can run on a macOS CI runner (the -opt
test binary links in minutes, off the iOS-simulator critical path). The Android pins are from real devices
(a mid-range and a budget phone agree within 5 %); an emulator lane could run the gate but would gate a
different ART build and CPU, so `androidAllocationGate` stays a local device gate.

## 10. CI performance evidence

Perf work is paused while the API is shaped; CI collects evidence instead, for later analysis. Counts and bytes
only: a wall-clock number from a shared runner is noise, so none is kept.

| What | Where it is produced | Artifact (14 days) |
|---|---|---|
| Java Flight Recorder, default profile (`settings=default`, `dumponexit`), one file per test JVM fork | `<module>/build/jvm-logs/jfr-<task>/hotspot-pid-<pid>-id-<n>-<time>.jfr`, from the root `build.gradle.kts` when `-PjfrEvidence` is passed | `jfr-evidence-<lane>` |
| Per-operation counts and bytes the tests already measure (bytes per connect, per DATA chunk, per inline write) | `<module>/build/perf-evidence/<TestClass>.jsonl`, written by testkit's `PerfEvidence`; quic's `PerfGates` writes the same record to `quic-quiche/build/perf-gates/` | `perf-evidence-<lane>`: one JSON, merged by `.github/actions/perf-evidence` with `perf-trend.py merge` |
| qlog (unchanged) | the QUIC interop and echo endpoints write `<side>/qlog/*.sqlog`; the interop lanes upload them with their evidence | as before |

**What an idle connection keeps, beside the last release.** `:tcp:retainedMemoryTest` and `:quic-quiche:retainedMemoryTest` gate it, and
their lanes' job summaries put each case beside its value in the last release (`.github/idle-connection-memory.json`). After a release,
write that file from the artifacts of its full run, and commit it:

```
.github/scripts/perf-trend.py release --name <version> --metric "heap bytes per idle connection" \
    --out .github/idle-connection-memory.json perf-evidence-linux-slow-retained-tcp.json perf-evidence-linux-slow-retained-quic.json
```

The lanes: `linux` (build-linux.yaml `checks-tests`: every module's `jvmTest`) and `linux-quiche-jvm-<n>` (`quiche-jvm`:
`:quic-quiche:jvmTest` on each backend and launcher). The flag is off locally and in every other job; without it nothing changes.

Not recorded, on purpose: `lincheckTest` (Lincheck fails open under another JVM agent), every `*Allocation*` task
(`coreAllocationTest`, `jvmAllocationC1Test`, `http3AllocationTest`: they assert exact bytes and run as production runs),
`timingSensitiveTest` and `jvmSimTest`. This recording is separate from the stall ring (`.github/actions/jvm-flight-recorder`),
which keeps the last minute and writes it only on a failure or hang.

Opening a recording: `jfr summary <file>`, `jfr print --events jdk.ExecutionSample <file>` (CPU samples),
`jfr print --events jdk.ThreadPark,jdk.JavaMonitorEnter <file>`, or JDK Mission Control. The JSON is a list of
`{test, metric, value, gate, unit, os, arch, jdk, lane}` records; add a measurement with
`PerfEvidence.record(Owner::class.java, "test", "metric", value, "bytes")` from a test that depends on `:testkit`.
Allocation tests in modules that do not (`:http1`, `:http2`, `:sans-io-call`, `:outcome`) are not yet wired.

## 11. The local gate: the CI-only lanes, on our own machines

Four lanes exist only in CI: the Windows JVM job, the Android emulator job, the iOS simulator shards and the QUIC
interop matrix. `scripts/local-gate.sh` runs the same tasks for one commit on machines of our own, in parallel,
and prints one table. It is not a CI replacement and registers no GitHub runner: the Windows host and the Linux docker host are
reached over ssh, and the Android and iOS lanes run on the Mac it is started from.

```
scripts/local-gate.sh [--lanes windows,android,ios,interop] [--quick|--full] [--out DIR] <commit>
```

Setup, once: copy `scripts/local-gate/local-gate.env.example` to `.local-gate.env` (gitignored) and name the two ssh aliases,
`GATE_WINDOWS_HOST` (the Windows host: ssh lands on its WSL side, the Windows side is driven with `powershell.exe`) and
`GATE_LINUX_DOCKER_HOST` (the machine whose docker runs the interop matrix; it may be the same one). No host name is in the repo.
The commit under test is read with `git archive`, so an unpushed local commit works.

| Lane | What it mirrors | `--quick` | default | `--full` |
|---|---|---|---|---|
| `windows` | `review.yaml` `build-windows`: `-PquicheJvmBackend=jni` with the MinGW-built `quiche_jni.dll`, the rwlock red test, the native-abort agent | `:jvmTest :tcp:jvmTest` | plus `:quic-quiche:jvmTest` (the plain leg) | plus the JFR-ring leg and the JDK 21 test-launcher leg |
| `android` | `android_integration.yaml` `android-emulator`: `scripts/android-emulator-tests.sh` (CI's own step body) on an arm64 emulator | API 29, `connectedAndroidTest` of every module, no harness | API 29, the CI script with the quic-echo harness, then the harness-coverage audit | APIs 29, 35 and 36 |
| `ios` | `build-apple.yaml` `kn-tests`: the two iOS simulator shards, in a simulator booted by UDID | `:tcp` and `:udp` | both shards, one worker, `--continue` | plus the tvOS and watchOS shards |
| `interop` | `quic-interop-gate.yaml`: the pinned runner and peer images, our endpoint image built from the commit, judged by `quic-interop-gate.py` | peers quic-go and ngtcp2, four tests | peers quic-go, ngtcp2, quiche and picoquic, every test | every peer but chrome and haproxy, the whole judge |

Each lane gets a timeout (`GATE_TIMEOUT_MIN_<LANE>`, minutes) and a stall watch (`GATE_STALL_MIN`, default 20 minutes without a write
to the lane's log), writes `junit-summary.json` in the schema of `.github/scripts/junit-summary.py` (the CI script produces it from the
JUnit XML the lane collected) and `lane.log` under `build/local-gate/<sha>/<lane>/`. The exit status is 0 only when every lane passed.
Everything a lane starts it stops again: the emulator by its own pid, the simulator by its own UDID (deleted), the harness server, the
Windows processes whose command line names `ditchoom-gate`, the interop runner container. Nothing else on a host is touched.

What each lane needs, and what differs from CI:

- **windows.** A Zulu 25 JDK unzipped under `%USERPROFILE%\ditchoom-gate\jdk\` (Zulu 21 for the JDK 21 leg), a checkout of the commit
  under `...\ditchoom-gate\co\<sha>` on the Windows filesystem, a Gradle home beside it. No installer, PATH or system setting. The DLL
  is cross-built, as in `build-linux.yaml`, by `scripts/local-gate/remote/win-natives.sh` on the WSL side (Rust with the
  `x86_64-pc-windows-gnu` target and `mingw-w64`; keep its link step in step with that workflow).
- **android.** The Mac's SDK and emulator; the system image (`default` first, as CI's `target: default`, else `google_apis`) is installed with `sdkmanager` if the API level has none. An AVD named
  `ditchoom-gate-api<N>-<pid>` is created for the run and deleted after it (`-no-snapshot -wipe-data`, so no snapshot is ever read or
  written), on a console port of its own, with every adb call pinned by `ANDROID_SERIAL`: a phone or another emulator on the Mac is never
  addressed. CI runs x86_64 images under KVM; an Apple-silicon Mac runs arm64-v8a, and the natives are built for that ABI. CI's docker
  `quic-echo` service runs as the same jar on the Mac's loopback (`10.0.2.2:14433` from the emulator, the docker contract).
- **ios.** A simulator created for the run, booted, named to Gradle as `IOS_SIMULATOR_BOOTED_UDID`, shut down and deleted at the end.
  Without a booted device every public-endpoint test skips and reads green, so the lane fails on any skip: CI's two
  shards skip nothing.
- **interop.** The runner and tshark run in an image of our own (`ditchoom-gate-runner:*`) that drives the host's docker through its
  socket, so nothing is installed on the host. The runner's docker networks are fixed, so cells run one after another where CI runs
  each on its own VM: `--full` is hours. The docker host needs docker and python3 only; the endpoint image (gradle, JDK 21, jq) and the
  runner image are built on `GATE_INTEROP_BUILD_HOST` (default: the docker host) and streamed over when that is another machine.
  On a shared host set `GATE_INTEROP_CPUS`, `GATE_INTEROP_CLEAN_IMAGES=1` and `GATE_INTEROP_MIN_FREE_GB`; remote work runs under
  `nice -n 10`. The docker host must run the runner's simulator on a native Linux bridge: on a WSL2 docker host (kernel 6.18,
  `br_netfilter` loaded) the client's datagrams never leave the client's veth, so every cell fails its handshake. Not mirrored: the `chrome` peer and the held haproxy image (a GHCR token).

Reading a result: the table, then `<lane>/junit-summary.md` (failures with a rerun command) and `<lane>/lane.log`. A lane that cannot
run reports `error`, never `passed`.

## 11b. Where a failed test's evidence is

Every failed test leaves a **bundle**, whatever layer it tests and whether or not it opened a connection. No test class opts in, and no module
has a list to keep: the root build gives testkit's `FailureEvidenceListener` to every module that has JVM tests (a module with its own
`src/jvmTest/resources/META-INF/services/org.junit.platform.launcher.TestExecutionListener` keeps it: testkit's own tests, and quic-quiche, whose
listener adds the QUIC layer and the leak kit's naming), runs the module's JVM tests on the JUnit Platform, and the listener writes the bundle when a
test ends red. A JVM test task whose classpath has no such listener **fails before it runs** (`evidenceListenerGuard`, root `build.gradle.kts`).

Off the JVM (Kotlin/JS, wasm, Kotlin/Native run by Gradle) the build's own Gradle-side listener (`OffJvmFailureBundles`) writes
`<method>.<task>.failure.txt` (the failure, its stack) and the manifest line; the test process gets `CORE_FLIGHT_DIR`, so testkit's `recordedTest`
bundle lands beside it (on Node through `fs`; Kotlin/JS and wasm cannot name the running test, so their files are filed under the failing test by the
failure message). A browser cannot write files: testkit prints each file as one `::core-flight-file::<path>::<base64>::end::` line, which the
Gradle-side listener decodes into the directory and `scripts/ci-red` decodes from the job log.

**Replay on failure.** A `FakeNetwork` made while a test is kept (the listener began it, or it runs in `recordedTest`) records both ends of every
TCP connection (`RecordingNetwork` over it, the accepted side as `tcp/1-accepted`); if the test fails the recording is written as
`<method>.network.replay.recording`. A test that passes drops it; a test that makes no `FakeNetwork` has none; UDP is not recorded.

Where: `<module>/build/core-flight/<TestClass>/<method>.<kind>`, each file named in `<module>/build/core-flight/manifest.jsonl`
(`{"test":"Class.method","lane":"<job>:<task>","files":[...]}`, paths relative to the repository root). Every CI lane uploads
`**/build/core-flight/` when it fails, so the same path is in the artifact (`test-reports-*`). Copy it out before a rerun: a rerun overwrites it.

| File | What it holds |
|---|---|
| `<method>.failure.txt` | the failure and its stack |
| `<method>.threads.txt` | every thread's stack at the moment of the failure |
| `<method>.layers.txt` | the **layer facts** of the test, oldest first: the latest 2 MiB of what `Tcp`, `Datagram`, `Scopes`, `Network` and `Sessions` (and `Quic` in quic-quiche) told at Debug, each with its order `#n`, its time and the loop's pass number |
| `<method>.coroutines.txt`, `.jobs.txt`, `.resumes.txt` | the coroutines alive, the job tree and each coroutine's resumes, where the test ran inside `recordedTest`/`recordedBlocking` |
| `<method>.<connection>.trace`, `.loop` | a QUIC connection's flight recording and a loop's end (quic-quiche) |

**The layer facts** reach the ring through the config: `TransportConfig.Default.leaked()` (the test kits' one entry point; `evidenced()`
alone for a test that does not want the leak kit) joins the running test's ring to the config, so every connection, listener and link the
test opens with it is recorded without the test saying so. A test that builds its own `Watch` or `Recorder` keeps what it asserts on; its
facts are not in the ring. The ring is a `Recorder` that drops the oldest facts: a passing test pays for the facts it makes and writes
nothing. The allocation and timing gates, Lincheck and the main-thread gate keep no ring (`core.flight.ring=off`), so the production path
they measure is unchanged.

**Hand-off points** (Tcp `LoopHandoff`, Datagram `HostTurned` and `HostMembership`, all Debug) say which thread met the loop, in which order, and
on which of the loop's passes: a task posted to the loop's inbox and taken from it, the system's readiness (`OsReady`), the claim a close, a
graceful finish or an abort makes on a connection (`...ClaimWon` / `...ClaimLost`), a read deadline firing, a cancelled write arriving, the
loop ending; and for a datagram host a turn's cause (timer fired and how late, or woken before it), a link added, a link removed, the host
closed. The thread name and the loop's pass number are the sequence a forced-ordering test replays.

**The gap check.** `.github/scripts/evidence-gap.py` (action `.github/actions/evidence-gap`, tested by `tests/evidence-gap.test.sh`) reads the
JUnit XML of every JVM test task and the bundle beside it. A failed test with no bundle is an *evidence gap*: it is annotated
(`Evidence gap`) and the job fails, whatever else it reported. The fix for a gap is never to rerun: list the listener in the module, or
find why it did not run.

**The JFR ring.** Every JVM lane starts `.github/actions/jvm-flight-recorder` (a ring of the last 60 s of every test worker) and uploads it
only on failure, as `jfr-ring-<lane>`. The Windows plain leg stays the one untraced Windows run, the control for what a recorder hides.

## 12. Finding a cause

The order is fixed, because each step is cheaper than the next and rules out more.

1. **Read the evidence the failure left.** The flight bundle, the recorder's events and the thread dump come first. If
   they do not name the layer that stopped, add the missing event before running anything again: a rerun without a new
   event teaches nothing.
2. **Name the place where time stops or is added.** Put one operation on a timeline (queued, handed to the layer below,
   taken by the system, acknowledged, received, delivered) for the good and the bad version, and compare leg by leg.
3. **Ask the right tool.** A profiler shows threads that run. It does not show a thread waiting in the kernel, and an
   operation that got slower while its CPU fell is waiting, not working.
4. **Read the source of the layer below** at the version nearest to the one that runs: the kernel, quiche, the JDK. Do
   this before trying options by experiment. Write down the version read when it is not the version that ran.
5. **State the cause so that it can be wrong**, with the number that would disprove it, then count that number.
6. **Prove it from both sides.** A test that forces the state and is red before the change, and the original
   measurement with three arms: the last good version, the current one, the current one with only this change.
7. **Say what is left.** A cause that explains three quarters of a gap leaves a quarter unexplained; write that down.

Words for a report: *proven* (steps 5 and 6 are done), *likely* (fits the evidence, not yet tested), *unknown*.

| Layer | Deterministic reproduction | Evidence from a live run | Source to read |
|---|---|---|---|
| Byte codec | `ConformanceTable` row, every split | the bytes | the RFC (`docs/rfc`) |
| Sans-io machine | `MachineHarness` and `VirtualClock` | its events through `Observer` | the RFC, the machine |
| Shared state between threads | a forced interleaving, then a Lincheck model | event order in the recorder | the cell's states |
| QUIC connection | virtual-time pair, simulated network | recorder events, qlog | quiche at the pinned version |
| Event loop | controlled dispatcher | late-timer and loop events, thread dump, JFR thread parks | the poller |
| JVM | fixed inputs, allocation gates | JFR: CPU samples, allocation, parks | the JDK |
| Socket and kernel | none: the kernel is not ours to script | system-call time, socket and network-memory counters, a kernel stack of the stuck thread | XNU, Linux |

A layer is finished when its row can be filled in: it has an observer, a way to force its states without a real clock,
and a counter or event for every place where it can wait.

Two examples, both from December 2026:

- *QUIC on macOS stopped for 12 to 37 seconds.* JFR and Java stacks could only show a thread inside a native send. Kernel
  stacks showed that thread asleep while allocating network memory, and XNU (`uipc_syscalls.c`, `mbuf_packet_from_uio`)
  shows that the batched send asks for memory with a fixed "may wait", whatever flags the caller passes. An experiment
  with the flags had already cost hours; the source answers it in one line.
- *Short QUIC streams got slower while CPU per operation fell.* The timeline put most of the gap between the last data
  read and the peer's end of stream. Counting the buffer's state as the read's block returned showed the end was already
  there but not handed over until the loop's next turn. Forcing that state gave the red test, and the three-arm run gave
  the size: `docs/perf-log.md`.

Kernel stacks and socket lists name every program on a machine. Keep them out of commits, pull requests and artifacts.

## A wait has one end: `WaitSuite` (`:io-testkit`, experimental)

A wait that starts again with every piece that arrives passes its deadline many times over. That can happen in every protocol, so
the scenarios are one set (`com.ditchoom.io.testkit.wait`), each on the hand clock with a deadline D: the peer sends nothing;
the answer one byte at a time, each just before D; pieces that carry nothing (empty frames, unknown frames, pings, keep-alives,
comments, interim heads) each just before D; a message whole but for its last byte; the answer, then an end that never comes
(the next read waits from its own call); what is there already with a zero deadline; a cancelled wait that leaves what came for
the next read; a deadline that passes with a part held, which the next read gets whole; a byte due
in the instant the deadline passes (it goes to one of the two reads, never lost). A protocol runs them by describing itself: its documented rule (`OneEndInAll`, or `SinceProgress` and what counts), where it documents it, what its
bytes look like and how to open one read over a peer that plays a script.

```kotlin skip="sketch of a protocol's own description: its machine and wire are the reader's own"
internal object MyHeadWait : WaitSubject {
    override val name = "my protocol, request head"
    override val rule = WaitRule.OneEndInAll
    override val documented = Documented.Stated("MyOptions.headWait", "one wait in all, which nothing restarts")
    override val wire = WaitWire(answer = myHeadBytes, nothing = mapOf("ping" to myPingBytes))
    override fun TestScope.open(script: PeerScript): WaitReader {
        val link = MyRig(handClock()).also { script.playInto(this) { bytes -> it.peerSends(bytes) } }
        return WaitReader { deadline -> link.readHead(Deadline.Within(deadline)).asWaitAnswer() }
    }
}
class MyHeadWaitTests : WaitSuite(MyHeadWait)
```

A row that does not hold is pinned in `deviations` with its reason and the trace it has today: the suite fails when the behaviour
changes either way, so the pin leaves in the commit that cures it. A protocol that documents nothing says so with
`Documented.NotStated`. Every test prints `WAITKIT | protocol | scenario | what happened | verdict`; the table of a report is
made from those lines. The kit proves itself on a made-up protocol with eight flaws (`WaitSuiteCatchesFlawsTest`). The rows of
the protocols are in the `*WaitTests` of their modules: io's reads and messages, TLS, HTTP/1.1, HTTP/2 and HTTP/3 at both ends, tunnels, WebTransport and a QUIC stream through quiche. None has a pin.

A wait that no caller chooses (the answer to a tunnel, 15 seconds) names itself as the subject's `deadline`; the scenarios then play on that one.
