# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project Overview

Kotlin Multiplatform library (`com.ditchoom:socket`) for cross-platform socket networking. Provides suspend-based async socket I/O with platform-native implementations.

## No ByteArray in Production Code

Production source sets (`*Main/`) must not allocate or accept `kotlin.ByteArray`. `ByteArray` in a hot path means a guaranteed copy; this library exists to avoid that. Use `ReadBuffer` / `WriteBuffer` / `PlatformBuffer` from the `com.ditchoom:buffer` dependency.

**Platform boundaries** (JDBC `setBytes`, Node `socket.write`, Apple CF / CG / `NSData`, OpenSSL `SSL_write` fallback paths, etc.) sometimes genuinely require a `ByteArray` at the edge. For those, annotate the allocation with `@Suppress("NoByteArrayInProd")` and a one-line inline comment naming the specific driver/API surface — this keeps intentional boundary copies visible during review and prevents the suppression from propagating into hot-path code.

Tests (`*Test/`) may use `ByteArray` freely — the discipline only applies to production source sets.

## Build Commands

```bash
# Build all targets
./gradlew build

# Run all tests
./gradlew allTests

# Run platform-specific tests
./gradlew jvmTest
./gradlew jsNodeTest
./gradlew macosArm64Test
./gradlew iosSimulatorArm64Test

# Compile everything, no tests: the gate to run before merging a rename or any public-name change
scripts/compile-everything.sh

# Quick JVM tests to iterate with (every module, or `:tcp:quickTest`): jvmTest without the tests scripts/slow-tests.txt names.
# A new test is quick unless named there with a reason; a quick test over 2 s fails the task (-PquickTestBudgetSeconds, -PquickForks=N).
./gradlew quickTest

# Lint
./gradlew ktlintCheck
./gradlew ktlintFormat           # auto-fix

# Run a single test class (JVM example)
./gradlew jvmTest --tests "com.ditchoom.tcp.SimpleSocketTests"

# Publish to local Maven
./gradlew publishToMavenLocal
```

`scripts/compile-everything.sh` compiles what the normal gates skip: benchmarks (jvm, soak, native, android-micro, android-app, baselineprofile), `docs-samples`, `ios-probe`, instrumented and custom test source sets (`./gradlew compileEverything`), then the builds that consume published artifacts (`.ci/consumer-smoke`, `.ci/android-minsdk-consumer`, `scripts/footprint`) against a temporary publish of this tree. Compile only, about 1.5 minutes with warm caches. `SKIP_PUBLISHED=1` runs the first part alone. Linux, Windows, JS and wasm compilations are left to their own lanes.

Builds with JDK 25: the Gradle launcher, the Kotlin toolchain (`jvmToolchain(25)`) and the default `jvmTest` launcher. Published bytecode does not move: Java 17 for the base classes and Java 21 for the multi-release FFM tier (`META-INF/versions/21`), each compiled against that release's API (`-Xjdk-release`, root `build.gradle.kts`), so consumers run on JDK 17+ (FFM on 21+). `:quic-quiche:jvmTest` defaults to the backend the jar selects on its launcher (FFM on 21+, JNI below); `-PjvmTestLauncher=21|17` and `-PquicheJvmBackend=jni|ffm` select the compatibility lanes CI runs. Apple targets only build on macOS.

## Architecture

### Modules (5.0 names)

