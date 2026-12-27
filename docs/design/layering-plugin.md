# Layering convention plugin (`com.ditchoom.conventions`)

Step E1 of the alpha10 plan (decisions D14/D15, conflict C8). The plugin is an included build at
`build-logic/conventions`, wired in `settings.gradle.kts` (`pluginManagement { includeBuild(...) }`). It is not published
and every module but `:socket-bom` applies it (step E2, below). Its own tests run with `./gradlew -p build-logic/conventions test`.

## What it does

Each module declares one group, and the same-group peers it may use, in its own build file:

```kotlin
import com.ditchoom.conventions.LayerGroup

plugins { id("com.ditchoom.conventions") }

layer(LayerGroup.Engines) {
    mayUse(":io-loop")                       // a same-group project
    mayUsePublished("com.ditchoom:peer")     // a same-group published artifact (modules in other repos)
}
```

Groups, lowest first (`LayerGroup`, an enum in the plugin): Vocabulary, Contracts, Engines, TransportAddOns, Protocols,
ClientsAndAdapters, Support. Support (owner decision O5) holds test kits, benchmarks, tools and code generators: it may use any
lower group, no MAIN dependency of the six groups below may point at it, tests are exempt, and a published kit is still Support.

The check runs in `gradle.projectsEvaluated`, so it runs on every build, `help` included. It reads the declared
dependencies of the main dependency buckets (api, implementation, compileOnly, runtimeOnly of every source set; test,
benchmark, ksp and kapt buckets are skipped) of every module that applies the plugin, and fails with one message listing
every violation:

- a dependency on a higher group: names both modules and both groups ("upward dependency");
- a dependency on a same-group peer that is not in `mayUse` ("undeclared peer", with the line to add);
- a dependency on a module that has no `layer { }`;
- a published `com.ditchoom:*` dependency is judged the same way, from the table in the root build file
  (`publishedLayers { place("com.ditchoom:buffer", LayerGroup.Vocabulary) }`); a `com.ditchoom` coordinate missing from the table
  fails unless `unplaced = UnplacedPublished.Ignore`; other groups are never checked;
- a `mayUse` that names a module in another group, or none.

`mayUse` is one-directional. Nothing else is stated: downward edges need no entry.

One group per module is a compile error, not a run-time check: the group is the call's single argument, so
`layer(LayerGroup.Engines, LayerGroup.Protocols) { }` does not compile. (The owner's sample was `layer { group = Engines }`;
an assignable property cannot make a second assignment a compile error, so the group moved into the call. A second
`layer(...)` call in one build file cannot be a compile error and fails at once with "exactly one group".)

### Split packages

`checkSplitPackages` (root project, wired into `check`) fails when a main package is declared by two modules that apply the
plugin, naming the package and the modules. Main = every `src/<set>/kotlin|java` whose set name has no "test" in it and is
not one of the support sets `commonTestSupport`, `loopbackShared`, `seamFakes`, `image` (the same rule as
`scripts/reorg/align-modules.py --check`). `layer(...) { sharesMainPackages("reason") }` exempts a module (today's `SHARED`
set, `quic-quiche-sim`); the reason is required. It replaced `align-modules.py --check` (retired in E2), and CoreDefaultsCheck's `package` rule no longer
checks the two-module split (its `.internal`/`.core` public-declaration half stays).

### `verifyRuntimeGraph`, generalized

Registered per module that has `maven-publish` and a `layer` block, unless a task of that name already exists.
`gradle/runtime-graph.gradle.kts` and the local checks of `:address` and `:outcome` were deleted in E2. Everything the script and `:outcome` check today is kept:

| Today | In the plugin |
|---|---|
| `runtime-graph.txt` compare per consumable runtime/api element, `-PupdateRuntimeGraph` | `RuntimeGraphPolicy.Recorded` (default), same lines, same update behaviour |
| `monitorFree` set (`:`, `:tcp`, `:udp`, `:io`, `:io-loop` never depend on `network-monitor`/`transport-network`) | `layer(..) { runtimeNeverDependsOn(":network-monitor"); runtimeNeverDependsOn(":transport-network") }` |
| `reachesNoTcp` set (`:udp`, `:quic`, `:quic-quiche` never reach `:tcp`) | `layer(..) { runtimeNeverReaches(":tcp") }` |
| `:outcome`: nothing beyond kotlin-stdlib in any main graph | `layer(..) { runtimeGraph(RuntimeGraphPolicy.KotlinStdlibOnly) }` |
| BOM skipped | skipped (`java-platform`) |

