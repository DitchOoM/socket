# scripts/reorg: the movers

Every 5.0 move is rows for these tools, so a move re-applies on a newer base instead of merging. The run order below is
the order of the commits that first applied each step; a later branch repeats it from a checkout of its own base.

## F1 (= QUIC S0): the byte layer moves from `transport` to `io`, `transport-loop` becomes `io-loop`

Tables: `io-renames.tsv` (rename-types.py), `io-packages.tsv` (move-packages.py step `io.1`),
`io-loop-packages.tsv` (step `io.2`). Driver: `io-layer.py`. Migration rows: `hop6.tsv` (applied with `migration-rows.py`).

Re-run recipe on a new base (a clean checkout; the ByteCount sweep and anything else that touched the same files come
first, because the movers read the tree they are run on):

```sh
python3 scripts/reorg/io-layer.py prep      # renames + InternalIoApi marker + the LinkFailures split; commit
python3 scripts/reorg/io-layer.py move      # 59 files into io/ (packages com.ditchoom.io, com.ditchoom.io.chunk); commit
python3 scripts/reorg/io-layer.py loop      # transport-loop -> io-loop, InternalSocketLoopApi -> InternalIoApi; commit
# hand edits (each its own commit): settings include(":io"), io/build.gradle.kts + gradle.properties + manifest,
# `api(project(":io"))` in the root and io-loop build files, `com.ditchoom.io.InternalIoApi` opt-in in tcp, quic,
# testsuite (and the root's compilerOptions), CI task lists, the io lincheckTest/jvmAllocationC1Test registrations.
# Then close the seams the move cut, from the compiler's own errors, until none are left:
#   ./gradlew --continue :io:compileKotlinJvm :compileKotlinJvm ... 2> LOG
#   python3 scripts/reorg/io-optin.py LOG        # a file that now needs the InternalIoApi opt-in
#   python3 scripts/reorg/io-open-seams.py LOG   # an `internal` of io that the stream engines left in transport name
./gradlew ktlintFormat                          # import order; commit
python3 scripts/reorg/migration-rows.py scripts/reorg/hop6.tsv   # the migration map's rows; commit
```

`hop6.tsv` is checked in and re-applies as it is: it names the pre-F1 names (PumpLink, pumpSession, LinkReads...), which a
newer base still carries. Do not regenerate it with `move-packages.py --public io.1/io.2` after `prep`: the renames have
run by then and the rows would name the new types as their own old names. (To regenerate, run `--public` on the base
before `prep`, with `PACKAGES_TSV` set to `io-packages.tsv` / `io-loop-packages.tsv`, and add the rename rows.)

Gaps found re-running on integrate/5.0-alpha06 (a6/io-layer-2), all in the hand commits, not the movers (`prep`, `move`
and `loop` re-ran to byte-identical results: same files, same insertions and deletions as the first run):

- The ByteCount sweep touched the import blocks and `Staging.take` that the hand commits also edit: cherry-picking them
  conflicts in four files (QuicLoopback in benchmarks/jvm and benchmarks/native, HeldFrames, FakeClientSocket, Staging).
  Keep both imports; `Staging.take` is `pool.acquireRaw(poolFriendlySize(size).bytes)`.
- io's own `TestBytes.bytesOf` allocates `text.length.bytes` now (`allocate` takes a ByteCount).
- `migration-rows.py` is not idempotent (running it twice appends the rows again), and two `artifact` rows of
  `docs/migration/5.0-reorg.tsv` are edited by hand after it (`socket-network` names that the byte layer is package
  com.ditchoom.io of com.ditchoom:io; `socket-loop` is `io-loop`). Cherry-pick the docs commit instead of re-running it.
- The ABI dumps: `./gradlew updateKotlinAbi verifyRuntimeGraph -PupdateRuntimeGraph` (the runtime graph is rewritten by
  `verifyRuntimeGraph`, not by `updateKotlinAbi`), once on the Mac and once on alien (`PREPUSH_HOST=alien
  scripts/alien-run.sh HEAD -- <the same tasks>`; the box's worktree is `~/prepush/run/<sha>`, copy its modified
  `*/api/linux` and `runtime-graph.txt` files back with `git status --short | xargs tar cf -`).