`io` (`com.ditchoom.io`: the byte layer under the network contract: `ByteIn`/`ByteOut` and their verbs, `Deadline`, `ByteLink`/`drive`, the chunk machinery in `.chunk`; internal seams are `@InternalIoApi`), `io-loop` (`com.ditchoom.io.loop`, internal: the owned loop), `transport` (root, packages `com.ditchoom.transport` and `.tls`: the shared contract, the TLS vocabulary and `NetworkBinding`; it names no TCP type; `TcpConnection`/`TcpListener`/`TcpOptions`/`TlsConfig`/`TlsServerConfig` live in `com.ditchoom.tcp` in the `tcp` jar and are passed as typed `tls`/`options`/`reach` arguments to `connectTcp`/`bindTcp`; root, `tcp`, `udp` and `io` never depend on the network monitor), `transport-network` (`com.ditchoom.transport.network`: the one adapter that depends on both root and `network-monitor`: `withNetworkMonitor`, redial hints, `NetworkId.binding()`, conversions to the trace's `Traced*` values; `verifyRuntimeGraph` fails if root, `tcp`, `udp`, `io` or `io-loop` gain an edge to `network-monitor` or `transport-network`), `tcp`, `udp`, `quic` (the contract, `com.ditchoom.quic`; no engine, no `io-loop`), `quic-quiche` (the engine, `com.ditchoom.quic.quiche`, passed at the call site as `connectQuic(Quiche, …)`), `quic-quiche-natives:<host>`, `quic-quiche-sim` (never published), `quic-trace-tools`, `io-loop`, `trace`, `testkit`, `testsuite`, `http1`/`http2`/`http3`/`http`, `webtransport`, `websocket` (`com.ditchoom:websocket`, package `com.ditchoom.websocket`: RFC 6455 as a sans-io carrier machine, beside the HTTP modules; it depends on `http-core`, `http1` and what they depend on, never the reverse), `network-monitor`, `outcome`, `sans-io*`, `socket-bom`. `scripts/reorg/apply-5.0-names.sh <base>` re-applies the rename onto a newer base.

### expect/actual Pattern

The library uses Kotlin's `expect`/`actual` mechanism for platform-specific socket allocation:

- `src/commonMain/` - Shared interfaces and `expect` declarations
- `src/commonJvmMain/` - JVM/Android implementations (shared via custom source set hierarchy)
- `src/appleNativeImpl/` - Apple platforms: the base's DNS-SD name resolution (`nw_resolve.h`); TCP's `NWConnection` shim (`nw_helpers.h`) is in `tcp/src/nativeInterop`; there is no Swift in this repo
- `tcp/` - TCP and its TLS: `TcpConnection`/`TcpListener` allocation, `connect`, `bind`, and the engines below (same source-set layout as the root). The root `socket` module is the shared transport base (`TransportConfig`, failures, observer, byte verbs, name resolution) and has no edge to `tcp`; QUIC has none either
- `tcp/src/jsMain/` - Node.js `net.Socket` implementation (browser throws `UnsupportedOperationException`)

### Core Types (in `com.ditchoom.transport`)

- `TcpConnection` - The connection interface: a `BidiStream` (`ByteIn`, `ByteOut`, `closeWrite()` = a FIN with reads still open) plus the socket's facts (`localPort()`, `remotePort()`, `tls`, `stats()`). It ends with `close(within)` (graceful: waits, at most that long, and answers a `ShutdownReport`) or `abort()` (a reset); TCP has no `reset(code)` and no `stop(code)`, and the compiler refuses both. `connectTcp { }` dials one
- `TcpListener` - Server that emits `Flow<TcpConnection>` from `bind()`
- `TcpClientConnection` - The not-yet-connected connection `TcpConnection.allocate()` hands back; `open(port, hostname)` dials it
- `SocketOptions` - TCP options (keepAlive, buffer sizes; no-delay is always on)

### Reader/Writer (in `com.ditchoom.io`)

- `Reader` - `suspend fun read()`, `readString()`, `readFlow()`, `readFlowString()`
- `Writer` - `suspend fun write()`, `writeString()`
- Uses `ReadBuffer`/`WriteBuffer` from the `com.ditchoom:buffer` dependency

### Platform Implementations

| Platform | Implementation | Source Set |
|----------|---------------|------------|
| JVM | (all rows: `:tcp`) Every OS: owned selector loops over non-blocking `SocketChannel` (`internal/seat`); the only transport on every JVM, Windows and Android included (`AsynchronousSocketChannel`/NIO2 is gone, and `-Dsocket.jvm.tcp` no longer chooses a transport; only `-Dsocket.jvm.tcp.coalesce` is read) | `commonJvmMain` |
| Android | Same as JVM: owned selector loops, shared via `commonJvmMain` | `commonJvmMain` + `androidMain` |
| Apple | `NWConnection` via C helpers in `nw_helpers.h` | `tcp` `appleNativeImpl` |
| Node.js | `net.Socket` API | `jsMain` |

The table above covers TCP in the root module. QUIC (`:quic-quiche`) is Cloudflare quiche on **every** platform — including Apple, where the client's UDP datagrams ride `NWConnection` (for path-migration awareness) and the server uses a dual-stack POSIX UDP socket. The engine is in `quicheMain` (with `quicheNativeMain`, `quicheAppleMain`), under the targets that have quiche; `commonMain` is the API every target sees, and tvOS/watchOS/JS/wasmJs answer that there is no QUIC. There is no Network.framework-native QUIC backend (the former `:quic-nw` module was deleted in June 2026).

### The datagram engine's native library: `:udp-natives`

`libditchoom_qnet` (the readiness poller, kqueue on Darwin and epoll on Linux and Android, and the batched UDP socket calls) is `:udp-natives`' own: its C in `udp-natives/src/qnet`, the host and Android build tasks, the bindings (`JniQnet`, `FfmQnet` in the multi-release tier) and `QnetLibrary`, which loads and checks them. JNI natives are bound by `RegisterNatives` in `JNI_OnLoad`, and the FFM binding looks every export up at load; a name, a descriptor or an ABI version that disagrees fails the load with a typed `QnetLoadRefusal` that names it, not the first call. A library file ships as `udp-natives-<host>` (Windows has none and runs the JDK stack); each `quic-quiche-natives-<host>` brings its own. Kotlin/Native compiles the same C in `:quic-quiche`'s `QNet` cinterop. The library has its own CI artifacts (`qnet-linux-natives`, `qnet-apple-natives`), so a QUIC-only change never rebuilds it and a qnet change never rebuilds quiche. Build and test on a host: `./gradlew :udp-natives:jvmTest` (it runs the C selftest first).

### The TCP send limit's native library: `:tcp-natives`

`libditchoom_tcpnat` (`setsockopt TCP_NOTSENT_LOWAT`, and the kernel's unsent bytes and round trip from `TCP_INFO` / `TCP_CONNECTION_INFO`) is `:tcp-natives`' own, built, signed, loaded and released the way `:udp-natives` is (`gradle/natives-artifacts.gradle.kts` is the one script for both): `tcp-natives-<host>` artifacts and `tcp-natives-all`, runtimeOnly for the application. JNI on JDK 17-20 and FFM on 21+ (multi-release tier); `SocketChannelImpl.fdVal` is read through JNI `GetIntField`, so no JVM flag is ever required. A missing library is a typed `TcpNatLoadRefusal` naming the artifact, and the connection runs with today's send behaviour, telling its observer once (`UnsentLimitUnavailable`). Android uses `android.system.Os` and no library. The rule itself (`UnsentRule`: `clamp(64 KiB, 4 MiB, 2 x rate x absence)`, rises at once, falls an eighth a cycle, halves at once when the reader made no progress for a round trip) is plain Kotlin in `tcp/src/seatShared`, tested in virtual time.

### Randomness and the simulation library

No published artifact can seed, pin or replace the randomness behind TLS, connection ids, stateless-reset tokens, token keys, PATH_CHALLENGE data or packet-number skips. Production sources (`*Main/`) name no `kotlin.random.Random`; ids, tokens and keys draw from `SystemEntropy` (in `:sans-io`, `@EngineApi`), the one source: a final class with a private constructor that takes nothing. A replay puts recorded values in place of a machine's `RandomSource` only (`@ReplaysRandomness`); QUIC and TLS never see one (`ReplayRandomnessReachTest`). `scripts/CoreDefaultsCheck.java` rule G and the release guards (`.github/scripts/release-entropy-guard.py`, `release-entropy-lookup.py`) fail the build otherwise.

`:quic-quiche-sim` is the one place quiche's own draws can be seeded. It is never published (`checkSimNeverPublished`), builds `libquiche_sim` from the same source and patches as `libquiche` plus the entropy pin under `--cfg socket_sim`, and holds the seeding API (`QuicheRandomPin`, `QuicheEntropy`, `QuicheEntropySource`, `QuicheSimLibrary`). JVM hosts only.

Tests that seed quiche run in `:quic-quiche:jvmSimTest` (the seeded sweeps, `sweepTests`, in `:quic-quiche:handshakeSweepTest`), whose classpath puts the simulation image first; the list of those classes, with why each is there, is `seededTests` in the root `build.gradle.kts`. Every other test task runs the published library.

### qlog and the diagnostic library

The shipped quiche (`libquiche`, every platform) is built **without** the cargo `qlog` feature: the qlog crate, serde_json and the event plumbing are a diagnostic, and they cost size and hot-path time in every user's binary. `quiche_conn_set_qlog_path` stays exported (`0007-qlog-stub.patch`) as a stub that answers false, so the JNI, FFM and Kotlin/Native bindings are unchanged, and a connection that asked for qlog (`QlogTarget.File`, `QUIC_QLOG_DIR`, `quic.qlog.dir`) runs on and is told: its trace carries `QLOG_UNAVAILABLE <path>` (`TraceEvent.QlogUnavailable`, distinct from `QLOG_REFUSED`, where qlog exists and one path could not be opened) and the console says so once per process.

`:quic-quiche-diag` is the one place qlog is built. It is never published (`checkSimNeverPublished`), builds `libquiche_diag` from the same source and patches as `libquiche` plus qlog, and holds the `QuicheNativeNames` image a test task puts first on its classpath (JVM hosts only, as `:quic-quiche-sim`). Tests that read qlog run in `:quic-quiche:jvmDiagTest` (the class list is `qlogTests` in the root `build.gradle.kts`; `qlogAlsoTests` run there too, for the half of each that needs qlog); a test that needs qlog and is not in that list calls `requireQlog()` and skips loudly. The quic-echo and quic-interop jars (interop gate, walk server, device-probe peer) carry the diagnostic library. A probe or walk APP on a target with no diag flavour (Android, Apple, Linux static) is built with `-PquicheQlog=true`, which builds the production-named natives with qlog; a release build never sets it.

### Time and the injected clocks

No production source (`*Main/`, and the shared sets the targets add by srcDir) reads time directly: no `TimeSource.Monotonic`, `Clock.System`, `System.nanoTime`, `NSDate`, `performance.now` or `clock_gettime`. Every deadline, age, expiry and certificate-validity check reads `Clocks` (`:io`, `SystemClocks.kt`: `monotonic` for waits and ages, `wall` for the calendar), which a component gets from its config or its parent (`TransportConfig.clocks`, `ConnectDeadline.clocks`); the default holds the system's, so users write nothing. A simulation holds its own (`:testkit`'s `TestCoroutineScheduler.virtualClocks()`), which is how a read deadline under `runTest` passes exactly when the test's time does. `SystemClocks.kt` and the raw platform readings (`MonotonicNanos*`, `ChannelLoopSeam*`, the Apple OS timer thread) are the only files that name the system's clocks; `scripts/CoreDefaultsCheck.java` rule T fails the build otherwise.

### Source Set Hierarchy

```
commonMain
├── commonJvmMain (custom - shared JVM code)
│   ├── jvmMain
│   └── androidMain
├── jsMain
└── [apple targets] ← each includes src/appleNativeImpl/kotlin via srcDir
```

The `commonJvmMain`/`commonJvmTest` source sets are manually created (not part of the default hierarchy template) to share the `SocketChannel` code between JVM and Android.

### Apple/C Interop

Apple targets use C helper functions in `tcp/src/nativeInterop/cinterop/nw_helpers.h` that bridge Network.framework's Objective-C/dispatch APIs to K/N-safe types. The cinterop is configured per-target in `build.gradle.kts` via `configureNWHelpersCinterop()` in `tcp/build.gradle.kts` (the base's small DNS-SD resolver has its own cinterop, `NWResolve.def`).