Tests (TestKit, 19, all in `ConventionsPluginTest`): downward passes; upward fails naming both modules and groups;
undeclared peer fails; declared peer passes; `mayUse` is not symmetric; `mayUse` into another group fails; no layer block fails;
dependency on a layer-less module fails; test dependency is not an edge; two groups does not compile; second `layer` call fails;
published lower/higher/undeclared-peer/declared-peer/unplaced; split package fails; distinct packages, test sets and an
exempt module pass; recorded runtime graph compare and update; runtime edge and path rules.

## Proposed group for every module

Read from the declared main dependency buckets of the real build on `a10/assemble` (`eec09755f`), 205 declarations,
187 distinct module-to-module edges. "Clear" means the dependency graph and the module's own build file agree.

| Module | Proposed group | Note |
|---|---|---|
| `:address` | Vocabulary | clear |
| `:outcome` | Vocabulary | clear; `runtimeGraph(KotlinStdlibOnly)` |
| `:file-path` | Vocabulary | `mayUse(":outcome")` |
| `:sans-io` | Vocabulary | needs `mayUse(":outcome")` (+ `mayUsePublished` buffer, buffer-pool) |
| `:io` | Contracts | clear (depends on sans-io, outcome, address: all lower) |
| `:` (root, the transport contract) | Contracts | `mayUse(":io", ":sans-io-call")` |
| `:sans-io-call` | Contracts | clear |
| `:network-monitor` | Contracts | D12 open; see violations |
| `:trace` | Contracts | `mayUse(":")` |
| `:transport-network` | Contracts (alternative: TransportAddOns) | D12 open; see violations |
| `:quic` | Contracts | `mayUse(":", ":trace", ":transport-network")` |
| `:io-loop` | Engines | clear |
| `:tcp` | Engines | `mayUse(":io-loop", ":tcp-natives")` |
| `:udp` | Engines | `mayUse(":io-loop", ":udp-natives")` |
| `:file` | Engines | only `api(:io, :file-path)`; owner asked why file is not with tcp/udp, this puts it with them |
| `:quic-quiche` | Engines | `mayUse(":io-loop", ":udp", ":udp-natives")` |
| `:tcp-natives`, `:udp-natives` and their hosts, `:quic-quiche-natives:*` | Engines | see unplaced list; edges below |
| `:quic-trace-tools` | TransportAddOns | tool over trace + quic; recommend (see unplaced) |
| `:http-core` | Protocols | clear |
| `:http1`, `:http2`, `:http3` | Protocols | each `mayUse(":http-core")` |
| `:webtransport` | Protocols | `mayUse(":http-core", ":http3")` |
| `:http` | ClientsAndAdapters | clear (its main deps are http1, sans-io-call; http2 and tcp are implementation) |
| `:http-json` | ClientsAndAdapters | `mayUse(":http")` |
| `:http-quic` | ClientsAndAdapters | `mayUse(":http")`; `:http3` is a lower group, so it needs none |
| `:http-ksp`, `:api-ksp` | Support | build-time generators, no main edges; `:http-ksp` declares `mayUse(":api-ksp")` |

TransportAddOns holds only `quic-trace-tools` under this proposal; Protocols and Clients are the only places where the
planned MQTT, WebSocket and WebRTC modules land, so the group is the right size for later.

### Every `mayUse` edge the current graph needs (transport-network in Contracts)

- `:` -> `:io`, `:sans-io-call`
- `:sans-io` -> `:outcome`, published `com.ditchoom:buffer`, `com.ditchoom:buffer-pool`
- `:trace` -> `:`
- `:transport-network` -> `:`, `:network-monitor`, `:trace`
- `:quic` -> `:`, `:trace`, `:transport-network`
- `:tcp` -> `:io-loop`, `:tcp-natives`
- `:udp` -> `:io-loop`, `:udp-natives`
- `:quic-quiche` -> `:io-loop`, `:udp`, `:udp-natives`
- `:tcp-natives:all` -> four hosts; `:udp-natives:all` -> four hosts; `:quic-quiche-natives:all` -> its five hosts;
  each `:quic-quiche-natives:<host>` -> `:udp-natives:<host>` (hosts are Engines peers)
- `:http1`, `:http2`, `:http3`, `:webtransport` -> `:http-core`; `:webtransport` -> `:http3`
- `:http-json` -> `:http`

About 45 edges in all, 17 of them natives host edges. The published buffer family has no group below Vocabulary, so every
module in Vocabulary that uses buffer needs `mayUsePublished` for each buffer artifact it names (only `:sans-io` today);
a group under Vocabulary, or treating the buffer family as outside the order, is an owner question (see below).

## Layering violations under the proposed groups

Exactly two edges fail, both the same question (D12, where `transport-network` lives). If `transport-network` is in
TransportAddOns:

| Edge | Evidence |
|---|---|
| `:quic` (Contracts) -> `:transport-network` (TransportAddOns) | `quic/build.gradle.kts:92` `api(project(":transport-network"))`; comment at 91: `MigrationPolicy`, `QuicOptions` and `NetworkAtClose` carry `NetworkMonitor`, `NetworkState`, `NetworkId` |
| `:quic-quiche` (Engines) -> `:transport-network` (TransportAddOns) | `quic-quiche/build.gradle.kts:12461` `api(...)`, `:12082` implementation (`jvmJava21`); source `quic-quiche/src/quicheMain/kotlin/com/ditchoom/quic/quiche/trace/QuicTraceRecorder.kt` |

Both go away if `transport-network` is Contracts (it depends only on `:`, `:network-monitor`, `:trace`, all Contracts, with
`transport-network/build.gradle.kts:83-86`), at the price of `quic` naming it as a peer. That is the proposed table. The
alternative keeps it an add-on and needs `quic` to stop exposing it in its API (a design change, not a build edit).

No other upward or cross-group edge exists in the main buckets. In particular nothing in the ordered groups depends on a test
kit, benchmark or tool. The existing `monitorFree` rule is consistent: `:`, `:tcp`, `:udp`, `:io`, `:io-loop` have no edge to
`network-monitor` or `transport-network`.

## Modules with no clear group (owner question O5): recommendations, nothing decided

| Module(s) | Why unclear | Main edges (evidence) | Recommendation |
|---|---|---|---|
| Test kits: `:testkit`, `:testsuite`, `:sans-io-testkit`, `:io-testkit`, `:io-loop-testkit`, `:quic-quiche-testfixture` | They are libraries with `api` deps across layers: `:testkit` -> `:`, `:tcp`, `:udp`, `:network-monitor`, `:transport-network`, `:trace`, `:io-testkit`, `:sans-io-testkit`; `:io-testkit` -> `:file` (Engines) would be upward from Contracts; `:testsuite` -> `:quic-quiche`, `:http3`, `:webtransport` | as listed | A seventh group above ClientsAndAdapters (call it Support): may depend on anything below, nothing in the ordered groups may depend on it. Kits in Support need `mayUse` for each other (`:testkit` -> `:io-testkit`, `:sans-io-testkit`; `:testsuite` -> `:testkit`; `:quic-quiche-testfixture` -> `:testkit`). The alternative (kit sits with the layer it tests) fails for `:io-testkit`, `:testkit`, `:testsuite`. |
| Benchmarks: `:benchmark-jvm`, `-soak`, `-native`, `-android`, `-android-app`, `-baselineprofile` | consumers of everything; never published | `:benchmark-jvm` -> `:tcp`, `:quic-quiche`, `:http3`, `:http`, `:sans-io`, `:sans-io-call` | Support |
| Tools: `:hprof-suspended`, `:docs-samples`, `:ios-probe`, `:quic-quiche-diag`, `:quic-quiche-sim` | consume or simulate; `-sim` shares main packages with `quic-quiche` | `:docs-samples` -> 24 modules; `:ios-probe` -> `:quic-quiche`, `:testkit` | Support; `:quic-quiche-sim` uses `sharesMainPackages("simulates quic-quiche")`; `:quic-quiche-diag` has no project edges and can go in Support too |
| `:quic-trace-tools` | A published-or-not tool over trace + quic | `api(:trace)`, `api(:quic)` | TransportAddOns (above), or Support if it is never a library |
| `:http-ksp`, `:api-ksp` | KSP code generators: build-time, no main edges (tests use `:http`, `:http-json`); `:http-ksp` builds on the shared `:api-ksp` | none | Support (as built) |
| Natives: `:tcp-natives`, `:udp-natives` + hosts, `:quic-quiche-natives` + hosts | artifact-only projects; hosts chain `all` -> hosts and quic hosts -> udp hosts | see edges above | Same group as the engine that owns them (Engines). The alternative is exempting host projects from the check, which leaves 17 `mayUse` lines unwritten |
| `:socket-bom` | a `java-platform`: it constrains versions of every module, so it "depends" on all groups | none (constraints, not declared project dependencies) | Do not apply the plugin; no module depends on it, so the check never reaches it |
| Published buffer family (`com.ditchoom:buffer`, `-codec`, `-text`, `-pool`, ...) | Not ours; sits under everything. `:sans-io` (Vocabulary) uses buffer and buffer-pool | 32 declarations across 8 artifacts in the dump | Place all in Vocabulary (cost: `mayUsePublished` edges for Vocabulary modules), or add a group below Vocabulary |

Everything that is Support in this list needs that one group added to `LayerGroup` before E2; it is not in the enum yet.

## Not done here

- The plugin is not published (no publishing setup in `build-logic`); `:socket-bom` (a platform, no code) does not apply it.
- The kotlin plugin's `swiftPM...` bucket in the root project lists every project; the check skips it.
- Configuration cache is not enabled in this build; the split-package task takes its module list at configuration time and
  would need review if it is.