- `./gradlew ktlintFormat` can do nothing and say success: the format tasks have no outputs, so a build-cache hit
  restores nothing. After the movers run it with `--no-build-cache --rerun-tasks`, then confirm with `ktlintCheck`.
- Compile every source set before the ABI step, not just jvm/js/native: android unit and instrumented, the benchmarks
  (`:benchmark-jvm:testClasses`, `:benchmark-native:assemble`, `:benchmark-android*`), http2 `compileBenchmarkKotlinJvm`,
  `compileJava21KotlinJvm`, `:ios-probe:compileKotlinIosArm64`, `:quic-trace-tools:compileTestKotlin`, tvos, watchos, wasmJs,
  and linux x64 and arm64 on alien. Re-run on alpha06 after the compile-leftovers merge: all of them build.
- Red at the base and unchanged by the move: `compileDebugAndroidTestKotlinAndroid` of tcp and quic-quiche and
  `:benchmark-android-app:compileDebugKotlin` (ByteCount call sites the sweep left in androidInstrumentedTest and the app).

What stays in `transport`, and why: `MemoryLink`, `ByteStreamSugar`, `ReadBufferSource`, `SocketReads`/`SocketSends` and `asFailure`
name `SocketException`, `TransportConfig` or the observer, and `io` may not name `transport`. `ChunkedReads`, `ChunkedSends`,
`ThrownFailures` and `WriteRoute` were cut free of those by hooks (`failureOf`, `counted`) and moved by `chunked-io.py` (F3b), so the
files and the memory streams run the same engines as the sockets.
`DescriptorLimit`'s platform actuals moved with `DescriptorExhaustion` (the posix one through `src/posixNativeImpl` of `io`).

## The older steps

`packages.tsv` / `packages-5.0.tsv` (5.0 rename, `rename5.py`), `quic-split.tsv` (`split-quic.py`), `tcp-contract-packages.tsv`,
`quic-cut-packages.tsv`, `trace-model-packages.tsv` (`trace-model.py`), `quic-renames.tsv` (`rename-types.py`),
`align-modules.py` (moves a package's files to the module that owns it; the "no package in two modules" check is the layering plugin's `checkSplitPackages`). `hop2/3/5.tsv` are the migration
hops of those steps.

## S2 of the QUIC sans-io design: the test safety net

`quic-shared-tests.py` + `quic-shared-tests.tsv` move the virtual-time and pure-unit QUIC tests (and the helpers they
stand on) from `quic-quiche/src/jvmTest` to `coreTest`, which the JVM, macOS, iOS simulator and Linux test compilations
compile and the Android staging task (`stageCoreAndroidTests`) copies whole. Run from a clean checkout:

```sh
python3 scripts/reorg/quic-shared-tests.py   # git mv each row; drops moved names from the Android staging list
```

Then the hand fixes, in this order (each is a commit): `java.*` stand-ins in `core/testing/SharedTestSupport.kt`
(`pathKeyOf`, `ByteSink`, `SyncList`, `OrderedQueue`); platform calls as `CorePlatform.{jvm,native}.kt` functions
(`testPinHandle`, `testBindFailure`, `testIoFailure`); `BufferFactory.network()` for payloads (Linux refuses heap memory
in a QUIC write); the `replay` package staged for Android. What stays in jvmTest and why is in the S2 commit message.

## One UDP engine, S1: the generic markers, counters and pools move from `quic-quiche` to `io-loop`

Table: `engine-support-packages.tsv` (move-packages.py step `es.1`, read with `PACKAGES_TSV`). The mover changes the packages
(`core.observe.{Counter,Ownership}` to `com.ditchoom.io.loop`, `core.pool` to `com.ditchoom.io.loop.pool`) and every import, inside
`quic-quiche`; the files then change module by hand:

```sh
PACKAGES_TSV=scripts/reorg/engine-support-packages.tsv python3 scripts/reorg/move-packages.py es.1
# git mv quicheMain/.../io/loop/{pool/*,Counter.kt} -> io-loop/src/commonMain/kotlin/com/ditchoom/io/loop/
# git mv jvmTest/.../pool/*LincheckTest.kt -> io-loop/src/jvmTest, quicheTest/.../pool/*Tests.kt -> io-loop/src/commonTest
# merge Ownership.kt into io-loop's own (LoopOnly, Queue and Link were declared in both), make every moved declaration
# public and @InternalIoApi, then ktlintFormat (import order) and the ABI dumps of :io-loop.
```

`LoopOnly`, `Queue` and `Link` existed twice (internal in each module); the io-loop copies are the ones kept. The QUIC-named
observe types (the counts, flight ring, op trails, trace sections) stay in `quic-quiche`.

## One UDP engine, S3: libditchoom_qnet and its bindings move from `quic-quiche` to the new `:udp-natives`

Table: `udp-natives-names.tsv` (the record of the renames; applied by hand). The C sources (`git mv quic-quiche/src/qnet
udp-natives/src/qnet`) and the host and Android build tasks move with the library; the JNI and FFM bindings become
`com.ditchoom.udp.natives.JniQnet` and `FfmQnet` (JNI natives bound by `RegisterNatives` in `JNI_OnLoad`, every FFM export
looked up at load), loaded by `QnetLibrary`, which answers a typed `QnetLoadRefusal`. `quic-quiche`'s `JniNetShim` and
`FfmNetShim` stay as the `NetShim` adapters over them. The Kotlin/Native `QNet` cinterop stays in `quic-quiche` and
compiles `../udp-natives/src/qnet`. The host artifacts are `udp-natives-<host>`; each `quic-quiche-natives-<host>` brings its own.

## A release's public API with no migration row

`api-gaps.py [--members] [--tag v5.0.0-alpha05]` compares the checked-in ABI dumps (JVM, Android, klib) at a tag with the working
tree and lists every public type that is gone and has no row in `docs/migration/5.0-reorg.tsv` (a row of the type, or of an enclosing
type whose successor really exists; a leaf named by a `report` row; or a name in `docs/migration/*.md` written as `Outer.Inner`).
`--members` adds the functions and properties of types that are still there. It needs git only, and exits 1 when it lists something;
`.github/scripts/tests/migrate-consumer.test.sh` runs it. A new gap gets a row in the map: a rename of the package only
(`type old new`, the script rewrites it), a changed shape (`type` or `report` row whose text says what to use now), or
`internal` / `(deleted: why)`.

## Moving a consumer to alpha21's signatures

`migrate-alpha21.py [--dry-run] [--enable A2,A3,C5 | --enable all] [--disable A1] [--skip PATH]... [--list] DIR` rewrites the Kotlin
files of DIR, and the fenced `kotlin` blocks of its Markdown and KDoc (a fence with `skip=` is not touched), one named rewrite at a
time. Only A1 (`Outcome<X>` becomes `Outcome<X, Failure>`, with the import) is on by itself; it changes no meaning. The others
(A2 to A5 TLS second and said, A6 and A7 trust names, A8 `Http2Security`, A10 `accept(Deadline.UntilClosed)`, A11
`close(within = x)`, A12 `withReplay`, A13 `QuicListener<QuicConnection>`, A14 one `HttpServerOptions` for every HTTP version, B5 the stream in place of its `Arrival`, B6 and B7
`Outcome<S, StreamNotOpened>` in place of `StreamOpen<S>`, B12 a suspending `QuicSessionCache`) belong to later steps of the alpha21 plan and are switched on by name. Each reads a masked view of the
text, so a string, the prose of a comment and a foreign type are left alone, and a second run changes nothing. The reports (`S1`, `S2`,
`A9`, `C1` to `C9`) print `file:line: by hand: why` and edit nothing; the exit status is 1 when there are any. A step's change is a commit
of its own: on a conflict throw it away and run the script again. Tests: `.github/scripts/tests/migrate-alpha21.test.sh`, one fixture
(`before`, `after`, `args`, `report.txt`) for each rewrite, with the cases it must leave untouched. Run `ktlintFormat` after it.