### Android baseline profile

The profile is a build product, never a committed file (`**/src/androidMain/baselineProfiles/` is in `.gitignore`). CI generates it on a Gradle-managed emulator (`.github/workflows/baseline-profile.yaml`, `scripts/baseline-profile.sh`): the benchmark app's workload (TCP, QUIC, file calls, HTTPS over HTTP/1.1, HTTP/2 and HTTP/3 with a small JSON-like body each way, every step checked) is recorded and split per module by `distributeBaselineProfile`. The modules that carry a profile are listed in one place, `benchmarks/android-app/baseline-profile-modules.txt`. The AARs are built as usual, and `scripts/BaselineProfileApply.java` puts each profile in its AAR (only `baseline-prof.txt` is new; module metadata hashes follow) so the emulator is never on the critical path. `scripts/BaselineProfileClassesCheck.java` fails a staged or published AAR whose profile is missing, empty, or names a class the AAR does not hold. A release (`alpha.yaml`, `merged.yaml`) with an emulator that does not come up is red; a full CI run only warns. A local build has no profile and says so in one line; `-PbaselineProfileBundle=<dir>` builds AARs with one (`./gradlew :benchmark-android-app:distributeBaselineProfile` writes `build/baseline-profile/bundle`). `FirstRequestBenchmark` (with and without the profile) stays a manual measurement.

