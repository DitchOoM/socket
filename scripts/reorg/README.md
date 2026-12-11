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
python3 scripts/reorg/move-packages.py --public io.1    # rows for the migration map: run on the tree BEFORE `move`
python3 scripts/reorg/migration-rows.py scripts/reorg/hop6.tsv
```

What stays in `transport`, and why: `ChunkedReads`, `ChunkedSends`, `MemoryLink`, `ByteStreamSugar`, `ReadBufferSource`, `io/WriteRoute`
and `asFailure` name `SocketException`, `TransportConfig` or the observer, and `io` may not name `transport`. Cutting those
couplings is design work, not a move; they are the follow-up of F1 (the doc's 2.5 list assumed they could move).
`DescriptorLimit`'s platform actuals moved with `DescriptorExhaustion` (the posix one through `src/posixNativeImpl` of `io`).

## The older steps

`packages.tsv` / `packages-5.0.tsv` (5.0 rename, `rename5.py`), `quic-split.tsv` (`split-quic.py`), `tcp-contract-packages.tsv`,
`quic-cut-packages.tsv`, `trace-model-packages.tsv` (`trace-model.py`), `quic-renames.tsv` (`rename-types.py`),
`align-modules.py` (one module per package; `--check` lists the packages two modules share). `hop2/3/5.tsv` are the migration
hops of those steps.