### TLS/SSL

- JVM: `JvmTlsHandler` runs the `SSLEngine` over the connection's non-blocking `SocketChannel`
- Apple: TCP TLS handled natively by Network.framework (`NWProtocolTLS`). QUIC's TLS 1.3 is quiche/BoringSSL, not Network.framework.
- Enabled with the `tls = TlsConfig...` argument of `connectTcp()`; a server's is `tls = TlsServerConfig...` of `bindTcp()`

## Testing

Tests in `src/commonTest/` run on all platforms. They use real network connections (echo servers via `bindTcp()`). Platform-specific test helpers use `expect`/`actual` in test source sets.

### Leak kit

`jvmTest` of the root, `:tcp`, `:udp`, `:quic-quiche`, `:http` and `:http3` runs with a tracked buffer factory per test config (`test-shared/leak-kit`): each test's buffers must be back when it ends. It is on whenever `CI=true` (GitHub sets it) and off locally unless `-PleakKit`; `-PleakKit=false` turns it off anywhere. One place decides, `leakKitOn` in the root `build.gradle.kts`, which also leaves it off for the measured and instrumented runs (`runMeasureTests`, `quicMallocCheck`, the pool-out tap, fuzz). `:quic-quiche`'s `jvmSimTest`, `jvmDiagTest` and `handshakeSweepTest` run it too, each with a verdict of its own (`leakKitTasks`); allocation, timing, release-measurement and Lincheck tasks never do. A LEAK (the connection ended), a HELD (it never ended or its end is not observable) or an UNSEEN (the shared pool lost runs that no tracked factory and no named reserve holds) fails the module's `leakKitVerdict` task, naming the test and, for the first two, the connection, the take site and the age; LATE, KEPT and LOOP are reported only. What a library keeps on purpose is named in `LeakKitHooks.keptOnPurpose`. Per-process reports are written as the tests run to `<module>/build/jvm-logs/leakkit/<task>/report-<pid>.txt` (bounded) and merged into `report.txt`; earlier runs of the task are kept in `earlier/<n>`. The kit's connections use the tracked factory, so QUIC takes its own-slot idle read buffer and not the process bank: each OS keeps one QUIC lane without the kit (`-PleakKit=false`).

Key test files: `SimpleSocketTests`, `DataIntegrityTests`, `ErrorHandlingTests`, `ResourceCleanupTests`, `TlsErrorTests`.

## CI/CD

- PR validation: `review.yaml` runs `./gradlew check` on Ubuntu (JVM/JS/Android) and macOS (Apple)
- Release: `merged.yaml` publishes to Maven Central on merge to main; version bumps controlled by PR labels (`major`, `minor`, or patch by default); labels on dependabot PRs are ignored for the bump, because dependabot stamps its own `major`/`minor`/`patch` labels
