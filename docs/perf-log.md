# Performance log

What was tried for speed and memory, what it measured, and what became of it, newest first. Rejected ideas stay, so nobody repeats them.

**How to add to it.** A commit that changes speed or memory carries its numbers in its message, and one entry here:

    Perf: <case> <old> -> <new> (<change>), <case> ...; <clear | within noise>
    Rig: <machine class, JDK, loopback or network, rounds>; base <sha>, new <sha>

A change is *clear* when the old and new rounds' ranges don't overlap; otherwise it is *noise*. Negative results are entries too.
Say what was not measured. No host names, addresses or serial numbers.

**Native benchmark (Kotlin/Native).** `benchmarks/native` (`:benchmark-native`) is a release executable, `knbench.kexe`, per native target
(macosArm64, linuxX64), with the shapes of `benchmarks/jvm` written once in common code: QUIC long-lived stream round trip (64 B, 1 KiB),
stream per request, bulk (16 MiB a stream) and TCP round trip (64 B) and burst (16 writers x 64 messages of 16 B). It is a plain executable,
not kotlinx-benchmark: that has no percentile mode and no suspending lifecycle, and the numbers here are p50/p99 of single suspending ops.
A process runs one benchmark: 3 s warm-up, then 5 iterations of 1 s; each op is timed on its own (mean, p50, p99), the throughput ones report
units a second; then an allocation pass counts the objects allocated per op by every thread of the process, from the collector's own account of
two collections with the collector held off between them (exact, the way quic's allocation gates count; K/N has no byte counter, whole pages
only), and the number of collections during the timed iterations. Output is one `KNB-JSON {...}` line. The whole loop runs in one `runBlocking`
(the JVM benchmarks use one `runBlocking` an op), the server on `Dispatchers.Default`. Debug binaries are refused: only release links.

    # build one commit's binary with the harness dropped in and left uncommitted on that commit (a worktree of <ref> under <out>)
    scripts/native-bench/build.sh macosArm64 <ref> <label> <out dir>
    KNB_LINUX_HOST=<ssh alias> scripts/native-bench/build.sh linuxX64 <ref> <label> <out dir>   # through scripts/alien-run.sh
    # interleaved rounds: one process a benchmark a side, the sides alternating who goes first every round, load recorded
    scripts/native-bench/ab.sh --a <old.kexe> --b <new.kexe> --out <dir> --rounds 8 [--host <ssh alias> --cpuset 4-11] [--bench quicBulk,...]

`ab.sh` writes `<dir>/runs.jsonl` (raw) and `<dir>/summary.md` (`summary.py`): per benchmark and metric each side's median over the rounds
and its min-max, and the verdict by the range rule below. Run it with nothing else of yours building (Gradle on the same host moves the
numbers); other agents' load is recorded, not waited out. A hand run: `knbench.kexe --list`, `--bench <names|all> --cert-dir quic/testcerts`.
Verdict rule: a REGRESSION only when the new side's median lies outside the old side's min-max in the worse direction (an improvement the
mirror); object counts under 1% apart are neutral, collection counts are information. Do not trust a K/N number from a debug binary or from one
round (the timings here are `TimeSource.Monotonic` around each op).

Unless an entry says otherwise: Apple silicon desktop Mac, loopback, JDK 25, one QUIC connection, client and server in separate
processes, rounds interleaved. "1000 streams" is 64-byte messages echoed on 1000 streams; "bulk 64" is 64 streams sending at once.



## 2027-01-01, alpha23: TcpConnection as a class over engine parts, live heap per idle connection (JVM, Linux, CI)

Measured by `:tcp:retainedMemoryTest` in CI run 53239624680. The gates move by it and nothing is hunted here: memory per connection is worked on as a whole in the beta.

| connection | when the gate was last set, bytes | now, bytes | change | gate |
|---|---|---|---|---|
| tcp-client-idle | 3,693 | 3,827 | +134 | 3,890 |
| tcp-client-parked-read | 4,408 | 4,533 | +125 | 4,600 |
| tcp-server-parked-read | 5,030 | 5,204 | +174 | 5,270 |
| tcp-server-no-read | 4,452 | 4,629 | +177 | 4,700 |
| tcp-server-receiving | 6,034 | 6,204 | +170 | 6,270 |
| tls-client-idle | 9,028 | 9,164 | +136 | 9,230 |
| tls-client-parked-read | 9,880 | 10,015 | +135 | 10,080 |
| tls-server-no-read | 10,264 | 10,436 | +172 | 10,500 |
| tls-server-parked-read | 10,816 | 10,985 | +169 | 11,050 |
| session-client-idle | 9,187 | 9,313 | +126 | 9,380 |
| session-tls-client-idle | 15,766 | 15,892 | +126 | 15,960 |

## 2027-01-01 alpha21 -> alpha22: one comparison before the release (v5.0.0-alpha21 -> eb1c6e3927)

Rig: x64 Linux (8 pinned cores, JDK 25, FFM, native transports), interleaved fresh JVMs (old, new, old again), a difference counted only when the paired 95 % interval of
new/old excluded 1 and old/old-again stayed inside it. 12 rounds over 127.0.0.1 (incl. JMH TCP/QUIC benchmarks), 10 over ::1 (2-3x faster there), then 16 more QUIC rounds
and 12 more HTTP bulk rounds over ::1 for the two rows that first looked slower. New rows this time: HTTP/1.1, HTTP/2 and HTTP/3 small POSTs whose body is written in two pieces (128 B), TCP handshake
plus close, QUIC handshake plus close (4 at once).

Result: no slowdown outside the noise. TCP and TLS round trips (64 B, 1 KiB, 8 connections at once), bulk 64 MiB and handshakes; QUIC handshakes, 64 MiB up and down, 64 KiB `write { }` on a full queue;
HTTP/1.1, HTTP/2, HTTP/3 GET at 1 and 32 in flight, the two-piece POST, 64 MiB up and down; JMH TCP round trip, TCP burst, QUIC long-lived stream, stream per request, QUIC bulk: all within +-3 % with the interval
containing 1 (the rate rows' intervals are 1-4 % wide at 32 in flight, 5-10 % at one call at a time). The per-loop recorder shows nowhere: TCP 64 B round trip 156.1 -> 163.4 us p50 over 127.0.0.1 (ratio 1.001, interval 0.95-1.04),
56.5 -> 60.9 us over ::1 (1.001, 0.98-1.01); CPU a round trip equal. Allocation a request or an operation equal within 0.3 % everywhere (TLS handshake +0.2 %, 1.000-1.003, about 1 KB of 567 KB).
Faster, small: CPU a request -4.4 % for HTTP/1.1 GET at 32 in flight and -5.7 % for the HTTP/2 two-piece POST at 32 in flight (12 rounds, intervals 0.935-0.999 and 0.927-0.964, old/old-again inside).
Rows that first looked slower and did not hold: QUIC 64 MiB download over 127.0.0.1 -2.3 % (12 rounds, 0.943-0.992) -> +0.4 % with 16 more (0.994-1.015); HTTP/1.1 64 MiB upload over ::1 -1.6 %
(0.951-0.997) -> +2.0 % with 12 more (0.993-1.039). QUIC 64 MiB upload allocates +2.9 % (about 30 KB of 0.75 MB) over ::1 only (10 rounds, 1.022-1.039); over 127.0.0.1 equal (16 rounds, 0.81-1.17 wide). Not a speed change.
Not measured: UDP round trips (no script), Apple and Android, Windows, JFR CPU profiles of the loops, memory a connection, 1 MiB+ HTTP/2 bodies in two pieces, QUIC round trips over ::1 (the JMH ones ran over 127.0.0.1 only).

Rig: x64 Linux, JDK 25, loopback, rounds as above; base v5.0.0-alpha21 (88a9b37e0e), new eb1c6e3927

## 2026-12-31 alpha20 -> alpha21: one comparison before the release (a8139de16b -> 1f9c8ef90a)

Rig: x64 Linux (WSL box, 8 pinned cores, JDK 25, FFM, native transports), interleaved fresh JVMs (old, new, old again), a difference counted only when the paired 95 % interval of
new/old excluded 1 and old/old-again stayed inside it. 12 rounds over 127.0.0.1 (incl. JMH TCP/QUIC benchmarks) and 12 over ::1 (the box's real loopback, 3-4x faster); 20 more for HTTP.

Result: TCP and TLS round trips, bulk and handshakes, QUIC round trips and bulk (64 MiB up, down, and 64 KiB `write { }` on a stream whose queue stays full), HTTP/1.1 and HTTP/2
requests and 64 MiB up and down: no slowdown outside the noise. TCP and TLS 64 B / 1 KiB round trips over ::1 are 10-17 % faster (p50 60 -> 50 us), 8 connections at once 8 % faster.
Allocation a request or an operation: equal within 1 % (HTTP/3: +3.5 %, about 600 B a request).
HTTP/1.1 download of 64 MiB: -5.8 % over 127.0.0.1 (12 rounds, interval -8.6..-4.3 %), -2.2 % over ::1 (20 rounds, interval -4.7..-1.0 %); HTTP/2 and HTTP/3 downloads, and all uploads: equal.

Slower: HTTP/3 small requests. ::1, 20 rounds: one call at a time 5456 -> 3917 requests a second (-28 %, p50 148 -> 213 us), 32 at once 60.1k -> 53.2k (-12 %), CPU a request +45 % and +63 %.
Over 127.0.0.1 the wire is the limit: the same rate, CPU a request +70 % at 32 at once. Cause: `Http3ServerConnection` runs each request's handler through `HandlerRunner.onWorkers`
(`TransportConfig.workers`, Dispatchers.Default), one more thread hop a request than alpha20 (handler ran where the stream was accepted). With the workers set to Dispatchers.Unconfined the
numbers return (5149 and 59.3k a second, CPU 338 and 37.8 us, 8 rounds). HTTP/2 was unaffected (it hopped already).

## 2026-12-31 What waits of an unread HTTP/1.1 body is bounded at 1 MiB, and a large body is as fast as with 64 MiB

Perf (64 MiB bodies, one HTTP/1.1 connection, medians in MiB/s at a bound of 64 KiB / 256 KiB / 1 MiB / 64 MiB, two runs of 40 rounds): upload in pieces 798 / 781 / 801 / 780 and
495 / 495 / 488 / 489; upload in one `readAll` 792 / 799 / 761 / 774 and 479 / 470 / 463 / 490; download in pieces 1,382 / 1,413 / 1,505 / 1,493 and 1,020 / 1,026 / 954 / 1,036;
download in one `readAll` 1,380 / 1,420 / 1,268 / 1,393 and 935 / 986 / 939 / 958; within noise, the ranges overlap everywhere and the order of the bounds changes from run to run.

- With 10 ms each way (10 rounds): uploads 403 / 397 / 389 / 392 and 373 / 349 / 364 / 379, downloads 548 / 620 / 610 / 667 and 578 / 619 / 606 / 625; within noise. The delay was made by a relay on the host
  that itself takes up to 32 MiB, so this shows that a delay adds no pause of ours, and not how a small bound does on a long path of a real network.
- **What a server holds of a body nobody reads**, of 8 MiB sent: 320 KiB at a bound of 1 KiB, 384 KiB at 64 KiB, 640 KiB at 256 KiB, 1.4 MiB at 1 MiB. Reads are paused in whole read buffers, hence the floor.
- The bound was the server's `ServerLimits.unreadBody` and the client's `heldBytes` together. HTTP/2's and HTTP/3's windows are as before.

Rig: an arm64 Mac beside other builds (hence the spread and the slower second run), JDK 21, loopback, client and server in one process, the four bounds interleaved each round.

## 2026-12-29 A QUIC connection's counts are one array, and multipath costs nothing while it is off: 1.1 KB less for each idle connection (dba5a5db69 -> 50aab0cc70)

Perf (live bytes an idle connection keeps, JVM, `:quic-quiche:retainedMemoryTest`, slope from 1,000 to 10,000 connections), before multipath -> with it -> now: server idle
23,180 -> 23,204 -> 22,124; server without a stream 22,683 -> 22,707 -> 21,627; server, ended before it was accepted 16,637 -> 16,661 -> 15,581; client idle 29,318 -> 29,351 ->
28,270; client without a stream 25,401 -> 25,432 -> 24,351 (all clear). With multipath agreed: server 23,069, client 28,919 now.

- **What multipath had added with the option off**: 24 B on a server (two holders of parked counts 16 -> 24, `ServerPaths` 104 -> 112) and 32 B on a client (the same two holders,
  `ClientPaths` 48 -> 56, `PathState` 32 -> 40). One holder, and no fact held twice: a server has 8 B less than before multipath, a client as much as before.
- **What the counts were**: thirty objects with an atomic in each, 40 B and a reference a count; now thirty words in one array, 1,048 B less.
- Allocation an operation: the gates of `:quic-quiche` hold unchanged. Speed was not measured.

Rig: a 36-core arm64 Mac beside other builds, JDK 25, loopback. Not measured: x64 Linux, Kotlin/Native.

## 2026-12-28 Whose a connection's reads are is one word: 208 B less for each idle connection (c05dfae39d -> 4e88e6dd0a)

Perf (live bytes an idle connection keeps, JVM, `:tcp:retainedMemoryTest`, slope from 1,000 to 4,000 connections, arm64 Mac | x64 Linux): TCP client 3,901 -> 3,693 | 3,893 -> 3,685,
with a read parked 4,616 -> 4,408 | 4,609 -> 4,401; TCP server's 4,573 -> 4,372 | 4,562 -> 4,354, parked 5,138 -> 4,930 | 5,130 -> 4,922, receiving frames 6,148 -> 5,940 |
6,116 -> 5,931; TLS client 9,228 -> 9,020 | 9,234 -> 9,028, parked 10,098 -> 9,880 | 10,093 -> 9,878; TLS server's 10,363 -> 10,163 | 10,370 -> 10,162, parked 10,919 -> 10,694 |
10,927 -> 10,712; a session 9,394 -> 9,187 | 9,386 -> 9,179, over TLS 15,941 -> 15,732 | 15,971 -> 15,766 (all clear). A second run on the Mac repeats every row to 9 B.

- **What went**: a coroutine `Mutex` of 224 B (itself 56, its segment 40, the segment's array 80 and 16, two lambdas of 16) for a word of 16 B. A parked TLS read saves 8 B
  more, two fields less in its suspended frame.
- **What is left of the same kind**: a TLS connection has two more, the turn of its writes (`MessageTurn`) and the order of its record reads (`TurnsUntilRelease`), 448 B.
- Speed: no difference seen (within noise). 28 interleaved pairs of a 64 B round trip, p50 new/old 0.99, half of the pairs between 0.88 and 1.21, new lower in 15; the old code
  against itself 1.02 (0.62 to 1.82) in 20 of the rounds: the machine ran other builds, so under about 10 % is not seen. The turn alone, taken and given back with nobody beside it:
  6.0 ns the lock, 7.4 ns the word, once or twice a read.
- Allocation an operation: the gates of `:tcp` hold unchanged; the round trip's bytes are within noise.

Rig: a 36-core arm64 Mac beside other builds and an x64 Linux box, JDK 25, loopback. Not measured: native memory of a Linux binary, Android, speed on Linux.

## 2026-12-28: one owner of a TCP connection's queued replies (`receiveFrames`)

`ReplyTurns` decides with one word who may touch the replies: one compare-and-set for the first reply of a pass, one look at the word for each further one. The buffer a frame in
pieces is joined in doubles, or takes the declared length once that is near.

    Perf: 64 B echo, answer by `send`: p50 29.6 us -> 25.6, p99 112 -> 88, client CPU 19.6 -> 16.4 us/op; 64 B by `trySend`: p50 26.4 -> 26.3; 32 KiB: p50 65.7 -> 67.8, p99 197 -> 181; within noise
    Perf: copied for a 256 KiB frame in 1 KiB pieces: 33.9 MB -> at most 768 KiB; clear
    Rig: macOS arm64, JDK 25, loopback, 40,000 echoes a run, 6 interleaved rounds; the 32 KiB row's old side is the branch before this change

The steady path allocates nothing, as before (C1, C2 and narrow cache gates). Not measured: native Linux, Android, many connections at once.

## 2026-12-28: the library's own work leaves Dispatchers.Default (`ownWork`, a view of Dispatchers.IO as wide as the processors)

    Perf: TCP round trip 64 B p50 76.7 -> 75.7 us (ranges 36.8-112.7, 35.0-127.3), QUIC long-lived round trip 64 B p50 77.3 -> 95.6 us (44.3-178.2, 45.2-178.8; median of the paired ratios 1.005,
    slower in 13 of 24 rounds), HTTP/2 request p50 with 1 call at once 215 -> 230 us (163-265, 122-523), with 32 calls 2418 -> 2363 us, CPU a request with 32 calls 343 -> 314 us; within noise
    Rig: Apple silicon Mac Studio, JDK 25, loopback, 24 interleaved rounds (HTTP/2: 7), other builds running beside it; base ed93fbec7f, new fafdff82df

**Rejected:** the same view for the two coroutines of a lent socket: each wake made a `Worker` and a `TaskImpl` on the loop, 62 to 66 B an echo against the gate of 8. They run on `ownPumps`, the
scheduler of `Dispatchers.IO` with no view between, whose wake makes nothing. **Not measured:** connects, Linux, Android.

## 2026-12-27: every retained-memory reading is the least of five

No change of the library. The gate that the meter sees the pool (`RetainedMeterTest.poolRunsAreSeen`) read 92.8 MB once for 67.1 MB taken, over its bound of 87.2. The pool takes 1024 slabs of 64 KiB, for each of
which macOS hands out 80: 83.9 MB. Looked at every 20 ms right after they were taken, with nothing else going on, the same memory reads 86.1 to 87.2 MB while the compiler works (45 ms of compiling) and 80.6 a moment
later (3 runs); with `-Xcomp` 87.2, then 84.2. It is the allocator's rounding of the JVM's own blocks, which the JVM's account does not hold, as in the finished-streams row below. The 92.8 itself did not come back.
- The count the test started from had the same fault the other way: three readings that agreed were a moment too, about 3.5 MB high, so the pool's memory read 80.2 to 80.6 instead of 83.9.
- The least of five on both sides reads 84.01 MB in four runs of four, 83.7 with `-Xcomp` (2), 83.9 with C1 only. The bound stays 0.9 to 1.3.
- One reading alone is private to the meter now, in :tcp and in :quic-quiche; the slope tests of idle connections took single readings as well.

## 2026-12-27: baseline profile made in CI, first request after a cold start (old committed profile -> generated profile with the HTTP modules)

Perf: cold start to the first request, median [min..max] ms, 15 cold starts each, no AOT compilation vs the libraries' baseline profile.
TCP 177 [168..198] -> 178 [168..191] without a profile, 181 [170..189] -> 177 [156..204] with it;
QUIC 225 [207..248] -> 224 [198..254] without, 193 [173..208] -> 194 [173..220] with;
HTTP/2 205 [192..241] -> 192 [173..218] without, 186 [176..200] -> 185 [176..234] with;
HTTP/1.1 180 [167..192] -> 174 [165..202] without, 180 [172..202] -> 184 [173..190] with;
HTTP/3 258 [235..289] -> 260 [238..287] without, 217 [197..227] -> 208 [189..234] with; within noise in every pair (old = the profiles committed
in a18/assemble for eight modules, new = 23 modules from the new workload, 19.7k rules).
Rig: one phone on a cable, release build of the benchmark app (:benchmark-baselineprofile FirstRequestBenchmark, StartupTimingMetric
timeToFullDisplayMs, scenario extra per request kind), old and new run one after the other, not interleaved; the phone's screen was kept on.
What it says: a profile takes 9 to 16 percent off the first QUIC, HTTP/2 and HTTP/3 request (about 20 to 40 ms) and nothing off TCP or HTTP/1.1 (the first
TCP round trip is a few ms after the first frame); the new profile is not slower than the old one and covers the HTTP modules, which the old
one did not name; the two profiles do not differ by more than the spread, so this cannot show the HTTP rules helping. Not measured: a real
app's startup, a second phone, interleaved rounds.

## 2026-12-27 b5/n17-engine-api: the finished streams' native row reads what stays, not a moment of the JVM's

No change of the library. The row read 132 and 143.5 native bytes a finished stream, and -172 once, against a gate of 128. A reading every 500 to 5,000 streams up to 25,000 on one connection,
each after 11 s of rest, has no trend: 14.23 MB before the first, then 13.71 to 14.18, once 15.11 (at 5,000, where the row took its second reading), 13.77 MB at 25,000. The same readings follow
what the JVM itself has allocated (81 to 86 MB): the allocator rounds the JVM's blocks up, and the JVM's account, which is taken off, does not know it. Without the rest a reading was up to 36 MB, while the compiler worked.
- The row takes the least of five readings, between 10,000 and 25,000 streams: 0.1 B a finished stream. The gate goes from 128 to 64.
- Red: 96 B kept a stream reads 109.6; a finished stream's idle read buffer not given back reads 135,164 (and 538 B heap).

## 2026-12-27: QUIC's loop speaks the shared datagram link

The translator between QUIC's own words for a socket and io's `DatagramLink` is gone. The question was only whether anything became slower. Linux JVM (JDK 25, FFM), client and server in one process over loopback, 8 CPUs, 7 interleaved rounds, `:benchmark-jvm:multiConnectionLoad` changed for this run so that all streams share one connection. Median (min to max).

| case | before | after |
|---|---|---|
| 64-byte echo, 1 stream, requests/s | 5810 (5289 to 6452) | 5823 (5389 to 6266) |
| 64-byte echo, 1 stream, CPU us a request | 84.8 (77.5 to 90.8) | 85.6 (76.6 to 89.1) |
| 64-byte echo, 64 streams, requests/s | 86142 (82187 to 94183) | 87048 (81288 to 93781) |
| 64-byte echo, 64 streams, CPU us a request | 26.6 (24.5 to 27.3) | 26.3 (24.9 to 30.3) |
| bulk, 1 stream, MiB/s | 212 (190 to 217) | 217 (207 to 218) |
| bulk, 64 streams, MiB/s | 241 (198 to 256) | 228 (205 to 256) |
| bulk, 64 streams, CPU ms a MiB | 5.29 (5.13 to 5.58) | 5.13 (4.77 to 6.20) |

Heap a request is the same: 651 B and 674 B. No difference is larger than the spread of either side, so this is neither a gain nor a loss.

## 2026-12-26 b5/n-quic-memory-gate: the native memory of an idle connection is gated again (a3868b78b9 -> this branch)

No change of the library. The retained-memory gates read the JDK's direct buffers, and the pool makes none: the row said 0 for every connection and could not fail.
They read what the C allocator has out (`malloc_zone_statistics`, `mallinfo2`) less what the JVM took for itself.

Bytes an idle connection holds outside the heap, arm64 Mac, JDK 25, two runs: QUIC client 61,600 and 61,996, before its first stream 59,828 and 59,805; QUIC server
42,473, before a stream 42,096 and 42,066; ended and unread 864 and 9; a finished stream 7. All ten TCP and TLS rows: -174 to 108, which is none.
x64 Linux, one run, QUIC to 4,000 connections: client 55,667, before a stream 53,679; server 37,941 and 37,572; ended and unread 61; a finished stream 13; TCP and TLS -48 to 42.
- The JVM's own `malloc` moves by up to 30 KB a connection between runs (its collector's tables), so it is taken off by its own account.
- The count waits 11 s: a connection keeps its read memory five to ten seconds after its last read, and what was still held at the first count hid 4 and 6 KB a connection.
- The JVM's account puts a few bytes before each 64 KiB slab, and macOS then hands out 80 KiB: the pool's part reads a quarter high on a Mac.

## 2026-12-26 b5/n-epoll-many2: does a held wake cost the small message its tail (a6647eccc3 -> this branch)

A round trip of 64 B on one connection beside 255 that send 1, 60 or 64 KiB, get a byte back and go on (`tcpTail*`, `tlsTail*`). Median of 5 interleaved rounds; "others" is what the 255 moved meanwhile.

| native Linux, 8 processors | p50 ms | p99 ms | p99.9 ms | others MiB/s |
|---|---|---|---|---|
| TCP, 1 KiB | 2.8 -> 1.5 | 7.7 -> 5.2 | 12.0 -> 10.5 | 84 -> 157 |
| TCP, 60 KiB (every read is short, every wake held) | 5.1 -> 4.6 | 10.3 -> 9.2 | 13.0 -> 13.9 | 2921 -> 4021 |
| TCP, 64 KiB | 5.4 -> 5.1 | 12.8 -> 10.5 | 15.7 -> 13.9 | 2933 -> 3749 |
| TLS, 60 KiB | 5.2 -> 4.8 | 15.7 -> 11.2 | 20.8 -> 16.4 | 2764 -> 2974 |

The 13.0 -> 13.9 is inside the ranges ([11.4..15.3], [8.8..16.3]). JVM on macOS: all four within the spread. The wait is the queue of the dispatcher, not the loop's turn; a bound of held wakes by bytes or time was not needed.
Peak memory of the native process (3 runs): 1000 connections 107 to 138 -> 96 to 99 MiB, 255 x 60 KiB 128 to 160 -> 137 to 191, bulk on 100 connections 141 to 158 -> 113 to 123.

The comparison of the entry below, repeated on its tip (5 rounds): 100 connections TCP +22 % messages at 14 % less CPU, TLS +20 % at 16 % less, 1000 connections TCP +56 % at 32 % less; UDP echo and QUIC (which has loops of its own) the same;
bulk down on 100 connections 6.9 [6.5..7.1] -> 6.3 [5.7..6.9] GiB/s: the second measurement that says 8 % less, so it is taken as real.

## 2026-12-26 b5/n-epoll-many: many busy connections, what a message really costs, and is io_uring still worth it (a6647eccc3 -> 1d94b0522f)

Perf (native Linux, median and range of 8 interleaved rounds, bulk 6 to 7; "new" is the default of this branch on 8 processors: both cures and two loops; a message is a round trip of 64 B, client and server in one process):

| case | io_uring (alpha14) | epoll before | both cures, 4 loops | **new (2 loops)** | both cures, 1 loop |
|---|---|---|---|---|---|
| TCP, 1 connection: p50, CPU a message | 158 us, 64.0 [58.8..68.6] us | 155, 48.8 [45.1..51.1] | 149, 46.4 [43.3..48.1] | **155, 47.4 [44.3..48.6]** | 151, 46.1 |
| TCP, 10 connections: thousand/s, CPU | 26.4, 65.8 [62.7..69.8] | 23.5, 72.9 [71.6..76.3] | 24.8, 70.5 [67.4..75.2] | **25.5, 63.3 [58.7..66.1]** | 27.5, 57.8 |
| TCP, 100 connections | 78.3 [75.4..81.8], 53.1 [51.1..53.9] | 62.9 [58.3..69.1], 60.7 [56.5..63.3] | 68.8 [65.3..74.5], 56.8 [53.8..59.2] | **79.9 [72.8..84.3], 50.5 [48.2..53.9]** | 84.6, 45.5 |
| TCP, 1000 connections | 79.8 [78.0..81.2], 52.6 [51.7..54.1] | 84.8 [83.1..85.9], 55.3 [54.5..56.9] | 128 [126..132], 40.0 [39.3..41.1] | **130 [127..133], 38.2 [37.8..38.7]** | 111, 37.6 |
| TLS, 1 connection | 160 us, 67.1 [64.1..72.3] | 165, 58.4 [55.3..61.1] | 163, 58.6 [50.8..60.3] | **166, 55.7 [51.5..61.0]** | 162, 56.5 |
| TLS, 10 connections | 25.1, 72.5 [70.5..75.2] | 22.5, 80.5 [78.9..83.0] | 23.8, 76.6 [74.5..78.3] | **24.4, 70.1 [67.6..73.2]** | 24.9, 69.8 |
| TLS, 100 connections | 86.3 [82.9..87.4], 52.6 [51.9..54.4] | 64.1 [59.8..66.1], 67.5 [65.1..70.9] | 71.3 [67.9..74.5], 61.0 [59.0..63.7] | **79.1 [75.2..81.7], 55.0 [53.4..57.1]** | 84.4, 51.4 |
| TLS, 1000 connections | 113 [109..114], 43.0 [42.7..43.7] | 80.9 [79.0..82.2], 63.3 [61.3..64.5] | 113 [107..117], 45.8 [44.4..48.0] | **113 [111..114], 44.4 [43.6..45.3]** | 99.8, 44.2 |
| TCP bulk up, 100 connections: GiB/s, CPU a MiB | 6.0, 810 [774..945] | 5.5, 938 [926..1023] | 6.2, 928 [910..1122] | **5.7, 844 [801..978]** | 5.7, 754 |
| TCP bulk down, 100 connections | 6.0, 884 [862..1035] | 6.4, 902 [891..975] | 6.6, 910 [901..971] | **5.9, 883 [860..964]** | 5.7, 794 |

Clear: 100 connections do 27 % (TCP) and 23 % (TLS) more messages a second than before at 17 and 19 % less CPU, 1000 connections 53 and 39 % more at 31 and 30 % less. Bulk on 1 and on 100 connections (TCP, TLS), the TLS
handshake and a UDP round trip are within the spread (the box was loaded by others in some of those rounds, so their ranges are wide).

**The cause was not the read that finds nothing.** Counted from inside the process (a preloaded library over `recv`, `send`, `epoll_*`, `write`; `strace` slows the calls 20 times and hid the batching), a round trip at 1 / 10 / 100 / 1000 connections costs:

| | reads | of them empty | waits | events a wait | `epoll_ctl`, wakes of the loop | thread sleeps |
|---|---|---|---|---|---|---|
| native, before | 4.0 / 4.0 / 4.0 / 4.0 | 2.0 at every count | 2.0 / 1.3 / 0.34 / 0.10 | 1.0 / 1.5 / 5.9 / 20 | 0 / 0 / 0 / 0.04 and 0.01 | 4.0 / 4.9 / 3.8 / 2.6 |
| io_uring | 2.0 (all empty, the bytes come by the ring) | 2.0 | not counted | not counted | none | 6.0 / 3.8 / 2.9 / 2.1 |
| JVM selector loops, before | 4.1 / 4.1 / 4.0 / 4.0 | 2.0 at every count | 2.0 / 1.4 / 0.46 / 0.09 | 1.0 / 1.5 / 4.4 / 24 | 0 / 0 / 0 / 0.02 and 0.01 | 4.2 / 3.9 / 0.9 / 0.4 |

TLS is alike. The empty read is each side's look before it waits, on the JVM too (one seat code), and it costs about 1 to 3 us of 50. What grows is the hand-off: the loop read one connection, woke a thread for it, and that thread
had gone to sleep again before the loop read the next. The JVM's dispatcher looks around before it sleeps, so it pays a quarter of that. The ring had one poller thread that took everybody's arrivals at once; epoll had four loops with a few each.

What was tried, one at a time:

- **Kept: a loop wakes the readers of one turn together, once it has read every channel that was ready** (`HeldWakes`, common code). 1000 connections: 2.7 -> 1.5 sleeps a message; TCP 84 -> 132 thousand/s, TLS 81 -> 107 (3 rounds). 100 connections:
  +7 to +10 % messages. At most 256 are held: 64 cost 10 % and 16 cost 19 % of the messages at 1000 connections, no bound gave nothing more. A full chunk (bulk) wakes everybody held at once, so nobody waits for a row of copies.
- **Kept: no look at a channel that the loop's last read emptied** (common code). Reads a message 4 -> 2, empty 2 -> 0. CPU: 1 connection 49.1 -> 45.9 us, 1000 TLS connections 47.0 [46.1..47.4] -> 45.5 [44.5..45.9]; elsewhere within the noise,
  never worse; two objects less a TLS message.
- **Kept, native Linux only: two loops, not four, for 4 to 11 processors.** 100 connections +16 % (TCP) and +11 % (TLS) messages, CPU 11 and 10 % less; 1000 connections the same. The bulk medians on 100 connections are 9 to 11 % lower, inside ranges that overlap widely.
  Measured on 8 processors only; from 16 on it is four as before. `socket.loop.threads` still sets it.
- Rejected: one loop. The best at 10 and 100 connections, 12 to 15 % fewer messages than two at 1000. Rejected on the JVM: any fewer than today: 1000 connections fall from 252 to 163 (two loops) and 139 (one) thousand/s.
- Rejected: a look without waiting before the loop sleeps. It finds nothing with one connection and in a third to three quarters of the looks with more; no rate changed (one run of each case, not rounds).
- Nothing to gain: more events a wait (the array holds 1024, a wait brought 20 at most on average with four loops, 100 with one) and fewer wakes (a loop that is awake is not woken since the loops exist: 0.1 a message at the most).

What others do about the read (their published sources): Netty reads again only after a read that filled its buffer when level-triggered, and until nothing is left when edge-triggered (`EpollRecvByteAllocatorHandle.maybeMoreDataToRead`); libuv returns from the read
callback after a partial read, "to save a system call", and lets level triggering bring the rest (`uv__read`); tokio clears a socket's readiness after a partial read, so the next read waits (`PollEvented::poll_read`);
nginx does the same after a partial read, unless the event already told it of the peer's end (`ngx_unix_recv`, `pending_eof`). We are level-triggered, so a short read followed by a wait loses nothing:
an end (`EPOLLRDHUP`, `EPOLLHUP`) that came with the bytes is reported for as long as it is there.

**JVM** (JDK 25, same box, before against the finished change, 5 interleaved rounds): 1000 connections TCP 241 [239..247] -> 254 [251..266] thousand/s at 23.3 [23.1..23.7] -> 20.7 [19.9..21.1] us, TLS 190 [187..197] -> 202 [195..202] at
32.8 [32.0..33.1] -> 29.5 [28.7..29.8] us. 1 and 100 connections within the spread (100: 2 to 3 % fewer messages at 2 to 5 % less CPU). Bulk on 100 connections within the spread: up 6.2 [5.9..6.7] -> 5.9 [5.4..6.4] GiB/s at 897 -> 882 us a MiB, down 6.3 -> 6.2 at 914 -> 927.

**Is an optional io_uring module worth it?** Not for speed. What is left of the gap, new against io_uring, at 100 connections: TCP none (+2 % messages, 5 % less CPU: 50.5 against 53.1 us), TLS 8 % fewer messages at 5 % more CPU (55.0 against 52.6 us). At 1000 connections: TCP 62 % more
messages at 27 % less CPU (38.2 against 52.6 us), TLS the same rate at 3 % more CPU (44.4 against 43.0 us). A TLS handshake costs 12 % more CPU (807 against 718 us), as before. The rest of the TLS gap is the number of loops and not the ring: with one loop epoll is level with it at 100 connections.

- Not measured: arm64, a real network, more or fewer than 8 processors, clients and server in processes of their own, Android.

Rig: x64 Linux in a VM, 8 CPUs pinned, K/N release executables with the same benchmark sources; base a6647eccc3, new 1d94b0522f with `socket.loop.threads=2` (the default since the commit after it), io_uring 49cea23d0d.

## 2026-12-26 b5/n-epoll4-review: native Linux on epoll against the io_uring engine of alpha14 (49cea23d0d -> 7d5cbdaa4a and the cures of this branch)

Perf (median io_uring -> epoll, range of 8 interleaved rounds; client and server in one process, a message is a round trip of 64 B):

| case | rate or p50 | CPU | objects an operation |
|---|---|---|---|
| TCP round trip, 1 connection | 148 [137..161] -> 150 [140..167] us | 61.5 [58.7..64.2] -> 48.5 [44.7..51.6] us a message | 96 -> 32 |
| TLS round trip, 1 connection | 165 [131..172] -> 165 [148..194] us | 66.8 [60.8..69.3] -> 60.5 [55.0..65.4] us a message | 107 -> 50 |
| **TCP round trips, 100 connections at once** | **80.4 [77.6..83.0] -> 64.0 [61.0..67.6] thousand/s** | **52.9 [50.3..53.2] -> 60.5 [57.4..63.8] us a message** | 10550 -> 4550 |
| **TLS round trips, 100 connections at once** | **83.4 [78.9..88.1] -> 64.0 [59.8..65.9] thousand/s** | **54.2 [52.8..55.9] -> 66.9 [66.0..73.2] us a message** | 11580 -> 6354 |
| TCP bulk up, 1 connection | 2344 [2036..2428] -> 2320 [2061..2380] MiB/s | 353 -> 333 us a MiB | 37480 -> 14760 |
| TCP bulk down, 1 connection | 2340 [2040..2365] -> 2337 [2285..2401] MiB/s | 352 -> 343 us a MiB | 37690 -> 14500 |
| TLS bulk up, 1 connection | 2211 [1925..2295] -> 2261 [1982..2314] MiB/s | 594 -> 555 us a MiB | 115000 -> 37050 |
| TLS bulk down, 1 connection | 2232 [1909..2312] -> 2236 [2026..2318] MiB/s | 580 -> 576 us a MiB | 115000 -> 36980 |
| **TCP bulk up, 100 connections** | 6369 [5806..6584] -> 6627 [5995..6752] MiB/s | **795 [759..814] -> 923 [902..927] us a MiB** | 34940 -> 16840 |
| TCP bulk down, 100 connections | 6342 [5229..6749] -> 6579 [5908..7127] MiB/s | 876 -> 893 us a MiB | 33910 -> 15640 |
| TLS bulk up, 100 connections | 5852 [5795..6019] -> 5945 [5894..6094] MiB/s | 1227 -> 1204 us a MiB | 125900 -> 40570 |
| TLS bulk down, 100 connections | 5755 [5467..5983] -> 6011 [5749..6131] MiB/s | 1218 -> 1173 us a MiB | 124700 -> 40290 |
| **TLS handshake** | 892 [886..904] -> 939 [934..946] us | **713 [706..726] -> 810 [799..812] us each** | 1203 -> 1208 |

Clear: 100 connections with small messages are 20 % (TCP) and 26 % (TLS) slower at 15 and 25 % more CPU a message; bulk up on 100 connections costs 16 % more CPU, a handshake 13 %. Clear the other way: the CPU
of one connection's round trip (21 % less), and a half to two thirds of the objects are gone. The rest is within the spread.

- Counted with `strace -c` over about as many messages (24 thousand sends): the ring makes 24.5 thousand `recvfrom` and 3.4 thousand `io_uring_enter`, so one call takes the arrivals of about seven messages; epoll makes
  48.4 thousand `recvfrom` (half of them find nothing yet) and 20 thousand waits, and 20 % more `futex`. Readiness needs a wait and a read of its own where the ring's answer brings the bytes. Bulk up on 100
  connections adds 25 thousand `epoll_ctl` (interest in room, on and off) and 37 % more `futex`; handshakes add 107 thousand `epoll_ctl` for 68 thousand sends, and 44 % more `futex`. These are counts and not a trial: no change was made to test them.
- To try: a read that skips the look that finds nothing when the last one found nothing; a loop that looks again before it sleeps while its connections are busy.
- Not measured: arm64, a real network, more than 100 connections, resident memory.

Rig: x64 Linux in a VM, 8 CPUs pinned, K/N release executables with the same benchmark sources; base 49cea23d0d, new bb5093011f (production as 6ea6f800dc).

## 2026-12-26 b5/n-h2-server-kept: HTTP/2 server uploads are packed too, and unread pieces are counted (816834823e -> this branch)

Memory (exact, virtual time, defaults): 99 unread uploads beside one that is read, 68 MiB sent: 8.2 MiB held where 1.1 KiB is unread, 16.5 MiB where 8 MiB is. A server's link may hold 33 MiB (was 64).

Perf (this library's client and server in one process, 256 MiB a transfer, median of 25 transfers after 15, 3 runs a side, MiB/s): upload in 64 KiB writes 516, 456, 389 -> 586, 629, 506; upload in 512 B writes
28, 27, 23 -> 29, 29, 28; download 585, 493, 522 -> 561, 528, 557. Within noise, no slower: a kept piece costs two atomic counts more.
Rig: Apple silicon desktop Mac, JDK 25, cleartext over loopback; sides alternating; other programs used the machine too.

- HTTP/3 clients: the first connection window is 100 MiB instead of 10 MiB, so that much may be held before anything is read; the most is 128 MiB as before.
- Not measured: a network path, native targets, TLS, HTTP/3's speed with the larger first window.

## 2026-12-26 b5/n-h2-credit2: what paused HTTP/2 downloads hold is packed (2ca4cfc708 -> this branch)

Memory (exact, virtual time): paused downloads whose content came in between that of a live one kept whole read buffers, and 50 of them stopped every read of the connection. A link holds at most an
eighth of its bound where bytes arrived, the bytes not read, and two read buffers for each stream that has some (`KeptMemory`): 130 MiB with the defaults.

Perf (`HttpClientCompare`, GET 256 MiB, defaults, median [range] of 4 runs, wall): HTTP/1.1 130 [121..135] ms at 7d5cbdaa4a, 125 [122..132] at 2ca4cfc708, 128 [125..131] here; HTTP/2 156 [131..163],
145 [138..168], 144 [139..151]. CPU a call moves the same way, bytes allocated within 0.4 %. All within noise: reading on into a buffer that is held anyway (2ca4cfc708) costs bulk reads nothing that shows.
Rig: Apple silicon desktop Mac, JDK 25, TLS over loopback, Node server; sides rotating, 1 minute each; other programs used the machine too (quiet limit half of it), 4 of the 12 runs had one to three
disturbed rounds of about 40.

- What a paused download costs: one copy of each byte that is packed, at most its window (1 MiB), and only once kept pieces hold a sixteenth of the link's buffers. Not timed.
- Not measured: a network path, native targets.

## 2026-12-26 b5/n-h2-credit: HTTP/2 client credit for the connection as content arrives (7d5cbdaa4a -> this branch)

Perf (`HttpClientCompare`, "h2, defaults", median [range] of the runs' medians, wall time a call): GET 100 B one at a time 108.6 [85.6..118.1] -> 99.6 [92.3..103.4] us, 100 at a time
24.9 [22.9..25.3] -> 23.3 [23.1..24.9] us, GET 256 MiB 147.6 [136.8..151.3] -> 150.2 [144.2..158.2] ms; CPU and bytes a call the same: all within noise.
OkHttp in the same runs moved as much (104.2 -> 96.8 us, 33.2 -> 30.5 us, 253 -> 232 ms).
Rig: Apple silicon desktop Mac, JDK 25, TLS over loopback, Node server; 5 runs before, 4 after, 90 s each, sides alternating; other programs used 2 to 9 cores, so the comparison's own
quiet limit was raised from a tenth to half of the machine for both sides.

- Memory of answers nobody reads (exact, virtual time): a connection keeps their windows, 1 MiB each with the defaults, 101 MiB at most, where 16 MiB of them stopped it before.
- Kept content pinned a whole 64 KiB read buffer for each read, however small: 4 times the content with reads of 16 KiB. A read now goes on in the buffer that is held anyway while a sixteenth of it is
  free, for every byte-link session, so in one 40-answer test the read buffers held are at most 16/15 of the windows.
- Not covered by that: content of a live download read in between shares the buffers, and each stays until its last held piece goes. Not measured: a network path, native targets.

## 2026-12-26 b5/n-epoll3: an idle connection on native Linux keeps no buffer of an injected factory either (979126f816 -> this branch)

Memory: a client and a server under TLS that exchanged one message and went quiet, over one pool on a counted factory: 2 buffers of 64 KiB kept for good -> 0 after one to two seconds
(`LinuxTlsRecordsTests.aPairThatIsQuietHoldsNoBuffer`). In a process of its own each end has its own pool, so it is up to 128 KiB a connection that is no longer held.

- A busy connection sets one timer a second and not one a message; a quiet one has none. The default factory's pool is shared by all connections and is not trimmed.
- Not measured: resident memory of many idle connections, and the speed of a round trip before and after.
- JVM, live heap of an idle TLS connection (88a7412f8b -> this branch, one run each): client 9297 -> 9313 B, server 10436 -> 10453 B: 16 B for the one state that decides who frees what its
  read holds. As an object of its own beside the record layer it was 88 B, which is not kept. Plain TCP is the same. The TLS and plain rows were 14 to 38 B over their gates on 88a7412f8b already.

## 2026-12-25 b5/n-epoll-tls: TLS over TCP on native Linux runs on the epoll loops, no io_uring (57be2233ec -> this branch)

Perf (median ring -> epoll, range of 8 interleaved rounds, one process a side a round, client and server in one process, loopback): TLS 64 B round trip p50 192.4 [152..235] -> 192.8 [170..223] us,
p99 383 [315..458] -> 368 [337..590] us; TLS bulk 1977 [1698..2170] -> 2056 [1796..2207] MiB/s; TLS handshake with a byte each way p50 1080 [886..1311] -> 1067 [968..1380] us: all within noise.
Objects an operation (clear): round trip 107.4 -> 50.2, 16 MiB of bulk 14190 -> 6098, handshake 1267 -> 1195. Plain TCP, on epoll on both sides: the same.
Rig: x64 Linux in a VM, 8 CPUs pinned, other programs on the other CPUs (load 7 to 16), K/N release executables; base 57be2233ec.

- The TLS library works over memory, so a record's ciphertext is copied once more in each direction than when the library read and wrote the socket itself. It costs nothing that shows in bulk: one
  read opens every record at hand and one send carries up to 64 KiB of them, where the ring made a system call or two a record. A library that reads a record's body straight into its own buffer
  was to be built if bulk came out more than 10% slower; it did not, and is not built.
- The library's steps run on the caller's thread, one at a time under a suspending mutex: 26 ns uncontended. Sending each step to the connection's loop and back costs 28 to 35 us on the same machine
  (measured with a benchmark that is not committed), a seventh of a round trip, so the steps do not run on the loop.
- A step makes no object (gate `LinuxTlsStepsAllocationTests`). Not measured: arm64, a network path, many connections at once, CPU an operation.

## 2026-12-26 b5/n-h3-bound3: what asking for the peer's room costs a turn

Perf (Studio, JDK 25, FFM, 2 million calls in a row, five rounds after the first): one ask a turn of a connection, 4.3 to 5.5 ns and 0 B with room. With the window used up quiche also looks at each stream
for a gap: 76 ns with 90 streams, 0 B; the peer sends nothing new then. A change between the two allocates one small object.

## 2026-12-26 b5/n-h3-bound2: the same on paths with a round trip (22c3b786dc -> this branch)

Perf (one answer of 48 MiB through the client's lane, real quiche at both ends of a simulated link on virtual time, so the numbers are exact for one draw of the losses;
ms before -> after). RTT 50 ms: 100 Mbit/s 4447 -> 4447, with 1 % loss 4615 -> 4616; 1 Gbit/s 893 -> 893, with 0.1 % loss 1022 -> 1021. RTT 200 ms: 100 Mbit/s
5779 -> 5779, with 1 % loss 7138 -> 7337; 1 Gbit/s 2735 -> 2735, with 0.1 % loss 3370 -> 3370. Eight answers of 8 MiB at 200 Mbit/s: 3115 -> 3115 and 4724 -> 4724.

- A block that reads as bytes come loses nothing: what fills a long path is QUIC's window, and the bound only holds what the block has not read.
- A block that stops for 50 ms after each MiB (writes a file, say): 1 Gbit/s 2706 -> 2765 (50 ms), 4118 -> 4211 (200 ms), at most 5 % with loss.
- A block that looks only every 20 ms and takes what is there gets 256 KiB a look, 12.5 MiB/s: 1 Gbit/s 905 -> 4194 (50 ms), 2751 -> 5443 (200 ms). At 100 Mbit/s 0 to 6 %.
  It held up to 6 MiB before, and nothing limited that; HTTP/2 gives it 1 MiB a look.
- Rig: virtual clock, no processor time counted; the benchmark is not committed. Not measured: a real long path.

## 2026-12-26 b5/n-h3-bound: HTTP/3 answers are held up to a quarter of the stream's window (22c3b786dc -> d03aabdb85)

Perf (download over HTTP/3 through the public client, median and range of 8 interleaved rounds): one answer of 512 MiB 377 [337..449] -> 373 [332..452] MiB/s, CPU of the client 2.65 -> 2.65 ms/MiB;
100 answers of 5 MiB at once 406 [354..482] -> 443 [361..479] MiB/s, CPU 2.76 -> 2.55 ms/MiB; all within noise. A small GET allocates the same (the lane's share 656 B C2, 1,902 B C1).
Rig: Mac, 36 cores, other programs running, loopback, JDK 25, client and server in separate processes; the benchmark is not committed.

- The pieces after an answer's first are parts of chunks that are used again; before, each was a buffer of its own.
- Not measured: a network path with a real round trip, Android, Kotlin/Native.

## 2026-12-25 b5/a14-apple-pool: a loop's pass has an autorelease pool of its own on Apple, and a link's sends make no Kotlin block (ebafe725b6 -> this branch)

Perf (median old -> new, range of 8 interleaved rounds, one process a side a round, native Mac, loopback): sends on a Network.framework link, one datagram a pass 165k [112k..190k] -> 167k
[115k..181k] datagrams/s, eight a pass 164k [114k..208k] -> 167k [104k..202k]; QUIC bulk 847 [632..928] -> 886 [611..972] MiB/s; QUIC 64 B round trip p50 79.2 [77.5..94.6] -> 78.1 [74.2..238] us;
UDP echo p50 53.2 [49.7..156] -> 54.8 [49.3..78.7] us; TCP round trip p50 50.8 [50.2..68.1] -> 50.6 [49.9..56.1] us; TCP burst 317k [304k..320k] -> 313k [302k..320k] messages/s: all within noise.
Kotlin objects an operation: a send 10.75 -> 8.75, a pass of eight 13.3 -> 10.1, QUIC round trip 40.3 -> 36.3, QUIC bulk of 16 MiB 8641 -> 8103 (clear). TCP: the same.
A pass of eight datagrams hands 18 fewer small blocks (648 B) and 2 fewer Kotlin objects to Objective-C.
Rig: Mac, 36 cores, other programs running (load 8 to 15), K/N release executables; base ebafe725b6.

- A turn (`withinTurn`) costs 7 to 8 ns in a debug binary and allocates nothing; a loop that sleeps is not woken for it.
- Still made for each operation, and drained by the dispatch queue or the coroutine dispatcher it runs on: a TCP write 2 blocks (68 B), a TCP write and a read 6 blocks (312 B), a datagram that
  arrives on a Network.framework connection one lambda with its holder and block. Not changed here.
- Network.framework is still given one completion block and one `dispatch_data` for each datagram, made in C and freed when the send completed.
- The link sends were measured with a benchmark that is not committed. Not measured: iOS devices, a network path.

## 2026-12-24 b5/a14-nodelay: TCP_NODELAY always on, `withNoDelay` removed (30a5260036 -> this commit)

Perf (median Nagle -> no-delay, range of 5 interleaved rounds, both ends, on-device loopback). Android phone (ART): 16 B awaited writes, one writer 141k [134k..162k] -> 61k [59k..70k]
messages/s (clear, 2.3 times fewer), CPU 12.5 -> 26.5 us a message; 512 B 82k -> 66k (clear); codec write of 16 B 343k -> 369k (within noise); a request of 32 B + 128 B as two awaited
writes p50 44.7 ms -> 1.7 ms (clear); 100 awaited 16 B writes then the answer p50 44.1 -> 4.9 ms; a new TLS 1.3 connection, dial to answer p50 74.2 -> 30.6 ms (clear). Node on a Mac:
16 B 688k [658k..695k] -> 276k [213k..285k] messages/s (clear), CPU 1.4 -> 3.6 us; 512 B 584k -> 290k; codec 4.98M -> 4.97M (noise); two-write request p50 68.4 -> 51.1 us;
100 awaited writes p50 181 -> 357 us (clear, slower); new TLS p50 690 -> 723 us (within noise). Windows JVM: no difference in any cell (16 B 87.7k [70k..91k] -> 82.5k [77k..100k],
512 B 84.8k -> 79.6k, codec 16.6M -> 16.7M, two-write request p50 46.7 -> 47.0 us, new TLS p50 2.45 -> 2.53 ms; all within noise): the loopback there neither delays an ACK nor holds a small write.

- **Slower, accepted by the owner's decision of 2026-12-24: one writer that awaits each tiny raw write in a flood** (2.3 to 2.5 times fewer messages a second on Android and Node, the CPU
  of each message doubles). The codec write and one gathered write are the same speed and are the documented way to send floods; the KDoc of the raw write says so.
- A control on the new code (the bench with both columns no-delay): Android 61.6k / 65.7k, Node 190k / 182k, within the spread, so nothing is left on Nagle. Node's numbers differ between
  runs because other programs ran on the Mac (the pairs inside one run are interleaved); judge each pair, not the first run against the second.
- Not measured: Android on a network path (loopback only), Windows over a wire, Windows with a delayed-ACK peer; the Linux and Apple numbers are those of `tcp-merge-writes-2026-12-23`.

Rig: Android phone, Node on a 36-core arm64 Mac, Windows JVM (JDK 25) on x64; `TcpNoDelayAb` (5 rounds, 2 s a flood, 50 to 200 requests a cell, the order turned each round); base 30a5260036, new this commit.
## 2026-12-25 TLS idle connection: +40 B for the bound of a write and of a read (bf77eca438 -> this branch)

Perf (live bytes an idle connection keeps, measured on x64 Linux, JDK 25, slope 1,000 -> 4,000 connections, `:tcp:retainedMemoryTest`): tls-client 9,168 -> 9,208, tls-client-parked 10,054 -> 10,092, tls-server-no-read 10,308 -> 10,348, tls-server-parked 10,856 -> 10,896, session-tls 15,887 -> 15,923. Plain rows +8 or less (noise). CI measured 10,362 for tls-server-no-read, 2 B over its gate.

Cause: `TlsRecords` holds the one bound of a write (`writeAsked`, `writeBegan`) and of a read (`wait`, `waitBegan`, `passesLate`) in five fields (782fb8c042, b118b4a267). They are what a write or a read needs to say how much of its bound is left, kept so that an operation allocates nothing; `ServerFlight` is a local of the handshake and is not kept. Gates of the five TLS rows are the measured value + 60 B, rounded up to ten. Rows with less than 30 B left before: tls-client-parked (18), tls-server-no-read (12), tls-server-parked (15), session-tls (17).

## 2026-12-24 What an idle connection keeps: 0.4 to 1.6 KB less, and gates that see one object more (30a5260036 -> this branch)

Perf (bytes of heap an idle connection keeps, JVM on an arm64 Mac, slope from 1,000 to 4,000 connections, QUIC to 10,000; heap at 42f4e2deb6 of 12-22 -> heap at
30a5260036 -> live objects now): a session 9,923 -> 10,915 -> 9,334; a session over TLS 16,266 -> 17,374 -> 15,871; a TCP client 4,376 -> 4,548 -> 3,890, with a
read parked 5,147 -> 5,370 -> 4,607; a TCP server's 4,968 -> 5,209 -> 4,566, parked 5,574 -> 5,814 -> 5,123; a TLS client 9,491 -> 9,958 -> 9,166, parked
10,397 -> 10,852 -> 10,050; a TLS server's 10,540 -> 11,060 -> 10,299, parked 11,105 -> 11,597 -> 10,843 (all clear). QUIC client 41,446 -> 38,749, before its first stream
37,653 -> 34,958 (clear, live objects on both sides); QUIC server 23,046 -> 23,045 (the same). x64 Linux now: session 9,326, over TLS 15,816, TCP 3,880, TLS 9,174; at alpha13 (heap)
10,696, 17,305, 4,457, 9,708.

- **Where a session's 992 B came from since 12-22**, by merge: the pump as a child coroutine that is awaited, so that it starts for a caller already
  cancelled, 334 B; the progress of a write (portions and their list) 241 B; links in recordings, refused late slices and the offline pass 106 B; bytes that wait
  for a slot, counted, and the captive portal's bell 84 B; one write whole or not at all 74 B; the rest five changes of 15 to 50 B.
- **What went**: the pump starts under its caller's own job, with one continuation and no job of its own; a seat keeps the four tasks an open connection asks for
  again and makes those of its start and end when asked; what is only loaded and stored is a volatile field and not an atomic object; the counts of the slots are made
  with the first reservation; the results of a UDP pass, which say a count and no more, are one set for the process (130 objects a link before).
- **What stayed**, in a session: a write's progress 112 B, one end told to all 40 B, lent slices refused after their call 32 B, the order of one's own direction
  32 B, and over TLS the steps, owed answers and alerts 120 B. Each is state the connection needs before it knows that it will.
- **The gates** had 13 % of room (QUIC: 5 to 20 %). They read the live objects' bytes of the class histogram now, which repeat to 10 B a run on most rows and to
  50 B on two (the heap in use moves by up to 100 B), and stand 60 B over the largest measured value (QUIC 1 %). On the code before all ten TCP rows are red. The rows before 12-22 are not looked at here: a plain
  server connection was 3,041 B then.
- Speed: the same. 8 pairs: a value of 256 KiB through a codec p50 305.7 -> 305.4 us, of 64 KiB 95.3 -> 95.2 us. 6 pairs beside other programs, ranges wide: TCP round trip
  of 64 B p50 35.4 -> 35.1 us, 1 KiB 42.4 -> 33.3 us; a session's echo of 128 B on 100 connections 59,233 -> 58,647/s, of 64 KiB 20,342 -> 22,358/s (within noise: the medians; pair by pair
  the ratio was 0.93, 0.83 to 1.21, and in 10 later pairs 1.05, so a change under about 10 % is not excluded). In those
  6 pairs the 256 KiB codec value looked slower every time (p50 371 -> 480 us); 16 pairs on a quieter machine did not repeat it.
- Allocation an op: round trip of 64 B 2,395 -> 2,298 B, codec 64 KiB 3,614 -> 3,428 B, session echo 2,137 -> 2,089 B (clear).

Rig: a 36-core arm64 Mac and an x64 Linux box, JDK 25, loopback. Not measured: QUIC on Linux here (the box's ports were taken; CI measures it), native, Android, speed
on Linux, and rows for HTTP/1.1 and HTTP/2, which do not exist.
## 2026-12-24 HTTP/3: every wait has one end; a small GET allocates 96 B less, its time is the same (30a5260036 -> 4c9585c564)

Perf (median of 14 rounds, old -> new): allocated per request, a GET of 64 B 12,262 -> 12,166 B, lower in 14 of 14 rounds (clear); a GET of 64 KiB
17,711 -> 17,136 B (within noise). p50 of 64 B 144 -> 119 us, pair ratio 0.97; of 64 KiB 370 -> 289 us, ratio 1.01; processor time per request ratio 0.93 and
0.93 (all within noise). A neutral WebTransport read costs 112 B beside the core's, 120 B before.
Rig: 36-core arm64 Mac, JDK 25, loopback, client and server in one process, one request at a time, 20,000 and 6,000 requests measured after as many to warm
up; three sides rotating, the third the old code again.

- The old code against itself had ratios of 1.04 and 1.21 for the same p50: the machine ran other builds, and nothing under about 20 % is seen here.
- An earlier set of 10 pairs at a higher load had the new side at 1.32 and 1.17 of the old p50, without a control. The 14 rounds with one do not
  show it again.
- What made it less: a piece of content is read in one suspended frame above the reader's, two before. The first version, with a frame of its own for a
  wait and a copy of its end in the reader's, allocated 96 B a small GET more than the old code.

## 2026-12-24 5.0.0-alpha13 against 5.0.0-alpha12: latency and throughput the same; one large value through a codec costs more (34597f45db -> 61a9c35597)

Perf (median old -> new). JVM on a 36-core arm64 Mac: TCP round trip of 64 B p50 33.5 -> 33.6 us, 2,739 -> 2,395 B allocated (clear); 8 pieces of
1 KiB in one write p50 34.1 -> 34.0 us; TLS 1.3 of 64 B p50 27.2 -> 27.8 us, of 64 KiB 137 -> 132 us; QUIC round trip of 64 B p50 44.9 -> 44.0 us; 1,000 QUIC
streams one after another 11,983 -> 11,713/s; a small GET per second HTTP/1.1 22,413 -> 23,515, HTTP/2 13,700 -> 13,796, HTTP/3 7,937 -> 7,863; 1 MiB down
1,380 -> 1,390, 1,429 -> 1,450, 419 -> 418 MiB/s; 1 MiB up 1,673 -> 1,673, 1,266 -> 1,261, 244 -> 229 MiB/s (within noise).

- **Slower: one value of 64 KiB written through a codec**, p50 86 -> 94 to 97 us on the Mac (clear), 397 -> 405 us on Linux (within noise); allocation
  3,015 -> about 3,650 B, 430 B of it since a message is one write call (753472dbfa -> bdb104016f). Kept for the rule that no part of a message is lost
  or mixed; to be looked at in the next alpha.
- **More memory: a QUIC stream** allocates 2.3 % (135 B, a stream per request) and 2.8 % (150 B, 1,000 streams) more, in 12 of 12 pairs on Linux.
- Small QUIC messages on Linux looked 2 to 15 % slower in the first 5 rounds, each within noise. 12 pairs on an idle machine: round trip p50 ratio 0.95, a
  stream per request 0.95, streams per second 1.01; processor time of 1,000 streams 1.13, worse in 8 of 12 pairs, not decided. Single pairs range from 0.78
  to 1.33, so under 5 % is not seen here.
- QUIC bulk on the Mac: 1,338 -> 992 MiB/s with ranges of 732 to 1,382 and 583 to 1,390: the new side had more rounds beside other programs. Linux 231.5 -> 228.7.

Rig: the Mac and an x64 Linux box pinned to 8 processors, JDK 25, loopback, at least 5 interleaved rounds a side. Not measured: native Linux, the CONNECT
tunnel, Android, Windows, HTTP/1.1 and HTTP/2 on Linux.

## 2026-12-23 b5/a13-ci-quic: an idle QUIC client holds no coroutine for a wake it does not want (e500f9d6b3 -> this commit)

Heap per idle client connection, `:quic-quiche:retainedMemoryTest`, slope 1,000 -> 10,000 connections, Mac, JDK 25, one run each:

| case | alpha12 (34597f45db) | before | after | gate |
|---|---|---|---|---|
| no stream | 37,616 | 41,481 to 41,523 (41,617 on CI, Linux) | 37,903 | 41,000 |
| one echo | not measured | 45,409 (CI, Linux) | 41,602 | 43,000 |

The 3.9 KB since alpha12 are coroutines and channels of the network feed (4 more `Object[]` of 872 B in all, 12 `CombinedContext`, 6 `DispatchedContinuation`, 2 conflated channels, 3 jobs), nearly all from 5c35481593 (a silent path is probed at the platform's news): it gave the feed's `merge` two more sources, and each source is a coroutine with its channel, `flatMapLatest` two. One of them only waited for a probe that an answering path never owes. The return schedule's source, older than alpha12, was the same.

Both waits are now a coroutine that starts when something is owed (`DueWait`) and leaves what fell due to the feed's own wake. What stays, about 290 B over alpha12, is the source that hears the platform's news, minus the return schedule's. The gates stay where they were.

## 2026-12-23 a13/recording-exact: small pieces of a recording share cells of 4 KiB

    Perf: memory a recorded echo of 10 B (POST and answer) keeps from the pool, HTTP/1.1 768 B -> 159 B, HTTP/2 1,024 B -> 135 B
    Perf: the same in the recorder's budget (with 64 B a fact), HTTP/1.1 1,600 B -> 991 B, HTTP/2 2,304 B -> 1,415 B
    Rig: Mac, JDK 21, no network; the mean of 1,000 echoes on one connection, counted and not timed; base 78dbc3af5b

A pool's smallest cell is 256 B, and each head, field and frame had one. Pieces of up to 512 B now lie one after the other; the cell goes back
with its last piece, so one piece that is kept long keeps 4 KiB. Not measured: time per fact, Kotlin/Native, JS.

## 2026-12-23 a13/recording-cures: a thousand recorded connections: a sink's lane is found once, sinks share 64 threads

    Perf: processor time per event, 1,000 connections, all events have room: one sink 12.3 us (9.7-14.1) -> 3.0 us (2.5-4.1); a sink each
    147.7 us (104.7-571.1) -> 44.4 us (26.6-59.4); clear
    Perf: the same, 300,000 events at once: one sink 2.4 us (1.5-2.7) -> 1.9 us (1.5-3.3), a sink each 23.2 us (12.7-38.3) -> 12.3 us
    (4.5-19.9); within noise
    Threads that call 1,000 stuck sinks: 1,000 -> 64
    Rig: Mac, JDK 25, no network, processor time of the whole process, 3 interleaved rounds of 5; the machine was shared (14-32 % idle); base 5b4d8e0a5c

`RecordingLoadTests` prints them. No event is lost where all have room, before and after; at once, 68-78 % are, before and after: the ring takes
what 1,000 recorders put in without a pause, and the rest is counted. Most of the gain is that who waits for a close is woken once and not
at each round of the sorting, and that a lane starts once a round and not at each event: with the shared threads alone it was five times
slower than before. Not measured: Kotlin/Native, Linux, real connections.

## 2026-12-22 a11/client-api: an HTTP/1.1 connection holds 1 MiB for a slow block, not 64 MiB (the default's choice)

One download of 256 MiB through `HttpClient.get(url) { }`, MiB/s, median [smallest..largest] of 7 rounds, the bounds interleaved. "Pauses" is a
block that stops for 10 ms after every 8 MiB, as a disk that flushes does. "20 ms each way" is a relay on loopback that hands everything over
20 ms late.

| path | block | 256 KiB | 1 MiB | 4 MiB | 64 MiB (before) |
|---|---|---|---|---|---|
| loopback | reads at once | 2,177 [1,412..2,347] | 2,225 [1,212..2,334] | 2,162 [1,283..2,391] | 2,151 [1,083..2,397] |
| loopback | pauses | 511 [447..554] | 540 [502..565] | 579 [551..595] | 603 [583..626] |
| 20 ms each way | reads at once | 308 [297..333] | 314 [299..318] | 307 [295..320] | 312 [299..323] |
| 20 ms each way | pauses | 323 [293..344] | 310 [303..353] | 313 [299..332] | 306 [294..319] |

Verdict: the bound costs a reader that keeps up nothing (noise). A pausing reader on loopback loses 10% with 1 MiB (clear), at more than
500 MiB/s; with 20 ms of delay it loses nothing. 1 MiB is the default: six connections to one server hold 6 MiB for slow blocks, not 384 MiB.
It is memory that is bounded, in whole reads of 64 KiB: where little comes with each read, the content held is less.
Rig: Apple silicon desktop Mac, busy with other builds (load 40 of 36 cores), JDK 25, server and relay in the client's process; an uncommitted
program. The simulated network has no flow control, so it cannot show this and was not used. Not measured: a real path, TLS, Android, native, JS.

## 2026-12-22 a11/http-client: an answer read by a block costs what the old streaming form cost, not 8 KB (60d72cd54 -> this commit)

Bytes allocated on the calling thread per call, warm, one thread, a scripted connection (`:http:jvmAllocationTest`, and `jvmAllocationC1Test`
with C2 off). Before, the block form had no gate; the old form (`Exchange.readEach` into `BodyStream`) is deleted in this commit.

| what | old form | block form before | block form now |
|---|---|---|---|
| pooled call, C2 | 376 B | 8,072 B | 368 B |
| pooled call, C1 | 376 B | 8,416 B | 424 B |
| each further piece, C1 and C2 | 0 B | 168 B | 0 B |
| generated GET of a lent answer, C2 | - | 8,144 B | 456 B |
| `HttpClient.get(url) { }`, C2 / C1 | - | not measured | at most 424 B / 480 B |

What it was: a buffer pool made for each content over a factory that is no pool (4.4 KB; the client has one now), the content's reads and queue
made anew for each call (renewed now, one per exchange), a head and progress counters nobody asked for (made when asked), a cancellable
continuation for each wait (`LookWait` waits on the reader's own), and four suspend frames. With C1 48 B more than the old form remain: a slice
of the content (88 B), because head and content came in one chunk and the link keeps a share of it. A caller on a dispatcher that runs after the
connection's turn gets the same slice (measured with C1; the guess had been that it would not).
Rig: Apple silicon desktop Mac, JDK 21. Not measured: time, a real network, Android, Apple native, JS, wasm.

## 2026-12-22 a11/api-ksp: a receive loop with a value-class route costs 0 bytes a message

`api-ksp` writes one inline loop for each pair of route value and message (`readEach { id, reading -> }`). The route text is read in
place (a checked decimal parse, no String, no object) and a value class around a `Long` is built and used inside the inline block, so
nothing is boxed. `ReceiveLoopsAllocationTest` generates the loop, runs it from a thread-bytes counter and subtracts an empty loop: 100000
messages cost 0 bytes more, on C2 and on C1 only (`:api-ksp:testC1`, `-XX:TieredStopAtLevel=1`), so it is the compiler's doing and not
escape analysis. The message object itself is the codec's (the test's stub returns one shared instance), so the number is the loop alone.

## 2026-12-22 a11/api-ksp: a plain success as a result costs one `Success` object over the `Outcome` call, nothing more (a11/assemble merge 121b05137 -> this branch)

`GeneratedGetAllocationTest` (`:http-json:jvmAllocationTest`, and `jvmAllocationC1Test`, C2 off) measures the generated GET once warm, in bytes of garbage a call on one thread: the `Outcome<Item>` method, then the same call as an `HttpResult<Item>`, 8 rounds of 2000, the smallest round.

| call | `Outcome` (before results existed) | `HttpResult`, results with heads (365c120d3 .. 0c548c9a0) | `HttpResult`, this branch |
|---|---|---|---|
| JSON `Item`, C2 | 800 B | 840 B (+40) | 816 B (+16) |
| JSON `Item`, C1 | 800 B | 840 B (+40) | 816 B (+16) |
| `Unit` (204), C2 | 200 B | 240 B (+40) | 216 B (+16) |
| `Unit` (204), C1 | 200 B | 240 B (+40) | 216 B (+16) |

The +40 was a `ResponseHead` (24 B) made for every answered call whether or not it failed, and the `Success` (16 B). A success now builds only its `Success` (value and status); the head is made for a failure, for a call that asks for `WithHead`, and for an interceptor's own answer. C1 and C2 agree, so no byte hides behind escape analysis. The test pins `HttpResult` at most 24 B over the `Outcome` call. A failure costs more by design (head, content copy up to the cap) and is not measured here.
Rig: Apple silicon laptop, JDK 25 (Temurin), one thread, a scripted origin on the virtual transport (no real socket). Not measured: Android, Apple native, Kotlin/Native Linux, JS; failure results; a JSON body encoder path.

## 2026-12-22 a11/offline-pass: an offline pass costs what is due in it, not what is queued (new code, no old side)

One operation due every millisecond, each pass asking it and dating it again: 1.0 asks a pass with 100, 1 000 and 10 000 queued;
33-40, 60-82 and 112-171 ns a pass (two runs in one process, median of 9 rounds of 100 000 passes each). The queued operations with a time are a
binary heap by slot, so the growth is its depth and the cache. The count (one ask, whatever is queued) is a test
(`OfflinePassTest.aPassAsksWhatIsDueHoweverMuchIsQueued`); the times are not.
Rig: Apple silicon desktop Mac under other load, JDK 21, the in-flight table alone (no session, store or clock). Not measured: the online
path's time; its allocation gates are unchanged.

## 2026-12-22 a11/idle-lane-memory: a waiting read on a TCP link holds no chunk, staging and tables are made at first use, the idle chunk memory goes back after 5 s without a read (a11/assemble 97aa0e7f7 -> this branch)

Perf: idle heap per connection, slope 1,000 -> 10,000 connections (`:tcp:retainedMemoryTest`, the same harness on both sides: a session machine that keeps nothing, coroutine debug off): plain session 51,941 -> 9,457 B, TLS session 58,450 -> 15,769 B; bare TCP connection 4,313 -> 4,322 B and bare TLS connection 9,358 -> 9,353 B (no change: a connection with no pump holds none of this). Clear (one run each, the sides differ by 5x).
Perf: the lane's cost of a read turn, 512 B messages, no I/O (single thread, min of 9 rounds of 50,000, six interleaved runs): 140 -> 154 ns (+13 ns, +9%); 64 KiB messages 17.1 -> 16.7 us (parity). Cause: a lent chunk is counted in and out (two atomic read-modify-writes), the gate between a taking read and the idle trim is one compare-and-set, and the pool answers `canLend` from two loads. Who else can touch the chunk: a slice kept by a handler is released from any thread (so the in-and-out count is atomic), and the reading coroutine and the lane's trim run on different threads (so the gate is). Plain fields would be wrong there.
Perf: end to end, `PumpLoadBench` (accepted connections on one pump thread, echo, server CPU and allocation per message), laptop under other agents' load (15 - 40), six and ten interleaved rounds, medians; the ranges overlap in every row, so none is clear: 1 connection 128 B 26.0 -> 26.2 us CPU, 64 KiB 46.8 -> 48.4 us (second run 82.3 -> 81.4); 1,000 connections 128 B 34.7 -> 35.3 us (+1.6%), 64 KiB 61.2 -> 73.3 us (first run) and 93.0 -> 95.6 us (+2.8%, second run, head worse in 7 of 10 rounds). Allocation a message at the server: 2,339 -> 2,337 B (128 B), 4,023 -> 3,998 B (1 connection, 64 KiB), 4,643 -> 4,087 B (1,000 connections, 64 KiB); the hot path of the lane stays at 0 B (`DriverLaneAllocationTest` has a case for the lazy TCP read, `jvmTest` and `jvmAllocationC1Test`, exact). The 13 ns are 0.04% of a message's 30 us; the laptop could not show a difference that small, and the 1,000 x 64 KiB rows are where its load moved the numbers most.
Rig: Apple silicon laptop (benchmarks) and desktop (retained memory, lane microbench), JDK 25, loopback; base `97aa0e7f7`, new `3b352f9a1`. Not measured: Linux, Android, TLS server rows of the pump bench, the effect of the 5 s trim on a connection with a 5 s request period.

**The idle delay.** `IdleMemory.KEPT_NANOS` = 5 s, no public option. A request/response connection, a UI's think time and a keep-alive burst all read again within 5 s and keep their chunk, so they take and give back nothing per message; a connection idle for longer holds nothing, so a fleet of idle connections shrinks within seconds of going quiet. The lane arms one `trimAt` once its chunks are home and nothing is read (after the first read, then again after the next read once trimmed); the driver's timer fires at it, and a fire that finds a read since then arms only the rest (`lastReadAt + 5 s`), so there is one timer a quiet period, never one a message. Virtual-time tests (`WaitingReadHoldsNothingTests`): busy for 60 s never frees (1 allocation, 0 frees), idle frees once and the lane then asks for no timer, busy again allocates once more, an early fire arms the rest, a read waiting while the trim fires takes its chunk afterwards.

**Why the gates moved.** The retained-memory gates were set on 2026-12-11 (plain TCP client 3.5 KB, measured 2.8 - 2.9 KB, with coroutine debug on). The same test, debug on, on other commits: v5.0.0-alpha07 3,367 B, alpha09 4,817 B, alpha10 (`a10/assemble`) 5,093 B, `a11/assemble` 5,035 B, this branch about 5,040 B; with debug off (as the task runs now) 4,313 / 4,322 B. So the growth is alpha07 -> alpha09 (+1.45 KB) and alpha09 -> alpha10 (+0.3 KB), nothing in alpha11 or here. Class diff alpha07 -> alpha09 per connection: AtomicReference +18 objects (+288 B), `TcpReads` +1 (+152 B), AtomicLong +6 (+144 B), `SeatTask` +2 (+128 B: eight seat tasks became ten, each with an inbox item holding an AtomicReference), `Recorded` +2.8 (+90 B), `int[]` +1 (+87 B), AtomicInteger +5 (+80 B), AtomicBoolean +5 (+80 B): the unsent-limit rule's counters, the typed read bundle and the loop's reusable inbox items. alpha09 -> alpha10: three `byte[]` (+240 B). None is lazy today; the seat tasks' inbox items (10 AtomicReference, 320 B of tasks) could be made when a task is first submitted (open question, in the report). The gates are the values measured now plus about 13%, with the reason in the test file.

**What a session still holds above its bare connection (+5.1 KB, plain; target 2 KB), per connection, from the class histogram:** AtomicReference +10 objects 160 B; `long[]` x3 352 B (two raw-handle tables of the lane, 48 B each, and the session loop's); `Object[]` +190 B (the chunk pool's table, now 32 references); the pump's three parked coroutines: DispatchedContinuation x6 288 B, CancellableContinuationImpl x4 192 B, ChildHandleNode x5 160 B, CombinedContext x6 144 B, SignalWait continuations x3 120 B, `SocketTransport$run$2` 112 B (about 1 KB); AtomicInteger +12 192 B; `DriverLane` 240 B; ArrayList x8 192 B (the lane's four lists and two staging view lists); `Session` 152 B and its loop 120 B; `Driver` 88 B; `Staging` x2 80 B. Cheap and taken: the pool table at two levels (-200 B), staging and chunk tables at first use (this branch). Not cheap: the three parked coroutines (about 1 KB) are the pump's design (lane, reader, writer); going below 2 KB needs the reader and writer to share one parked coroutine or a callback-driven pump for idle sessions, a design change that is the owner's to decide.

## 2026-12-21 b5/alloc-load-flakes: the JDK selector's 16 B box per ready event above descriptor 127 is a known cost; the allocation gates no longer measure how many descriptors their JVM holds (6b99a7c09 -> this branch)

`TcpSuspendHandlerAllocationTest` failed once under load with 31,648 B over 2,000 echoes on the loop thread, 0 expected: 16 B an echo in every window, `Integer.valueOf` from `KQueueSelectorImpl.processEvents` (JFR allocation samples, 1,567 on the io-loop threads). The JDK's selector (epoll, kqueue, wepoll alike) keys its channels by `Map<Integer, SelectionKeyImpl>` and boxes the descriptor on each ready event; `Integer` caches only up to 127. A test JVM holding more descriptors than that (more of them while earlier tests' sockets are still closing, as under load) paid it on every echo. The allocation tasks now run with `-XX:AutoBoxCacheMax=65536` so a gate measures our code; `jvmAllocationTest` also no longer inherits jvmTest's `core.loop.guard` sampler thread.

Known cost, not removed: a server with more than 127 open descriptors pays 16 B (a wait's box) to 48 B (a write ready's three boxes) per event inside the JDK selector. It is pinned in CI without the flag by `:tcp:jvmAllocationNarrowCacheTest` (SeatAllocationTest's two high-descriptor tests: 8,192 B a round of 512 read waits, 48 B a write ready). What removes it: our own readiness calls (epoll / kqueue through tcp-natives, see tcp-natives-own-library), which never box a descriptor; or running below descriptor 128, which a server cannot promise.

Perf: `Http2AllocationTest.aWriteThatWaitsForTheWindowCostsOnlyWhatASuspendedCallCosts` is 240 B a write that waits in every window (7 objects, listed in the test), not 216: the 216 was the last window, where the writer ended and its final write did not wait again. The writer now outlives the windows. 30 runs in a row green under load for both gates.
Rig: laptop-class Mac Studio (Apple silicon, 36 CPUs, other builds running), JDK 25 (Zulu) for :tcp and JDK 21 (Temurin) for :http. Not measured: Linux and Windows (Windows boxes on every event by itself, as `AllocationWindows.selectorBoxing` says).

## 2026-12-21 a11/h2-exchange-memory: one staging pool for all the stream pipes of an HTTP/2 connection, not one per stream (a10/assemble 6b99a7c09 -> this branch)

Every stream's pipe made a `ChunkedReads`, whose `Staging` made a `BufferPool` over the transport's factory whenever that factory is not itself a pool (a test's `managed()` memory, any user-injected plain factory, the buffer-seat wrapper an observed connection puts around the factory). A `BufferPool` is 64 slots, each a `Slot` and an `AtomicLong`, plus two stacks of atomics for each size class: about 4.7 KB made and dropped for each exchange. It was the "body pipe" cost; the header arena is the smaller part. When the factory is `BufferPool.io` (the default) none of it was made, so a default-configured connection never paid it.

`PipeMemory` (internal, one a connection, owned by `ServedCore` / `Http2Core`) hands the pipes a `PoolBackedMemory` over the injected factory: its pool is made when a stream first takes a joined-frame buffer (`Staging` now names the pool at its first take, `Staging.Life.Backed`), is shared by every stream of the connection, keeps at most 4 idle buffers, and is trimmed when the connection ends. A pool or `PoolBackedMemory` factory is used as it is.

Allocation of one exchange, JFR `ObjectAllocationSample` (throttle 1,000,000/s, 16,400 exchanges, shares of the samples scaled to the measured total; sampled, so each line is about +-100 B), server, base: 8,226 B
- stream's staging `BufferPool`: `BufferSlots$Slot` 1,972, `AtomicLong` 1,985, `Slot[]` 567, `BufferSlots` 142, pool object ~90 = ~4,750 (`BufferSlots.<init>` via `Staging.ownPoolOver` via `ChunkedReads.<init>`)
- request head's `FieldList` (arena `byte[]` + `HeapJvmBuffer` + `HeapByteBuffer` wrapper + start/end `int[]`s + names list): ~700 (`ServerRequestView.toHead`)
- `OutcomeWrites` (`Semaphore` segment + `Object[]` of the sends) ~330; `Signal` (`AtomicReference` + 2 lambdas, 3 per pipe) ~430; `PieceQueue` first chunk `long[32]` + spares ~250; `PieceSource` arrays + object ~270; the rest of the lane, pipe and handler objects ~1,500
Client base 7,994 B: the same pool ~4,750, `FieldList` of the response head ~700, `Ask.Open`, `StreamLane`, `Ref$ObjectRef`, response and call objects.

After, server 3,739 B (JFR run) / 3,832 B (gate, C2) / 3,888 B (C1); client 3,523 B (JFR run) / 3,600 B (gate, C1 and C2). Left, server: `FieldList` ~700, pipe objects (`TunnelPipe`, `PieceSource`, `ChunkedReads`, `ReadTurn`, `HeldChunk`, `PieceInbox`, `PieceQueue`) and their ~35 atomics ~1,900, handler coroutine and head objects ~1,100.

Not reused, and why: the `FieldList` and the pipe objects are handed to the handler (`request.head.fields`, `request.body`), which may keep them past its return; a reused list or pipe would show a late reader the next exchange's fields or bytes, and no check short of a per-exchange handle (which allocates what it saves) tells them apart. With a pooled factory the arena already goes back to the pool at `release()`. The pipe is left per stream.

Idle connection: the connection's last stream to close (handler returned, response closed) empties the pool of its buffers, and the connection's end does too; the pool object stays. A connection whose streams never joined holds 125 B (the `PipeMemory` and its stream counter) more than before; one that joined holds 3,526 B (the pool's slot and counter structure), and 14,059 B before this follow-up (its 8 KiB buffer was kept); on `BufferPool.io` it holds about 40 B. Before the branch it was 0 B, each stream's pool dying with the stream. Pinned in `Http2PipeMemoryTest` (160 B and 3,700 B). Dropping the pool object too is not done: a raw buffer must go back to the pool it came from (the pool counts raw takes and releases and throws on a foreign release), and a reader that outlives its stream's release can give back after the last stream closed, so swapping the pool at zero streams would make that give-back foreign; making it safe needs a take/give hook on `PoolBackedMemory` so the connection knows nothing is out, which is an internal API change not made here.

Sequential exchanges that each join (`Http2ServerJoinAllocationTest`, a request after a request, 2 pieces of 64 B read with `atLeast` 128): base 12,768 B (the stream's pool plus its 4 KiB buffer), this branch 8,384 B; the joined buffer (about 4.1 KB) is allocated again for each, because the last stream's close freed it. Keeping it between requests would make the case about 4.3 KB but leaves 8 KiB-class buffers on every idle connection that ever joined; idle memory decides, so it is freed.

Perf: `Http2ServerAllocationTest.anExchange...` 8,226 -> 3,832 B C2, 8,248 -> 3,888 B C1 (pinned 8,704 -> 3,920); `Http2AllocationTest.anExchange...` 7,994 -> 3,600 B C2 and C1 (pinned 8,192 -> 3,632); clear (deterministic byte counts).
Rig: Apple silicon desktop Mac, JDK 25 (Zulu), 464 exchanges a window, best of the windows; base a10/assemble 6b99a7c09. Not measured: time per exchange (no throughput A/B for an allocation change), native targets (the pipes are common code; the K/N allocation count was not taken), a real socket.


## 2026-12-21 a11/accepted-one-pump: an accepted connection's pump takes turns on one view of the shared pool (b273dd2b7 -> 35976d527)

**Change.** `AcceptedTransport` runs its pump through `onOnePumpThread`, as `SocketTransport` has since 1d8ef0e0c. That commit measured an HTTP client and changed the
dialled side only; no decision kept the accepted side apart. One line in common code, so every platform has it (Node and wasm have one thread and
change nothing). It reaches sessions run on `accepted.transport(config)` on `Dispatchers.Default` or `IO`. HTTP/2's server is not affected: it already pumps on such
a view (`pumpOf`).

**Threads.** A view is not a thread: the server had 24 live threads at most (plain) with 1000 connections pumped this way and 22 before; TLS 33 and 37. Heap a
connection, median: 48.7 KB against 47.9 and 48.3 (plain, 1000), 53.6 KB against 53.2 and 53.9 (TLS). A machine's code runs on a worker of the shared pool before and after;
steps of one pump no longer run at once, and may still move to another worker between turns. A pump that blocks holds one worker, before and after.

**Harness.** `PumpLoadBench` (tcp, jvmTest): server in a process of its own on 4 pinned CPUs of a Linux x86 desktop, loopback, JDK 25; client on 4 others, one virtual thread
a connection, one message out at a time, every connection open before timing. `mixed`: every tenth message holds the pump for 1 ms (`mixedwork` are those messages,
`mixed` the others; CPU over both). 8 rounds, order rotated and reversed, 3 s a cell after 1.5 s of warm-up. `spread` (before) ran twice a round: its columns are
the median [min-max] of all 16, and the change is one pump against the mean of the round's two, median over rounds; in brackets the second `spread` run against the first (A/A).
A bulk latency is how long a write waited for room.

| cell | CPU ns/B spread | one pump | change (A/A) | p50 us spread | one pump | p99 us spread | one pump | change (A/A) | p99.9 us spread | one pump |
|---|---|---|---|---|---|---|---|---|---|---|
| plain 1 conn echo 128 | 592 [377-781] | 255 [179-327] | -62% (-17%) | 205 [146-261] | 189 [133-250] | 416 [297-926] | 356 [294-724] | -14% (-5%) | 644 [585-5410] | 793 [617-1552] |
| plain 1 conn echo 4096 | 19.8 [12.8-26.7] | 8.79 [6.4-11.9] | -56% (-9%) | 220 [149-290] | 211 [165-277] | 426 [298-1178] | 405 [343-597] | -3% (-8%) | 649 [593-4199] | 693 [629-1080] |
| plain 1 conn echo 65536 | 2.37 [1.83-3.01] | 1.05 [0.886-1.39] | -53% (-12%) | 343 [284-432] | 328 [285-415] | 604 [528-1566] | 612 [498-704] | -4% (-1%) | 1034 [841-5552] | 1239 [951-1368] |
| plain 1 conn bulk 128 | 2.42 [2.12-3.74] | 1.38 [1.16-1.75] | -42% (-8%) | 0.2 [0.2-0.3] | 0.2 [0.2-0.2] | 2.1 [1.7-3.2] | 2.4 [1.7-2.8] | +3% (-15%) | 8.8 [6.4-12.8] | 9.9 [6.1-13.2] |
| plain 1 conn bulk 4096 | 0.424 [0.379-0.535] | 0.26 [0.239-0.328] | -37% (+1%) | 0.3 [0.3-0.4] | 0.3 [0.3-0.4] | 5.85 [3.7-9.9] | 5.1 [3.4-8] | -15% (-27%) | 569 [462-725] | 583 [560-717] |
| plain 1 conn bulk 65536 | 0.431 [0.375-0.505] | 0.272 [0.234-0.321] | -34% (-4%) | 6.45 [5.6-7.8] | 6.85 [5.7-8.7] | 645 [604-1582] | 682 [608-1647] | +4% (-2%) | 951 [782-2111] | 987 [832-2281] |
| plain 100 conn echo 128 | 95.5 [88.7-137] | 95.4 [85.0-120] | -2% (-3%) | 426 [386-628] | 454 [386-574] | 1055 [873-3811] | 1250 [861-1820] | +6% (-3%) | 1836 [1528-6647] | 1932 [1496-5186] |
| plain 100 conn echo 4096 | 5.07 [4.74-6.84] | 5.03 [4.47-6.83] | -3% (-4%) | 684 [625-1382] | 708 [630-1033] | 2244 [2142-5121] | 2323 [2060-2861] | -1% (-3%) | 3811 [3255-9722] | 3817 [3373-4511] |
| plain 100 conn echo 65536 | 1.49 [1.35-1.86] | 1.33 [1.2-1.73] | -12% (+4%) | 2355 [2065-4829] | 2433 [2229-3331] | 9623 [8477-19000] | 6749 [5928-8614] | -32% (+7%) | 14010 [12732-28973] | 11207 [9590-12475] |
| plain 100 conn bulk 128 | 1.59 [0.806-1.83] | 1.35 [1.06-1.67] | -12% (-2%) | 0.3 [0.2-0.3] | 0.3 [0.2-0.3] | 2.7 [1.4-3] | 2.5 [2.1-4.2] | +2% (-2%) | 16.6 [12.0-22.1] | 15.4 [12.1-26.2] |
| plain 100 conn bulk 4096 | 0.565 [0.516-0.831] | 0.605 [0.509-0.693] | +4% (-3%) | 0.5 [0.4-0.5] | 0.5 [0.4-0.5] | 15.6 [13.3-22.9] | 17.4 [14.2-21.9] | +9% (-11%) | 21046 [6988-53085] | 15618 [9310-24707] |
| plain 100 conn bulk 65536 | 0.558 [0.517-0.719] | 0.548 [0.522-0.986] | -4% (-3%) | 11.3 [10.2-13.8] | 12.6 [11.7-14.5] | 33367 [28357-52658] | 32968 [27189-58880] | -9% (-1%) | 75275 [64679-126233] | 103211 [64964-130058] |
| plain 100 conn mixed 4096 | 29.5 [28.1-33.2] | 27.5 [26.7-31.0] | -5% (-4%) | 2117 [1862-3452] | 2716 [2441-3397] | 14205 [12973-16664] | 7662 [6870-11401] | -46% (-3%) | 21032 [19144-24596] | 11036 [9926-20604] |
| plain 100 conn mixedwork 4096 | 29.5 [28.1-33.2] | 27.5 [26.7-31.0] | -5% (-4%) | 3185 [2909-4706] | 3792 [3416-4432] | 15626 [14164-17753] | 9156 [8426-12803] | -42% (-1%) | 22630 [20019-25094] | 12092 [11095-20968] |
| plain 1000 conn echo 128 | 224 [189-396] | 141 [119-169] | -36% (-6%) | 6613 [5875-15017] | 4754 [3964-5925] | 22093 [19438-46537] | 11073 [9090-12121] | -51% (-6%) | 29618 [26044-63288] | 16373 [14051-19959] |
| plain 1000 conn echo 4096 | 9.54 [8.67-13.5] | 6.9 [6.15-8.05] | -31% (-3%) | 9717 [9011-17675] | 7502 [6541-8813] | 28872 [26816-45304] | 17514 [13514-22793] | -43% (+1%) | 40119 [36412-63939] | 23662 [17748-42032] |
| plain 1000 conn echo 65536 | 2.15 [2.01-3.08] | 1.69 [1.51-2.11] | -28% (-2%) | 31954 [29846-57147] | 28859 [24671-34147] | 91564 [85934-159599] | 57584 [46086-69106] | -41% (-1%) | 114956 [107203-195821] | 71902 [55110-94614] |
| plain 1000 conn bulk 128 | 1.75 [1.21-2.01] | 1.38 [1.22-1.57] | -22% (+8%) | 0.3 [0.2-0.3] | 0.3 [0.2-0.3] | 2.5 [2-3] | 2.75 [2.2-3.1] | +13% (+13%) | 16.0 [10.7-20.0] | 17.6 [13.2-18.9] |
| plain 1000 conn bulk 4096 | 1.32 [0.893-1.63] | 0.76 [0.656-0.804] | -43% (+23%) | 0.5 [0.5-0.5] | 0.4 [0.4-0.5] | 46.0 [24.8-54.7] | 27.6 [22.6-36.0] | -35% (+13%) | 300044 [242282-570721] | 288551 [197005-346725] |
| plain 1000 conn bulk 65536 | 1.37 [0.903-1.54] | 0.785 [0.742-0.884] | -41% (+10%) | 11.2 [10.9-14.6] | 11.6 [11.2-13.6] | 372772 [327602-702561] | 311487 [286397-339833] | -17% (+1%) | 2291917 [739287-2756893] | 776983 [717374-824860] |
| plain 1000 conn mixed 4096 | 32.9 [31.8-38.2] | 28.8 [27.8-30.1] | -13% (+1%) | 30212 [28567-35871] | 28937 [23228-31790] | 94758 [88335-111643] | 51943 [46556-77617] | -44% (-3%) | 131516 [125519-157992] | 59677 [52453-136539] |
| plain 1000 conn mixedwork 4096 | 32.9 [31.8-38.2] | 28.8 [27.8-30.1] | -13% (+1%) | 31310 [29376-36692] | 37258 [32399-42726] | 97543 [89194-113643] | 53236 [44441-81314] | -43% (-2%) | 132901 [125894-159215] | 66778 [46510-136867] |
| tls 1 conn echo 128 | 655 [465-1119] | 311 [233-540] | -45% (-12%) | 205 [180-290] | 199 [170-266] | 438 [326-574] | 468 [351-757] | +13% (-0%) | 782 [649-1511] | 970 [655-1691] |
| tls 1 conn echo 4096 | 21.4 [16.9-28.9] | 10.3 [7.45-16.6] | -51% (+2%) | 212 [181-299] | 193 [172-306] | 458 [335-677] | 468 [320-705] | +15% (-5%) | 769 [673-3570] | 771 [673-2553] |
| tls 1 conn echo 65536 | 4.5 [3.6-5.95] | 1.92 [1.79-2.68] | -53% (-2%) | 403 [325-513] | 351 [316-450] | 747 [617-1123] | 665 [568-2424] | -12% (+10%) | 1434 [1082-3492] | 1311 [1100-6501] |
| tls 1 conn bulk 128 | 6.5 [5.85-7.28] | 4.96 [4.74-5.28] | -24% (-2%) | 0.5 [0.5-0.6] | 0.5 [0.5-0.5] | 4 [3.4-5.6] | 3.85 [3.6-4.4] | -8% (-12%) | 12.2 [8.2-24.4] | 9.9 [7-13.3] |
| tls 1 conn bulk 4096 | 1.11 [0.872-1.47] | 0.524 [0.494-0.75] | -46% (-3%) | 1.1 [1.1-1.6] | 1.1 [1.1-1.3] | 10.4 [6.2-30.2] | 8.1 [5.5-26.9] | -24% (-13%) | 509 [46.8-986] | 28.0 [20.8-79.1] |
| tls 1 conn bulk 65536 | 0.954 [0.801-1.33] | 0.469 [0.425-0.67] | -49% (+4%) | 17.6 [14.8-30.6] | 17.0 [15.1-29.9] | 891 [115-1366] | 589 [126-919] | -29% (+12%) | 1499 [788-2152] | 917 [351-1461] |
| tls 100 conn echo 128 | 145 [122-219] | 112 [104-156] | -18% (+13%) | 532 [446-754] | 453 [419-628] | 1524 [1094-3865] | 1074 [961-1599] | -19% (+25%) | 4089 [2224-6654] | 2187 [1718-4283] |
| tls 100 conn echo 4096 | 7.79 [6.36-11.2] | 6.19 [5.76-7.96] | -15% (+8%) | 879 [725-1223] | 735 [672-1028] | 2686 [2180-5444] | 2343 [2066-3375] | -14% (+3%) | 4810 [3999-9750] | 3934 [3554-6567] |
| tls 100 conn echo 65536 | 3.06 [2.64-4.16] | 2.11 [2.05-2.55] | -29% (+8%) | 3307 [2512-5456] | 3732 [3447-4403] | 20873 [16434-26698] | 10776 [9118-11852] | -49% (+6%) | 28574 [20517-35454] | 14483 [12144-18984] |
| tls 100 conn bulk 128 | 5.66 [5.25-6.67] | 5.28 [4.85-5.94] | -6% (+4%) | 0.65 [0.6-0.7] | 0.6 [0.6-0.7] | 4.25 [3.3-6.2] | 4.4 [3.9-5.5] | +7% (+5%) | 20.9 [13.5-29.1] | 18.3 [15.4-25.1] |
| tls 100 conn bulk 4096 | 1.03 [0.966-1.82] | 0.835 [0.793-1.92] | -19% (+4%) | 1.4 [1.2-1.7] | 1.6 [1.6-1.7] | 16.8 [12.8-32.9] | 18.1 [14.8-68.4] | +18% (+2%) | 1296 [1082-7693] | 869 [600-99780] |
| tls 100 conn bulk 65536 | 0.975 [0.864-1.22] | 0.745 [0.717-0.991] | -23% (+7%) | 23.7 [20.5-26.4] | 24.6 [23.9-26.3] | 2061 [1586-22990] | 1434 [1151-70490] | -35% (+10%) | 452994 [131176-673891] | 220379 [80216-386098] |
| tls 100 conn mixed 4096 | 34.1 [31.9-38.9] | 29.0 [28.0-29.7] | -14% (-0%) | 1697 [1427-2760] | 2760 [2586-3350] | 18090 [15125-20464] | 8287 [7497-8764] | -55% (-1%) | 26266 [22416-34053] | 11272 [10195-15610] |
| tls 100 conn mixedwork 4096 | 34.1 [31.9-38.9] | 29.0 [28.0-29.7] | -14% (-0%) | 2736 [2521-3954] | 3795 [3641-4457] | 19726 [17625-22527] | 9473 [9229-11255] | -52% (-5%) | 27618 [24379-37427] | 12637 [11291-16848] |
| tls 1000 conn echo 128 | 305 [239-582] | 172 [154-182] | -45% (+3%) | 8927 [7989-17165] | 5858 [5187-6328] | 30157 [24736-65785] | 12545 [10847-15654] | -59% (+3%) | 41418 [33382-98646] | 18268 [13948-23397] |
| tls 1000 conn echo 4096 | 12.8 [11.3-22.0] | 8.08 [7.48-8.72] | -36% (+0%) | 12226 [10957-21601] | 8522 [7903-9808] | 41839 [34797-75520] | 18625 [17094-20358] | -55% (+1%) | 58014 [48227-100402] | 25244 [23946-28455] |
| tls 1000 conn echo 65536 | 3.64 [3.41-5.75] | 2.4 [2.29-2.7] | -35% (+4%) | 55930 [51189-91734] | 40379 [37648-44313] | 125826 [113474-221122] | 66242 [52522-78184] | -51% (+4%) | 152282 [134477-270233] | 88012 [64308-106477] |
| tls 1000 conn bulk 128 | 5.73 [5.26-8.27] | 5.27 [4.92-5.65] | -8% (+3%) | 0.7 [0.6-0.7] | 0.6 [0.6-0.6] | 4.55 [3.8-5.3] | 4.65 [3.6-5.5] | +3% (+16%) | 19.5 [13.4-49.8] | 19.8 [15.7-23.9] |
| tls 1000 conn bulk 4096 | 2.07 [1.75-2.59] | 1.12 [1.08-1.39] | -45% (+4%) | 1.65 [1.5-1.9] | 1.6 [1.6-1.7] | 67.0 [44.4-90.4] | 39.8 [39.0-50.4] | -38% (+9%) | 304315 [243734-849656] | 329636 [306911-519706] |
| tls 1000 conn bulk 65536 | 2.13 [1.88-2.98] | 1.14 [1.1-1.35] | -45% (+2%) | 28.1 [26.7-30.7] | 26.6 [25.9-29.1] | 312608 [276192-882645] | 349993 [320852-701298] | +7% (+10%) | 3558028 [2605322-3743972] | 1468242 [938807-1792756] |
| tls 1000 conn mixed 4096 | 36.4 [34.0-42.5] | 30.6 [30.0-32.4] | -15% (-0%) | 33660 [31306-39337] | 24138 [18507-31176] | 106349 [96366-129905] | 69462 [50131-103380] | -31% (-2%) | 145445 [135023-179028] | 77631 [54927-114208] |
| tls 1000 conn mixedwork 4096 | 36.4 [34.0-42.5] | 30.6 [30.0-32.4] | -15% (-0%) | 34763 [31795-40232] | 45828 [32610-54152] | 108240 [98038-130614] | 72546 [51852-112510] | -29% (-3%) | 147944 [134481-178428] | 78778 [55598-117056] |

Throughput, change (A/A): 1000 connections plain echo +54% / +39% / +31% for 128 B / 4 KiB / 64 KiB (+6 / +1 / +2), bulk -3% / +109% / +123% (-2 / -19 / -9); TLS echo +79% / +57% / +55%
(-3 / 0 / -3), bulk +4% / +70% / +110% (-5 / -4 / +12). 100 connections: plain -4% to +11%, TLS +5% to +35%.

**Better beyond every `spread` round:** CPU per byte in all 12 one-connection cells; p99, p99.9 and CPU in every 1000-connection echo and mixed cell; p99 in both 100-connection mixed cells.
Flat: plain 100 connections at 128 B and 4 KiB.

**Worse:** the MEDIAN of the mixed run, in every round or all but one. 100 connections: messages with no work 2.12 -> 2.72 ms plain (+29%) and 1.70 -> 2.76 ms TLS (+60%), messages with work
+17% and +40%; 1000 connections: messages with work 31.3 -> 37.3 ms (+17%) and 34.8 -> 45.8 ms (+36%), the others -6% and -26%. In the same runs p99 falls 29-55% and p99.9
44-57%. A likely reason, not measured: spread over the pool, short steps get ahead of waiting pumps, which gives a low median and a long tail; a view queues them in turn. Also
leaning up inside the range: p50 of a TLS bulk write at 100 connections (1.4 -> 1.6 us, 23.7 -> 24.6 us), and p99 of one TLS connection's 128 B and 4 KiB echo (+13%, +15%; higher in 6 of 8 rounds).

**Client.** The 8 rounds ran with a virtual thread a connection; the committed client uses an executor's plain threads, as the test sources also run on JDK 17. Checked with it, 3
rounds plain at 4 KiB: 1000 connections echo p99 -43%, CPU -38%, throughput +38%; mixed p99 -51%, its worked messages' median +17%; 100 connections mixed p99 -53%, median +16%.

**Tests.** `AcceptedPumpTests` (common) forces a read step and a write step to be runnable together, each holding its thread until the other is inside: 2 inside at once before, 1 after.

## 2026-12-21 a11/tcp-bytelink: the copy between a TCP seat and the session pump: REJECTED as a step of its own; what costs is the accepted pump's thread hand-offs (a11/assemble 358d404f6)

**Question.** `ByteStreamLink` (`SocketTransport.kt`) copies each scoped read into the pump's chunk. Is that copy worth a link that has the
seat's channel read straight into the chunk (and TLS unwrap into it), on every engine?

**Harness.** `LinkReadBench` (tcp, jvmTest): the server is a process of its own, so CPU, allocation and samples are its alone; one connection,
a blocking client, an echo (the body kept and linked on) and a sink. Linux x86 desktop, loopback, JDK 25, client on 4 pinned CPUs and server on 4 others.
Arms: `base` as shipped; `copyN` with N more copies of every read; on a bare seat `seatcopy` (read, copy) and `direct` (the channel
reads into the pump's chunk): the same code but for the copy. `onepump` is `base` with the pump's coroutines on one thread at a time.

**Expected before the A/B, from CPU-time samples of the server** (copy into the chunk, share of all its CPU): plain bulk 9.7% (4 KiB writes) and 10.0%
(64 KiB); plain echo 0.6% (128 B), 1.9% (4 KiB), 4.5% (64 KiB); TLS bulk 0.1-0.3% plus 3.0-3.2% for the seat's bytes copied to the ciphertext
buffer; TLS echo 0.2-1.7% plus 1.2-2.1%. So at most a tenth of a plain bulk receiver's CPU, and nothing at 128 B. The system call of the read is half of bulk. (The
128 B bulk recording came out empty: its reads are the 64 KiB ones of the 4 KiB cell.)

**A/B, plain, server CPU per byte (ns), median [min-max] of 12 interleaved rounds, 3 s a cell after 2 s of warm-up:**

| cell | base | seatcopy | direct | onepump |
|---|---|---|---|---|
| bulk 4 KiB | 0.484 [0.399-0.639] | 0.481 [0.409-0.597] | 0.447 [0.390-0.641] | **0.353** [0.306-0.473] |
| bulk 64 KiB | 0.442 [0.379-0.588] | 0.402 [0.364-0.527] | 0.381 [0.357-0.478] | **0.280** [0.261-0.379] |
| echo 4 KiB | 23.6 [14.4-42.0] | 17.9 [12.0-32.4] | 17.1 [13.1-26.8] | **9.98** [8.15-17.1] |
| echo 64 KiB | 2.12 [1.70-4.13] | 1.93 [1.46-3.18] | 2.11 [1.84-2.91] | **1.04** [0.87-1.67] |

Paired by round, median change of CPU per byte:

| change | bulk 4 KiB | bulk 64 KiB | echo 4 KiB | echo 64 KiB |
|---|---|---|---|---|
| no copy (seatcopy -> direct) | -1.0% (6 of 12 lower) | -3.8% (10 of 12) | +1.1% (6 of 12) | +8.0% (3 of 12) |
| one thread (base -> onepump) | -23.4% (12 of 12) | -34.1% (12 of 12) | -53.5% (12 of 12) | -50.8% (12 of 12) |

Throughput, base -> onepump: +2.7%, -2.5%, +13.3%, +3.3% (paired medians, all inside base's range); p50 of the 4 KiB echo 200.8 -> 173.6 us.
128 B, and one or two more copies plain and TLS (5 rounds): every cell inside base's range except bulk 64 KiB with two more (0.470 -> 0.574 ns/B) and
4 KiB with one or two more (0.499 -> 0.542 / 0.547, inside).

**Verdict: the direct link is not built.** Without the copy nothing clears base's range; the one cell that leans is 64 KiB bulk. Less is won than the
samples promise; a likely reason, not measured, is that the kernel then writes to the chunk's colder memory. `direct` was a prototype with a
view made per read and no cancellation rules; a real one does more work. TLS was not prototyped: its two copies are 2-4% of the
server's CPU, where the TLS engine is 18-49%.

**What to do instead (done in a11/accepted-one-pump, above).** `SocketTransport` pumps a dialled connection on one thread (`onOnePumpThread`); `AcceptedTransport` does not, so
each read of a served connection crosses threads several times. Measured on one connection only: many connections and a p99 under load are owed first.

**Kept from this work: a kept body is written from its own memory** (`KeptSlice` is a `BufferWrapper`). `unwrapFully` stopped at the slice, so an echoed or
proxied body was copied to a staging buffer and lost its gather with the header. Old -> new, 5 rounds: echo 64 KiB 3.282 [3.177-3.762] -> 2.850
[2.599-3.916] ns/B and 148.2 [137.1-157.1] -> 162.8 [125.0-171.2] MiB/s; B/op, echo 4 KiB 6516 -> 2403 plain and 11996 -> 7883 TLS. Gate: `KeptBodyWriteTests`
(0 bytes copied, 0 gathers split; 32768 bytes copied before).

## 2026-12-21 b5/quic-read-alloc: a plain read on a session stream makes one 56 B suspend frame, not 72 B plus the stream's own (a10/assemble 609c7bb70 -> this branch)

A session stream's read (`CoreReadSeam.readNext` and `readNextKeeping`) made `CoreReadSeam$next$1`, 72 B: the seam's `next` was one function holding the first-read wait (`openedNow`, a suspend call), the closed-stream check, the place, the park and the answer's mapping, so its continuation carried the locals of all of them (L$0..L$6, I$0, I$1). `next` now looks at the stream without waiting (`openedWithoutWaiting`): an inbox goes by a tail call to `inboxRead`, which has only the park and the answer, so `next` makes no frame at all and `inboxRead`'s is L$0..L$2 and I$0 (56 B). Only an early stream's first read (a handshake to wait for) or a receiver's stream makes the old frame, in `waitedNext`. No local or operand-stack value is held across the park (the call is `val parked = inbox.next(..)` then the answer), which an inline form of the same line was not (it spilled 4 L$ and cost 8 B more). The park itself is unchanged: the same `ReadLend.parked`, watch, epoch and `took`.

The 208 B a read costs, objects of one read (C2 and C1 alike): suspend frame 56, `DispatchedContinuation` 48 (the caller's dispatcher, made by `intercepted()`), `PlainWaiting` 40, the job's `InvokeOnCancelling` node 40, the watch's handler lambda 24. Not trimmed, and why: the lambda as `PlainWaiting` itself is what CoreDefaultsCheck refuses (rules N, W, I, T; the earlier attempt, 462ede693); a per-stream handler cannot name the epoch, and a late cancellation of an old read must never withdraw the next one; the dispatcher wrapper and the job's node are kotlinx's; the frame's three spills are the parameters (`policy`, `want`, the inbox) that Kotlin keeps in a suspend frame while they are in scope, 16 B that a call with no parameters would not carry and a single reader cannot give it without stashing the read's asking in shared fields.

Perf: `WebTransportStreamAllocationTest.aReadOnASessionStreamAllocatesTheCoresReadAndNoMore`, bytes per read of held bytes, C2 (`http3AllocationTest`) and C1 (`jvmAllocationC1Test`) alike: session stream 224 -> 208 (the core's own read 208, so the stream adds 0 B; gate `READ_EXTRA_MAX_BYTES` 16 -> 0). The neutral stream's layers over the core's read 136 -> 120 B (`NEUTRAL_EXTRA_MAX_BYTES` 144 -> 120; 328 B a read in all). New gate `ReadFrameAllocationTests` (`coreAllocationTest`, C2 with `-Xbatch`, smallest of 20 settled rounds, caller thread's allocation counter): a read of held bytes (the echo had arrived) and a read that waits (started, parked, then the echo is written; the window is the start to the park, less an empty coroutine's start), on the seam, the public scoped read and the core's own read. Before -> after, held / waiting: seam 272 / 248 -> 256 / 232; public 264 / 240 -> 264 / 240; core 360 / 304 -> 360 / 304 (the same run alone and after the rest of coreAllocationTest: the 40 B that once differed was the test's own `async` lambda instance, a Function2 that C2 removes or keeps by the JVM's profile; JFR with `-XX:-UseTLAB` showed it as a second `waiting$2$pending$1` in the window only in the full run. The lambda is now made before the window) (the core path was not touched; the test's `QuicByteStream` wrapper is in its window). A held read is gated higher than a waiting one because its window holds the answer's resume through the test's dispatcher. Gates are the measured numbers, exact in every run.
Rig: laptop (Apple silicon), JDK 25 (Zulu), FFM backend; base a10/assemble 609c7bb70. Not measured: the JNI backend and the Linux box for the new gate (the read path is not backend-specific), time per read (no throughput A/B for an allocation change), native targets.

## 2026-12-21 b5/wt-read-outlier: the WebTransport stream read gate counts only rounds run on settled code (22ec2627b -> this branch)

`WebTransportStreamAllocationTest.aReadOnASessionStreamAllocatesTheCoresReadAndNoMore` failed now and then with one round of 336, 344 or 440 B (the core's 208, ours 224) while every other round was 224. Captured with `-XX:-UseTLAB` and JFR (`jdk.ObjectAllocationSample` at its highest rate, every allocation of the test thread with its stack, plus `jdk.Compilation`, `jdk.Deoptimization`, `jdk.ClassLoad` and the round's own `jdk.jfr.Event`): the outlier round holds, besides the read's usual 5 objects (CoreReadSeam$next$1 72, DispatchedContinuation 48, the park lambda 24, InvokeOnCancelling 40, PlainWaiting 40), two `String` 24 + `byte[]` 32 pairs (112 B; 24 + 96 = 120 B in another capture) whose top frame is `kotlin.ResultKt.throwOnFailure` (in another `ReadHoldCell.now`), the method on top of the stack, and a C2 compile (`jdk.Compilation` level 4) of exactly that method runs in the same window. The thread that crosses a method's compile threshold under `-Xbatch` makes the request, and the request charges the method's names to that thread. Not production: the read path is the same objects in every round. Not a deopt, class load or safepoint-driven allocation (none in the window).

The gate now runs its rounds through `settledRounds` (the testkit's refusal of any round during which code was compiled, queued or installed anywhere in the JVM; `JitNotSettledException` if the JIT does not settle in 120 s). It still compares the largest of the counted rounds to the core's largest against the same 16 B; no round is dropped for its size, no bound is widened. The peer now sends until the connection ends (it sent a finite surplus, which uncounted rounds would use up: `PeerFinished` in the first try), its flow control holds it back while nobody reads.

Perf: gate failures in isolated JVMs (`WebTransportStreamAllocationTest.aReadOn...`, the gate's own flags, 10 JVMs at a time, laptop, JDK 25): before 14 of 300 (and 6 of 260, 2 of 250, 1 of 300, 3 of 300 with the capture flags), after 0 of 300 at 20 at a time and 0 of 100 at 10 at a time; JDK 17 launcher before 0 of 300, after 0 of 100. Clear: the failures were a one-round charge, none remain. A counted round still reads 224 / 208 B.
Rig: laptop (Apple silicon, 36 CPUs, other builds running), JDK 25 (Zulu) and JDK 17 (Temurin), `-Xbatch -ea`; base 22ec2627b, new this branch. Not measured: the Linux box (its disk was full), the JDK 17 failure of 440 B seen there, time per round (a round waits until the JIT is idle).

## 2026-12-21 b5/qpack-decode: the QPACK decoder copies a field's value into the section's arena as octets, no String per value (e774c2c76 -> this branch)

The response head decode of b5/qpack-bytes still made a String of every value (a view, a String and its byte array per field) and copied it into the `H3Fields` arena. `QpackDecoder` now reads each line into a `SectionBuilder`: pseudo-header fields stay text (a static entry is an existing object), a regular field's value is copied as octets (a raw literal, a table entry's text) or Huffman-decoded (`Huffman.decode` into the arena itself), checked as UTF-8 there, and charged against the section's size limit as before. The arena is sized from the section's encoded length (a Huffman string decodes to at most 8/5 of it) and grows only when table references expand past it. A name is still a String (a static or dynamic entry's, or a literal name's one String). The message rules (`Http3MessageRules`) now read the arena's octets (names, forbidden octets, edge whitespace, `te`, `connection`-specific fields, `content-length` lists) and take the section, releasing its arena on a refusal. The dynamic table keeps Strings because it is keyed by text; a String is made only where an encoder-stream instruction inserts (one name and one value per `InsertWithNameRef`/`InsertWithLiteralName`, none per `Duplicate`), never per field line of a section. The static-only `decodeReceived` is gone: a server with no table decodes through a capacity-0 `QpackDecoder`, the one decode path.

Perf: Http3HeadAllocationTest, 6-field response head, warm, bytes per head decoded: 928 (f0b22d443, C2) -> 1176-1232 (b5/qpack-bytes, C2) -> 672 (C2); 2032 (b5/qpack-bytes, C1) -> 704 (C1). Request encode unchanged, 184 / 184. Clear: exact counts, every run alike (672 in 6 of 6 runs in the gate's JVM; 704 in 2 of 2 on C1). The gates are now 680 (C2) and 712 (C1), the measured numbers and one 8-byte allocation unit.
Variance: not reproduced on the old code in 10 of 10 isolated runs (5 with the encode test in the JVM, 5 decode only: 1176 each). The 56 B the old gate sometimes added is one object per head (a String and its array), not the one-time compile-request charge `AllocationWindows` takes the smallest window against (that is 56 B in a whole window, not per head): whether C2 scalar-replaces one of the per-value Strings depends on how it inlined the String path, which follows the type profile the JVM's earlier allocation-test classes left. Making no String per value removes the site rather than pinning the profile.
Rig: laptop (Apple silicon), JDK 25 (Zulu), `http3AllocationTest` (C2, -Xbatch) and `jvmAllocationC1Test` (-XX:TieredStopAtLevel=1), 50,000 warm-up and 20,000 measured heads, smallest of 8 windows; base e774c2c76, new this branch. Not measured: time per head, native targets, a head of many more fields.

## 2026-12-21 b5/qpack-bytes: the QPACK static codec reads a field's value as the bytes it is (0bcf448d5 -> this branch)

The move of HTTP/3's heads to the shared `Fields` type made the request encode turn each public field into a String for the codec (a view, a String and its byte array per field). The static codec now takes the section's pseudo-header list and the `Fields`, reads each value in place (`valueBytes`), matches the static table by octets (`QpackStaticTable.indexOfBytes`), measures and writes Huffman from the octets (`Huffman.encodedLength/encode`), and the send-side checks (names, forbidden octets, edge whitespace, well-formed UTF-8, the peer's section limit) read the same octets. A String is made of a value only for the dynamic table, which keys its entries by text. The static-table lookup of the pseudo-header fields no longer builds a key object either.

Perf: Http3HeadAllocationTest, 6-field heads, warm, bytes per head: request encode 696 (f0b22d443, C2) -> 1792 (shapes, C2) -> 184 (C2), 2192 (shapes, C1) -> 184 (C1); response decode 928 (f0b22d443, C2) -> 1192 (shapes, C2) -> 1176-1232 (C2, moves with the JVM profile), 2048 (shapes, C1) -> 2032 (C1). Request encode: clear, exact counts. Response decode: 16 B off by keeping a value's start and end in one array; still 248 B over f0b22d443 (C2) because every value is still decoded to a String before it is copied into the arena (the codec's list-of-fields shape) and the arena is the retained copy; closing it needs a decode straight into the arena, not done here.
Rig: laptop (Apple silicon), JDK 25 (Zulu), `http3AllocationTest` (C2, -Xbatch) and `jvmAllocationC1Test` (-XX:TieredStopAtLevel=1), 50,000 warm-up and 20,000 measured heads, smallest window of the allocation counter; base 0bcf448d5, new this branch. Not measured: time per head, native targets.

## 2026-12-21 b5/qpack-bytes: a WebTransport stream read allocates 208 B on the core and 224 B on a session stream, never 0 (0bcf448d5 -> this branch)

`WebTransportStreamAllocationTest.aReadOnASessionStreamLendsGuardedBytesAndAllocatesNothing` failed once on the C1 lane with 280 B a round. Its "0 B" had never been a read's cost: a round read until a running quota of bytes was taken, a read lends everything held (up to 64 KiB, about twice a round's 32 KB), so every second round made no read at all and the smallest round was that empty one. A run whose rounds each needed a read (the peer a little slower) had a smallest round of one read: 280 B. A read on the core costs 208 B (its suspend frames), on a session stream it cost 280 B (C2 and C1): the stream's own `readNext` frame, a continuation per read, 56 to 72 B, and 16 B more for the lease and the answer. Reads made before the code is compiled cost 1.5 to 2.4 KB each (the first 16 on some JVM runs), and the test warmed with 3 rounds of 0 or 1 reads.

Perf: session stream read of held bytes 280 -> 224 B (C2 and C1; the core's 208 B), the frame inlined into `read` as `receive`'s is. Clear: exact counts, every round alike. A read that parks costs a continuation more and was not changed.
Rig: laptop (Apple silicon), JDK 25 (Zulu), `jvmAllocationC1Test` and `http3AllocationTest`; the test now waits, unmeasured, for the bytes to be held (a keeping read whose block takes none), warms with 24 reads and measures 16, and asserts the stream adds at most 16 B to the core's. Not measured: Android, native.

## 2026-12-17 a8/fin-with-data: a last read that took every byte leaves the stream spent as its block returns (30df4e5f1 -> this branch)

Perf: quicStreams32x64 p50 460 -> 348 us (-24%), p99 492 -> 385 us, 69.4k -> 91.5k streams/s; quicStreamPerRequest64 p50 101.4 -> 72.4 us (-29%), p99 116.8 -> 86.8 us, 9.8k -> 13.6k ops/s; quicLongLived64 35.6 -> 35.4 us, quicBulk 1618 -> 1630 MiB/s; clear on the two stream rows (ranges 456-489 against 344-365, and 100.2-105.1 against 71.2-75.7), within noise on the other two.
Rig: Apple-silicon laptop, JDK 25, loopback, in-process client and server, 6 interleaved rounds (arm order rotated each round), 4 s warm-up and 8 x 1.5 s per run, `caffeinate -i`, three arms: alpha05 (old), the candidate 30df4e5f1 (base), this branch (fix); base 30df4e5f1, new f9372742e. A seventh round with JFR (profile settings) for all three arms is kept outside the repo.

| row | arm | p50 us (range) | p99 us | throughput | CPU s per run | alloc B/op |
|---|---|---|---|---|---|---|
| quicStreams32x64 | alpha05 | 309 (306-322) | 356 | 102.8k streams/s | 49.5 | 222,205 |
| | base | 460 (456-489) | 492 | 69.4k | 32.1 | 202,288 |
| | fix | 348 (344-365) | 385 | 91.5k | 33.0 | 192,459 |
| quicStreamPerRequest64 | alpha05 | 78.0 (77.7-78.2) | 89.7 | 12.7k ops/s | 23.5 | 6,429 |
| | base | 101.4 (100.2-105.1) | 116.8 | 9.8k | 17.0 | 6,029 |
| | fix | 72.4 (71.2-75.7) | 86.8 | 13.6k | 17.2 | 5,689 |
| quicLongLived64 | alpha05 | 53.9 | 63.8 | 18.4k ops/s | 21.2 | 865 |
| | base | 35.6 | 46.2 | 27.1k | 19.8 | 649 |
| | fix | 35.4 | 46.9 | 27.1k | 19.8 | 625 |
| quicBulk | alpha05 | 10,046 | 10,300 | 1,590 MiB/s | 37.8 | 336,940 |
| | base | 9,854 | 10,066 | 1,618 | 36.5 | 170,980 |
| | fix | 9,807 | 10,024 | 1,630 | 36.5 | 170,831 |

CPU is the process's user plus system seconds for one whole run (same wall length for every arm), so it is a ratio, not a cost per op.

**The mechanism was right.** The public in-place `read { }` gives its buffer back as `Unread.Kept`. When quiche had given the data and the peer's FIN together, the loop lent the buffer as `LentLast`, and its block's return only called `settle()` (the loop settles the stream) and left the buffer `Idle`. The stream's next read therefore found the end unknown to the caller thread, parked, and was answered by a queued operation: one loop turn per stream, on each end, and a caller on a loop or a main thread (`HandToLoop`) also woke the loop for it. Counted with a real server whose handler runs on the connection's loop: as the block of the first read returned (bytes and FIN together) the buffer was `Idle` on both ends before the change and `Spent` after. In the virtual-time pair the server's FIN left in a separate datagram after the echo (39, 103 and 40 bytes) while its handler waited for that turn.
**The change.** `ReadHold.LentLast` carries the end's `Spent` state. A last read's return with nothing kept frees the buffer and moves to `Spent` in one compare-and-set (the same free `SpentLent` already did from the caller's thread), then still calls `settle()` so the loop lets the stream's entry go (`ReadInbox.run` now unparks on `Spent`). With bytes kept it hands the buffer to the loop as before, which answers them first. Queued operations per stream did not fall (3 on each end before and after, in the run that counted them): the settle stays, it is off the path of the next read.
**Not measured:** Linux speed, QUIC over a real network, the other platforms' speed (the change is in common code; Apple and native run the same cell). Allocation: per-op bytes of both stream rows fell (-5% on the 32 row, -6% on per-request) and no gate moved.

## 2026-12-17: the alpha07 candidate (f1a6a6674) against v5.0.0-alpha05, JVM, JDK 25. Rig: Linux x86 desktop, loopback, client on 4 pinned CPUs and server on 4 others, 10 interleaved rounds. TCP, TLS, QUIC with one stream, QUIC bulk and HTTP/1.1 show no time loss beyond the spread. TLS client CPU per op -31 to -41% (echo 64 B p50 168 -> 134 us), QUIC CPU per op -23 to -37%, allocation -17 to -59%. Allocation per op is up on TCP burst (+7.8%), TCP bulk (+9.5%) and HTTP/1.1 (+4.5 to +5.5%). One regression: 32 short QUIC streams at once, p50 693 -> 1007 us, throughput -30%. The max UDP payload 1350 -> 1452 changes nothing seen. Not measured: Windows, Android, native, connect-heavy rows.

## 2026-12-17 a8/streams32: why 32 short QUIC streams at once got slower (quicStreams32x64), diagnosis, no library change

The row: one op opens 32 streams together on one connection, 64 B each with FIN, and reads every echo; client and server in one JVM.
Today's code (83b0abf92, same QUIC sources as f1a6a6674) reproduces it: alpha05 p50 715-793 us, today 980-1115 us, A/A 981 / 976 us.
Each toggle below was set in today's code only, through a throwaway patch (system properties read where the defaults are, never
committed; the patch is not kept in the repo). 6 interleaved rounds each, medians:

| Arm | p50 us | p99 us | streams/s | CPU us/stream |
|---|---|---|---|---|
| alpha05 | 725 / 715 | 1275 / 1227 | 42.5k / 42.7k | 41 |
| today (A/A) | 981 / 976 | 1629 / 1507 | 31.4k / 32.2k | 33 / 36 |
| handlers Workers, both ends | 907 | 1482 | 34.0k | 51 |
| handlers Workers, client only | 889 | 1495 | 34.6k | 42 |
| handlers Workers, server only | 997 | 1604 | 31.5k | 41 |
| handlers ConnectionLoop, both | 1032 | 1524 | 29.9k | 37 |
| ACK Immediate / AcrossTurns | 941 / 984 | 1591 / 1453 | 32.8k / 32.6k | 33 / 33 |
| SendRule ByLoop, both ends | 939 | 1514 | 33.6k | 34 |
| pacing off | 1010 | 1544 | 31.4k | 37 |
| ByLoop and Workers together | 1032 | 1588 | 30.3k | 45 |
| UDP batching OneDatagramPerCall / WithoutSegments | 1068 / 1041 | 1571 / 1726 | 29.1k / 29.9k | 36 / 33 |

No toggle gives alpha05's numbers back. Handler placement is the one that moves it (client end: 980 -> 889 us, -9%, ranges
841-941 against 883-1060), and it explains part of the gap, not all. Per-thread view over a 3 s window mid-run:

| | ops/s | client loop thread CPU per op | server loop thread CPU per op |
|---|---|---|---|
| alpha05 | 1330 | 285 us | 290 us |
| today, Workers | 1090 | 326 us | 325 us |
| today, Auto (default) | 930 | 557 us | 421 us |

Counters of a run (Auto): a loop thread ran 160 client handler steps and 102 server handler steps per op, about 16 passes per op on
each end, 0 steps on a loop with Workers. So with Auto the thread of the loop is the serial path: the 32 streams' steps of one
connection all run on it, one after the other, where the workers ran them in parallel. The steer does not move them, because each
step is a few us (no long steps) and the client loop is 54% busy, below the 60% calm line and the 90% saturated line. The loop wakes
less (17k against 45k voluntary switches in 3 s) and total CPU per stream is lower (-20%), but the time of an op is the serial sum.
Not explained: today with Workers is still 20-25% slower than alpha05 (907 against 725 us) with 12% more loop CPU per op; the ACK
hold, in-place sends, pacing, UDP batching and the 1452 payload do not account for it. No old-side counters were taken (alpha05 has
none), so what else differs between the two on the wire is not named.

Verdict: the Auto placement (d90726be3) is a deliberate trade: one request at a time -29 to -35% latency, this fan-out shape +35%.
A rule that sees "many streams of one connection become ready in one pass" and moves them to the workers could take the loss back
without the rr1 gain; it is a change of the steer, not small and needs the whole matrix (rr1, quicStreamPerRequest64, m64, bulk), so
it is not built here. Allocation sites of the TCP/HTTP rows (item 5 of the brief): not profiled, no time.
Rig: Linux x86 desktop, JDK 25, loopback, client CPUs 4-7, server CPUs 8-11, 6 rounds interleaved; base 83b0abf92

## 2026-12-17 a8/darwin-send: a connected UDP socket's batch goes by plain `sendmsg` one datagram at a time on macOS (917993084 -> this branch)

Why: `sendmsg_x` on a connected datagram socket allocates its packets with a wait the kernel does not let a caller turn off, so under network-memory exhaustion the whole client loop slept in the kernel. The longest calls seen: 25 s in the soak, 15 s in a side probe of 9,000 B datagrams (`sendmsg_x`, with and without `MSG_DONTWAIT`); plain `sendmsg`, with and without `MSG_DONTWAIT`, and `sendto` never took longer than 0.15 ms in the same runs. `sendmsg_x` stays for named destinations (unconnected sockets), which go through the path that tries hard and does not wait.

Perf: qnet send, 1,200 B datagrams, batch 64, 1 GiB, loopback, sender only (`qnet_bench`, connected socket, mode 1 = batched): 457-462 MiB/s, 2,089-2,116 cpu-us/MiB -> 391-397 MiB/s, 2,448-2,485 cpu-us/MiB (5 interleaved rounds, ranges do not overlap: clear). About 0.4 us more send CPU per datagram (874 datagrams a MiB), +17% sender CPU, -14% throughput on this one-thread bulk shape. Mode 0 (one `sendmsg` per datagram, already plain) 387-400 -> 393-400 MiB/s: same. On a laptop the same bench read 1,540-1,740 -> 1,900-2,130 cpu-us/MiB.
Rig: Mac Studio, JDK not involved (C bench), loopback, machine quiet, 5 interleaved rounds; base 917993084, new b5e230fd6.
Not measured: QUIC upload bulk, the 64 B round trip and 32 streams through the whole library (only the C send was timed); a real link. The alternative worth measuring if the cost matters: an unconnected client socket with a named destination (`sendmsg_x` through the path that does not wait; changes how ICMP errors reach the socket).

Perf: TCP bulk on loopback (`tcpcap`, 8 s, 2 rounds), unsent-data limits, throughput MB/s and peak of 16 KB clusters in use (netstat -m; sender and receiver both on this host, so both queues count): 1 connection 786-800 MB/s in every setting (clusters 43-165); 8 connections 4,716-5,151 MB/s in every setting, clusters: none 3,488-3,934, `TCP_NOTSENT_LOWAT` 128 KB 2,096, 512 KB 2,268-2,286, `SO_SNDBUF` 128 KB 519-555, 256 KB 771-795, 512 KB 1,136-1,238; 64 slow connections (reader 50 MB/s each) 55-62 MB/s, clusters: none 8,146-9,312, lowat 128 KB 7,238-7,641, lowat 512 KB 8,987-9,403, `SO_SNDBUF` 128 KB 4,530-4,652, 256 KB 5,031-5,777, 512 KB 9,002-9,226. Only a fixed send buffer of 256 KB or less cuts the peak much; `TCP_NOTSENT_LOWAT` barely moves it for slow readers. Plain Java can set `SO_SNDBUF` (also live: set 128 KB on an auto-grown socket reads back 131,072); it reads the kernel's auto-grown value back (146,988 fresh, 482,860 after a fill, 1,654,316 after 3 s of streaming); `TCP_NOTSENT_LOWAT` has no Java option. Loopback has no round trip: a fixed 128 KB send buffer holds a 100 ms path to about 10 Mbit/s, so this table does not justify it as a default. Not measured: any path with a 50 or 100 ms round trip, the runtime budget, a real link.
Rig: Mac Studio, loopback, quiet machine, 2 rounds; `tcpcap` is scratch.

## 2026-12-16 a8/replay-facts: hot paths touched by the replay facts, not measured yet (663a42f95 -> this branch)

Change: uploads, handled messages, random draws and kept sent bytes are now facts of a replay recording. It touches two hot paths: `OrderedRing.settle` (one load and one type check of its keeper before each settle; the keeper is `RingKeeper.None` unless the ring was made with a session's wake) and `Line.writeTo` (one `UploadTap.over` call: it returns the connection's own outlet when the session does not record, and keeps a step count only while it does). The pooled HTTP call with recording off allocates 376 B, the figure pinned before (`PooledCallAllocationTest`, min of 8 rounds of 2,000).

Not measured: no speed comparison was made (the owner wants those at the end). To measure: the pooled-client and sessions-per-second cases of `benchmarks/jvm`, base 663a42f95 against the tip of a8/replay-facts, recording off.

## 2026-12-16 a8/quic-facts-2: QUIC Debug facts, observing off (ed3c92aea -> 918af0358)

Change under test: the per-datagram, per-stream and per-timer fact hooks (`ConnFacts`, `StreamTold`, `ConnCounts`) that merged with a8/quic-facts, with nobody observing. The first check (quicBulk median 1389 -> 1313 MiB/s, quicLongLived64 20083 -> 18928 ops/s) did not decide: the spread was larger than the difference.

Rig: Apple silicon Studio, JDK 25 FFM, loopback, `knbench` JVM dist of each commit (one QUIC connection reused, no connect-heavy case), a fresh JVM per run (3 s warm-up, 5 x 1 s), 80 rounds of four runs per benchmark, the order drawn at random each round as old-new-new-old or new-old-old-new, load average 5 to 22 from other work. Per round: mean of the two runs of each side, ratio new/old; median of the 80 ratios, 95 % interval by bootstrap of the median. CPU per op is the process CPU seconds over the timed iterations (all threads, JIT included) divided by the ops.

| case | metric | old median | new median | paired change, median [95 % interval] |
|---|---|---|---|---|
| quicBulk | MiB/s | 886 | 925 | +0.7 % [-2.2, +4.8] |
| quicBulk | CPU us/op | 34,068 | 33,925 | -0.1 % [-2.3, +2.2] |
| quicLongLived64 | ops/s | 16,014 | 16,444 | -0.7 % [-3.2, +1.1] |
| quicLongLived64 | CPU us/op | 60.8 | 60.6 | +0.9 % [-0.8, +3.7] |

Result: all four intervals contain 0 and no median is past 1 %: no cost found, so nothing was changed or profiled. The unpaired medians of the earlier check differed by up to 8 % in either direction between blocks as the load moved; the paired medians do not. Bulk throughput's interval is still about +-3.5 %, wider than the +-3 % aimed for (80 rounds under shared load); a cost under that would not show. Not run: the Linux benchmark lane, Kotlin/Native, observing on, a JFR profile (nothing to find).

## 2026-12-15 a7/assemble-1215: TCP and file read paths after the memory-leak fixes (7df66d131 -> 57b3fd7c9)

Change under test: lane views and held-bytes views freed with their runs (`DriverLane`, `HeldBytes` peek/read, `ReceiveChunkPool`), and the chunk a positioned file read keeps between reads comes from `BufferFactory.deterministic()` instead of `BufferPool.io` (`ScratchChunks`).
`knbench` through the public API over loopback, a shared machine (load 5 to 33). JVM (JDK 25, default transport): 10 rounds of old / new / old-control with the order rotated, one JVM a run, 3 s warm-up + 5 x 1 s; the ping-pong and 4 KiB file rows rerun with 20 rounds after the 10-round pass showed them slower (load 17 to 33 at the time). macOS native (release binary): 10 rounds, same design. Medians; paired = median of the per-round ratio.
Frames rows send a batch in one buffer and take every frame with `read(codec)`: 64 frames of 16 B (many per read), 8 frames of 24 KB (frames end inside a chunk). File rows are `ReadScope.read(at, length) { }` x 64 over an engine that fills the chunk with `writeLong` (the fill is not a real file).

| row | JVM old | JVM new | JVM control | macOS native old | macOS native new | native control |
|---|---|---|---|---|---|---|
| ping-pong 64 B, ops/s | 30,716 | 31,309 (+1.9%) | +3.2% | 17,487 | 18,591 (+6.3%) | +1.7% |
| ping-pong 1 KiB, ops/s | 30,129 | 31,642 (+5.0%) | +5.7% | 18,678 | 17,775 (-4.8%, paired -3.8%) | -0.6% |
| bulk 64 KiB writes, MiB/s | 3,377 | 3,277 (-3.0%) | -5.1% | 2,846 | 2,750 (-3.3%) | -0.3% |
| 64 frames x 16 B, ops/s | 26,353 | 24,866 (-5.6%) | -4.2% | 14,111 | 13,883 (-1.6%) | -0.3% |
| 8 frames x 24 KB, ops/s | 6,186 | 6,982 (+12.9%) | +7.3% | 5,759 | 6,291 (+9.2%) | +8.8% |
| file read 4 KiB, reads/s | 459,534 | 7,269,839 (x15.8) | +2.7% | 23,628 | 206,296 (x8.7) | -0.1% |
| file read 64 KiB, reads/s | 27,229 | 490,846 (x18) | +0.3% | 1,497 | 13,121 (x8.8) | 0.0% |

Allocation per op (JVM bytes, exact): ping-pong 64 B 2,472 -> 2,472, 1 KiB 2,504 -> 2,504, bulk 16 MiB 225,306 -> 224,111, 64 x 16 B frames 5,754 -> 5,754, 8 x 24 KB frames 3,298 -> 3,315 (+0.5%, control -0.4%), file read 64 KiB x 64 reads 86 -> 86, file read 4 KiB x 64 reads 86 -> 174.
Result: nothing slower beyond the control's noise. The 10-round pass showed ping-pong 12 to 23% slower (paired) at load 17 to 33; with 20 rounds at load 7 to 9 it was +2% (control +3 to +5%). The file rows are faster because the engine's fill writes into a plain native buffer instead of a view of a pooled run, so their size is the fill's, not the read verb's. One allocation growth: the 4 KiB file row, 88 B for each 64 reads (86 -> 174, stable over 20 rounds, 64 KiB row unchanged); `ReadScopeAllocationTest` (0 B a call) and `LentReadPoolTests` pass on the new commit, so it is not in the verb. Not isolated: no JIT or allocation profile was taken. Native allocation is not counted by the harness.

## 2026-12-15 a7/direct-memory: QUIC send path, setup and close (7df66d131 -> 018417138)

Change under test: a settled writer's queue is remembered on its stream entry (`StreamTable.queueHeld`, one map lookup), certificate and token copies at connection setup, the linger's close copy.
`knbench` JVM (FFM, JDK 25), Mac Studio shared with other work (load 4 to 56), 12 rounds of old / new / old-control interleaved with the order rotated, one JVM a run, 3 s warm-up + 5 x 1 s; median [min..max].

| row | old | new | control | paired new-old |
|---|---|---|---|---|
| echo 64 B p50 us | 43.8 [41.4..128] | 44.2 [42.5..115] | 45.5 [41.1..88.5] | +1.1% |
| echo 1 KiB p50 us | 46.3 [42.9..155] | 45.4 [40.7..131] | 48.6 [42.9..164] | -0.6% |
| 64 x 64 B writes + 4 KiB echo, ops/s | 17,445 [10,452..18,822] | 18,168 [10,298..21,007] | 16,462 [10,573..18,925] | +8.3% |
| bulk 1 MiB, MiB/s | 1,245 [796..1,588] | 1,504 [836..1,562] | 1,414 [757..1,567] | +14% (control +11%) |
| bulk 64 MiB, MiB/s | 1,347 [891..1,594] | 1,305 [722..1,460] | 1,398 [879..1,620] | -3.2% |
| stream open+close, ops/s | 9,167 [3,688..9,513] | 8,631 [783..9,381] | 6,767 [1,542..9,485] | -0.8% |
| connect+echo+close, ops/s | 1,037 [260..1,754] | 893 [274..1,814] | 1,045 [402..1,816] | +1.2% |

Allocation per op (bytes): echo 64 B 624.8 -> 624.8, echo 1 KiB 631.3 -> 631.3, stream per request 6,013 -> 6,013, connect+echo+close 129,737 -> 128,703, bulk 64 MiB 760 KB -> 731 KB.
Result: no row outside the control's noise. The machine was loaded, so the two connection-rate rows can only rule out a large change: their unpaired medians moved 6% and 14%, inside the control's own range, and the paired medians moved about 1%.

## 2026-12-15: timer and pacing changes (137075eaf to 330ec7129), old, new and old again, 12 interleaved rounds, JVM, Mac Studio under load

Question: does the wake sweep (a due pacing hold offers no wake, one more compare in `ConnTimer.rearm`, `rearmEnded`, the send queue) lose a wake or slow a path? No row is outside the control's noise, and there is no stall.

| Row | old | new | control |
|---|---|---|---|
| echo p50, 64 B | 46.9 us | 43.7 us | 43.7 us |
| echo p50, 1 KiB | 49.7 us | 45.4 us | 45.6 us |
| bulk, one stream (paired: new -2.7%, control -3.3%) | 1233 MiB/s | 1096 | 1029 |
| bulk, eight streams (paired: new -3.8%, control +0.7%) | 1636 MiB/s | 1700 | 1407 |
| bulk, relay of 24 ms round trip | 279 MiB/s | 282 | 283 |
| bulk, relay of 50 ms round trip | 175 MiB/s | 173 | 172 |
| longest gap between deliveries, 24 ms / 50 ms | 8.4 / 22.7 ms | 7.3 / 21.5 | 7.4 / 22.5 |

The spread of raw bulk is about 2x from the machine's load, so only paired differences count. Not measured: Kotlin/Native, a real network path, loss.

## 2026-12-15: a queued send chunk carries its own memory, bounds and length (a7/send-queue; base `0fdfef921`, new `653a9fe46`)

    Perf: QUIC stream writes, Kotlin/Native macOS (JVM), old -> new, medians of 10 interleaved rounds: 1 KiB writes (16 MiB a stream) 814 -> 822 MiB/s (975 -> 985), CPU 3.71 -> 3.60 ms/MiB (2.32 -> 2.20); 64 KiB writes 12 rounds 1,070 -> 1,059 MiB/s (1,196 -> 1,431), CPU 2.71 -> 2.71 ms/MiB (1.87 -> 1.56); 64 B echo p50 74.4 -> 73.3 us (53.6 -> 54.1), p99 120 -> 119 (144 -> 141); 1 KiB echo p50 77.5 -> 78.6 (44.5 -> 49.5), p99 138 -> 134 (128 -> 130); stream per request p50 157 -> 152 (108 -> 116); within noise
    Perf: allocation: a write that joins the open chunk allocates 0 B more; one object (24 B on the JVM) is made for each chunk queued: 1 KiB writes +1,000 objects (+26 KB, +1.6%) in 16 MiB (16,384 writes, 1,024 chunks), 64 KiB writes +2% bytes, echo +0.1 objects (+0 to +3 B) an op, a stream that sends once 219.3 objects both; `coreAllocationTest` gates unmoved (159 tests)
    Rig: Apple silicon Studio, JDK 25 FFM and K/N release, loopback, `knbench` through `scripts/native-bench/ab.sh` (new case `quicBulk1k`), arms alternate who goes first, load 3.6-22.9 from other agents; base `0fdfef921`, new `653a9fe46`

Why: the open chunk was held in the slots and again in a plain array the sender wrote, with a word naming its slot; two races came of it (the
wrong chunk sealed; a chunk bounded by the capacity of the one the sender had begun). Now a slot holds a `SendChunk` (`CopyChunk` or `OwnChunk`),
the loop reads start, length and bound from the chunk it looks at, a chunk is sealed when another follows it, and the sender's open chunk is an
`OpenChunk` (`None` when the last chunk is not one it can join). The loop no longer reads the chunk's position or limit or any open-chunk word.

Range rule (`summary.py`): the only row it marks is K/N `quicBulk1k` objects/op, +1.8%, the per-chunk object above. Paired by round, the 64 KiB
write rate was -2.4% in the first 10 rounds on both runtimes and then -0.7% (K/N) and +4.1% (JVM) in 12 more rounds of that case alone, so the first
figure was the load of the other agents. Not measured: Linux, Android, Windows (a test matrix held the Linux box); the per-chunk object was not
recycled (it would need a hand-off of a mutable entry between the sender and the loop).

Re-measured, 24 interleaved rounds, JVM (JDK 25, FFM), fresh process each, order alternating, 3 s warm-up both sides, jars of `0fdfef921` and `653a9fe46` (docs only since), with an old-against-old control of 24 rounds. The 1 KiB echo p50 +11% above was noise: old 44.4 us, new 44.2 us, paired new-minus-old median -0.5 us (IQR -2.5..+3.0, new slower in 10 of 24 rounds, sign test p=0.54); the control's paired median is 0.0 us (IQR -2.2..+4.5, 12 of 24, p=1.0). 64 B echo p50 41.6 -> 43.4 us, paired median +0.1 (IQR -4.4..+4.4, 12 of 24); CPU an op 1 KiB 53.4 -> 54.3 us, 64 B 49.3 -> 51.4 us, paired medians -0.3 and +0.3. p99 spreads (one round in 24 reaches 0.6-1.2 ms on both sides) are wider than any difference. Raw: `scratchpad/a7sendq2/{on,oo}/runs.jsonl`.

## 2026-12-14: `Lent` reads go through the lease's strict pin (off: one static load); a value that is the view itself becomes this frame's slice (a7/segments-safety; base `03e4a96b7`)

    Perf: guarded 64 B Lent datagram read 9.07 -> 8.99 ns/op (median of 3; old 9.03-9.13, new 8.97-9.03), 0 B/op on C2 and C1; within noise
    Rig: Apple silicon laptop, JDK 25, in-process (ScopeShapeAllocationTest's guarded-datagram report), 3 interleaved rounds a side; base 03e4a96b7, new working tree

`LoopView.valueOf` is an identity compare per frame; it allocates a slice only when a codec's value is the view it was given, so the
64 B `PingView` loop-callback row stays 0 B (LoopCallbackTests, 6 runs green). Not measured: the QUIC round-trip A/B for the identity
compare alone (one compare beside the decode; the 2026-12-14 entry below measured the view itself within noise).

LoopCallbackTests' intermittent "128 B in one call" (base and new alike, about 1 run in 4-8) is the compile-request charge: a probe printing
each measured round showed it only in round 0 of 8 (3 of 12 runs), never later. The gate now holds zero in the smallest of 8 measured rounds
(budget still 0 B); a real per-frame allocation shows in every round and still fails it.

## 2026-12-14: loop-callback codec views are checked (`LoopView`), strict mode off costs one static load (a7/segments-safety; base `c71fbed39` + buffer `2af9a4a3`, new `25177a734` + buffer `c81963a79`)

Perf: QUIC same-pass `receiveFrames(ViewCodec) { value, reply -> }` 64 B echo (DecodePlacementAb quic-cb), old -> new: p50 43.4-46.3 -> 44.8-46.4 us (medians 45.4 -> 45.8), p99 58-151 -> 82-131 us, client CPU 36.0-38.3 -> 35.6-39.8, server CPU 21.2-24.6 -> 20.7-23.6 us per echo; within noise.
Perf: buffer `ChainCompactBenchmark.sendAtOnce` 64 B (seal, `forEachRun`, close: the strict flag's two reads) median 85.2 -> 85.9 ns/op over 9 rounds (ranges 76.1-94.0 and 81.6-90.9), 0 B/op both; `heldThenClosed` 84.7-84.9 -> 84.5-85.7 ns/op (3 rounds), 24 B/op both; within noise.
Perf: allocation, `LoopCallbackTests` (receive, decode through the view, callback, reply) 0 B on C2, on C1 (`TieredStopAtLevel=1`) and under `-Xbatch`, old and new; buffer `LoopViewAllocationTest` (1,000 64 B frames decoded and bulk-copied through the view) 0 B on C2, C1 and without escape analysis, and 80,000 B without the `ViewWrapper` hook in `unwrapFully` (a `readByteArray` per copy: the reason for the hook).
Rig: Studio JVM (Apple M-series, JDK 25), loopback, load 5 to 9 from other work; quic-cb 3 rounds, arms interleaved, order reversed on even rounds, 10k warm-up and 40k timed echoes; JMH 1 fork, 3x1 s warm-up, 5x1 s, interleaved. Not measured: Linux, Android, K/N (the view is common code; its per-read cost is one volatile load and a compare).

Seen while measuring: `LoopCallbackTests.receivingAndDecodingAViewFrameOnTheLoopAllocatesNothing` reads 128 B in one call about 1 run in 6 to 10 on the base as well (base 2 of 12, new 2 of about 17, the same 128 B); never under `-Xbatch` or C1 on either. A compile landing inside the measured window, pre-existing, not this change; flight bundle kept.

## 2026-12-14: decode placement per message: measured rates and turn budget, and a TCP receive decodes a small whole frame on the loop (a7/wiresize-decode; base `60fd7baaf`, new `8117838ce`)

Perf: TCP 64 B fixed-frame echo, old -> new placement: p50 38.0 -> 39.7 us (Studio, loaded), 173 -> 172 us (Linux), 70.0 -> 67.8 us (TB5); p99 69 -> 88 us, 360 -> 308 us, 123 -> 123 us; client/server CPU 17.5/20.9 -> 17.8/24.0 (Studio), 31.0/36.0 -> 25.8/32.5 (Linux), 17.3/24.5 -> 17.0/22.5 us per echo (TB5); within noise on all three (ranges overlap), none worse than the noise.
Perf: QUIC suspend `receive` echo, old -> new: p50 64 -> 52 us (Studio), 203 -> 204 (Linux), 106 -> 108 (TB5); within noise except Studio client CPU 51 -> 37 us, whose ranges overlap too.
Perf: same-pass `receiveFrames(codec) { value, reply -> }` callback vs the suspend handler (same tree): no clear difference on this echo. p50 80 vs 52 us (Studio), 219 vs 204 (Linux), 105 vs 108 (TB5); server CPU 34 vs 28, 45 vs 47, 31.5 vs 38 us. The callback saves a dispatch the loop-local echo did not pay much for; the gain claimed for it (no handoff) is not visible at 64 B on loopback or one hop.
Rig: Studio JVM (Apple M-series, JDK 25) loaded by other work (load 5 to 14, so absolute numbers are 1.5x to 2x worse than an idle machine's, and p99 is the noisy column); Linux x86 box, JDK 25, client pinned to 4 cores and server to 4 others, loopback, no other benchmark running (its CI runners idle); laptop client to Studio server over the Thunderbolt 5 bridge (MTU 9000). 3 rounds each, arms interleaved, order reversed on even rounds, 10k warm-up and 40k timed echoes each. Medians, min-max in the raw rows. Base `f1262896d` (the harness only), new `8117838ce`. Not measured: Windows, Android, Apple K/N TCP (the hook is the JVM seat's), TLS (not hooked).

**What the table is for.** `DecodePolicy.Measured` was a guess (50 us turn, 1 ns/B parse and copy, 10 ns/B transform). Every number below is a decode of N bytes timed alone on a warm JIT (JVM) or a release binary (K/N), ns per byte.

| class and shape | Studio JVM 1 KiB / 64 KiB | Linux JVM 1 KiB / 64 KiB | macOS K/N release 1 KiB / 64 KiB | Linux K/N release 1 KiB / 64 KiB |
|---|---|---|---|---|
| Parse: read fields (int, int, long) | 0.35 / 0.35 | 0.18 / 0.18 | 1.66 / 1.60 | 0.99 / 0.91 |
| Copy: payload into an owned buffer | 0.54 / 0.035 | 133 (the direct allocation, not the copy) / 0.091 | 0.20 / 0.022 | 0.10 / 0.067 |
| Copy: payload to a UTF-8 string | 0.26 / 0.25 | 0.36 / 0.35 | 0.84 / 0.41 | 0.98 / 0.89 |
| Transform: AES-GCM open | 1.06 / 0.25 | 1.75 / 0.31 | 2.0 / 0.22 | 0.56 / 0.14 |
| Transform: inflate (text, per output byte) | 2.3 / 0.72 | 1.9 / 1.03 | not measured | not measured |

At 64 B a frame's fixed cost dominates (AES-GCM 17 to 25 ns/B, about 1.1 to 1.6 us a frame; owned copy 2.5 to 3 ns/B), which a per-byte line cannot show and the budget swallows. A debug Kotlin/Native test binary reads fields at 50 ns/B, 30x the release's: `DecodeRateMeasureTests` prints its own platform's rates on every core target, but the policy's source is `benchmarks/native` (`--bench decodeParse1024,decodeParse65536,decodeCopy*,decodeString*,decodeAesGcm*`), a release binary. Linux K/N release (knbench linuxX64, cores 4 to 11, load 3 to 6, median of 5 x 0.5 s) was run after the table was first written: every rate is at or under the macOS one, so the rates set from macOS stand (Parse 2 ns/B is 2x the Linux reading).

Set in `DecodePolicy.Measured`: Parse 2 ns/B (was 1; K/N release reads 1.6, so 1 under-estimated it 1.6x), Copy 1 ns/B (stands; the slowest real copy is the K/N string at 0.84), Transform 10 ns/B (stands; the slowest measured at 1 KiB and up is 2.3, and the rest is headroom for the small-frame fixed cost). `overran` stays at 4x the estimate plus 20 us: on Linux 21 of 462k 64 B decodes the loop-turn run watched overran it (0.005%), each a scheduler preemption inside a 64 B parse, which is what the 20 us floor is for.

**Native TCP places frames too, and a decoder that keeps overrunning is demoted.** The Apple `NWConnection` receive callback and the io_uring completion (`SubmissionRequest.onCompleted`, run by `IoUringPoller` before the reader resumes) offer the read's bytes to the parked receive's `LoopFrameAsk` through `OwnedChunks.arrived`, in common code; Node stays off (one thread). `TcpFramePlacementTests` is common now and counts frames decoded at arrival versus by the reader: green on JVM, macosArm64 and linuxX64 (alien), compiled for JS. `LoopFrameAsk` demotes a decoder to the reader after three overruns in a row (a good decode clears the count; one slow decode is a cold class). QUIC does not demote: `ReadInbox.decodeOnLoop` counts overruns and records flight evidence only. The 18 `CoreDefaultsCheck` violations were this branch's own first commit; the core's ask is now `FrameAsk` (a `@CallerSide` class armed per receive, clocks injected) and the check reports 0.

**The native hooks, old against new (74afb1902 against the commit that adds this).** `knbench` release binaries built from each commit with the same harness (`tcpCodecEcho56` and `tcpCodecEcho65536`: one codec message sent, received by the server's `receive(codec)`, sent back, received; both ends are parked on a receive, so the hook fires on both). Interleaved rounds, the order alternating; one process holds client and server on loopback.

| rig | metric | 56 B old / new | 64 KiB old / new |
|---|---|---|---|
| macOS K/N, 3 rounds, load 6 to 9 | p50 us | 54.1 / 53.7 | 215.4 / 215.9 |
| | p99 us | 65.0 / 67.5 (ranges 64.5-137 and 65.4-139) | 312 / 253 |
| | objects/op | 68.03 / 66.03 (2 fewer) | 84.35 / 84.36 |
| | CPU us/op (process user+sys over ops) | 62 / 60 | 232 / 230 |
| Linux K/N (alien, cores 4-11), 9 rounds, load 3.5 to 14 | p50 us | 203.7 / 209.2 | 359.8 / 348.7 |
| | p99 us | 458 / 424 | 697 / 726 |
| | objects/op | 106.1 / 105.7 | 122.9 / 128.5 (ranges 119.7-130.3 and 123-142.8, neutral by the range rule) |
| | CPU us/op, 56 B, 6 more rounds | 99 / 93 (one new round starved at 201 while old had the same hiccup earlier) | |
| laptop client, Studio server over the 2.5 GbE wire, K/N macOS both ends, 3 rounds | p50 us | 191-295 / 191-285 | 850-864 / 844-874 |
| | p99 us | 322-382 / 271-330 (and one 6979 us sample in a loaded round) | 887-916 / 895-1012 |
| | client CPU us/op | 52-98 / 52-120 | 268-281 / 274-285 |

Verdict: neutral in latency and CPU on all three rigs, and 2 objects an op fewer on macOS at 56 B (the ask is answered on the callback instead of a second pass). The first run of this A/B was not neutral: 64 KiB on macOS read 2 more objects an op and a p99 of 374 us against 303 us. The cause was `OwnedChunks` making a wrapper object for each wait (a 64 KiB frame waits once a chunk, two receives a round trip); it now holds the `LoopFrameAsk` itself, and the rerun above is the one that counts. No JIT or GC row applies to K/N; the noise is the other agents' load on the rigs, recorded above.

**One placement rule.** `DecodeDemotions` (io, common) is the rule both transports use: `place` is `DecodePolicy.place` unless the decoder has been taken back, and `settle` counts a decode that overran its class (`DecodePolicy.overran`) and takes the decoder back on the third overrun in a row (a good decode clears the run). TCP's `LoopFrameAsk` holds one per link, QUIC's `CoreConnection` one per connection (`ReadInbox.decodeOnLoop`); QUIC keeps its flight evidence of the overrun and counts the demotion in `ConnCounts.decodersDemoted`. Tests: `DecodeDemotionsTests` (the rule), `LoopFrameAskDemotionTests` (TCP), `CoreDecodePlacementTests` (QUIC: three overrunning frames on the loop, the next two the reader's).

**A gate this branch had been over since its first checkpoint.** `ReceiverAllocationTests.aNewStreamPerEchoWithAReceiverCostsItsOpenAndLittleElse` read 1599.4 to 1599.8 B/op against its 1596 gate, from `ae934faff` on (bisected: `6fbf0cba9` and the base pass). The stream inbox carried an `Int` call count for the loop-callback sampling, 4 to 8 bytes in every stream. The count is on the connection's counters now; the gate is unchanged and passes.

**The loop's turn budget.** `LoopTurnBudgetMeasureTests`: one client loop carries a closed-loop 64 B ping-pong (connection A) and a second connection (B) the server pushes a 64 B frame to every millisecond, whose codec spins X us per decode ON the loop (none by the reader: 83k decoded inside, 0 by the reader on macOS). A's p99 per round trip, median of 3 repeats of 20k round trips, order alternating:

| X (us of B's decode on the shared loop) | Studio JVM p99 (ratio to X=0) | macOS K/N (debug test binary) | Linux JVM |
|---|---|---|---|
| 0 | 187 (1.00) | 321 (1.00) | 351 (1.00) |
| 10 | 152 (0.81) | 343 (1.07) | 363 (1.03) |
| 25 | 178 (0.95) | 430 (1.34) | 342 (0.97) |
| 50 | 231 (1.24) | 452 (1.41) | 345 (0.98) |
| 100 | 215 (1.15) | 440 (1.37) | 352 (1.00) |
| 200 | 299 (1.60) | 547 (1.70) | 398 (1.13) |
| 400 | 556 (2.97) | 813 (2.54) | 592 (1.68) |

The rule: the budget is the largest X whose neighbour's p99 stays within 1.5x of its X=0 value, the minimum over platforms. That is 100 us on the JVM and on macOS, 200 us on Linux. The turn budget stays 50 us: half the platform minimum, so a decode at its estimate plus the overrun slack (4x) still lands inside what the neighbours tolerate. A p99 moves before the p50 does: p50 stays at 62 to 100 us (Studio) for every X, so the cost of a long decode on the loop is in the tail of everyone else's, not in the median.

**TCP gets per-message placement.** The JVM seat's read (`SeatReader.readFor`, on the loop thread) offers each chunk it reads to the parked `receive`'s `LoopFrameAsk`: a frame that is whole at the start of the chunk and that `DecodePolicy.place` puts on the loop is decoded there, in the pass that read it, and the reader takes the value (`HeldFrames.adopt`) instead of decoding. A larger frame, or a Transform one past the budget, goes to the reader as before; order is the stream's. `TcpFramePlacementTests`: frames of 64 B, 64 KiB, 64 B, 128 B on an `atLeast(8)` Transform codec decode on `io-loop-*`, off it, `io-loop-*`, off it, with ids 1,2,3,4 (red before the hook: all on `DefaultDispatcher-worker`); an exact-64 Parse codec's five frames all on the loop. `LoopFrameAskLincheckTest` was red on the first ask (a second chunk offered before the reader resumed replaced the first's answer: same size, so the size check passed) and on a first fix whose `disarm` read the state and then shut the ask (an offer slipped between); green on the CAS state machine (ARMED, OFFERING, ANSWERED, one answer an arming, `disarm` waits out an offer in flight). Not hooked: Linux and Apple native TCP, TLS; for TCP an overrun is a counter, not yet a demotion.

**The 16 B in the same-pass callback test was not `trySend`'s outcome.** `ThreadMXBean` deltas on the loop thread for each part of the reply: the gate, `outbox.place`, `submit` and `core.trySend` each 0 B, `trySend` called as a statement 0 B. 16 B a call appeared only when the discarded `Outcome` was the value of an `if` branch in the test's own callback (the compiler boxes it); the 48 B at worst came before C2 compiled the path (`WARM_UP` 1.5k -> 20k calls), and one 48 B on Linux was the test completing a `CompletableDeferred` in its last call (resuming a parked waiter), now a flag. The test holds the receive, decode, callback and reply to 0 B. `write(codec, value)` on `a7/wiresize-write` replaces `trySend`; nothing here depends on it.

## 2026-12-14: `write(codec, value)` appends small values into the link's pending runs; a burst is one OS call (a7/wiresize-write; base `60fd7baaf`)
## 2026-12-14 (follow-up): the first run leaves early, close flushes, the budget is a knob, Apple/Node/Linux gather (a8/wiresize-follow on a7/wiresize-write `243f0047c`)
Questions: (1) a lone close after writes lost the tail: does a background flush fix it? (2) are 256 KiB high / 64 KiB low right, on JVM and Linux? (3) does a burst leave in one OS call on Apple, Node and Linux? (4) the first message of a burst waited for the whole turn: does sending the run that fills first, at once, fix it, and is sending every run as it fills better? (5) over a real link? (6) is a lone `write` slower than `send`?
    Perf: first-message p50 for a 1000 x 512 B burst, Mac JVM 123.8 -> 42.8 us (turn-end 'new' -> first-run-early 'first'), Linux JVM 491.6 -> 345.2 us, laptop to Mac over Thunderbolt 5 148.2 -> 84.1 us (same as old 'send', 107.2), Linux native 3295 -> 666 us; msg/s within 5% of 'new' everywhere (512 B x 1000 Mac JVM 6.33 M vs 6.29 M, TB5 4.94 M vs 4.72 M); OS calls a 1000-burst 1 -> 2 (512 B: 2 -> 4)
    Perf: every run leaves as it fills ('pip'): Mac JVM 512 B x 1000 6.33 M -> 5.39 M msg/s (-15%; 4 -> 32 calls), Mac JVM run 2 3.16 M vs 4.43 M (-29%), Linux JVM 64 B x 1000 3.84 M vs 3.56 M msg/s (-7%), no first-message gain over 'first'; rejected
    Perf: budget 256 KiB / 64 KiB kept, Linux JVM and Mac JVM throughput flat from 128/32 to 2048/512 (64 B x 1000: 4.1-4.6 M msg/s, 512 B x 1000 2.1-2.3 M msg/s on Linux), runs retained 4 (64/16), 8 (128/32), 16 (256/64), 32 (512/128), 64 (1024/256), 128 (2048/512) on Linux; below 128/32 a burst of 1 KiB x 4000 is 100 calls and 22% slower on the Mac (2.52 M against 3.25 M msg/s)
    Perf: single message 64 B: Mac JVM 27.5 k/s ('first') vs 27.2 k/s ('old'), Linux JVM 5.97 k vs 5.66 k, TB5 11.8 k vs 11.7 k; Linux native 3.43 k vs 3.71 k (-7.5%), 512 B 3.31 k vs 3.67 k (-10%): real on K/N Linux, not on any JVM or Apple row
    Rig: Apple silicon Mac Studio, JDK 25, loopback, 7 rounds (old/new/first/pip interleaved, order alternating each round), 200k messages a cell, writer on a one-thread Dispatchers.Default view, a one-byte ack sink on the peer's side; Linux x86-64 desktop under WSL2 (JDK 25, 40k messages, 9 rounds; K/N 20k messages, 5 rounds); TB5 = two Apple silicon Macs over a Thunderbolt 5 link-local link, split server/client, 7 rounds, both directions; base 243f0047c, new this series
Mac JVM (loopback, 200k messages a cell, 7 rounds): msg/s, OS calls a burst, first-message p50 us.
| cell | old | new (turn end) | first (chosen) | pip (every run) |
| 64 B x 1 | 27.2 k, 1, 34.0 | 27.1 k, 1, 34.0 | 27.5 k, 1, 33.7 | 27.1 k, 1, 33.7 |
| 64 B x 100 | 341 k, 100, 47.5 | 2.23 M, 1, 41.1 | 2.19 M, 1, 41.0 | 2.26 M, 1, 40.5 |
| 64 B x 1000 | 278 k, 1000, 51.7 | 13.9 M, 1, 65.6 | 14.5 M, 2, 45.1 | 15.8 M, 4, 48.1 |
| 512 B x 1 | 27.1 k, 1, 34.0 | 27.0 k, 1, 34.2 | 27.2 k, 1, 34.1 | 27.0 k, 1, 33.8 |
| 512 B x 100 | 353 k, 100, 48.1 | 1.71 M, 1, 54.3 | 1.89 M, 2, 44.7 | 1.85 M, 4, 49.0 |
| 512 B x 1000 | 356 k, 1000, 49.4 | 6.29 M, 2, 87.5 | 6.33 M, 4, 42.2 | 5.39 M, 32, 50.5 |
Linux x86-64 JVM (40k messages, 9 rounds; the sink's accepted sockets now take `withNoDelay`, see below): msg/s, calls, first p50 us.
| cell | old | new | first | pip |
| 64 B x 1 | 5.66 k, 1, 155.7 | 6.19 k, 1, 142.8 | 5.97 k, 1, 152.1 | 6.12 k, 1, 147.6 |
| 64 B x 100 | 427 k, 100, 169.1 | 463 k, 1, 176.3 | 470 k, 1, 183.8 | 464 k, 1, 169.5 |
| 64 B x 1000 | 1.59 M, 1000, 215.4 | 3.36 M, 1, 248.7 | 3.84 M, 2, 223.5 | 3.56 M, 4, 223.1 |
| 512 B x 1 | 5.33 k, 1, 170.6 | 5.83 k, 1, 147.8 | 5.91 k, 1, 153.2 | 6.32 k, 1, 145.6 |
| 512 B x 100 | 334 k, 100, 179.0 | 381 k, 1, 237.8 | 377 k, 2, 230.8 | 375 k, 4, 235.0 |
| 512 B x 1000 | 1.10 M, 1000, 238.6 | 1.58 M, 2, 491.6 | 1.73 M, 4, 345.2 | 1.92 M, 32, 276.8 |
On Linux `pip` has the best first message at 512 B x 1000 (276.8 against 345.2 us) and +11% msg/s, so the Linux JVM row does not show the Mac's 15% loss; the Mac and Thunderbolt rows do (32 calls a burst against 4), and the decision is made on the slowest platform for the pipelined variant: `first`.
Thunderbolt 5, Mac JVM both ends (7 rounds, 40k messages): laptop client to Studio server, then Studio client to laptop server; msg/s, calls, first p50 us.
| cell | laptop to Studio: old | new | first | pip | Studio to laptop: old | new | first | pip |
|---|---|---|---|---|---|---|---|---|
| 64 B x 1 | 11.7 k, 1, 82.1 | 11.7 k, 1, 82.2 | 11.8 k, 1, 81.1 | 11.8 k, 1, 81.8 | 11.1 k, 1, 82.8 | 11.3 k, 1, 86.2 | 9.1 k, 1, 93.9 | 11.1 k, 1, 82.6 |
| 64 B x 100 | 424 k, 100, 100.4 | 1.04 M, 1, 92.4 | 1.05 M, 1, 91.2 | 1.04 M, 1, 92.3 | 345 k, 100, 109.4 | 930 k, 1, 100.5 | 973 k, 1, 98.0 | 957 k, 1, 100.5 |
| 64 B x 1000 | 687 k, 1000, 104.5 | 7.36 M, 1, 130.6 | 8.18 M, 2, 99.9 | 8.46 M, 4, 104.2 | 329 k, 1000, 123.1 | 7.28 M, 1, 130.6 | 8.12 M, 2, 114.7 | 8.07 M, 4, 118.9 |
| 512 B x 1 | 11.5 k, 1, 83.6 | 11.5 k, 1, 83.9 | 11.7 k, 1, 82.2 | 11.7 k, 1, 82.1 | 10.7 k, 1, 82.8 | 11.3 k, 1, 81.1 | 11.5 k, 1, 80.9 | 11.0 k, 1, 84.8 |
| 512 B x 100 | 398 k, 100, 113.8 | 876 k, 1, 110.0 | 886 k, 2, 105.2 | 908 k, 4, 105.4 | 278 k, 100, 122.6 | 803 k, 1, 115.1 | 824 k, 2, 117.5 | 819 k, 4, 113.8 |
| 512 B x 1000 | 622 k, 1000, 107.2 | 4.72 M, 2, 148.2 | 4.94 M, 4, 84.1 | 4.63 M, 32, 111.3 | 211 k, 1000, 147.3 | 4.49 M, 2, 144.2 | 4.27 M, 4, 96.6 | 4.01 M, 32, 120.5 |
`first` at 512 B x 1000 is 4.72 -> 4.94 M msg/s laptop to Studio and 4.49 -> 4.27 M (-5%) the other way, with the first message 148 -> 84 us and 144 -> 97 us. One Studio-client cell (`first` 64 B x 1: 9.1 k against 11.3 k, first p50 93.9 against 86.2 us) is the one outlier in the 24 first cells; the laptop-client row of the same cell is level. TB5 bulk is the host's own cost, not the link's: both ends are the same JVM harness.
Kotlin/Native, loopback, 20k messages, 5 rounds; first-message p50 before and after the Apple packer-now route (`nowRuns`), then Linux:
| cell | macosArm64 old | new | first | linuxX64 old | new | first |
|---|---|---|---|---|---|---|
| 64 B x 1 | 12.8 k, 1, 71 | 12.3 k, 1, 75 | 12.3 k, 1, 73 | 3.71 k, 1, 229 | 3.51 k, 1, 246 | 3.43 k, 1, 252 |
| 64 B x 100 | 113 k, 100, 162 | 251 k, 1, 364 | 265 k, 1, 358 | 157 k, 100, 262 | 214 k, 1, 419 | 214 k, 1, 404 |
| 64 B x 1000 | 136 k, 1000, 170 | 359 k, 1, 2740 | 358 k, 2, 782 | 260 k, 1000, 296 | 612 k, 1, 1530 | 654 k, 2, 724 |
| 512 B x 100 | 47.5 k, 100, 124 | 57.2 k, 1, 1697 | 58.6 k, 2, 620 | 95.2 k, 100, 279 | 108 k, 1, 865 | 116 k, 2, 562 |
| 512 B x 1000 | 49.6 k, 1000, 136 | 63.3 k, 2, 8037 | 62.6 k, 4, 600 | 127 k, 1000, 319 | 176 k, 2, 3295 | 176 k, 4, 666 |
Before the packer-now route, macosArm64 first-message p50 was 7 to 28 ms (64 B x 1000 7287 us, 512 B x 1000 28567 us): a run left only at the turn end through `writeGroup`; with `nowRuns` the early run goes to the connection's packer at once. The gather itself (Apple, Node, Linux native): `CodecWriteGatherTests` pins that 1000 messages over four runs are one OS call naming four buffers with the turn-end budget, and at most two with `first`, on JVM, macosArm64, jsNode and linuxX64; io_uring only on Linux, no epoll path.
Single message (item 6). The alien dip (6.18 k to 5.51 k/s at 64 B) was not reproduced on a quiet Linux JVM: `old` 5.66 k, `new` 6.19 k, `first` 5.97 k, and a variant with no arming of the turn-end task ('noarm') 6.59 k; the original reading was a loaded host plus the sink's delayed ack (below). What is real is K/N Linux: a lone `write` + `flush` is 6-10% slower than `send` (3.43-3.51 k against 3.71 k at 64 B, 3.31-3.44 k against 3.67 k at 512 B, 225-234 against 211-217 us CPU a message), with every Linux JVM, Mac, TB5 row level or better. The extra cost is the arm: the first `write` of a turn posts the turn-end task to the caller's dispatcher, a thread wake on K/N that `flush()` makes pointless when it drains inline. Not fixed in this series; the guidance stays: use `send` for a lone message and `write` for two or more.

Single message (item 6). The alien dip (6.18 k to 5.51 k/s at 64 B) is not reproducible and the K/N dip was noise. Linux JVM: `old` 5.66 k, `new` 6.19 k, `first` 5.97 k. Linux native, first reading (5 rounds): `first` 3.43 k against `old` 3.71 k at 64 B, 3.31 k against 3.67 k at 512 B; the hypothesis was that the turn-end task's dispatch costs a thread wake that an inline `flush()` makes pointless. A variant that never arms it (`firstnoarm`, 9 rounds, linuxX64, 64 B x 1 / 512 B x 1) was not faster: `first` 3661 / 3509, `firstnoarm` 3298 / 3171, `old` 3345 / 3329 msg/s; macosArm64 (9 rounds) `first` 13639 / 10211, `firstnoarm` 12963 / 10631, `old` 13565 / 10643. A 15-round linuxX64 repeat: 64 B `old` 3610, `new` 3423, `first` 3714; 512 B `old` 3606, `new` 3420, `first` 3497 msg/s (CPU a message 209-219 us everywhere). Run to run the same variant moves +-6% on this host (old 3345 -> 3610 -> 3712), so `first` against `send` is level within noise on both K/N targets and the arm is not the cause; no change was made, and the JVM is untouched. The default `new` (turn-end only, `EarlyRuns.Never`) reads 3-5% under `old` in two runs but is not the default.

Fixes found on the way. (a) A server's accepted connection took no TCP options (JVM seat and Linux native; the first reading of this note said Apple and Node already did, which was wrong: Apple's and Node's listeners applied nothing until `b2/listener-options`, which also applies keep-alive on both ends; `AcceptedConnectionOptionsTests` reads the option from the accepted socket): the A/B sink's acks sat behind the delayed-ack timer, so `old`/`new` rows were 40 ms-bound (2.2 k msg/s at 64 B x 100) until `withNoDelay` applied on accept (`AcceptedSocketOptionsTest`). (b) Close: `close()` returns at once and a background flush finishes what was written, then the platform close, then the runs go back; a failed flush reports its failure, does not hang, and returns every run (three tests in `io`, two on the seat, one on every platform). (c) The send budget is a `TransportConfig` knob (`withSendBudget(high, low, run)`), default 256 KiB / 64 KiB.
Rejected: every run leaving as it fills (`pip`, up to 15% less msg/s on the Mac, 8x the OS calls). Not measured: Android devices, TLS writes (the Linux TLS route writes one run at a time), Windows, Linux native on a quiet native box (the K/N rows ran on WSL2), iOS simulator.
## 2026-12-14: `write(value, codec)` appends small values into the link's pending runs; a burst is one OS call (a7/wiresize-write; base `60fd7baaf`)

Question (owner: "why not just wire wiresize into that path now?"): what does it cost and save to encode a codec value by `encodeIfFits` straight into the connection's pending run, flushed once at the end of the writer's dispatcher turn, against encoding into a buffer the caller owns and sending it ([send])? Small = the codec's WireSize fits the open run (16 KiB, from the link's injected buffer factory); a bigger value is `encodeOwned` on a worker and written whole in order. A byte budget (256 KiB high, 64 KiB low) parks a writer that is too far ahead.

    Perf: 64 B x 1000 burst 1.63 -> 13.19 M msg/s, OS calls a burst 1000 -> 1, CPU 0.85 -> 0.07 us/msg; 64 B x 100 burst 1.19 -> 3.88 M msg/s, OS calls 100 -> 1, CPU 1.01 -> 0.23 us/msg; 512 B x 100 1.07 -> 2.11 M msg/s, 100 -> 1 call, 1.21 -> 0.46 us/msg; 512 B x 1000 1.31 -> 3.74 M msg/s, 1000 -> 2 calls, 1.12 -> 0.38 us/msg; single message 64 B 41.9 -> 38.8 k/s and 512 B 42.7 -> 40.8 k/s (within noise, no gain: one message is one call either way); first message p50 (the price of batching) 64 B x 100 13.5 -> 17.2 us, x 1000 17.0 -> 60.3 us, 512 B x 1000 16.8 -> 116.7 us; B/op 0 -> 0 for the write (the 16 B shown in the table is the harness boxing an Int above 127; `CodecWriteAllocationTest` gates exactly 0 B for a burst of 100 and of 200 with a Byte value); clear (ranges of 5 interleaved rounds do not overlap for every burst row)
    Rig: Apple silicon Mac Studio, JDK 25, loopback, 5 interleaved rounds (old/new swapping who goes first), 200k messages a cell, the peer a blocking reader on its own thread, CPU = whole-process CPU time; Linux x86-64 box (alien), same harness: 64 B x 1000 1.54 -> 3.52 M msg/s, 1000 -> 1 call, 0.55 -> 0.15 us/msg; 64 B x 100 0.32 -> 0.51 M msg/s, 100 -> 1; 512 B x 100 0.30 -> 0.46 M msg/s; 512 B x 1000 1.17 -> 1.51 M msg/s, 1000 -> 2; single message 6.18 -> 5.51 k/s (64 B), 6.17 -> 4.81 k/s (512 B) (a loaded host, loopback round trips of ~100 us); first-message p50 64 B x 100 91 -> 107 us, x 1000 109 -> 178 us; base `60fd7baaf`, new this commit

Where the time goes: a burst's cost per message is the encode into the run (the floor) plus one flush per burst; the old path pays a gather-less `send` per message. A single message pays one dispatch and one flush for nothing, so keep `send` for lone messages. `write` sits at the buffer side's floor shape (encode into a run already held, no per-message handle); it does not use a chain, so no `appendOnceExact`/seal.
The single-message and first-message rows are the costs: a burst's first message leaves at the end of the turn, not at once.
Not measured: Kotlin/Native (macosArm64, linuxX64) and JS timing (the common tests pass there; Apple and Node routes use the sequential `writeGroup` default, so a burst over a run is one send per run there), Android, the Thunderbolt link between two hosts, TLS links (they take the existing per-write path through `now`/`write`).

## 2026-12-13: quiche checks a packet's reserved bits after the AEAD, and answers transport errors it used to swallow (a6/quiche-h3spec-deviations; base `f023b3356`)

The one per-packet change is `patchQuicheReservedBitsMustBeZero`: `recv_single` keeps the first byte `decrypt_hdr` wrote back and, after `decrypt_pkt`
has authenticated the packet, tests it against the reserved-bit mask (one byte load, an AND, a branch never taken). The other four patches run on
an error path (a transport parameter that fails to parse, a frame that runs past its packet, a first Initial that is refused) or once a handshake.

    Perf: QuicLongLivedStreamRoundTrip 64 B p50 48.8 -> 47.1 us, 1 KiB p50 49.9 -> 48.7 us, QuicStreamPerRequest p50 130.9 -> 120.4 us, QuicBulkThroughput 1057 -> 1025 MiB/s, B/op 817 -> 817, 825 -> 827, 6306 -> 6317, 11779 -> 11803; within noise
    Rig: JMH, Apple silicon desktop Mac, JDK 25, loopback, 6 interleaved rounds, -prof gc, 1 fork, 3 x 1 s warm-up and 5 x 1 s iterations (load 1 min 5.8 to 9.5); base f023b3356, new this commit

Every range overlaps (p50 64 B old 44.8-64.3, new 45.0-64.4; per request old 106.0-197.9, new 110.0-153.1; bulk old 798-1130, new 841-1156), and allocation is within 0.3%.
Not measured: Kotlin/Native, Linux, Android (the check is the same Rust line on every target).

## 2026-12-13: the default max UDP payload 1350 -> 1452 (A), and a probed ceiling of the interface's payload (B) (a6/payload-1452; base `6f637b9b8`, A `c30d0020c`, B `b7372cc37`)

Question (owner: "try it"): does advertising and probing toward 1452 instead of 1350 help a download under delay and loss, and does probing toward the interface payload (1472 over IPv4 on a 1500 link) on top of it add anything? A changes `QuicOptions.maxUdpPayloadSize`'s default; B makes `ceilingOn` return the interface payload whenever it exceeds the options' size (before, only above an Ethernet frame's 1500), keeping the options' size as the floor and the send size of unprobed paths.

Perf: 10 MiB download, our JVM client with library-default flow control (`jvmd`), median seconds (min-max) of 15 runs a cell (quic-go server and quiche server, RTT 100 ms, server egress 100 mbit, loss per direction; 10 runs in a second batch plus 5 in the first, same cells), old 1350 / A 1452 / B interface ceiling:
quic-go server loss 0.5 % 11.5 (2.5-32.0) / 21.0 (2.9-30.3) / 10.1 (2.5-31.9), loss 1 % 36.9 (14.4-43.2) / 36.0 (28.3-39.1) / 35.6 (30.8-38.7), loss 2 % 53.4 (46.4-61.2) / 47.9 (45.2-51.9) / 48.2 (36.4-55.3);
quiche server loss 0.5 % 3.1 (2.6-11.4) / 3.2 (2.8-5.1) / 2.9 (2.6-10.1), loss 1 % 3.4 (2.7-23.6) / 4.6 (3.0-22.4) / 3.5 (2.8-26.9), loss 2 % 5.7 (3.0-38.2) / 6.3 (2.8-28.2) / 6.0 (3.2-34.5);
loss 0, 5 runs: RTT 100 ms quic-go 2.4 / 2.4 / 2.4, quiche 2.6 / 2.6 / 2.6; RTT 300 ms quic-go 4.3 / 4.3 / 4.3, quiche 4.8 / 4.8 / 4.8; RTT 100 ms with both containers' eth0 MTU set to 1400, 3 runs: quic-go 2.4 / 2.4 / 2.4, quiche 2.6 / 2.6 / 2.6 (every run completed: the probes above 1400 are refused by the sender's kernel and the search settles below them).
Verdict: noise by the range rule everywhere, with one consistent direction: against the quic-go server at 2 % loss the median moves 53.4 -> 47.9 (A) and 48.2 (B) with the ranges overlapping (46.4-61.2 vs 45.2-51.9), the 52 -> 48 the first grid showed; at 0.5 % and 1 % and against the quiche server the ranges overlap and no direction holds (the quic-go 0.5 % cell is bimodal, 2.5 s or 30 s, and the quiche cells have a 20-38 s tail in all three builds). B is indistinguishable from A everywhere; no cell lost a run (every cell ok n/n).
Loopback JMH, 6 interleaved rounds (order rotated), p50 us / MiB/s / B/op, old / A / B: QuicLongLivedStreamRoundTrip 64 B 86.1 / 51.7 / 81.5, 1024 B 94.1 / 69.0 / 117.4, QuicStreamPerRequest 212.5 / 188.1 / 163.7, QuicBulkThroughput 720 / 860 / 811 MiB/s, B/op bulk 11974 / 11751 / 11573, long-lived 864 / 845 / 856, per-request 6402 / 6396 / 6333; the TcpRoundTrip and Netty controls (code identical) moved as much (TcpRoundTrip 64 p50 75.8 / 63.7 / 61.8; Netty long-lived 95.8 / 59.9 / 77.5): noise, and loopback is unaffected by design (its interface ceiling is 8972, above both options).
Rig: Linux x86-64 desktop (24 cores, other tenants' CI idle, load 0.3-10), Docker, two containers on a throw-away network, `tc netem` per container eth0, quic-go v0.65 interop server and quiche 0.30.0 upstream server (HTTP/0.9), `scripts/netem-bulk-grid.py` with `jvmd@<build>` clients interleaving the three jars rep by rep; JMH on an Apple silicon desktop Mac, JDK 25, loopback, 6 rounds, `-prof gc`, load 1 min 6-91 from other agents' runs (`-Djmh.ignoreLock=true`); base `6f637b9b8`.

What the default change touches. Default `maxUdpPayloadSize` 1350 -> 1452 (the payload a 1500 MTU carries over IPv6, quic-go's value). The core never sends it unprobed: `DatagramSize.Probed` (what every production connect and serve uses) starts every path at 1200 and probes toward the options' size once it has sent twenty probes' worth (29040 bytes now, 27000 before), so a path that carries less settles lower: the new `theDefaultSizeNeverSendsDataLargerThanTheLinkCarriesAndTheTransferCompletes` runs a 4 MiB transfer both ways over a link that carries 1350 and checks that only probes (three a size) exceed it, that probing starts after twenty 1200-byte datagrams, and that datagrams above 1200 that the link carries follow. `DatagramSize.Configured` sends at the options' size from the start; no production path uses it (tests and the replay of recordings do), and it is documented as such. Receive buffers: `DatagramClass.Standard` is 1500 bytes, `DATAGRAM_ROOM` (a received DATAGRAM frame's room) was 1350 and is 1500, a DATAGRAM frame within a 1452-byte datagram is at most about 1420 bytes. The first congestion window stays 12 x 1200 = 14400 bytes (quiche's ten datagrams of 1452 are 14520 under Configured sizing); its KDoc no longer claims "no less than ten datagrams". Not measured: Apple native and Android.

## 2026-12-13: adaptive read size over the wire (TB5, Mac to Mac) and under Linux TLS (a6/tb5-rest; base `6f637b9b8`, new `baa9da618`; nothing in the library changed)

**Question.** The adaptive read size (64 KiB floor, 128 KiB ceiling on plain JVM/Android reads, io_uring and Apple NW; JVM TLS kept at the floor) merged after `6f637b9b8`. Does it show over a real link between two Macs, and does the native Linux TLS path, which adapts too, lose anything?

**Method.** `knbench` wire harness (`scripts/udp-baseline/run.py`, plus the TLS rows of `a6/tls-bench`, applied uncommitted to both trees) built from each commit: JVM (FFM, JDK 25) and Kotlin/Native macOS arm64. The laptop and the Studio over the Thunderbolt 5 bridge, both directions; rows JVM to JVM, Kotlin/Native to Kotlin/Native, and Kotlin/Native client to JVM server (the `tb5x` rows of the earlier entry, now with TLS as well). 7 rounds; per round the 6 rows rotated, old and new of one row back to back, the first side alternating by round; one fresh server per row per round, one client process per benchmark, 2 s warm-up then 5 x 1 s (bulk 2 s). Cells are the median over rounds of the iteration medians with [min..max] over rounds; the verdict is the range rule (a win or a loss only when the ranges do not overlap). Every run's route was `bridge0` and its interface byte counters moved by about the transferred bytes. Nobody waited for an idle machine: client 1-minute load was 1.8 to 10.1 on the laptop and 3.8 to 84.3 on the Studio (Studio server 1.9 to 58.4), other agents' builds; every cell has loaded runs on both sides, so spread is wide (a p50 up to 10x).

| row | benchmark | metric | 6f637b9b8 median [min..max] | baa9da618 median [min..max] | delta | verdict |
|---|---|---|---|---|---|---|
| laptop-to-studio-jvm-jvm | wireQuicBulk | MiB/s | 970.5 [779.8..1,156.7] | 935.3 [354.9..1,094.3] | -3.6% | inconclusive |
| laptop-to-studio-jvm-jvm | wireQuicHandshake1 | handshakes/s | 829 [716..905] | 823 [654..947] | -0.6% | inconclusive |
| laptop-to-studio-jvm-jvm | wireQuicRtt64 | p50 us | 136.0 [112.6..170.0] | 140.2 [118.7..372.3] | +3.1% | inconclusive |
| laptop-to-studio-jvm-jvm | wireTcpBulk | MiB/s | 7,677.7 [6,971.7..7,829.4] | 7,119.5 [5,396.3..7,475.1] | -7.3% | inconclusive |
| laptop-to-studio-jvm-jvm | wireTcpRtt64 | p50 us | 76.2 [71.5..103.6] | 74.6 [69.5..117.5] | -2.0% | inconclusive |
| laptop-to-studio-jvm-jvm | wireTlsBulk | MiB/s | 1,780.3 [1,537.6..1,811.7] | 1,695.6 [1,278.5..1,919.0] | -4.8% | inconclusive |
| laptop-to-studio-jvm-jvm | wireTlsHandshake1 | handshakes/s | 663 [468..724] | 662 [614..738] | -0.1% | inconclusive |
| laptop-to-studio-jvm-jvm | wireTlsRtt1024 | p50 us | 86.1 [78.2..106.9] | 87.7 [79.9..117.1] | +1.8% | inconclusive |
| laptop-to-studio-jvm-jvm | wireTlsRtt64 | p50 us | 82.4 [76.2..106.5] | 84.1 [77.7..128.3] | +2.0% | inconclusive |
| laptop-to-studio-jvm-jvm | wireUdpEcho64 | p50 us | 121.3 [93.3..137.4] | 122.4 [99.3..213.1] | +0.9% | inconclusive |
| laptop-to-studio-kn-jvm | wireQuicBulk | MiB/s | 973.1 [478.4..1,167.2] | 746.9 [413.3..1,184.7] | -23.2% | inconclusive |
| laptop-to-studio-kn-jvm | wireQuicHandshake1 | handshakes/s | 443 [393..490] | 416 [386..519] | -6.0% | inconclusive |
| laptop-to-studio-kn-jvm | wireQuicRtt64 | p50 us | 164.1 [139.5..318.9] | 192.2 [140.9..289.2] | +17.2% | inconclusive |
| laptop-to-studio-kn-jvm | wireTcpBulk | MiB/s | 4,906.9 [4,643.1..5,120.2] | 4,963.5 [4,694.0..5,213.2] | +1.2% | inconclusive |
| laptop-to-studio-kn-jvm | wireTcpRtt64 | p50 us | 97.2 [90.7..139.8] | 106.7 [92.2..130.2] | +9.8% | inconclusive |
| laptop-to-studio-kn-jvm | wireTlsBulk | MiB/s | 2,218.0 [1,953.8..2,458.2] | 2,149.0 [1,206.4..2,427.3] | -3.1% | inconclusive |
| laptop-to-studio-kn-jvm | wireTlsHandshake1 | handshakes/s | 299 [266..379] | 278 [243..360] | -6.9% | inconclusive |
| laptop-to-studio-kn-jvm | wireTlsRtt1024 | p50 us | 107.5 [99.5..129.9] | 119.9 [93.2..132.8] | +11.6% | inconclusive |
| laptop-to-studio-kn-jvm | wireTlsRtt64 | p50 us | 104.3 [98.2..126.0] | 114.1 [97.0..131.9] | +9.3% | inconclusive |
| laptop-to-studio-kn-jvm | wireUdpEcho64 | p50 us | 111.0 [99.2..147.2] | 133.2 [100.1..161.5] | +20.0% | inconclusive |
| laptop-to-studio-kn-kn | wireQuicBulk | MiB/s | 911.6 [314.4..1,116.8] | 932.3 [334.6..1,070.1] | +2.3% | inconclusive |
| laptop-to-studio-kn-kn | wireQuicHandshake1 | handshakes/s | 476 [371..495] | 444 [415..525] | -6.8% | inconclusive |
| laptop-to-studio-kn-kn | wireQuicRtt64 | p50 us | 171.2 [163.3..252.0] | 163.8 [145.1..232.1] | -4.4% | inconclusive |
| laptop-to-studio-kn-kn | wireTcpBulk | MiB/s | 2,835.5 [2,271.7..3,321.3] | 4,758.9 [3,505.1..5,058.4] | +67.8% | win |
| laptop-to-studio-kn-kn | wireTcpRtt64 | p50 us | 113.4 [101.5..130.0] | 108.2 [100.1..126.0] | -4.6% | inconclusive |
| laptop-to-studio-kn-kn | wireUdpEcho64 | p50 us | 112.1 [101.0..142.8] | 122.0 [100.9..182.1] | +8.8% | inconclusive |
| studio-to-laptop-jvm-jvm | wireQuicBulk | MiB/s | 410.9 [154.5..500.5] | 469.4 [113.4..615.9] | +14.2% | inconclusive |
| studio-to-laptop-jvm-jvm | wireQuicHandshake1 | handshakes/s | 255 [203..333] | 239 [139..404] | -6.5% | inconclusive |
| studio-to-laptop-jvm-jvm | wireQuicRtt64 | p50 us | 207.2 [187.5..889.8] | 208.2 [182.7..2,083.7] | +0.5% | inconclusive |
| studio-to-laptop-jvm-jvm | wireTcpBulk | MiB/s | 4,151.5 [3,546.2..6,254.4] | 5,589.2 [3,088.5..7,865.6] | +34.6% | inconclusive |
| studio-to-laptop-jvm-jvm | wireTcpRtt64 | p50 us | 96.8 [80.9..173.6] | 98.2 [87.7..145.3] | +1.5% | inconclusive |
| studio-to-laptop-jvm-jvm | wireTlsBulk | MiB/s | 885.4 [445.3..1,573.7] | 920.5 [744.4..997.3] | +4.0% | inconclusive |
| studio-to-laptop-jvm-jvm | wireTlsHandshake1 | handshakes/s | 323 [255..439] | 306 [211..369] | -5.2% | inconclusive |
| studio-to-laptop-jvm-jvm | wireTlsRtt1024 | p50 us | 102.2 [83.0..197.9] | 108.5 [80.5..155.0] | +6.1% | inconclusive |
| studio-to-laptop-jvm-jvm | wireTlsRtt64 | p50 us | 97.9 [79.9..152.4] | 108.8 [80.6..163.0] | +11.2% | inconclusive |
| studio-to-laptop-jvm-jvm | wireUdpEcho64 | p50 us | 113.6 [99.1..156.3] | 129.8 [91.4..158.5] | +14.2% | inconclusive |
| studio-to-laptop-kn-jvm | wireQuicBulk | MiB/s | 431.3 [157.5..493.1] | 497.6 [165.1..521.1] | +15.4% | inconclusive |
| studio-to-laptop-kn-jvm | wireQuicHandshake1 | handshakes/s | 260 [203..312] | 257 [162..293] | -0.9% | inconclusive |
| studio-to-laptop-kn-jvm | wireQuicRtt64 | p50 us | 256.5 [198.0..614.1] | 321.6 [209.9..603.2] | +25.4% | inconclusive |
| studio-to-laptop-kn-jvm | wireTcpBulk | MiB/s | 2,715.1 [1,133.0..4,805.1] | 3,076.4 [1,452.0..4,643.5] | +13.3% | inconclusive |
| studio-to-laptop-kn-jvm | wireTcpRtt64 | p50 us | 101.2 [88.0..127.0] | 96.3 [87.6..188.4] | -4.8% | inconclusive |
| studio-to-laptop-kn-jvm | wireTlsBulk | MiB/s | 2,088.5 [812.2..2,318.6] | 2,019.8 [1,067.9..2,263.8] | -3.3% | inconclusive |
| studio-to-laptop-kn-jvm | wireTlsHandshake1 | handshakes/s | 249 [184..275] | 212 [163..281] | -14.8% | inconclusive |
| studio-to-laptop-kn-jvm | wireTlsRtt1024 | p50 us | 111.5 [94.2..155.1] | 104.7 [94.6..165.8] | -6.1% | inconclusive |
| studio-to-laptop-kn-jvm | wireTlsRtt64 | p50 us | 102.4 [95.3..166.3] | 103.3 [93.7..142.5] | +0.9% | inconclusive |
| studio-to-laptop-kn-jvm | wireUdpEcho64 | p50 us | 122.2 [96.3..192.1] | 116.8 [107.2..231.6] | -4.4% | inconclusive |
| studio-to-laptop-kn-kn | wireQuicBulk | MiB/s | 331.6 [118.4..528.8] | 345.6 [165.5..572.9] | +4.2% | inconclusive |
| studio-to-laptop-kn-kn | wireQuicHandshake1 | handshakes/s | 236 [205..279] | 229 [186..322] | -3.3% | inconclusive |
| studio-to-laptop-kn-kn | wireQuicRtt64 | p50 us | 588.4 [259.8..910.0] | 607.2 [449.7..1,287.7] | +3.2% | inconclusive |
| studio-to-laptop-kn-kn | wireTcpBulk | MiB/s | 2,843.6 [1,203.2..3,336.7] | 2,381.4 [1,355.7..4,847.1] | -16.3% | inconclusive |
| studio-to-laptop-kn-kn | wireTcpRtt64 | p50 us | 127.2 [97.0..177.5] | 115.8 [95.7..187.0] | -9.0% | inconclusive |
| studio-to-laptop-kn-kn | wireUdpEcho64 | p50 us | 115.6 [101.1..252.0] | 118.0 [102.0..154.1] | +2.1% | inconclusive |

**Linux TLS, loopback, `knbench` linuxX64 release on the Linux box (cores 4 to 11, 9 interleaved rounds, 3 s warm-up, 5 x 1 s, load 0.1 to 5.1), TLS server and client both this library:** `tlsGathered<N>` is a 64 B header and an N-byte body in one gathered write, echoed; `tlsRoundTrip65600` is one 65,600 B write; `tcpGathered65536` is the plain control.

| benchmark | metric | old median [min..max] | new median [min..max] | delta | verdict |
|---|---|---|---|---|---|
| tcpGathered65536 | gc collections | 506 [487-532] | 662 [615-671] | +30.8% | (info) |
| tcpGathered65536 | objects/op | 148.7 [147.5-153] | 127.6 [123.9-130.9] | -14.2% | improvement |
| tcpGathered65536 | p50 us | 278.3 [266.6-287.2] | 274.2 [258.6-287.2] | -1.5% | neutral |
| tlsGathered1024 | gc collections | 865 [823-921] | 871 [811-1019] | +0.7% | (info) |
| tlsGathered1024 | objects/op | 221 [220-221.7] | 220.8 [219.9-221.7] | -0.1% | neutral (<1%) |
| tlsGathered1024 | p50 us | 298.9 [277.8-316.9] | 299.3 [252.5-326.5] | +0.1% | neutral |
| tlsGathered262144 | gc collections | 4125 [3905-4389] | 4142 [3986-4318] | +0.4% | (info) |
| tlsGathered262144 | p50 us | 555.8 [513.5-574.5] | 541.2 [521.8-572.7] | -2.6% | neutral |
| tlsGathered65536 | gc collections | 1753 [1468-1804] | 1695 [1106-1828] | -3.3% | (info) |
| tlsGathered65536 | objects/op | 338.1 [334.7-347.7] | 338.4 [332.8-350] | +0.1% | neutral (<1%) |
| tlsGathered65536 | p50 us | 378.6 [365.4-439.8] | 388.5 [360.1-585.6] | +2.6% | neutral |
| tlsRoundTrip64 | gc collections | 802 [732-854] | 771 [716-849] | -3.9% | (info) |
| tlsRoundTrip64 | objects/op | 105 [104.9-105.1] | 105 [104.9-105.2] | +0.0% | neutral (<1%) |
| tlsRoundTrip64 | p50 us | 159 [140.2-174.3] | 166.2 [147.7-177.3] | +4.6% | neutral |
| tlsRoundTrip65600 | gc collections | 80 [59-201] | 77 [46-426] | -3.8% | (info) |
| tlsRoundTrip65600 | objects/op | 316.5 [308.6-327.6] | 318.9 [305.7-334] | +0.7% | neutral (<1%) |
| tlsRoundTrip65600 | p50 us | 661.1 [530.9-901.7] | 549.7 [428.4-915.8] | -16.9% | neutral |

**Findings.**
- Wire, TB5: one win, laptop to Studio Kotlin/Native TCP bulk 2,836 -> 4,759 MiB/s (+68%, ranges 2,272..3,321 and 3,505..5,058). Every other cell, 51 of 52, overlaps; no loss clears the range rule. Several medians lean one way (JVM TCP bulk laptop to Studio -7%, Kotlin/Native client to JVM server QUIC round trip +17 to +25%, TLS handshake -15% studio to laptop), but each sits inside spreads that the rig load explains (a handshake or round trip on a loaded Studio spans 2x to 10x). Not a regression to chase; not a proven neutral either: more rounds on a quiet rig would be needed to narrow the +-10% round trips.
- Linux TLS: neutral on every row. No row's ranges separate; the 65,600 B write is 661 -> 550 us p50 (-17%) but its ranges overlap widely (531..902, 428..916). Objects per op equal (105, 221, 338, 317 to 319). This is expected: `SSL_read` hands back at most one TLS record (16 KiB) a call, so a read never fills a 64 KiB room and the policy never grows; the Linux TLS path stays at the floor in practice and `AdaptiveReadSize(floor, floor)` would change nothing measurable. No code change made; the branch `a6/linux-tls-read-floor` was not created. The plain control moved as the adaptive change intends: 65,600 B gathered objects per op 148.7 -> 127.6 (-14%, ranges disjoint), p50 278 -> 274 us (neutral).

**Not measured:** a quiet-rig pass (the Studio was never below load 3.8 as a client and reached 84; there was no idle window and none was waited for); `wireQuicHandshake8`, `wireQuicPeers256`, `wireUdpWindow64`; Linux or Windows machines over the wire (Linux TLS over the wire is blocked as in the earlier entry: the K/N Linux client could not use an IP literal host; only the loopback rows above); the adaptive growth itself over TB5 on JVM bulk (the JVM wire client writes 64 KiB blocks; the Kotlin/Native TCP bulk gain is the one cell that shows it); Android and iOS devices. The earlier alpha05 against alpha06 TB5 entry lives on `a6/tls-bench` (4ea44360d), not in this base.

## 2026-12-13: a QUIC client given an IP address sends no SNI and verifies against IP SANs (a6/quic-sni; base `3866e736c`)

Not an I/O-path change, so no A/B was run: the patch is in quiche's `set_host_name`, which runs once per connection while the client's
TLS state is built (a parse of the host string, then `X509_VERIFY_PARAM_set1_ip` in place of the SNI extension and `set1_host`). No packet,
loop, socket or stream code is touched. Behaviour: an IPv4, IPv6 or bracketed IPv6 host is no `server_name` on the wire (RFC 6066 section 3)
and is matched against the certificate's IP addresses; any other name takes upstream's path unchanged.
    Perf: none claimed; not measured (handshake configuration only, once per connection)

## 2026-12-13: the H2 client answers frames on a closed stream (STREAM_CLOSED), without cost on the frame path

The client now remembers the last 32 streams the server finished or reset and answers a late DATA or HEADERS with RST_STREAM(STREAM_CLOSED)
(a stream error) or, after both sides ended, a connection error; frames in flight when this side reset or cancelled a stream stay ignored and
their window credited. The check runs once per DATA or HEADERS frame (a slot compare; the 32-entry scan only when the stream has no live slot).
    Perf: one connection, one GET plus one POST exchange (head, content, trailers, the harness's flush and feed): 1056 -> 1061 ns median a
          pair (old 1045..1069, new 1042..1107 over 8 interleaved rounds, 40 x 500 pairs a round); within noise. Allocation: the zero-byte
          gate (`H2AllocationTest`, both tests) holds.
    Rig: Mac Studio JVM 21, MachineHarness over the scripted link (no socket), 8 interleaved rounds old/new; base c5ce4ba95, new this commit.
          No JMH h2 client benchmark exists: this timing is a throwaway copy of the allocation test's exchange loop, not committed.
          Not measured: a network socket, TLS, Android, Kotlin/Native.

## 2026-12-13: the QUIC loop's sleep moves behind the loop contract (a6/loop-contract; base `14f121220`)

**Question:** does driving QUIC's `Loop` through `LoopPass` + `PollingDriver` (one interface call a pass, a second only when it sleeps) cost anything? It should not: the seam is per pass, never per packet.

    Perf: quicLongLived64 p50 204.6 -> 202.0 us, quicBulk 230.2 -> 229.4 MiB/s, quicStreamPerRequest64 p50 274.7 -> 279.0 us, objects/op 29.96 -> 29.98 and 199.6 -> 199.5; within noise
    Rig: linuxX64 knbench release, x86-64 desktop, cpuset 4-11, loopback, 6 interleaved rounds (load 1 min max 11.0); base 14f121220, new 0a165e298

tcpRoundTrip64 (control, io_uring, code unchanged): p50 152.1 -> 158.1 us, inside the base range 145.8-194.4; objects/op 100.2 both.

    Perf: QuicLongLivedStreamRoundTrip 64 B p50 68.7 -> 55.4 us, QuicBulkThroughput 905 -> 990 MiB/s, B/op 840 -> 830 and 11.65k -> 11.68k; within noise
    Rig: JMH, Apple silicon desktop Mac, JDK 25, loopback, 7 interleaved rounds (load 1 min max 25.4, other agents' JMH alternating); base 14f121220, new 0a165e298

Every range overlaps (p50 old 43.7-86.1, new 44.8-86.5; bulk old 663-1007, new 530-1148). The Netty benchmarks in the same runs (code identical on both sides) moved as much (p50 83.7 -> 57.5 us), so the Mac's spread here is load, not the change.

Not measured: Apple native (knbench macosArm64), Android.

## 2026-12-13: bulk download under delay and loss, our JVM client vs quic-go's client (a6/bulk-under-delay; base `e78fcbdee`; data collection, nothing in the library changed)

Question: a field run (min RTT ~618 ms, ~1 % loss, 10 MB from a quic-go server) hit a 100 s cap twice for our client while quic-go's own client took 14-30 s. Is our client slower, and is the 11-16 "1.1 MiB per RTT" download cap alive?

Perf: no fixed-window cap: 50 MB at loss 0, total seconds RTT 20/100/300/600 ms: library-default flow control 1.3/2.3/5.3/9.9, interop config 1.3/2.3/5.0/9.3, quic-go client 0.4/2.0/5.8/11.9 (a 1.1 MiB/RTT cap would be 27 s at 600 ms); max server cwnd 13 MB. Under loss: the quic-go SERVER is the limit, every client is slow; against quiche's server ours are at parity with quic-go's client; against quic-go's server ours are 0-35 % slower (tables), which is the same as stock quiche-client (56 s vs ours 48 s vs quic-go client 32-42 s at 100 ms / 2 %); clear only at 100 ms / 0.5 % (interop config 25-32 s vs 10-21 s) and 100 ms / 2 % (44-54 s vs 36-41 s).
Rig: alien (Linux, 24 cores, other tenants' CI idle during runs, load 0.4-10), two Docker containers on a throw-away network, `tc netem` on each container's eth0 (RTT split over both directions, loss per direction, server egress `rate 100mbit`, queue 2 x BDP; jitter row = 100 ms +-20 ms), servers quic-go v0.65 interop server and quiche 0.30.0 upstream `quiche-server` (HTTP/0.9, cubic), clients our JVM (FFM, JDK 25, diag natives for qlog) in three configs, quic-go interop client; hq-interop, one 10 MiB file; wall time of the client process (JVM start ~0.8-1.2 s included: rows at loss 0 and 20 ms understate us); `scripts/netem-bulk-grid.py`. 5 reps for RTT 20/100 (clients jvm = interop flow control 64/16 MiB, jvmd = library-default FlowControl, qgo), 2 reps for RTT 300/600 and the jitter row (jvmd, jvmm = jvmd + max_udp_payload_size 1452, qgo), timeout 100 s (150 s for RTT 20/100). Not measured: 50 MB with loss, the Kotlin/Native client, the quiche-server patched tree, JNI backend, a bandwidth other than 100 Mbit, ECN, loopback regression rows (no library code changed).

What the qlogs say (RTT 100 ms, loss 2 %, quic-go server): both transfers are loss-bound (cwnd median 24-29 KB, ~180 data packets a second), as Reno-style Mathis predicts (rate ~ MSS / (RTT sqrt(p))): about 0.2-0.3 MiB/s at 0.5-2 %. Real drops are identical (178-200 lost of ~8000 sent, none spurious). Two receiver-side differences move the sender: (1) our `max_udp_payload_size` is 1350 (QuicOptions default) against quic-go's 1452, so the server sends 1300-byte datagrams to us and 1400-byte to its own client: 7 % more packets; advertising 1452 took our median 52 -> 48 s (ranges 49-55 vs 44-51); (2) our ACK cadence is one ACK per ~2 data packets (4000-4700 ACKs) against quic-go's one per ~3.4 (2300), and the server cuts its window 69-72 times against 48-57; stock quiche-client does the same as we do and is slower still. Both are properties of quiche's receiver, not of our driver. A 600 ms / 1 % per-direction path takes 180-224 s for ANY client from the quic-go server, so the field's 14-30 s for quic-go's client means that path's loss was far lighter or bursty than uniform netem: only the netem grid is meaningful here.
Rejected / not done: raising `maxUdpPayloadSize` to 1452 by default (advertising is safe for a peer with its own DPLPMTUD, but the same option is our send size and a larger default is an owner decision: 4 % at most on the grid); changing the ACK cadence (quiche has no ACK_FREQUENCY, so it is a patch of its ack policy, and the effect is a sender-side CC artefact: fewer ACKs batch loss detection into fewer window cuts, not a real efficiency).


server = qgo: median s (min-max; ok/n), 10 MiB

| cell | jvm | jvmd | jvmm | qgo |
|---|---|---|---|---|
| rtt20_jit0_loss0 | 1.8 (2-2; 5/5) | 1.9 (2-2; 5/5) | - | 1.0 (1-1; 5/5) |
| rtt20_jit0_loss0.5 | 2.0 (2-3; 5/5) | 2.8 (2-6; 5/5) | - | 1.8 (1-3; 5/5) |
| rtt20_jit0_loss1 | 7.2 (4-8; 5/5) | 8.0 (4-9; 5/5) | - | 5.7 (2-6; 5/5) |
| rtt20_jit0_loss2 | 7.2 (6-12; 5/5) | 9.0 (6-12; 5/5) | - | 8.1 (5-8; 5/5) |
| rtt100_jit0_loss0 | 2.4 (2-3; 5/5) | 2.5 (2-3; 5/5) | - | 1.6 (2-2; 5/5) |
| rtt100_jit0_loss0.5 | 27.4 (25-32; 5/5) | 18.7 (3-31; 5/5) | - | 18.6 (10-21; 5/5) |
| rtt100_jit0_loss1 | 34.7 (27-40; 5/5) | 37.2 (17-40; 5/5) | - | 21.7 (18-34; 5/5) |
| rtt100_jit0_loss2 | 51.2 (44-54; 5/5) | 51.1 (49-55; 4/4) | - | 37.7 (36-41; 5/5) |
| rtt100_jit40_loss0.5 | - | 24.7 (20-29; 2/2) | 20.9 (17-25; 2/2) | 18.7 (16-21; 2/2) |
| rtt300_jit0_loss0 | - | 4.4 (4-5; 2/2) | 4.3 (4-4; 2/2) | 3.5 (3-3; 2/2) |
| rtt300_jit0_loss0.5 | - | 86.7 (86-88; 2/2) | 75.3 (63-87; 2/2) | 58.3 (50-67; 2/2) |
| rtt300_jit0_loss1 | - | timeout 0/2 | 73.1 (73-73; 1/2) | 83.1 (70-97; 2/2) |
| rtt300_jit0_loss2 | - | timeout 0/2 | timeout 0/2 | timeout 0/2 |
| rtt600_jit0_loss0 | - | 7.3 (7-7; 2/2) | 7.4 (7-7; 2/2) | 6.6 (7-7; 2/2) |
| rtt600_jit0_loss0.5 | - | timeout 0/2 | timeout 0/2 | 82.7 (77-88; 2/2) |
| rtt600_jit0_loss1 | - | timeout 0/2 | timeout 0/2 | timeout 0/2 |
| rtt600_jit0_loss2 | - | timeout 0/2 | timeout 0/2 | timeout 0/2 |

server = quiche: median s (min-max; ok/n), 10 MiB

| cell | jvm | jvmd | jvmm | qgo |
|---|---|---|---|---|
| rtt20_jit0_loss0 | 1.9 (2-2; 5/5) | 1.9 (2-2; 5/5) | - | 1.1 (1-1; 5/5) |
| rtt20_jit0_loss0.5 | 1.9 (2-2; 5/5) | 1.9 (2-2; 5/5) | - | 1.1 (1-1; 5/5) |
| rtt20_jit0_loss1 | 1.9 (2-2; 5/5) | 2.0 (2-7; 5/5) | - | 1.1 (1-1; 5/5) |
| rtt20_jit0_loss2 | 1.9 (2-5; 5/5) | 2.2 (2-9; 5/5) | - | 1.1 (1-5; 5/5) |
| rtt100_jit0_loss0 | 2.6 (3-3; 5/5) | 2.6 (3-3; 5/5) | - | 1.7 (2-2; 5/5) |
| rtt100_jit0_loss0.5 | 3.6 (3-7; 5/5) | 6.8 (3-14; 5/5) | - | 3.0 (2-5; 5/5) |
| rtt100_jit0_loss1 | 3.1 (3-26; 5/5) | 4.9 (3-9; 5/5) | - | 2.7 (2-7; 5/5) |
| rtt100_jit0_loss2 | 7.0 (3-26; 5/5) | 4.8 (3-33; 5/5) | - | 12.2 (5-33; 5/5) |
| rtt100_jit40_loss0.5 | - | 3.8 (4-4; 2/2) | 5.4 (3-8; 2/2) | 2.7 (2-3; 2/2) |
| rtt300_jit0_loss0 | - | 4.9 (5-5; 2/2) | 5.0 (5-5; 2/2) | 3.8 (4-4; 2/2) |
| rtt300_jit0_loss0.5 | - | 5.6 (5-6; 2/2) | 6.0 (6-6; 2/2) | 9.8 (5-15; 2/2) |
| rtt300_jit0_loss1 | - | 10.3 (6-15; 2/2) | 12.1 (7-18; 2/2) | 7.4 (5-10; 2/2) |
| rtt300_jit0_loss2 | - | 12.7 (10-15; 2/2) | 14.3 (9-19; 2/2) | 12.0 (7-17; 2/2) |
| rtt600_jit0_loss0 | - | 8.6 (9-9; 2/2) | 8.9 (9-9; 2/2) | 7.1 (7-7; 2/2) |
| rtt600_jit0_loss0.5 | - | 15.3 (15-15; 2/2) | 11.2 (10-12; 2/2) | 16.1 (11-21; 2/2) |
| rtt600_jit0_loss1 | - | 11.1 (11-12; 2/2) | 14.5 (12-17; 2/2) | 12.4 (12-13; 2/2) |
| rtt600_jit0_loss2 | - | 18.4 (15-22; 2/2) | 22.0 (21-23; 2/2) | 17.8 (12-23; 2/2) |


## 2026-12-12: qlog out of the shipped natives, fat LTO and panic=abort (a6/quiche-size; base `157ad3492`)

**Question:** what do the shipped quiche natives cost in bytes, and does the smaller build move the transport? Changes: cargo `lto=fat` and `panic=abort` for every quiche build (Windows MinGW included), and the `qlog` cargo feature only in the diagnostic flavour `libquiche_diag`. No `opt-level=s`, no size-optimised BoringSSL.

| artifact | base | LTO + qlog | shipped (LTO, no qlog) | shipped vs base |
|---|---|---|---|---|
| iOS minimal app, binary (dead_strip, strip -x) | 2,267,496 B | | 1,716,008 B | -24.3% |
| iOS minimal app, zip | 1,076,557 B | 975,513 B | 902,749 B | -16.1% |
| macOS arm64 dylib, stripped | 2,492,320 B | 2,359,888 B | 1,962,800 B | -21.2% |
| Linux x86-64 libquiche.so | 2,882,600 B | 2,847,216 B | 2,488,272 B | -13.7% |
| Android arm64-v8a libquiche.so | 2,723,528 B | 2,673,400 B | 2,240,280 B | -17.7% |
| Android armeabi-v7a | 1,709,668 B | 1,681,372 B | 1,437,300 B | -15.9% |
| Android x86_64 | 2,974,248 B | 2,926,144 B | 2,571,728 B | -13.5% |

In-process sizebench (one pinned core, 8 interleaved rounds, medians): bulk 546.4 MiB/s base, 590.5 shipped (+8.1%, ranges disjoint); handshakes/s 1170.7 vs 1174.7 (noise); ping-pong echoes/s 236,971 vs 286,958 (+21.1%, minimum of base range overlaps slightly).

knbench on the K/N linuxX64 executables (base `157ad3492` vs this commit), 6 interleaved rounds, cores 4-11, load 0.8-2.0: quicBulk 229.7 vs 228.9 MiB/s (-0.3%, neutral); quicLongLived64 mean 206.5 vs 201.9 us (-2.2%, neutral), p50 195.6 vs 187.6 us, p99 400.8 vs 399.6 us, objects/op 30.07 vs 30.08.

Rig: Apple silicon laptop for the Apple and Android sizes, x86-64 box (WSL2) for Linux sizes, sizebench and knbench.

Not measured: Windows DLL size, qlog-on throughput of the diag flavour beyond the sizebench row, devices other than the allocation gate.

## 2026-12-12: a gathered write is one operation on every TCP engine (S1; base `7cd88382c`)

**Question:** `writeGathered(header, body)` was the default `ByteSink` one: one awaited `writeFully` per buffer, so two OS calls (two `write`, two `nw_connection_send`, two Node writes). `PackingWriter.writeGroup` now offers the buffers to the write queue in one compare-and-set and the sink leaves them as one gather (`writev` / `sendmsg` / one `nw_connection_send` / one corked flush). Does it cost anything?

**OS operations for a 64 B header + 1 KiB body** (`GatherOsCallTests`, the write path's own counters, `WriteCounting`): one gather = 1 operation naming 2 buffers; the same two buffers as two writes = 2 operations, on JVM (owned loop), macOS and iOS simulator (Network.framework), Node and Linux (io_uring).

**Allocation, the thing to watch.** The old serial path allocated nothing on a free link (`writeNow`). The group path did one object per buffer plus a continuation. `PackingWriter.writeGroupNow` is the same free-link path for a group: the members are the writer's own reused ones (the last is its `NowWrite`, the rest are reused `GroupLead`s), so it is allocation-free once the writer has seen a group that long (`TransportPoolAllocationTest.aGroupWrittenOnAFreeLinkAllocatesNothing`, 0 B a round, also with C2 off). On a real seat the JDK's own gathering `write(ByteBuffer[], ...)` allocates 80 B a call (its `IOVecWrapper` shadows; the same on a bare `SocketChannel`), so `SeatAllocationTest.aGroupWrittenInlineOnASeatAllocatesNothing` gates the seat's cost equal to a bare channel's, not 0. No gate was raised. Found on the way: a group's second and later buffers were counted as other writers by the seat's contention gauge, which on a dear link (slow sends) moved the whole link to "wait a turn"; `PackingWriter.callersIn` counts callers, not buffers.

Rig: Apple silicon Mac, JDK 25, loopback, load average 6 to 12 (other agents), JMH `TcpGatheredRoundTrip` (64 B header + body, echoed back and read in full), one fork, 3 x 1 s warm-up, 6 to 8 x 1 s iterations, rounds interleaved old/new (8 rounds at 1 KiB, 10 at 64 KiB). Native: `scripts/native-bench/ab.sh`, 6 interleaved rounds, K/N release executables, macOS on the same Mac (load 6 to 12), Linux x86-64 box under WSL2 pinned to cores 4-11 (load 1 to 3.4). A = `7cd88382c` + the bench commit, B = the same plus this change.

| Case | A median (min-max) | B median (min-max) | B vs A |
|---|---|---|---|
| JVM JMH, body 1 KiB, p50 us | 46.0 (41.8-71.6) | 36.0 (34.5-39.4) | -22%, clear |
| JVM JMH, body 1 KiB, mean us | 53.8 (46.6-79.4) | 42.4 (37.1-52.2) | -21%, clear |
| JVM JMH, body 1 KiB, p99 us | 114.2 (101.4-202.0) | 104.6 (91.1-137.7) | -8%, noise |
| JVM JMH, body 64 KiB, p50 us | 55.8 (50.5-101.2) | 65.7 (65.3-68.4) | +18%, **worse** |
| JVM JMH, body 64 KiB, mean us | 65.7 (53.2-105.9) | 69.0 (65.4-80.0) | +5%, noise |
| JVM JMH, body 64 KiB, p99 us | 128.9 (110.3-226.3) | 130.9 (86.5-194.0) | noise |
| macOS native, 1 KiB, objects/op | 137.6 (130.5-139.8) | 73.0 (73.0-73.0) | -47%, clear |
| macOS native, 1 KiB, p50 us | 74.3 (63.1-116.4) | 60.1 (55.6-74.7) | -19%, clear |
| macOS native, 64 KiB, objects/op | 152.1 (148-154.9) | 171.7 (171.5-173.4) | +13%, **worse** |
| macOS native, 64 KiB, p50 us | 108.6 (90.7-140.9) | 114.1 (97.1-144) | +5%, noise |
| Linux native, 1 KiB, mean us | 304.5 (261.9-310.5) | 169.3 (159.7-184.3) | -44%, clear |
| Linux native, 1 KiB, objects/op | 210.4 (210.2-210.7) | 112.2 (112.2-112.3) | -47%, clear |
| Linux native, 64 KiB, mean us | 308.4 (295.2-332) | 290.1 (283.5-302.6) | -6%, clear |
| Linux native, 64 KiB, objects/op | 253.6 (246.7-260.5) | 149.1 (147.7-151) | -41%, clear |
| tcpRoundTrip64 (no gather), macOS / Linux, objects/op | 69.0 / 100.2 | 69.0 / 100.2 | unchanged |

**The 64 KiB regressions are one cliff, not a trend.** A 64 KiB body plus the 64 B header is 65 600 bytes, one past 65 536. On the JVM, body sizes of 49 152 and 65 472 (total 65 536) are better with the change (p50 42.8 against 47.7 us, 49.6 against 51.8 us), 131 072 is equal (77.4 against 76.3 us): at 65 600 the gather is the one that does not fit the send buffer at once and resumes on the loop, where the old serial writes happened to fit. On Apple the same bytes cross `EarlySendSink.MAX_EARLY_BYTES` (64 KiB), so that gather completes when Network.framework answers (a suspension and its objects, +20 an op) where each old write was early. Not changed: both are the designs those paths already have for a write that does not fit.

Not measured: Windows, Android devices (the Android quick lane ran quic only), TLS (a TLS socket keeps the serial default), a server under many connections.

## 2026-12-12: native Linux runs one io_uring ring for TCP and UDP (F2; base `bd3dc2521`)

**Question:** the engine was compiled into `:tcp` and `:udp` separately, so a process using both owned two rings, two poller threads and two socket counts. It now lives once in `:io-loop` (one `IoUringManager`, one ring, one poller thread, one socket count). Does anything cost more?

**Cause of the first A/B's regression (+4 objects per TCP round trip, +22 on the mixed run).** The first build of the move measured `tcpRoundTrip64` at 123.9 objects/op against 119.9. Found by counting allocator calls per calling function under gdb (a breakpoint on `kotlin::alloc::CustomAllocator::Allocate`, frame 1 aggregated), base against new: `IoUringManager.drainSubmissionChannel` allocated twice as often, and nothing else moved. The engine hands each submission to the poller as a `(CPointer<io_uring_sqe>, Long) -> Unit`; a function type boxes both arguments on every call, and in the old layout (engine and callers in one module) the whole-program optimiser removed those two boxes, but across the klib boundary it cannot. `SubmissionRequest.prepareOp` is now a `fun interface SqePreparer` (`IoUringManager.kt`, `SqePreparer`; used at `drainSubmissionChannel`'s `request.prepareOp.prepare(sqe, userData)`), which takes both unboxed. Ruled out first, each by its own build: the `submitOnRing` wrapper (failure mapped inside the existing `try` instead: same 123.9), the new counters, the `platform.posix` import switch (syscalls per round trip equal under `strace -c`: `io_uring_enter`, `sendto`, `recvfrom`, `futex` per op within noise).

**Also fixed on the way.** The poller scanned its pending operations with `for ((k, v) in map)`, which allocates an entry object per pending operation twice per loop turn (the top allocator in both builds, 134 k calls in the gdb run). On one shared ring a parked UDP receive stays pending through every turn of the TCP traffic, so the mixed run paid more for it (+13 on the IPv4 mixed row before this). Both scans now iterate `values` (`PendingOperation` carries its `userData`). The eventfd wake-up and drain no longer open a `memScoped` (the wake-up allocated on the submitting thread whenever the loop slept).

Rig: x86-64 box under WSL2 (127.0.0.1 is a Hyper-V NIC, so `::1` rows are listed too), K/N release executables, pinned to cores 4-11, `scripts/native-bench/ab.sh`, 5 interleaved rounds, 3 s warm-up and 5 x 1 s iterations, load average 1.6 to 10 (another job ran during round 1). A = base `bd3dc2521` with the bench harness, B = the same plus this change.

| Benchmark | A median (min-max) | B median (min-max) | B vs A |
|---|---|---|---|
| tcpRoundTrip64 objects/op | 120.1 (119.9-120.2) | 100.3 (100.2-100.3) | -16.5% |
| udpEcho64 objects/op | 117.4 (117.4-117.4) | 101.4 (101.4-101.4) | -13.6% |
| udpEcho64V6 objects/op | 123.4 (123.3-123.4) | 111.4 (111.4-111.4) | -9.7% |
| tcpUdpMixed64 objects/op | 281.4 (279.6-285.2) | 243.2 (241.2-247.2) | -13.6% |
| tcpUdpMixed64V6 objects/op | 277.8 (276.9-279.0) | 243.0 (241.5-245.1) | -12.5% |
| tcpBurst16 objects/op | 16430 (16260-16830) | 16070 (15860-16500) | -2.2% |
| tcpRoundTrip64 mean us | 169.1 (162.8-202.4) | 171.1 (159.8-206.0) | +1.2%, inside spread |
| udpEcho64 mean us | 164.4 (148.1-231.6) | 163.2 (146.9-207.3) | -0.7% |
| udpEcho64V6 mean us | 63.87 (60.07-79.26) | 60.68 (60.51-65.42) | -5.0% |
| tcpUdpMixed64 mean us | 195.0 (191.8-277.6) | 193.9 (183.0-262.3) | -0.6% |
| tcpUdpMixed64V6 mean us | 115.0 (114.4-116.1) | 98.77 (94.18-103.2) | -14.1%, clear |
| tcpBurst16 msgs/s | 211.9k (201.4k-228.2k) | 224.3k (192.5k-231.6k) | +5.8%, inside spread |

**Reading:** objects/op is below base on every row, not merely equal: the unboxed submission and the entry-free scans save more than the module split cost. The earlier udpEcho64V6 "2 slow rounds" did not recur (five rounds: 60.1-79.3 us on A, 60.5-65.4 us on B; both sides have one slow round, so it is the rig). The `::1` mixed row is faster because one ring serves both transports with one wake-up thread, where two rings meant two. Per-op `CompletableDeferred` and `SubmissionRequest` allocation is unchanged (F9 removes it).
Not measured: linuxArm64, Pi, TLS, a real NIC.

## 2026-12-11: what an idle connection retains (data collection; nothing changed, base `273b7fd73`)

**Question:** per connection that has connected, echoed one small message and gone idle, how many bytes does the library hold, and does an idle connection own a read buffer (decides capacity by up to 10x)?

**Method:** `:tcp:retainedMemoryTest` and `:quic-quiche:retainedMemoryTest` (own tasks, out of `jvmTest`). One side in the measured JVM, the other in a JVM of its own, so only the measured side's connections count. Live heap (after collections until it stops shrinking) and the direct-buffer pool are read at 1,000 and at 10,000 idle connections; bytes per connection is the slope between them, so loops, pools and class loading are no part of it (the first 1,000 from baseline agree within 3%). Resident set and descriptors are read the same way. `-Pretained.report=<dir>` adds the class-histogram diff and the NMT summary. Mac Studio (Apple silicon), JDK 25, loopback, two runs. Heap and direct are gated; the resident set is reported only (it moves 20% between runs).

| Case (bytes per idle connection) | heap | direct | resident set | fds |
|---|---|---|---|---|
| TCP client, no read pending | 2,790 - 2,923 | 0 | 1 - 3 KB | 1 |
| TCP client, read parked | 3,748 - 3,846 | 0 | 7 - 15 KB (noisy) | 1 |
| TCP server (accepted), no read | 3,039 - 3,082 | 0 | 2 - 4 KB | 1 |
| TCP server (accepted), handler parked in a read | 3,723 - 3,791 | 0 | 1.5 - 3.3 KB | 1 |
| TLS client, no read pending | 8,057 - 8,214 | 65,536 | ~91 - 107 KB | 1 |
| TLS client, read parked | 9,517 - 9,663 | 131,072 | ~101 - 179 KB | 1 |
| QUIC client, handshake only | 102,564 - 103,985 | 10,240 | 170 - 250 KB | 1 |
| QUIC client, one finished stream | 99,279 - 105,417 | 90,112 | 209 - 233 KB | 1 |
| QUIC server, handshake only | 35,518 | 6,144 | 25 - 97 KB | 0 |
| QUIC server, one finished stream | 36,846 | 86,016 | 80 - 113 KB | 0 |

The library has no TLS server (`SeatServerToClientSocket` speaks no TLS), so TLS is measured on the client against a JSSE server. The same TCP/TLS cases on Linux x86-64 (WSL2, JDK 25; ephemeral-port range there allows only ~4,000 loopback connections, so the slope is 500 -> 3,000): heap 2,893 / 3,834 / 2,956 / 3,729 / 8,312 / 9,585 B, direct 0 / 0 / 0 / 0 / 65,536 / 131,072 B, fds 1: the same as macOS. Kernel memory per connection is not in these numbers (it is not in the process): `/proc/meminfo` Slab moved by 0.4 - 1.3 KB a loopback pair on that host, which is below its noise (one TLS case read negative); `/proc/net/sockstat` mem is 0 idle. A real figure needs `/proc/slabinfo` (root), not taken.

**Reading (what dominates, with the lines):**
- A plain TCP connection owns no read buffer. `SeatClientSocket.kt` (`seatReads`, `sharedSeatReads`): a seat takes a pooled buffer only when the channel has bytes and gives it back at once, so read memory follows connections reading, not connections open (measured: 0 direct). Its 2.8 - 3.8 KB is ~30 small objects: `TcpSeat`, six `TcpSeat$SeatTask`s (144 B), eight `AtomicReference`s (128 B), `SocketChannelImpl` (112 B), `SeatReader`, `ChunkedReads`, `NowWrite`; a parked read adds a `DispatchedContinuation` and a `ChunkedReads$takeWaiting` (~0.9 KB).
- A TLS connection owns a 64 KiB direct ciphertext buffer for life: `TlsRecords.kt:60` (`ciphertext = allocateBuffer(readRoom())`, `readRoom()` = max(packet size, `ciphertextBytes` 64 KiB), line 301; `readAhead`, line 155, replaces it with another of that size). A TLS read that waits takes another 64 KiB pooled chunk BEFORE it waits (`TlsRecords.kt:185`, `plaintexts.takeRaw(applicationBufferSize)` ahead of `readInto`, which is what `SeatClientSocket`'s plain path avoids): 128 KiB for a connection with a read parked. Heap is 8 - 9.6 KB: `SSLSessionImpl`, the engine's keys and ciphers, `byte[]`/`int[]` (~2 KB of cipher state), three `MutexImpl`s.
- QUIC client heap is 64 KiB of one `long[]`: `FlightRing(size.records)` with `CLIENT_FLIGHT = FlightSize(records = 2048)` (`ClientSocketOpen.kt:130`, `Flight.kt:62`), plus the 10 KiB `OpTrail(256)` (`Flight.kt:61`); the server's ring is 256 records (`ServerConfig.kt:69`), so ~18 KiB of its 36 KiB is the flight recorder. The remaining ~30 KiB (both sides) is per-connection objects (`Route`, atomics, channels, `DispatchedContinuation`s).
- QUIC direct: a connection holds 6 - 10 KB with no stream; one finished stream leaves +80 KB direct for the connection's life (`StreamInbox.kt:57`, `LENT_ROOM` 65,536, and `StreamOutbox.kt:48`, `OUTBOX_COPY_CHUNK` 16,384). Streams opened and finished are not given back until the connection closes (measured at 1,000 and 10,000, constant). Not examined: whether many streams on one connection each leave that residue.
- Resident set is above heap + direct: QUIC client ~100 KB of quiche connection state and a UDP socket of its own (1 fd); the QUIC server is one UDP socket for every connection (0 fds).

**Capacity, 4 cores and 7.7 GB (arithmetic on the numbers above; not run on such a box):** with ~5.5 GB usable by the process and the kernel's own ~3 - 4 KB per TCP socket on top (not measured), plain TCP idle is bounded by descriptors and kernel memory, not by the library: ~3 KB heap a connection is ~1.5 M; say several hundred thousand. TLS client idle at ~75 KB (heap + 64 KiB direct) is ~70,000, and with a read parked at ~140 KB ~38,000; if the ciphertext buffer and the waiting read's chunk were borrowed as the plain path's are, TLS would cost ~9 KB and the same box would hold ~10x more. QUIC server at ~120 KB (heap + direct + resident) with a finished stream is ~45,000, ~75,000 without the stream residue; a QUIC client at ~300 KB is ~18,000.

**Gates (new):** `RetainedMemoryTest` (tcp) and `QuicRetainedMemoryTest` per case, at the measured value + ~20% heap, + 4 KiB direct, plus exactly one descriptor a connection (client side; none for the QUIC server). Not measured: Android, Kotlin/Native (macOS, Linux) and Apple Network.framework (the process footprint there needs `footprint`/task_info and a native counter harness; the JVM harness does not run on them), the kernel cost, 50,000 connections (macOS's 16 K ephemeral ports), TLS 1.2, connections with many streams or with data in flight.

## 2026-12-11: a sender's finish wait parks as its own OutboxSender.Waiting, its deadline armed on the loop (no withTimeoutOrNull)

Perf: QUIC public stream-per-request, caller bytes per stream (JVM, JDK 25, exact thread allocation counters): echo with suspend reads
2672.0 -> 2080.0 (the gate's public row 2679.9 -> 2087.9), keeping reads 2713.1 -> 2103.8, loop 15.9 -> 0 and 13.1 -> 0; one-stream
echoes (368.7, 280.3, 504.3, download read 272.0) unchanged, so the saving is the finite-deadline `finish()` alone, about 592 B a stream.
Pins lowered by the same headroom ratio (about 4%): 2790 -> 2170, 2820 -> 2190, none raised. The Android gate has no stream-per-request
row (one-stream echo, datagram, value send, frame echo only), so it was not run. JMH, median of 5 interleaved rounds (min-max), FFM:
long-lived round trip 64 B p50 43.26 -> 43.39 us (43.07-44.29 / 43.07-45.12), 1 KiB 44.16 -> 44.16 us (44.10-44.67 / 43.78-45.70),
stream per request p50 106.62 -> 105.73 us (106.24-109.06 / 105.47-105.98), bulk 1327.6 -> 1366.1 MiB/s (1303.3-1395.6 / 1321.6-1430.8);
every pair's ranges overlap, so no regression and no measured gain in time.
Design: the wait publishes a `Waiting` (plain continuation, bound, epoch, one watch handle on the caller's job); the stream's feed is
`Bounded` and, on a run the wait hands the loop, arms the connection's `OpDeadlines` slot for it and lets it go when the gate holds another wait.
One of the loop's answer, the deadline and the cancellation moves the `Waiting` off the gate; a late one finds another epoch or none.
Rig: Apple silicon desktop Mac shared with other agents (load 5-10), JDK 25 (JMH launcher 21), loopback; JMH 1 fork, 3 warm-up + 5 x 1 s,
5 rounds, order alternated (base first on odd rounds); base b2b5cac66, new 2c7869abc. Not measured: Linux, K/N, Android.
Not done: `SenderGate.standInLine` (a call queued behind another sender with a finite deadline) still uses withTimeoutOrNull.

## 2026-12-11: Kotlin/Native, first numbers: Kotlin 2.5 and the public read rewrite (new `benchmarks/native`)

Perf (Kotlin 2.4.21 `82a45d641` -> 2.5.0 `c38a03b73`; medians of 8 interleaved rounds, min-max in brackets; macosArm64 on an M5 Pro laptop, load 1.6 to 8):
QUIC long-lived 64 B p50 65.0 -> 65.8 us (64.0-68.1 / 65.3-69.6), 1 KiB p50 67.2 -> 68.0 (65.7-73.8 / 67.2-74.8), stream per request p50 144.1 -> 144.6
(143.0-152.7 / 143.8-154.3), bulk 1246 -> 1252 MiB/s (1238-1274 / 1230-1267), TCP 64 B round trip p50 58.0 -> 58.2 (57.9-58.3 / 57.9-58.5), TCP burst
559k -> 557k msgs/s; objects allocated an op (exact) 46.2 -> 44.3 (64 B), 47.7 -> 45.7 (1 KiB), 300.3 -> 294.3 (stream per request), bulk 19,170 -> 18,440
(16 MiB), TCP 184 -> 184, burst 16,590 -> 16,680. Latency, throughput: within noise (one cell, TCP round trip mean 58.42 -> 58.77 us, +0.6%, is outside A's
range 58.25-58.65 because the ranges are 0.4 us wide; its p50 and p99 are inside). Allocation, QUIC: clear, 2% to 4% fewer objects. The same pair on the
Mac Studio under load 5 to 17 (other agents building): every latency and throughput cell inside the spread, which was 2x to 6x wider (QUIC 64 B p50 73.2 -> 74.9 us
(69.6-85.9 / 71.0-132.7)); same object counts. linuxX64 (x86_64 under WSL2, JDK-less K/N binary pinned to 8 cores, load 0.6 to 4.6): the first 8 rounds flagged
QUIC 64 B p50 190.3 -> 202.4 us (157.2-198.0 / 156.3-245.8, +6.4%), 1 KiB -1.6%; 12 more rounds of just those two cells: 189.7 -> 190.4 us (155.7-213.2 /
159.5-207.0, +0.4%), 1 KiB 197.0 -> 199.6 (172.7-213.2 / 159.0-216.4): not a regression, the first pass was spread. Linux objects an op 36.1 -> 34.1 (64 B),
37.4 -> 35.4 (1 KiB), 278.8 -> 272.9 (stream per request); bulk 227.8 -> 227.4 MiB/s, TCP round trip p50 157.7 -> 153.4 us, burst 206k -> 206k msgs/s.
Verdict: Kotlin 2.5 is neutral on speed on macosArm64 and linuxX64, and allocates 2% to 5% fewer objects in QUIC.

Perf (public read rewrite, `c82760dc7` -> `b2b5cac66`, same method): macosArm64 laptop: QUIC long-lived 1 KiB p50 68.3 -> 65.7 us (67.5-69.0 / 65.1-66.9, -3.8%, clear),
mean 68.8 -> 66.8 (-3.0%, clear), 64 B p50 65.2 -> 64.7 (64.5-65.9 / 64.0-65.7, neutral), stream per request p50 144.9 -> 144.4, bulk 1240 -> 1257 MiB/s (1194-1260 / 1240-1267),
TCP unchanged (58.1 -> 58.2 us p50, burst 558k -> 559k msgs/s); objects an op 44.2 -> 40.2 (64 B, -9.1%), 45.7 -> 41.6 (1 KiB, -9.1%), 294.3 -> 290.3 (stream per request,
-1.4%), bulk -4.5%, all clear. Mac Studio under load 7.6 to 17: latency inside a 2x spread (64 B p50 109.5 -> 98.3 us), same counts. linuxX64: objects 34.1 -> 30.1 (-11.8%),
35.3 -> 31.4 (-11.1%), 272.9 -> 268.9; latency neutral (64 B p50 196.6 -> 193.7 us, 1 KiB 198.6 -> 203.7, stream per request 280.9 -> 290.9 (263.0-298.8 / 251.3-308.0)), bulk
235.0 -> 230.2 MiB/s (209.4-239.4 / 225.8-238.7). Verdict: the rewrite removes 9% to 12% of the objects of a long-lived round trip on Kotlin/Native; the 1 KiB latency gain
shows on the quiet laptop only.
Rig: macosArm64 on an Apple M5 Pro laptop on AC (the verdict), the same binaries on a Mac Studio with other agents building (the loaded comparison); linuxX64 under WSL2 on
x86_64, 24 cores with the process pinned to 8; K/N release executables of `benchmarks/native` (3 s warm-up, 5 x 1 s iterations a process, one process a benchmark a side a round,
8 rounds, order alternated every round), one connection loopback; harness dropped into each commit's worktree and uncommitted there. Load before every run is in the raw data.
Not measured: linuxArm64, iOS, Android-Native; allocation counts objects, not bytes (K/N has no byte counter); TLS, HTTP/3.

## 2026-12-11: a public read parks as its own ReadHold.Waiting (no cancellable continuation, frame or ref cell)

Perf: QUIC public echo on one stream 472.4 -> 368.7 B a call by the caller (suspend reads; scoped read one-stream echo 280.3), download
read 376 -> 272 B, two keeping reads 760 -> 504 B, stream-per-request echo 2840 -> 2680 B, loop 0 B unchanged; clear (allocation is
exact). ART, public send + scoped read echo: 400.0 -> 280.1 B a call. JMH, median of 6 interleaved rounds (min-max), FFM: long-lived
stream round trip 64 B 43.98 -> 43.93 us (43.70-44.77 / 43.78-45.38), 1 KiB 45.27 -> 44.89 us (45.09-45.71 / 44.53-45.18), stream per
request 107.89 -> 107.96 us (107.75-109.04 / 107.63-108.59), bulk 1325.8 -> 1329.8 ops/s (1321.4-1342.8 / 1315.6-1354.5); within noise
(every pair's ranges overlap).
Rig: Apple silicon desktop Mac, JDK 25, in-process loopback; allocation = PublicPathAllocationTests (min of one round), ART = Pixel 10a,
no method tracing; JMH 1 fork, 3 warm-up + 5 x 1 s iterations a round, 6 rounds, order alternated; base c82760dc7, new 066565702 (+ ART pin).
Not done, measured as the next target: a new stream's `finish()` waits through `withTimeoutOrNull` in `OutboxSender.awaitFor`, about 700 B of
the 2,680 B per stream; removing it needs a loop-armed deadline (a new bounded op), so it needs its own A/B. Not measured: Linux, K/N.

## 2026-12-09: TransportConfig.withNetwork (FakeNetwork), connect + 64 B echo + close

Perf: TCP connect + 64 B echo + close, wall 138.8 -> 137.1 us (A/A 137.8), cpu 213.9 -> 217.1 us (A/A 209.1), per connection; within noise
(the new arm's range 134.7-266.1 us wall lies inside the A/A arms' 134.0-176.0 and the base's, whose slow rounds were load bursts).
Rig: Apple silicon desktop Mac, loopback, JDK 25, 3 arms (base shape, new, base again as A/A) interleaved, order rotated each round,
8 rounds x 1500 connections after 300 warm-up, 6 s between arms so ports leave TIME_WAIT; base 4f2c393f2 shape, new a6/assemble.
The base arm is the old dial() written out (ClientSocket.allocate(config) + open + close) in the same JVM; the new arm is
ClientSocket.connect, which adds one `when` on the config's private reach in front of allocate and the observer's Watch.Off `when`.
Not measured: Linux, Android, a connect through a FakeNetwork (a test-only path). Raw rounds: socket-bench/out/fake-network-connect-ab-2026-12-09/.

## 2026-12-09: the Observer (connect phases, ends with totals, path and step events), off and on

Perf: TCP bulk 8124 -> 8227 MiB/s (observed 7525), 0.27 -> 0.26 cpu-ms/MiB (observed 0.29), 441.8 -> 441.0 B/read (observed
442.2); TCP 64 B round trip p50 28.5 -> 28.5 us (observed 28.4), p99 79 -> 72 us (observed 64), 24.5 -> 23.3 cpu-us/trip
(observed 23.5), 2544 -> 2544 B/trip (observed 2544); QUIC bulk 7708 -> 7618 Mbit/s (observed 7833), 1 RR p50 113 -> 117.5 us
(observed 113.5), handshakes 490.6 -> 486.5/s (observed 482.9), process CPU 7.58 -> 7.64 s (observed 7.40); within noise
(every range overlaps the A/A arm's).
Rig: Apple silicon desktop Mac, loopback, JDK 25, 4 arms (base, base again as A/A, new unobserved, new with an observer that keeps
nothing) interleaved, order reversed on even rounds; TCP 5 rounds x 3 repeats, QUIC 10 rounds; base 018238780, new a6/observer.
Medians; full ranges in socket-bench/out/observer-2026-12-09/REPORT.md.

Allocation gates (min of 8 rounds), C2 and C1 (`TieredStopAtLevel=1`): TCP scoped echo and bulk, observed and not, 0 B a read
and a send; QUIC public path echo 472.4 B a call by the caller and 0.0 on the loop, download 376.0 and 0.0, the same observed and
not. A QUIC connection's offer: 701 -> 712 B (the seat's state carries its StepWatch), once a connection.

**Rejected:** counting an owned `read()`'s bytes in `LinkReads.owned` (`read().also { count }`, and a virtual
`tally.owned(read())`): +128 B a round trip (2544 -> 2672 B/trip) under C2, observed or not, because the transport's
`read` stops being a tail call and gains a continuation (`SeatClientSocket$read$1` in a JFR allocation profile). The count
now sits inside each transport's `translateRead { linkReads.counted(readRaw()) }`, which already resumes there: 2544 B/trip.

Not measured: Android, Native, Node, TLS, HTTP; a busy observer (the ring drops and reports, but its cost under load is not timed).

## 2026-12-09: the connect block and serve close in a plain `finally` (2.1 KB less a connect)

Every platform's close already finishes under a cancel (`CloseUnderCancellationTests`, common: a caller cancelled before the
close, a cancel during it, the block's caller cancelled inside the block; the JVM close shields its own suspension, the
Linux, Apple and Node closes do not suspend; NIO2 is gone since e64e7e5b7), so `connect { }` and `serve { }` drop their
`withContext(NonCancellable) { close() }`. `ConnectShapeAllocationTest` counts every thread's bytes for a TCP connect, one
4-byte round trip and the close, block form against the long-lived form closed by hand; the server's `serve` runs in the
same process, so the long-lived form gains too.

    Perf: bytes per connect, block 43,616 -> 41,510 / 41,522 (-2.1 KB), long-lived 42,012 -> 41,350 / 41,285 (-0.7 KB,
          serve's close); block over long-lived +1,604 -> +160 / +237; clear (ranges far apart)
    Rig: Mac JVM 25, loopback, client and server in one process, 200 warm-up pairs, min of 8 rounds of 50 connects, one
         round before and two after; base 7a0a136ff, new (this commit)

The gate's allowance goes from 2 KiB to 384 B. Not measured: K/N, JS, Android, the C1-only JIT.

## 2026-12-09: the connect block's NonCancellable close costs 1.3 KB a connect (kept, gated; superseded above)

## 2026-12-09: a TLS connection reads up to 64 KiB of ciphertext at a time (Android h1 over TLS -22% CPU)

`TlsRecords` read the socket into a buffer of one record (16709 B), so every 16 KiB of plaintext cost a socket read, an
unwrap pass and a hand-off. It now has room for the transport's read size (`IoTuning.readBufferSize`, 64 KiB): one read
takes about four records, and the pass opens all of them into the 64 KiB pooled plaintext chunk.

    Perf: realme RMX3933, ms CPU/MiB and MiB/s: h1 over TLS 9.53 -> 7.44 (-22%), 116 -> 145; h2 over TLS 14.27 -> 13.47
          (-6%), 65 -> 68.5; voluntary context switches/MiB h1 54.7 -> 33.1; heap alloc h1 88.3 -> 50.9 KB/MiB; clear
          (A/A 9.48 and 14.13, no range overlaps). A 32 KiB arm: h1 9.54, h2 13.79, no better than 16 KiB for h1.
          Mac JVM: h1 1.134 -> 0.696 ms/MiB (bimodal on this rig, A/A 0.854, within noise), h2 1.48 -> 1.258 (A/A 1.565).
    Rig: realme 5 interleaved rounds + A/A (one round's h2 cell lost to a harness UiAutomation clash: n=4 there), Mac
         Studio JDK 25 5 rounds + A/A; base = step 2, new = this commit
    Memory: +47.7 KiB held per TLS connection (65536 - 16709 B of ciphertext buffer, direct under the default factory),
          for the connection's life. The plaintext chunk is lent per read from the shared pool, not held per connection.
          Process PSS at the end of the run went down on the phone (h1 73.4 -> 61.6 MB), from fewer in-flight buffers.

All three changes together, Pixel 10a (Android 16, Caddy on the phone, 5 interleaved rounds + A/A; base c07560bf5, new
this commit): h1 over TLS 7.69 -> 5.00 ms CPU/MiB (-35%), 133 -> 175 MiB/s; h2 over TLS 44.79 -> 22.03 (-51%), 29 -> 36
MiB/s; heap alloc h1 1388 -> 58.4 KB/MiB, h2 2745 -> 128.4; clear (A/A 7.58, 45.24).

## 2026-12-09: a transport's pump runs one coroutine at a time on the shared pool (Android h2 over TLS -18% CPU)

`ClientSocket.transport`'s pump (lane, reader, writer) was three coroutines on `Dispatchers.Default`: each hand-off woke
another pool thread. `SocketTransport` now runs it on `limitedParallelism(1)` of the pool when it was started on
`Default` or `IO`, as `:http`'s `pumpOf()` pins its h1 pumps; a dispatcher of the caller's own (a test's, a pinned thread)
is left alone.

    Perf: realme RMX3933, h2 over TLS 16.90 -> 13.91 ms CPU/MiB (-18%), 66 -> 67 MiB/s; voluntary context switches/MiB
          222 -> 25; active threads 9 -> 5; clear (A/A 16.87). h1 over TLS (already pinned by :http) 9.40 -> 9.48, A/A
          9.46: within noise. Mac JVM h2 14.09 -> 1.661 ms/MiB, 385 -> 577 MiB/s (A/A 12.7); h1 1.339 -> 1.292, within noise.
    Rig: realme 5 interleaved rounds + A/A, Mac Studio JDK 25 5 rounds + A/A; base = step 1, new = this commit

## 2026-12-09: TLS reads lend a pooled plaintext chunk, and the pump reads through the scoped read (Android h2 over TLS -32% CPU)

`TlsRecords.unwrap` allocated a fresh 16 KiB plaintext buffer per read (2.8 MB a MiB on Android, a fifth of its TLS CPU,
socket-bench/out/android-tls-download-2026-12-09). A scoped read now gets a raw chunk of the seat's read pool, lent for its
block and given back (`ChunkReads.giveBack`), as the seat's own read buffers already were; `ByteStreamLink` (every
`ClientSocket.transport` pump) reads through the scoped `read { }`, so what the pump's chunk has no room for stays in the
socket's held bytes for the next read instead of a `pending` buffer of its own. The NIO2 transport (Windows) still reads
through the owned read.

    Perf: realme RMX3933 (Android 16, platform Conscrypt, Caddy on the phone, R8, speed), ms CPU/MiB and MiB/s:
          h2 over TLS 24.86 -> 16.97 (-32%), 50 -> 66; h1 over TLS (consumer Http) 12.19 -> 9.39 (-23%), 96 -> 118;
          voluntary context switches/MiB h2 356 -> 213; clear (A/A 24.91 and 12.43, no range overlaps).
          Mac JVM (JSSE, Caddy on loopback): h1 1.378 -> 1.332 ms/MiB, 1023 -> 1042 MiB/s, heap 278.5 -> 248.7 KB/MiB;
          h2 15.1 -> 17.6 ms/MiB, A/A 18.2: within noise (the Mac's h2 numbers swing 13-27 with Default-pool hand-offs).
    Rig: realme 5 interleaved rounds (3 s warm, 10 s measured, 12 s cool-down), Mac Studio JDK 25 5 rounds (4 s warm, 8 s
         measured), each arm its own process, A/A arm in both; base c07560bf5, new 33b5545d6

Secure arm (owner question: what would a `secure()` wipe on return cost): the same build with `fill(0)` over the whole chunk
on every give-back, the wipe `SecureBuffer` does on free. realme h1 9.39 -> 10.12 ms/MiB (+8%), 118 -> 110 MiB/s; h2 16.97
-> 17.04 (noise). Mac h1 1.33 -> 1.82 ms/MiB (+37%), 1042 -> 753 MiB/s. Not adopted: the pool never frees its chunks, so
`secure()` would wipe nothing here unless the give-back wiped; the scoped block, not a wipe, is what stops a use after return.
Phone heap allocation (ART bytes allocated, the step-2 round's old and new arms): h1 1398 -> 88.7 KB/MiB, h2 2793 -> 129
KB/MiB (-94%, -95%). The deprecated owned read takes a pooled buffer with a handle, as a plain owned read does, instead of
a fresh 16 KiB one; its caller frees it back to the pool. Not measured: Pixel (one run at the end, last entry), Apple, Linux.

## 2026-12-09: a suspending send or receive costs 72 B a call over the continuation, from its Outcome return (no library code to change)

A chat shape (one producer sends a 64 B message over a `SendStream`, one consumer receives over a `ReceiveStream`, both really
suspend until the link completes them) allocated about 420 B a message on a phone with the interfaces as they are and about 195 B
with a `CallResult` return. `ChatShapeAllocationTest` rebuilds it on the JVM, one thread, the link stepped by hand, min of 8 rounds,
the same under C2 and `-XX:TieredStopAtLevel=1`; JFR allocation samples attribute every byte. Only `BodyStream` implements the
interfaces in this repository, and it already waits without allocating; every byte below is in what an implementer writes or in the
interface's return shape.

    Perf: B/call, send / receive / both a message, Outcome streams over suspendCancellableCoroutine 120 / 120-152 / 272;
          the same returning CallResult 48 / 48-80 / 96-128; Outcome over one held continuation 72 / 72-104 / 144-176;
          CallResult send over one held continuation 0; Outcome with the link resuming one shared box 104 / 136 / 240.
    Rig: Apple silicon Mac, JDK 25 Zulu, one thread, 50,000 messages a round, 8 rounds; base 77cb3f339

| Object | Bytes | Allocated at | Whose |
|---|---|---|---|
| `CancellableContinuationImpl` | 48 | `suspendCancellableCoroutine` in `send` / `receive` | implementer; a held `Continuation` (as `BodyStream` and quic's `Hand`) has none |
| `OutcomeSend$send$1` (the suspend function's frame) | 56 | entry of `send` / `receive` | the Outcome return: a value class cannot be a tail call, so each call needs its frame; a class (`CallResult`) is a tail call, 0 B |
| `Outcome.box-impl` | 16 | the link's `resumeWith(Result.success(outcome))` | the accepted box; resuming with one pre-boxed shared `Outcome.Ok` removes it (104 against 120) |
| suspend lambda `{ }` of `receive(block)` | 32 | the caller, every call (C1; C2 only when `receive` is not inlined) | the interface's `suspend (T) -> R` parameter |

Nothing in the library's code produces these, so nothing was removed and there is no old-vs-new timing to take; the test pins today's
numbers so a change in the compiler or the interface shows. Owner question, with data: returning a class instead of the `Outcome`
value class from `SendStream.send`, `ReceiveStream.receive` and `finish` is the one change that takes a held-continuation send to
0 B (72 B a call, 144 B a message, saved) and a cancellable one to 48 B; it is an API change. Without it, a resuming link that
hands one shared boxed `Outcome.Ok` saves 16 B a call. Rejected: a cast after an `Any?`-typed intrinsic and a `suspend` helper
that tail-calls (both keep the frame, the cast is itself the work after the suspension). Not measured: ART's numbers (the phone
showed about 112 B a call), JNI/FFM, a real network link.

## 2026-12-09: the connect block's NonCancellable close costs 1.3 KB a connect (kept, gated)

`ClientSocket.connect(host, port) { … }` closes in `finally` under `withContext(NonCancellable)`, so a cancel that lands during the
close cannot leave it half done. `ConnectShapeAllocationTest` counts every thread's bytes for a TCP connect, one 4-byte round trip and
the close, block form against the long-lived form closed by hand, rounds interleaved.

    Perf: bytes per connect, block 43,433 vs long-lived 41,938 (+1,495); with the close called bare 41,770 vs 41,516 (+254);
          NonCancellable = ~1.24 KB of the difference, clear (8 rounds each, ranges do not overlap)
    Rig: Mac JVM 25, loopback, client and server in one process, 200 warm-up pairs, min of 8 rounds of 50 connects; base 1038be501

Kept: the JVM close already shields itself, but Linux, Apple and the NIO2 path do not, so dropping the wrapper would let a cancel cut
a close short there. The gate holds the block form to 2 KiB a connect over the long-lived one. Not measured: K/N, JS, Android.

## 2026-12-09 (rejected): reading again after a short UDP read, to send fewer ACKs on a download

Since `GotLast` (1351cab02) a pass ends after a short read, so datagrams that arrive while a batch is handed to quiche wait for a second
pass, and a connection acknowledges once per pass: a downloading client sends more ACK-only datagrams than alpha05 (through a user-space
relay, 1 ms each way: 74 per MiB at alpha05, 90 at b7481ed44). Two fixes were measured and neither is taken, because each makes the
round trip slower and the extra ACKs cost nothing measurable.

    Perf: full revert of GotLast: download client datagrams/MiB loopback 42.6 -> 21.7 (-49%), relay 85.4 -> 76.1 (-11%); 64 B round
          trip p50 loopback 61.7 -> 64.0 us (+3.7%, A/A -0.2%), clear and slower; other cells within noise
    Perf: read again only after a read of 2+ datagrams: download datagrams/MiB loopback 42.9 -> 24.9 (-42%), relay 83.8 -> 82.1 (-2%,
          A/A 83.7): no gain where it matters; round trip +1.8% (noise)
    Perf: cost of the extra ACKs at head: client/server CPU per MiB within 3-5% (noise), throughput unchanged (relay-bound)
    Rig: Apple silicon desktop, JDK 25 FFM, loopback and a 1 ms relay, 5-10 rounds interleaved with A/A; base b7481ed44 / 99847ac8f

Not measured: Linux, Android, a real link. Getting both needs the ACK to be merged across back-to-back passes, which is the ACK-hold
question (AckRule.AcrossTurns), not a read-path change. Branches a6/ack-count and a6/ack-count-middle hold both.

## 2026-12-09: each stream's handler starts on its connection's loop and moves to the workers when it runs long or crowds the loop

`HandlerChoice.Auto` is the new default. A stream's handler starts on the connection's loop. It moves to the endpoint's workers after
two steps of 2 ms or more with no calm window between them. It also moves when its steps take 1/32 of a 10 ms window on a loop more
than 60% busy whose handler steps take 25%. Finally, it moves while the loop is 90% busy two windows running. It comes back after
4 calm windows in a row, then 8, 16 and so on up to 4096. A move waits until none of the stream's steps is queued, and it costs one
handoff. The old default was `Workers`; `ConnectionLoop` was opt-in.

Base is `Workers` (the old default) and `Loop` (the old opt-in); new is `Auto`. Each cell shows the median of 3 rounds, with the
range in brackets.

| Cell | Linux x86 desktop, 4+4 pinned cores, ::1: workers / loop / **auto** | Apple silicon desktop: workers / loop / **auto** |
|---|---|---|
| rr1 p50 µs | 88.4 / 60.0 / **59.8** (-32%, clear) | 87.8 / 57.0 / **55.8** (-36%, noise: spread 47-115) |
| m64 ops/s | 232k / 295k / **231k** (noise) | 82k / 83k / **84k** (noise) |
| m1000 ops/s | 375k / 358k / **370k** (noise) | 81k / 83k / **80k** (noise) |
| bulk64 MiB/s, server CPU µs/op | 742, 144 / 670, 149 / **725, 203** (throughput noise; **CPU +41%, clear**) | 1032, 137 / 1024, 129 / **1004, 155** (throughput noise; **CPU +14%, clear**) |
| c100 ops/s (one server loop) | 156k / 115k / **162k** (+4% on workers, +41% on loop, clear) | 43k / 45k / **42k** (noise) |
| fair ops/s, p50 µs | 348k, 1354 / 316k, 1658 / **348k, 1365** (noise) | 84k, 4460 / 81k, 7091 / **79k, 7389** (noise; p50 spread 3.9-7.4 ms on workers) |
| dl 64 KiB MiB/s | 500 / 717 / **490** (noise; the loop's +43% is not taken) | 650 / 620 / **551** (noise: 538-713) |
| fairspin (16 streams spinning 20 µs, 100 quiet), quiet p50 µs | 148 / 460 / **119** (-20%, clear) | 1612 / 1850 / **1642** (noise) |

With auto placement on one server loop, c100 and fair get back all of the loop's deficit. c100 went from 115k on the loop to 162k
(workers: 156k), and fair from 316k to 348k (workers: 348k). Sharding is not needed to recover those -30%.

**Second round (6228146e6, 7ccd8642f).** The first version's open costs were all found and removed:

- **bulk64's server CPU (+41% / +14%) was the JIT.** Per-thread CPU over 3 runs on the Linux desktop shows the split:

  | Server threads, ticks | Workers | Auto |
  |---|---|---|
  | Connection loops and handlers | 214 / 198 (A/A) | 206 |
  | C2 compiler | 216 / 189 | 267 |

  There was no deoptimization loop: the deopt counts were equal (59-89 per run), and the C2 compile count on the Mac was too (353
  against 355). Auto runs both the loop path and the workers path inside the cell's 0.37 s on a fresh JVM. After four warm
  passes (bulk64w) the server CPU is within A/A.
- **A connection split across both sides cost more than either side alone.** Stream by stream, a saturated loop sent some of a
  connection's streams away while the rest stayed, and each came back on its own count of calm windows. On the Linux desktop the
  1000-stream cell made 1141 moves and 1000 returns per run.

  | Phone, 1000 streams | msg/s | CPU µs/op |
  |---|---|---|
  | Split by auto | 23.9k | 127 |
  | All on the workers | 27.2k | 111 |
  | All on the loop | 28.5k | 95 |

  A saturated loop now moves all of a connection's streams at once, and they come back together (`ConnSteer`, one word per
  connection).
- **The seat's word moved between threads twice a step.** The loop added each dispatch to it and a worker subtracted each step's
  end. Dispatches now add to the word, and step ends store into a count of their own. On the Linux desktop m1000's server CPU
  went from 3.97 to 3.78 µs/op (A/A 3.77 / 3.78). Placing a stream costs 240 B instead of 200.

Final, workers / workers (A/A) / **auto**, medians of 4 rounds (Linux desktop) and 3 rounds (Apple silicon desktop):

| Cell | Linux desktop, ::1 | Apple silicon desktop |
|---|---|---|
| rr1 p50 µs | 87.8 / 88.1 / **62.8** (-29%, clear) | 56.8 / 58.5 / **45.5** (-20%, clear) |
| rr1 server CPU µs/op | 56.4 / 60.3 / **36.9** (-35%, clear) | 42.2 / 44.1 / **32.2** (-24%, clear) |
| m64, m1000, fair, dl, bulk64w ops/s and CPU | within A/A | within A/A |
| bulk64 MiB/s, server CPU µs/op | 706, 164 / 741, 165 / **725, 179** (ranges overlap) | 1080, 145 / 1067, 141 / **1067, 155** (ranges overlap) |
| c100 ops/s (one server loop) | 162k / 161k / **163k** (loop: 115k) | 51.7k / 52.9k / **48.5k** (ranges overlap; 42-55k across runs) |
| fairspin quiet p50 µs | 149 / - / **123** (-18%, clear) | 1631 / - / **1636** |

Phone (realme, server and client in one process, 5 reps; base / **auto**):

| Cell | Base | Auto |
|---|---|---|
| rr1 p50 | 847 µs | **451 µs (-47%, clear)** |
| rr1 CPU | 1055 µs/op | **663 µs/op (-37%, clear)** |
| bulk64 | 147.3 MiB/s | **147.0 MiB/s** |
| m1000 msg/s | 27.2k | **26.4k (-3%)** |
| m1000 CPU | 109 µs/op | **114 µs/op (+5%)** |

The m1000 ranges overlap, but this phone's A/A on 12-08 was within 1%, so a small cost is likely there. The phone's loop alone
does that cell better than its workers (28.5k against 26.6k on 12-08), but the Linux desktop's workers beat its loop (374k against
350k), and a saturated loop moves the connection to the workers on both.

m64 and dl stay at the workers' numbers and do not get the loop's gains (Linux desktop +30% and +9%). In those cells the loop is
saturated and its handler share is high (m64 moved at 663‰), as it is in the cells the workers win (c100 at 355‰, fair at 551‰,
m1000 at 512‰). Neither busy share nor handler share separates them, so no rule from the loop's windows could take those gains
without losing c100.

**Rejected:** saturation moves a stream only when handler steps took 25% of the loop's last window. One alternating 2-round A/B on
the Linux desktop found no clear change:

| Cell | Committed rule | Rejected variant |
|---|---|---|
| m64 | 270k | 247k |
| fair | 355k | 345k |
| dl | 477 | 528 |
| bulk64 server CPU µs/op | 170 | 182 |
| c100 | 165k | 164k |

Every pair of ranges overlaps. The loop's handler share is low in every cell (0-160‰), so that bound does not separate the cells
the loop wins (m64, dl) from the one it loses (c100). Also rejected earlier in this work: a bytes rule, because bulk ran better on
the loop on Linux; and one long step as a reason to move, because a collection pause alone moved a stream.

Not measured: a real Wi-Fi link.

Rig: Linux x86 desktop (server and client pinned to 4 cores each) over ::1, and an Apple silicon desktop over loopback; JDK 25, 3-5
interleaved rounds with an A/A arm, bench-guard and bench-window; Android phone (realme), in-process, release build compiled for
speed; base ed8e2ccae, new 28e052ae7, then 7ccd8642f.

## 2026-12-08: QPACK's encoder evicts only what the peer has acknowledged (RFC 9204 2.1.1)

An insertion, a Duplicate or a lower capacity that would evict an entry not yet acknowledged is not made: the field is a literal, and a
later section inserts once the peer has acknowledged. Before, a peer slow to acknowledge was sent insertions that evicted entries it
had not been told of, and sections that could not use what they were meant to.

| Encoder stream + sections, MB (200 seeds x 300 header sets) | Before | After |
|---|---|---|
| table 256, acknowledged every 1 / 8 / 64 sections | 10.5 / 10.3 / 10.4 | **8.9 / 6.6 / 6.1** (-15% / -36% / -41%) |
| table 1024, every 8 / 64 | 9.0 / 8.6 | **8.1 / 6.2** (-10% / -28%) |
| table 4096, every 64 | 6.0 | **5.5** (-9%) |
| the other 12 of 18 (blocked streams allowed; or acknowledged as often as the table turns over) | same | same, byte for byte |

Where it falls back to a literal: never in the benchmark's dynamic rows (each section is acknowledged before the next, the table has
room), so those bytes are as before. In the old coder's traffic (400 seeds x 60 steps, tables of 0 to 4096 octets) 6816 insertions
became literals, 5 Duplicates were not made and 605 capacities were not lowered. Those rows' time, in-process JMH, 3 rounds: encode with
the dynamic table request 310-346 -> 332-338 ns, response 331-354 -> 339-351, non-ASCII 163-170 -> 163-168 (noise).

Rig: Linux x86-64 workstation (WSL2), JDK 25, in-process, 3 rounds, old built twice as its own control; base df881f8bc. The table of bytes
is from one run of a seeded generator, not a timing. Not measured: Apple, Android, JS.

## 2026-12-08: QPACK's decoder fails a reference at or beyond the section's Required Insert Count (RFC 9204 2.2.3)

One comparison per dynamic line. Decode rows, ns, in-process JMH, 3 rounds, C2: dynamic table request 248-260 -> 253-256, response
251-260 -> 255-260, non-ASCII 87-91 -> 86-87; static only 1294-1326 -> 1295-1335, 1030-1069 -> 1056-1059, 429-473 -> 433-437. C1 within
1-2%. All noise; bytes allocated unchanged.

Rig: Linux x86-64 workstation (WSL2), JDK 25, 3 rounds, old built twice as its own control; base df881f8bc.

## 2026-12-08: QPACK's encoder counts its blocked streams instead of walking every stream

Deciding whether a section may block walked every stream with a section out. Now a count is kept.

| One section on each of N streams that have a section out, ns (bytes) | Before | After |
|---|---|---|
| C2, N = 16 | 252-260 (597) | **212-216** (592) clear |
| C2, N = 256 | 1082-1197 (707) | **203-211** (684) clear |
| C2, N = 4096 | 15413-18253 (660) | **207-214** (684) clear |
| C1, N = 16 / 256 / 4096 | 871-907 / 4930-5230 / 82099-85381 | **572-582 / 563-570 / 581-590** clear |
| encode with the dynamic table, C2: request / response / non-ASCII | 310-346 / 331-354 / 163-170 (1140 / 1116 / 628 B) | 339-347 / 336-359 / 167-170 (**1052 / 1028 / 540 B**), noise in time |
| insert, evict, decode, acknowledge, C2 | 318-337 (972 B) | 318-329 (**884 B**), noise |
| static only encode, decode, the codec | | within noise; C2 static encode request +1% and response +2% (the build without this change: -1% / +1%) |

The saving in bytes is a stream's state kept for the next stream instead of made again (an `ArrayDeque` and its array).
Not settled: whether the C2 static encode +2% is real. It runs none of the changed code (no blocked streams are allowed on it), the
build before this change is level with the old one, and the old build against itself varies by up to 2% (13% on one row); a longer run
needed alien's bench lane, which another job held.

Rig: Linux x86-64 workstation (WSL2), JDK 25, in-process, 3 rounds x 2 modes (C1 and C2), old built twice as its own control; base
df881f8bc. Raw: socket-bench/out/qpack-rfc-2026-12-08.

## 2026-12-08: `QuicConnection.dispatcher`: a connection's code on the thread that serves it

Opt-in: a block in `withContext(connection.dispatcher)` (client), or a server's handlers (`ServerConfig.handlers`, internal
for now), runs on the connection's own loop thread. A write made there is queued and leaves once, at the end of the loop
pass that ran it; at most 256 handler steps of one connection run per pass. The default (handlers on workers) is unchanged.

| alien, Linux x86_64, `::1`, 6 rounds | before (df881f8bc) | after, default | after, client + server on the loop |
|---|---|---|---|
| 1 stream, round trip p50 / p99 | 87.2 / 260 us | 88.2 / 259 us (noise) | **36.1 / 159 us** clear |
| 1 stream, CPU per round trip | 115 us | 114 us | **52.9 us** clear |
| 1000 streams, msg/s (CPU per msg) | 370k (8.3 us) | 368k (8.2 us) noise | 376k (**5.3 us**), msg/s noise, CPU clear |
| 1000 streams, datagrams per send call, client / server | 43 / 15 | 46 / 16 | 51 / 52 |
| 64 streams, msg/s (CPU per msg) | 229k (12.1 us) | 230k (12.0 us) noise | **215k** (-6%, clear) (**5.8 us**) |
| bulk, 64 streams, MiB/s (CPU per 64 KiB) | 638 (414 us) | 608 (424 us) noise | 656 (**350 us**) |
| 100 connections, 1 stream each, msg/s | 158k | 158k noise | **111k (-30%, clear)**: one server loop thread runs every handler |

Server alone on its loop: 1 stream p50 61.8 us; 64 streams **297k msg/s (+30%)**; 1000 streams 347k (-6%); 100 connections 110k.
Client alone: p50 73.2 us; 64 streams 240k (+5%); 1000 streams 333k (-10%).

Before the end-of-pass flush (the prototype), a loop-thread write sent its own datagram: 1000 streams 198k msg/s at 1.0 datagram
per send call; with it, 376k at 51.

The bound, both ends on the loop (5 rounds), against the default's 370k msg/s; "fair" is one connection echoing on 1000 streams
while 100 others each echo 64 bytes every 20 ms, and the quiet ones' round trips:

| steps per pass | 1000 streams msg/s | fair: busy msg/s | fair: quiet p50 / p99 |
|---|---|---|---|
| default (workers) | 369k-370k | 346k-350k | 1.38-1.39 / 4.8-5.1 ms |
| 16 | 309k | 261k | 0.29 / 1.8 ms |
| 64 | 347k | 315k | 0.56 / 2.3 ms |
| **256 (chosen)** | **373k** | **339k** | **1.64 / 5.7 ms** |
| 1024 | 393k | 355k | 3.37 / 9.1 ms |
| unbounded | 388k | 353k | 3.36 / 10.4 ms |

256 is the one bound that keeps both at the default's level; 1024 is 6% faster at 1000 streams but nearly doubles the quiet
connections' p99. The bound does not explain the 64-stream loss: 217k at 256, 1024 and unbounded alike.

This Mac (127.0.0.1, 6 rounds; a shared machine, so wide ranges), both ends on the loop against before: 1 stream p50 40.7 against
58.9 us, CPU per round trip 48 against 78 us; 1000 streams 116k against 82k msg/s (ranges overlap) at 15.9 against 35.3 us of CPU
per message, clear; 64 streams 100k against 85k (overlap), 19 against 34 us, clear; bulk 964 against 992 MiB/s (noise), 304 against
420 us per 64 KiB, clear. The default arm matched before in every case.

An Android phone (realme, both ends in one release-build process, JNI, 5 rounds of 2), both on the loop against before: 1 stream
p50 468 against 957 us, p99 557 against 1542 us; 1000 streams 29.1k against 26.6k msg/s, 64 streams 27.3k against 16.8k, CPU per
message -41% and -60%, all clear. **Bulk on 64 streams loses 31%** (102 against 148 MiB/s, clear; client alone on the loop 111): the
64 KiB writes are then copied on the loop thread. The default arm matched before in every case.

Rig: alien bench lane (client and server on 4 cores each), JVM FFM, JDK 25, one connection unless stated, separate processes,
arms interleaved, base run twice per round as its own control (medians within 0.5%); base df881f8bc, new: the head of the branch that adds it. Not
measured here: Windows; JNI backend (tested, not timed).

## 2026-12-08: QPACK's encoder and decoder without coroutines

The table's work no longer suspends per field; a section's insert is told to the peer after the section is made. With it: a match in the
table is found without measuring its text again, an eviction check boxes nothing when no section is out, and a section's dynamic fields
are the table's own objects. Strings share http-core's Huffman code.

| A section, ns (bytes allocated) | Before | After |
|---|---|---|
| encode, dynamic table: request | 453-539 (1628) | **297-403 (1140)** clear |
| encode, dynamic table: response | 446-537 (1476) | **289-384 (1148)** clear |
| encode, dynamic table: non-ASCII | 204-225 (868) | **158-170 (628)** clear |
| encode, static only: request / response / non-ASCII | 1295-1358 / 1079-1294 / 762-870 | 1283-1338 / 1043-1129 (noise) / **720-739** clear |
| decode, static only: request | 2404-2500 (836) | **1129-1201** clear (1308: more) |
| decode, static only: response | 1749-1838 (716) | **955-971** clear (1116: more) |
| decode, dynamic table: request / response / non-ASCII | 288-319 / 297-330 / 96-115 (260-368) | 283-289 / 299-312 / 93-100, noise (180) |
| insert, evict, decode, acknowledge | 406-594 (1396) | 372-416 (1156), noise here; clear in an earlier set of rounds |
| 1000 HTTP/3 requests at once, us of wall / CPU each | 22.8-31.6 / 204-247 | 22.0-24.1 / 209-245, noise |

C1 only: encode with the dynamic table -48% to -59%, static-only decode -19% to -22%, insert and evict -19%, all clear; nothing slower.
Static-only decode allocates more under C2 (as much as before under C1): the shared Huffman decode is a call, so the scratch buffer's
handle is no longer optimised away.

Rejected: building a non-ASCII string's octets as a string to Huffman-code them: encode 2.1x slower (302 -> 643 ns), and ASCII 1.2x.

Rig: in-process, 3 rounds of one fork each, the old build twice a round as its own control (its two spread by up to 12%), medians of 4
iterations; base 1816d5e7c. Not measured: x86, Android, native.

## 2026-12-08: a client's unanswered handshake sends two probes from its first timeout

Until the server answers its handshake, a client sends two probes on the first probe timeout (PTO), not one. The first packet, the wait
and its doubling are unchanged. The owner took the cost below for the connects it saves.

Simulated as in the entry below: 32,000 downloads of 1 KB, each on a new connection.

| Loss | Failed | p50 / p95 / p99, ms | Packets |
|---|---|---|---|
| 0% | 0 -> 0 | 60/60/60 -> same | 352k -> same |
| 5% | 0 -> 0 | 60/1060/3058 -> **60/1060/2062** | 381k -> 386k |
| 10% | 1 -> 0 | 60/1329/3147 -> **60/1066/3058** | 413k -> 423k |
| 30% | **122 -> 87** | 404/6649/15050 -> 415/**3960/9158** | 576k -> 595k |

**The cost, in a full queue**, 140 paired seeds, mean change and its 95% range. "Three" is the rejected variant below:

| Flows | Bystander's loss | Three | Goodput | Queue drops |
|---|---|---|---|---|
| 30, 1 KB, 2 Mbit/s | **4.63% -> 5.32%** (+14.9% +-1.6) | 5.30% | **-6.4% +-1.6** | 14.6% -> 16.7% |
| 12, 1 KB, 2 Mbit/s | **1.46% -> 1.63%** (+11.8% +-3.8) | 1.65% | -2.3% +-2.0 | 4.2% -> 4.7% |
| 30, 20 KB, 5 Mbit/s | **5.83% -> 6.52%** (+11.8% +-1.2) | 6.49% | -0.6% +-0.1 | 34.3% -> 36.6% |

Completed downloads in a full queue: no change past noise.

Rejected: two Handshake probes and a third datagram of 1-RTT data: 62 failures at 30% loss, not 87, but it sent three datagrams on 12,104
of 39,387 timeouts. RFC 9002 §6.2.4 allows two. The old code sent three on 6,077 of 45,170, from a second PTO on; now none does.

Base 026fee320. Simulator: real quiche connections on a virtual clock; not a real network.

## 2026-12-08: what QUIC re-sends on a probe timeout (PTO)

On a PTO quiche re-sent its one or two oldest unacknowledged packets, so two lost session tickets could keep a response out of every
probe. Stream data now goes first, longest-waiting first, in two probes; a path with no RTT sample takes its first PTO from the
handshake's own time.

Simulated, 15 ms each way, losses in bursts of up to 3, BBRv2, 32,000 downloads of 1 KB, each on a new connection (50 streams: 50,000
downloads, 50 streams to a connection). Retransmitted bytes include the second copies.

| Loss | Failed | p50 / p95 / p99, ms | Packets | Retransmitted |
|---|---|---|---|---|
| 5% | 0 -> 0 | 60/1060/3058 -> same | 385k -> 381k | 5.5 -> 4.7 MB |
| 10% | 1 -> 1 | 60/1371/3161 -> 60/1329/3147 | 421k -> 413k | 11.9 -> 10.0 MB |
| 30% | 135 -> 122 | 469/7054/15046 -> 404/6649/15050 | 608k -> 576k | 50.7 -> 43.7 MB |
| 10%, 50 streams | 0 -> 0 | 49/288/542 -> **49/169/369** | 143k -> 152k | 11.3 -> 13.2 MB |
| 30%, 50 streams | **2503 -> 1139** | 86/2297/7152 -> 99/1454/4294 | 233k -> 254k | 44.9 -> 48.7 MB |

The failures left on short downloads are the handshake: a client whose first packets are all lost. 135 -> 122 is within noise.

**A full queue**, 140 paired seeds, mean change and its 95% range. A bystander sends a steady stream through the same queue:

| Flows | Bystander's loss | Goodput | Queue drops | Retransmitted |
|---|---|---|---|---|
| 30, 1 KB, 2 Mbit/s | 4.68% -> 4.63% (-0.9% +-1.5) | +4.0% +-2.3 | 14.1% -> 14.6% | +1.3% +-1.6 |
| 12, 1 KB, 2 Mbit/s | 1.42% -> 1.44% (+1.0% +-4.6) | +0.2% +-2.6 | 4.0% -> 4.2% | **+8.7% +-4.3** |
| 30, 20 KB, 5 Mbit/s | 5.84% -> 5.88% (+0.8% +-1.3) | about the same | 34.1% -> 34.3% | +1.0% +-0.9 |

The extra drops are our own second copies. Completed 1 KB downloads: 1185 -> 1163 and 1256 -> 1240, the first just past noise.

**No loss**, all noise, 3 rounds (bulk 9), with the old library against itself as control: round trip p50 55.8 -> 55.3 us, 1000 streams
86.5k -> 85.6k/s, bulk 1,644 -> 1,652 MiB/s. Allocation the same.

Rejected:

- Two probes from a client's first handshake PTO too: 30% loss failures 135 -> 68-90, but bystander loss 4.5% -> 5.3% in a full queue.
  Taken later: the entry above.
- Two copies of a session ticket: no gain, slightly more drops.
- One probe on the first PTO: bystander loss falls to 4.3%, but p50 at 30% loss rises to 495 ms, and a lost tail waits for a second PTO.
- Holding a client's handshake PTO to one Handshake packet when 1-RTT data goes beside it: 162 failures at 30%, against 135.
  Taken later, with the two probes.

Simulator: real quiche connections on a virtual clock; not a real network.

## 2026-12-08: a TLS reconnect on native Linux, Node.js and Apple resumes its session

By the test server's own word, Linux and Node.js never resumed, and parsed the system's roots on every connect. Connections that trust
the same now share the parsed roots and the sessions: two per host and port, 64 in all. Apple asked for no tickets; now it does.

| A reconnect, p50 / CPU per connect | Before | After |
|---|---|---|
| Linux, TLS 1.3 (4 rounds) | 2.10-2.20 ms / 2.01-2.10 ms | **0.38-0.40 ms / 0.43-0.45 ms** (-82% / -78%, clear) |
| Linux, TLS 1.2, `tcpNoDelay` (3 rounds) | 2.17-2.23 ms / 2.05-2.11 ms | **0.32-0.33 ms / 0.43-0.45 ms** (-85% / -79%, clear) |
| Linux, TLS 1.2, Nagle on (4 rounds) | 2.18-2.24 ms / 2.05-2.17 ms | **1.34-1.40 ms / 1.84-1.99 ms** (-38% / -8%, clear) |
| Node.js, TLS 1.3 (6 rounds) | 6.74-7.21 ms / 6.86-7.16 ms | **0.69-1.23 ms / 0.89-1.24 ms** (about -85%, clear) |
| Apple, TLS 1.2, the connects that resume (every second) | 1.80 ms [1.49-2.04] | **0.76 ms [0.62-0.87]** (-58%, clear) |

Nagle holds a resumed TLS 1.2 connection's first write, because the client's handshake message is the last one and is not yet
acknowledged: `TransportConfig.LOW_LATENCY` avoids it. First connects, noise: Linux 4.28 -> 4.37 ms (80 each, quartiles
4.16-4.66 and 4.26-4.58), CPU 3.40 -> 3.34 ms; Node.js 18.9-21.9 and 20.3-21.6 ms; Apple within 0.2 ms either way.

A session takes 17.6 KB of memory on Linux (two-certificate chain), so at most 1.1 MB for one set of checks.

Negative result: Apple TLS 1.3 does not resume. Network.framework resumes a 1.3 session only with early data on, and that switch is
private API; fast open does not set it.

Rig: Linux arm64 container of 4 CPUs on the Mac, 113 roots; Node 24 and Apple on the Mac. OpenSSL server for Linux and Node.js, Node.js
server for Apple. Apple is a probe with the library's settings, and its CPU was not measured. The Linux binaries are debug builds.

## 2026-12-08: QUIC's JVM natives in an artifact per host

Jar sizes, not speed. A JVM app's download for QUIC was `socket-quic-jvm` with all five hosts' natives, 12.73 MB on this tree (alpha05's `socket-quic-quiche-jvm` alone: 11,841,332 B). Now `socket-quic-jvm` is 5,266,689 B, plus the hosts the app runs on:

| `socket-quic-natives-` | bytes | app's total, against 12.73 MB |
|---|---|---|
| `macos-arm64` | 1,195,298 | 6.46 MB (-49%) |
| `macos-x64` | 1,272,240 | 6.54 MB (-49%) |
| `linux-arm64` | 1,348,026 | 6.61 MB (-48%) |
| `linux-x64` | 1,418,340 | 6.69 MB (-47%) |
| `windows-x64` | 2,238,529 | 7.51 MB (-41%) |
| `all` (261 B itself) | 7,472,433 | 12.74 MB |

macos-arm64 built from this tree; the other hosts' libraries are alpha05's.

## 2026-12-08: a TLS reconnect on Android and the JVM resumes its session

Every TCP TLS connect made its own `SSLContext`, and JSSE and Conscrypt keep a client's sessions in the context, so no connect ever
resumed. Connections that trust the same now share one. By the server's own log, reconnects resumed went from 0 of 10 to 10 of 10 over
HTTP/1.1 and HTTP/2; HTTP/3, which has its own ticket store, resumed 10 of 10 before and after.

| A connect and its first 1 KiB, p50 / CPU per connect | Before | After |
|---|---|---|
| HTTP/2, reconnect (5 rounds) | 12.1 ms [11.2-13.2] / 10.2 ms [9.3-11.6] | **10.0 ms [9.0-10.9] / 8.0 ms [7.1-8.5]** (-17% / -21%, clear) |
| HTTP/1.1, reconnect (2 rounds) | 10.9 ms [10.7-11.0] / 8.6 ms [8.4-8.8] | **8.6 ms [8.3-8.9] / 7.1 ms [7.0-7.2]** (-21% / -18%, clear) |
| HTTP/2, first connect (5 rounds) | 12.0 ms / 9.6 ms | 12.1 ms / 9.7 ms (noise) |
| HTTP/3, reconnect (2 rounds) | 13.9 ms / 12.8 ms | 13.7 ms / 12.8 ms (noise) |

Beside them, reconnecting over HTTP/2: OkHttp 10.5 ms / 8.4 ms, Cronet 11.3 ms / 5.2 ms. HTTP/3 gains nothing from resuming here: full
handshakes to the same port are 13.3-14.6 ms. A resumed TLS 1.3 handshake without 0-RTT takes as many round trips as a full one, so it
saves the certificate's work only.

Rig: realme RMX3933, Android 16, release build, Caddy on the same phone, 20 connects a run, first connects and reconnects in processes of
their own, rounds interleaved; base 949c4a3bd, new = base plus the change. Not measured: the JVM's speed, and a network.

## 2026-12-08: a stream per request, the read that kept nothing no longer wakes the loop

Base v5.0.0-alpha05 and 066b676bc, new = 066b676bc plus the fix. A Linux machine, JDK 25 (FFM both ends), loopback, client and peer in separate processes, 2 to 3 interleaved rounds of 4 windows; the build before the unified QUIC verbs (9f216cb3b) measured beside them.

The cause: the unified read asks for its bytes "kept", and when the stream's data and FIN arrive together the read is lent them as the stream's last. A kept read's return handed the loop the buffer to settle, so the loop thread was woken (eventfd write and read) once a request, on the client and on the peer. The fix settles it from the thread the read was made on when that thread may enter the connection (a main thread still hands it to the loop). A first try that skipped the settle was rejected: it left the 64 KiB buffer and the stream-table entry until another read, a close or the connection's end. System calls on the client per request: writes and reads 1.0 -> 2.0 (alpha05 1.0), futex 14.6 -> 17.8.

| Stream per request, 64 B echoed to FIN | alpha05 | 066b676bc | fixed |
|---|---|---|---|
| p50 | 194 us | 222 us (+14%, clear) | 179 us (-8% against alpha05, clear) |
| rate | 4899 /s | 4290 /s | 5220 /s |
| CPU client / peer | 112 / 92 us | 135 / 114 us | 121 / 98 us |
| allocation client / peer | 3259 / 2998 B | 3552 / 3192 B | 3595 / 3192 B |

1000 streams, the 64 B round trip on one stream, bulk 1 and bulk 64 against 066b676bc: same (noise).

Left over: CPU is still about +7% and allocation +10% against alpha05 for a stream per request, spread over the per-stream scope of the new reads and sends (the read scope, its lease, the sender's frames); not chased here. Not measured: JNI, other hosts, JDK 17/21.

Also seen, not fixed: the lease table gives each new link the next of 16 stripes, and a stripe with no free slot doubles the table, so a process that opens 16 links holds about 500k slots (about 28 MB allocated in the profile).

## 2026-12-08: a stream's send queue keeps its counters in fields, not in an `AtomicLongArray`

Base 1351cab02. On Android's runtime every element access of `java.util.concurrent.atomic.AtomicLongArray` goes through a VarHandle
call (`artInvokePolymorphic`) that allocates: 5.6% of a Pixel's samples in a 64 B round trip came from `SendChunks`' words. Now the gate
is one `AtomicLong` and the five counters, one writer each, are `@Volatile` fields.

| Case, realme | Before | After |
|---|---|---|
| bulk 1 | 101.7 MiB/s, 22.5 ms/MiB | **125.4 MiB/s (+23%, clear), 20.0 ms/MiB (-11%, clear)** |
| new stream per request, p50 / CPU | 2277 us / 2683 us | **2172 us (-4.6%) / 2576 us (-4%, clear)** |
| 1 stream, p50 / CPU | 899 us / 1059 us | 860 us / 997 us (noise) |
| 1000 streams | 26.4k msg/s | same |
| Pi 5 (HotSpot), every case | | within noise (1 stream p50 89.7 -> 88.4 us, bulk 1 301 -> 364 MiB/s with overlapping ranges) |

Rig: realme RMX3933, Android 16, release build, JNI, both ends in one process, 2 passes of 5 rounds interleaved with the arm before;
Pi 5, JDK 25, FFM, loopback, two processes, 3 rounds interleaved. The object holds 40 bytes of fields and one 16-byte `AtomicLong` in
place of a 64-byte array. The send queue's Lincheck models pass.

Other `AtomicLongArray` / `AtomicIntArray` users that run on ART and were not changed, because no profile points at them: `OpTrail`
(about six stores a stage, every operation), `DatagramRing` (datagrams only), `ReceiveChunkPool` (TCP), `sans-io` `InFlight` and
`OrderedRing`. Profile before touching them.

## 2026-12-08: a read that comes back short is not followed by a read that finds nothing (`GotLast`)

Base 9ec4e9b83. A UDP read that returns fewer datagrams than it had room for found the socket empty (`recvmmsg` stops at EAGAIN; level
triggered epoll and kqueue report anything that came after), so the loop does not read again before it sleeps.

| Case | Before | After |
|---|---|---|
| Pi 5, 1 stream, `recvmmsg` a round trip (client / server) | 3.98 / 3.47, half of them empty | 1.99 / 1.83, none empty |
| Pi 5, 1 stream, p50 / CPU both ends | 89.7 us / 160 us | 86.7 us / 151 us (noise) |
| Pi 5, new stream, 1000 streams, bulk 1 | | all within noise |
| realme, 1 stream p50 / CPU | 899 us / 1036 us | 899 us / 1059 us (noise) |
| realme, new stream per request p50 / CPU | 2335 us / 2775 us | 2277 us / 2683 us (-3%, noise) |
| realme, bulk 1 | 97.8 MiB/s | 101.7 MiB/s (noise) |

Rig: Pi 5, JDK 25, FFM, loopback, two processes, 3 rounds interleaved with two other arms; realme RMX3933, Android 16, JNI, both
ends in one process, 2 passes of 5 rounds interleaved. Half the `recvmmsg` calls go, as designed; the saving (about 7 us each on the
realme, 3% of a round trip) is below what either rig can resolve. Kept: fewer system calls, no cost found.

## 2026-12-08: holding the ACK for the handler's reply (AckRule.AcrossTurns as the default), 64 B request and response

Base 9ec4e9b83 (phone: f2023d8f7 plus the measurement harness). Prototype: `AcrossTurns` as the default rule of clients and servers. Rejected.

**Where the four datagrams come from.** The default rule, `UntilPassEnds`, holds an ACK only until the loop pass ends. A handler
runs on its own thread, so its reply lands after the pass and the held ACK leaves alone, then the data follows: 2 datagrams each way.
`AcrossTurns` (`AckHold`, already in the tree) holds the ACK for the reply, within max_ack_delay, and halves them.

| Case | Datagrams a round trip (client / server) | p50 | CPU, both ends |
|---|---|---|---|
| Pi 5, 1 stream | 2.0 / 2.0 -> 1.0 / 1.0 | 86.2 -> 101.8 us (**+18%, clear**) | 152 -> 160 us (noise) |
| Pi 5, new stream per request | 4.0 / 4.0 -> 2.0 / 3.0 | 241 -> 260 us (+8%, clear) | 432 -> 394 us (-9%, noise) |
| Pi 5, 1000 streams, bulk 1 | same | same | same |
| realme, 1 stream | not counted | 831-926 -> 1124-1161 us (**+30%, clear**) | 902-1013 -> 1070-1128 us (+11%, clear) |
| realme, 1000 streams | not counted | 25.6-27.1k -> 24.3-25.2k msg/s (-5%, clear) | 112-119 -> 119-122 us |
| realme, new stream per request, bulk 1 | not counted | same | same |

Rig: Pi 5 (4 cores), JDK 25, FFM backend, loopback, two processes, 2 rounds x 5 counted samples, interleaved; realme RMX3933 (6 x A55
+ 2 x A75), Android 16, release build, JNI backend, both ends in one process, 5 rounds.

**Why it loses.** The wins are fewer datagrams, but the loop then parks in `epoll_wait` until the reply and the reply must wake it: `strace -c` on
the Pi shows eventfd writes a round trip going from 0.36 to 1.0 on each side. With the ACK written alone, the loop is busy for 10-57 us
(a `sendmmsg`) while the handler thread replies, so the reply finds it awake; the ACK-only datagram costs CPU and hides a wake. The
work-count gates (`CoreWorkCountAllocationTests`) also fail: rearms-taken 4.0 an op against a gate of 2.2, one timer re-arm for each hold.
Not measured: a real network with a round trip of milliseconds, where the wake is cheap against the delay; loss recovery with holds.
Kept for a later try: hold only while the reply is due within a few microseconds (a spin of the loop is not affordable).

## 2026-12-08: the final alpha06 against alpha05, JVM TCP, TLS, HTTP/1.1 and HTTP/3

Base v5.0.0-alpha05, new 066b676bc. A Linux machine, JDK 25, loopback, client and peer in separate processes, 8 rounds (16 for the TCP/TLS round trip and the HTTP/1.1 TLS bulk), interleaved, the same build run twice as a control.

| Case | Speed | CPU | Allocation |
|---|---|---|---|
| TCP round trip 64 B, plain | p50 -0.4% (noise) | -0.5% (noise) | 1312 -> 1400 B (+6.7%, clear) |
| TCP round trip 64 B, TLS | p50 +0.6% (noise) | +2.3% (noise) | -1.0% (clear) |
| TCP 64 connections, plain | -2.9% (noise) | +2.9% (noise) | +6.7% (clear) |
| TCP bulk down, plain / TLS | +2.1% / +0.3% (noise) | noise | -0.3% (noise) / -0.9% (clear) |
| TCP bulk up, plain / TLS | +2.0% / +0.7% (noise) | +3.8% / +3.6% (noise) | +14.3% / +3.2% (clear) |
| HTTP/1.1 TLS, 1 KiB, 1 and 64 callers | same (noise) | +0.9% / +2.2% (noise) | same |
| HTTP/1.1 TLS bulk 32 MiB | -2.6% (noise) | +2.8% (noise) | same |
| HTTP/3 single / 64 streams / bulk | same (noise) | +0.9% / +1.7% / -0.3% (noise) | +3.9% / +4.2% / +4.5% (clear) |

Nothing in this table is slower (raw QUIC streams were measured later: a new stream per request is 18% slower, p50 191 -> 225 us, CPU +24%, cause being traced). The two leanings seen on the older build (HTTP/1.1 TLS bulk -6% rate, TLS round trip +7% p50) are gone. Allocation of the deprecated read() path is higher; the new read{} allocates 45% less per plain round trip (722 B) and 99% less on bulk up. Not measured: macOS, Android, native Linux, connect-heavy cases; the last 32 B a round trip came with the native Linux fixes (e3960fda1).
## 2026-12-08: a client keeps its PTO backoff until the server validated its address (RFC 9002 §6.2.1)

Base 9ec4e9b83. Deterministic handshake replays (core client and server, virtual time, 15 ms each way, `HandshakePacing.Adaptive`), 200 seeds
a case, time to the client's handshake completing. No network, so no throughput or CPU figure.

| Loss (to server / from server) | Completed | p50 / p90 / p99 / max (ms), old = new |
|---|---|---|
| 10 / 10 % | 200 / 200 | 45 / 285 / 765 / 1734 |
| 20 / 20 % | 200 / 200 | 120 / 765 / 1725 / 2724 |
| 30 / 30 % | 200 / 200 | 285 / 840 / 2724 / 3645 |
| 10, 20, 30 / 0 % | 200 / 200 each | old = new in every column |
| 0 / 10, 20, 30 % | 200 / 200 each | old = new in every column |
| 10 / 10 %, `Rfc9002` prior | 200 / 200 | max 3282 -> 3387, others equal (one seed, +105 ms) |

A server that acknowledges every Initial and never answers: 80 packets in 20 s at a steady 241 ms before, a doubling gap after
(20 s of the kwik `handshakecorruption` shape, sealed acknowledgements). Outcome: no change to any lossy handshake measured; the one
seed that moved is within what an `Rfc9002` prior changes. Not measured: a real peer that acknowledges Initials slowly, and loss above 30 %.
A client that has taken n PTO expiries without a Handshake or 1-RTT acknowledgement now waits 2^n of its PTO, where it waited one;
the 10 s handshake bound still ends it.

## 2026-12-08: an encoder's skipped bytes are zeroed on TCP/TLS (security fix)

Base 4784b3259. Nanoseconds to encode one message into a pooled buffer, no network.

| Version | 16 B | 100 B | 1 KB | 64 KB | Outcome |
|---|---|---|---|---|---|
| Base | 10.2 | 13.9 | 74.6 | 4,060 | |
| Wipe the buffer before every encode | 970 | 490 | 553 | 11,700 | Rejected: too slow |
| Zero a gap only as it opens (771524840) | 10.8-12.5 | 15.8 | 79.0 | 4,152 | Merged |

The two changes were measured in separate runs, whose bases agree to within about 5%.
Many threads encoding 100 B nonstop: at 8 threads, 2,300-2,500 ns before and 2,750-2,900 after. The shared pool is nearly all of
that (one thread: 13 ns). Not measured over real TCP connections.

## 2026-12-08: memory of QUIC streams, second try, the send limits (84492d642)

Base 4784b3259, 4 rounds. 64 KiB of unsent data per connection, growing to 1 MiB; buffers returned after 20 ms of quiet.

| Case | Speed | Sender CPU | Allocation |
|---|---|---|---|
| Bulk 1 | same | +3% (noise) | -3.5% (clear) |
| Bulk 4 | -3% (noise) | +3% (noise) | -8.5% (clear) |
| Bulk 64 | **-12% (clear)** | **+27% (clear)** | **+61% (clear)** |
| 1000 streams | **-11% (clear)** | **+6% (clear)** | +6% (noise) |
| 1 stream round trip | p50 +0.8% (noise) | +4.5% (clear) | same |

Rejected: busy streams pay for what only idle or stuck ones save.

## 2026-12-08: memory of QUIC streams, first try (99159d6f3)

An idle stream gives its buffers back at once (ad0e03500), and a connection holds at most 1 MiB of unsent data (99159d6f3).

Memory, 1000 idle streams, KiB a stream, base bb5be5a6c, 3 runs, after a forced GC:

| | Buffers | Heap |
|---|---|---|
| Server | 80.0 -> 4.1 | 2.7 -> 1.9 |
| Client | 80.0 -> 1.0 | 1.9 -> 1.1 |

Speed, over Thunderbolt between two Macs with 9000-byte packets, 4 rounds:

- 1000 streams: about -10% speed and +18% server CPU (clear), from giving buffers back.
- Bulk 64: +28% sender CPU and 14.0k -> 44.0k bytes allocated per MiB (clear), from the 1 MiB limit.
- Bulk 1 and the 1-stream round trip: same.

Rejected as it is: the memory is worth having, the slowdown is not.

**Why, from traces (loopback):**

- 1000 streams: buffers are taken and returned per message; the pool keeps 256 spare, up to 908 are out at once, so it allocates and
  zeroes new 64 KiB buffers (about 11% of Java samples).
- Bulk 64: senders slept more often than on the base (18,852 against 5,292 recorded; the traces lost part of their window, so the
  ratio is rough).
- Also on the base: with 1000 streams the sender's workers wake about once a message, about 26% of its connection thread's samples;
  copying is 7-10% of samples in bulk 64.
- Found later in the same traces: about one packet a message with 1000 streams. quiche 0.30 puts one stream's data in a packet.
- **Trace trap:** System Trace dropped most of its window while another process made 3 million system calls. Look for time gaps before
  working out a rate; shares of samples are still good.

**Open:** over Thunderbolt one connection's bulk speed falls as streams are added, on the base too: 1,133 / 615 / 503 MiB/s at
1 / 4 / 64. Loopback doesn't show it.

## 2026-12-09: deleting the owned `ClientSocket.read()` costs the echo benchmark nothing

**Question:** does the echo loop get slower when it reads in a `read { }` block and writes the lent bytes (`Lent.unguarded()`, no
scratch copy) instead of taking an owned buffer from `read()`?

**Result:** `TcpRoundTrip`, echo of 64 B and 1 KiB, JMH sample-time p50, 5 interleaved rounds of base / new / base (A/A arm).

| Arm | p50, 64 B (µs), per round | spread |
|---|---|---|
| base, before the deletion (A) | 124, 90, 108, 90, 95 | |
| base again (A/A) | 92, 90, 91, 91, 102 | A/A spread 90-124 |
| new | 92, 94, 147, 100, 148 | rounds 3 and 5 are noisy: another job shared the machine |

The fastest rounds are equal (A 89.7, A/A 89.9, new 91.6 µs); the new arm's two slow rounds also raised its fast metrics at once
(a load burst, not a code path), and no A round that ran in a quiet window is faster than a new one. Within noise; no regression
seen. A 1 KiB echo is the same (A 91, new 88-90 in the quiet rounds).

**Rig:** Mac Studio, JDK 25, loopback, under bench-guard and bench-window. Base `4f2c393f2`, new `4f2c393f2` + the deletion.
`ManyConnectionEcho` (hundreds of connections) is not run on the Studio; its read loop is the same change.

## 2026-12-10: stream-owned reusable read and write ops, kept from a half's third operation

**Question:** how many bytes does a stream's read and write path allocate, and does the QUIC round trip or throughput move, when a stream half keeps one reusable op and hand-off slot for its later operations instead of making them per call?

**Design:** a half's first two operations each run on an op made for them alone (as cheap as before); the third makes the op the half keeps, and later ones run on it while it is idle. The first attempt kept the op from the second operation and made the op bigger for every stream: single-use streams cost 20 to 35 B more than the base (handler reads once 1546 against pin 1530, receiver 1711.7 against 1700). Keeping from the second operation still cost a stream that runs twice the kept op and its slot (about 40 B), so the keep moved to the third.

**Allocation:** `coreAllocationTest`, caller B/echo, base `7849e2286` against new (final code).

| Gate | base | new | pin before -> after |
|---|---|---|---|
| one stream, caller total | 815.8 | 632.0 | 950 -> 736 |
| new stream per echo, caller total | 2184.1 | 2175.9 | 2400 -> 2391 |
| handler, reads once (pool B/stream) | 1512 to 1514 | 1507 | 1530 -> 1525 |
| handler, closes (pool B/stream) | 1057 to 1058 | 1051 | 1080 -> 1074 |
| receiver, new stream per echo | 1687.9 or 1712.0 | 1712.0 to 1712.3 | 1700, not lowered |

The receiver row reads 1688 or 1712 on the base itself, run to run (1711.9, 1687.9, 1712.0 on `7849e2286`; alone or in the whole suite), and the new code read 1712 in eight runs. The base fails its own pin about as often as not on this Mac Studio; it is unchanged by this work.
Rejected on the way: keeping the op from the second operation (above); keeping the bytes of a write in fields of the write op, which made the op of a FIN-only write 16 B bigger (handler closes 1074 against 1058 on the base).

**Throughput and latency A/B:** `benchmarks/jvm` JMH, FFM backend, one fork, 3 warm-up and 5 measured 1 s iterations, four rounds each of base `7849e2286` and new run as base, new, base, new, base, new, base, new. A temporary `quicab` configuration of only the four QUIC benchmark classes (not committed). Mac Studio, JDK 21 launcher, loopback, machine otherwise idle but without bench-guard. p50 in microseconds per round (SampleTime), bulk in MiB/s.

| Benchmark | base, per round | new, per round | medians base / new |
|---|---|---|---|
| long-lived stream round trip, 64 B | 43.71 44.03 43.78 44.61 | 43.65 44.22 43.78 44.93 | 43.90 / 44.00 |
| long-lived stream round trip, 1 KiB | 44.29 44.42 44.86 45.57 | 44.74 45.50 44.48 45.31 | 44.64 / 45.02 |
| round trip beside a blocking handler | 43.97 44.16 42.62 45.25 | 44.99 44.03 44.03 43.84 | 44.06 / 44.03 |
| stream per request (open, write, FIN, read, close) | 106.37 106.37 106.50 106.50 | 107.65 106.62 106.88 106.50 | 106.43 / 106.75 |
| bulk throughput, MiB/s | 1334.6 1321.6 1307.8 1376.5 | 1328.4 1342.1 1328.0 1353.4 | 1328.1 / 1335.2 |

Every new median is inside the base's range of rounds; the largest difference is the 1 KiB round trip, +0.4 us (0.9%), within the base's own 1.3 us spread. The p99 columns show the same (base 57.6 to 77.7, new 59.1 to 71.8 us). No regression; no gain either, as the round trip is dominated by the loop's wake-ups, not by the op.
An earlier four-round run of the first (not final) code gave the same medians within 0.7% (stream per request 106.62 against 106.37).


## 2026-12-10: echo trim A/B, 8 interleaved rounds (base `7849e2286` against `c7bf3c884`)

**Question:** did the reusable stream ops slow the QUIC round trip or bulk throughput? A 3-round run taken beside other Gradle builds showed bulk 950.6 MiB/s on one new round.

**Method:** `benchmarks/jvm` JMH, FFM backend, JDK 21 launcher, loopback, one fork, 5 warm-up and 10 measured 1 s iterations, 8 rounds run as new, base, new, base, ... (16 runs). A temporary `quicab` configuration of the QUIC benchmark classes (not committed). The Mac was NOT idle: other Gradle daemons and JVMs ran throughout (load average 13 to 4; total CPU 50% to 424% of one core, heaviest in rounds 1 to 4, quiet in rounds 5 to 8). Interleaving is the defence. p50 and p99 in microseconds (SampleTime), bulk in MiB/s.

| Benchmark | base, per round | new, per round | medians base / new, difference |
|---|---|---|---|
| round trip 64 B p50 | 41.92 42.43 43.71 42.43 44.35 43.71 43.46 44.22 | 43.97 44.86 41.66 41.92 44.03 44.03 43.84 44.99 | 43.58 / 44.00, +0.42 (+1.0%) |
| round trip 1 KiB p50 | 42.11 44.99 44.74 41.98 44.10 44.42 45.44 44.99 | 44.61 44.74 42.18 42.82 44.99 44.48 44.74 44.86 | 44.58 / 44.67, +0.10 (+0.2%) |
| beside a blocking handler p50 | 42.11 44.35 45.82 44.22 44.54 44.99 44.61 45.25 | 42.11 44.10 42.24 41.41 44.99 44.16 45.44 44.29 | 44.58 / 44.13, -0.45 (-1.0%) |
| round trip 64 B p99 | 89.09 97.79 60.86 96.51 58.57 58.24 73.86 58.43 | 141.82 73.47 88.58 93.70 60.09 58.11 58.72 71.55 | 67.36 / 72.51 |
| round trip 1 KiB p99 | 93.31 60.16 64.19 99.43 60.29 59.84 61.31 60.80 | 87.81 65.41 100.35 93.94 62.78 62.91 62.27 63.62 | 61.06 / 64.51 |
| beside a blocking handler p99 | 96.64 148.48 177.92 69.63 62.27 68.86 60.86 64.37 | 93.82 63.36 95.95 93.57 64.13 61.12 63.36 63.30 | 69.25 / 63.74 |
| bulk MiB/s | 1152.8 1355.7 1255.9 1145.3 1353.4 1330.9 1342.8 1349.8 | 885.3 1231.7 1146.6 1084.7 993.0 1357.2 1356.9 1354.1 | 1336.9 / 1189.1, -147.7 |

**Reading:** the p50 differences (+0.4, +0.1, -0.45 us) sit inside both sides' spread (about 3.5 us); the p99s are noise from the loaded rounds (both sides 58 to 100+ us, new better in one, worse in two). Bulk is the only column with a gap, and it is load noise, not a trend: base also dropped to 1145 to 1256 in loaded rounds, the new side's low rounds are 1 to 5 (loaded; round 5 at 993 ran on a quieter machine and is the one unexplained low), and in the quiet rounds 6 to 8 new reads 1357.2 1356.9 1354.1 against base 1330.9 1342.8 1349.8. The two ranges overlap, and the top of each (1355.7, 1357.2) is the same. No regression beyond spread; no gain either.

**Bulk, closed (10 interleaved rounds, quiet machine, `QuicBulkThroughput` only, order alternated per round, 1 fork, 5 warm-up + 10 measured, total CPU 62 to 120% of one core):** MiB/s, rounds 1 to 10.
- base: 1353.8 1375.7 1381.8 1357.7 1348.8 1383.2 1337.0 1329.5 1347.7 1341.5, median 1351.3, range 1329.5 to 1383.2.
- new: 1328.6 1368.8 1322.8 1343.4 1345.7 1363.9 1344.4 1355.7 1326.0 1354.8, median 1345.1, range 1322.8 to 1368.8.

The median difference is -6.2 MiB/s (-0.5%), inside both sides' spread (about 54 and 46 MiB/s). The 885 to 1250 rounds above were load noise from the 8-round run; none recurred.


## 2026-12-11: stream steer own-share fix A/B, 6 interleaved rounds (base `b2b5cac66` against `efd777041`)

**Question:** does counting the step reported as a loop window closes in the stream's own share (`StreamSteer`, hog rule) change the QUIC round trip? The change is two integer operations per step, on the first step after a window closes only.

**Method:** `benchmarks/jvm` JMH jars (`mainBenchmarkJar`) of base and new, run directly on the JDK 21 launcher, FFM backend, loopback, one fork, 5 warm-up and 10 measured 1 s iterations, 6 rounds run as new, base, base, new, ... alternating (12 runs). Another JMH instance held the machine's JMH lock (`-Djmh.ignoreLock=true`), and load average was 3 to 11 across rounds. p50 and p99 in microseconds (SampleTime).

| Benchmark | base, per round | new, per round | medians base / new |
|---|---|---|---|
| long-lived stream round trip 64 B p50 | 42.62 43.07 41.41 41.47 41.92 42.75 | 41.79 42.24 42.50 41.98 41.66 42.62 | 42.27 / 42.11 |
| stream per request p50 | 103.04 102.91 102.78 102.53 104.83 104.83 | 102.66 103.42 102.78 103.04 102.53 102.02 | 102.98 / 102.72 |
| long-lived 64 B p99 | 192 214 93 89 200 214 | 87 135 93 93 88 215 | 196 / 93 (load noise) |
| stream per request p99 | 312 178 172 167 427 425 | 367 181 168 175 167 166 | 245 / 172 (load noise) |

**Reading:** p50s are equal inside the spread (-0.16 and -0.26 us); p99s vary by load more than by side.


## 2026-12-11: native TCP, no `withTimeout` per call and an Apple write that ends at `nw_connection_send` (base `7d6911c7a`)

**Question:** the native profile (Kotlin/Native, release link) put `withinDeadline` at 120 of the 184 objects of a `tcpRoundTrip64` and 13.7% of its CPU samples (a timeout coroutine, `JobSupport.Finishing`, a `Worker` job and a wake of the Worker thread, four times a round trip), and the Apple write at 17.5 us of the 59 us. What do the three changes cost or save: (1) reads and writes that arm no per-call `withTimeout`, (2) an Apple write that completes when `nw_connection_send` took its copy, (3) `===` for enum entries on the QUIC loop's passes?

**What changed:**
1. Apple reads wait through `CompletableDeferred.awaitWithin`: nothing armed when the receive is already complete, else one wait object, one `DeadlineQueue` node on one process-wide timer thread (macOS and iOS; tvOS and watchOS keep a `delay` per wait, `:transport-loop` has no target for them) and the two handles the continuation and the deferred keep. A bound later than the one the timer thread sleeps for wakes nothing. Writes (Apple and Linux, common `PackingWriter.writeWithin`) try `writeNow` first: a link that takes the bytes at once answers with no suspension and no deadline armed; only a write that must wait runs under `withinDeadline`. Node and the JVM seat are unchanged (Node's `withTimeout` is `setTimeout`; the JVM seat has its own loop deadlines).
2. `EarlySendSink` completes a gather's writers when the platform has the copy. A send that fails later closes the writer: the next write fails with it and the next read throws it. Bound: 4 early sends of at most 64 KiB (256 KiB of copies); the next gather is late and waits for the platform's completion. `close()` returns at once and the sends in flight drain in the background: the socket is closed to callers, the writer takes nothing more, a final context follows the queued sends on plain TCP, and the connection is cancelled when every send is answered, when a bounded write policy's deadline passes (an unbounded policy: until sent or NW fails it), or when the connection fails. Cancelling an NW connection drops the sends it has not written to the socket (23 lost echoes in the full macOS suite before the drain existed).
3. `==` to `===` on ten enum comparisons in `Turn.serve`, `Endpoint.serve`, `Loop.passInside`.

**Method:** `benchmarks/native` (`scripts/native-bench`), release executables of base `7d6911c7a` and head, one process per benchmark per side per round, order alternating each round, 3 s warm-up and 5 x 1 s iterations. macOS: the laptop (Apple M-series, load 2 to 5 from other sessions, so the rounds are interleaved), 8 rounds. Linux: the x86-64 WSL2 box, pinned to cores 4 to 11, 8 rounds (objects/op from the second run, 6 rounds, of the final head). Objects/op from the harness' allocation counter (8 measured rounds of one run, then medians over rounds). JVM: `benchmarks/jvm` JMH jars of base and head, JDK 21 launcher, FFM backend, 5 warm-up and 10 measured 1 s iterations, one fork, 6 rounds alternating base/head on the Mac Studio (load 3 to 9 from other sessions).

| Benchmark (macOS, laptop) | base, per round | head, per round | medians base / head |
|---|---|---|---|
| tcpRoundTrip64 p50 us | 58.79 58.38 58.50 58.58 58.42 59.58 59.08 59.46 | 52.75 48.33 47.67 47.96 48.58 48.38 48.38 48.75 | 58.69 / 48.38 (-17.6%) |
| tcpRoundTrip64 p99 us (medians) | | | 71.9 / 61.5 (-14.5%) |
| tcpBurst16 msgs/s | 546289 550772 557818 555570 551447 514044 538951 535080 | 724209 720480 704108 706171 744941 744528 753890 701964 | 548.5k / 722.3k (+31.7%) |
| quicLongLived64 p50 us | 70.96 65.63 64.79 65.29 71.13 66.58 66.38 66.13 | 69.38 66.29 64.63 66.63 68.46 67.13 67.17 68.13 | 66.25 / 67.15 (+1.4%, inside the spread) |

A first 8-round run of the same pair, taken before the writes were routed through `writeWithin` (identical on the Apple path), read tcpRoundTrip64 p50 58.75 / 47.15 us, tcpBurst16 +31.9%, quicLongLived64 +0.2%. The final head, 2 more rounds: p50 58.2 58.4 / 51.7 47.1 us, burst 553k 555k / 738k 736k.

| Objects per op | base | head |
|---|---|---|
| macOS tcpRoundTrip64 | 184.0 | 69.0 |
| macOS tcpBurst16 (1024 messages) | 16725 | 15193 |
| Linux tcpRoundTrip64 | 190.7 | 120.1 |
| Linux tcpBurst16 (1024 messages) | 16790 | 16400 (inside the spread) |

Linux latency (WSL2, io_uring, 150 us a round trip): tcpRoundTrip64 p50 155.7 / 150.7 us (-3.2%, neutral), tcpBurst16 209.6k / 207.6k msgs/s (neutral); quicLongLived64 p50 183 / 203 us in one 8-round run and 198.5 / 184 us in another (WSL2 spread, 165 to 213 us), neutral. The Linux objects saved are the two writes' deadlines (its reads never used `withinDeadline`); no Linux profile was taken of where its 150 us goes.

| JVM JMH (JDK 21, FFM), p50 us per round | base | head | medians |
|---|---|---|---|
| TcpRoundTrip 64 B | 31.81 32.06 32.48 32.10 32.06 32.16 | 31.78 31.81 32.64 32.22 31.65 32.16 | 32.08 / 31.98 |
| QuicLongLivedStreamRoundTrip 64 B | 43.65 43.78 43.65 45.18 41.86 41.86 | 43.97 43.84 43.65 43.65 42.94 46.85 | 43.65 / 43.74 |

**Reading:** the round trip drops 10 us on macOS (-17.6%; the profile's what-if with the four deadlines removed was 46.6 us, with only the write change 51 us, so the two do overlap, as predicted); objects 184 to 69. The burst gains 31.7% because the write no longer waits for NW's completion hand-off. QUIC and the JVM are unchanged inside the spread. The Linux gain is allocation only (-37% objects per round trip); its latency did not move beyond the spread.

**Left as it was:** Node's reads and writes and the JVM NIO2 selector path keep `withinDeadline` (cheap there); a macOS write that must wait (a late gather or a link another write holds) and a Linux write that must wait still run under `withinDeadline`; the Linux reads use io_uring's own timeout.

## 2026-12-11: `ClientSocket.abort()` costs a read and a write nothing (base `f34c044f3`, head `4314b03f4`)

**Question:** `abort()` (a reset that drops what is unsent, ends a close's background drain and fails what is parked) is new on every TCP socket; the owner's bar is zero cost on the read and write paths.

**What changed:** nothing on a read or a write: `abort()` only works when called. JVM/Android queue one command (`Job.Abort`) for the seat's loop (`SO_LINGER` 0, then close), Apple force-cancels the connection alone (the graceful cancel `close` asks for first would end with a FIN) and pre-sets the send sink's failure so a send parked in NW fails as closed, Linux sets `SO_LINGER {1, 0}` and closes through the ring as `close` does, Node uses `resetAndDestroy`. The Apple close change of the same day (`close()` returns at once; the sends in flight drain in the background and the connection is cancelled when they are answered, when a bounded write policy's deadline passes, or when the connection fails) is in both heads.

**Method:** the same as the entry above, macOS on the laptop with its other load running (1-min load 2.7 to 4.5), 6 interleaved rounds, then JVM JMH on JDK 21 (FFM), 5 interleaved rounds, 5 warm-up and 10 measured iterations of 1 s.

| Benchmark | before, per round | after, per round | medians before / after |
|---|---|---|---|
| macOS tcpRoundTrip64 p50 us | 51.04 48.29 48.63 49.04 48.63 48.75 | 50.63 48.25 48.38 48.50 48.58 48.08 | 48.69 / 48.44 (-0.5%) |
| macOS tcpRoundTrip64 p99 us (medians) | | | 79.4 / 66.8 (inside the spread, 64 to 84) |
| macOS tcpBurst16 msgs/s | 575.8k 543.7k 638.0k 547.6k 700.0k 680.3k | 682.4k 624.4k 619.9k 660.2k 634.6k 629.6k | 606.9k / 632.1k (+4.2%, inside the spread) |
| JMH TcpRoundTrip 64 B p50 us | 31.81 32.29 40.45 31.87 31.74 | 30.11 32.03 41.09 31.74 31.74 | 31.87 / 31.74 |
| JMH QuicLongLivedStreamRoundTrip 64 B p50 us | 43.33 43.14 44.74 43.33 43.52 | 43.58 43.65 48.32 43.58 43.20 | 43.33 / 43.58 (+0.6%, inside the spread) |

**Reading:** inside the spread on every row, as designed (the third JMH round is a slow host round on both sides). Rejected: an `aborted` flag read by the read and write paths (a branch for a rare call), so the already-closed state each path checks is the only thing `abort()` flips.

## 2026-12-12: byte ranges through buffer's `write(source, offset, length)` / `set(...)`, no per-byte copies (base `66b3e6c1b`)

**Question:** the two `writeUnmoved` copies (Bytes, Http3FrameEncoder), `RangeWriter` and its three implementers, and the per-byte staging and copy loops (h2 DATA body and header blocks, h1 field values, TCP staging fallbacks, DER, address tokens) became buffer's `WriteBuffer.write(source, sourceOffset, length)` and `set(index, source, sourceOffset, length)`. Does the QUIC send path, which every stream write goes through, move?

**Method:** `benchmarks/jvm` JMH jars (`mainBenchmarkJar`) of base and new, run directly on the JDK 21 launcher, FFM backend, loopback, one fork, 3 warm-up and 5 measured 1 s iterations, `-prof gc`, 6 rounds alternating old/new and new/old (12 runs), plus 3 earlier rounds of the same pair. Mac Studio with load average 12 to 23 from other sessions: the numbers are noise-dominated, so the reading rests on the allocation counter and the spread, not on the medians. p50 in microseconds (SampleTime), bulk in MiB/s (mean).

| Benchmark | base, per round | new, per round | medians base / new |
|---|---|---|---|
| long-lived stream round trip 64 B p50 | 55.9 48.1 76.2 94.1 43.9 50.2 | 39.0 40.6 74.0 82.2 45.8 80.0 | 53.1 / 59.9 (min 43.9 / 39.0) |
| long-lived stream round trip 1024 B p50 | 43.5 87.4 86.7 85.2 58.4 48.8 | 40.8 41.0 105.2 103.9 61.7 74.5 | 71.8 / 68.1 |
| bulk MiB/s | 632 828 706 629 788 867 | 969 859 809 738 808 529 | 747 / 809 |
| B/op, 64 B round trip (min / median) | 818 / 824 | 810 / 828 | equal |
| B/op, bulk (min / median) | 11489 / 11690 | 11586 / 11837 | equal inside the spread |

**Reading:** every metric's two sides overlap across the spread; allocation per operation is unchanged (the 64 B round trip allocates 818 to 828 B on both sides). No regression is measurable and none is claimed to be an improvement. There is no HTTP/2 or HTTP/3 body benchmark in `benchmarks/jvm`; the `http3AllocationTest` and `jvmAllocationC1Test` gates cover the frame encoder and h2 DATA paths, unraised. The TCP staging fallbacks (Linux `LinuxClientSocket`, `IoUringGatherSink`, JVM `ByteBufferClientSocket.writeAny`) serve only buffers with neither an address nor an array, which no benchmark writes; they went from one `putByte` per byte to one `set`.
## 2026-12-12: qnet in its own native library (base `66b3e6c1b`, head = this commit)

**Question:** moving qnet (the poller and UDP calls) out of `libquiche_jni` into `libditchoom_qnet` changes what a process loads (FFM: one library, no longer the shim plus quiche; JNI: two libraries). Does the QUIC round trip move?

**What changed:** nothing on a call path: the same C, the same `static final` FFM handles and the same `native` methods, bound to a different file. FFM no longer loads the quiche JNI shim to reach qnet.

**Method:** `benchmarks/jvm` JMH jars of base and head, JDK 21, FFM, loopback, one fork, 5 x 1 s warm-up, 10 x 1 s measured, `QuicLongLivedStreamRoundTrip` size 64, 12 rounds alternating head/base. The laptop was loaded by other sessions (load 20 to 40), so the spread is wide.

| JMH QuicLongLivedStreamRoundTrip 64 B p50 us, rounds 1-12 | base | head | medians |
|---|---|---|---|
| | 156.9 81.0 120.4 229.4 262.7 172.8 52.9 69.0 80.9 48.7 52.1 224.8 | 122.9 63.9 145.7 433.7 247.3 139.3 108.3 101.8 84.1 73.7 45.2 98.2 | 100.7 / 105.0 (min 48.7 / 45.2), inside the spread |

**Reading:** neutral inside a spread of 45 to 433 us; no per-call change is possible by construction. Not measured: process start-up (a dlopen of a 54 KB library instead of a 95 KB one).
## 2026-12-12: one QUIC varint and one sockaddr layout (base `66b3e6c1b`, head `e23b5c8c4`)

**Question:** the QUIC varint (7 hand copies) and the C sockaddr byte layout (8 places, 4 encoders) each moved to one implementation (`QuicVarInt` in `:quic`, `SockAddrWire` in `:udp`). Both are on hot paths: the HTTP/3 frame head and capsule parse read varints per frame, and every datagram's address is read by `sockAddrFamily/Port/V4/V6` (FFM, cinterop) and written for sends (Linux `writeSockaddr`, pktinfo). The bar is no slower and no more objects per op.

**What changed:** the readers are `inline` over a byte-source lambda (`QuicVarInt.peek`, `SockAddrWire.port/v4/v6Hi/v6Lo/familyOf`), so a `MemorySegment`, a K/N `CPointer`, a buffer or a stream processor use the same code with no object per call; call sites pass lambda literals (a lambda held in a `val` would allocate). Writers take an inline `put`.

**Method:** JMH on JDK 21 (FFM), the CI profile (1 fork, 3 warm-up, 5 measured iterations of 1 s, `-prof gc`), 3 interleaved rounds base then head from the benchmark jar of each tree. The host was busy with other agents' work throughout (1-min load 17 to 22, against about 3 on a quiet run), so the QUIC round trips carry no signal: 64 B p50 ran 54 to 291 us on base alone (43 us quiet). They are recorded because the bar asks for them; the allocation column is the reliable one.

| Benchmark | base, per round | head, per round |
|---|---|---|
| JMH VarInt.encodeDecode ns/op (4 encodes + 4 decodes) | 10.26 9.71 9.63 | 8.35 7.61 9.40 |
| JMH VarInt.encodeDecode B/op | 0 0 0 | 0 0 0 |
| JMH QuicLongLivedStreamRoundTrip 64 B p50 us (loaded host) | 54.0 291.3 62.1 | 108.9 80.3 160.0 |
| JMH QuicLongLivedStreamRoundTrip 64 B B/op | 834 1020 837 | 840 849 925 |
| JMH QuicLongLivedStreamRoundTrip 1024 B B/op | 903 871 833 | 870 871 906 |
| JMH QuicBulkThroughput MiB/s (loaded host) | 901 693 609 | 870 804 521 |
| JMH QuicBulkThroughput B/op | 11558 12162 12052 | 11946 11763 12341 |

**Reading:** the varint micro is no slower (the head is lower or equal in every round) and allocates 0 B. Allocation per op of the QUIC benchmarks is inside its own round-to-round spread on both sides (64 B: 834 to 1020 base against 840 to 925 head). Latency and bulk throughput are not readable on this host; the A/B is to be repeated on a quiet host before it counts as a throughput claim. No HTTP/3 request JMH benchmark exists in the repo (`CodecBenchmarks` has QPACK and the varint only), so the frame-head parse is covered by the varint micro and the 2068-test http3 suite, not by a request A/B. Rejected: a value class for a validated varint (it would box through the generic `VariableLengthCodec<Long>` and every inline reader, and a `Long` in `0..2^62-1` with the `NEEDS_MORE` sentinel already says valid or not whole without an object).
## 2026-12-12: TCP server TLS (JVM/Android) against the client side and a JSSE server (base `a5d4bbe65`)

**Question:** what does terminating TLS on a `ServerSocket` cost next to the TLS client, and does the server hold more per idle connection than the client?

**What changed:** `TransportConfig.withServerTls` makes `SelectorServerSocket` hand over connections handshaken in server mode over the same `JvmTlsHandler` / `TlsRecords` / seat as a client. Nothing on the plaintext path; the client's TLS path gained one `side` parameter on `JvmTlsHandler`.

**Method:** `ServerTlsPerfTest` (`SOCKET_SERVER_TLS_PERF=1 ./gradlew :tcp:jvmTest --tests '*ServerTlsPerfTest'`), JDK 25 on the Mac Studio, one process, loopback, TLS 1.3, one run, the machine shared with other agents' work: spread unknown, so these are indications. A 2x2: this library's server or a blocking JSSE `SSLServerSocket` (thread per connection) as the echo, against this library's client or a blocking JSSE `SSLSocket`. Allocation is the sum of `getThreadAllocatedBytes` over every thread in the process (both ends and the handler), per 64 B echo.

| cell (server / client) | 64 B echo p50 / p99 us | alloc per echo (whole process) | handshakes/s sequential / 8 parallel | 128 MiB bulk echo |
|---|---|---|---|---|
| ours / ours | 137.3 / 306.0 | 11,932 B | 400 / 2,301 | 343 MiB/s |
| ours / JSSE | 75.9 / 158.2 | 8,651 B | 839 / 4,365 | 273 MiB/s |
| JSSE / ours | 49.0 / 118.0 | 5,559 B | 810 / 2,951 | 503 MiB/s |
| JSSE / JSSE | 81.1 / 193.7 | 5,413 B | 784 / 3,702 | 512 MiB/s |

**Reading:** with a JSSE client our server answers as fast as a JSSE server (76 vs 81 us p50, 839 vs 784 handshakes/s). Against our own client it does not: 137 us against 49 us, 400 against 810 handshakes/s, so the pair costs more than either end: the likely cause is both ends sharing the process's owned loops and `Dispatchers.IO`, not yet isolated. Bulk echo is 273 to 343 MiB/s against JSSE's 503 to 512; the test's handler copies each chunk (`readCopyOrNull`) before writing it back, which a scoped echo would not. The allocation per echo includes that handler, the client and the engines' own; ours is 3 to 6 KB above the blocking JSSE pair. The TLS read and write path itself is the client's (`TlsRecords`, gated by `TlsRecordsAllocationTest`), unchanged. Perf work is paused, so none of this was chased.

**Retained per idle connection** (`:tcp:retainedMemoryTest`, 1,000 to 10,000 connections, the same method as the client rows):

| case | heap B | direct B |
|---|---|---|
| tls-server-no-read | 8,895 | 65,536 |
| tls-client-idle | 8,077 | 65,536 |
| tcp-server-no-read | 2,995 | 0 |
| tls-server-parked-read | 9,928 | 131,072 |

The server holds what the client holds (the 64 KiB ciphertext buffer, and the 128 KiB with a read parked), plus about 0.8 KB of heap for the server engine's session state.

## TCP server TLS on Apple (macOS arm64), ours / ours

`:tcp:nativeAllocationGate` (release test binary, `AppleServerHandshakeGates`), loopback, `TlsConfig.Insecure` client, Network.framework on both ends:

| metric | value |
|---|---|
| connect + 1 B echo + close, 200 sequential, p50 / p99 | 1,475-1,587 us / 1,912-2,059 us (622-677 handshakes/s) |
| 1 B echo on one connection, 2,000 trips, p50 / p99 | 62 us / 151 us |
| process objects per handshake (client + server + NW callbacks) | 470 |

Against the JVM ours / ours row above (137.3 us echo p50, 400 handshakes/s sequential): the Apple echo round trip is 62 us against 137 us, and handshakes run 1.6 times as fast (Security's own TLS 1.3 and one dispatch queue hop per connection, no owned loops shared by both ends). The 1,475 us is a whole connection (TCP connect, handshake, echo, close), not the handshake alone. Not a gate; nothing pinned.


## 2026-12-12: ChunkedReads / ChunkedSends moved from the root module into `:io` (F3b), A/B against base `c609dabd3`

**Question:** do the engines cost anything now that they sit in another module (JVM: an open class with `SocketReads` / `SocketSends` subclasses; Kotlin/Native: a klib boundary the optimiser cannot see across, the lesson of the `SqePreparer` entry above)?

**Method:** base `c609dabd3` against the branch before the fix (`5123a0e65`), both with `-PbufferVersion=7.0.0-a7local-tf4`. JVM: the JMH jars of each side built on the Studio and run on the MacBook (arm64, 18 cores, Zulu 25.0.5) with `-f 1 -wi 5 -i 8 -r 1s -prof gc`, six interleaved rounds with the side order alternating each round, loopback; the machine was shared with other agents' benchmarks (1-minute load 5.2 at the start of a run, mean), one JMH at a time because JMH's lock was held by another job when the run began. Kotlin/Native: `knbench` release executables, `scripts/native-bench/ab.sh`, eight interleaved rounds, macOS arm64 on that MacBook and Linux x64 on the Linux box (`--cpuset 4-11`).

**JVM, before the fix (medians of six rounds, range in brackets):**

| benchmark | p50 us old | p50 us new | alloc B/op old | alloc B/op new |
|---|---|---|---|---|
| TcpRoundTrip 64 B | 32.4 (30.9-37.7) | 32.0 (30.9-35.7) | 2,933 | 2,949 |
| TcpGatheredRoundTrip 1 KiB | 30.8 (30.7-34.7) | 31.7 (30.7-38.1) | 2,381 | 2,397 |
| TcpGatheredRoundTrip 64 KiB | 58.9 (56.7-61.6) | 58.7 (56.8-68.2) | 3,596 | 3,600 |

Latency neutral (paired new/old p50 per round, median 0.98, 1.02, 1.00), but a steady +16 B a round trip on the two small sizes in every round (old 2,932-2,935, new 2,948-2,952).

**Cause:** the state-machine continuations of the waiting paths. `ChunkedReads$takeWaiting$1` and `ChunkedSends$sendWaiting$1` (and `frameWaiting$1`) each gained one spilled reference (`L$6` / `L$3`, the bytecode shows `aload_0` stored into `L$0`): an `override suspend fun` in an `open` class spills `this` into the continuation, where the same function in the old `final` class did not. 4 B of field is 16 B after object alignment. Fixed by making every override of the two classes `final` (`SocketReads` / `SocketSends` override only the hooks `failureOf`, `closed`, `counted`). The continuation field lists are then the same as base's, field for field.

**JVM, after the fix (old against the fixed branch, six interleaved rounds):**

| benchmark | p50 us old | p50 us fixed | alloc B/op old | alloc B/op fixed |
|---|---|---|---|---|
| TcpRoundTrip 64 B | 31.1 (30.9-35.4) | 31.2 (30.9-31.7) | 2,932 | 2,933 |
| TcpGatheredRoundTrip 1 KiB | 30.9 (30.7-31.0) | 30.8 (30.7-31.1) | 2,380 | 2,381 |
| TcpGatheredRoundTrip 64 KiB | 57.1 (56.5-57.4) | 56.8 (55.6-59.2) | 3,622 | 3,607 |

**Kotlin/Native (objects per operation, the key number; the branch before the fix, which changes nothing a klib sees):**

| benchmark | macOS old | macOS new | Linux old | Linux new |
|---|---|---|---|---|
| tcpRoundTrip64 | 69.031 | 69.031 | 100.2 | 100.3 |
| tcpGathered1024 | 73.031 | 73.031 | 112.3 | 112.2 |
| udpEcho64 | 70.157 | 70.157 | 102.4 | 102.4 |

Latency: macOS p50 tcpRoundTrip64 48.5 us old / 47.4 us new, tcpGathered1024 50.1 / 49.1, udpEcho64 48.4 / 47.3; Linux p50 175.8 / 166.8, 187.1 / 173.2, 160.7 / 149.7 (the Linux box ran other jobs, per-round spread 132-330 us, new is inside old's range everywhere). No boxing across the klib: `failureOf(Throwable)`, `counted(ReadBuffer)` and `ThrownFailures` take reference types and return a reference or `Unit`, so there is nothing to box.

**Rejected:** moving the `catch` clauses of the waiting path out of line into a helper (`threwWhileWaiting` / `threw`): the continuation fields did not change (the spill is `this`, not the exception), so it was reverted.
## 2026-12-12: JVM TLS record path lends its ciphertext buffers; where the "server costs 60 us more" went (base `543197e05`)

**Question:** the 2x2 above read 137 us (ours server / ours client) against 49 us (JSSE server / ours client) for a 64 B echo and 400 against 810 handshakes/s. Is the server's TLS slower than JSSE's for the same `SSLEngine` work, and where do copies and allocations go?

**Method:** `TlsServerBench` (tcp jvmTest `main`, `TlsServerBenchKt <server ours|jsse> <client ours|jsse> <rounds> [echo,full,resumed]`; one JVM per round; echo 64 B and 16 KiB on one connection, connect + handshake + 1 B echo + close with the client's sessions dropped (full) or kept (resumed); whole-process allocation and thread CPU per op). Base and head alternated, one process each, on the laptop (quiet: spread 3-10%), JDK 27, loopback, TLS 1.3. The Studio could not be used for latency: its load average was 70-160 from other agents and the same cell read 40 to 230 us p50 round to round.

**Findings:**
- The 137 us was the loaded host. Quiet, ours/ours is 62-70 us p50 (JSSE/JSSE 28-31, ours server with a JSSE client 53-66, JSSE server with our client 55-61): each of our ends costs about 25 us more than JSSE's, the two together 35-40, not 88.
- A handshake's server CPU is the same as JSSE's: JFR (1 ms) on the server threads, 987 samples ours against 718 for JSSE's thread per connection over the same run, the extra being once-per-server key parsing (`TlsServerContexts.of`, 34) and the echo handler; the delegated task is one task of 520-680 us wall (X25519 + ECDSA), one hop to `Dispatchers.IO` costs 8-15 us, a handshake flight's writes 25-45 us. Seeding with DRBG against SHA1PRNG or NativePRNG: no difference (5 interleaved runs each, task 618-722 us in all). Whole-process allocation per full handshake is 524 KB against JSSE/JSSE 579 KB (the JSSE server's 64 KiB echo chunk and its thread are counted from the thread's end), so the server allocates no more than JSSE's.
- On the echo path, 11-13% of the CPU of both ends was `SegmentFactories.initNativeMemory`: `TlsRecords.sendRecord` allocated (and zero-filled and freed) a 16.5 KiB native segment for every record, 64 B writes included.

**Changed:** `sendRecord` lends the ciphertext buffer from the pool the reads use (`takeRaw`/`giveBackRaw`, nothing held between writes, no retained-memory change); the handshake reads into one buffer (freed when it ends) instead of a new `packetBufferSize` buffer per read, left to the GC, and a handshake flight (a server's ServerHello through Finished) is sealed into one buffer and written once rather than a write per record; the tasks the engine has ready run in one `Dispatchers.IO` hop.

| ours server / ours client, laptop, base -> head (median, min-max, 6 interleaved rounds) | base | head |
|---|---|---|
| 64 B echo p50 us | 72 (69-74) | 70 (62-70) |
| 64 B echo CPU us | 76 (74-78) | 73 (67-76) |
| 64 B echo heap B / echo | 11,020 | 10,395 (-5.7%, clear) |
| 16 KiB echo heap B / echo | 22,423 | 21,361 (-4.7%, clear) |
| full handshake p50 us | 1,954 (1,900-2,068) | 1,925 (1,872-1,987) |
| handshake heap B | 559,318 | 555,806 (-0.6%) |

Ours server / JSSE client and JSSE server / ours client rows are inside the same spread (64 B echo p50 66 -> 66 and 61 -> 63; full handshake 2,036 -> 2,051 and 1,811 -> 1,921); the latency is not distinguishable from noise, the heap per echo is lower in all three (-4 to -5%). The native zero-fill and malloc per record, which `getThreadAllocatedBytes` does not count, is what JFR showed at 11-13% of CPU; a latency gain of that size was not resolved by 5-6 rounds on this laptop (spread 5-10%).

**Not found / rejected:** a server-only cost in the engine work (none: CPU equal to JSSE's); a different `SecureRandom` (no effect); batching the handshake flight's writes and the delegated tasks' hops (neutral on wall time; kept because it is fewer syscalls and packets). The remaining 25 us an end is the hop from the loop thread to a `Dispatchers.Default` coroutine and back for each read and write, not TLS; moving it needs the owned-loop read path to resume the reader inline and is a separate change. The connection's own 64 KiB `ciphertext` buffer (held while idle) is not borrowed here: it is the retained-memory gates' figure and lowering it is its own change.

**Gates:** `:tcp:jvmTest`, `:tcp:jvmAllocationC1Test` (the single writer's 256 B ceiling held only after the lent buffer replaced a second local that rode in the send's frame: 264 B), `:tcp:retainedMemoryTest` (no gate raised; a first version that lent the handshake's 64 KiB chunks read 163,840 B direct per parked server connection against the gate's 135,168, so the handshake buffers stay the connection's own and are freed).

## 2026-12-12: one UDP engine S1, markers, Counter and the fixed pools move from `quic-quiche` to `io-loop` (base `5d8ac6b75`)

**Question:** does moving `FixedPool`, `MemoryHold`, `LongObjectMap`, the primitive collections, `Counter` and the ownership markers to another module (internal to public `@InternalIoApi`) change what QUIC or TCP cost?

**Method:** `knbench` release executables of the base and the move commit (`scripts/native-bench/build.sh`, `ab.sh --host alien --cpuset 4-11`), Kotlin/Native linuxX64, 6 interleaved rounds (order flips each round), 5 iterations of 1 s after 3 s warm-up, one process per benchmark per side per round. The host was shared with other work (1-min load 0.5 to 12.8 over the runs). Bar: every new median inside the old min-max. The JVM bytecode change is a package rename and a visibility change, with no new call.

| benchmark | metric | old median (range) | new median (range) |
|---|---|---|---|
| quicBulk | MiB/s | 220.6 (187.8-229.5) | 219.7 (181.8-233.9) |
| quicLongLived64 | p50 us | 194.5 (176.6-288.4) | 196.8 (185.7-203.0) |
| quicLongLived1024 | p50 us | 190.7 (183.6-240.2) | 205.4 (189.3-287.1) |
| quicStreamPerRequest64 | p50 us | 299.0 (273.2-447.5) | 302.1 (291.7-430.4) |
| quicLongLived64 / 1024 / StreamPerRequest64 | objects/op | 30.09 / 31.36 / 200.7 | 29.79 / 31.44 / 200.6 |
| udpEcho64 | p50 us | 153.6 (139.3-287.9) | 155.6 (139.4-700.2) |
| tcpRoundTrip64 | p50 us | 155.0 (132.8-261.5) | 160.9 (153.5-292.0) |
| tcpGathered65536 | p50 us | 285.6 (266.0-378.6) | 282.6 (270.8-445.3) |

Every new median is inside the old range except two in the first run: `tcpGathered1024` p50 (171.5 against a range of 153.8-171.3) and p99 (414.1 against 295.1-407.6) fell just outside it, in two rounds where the host was loaded (the tool flags both). TCP does not touch the moved code, so it was re-run alone for 10 rounds: p50 177.1 (155.7-190.6) against 177.6 (157.8-190.8), p99 340.1 against 332.1, both inside. Allocation per op is unchanged on every benchmark. Not measured: handshakes per second (knbench has no handshake benchmark; S0's baseline is meant to add one).

**Tests:** `:quic-quiche:jvmTest` 2065 (was 2072: the 7 `MemoryHoldTests` and `PrimitiveCollectionsTests` cases now run in `:io-loop`), `jvmSimTest` 54, `coreAllocationTest` 62, 0 failed. `lincheckTest` has 2 reds (`DatagramQueueLincheckTest`, `DatagramSharedValueLincheckTest`, "execution has hung") that fail the same way on the base commit.


## 2026-12-12: one UDP engine S2, the datagram vocabulary and the transport/monitor inversion (base `543197e05`)

**Question:** does adding `PeerKey`, `DatagramRefusal`, `DatagramLink`, `NetworkBinding`, `UdpBatching` and `SocketAddressEncoding` (moved to `:udp`), and taking `network-monitor` off the transport's dependencies (trace values root owns, converters in the new `:transport-network`), change what QUIC, UDP or TCP cost? Nothing in a send or receive path calls the new types; the one moved piece, `encodeToNative`, is the same code.

**Method:** `knbench` release executables of the base and the head (`scripts/native-bench/build.sh`, `ab.sh --host alien --cpuset 4-11`), Kotlin/Native linuxX64, 6 interleaved rounds (order flips each round), 5 iterations of 1 s after 3 s warm-up, one process per benchmark per side per round; the box ran no other A/B. The handshake benchmark of `a6/udp-baseline-bench` needs a second host serving and was not run: no handshake code is touched, and long-lived round trips and stream-per-request stand in.

| benchmark | metric | old median (range) | new median (range) |
|---|---|---|---|
| quicBulk | MiB/s | 226.2 (120.6-235.6) | 223.3 (198.3-228.0) |
| quicLongLived64 | p50 us | 201.0 (188.7-332.3) | 217.8 (187.2-338.1) |
| quicLongLived1024 | p50 us | 234.8 (187.8-322.5) | 225.9 (192.1-333.4) |
| quicStreamPerRequest64 | p50 us | 298.5 (281.6-338.0) | 297.2 (289.2-402.9) |
| quicLongLived64 / 1024 / StreamPerRequest64 | objects/op | 29.94 / 31.41 / 200.8 | 29.97 / 31.37 / 201.0 |
| udpEcho64 | p50 us | 169.4 (131.8-290.0) | 167.7 (141.6-194.4) |
| udpEcho64 | objects/op | 102.4 | 102.4 |
| tcpRoundTrip64 | p50 us | 174.9 (158.7-226.4) | 194.2 (157.0-237.5) |
| tcpGathered65536 | p50 us | 284.3 (267.7-324.8) | 288.3 (270.5-309.4) |

Every new median is inside the old range, and every objects/op is within 1% except `quicBulk` and `tcpBurst16` (counts of thousands per op that vary by 20% within one side). **Result:** neutral, as expected; kept.

## 2026-12-12: UDP engine baseline (S0a) on the a6 head `543197e05`: wire and loopback, JVM and Kotlin/Native

**Question:** what do QUIC and plain UDP cost today, per platform, so each stage of the one-UDP-engine design (S1..S8) can be held to "every new median inside the old range"?

**Harness (bench-only commit, branch a6/udp-baseline-bench):** `benchmarks/native` (knbench) now also builds a JVM target (`:benchmark-native:jvmBenchDist`, same common code as the Kotlin/Native executable) and has `--serve` (a QUIC echo/sink server, a plain-UDP echo on port+1 and a TCP sink on port+2) and wire benchmarks `wire*` that run against a `--serve` process on another machine. `scripts/udp-baseline/run.py` drives interleaved rounds over ssh; `summary.py` makes the table. Reproduce: `scripts/udp-baseline/run.py --config <private rigs.json> --out <dir> --rounds 5`.

**Method:** 5 rounds, rows rotated every round, one fresh server per row per round, one client process per benchmark (fresh heap), 2 s warm-up then 5 iterations of 1 s (bulk 2 s). Each cell is the median over rounds of the iteration medians, with [min..max] over rounds. Allocation per op is counted on the QUIC RTT and plain-UDP benchmarks (JVM: bytes, exact, live threads; Kotlin/Native: objects, the allocator charges pages so bytes are not honest). Wire rows use IPv6 on the 2.5 GbE switch (the Linux box's Tailscale drops LAN IPv4, which was not changed); the Linux box is WSL2, client and server pinned to 8 of its 24 cores; the Thunderbolt rows go over the bridge between the two Macs (route checked). Rig load is in the last column (1-minute load, client / server at the start of each run; the Studio, the TB5 server, carried other agents' builds at load 10-40).

**Row names:** `lan-<client>-to-<server>` is over the switch, `tb5-...` over the Thunderbolt bridge, `loop-<impl>-<rig>` an in-process loopback pair. Clients/servers: `jvmmac` = JVM (FFM) on macOS, `nwmac` = Kotlin/Native macOS (Apple NW client path), `jvmlinux` = JVM FFM on the Linux box, `knlinux` = Kotlin/Native Linux (epoll). Benchmarks: `wireQuicBulk` 16 MiB streams (p50/p99 are per 16 MiB op); `wireQuicRtt64` 64 B echo on one stream; `wireQuicHandshake1/8` connect+close sequentially / 8 at once (units = handshakes); `wireQuicPeers256` 256 connections each with a stream, one op = all 256 round trips at once (p50/p99 are the whole op); `wireTcpBulk` 16 MiB over TCP; `wireUdpEcho64` one 64 B datagram at a time; `wireUdpWindow64` 32 in flight (packets a second both ways). Client CPU is the client process's CPU per unit; the server column is the server's CPU for its whole run divided by the client's timed units, an upper bound good only for comparing across stages.

| row | benchmark | rounds | units/s (unit) | p50 us | p99 us | client CPU us/unit | server CPU us/unit (its whole run: an upper bound, compare across stages only) | alloc/op | load (client / server) |
|---|---|---|---|---|---|---|---|---|---|
| lan-jvmlinux-to-jvmmac | wireQuicBulk | 5 | 63.3 [53.3..121.6] MiB/s | 255,782.4 [120,747.7..292,216.0] | 350,488.9 [164,338.4..378,870.7] | 2,065.97 [1,852.13..2,246.62] | 17,784.09 [8,932.93..20,902.78] | - | 1.12/5.67 .. 2.07/4.79 |
| lan-jvmlinux-to-jvmmac | wireQuicHandshake1 | 5 | 46.1 [42.7..46.9] handshakes/s | 21,369.9 [21,233.3..21,658.5] | 24,455.9 [24,312.3..43,004.0] | 7,106.38 [6,890.76..7,847.53] | 8,127.66 [6,610.17..10,096.62] | - | 1.37/5.05 .. 2.16/4.37 |
| lan-jvmlinux-to-jvmmac | wireQuicHandshake8 | 5 | 75.0 [73.3..77.6] handshakes/s | 106,386.8 [105,168.0..108,563.1] | 119,007.3 [109,482.9..138,662.7] | 5,142.05 [4,875.00..5,305.56] | 4,325.00 [4,289.77..6,277.78] | - | 1.31/5.16 .. 1.98/4.01 |
| lan-jvmlinux-to-jvmmac | wireQuicPeers256 | 5 | 10,272.8 [9,967.6..10,454.7] rtts/s | 24,333.7 [23,914.9..24,924.2] | 37,100.6 [31,458.4..40,139.1] | 100.02 [99.36..106.81] | 138.51 [135.20..144.63] | - | 1.11/4.60 .. 1.99/4.01 |
| lan-jvmlinux-to-jvmmac | wireQuicRtt64 | 5 | 3,407.9 [3,156.0..4,330.7] ops/s | 271.5 [215.1..319.1] | 491.8 [405.1..547.7] | 71.39 [61.82..81.68] | 200.17 [127.06..233.06] | 441 B | 1.02/6.01 .. 2.04/4.53 |
| lan-jvmlinux-to-jvmmac | wireTcpBulk | 5 | 273.0 [272.2..274.0] MiB/s | 58,584.1 [58,372.9..58,746.4] | 58,977.6 [58,794.8..59,192.4] | 395.83 [340.28..423.61] | 1,819.44 [1,770.83..1,875.00] | - | 1.32/2.17 .. 1.68/2.72 |
| lan-jvmlinux-to-jvmmac | wireUdpEcho64 | 5 | 3,313.6 [2,836.5..3,909.2] ops/s | 299.3 [242.6..341.3] | 467.4 [435.5..604.6] | 97.61 [75.77..119.51] | 179.60 [139.96..242.52] | 1,824 B | 1.09/4.95 .. 2.59/4.07 |
| lan-jvmlinux-to-jvmmac | wireUdpWindow64 | 5 | 19,909.9 [16,054.7..20,033.7] pkts/s | 1,591.6 [1,549.5..1,907.4] | 2,640.7 [2,201.1..2,981.7] | 45.05 [40.45..58.26] | 40.74 [32.45..57.46] | 35,107 B | 1.07/4.53 .. 2.46/3.98 |
| lan-jvmmac-to-jvmlinux | wireQuicBulk | 5 | 264.3 [255.1..266.0] MiB/s | 60,376.5 [60,060.0..62,195.1] | 63,429.9 [61,209.6..67,269.9] | 2,254.78 [2,131.04..2,401.47] | 3,698.22 [3,676.47..4,629.63] | - | 2.07/0.74 .. 5.17/1.69 |
| lan-jvmmac-to-jvmlinux | wireQuicHandshake1 | 5 | 641.4 [612.0..740.1] handshakes/s | 1,498.2 [1,296.0..1,576.5] | 2,570.8 [2,337.4..2,659.6] | 1,357.41 [1,142.26..1,472.36] | 1,573.32 [1,435.54..1,595.41] | - | 2.94/0.56 .. 5.52/1.61 |
| lan-jvmmac-to-jvmlinux | wireQuicHandshake8 | 5 | 1,530.9 [1,502.6..1,573.2] handshakes/s | 5,068.7 [4,970.3..5,286.5] | 6,761.8 [6,471.9..7,781.1] | 783.85 [743.38..843.35] | 931.84 [919.12..1,033.06] | - | 3.19/0.70 .. 5.88/1.51 |
| lan-jvmmac-to-jvmlinux | wireQuicPeers256 | 5 | 68,768.4 [64,361.2..78,444.1] rtts/s | 3,191.5 [3,067.6..3,868.5] | 5,239.9 [4,639.8..29,419.3] | 48.68 [44.12..54.07] | 34.81 [33.78..38.42] | - | 3.01/0.64 .. 7.74/1.43 |
| lan-jvmmac-to-jvmlinux | wireQuicRtt64 | 5 | 4,118.5 [2,724.6..4,230.9] ops/s | 235.7 [226.0..359.9] | 418.7 [367.2..577.8] | 49.23 [40.29..86.98] | 149.39 [92.67..221.27] | 417 B | 2.74/0.72 .. 4.61/1.81 |
| lan-jvmmac-to-jvmlinux | wireTcpBulk | 5 | 274.3 [268.3..274.5] MiB/s | 58,321.7 [58,274.4..59,435.2] | 58,470.5 [58,426.1..61,714.5] | 816.23 [365.14..907.79] | 2,906.98 [2,205.88..3,472.22] | - | 2.11/1.73 .. 2.14/2.10 |
| lan-jvmmac-to-jvmlinux | wireUdpEcho64 | 5 | 3,370.4 [2,690.0..3,862.4] ops/s | 290.6 [249.0..348.8] | 507.6 [416.7..705.6] | 66.21 [58.08..109.98] | 293.82 [212.13..304.27] | 1,824 B | 3.57/1.10 .. 8.95/1.48 |
| lan-jvmmac-to-jvmlinux | wireUdpWindow64 | 5 | 20,999.0 [19,050.3..21,810.2] pkts/s | 1,493.8 [1,409.6..1,620.3] | 2,362.1 [1,837.9..2,749.8] | 19.98 [16.95..24.85] | 37.16 [33.25..54.55] | 35,688 B | 3.74/1.00 .. 8.22/1.15 |
| lan-jvmmac-to-knlinux | wireQuicBulk | 5 | 245.6 [235.0..254.5] MiB/s | 62,769.3 [60,007.8..66,788.2] | 86,321.4 [67,699.2..249,683.8] | 2,316.06 [2,109.77..2,566.47] | 3,515.62 [3,424.66..4,351.27] | - | 3.00/1.16 .. 5.19/1.63 |
| lan-jvmmac-to-knlinux | wireQuicHandshake1 | 5 | 615.1 [522.8..703.9] handshakes/s | 1,471.4 [1,391.7..1,790.8] | 3,062.2 [2,378.3..4,828.1] | 1,584.71 [1,203.52..1,896.91] | 1,133.14 [936.33..1,495.33] | - | 3.23/1.06 .. 4.39/1.40 |
| lan-jvmmac-to-knlinux | wireQuicHandshake8 | 5 | 1,460.1 [1,077.3..1,506.5] handshakes/s | 5,406.1 [5,130.8..7,074.2] | 7,533.6 [6,926.1..11,969.7] | 832.13 [757.89..901.43] | 935.83 [809.06..1,304.02] | - | 3.60/0.98 .. 4.28/1.67 |
| lan-jvmmac-to-knlinux | wireQuicPeers256 | 5 | 53,406.2 [42,373.7..59,119.0] rtts/s | 4,393.3 [3,674.2..5,871.5] | 10,682.7 [5,909.7..30,807.1] | 49.91 [46.18..54.71] | 47.95 [42.67..61.40] | - | 4.35/0.91 .. 4.69/2.74 |
| lan-jvmmac-to-knlinux | wireQuicRtt64 | 5 | 3,084.8 [2,729.3..3,808.5] ops/s | 313.4 [248.7..357.2] | 589.5 [360.4..625.1] | 55.75 [53.60..70.41] | 195.53 [105.12..285.49] | 417 B | 3.69/1.18 .. 5.16/1.48 |
| lan-jvmmac-to-knlinux | wireTcpBulk | 5 | 274.7 [268.4..275.1] MiB/s | 58,142.2 [58,111.3..59,647.5] | 58,855.1 [58,252.0..60,769.3] | 482.96 [450.32..991.62] | 2,777.78 [1,470.59..2,873.56] | - | 1.93/1.60 .. 2.85/1.72 |
| lan-jvmmac-to-knlinux | wireUdpEcho64 | 5 | 3,856.3 [3,188.9..4,234.5] ops/s | 247.4 [226.4..300.4] | 413.4 [348.6..609.5] | 64.43 [57.54..70.64] | 104.07 [94.37..261.45] | 1,824 B | 4.73/1.00 .. 5.19/2.39 |
| lan-jvmmac-to-knlinux | wireUdpWindow64 | 5 | 41,372.5 [38,236.6..61,247.2] pkts/s | 749.0 [508.7..810.2] | 1,207.6 [757.8..1,543.9] | 20.23 [12.78..22.14] | 10.19 [8.97..14.50] | 35,433 B | 6.07/1.14 .. 4.77/2.26 |
| lan-knlinux-to-jvmmac | wireQuicBulk | 5 | 70.7 [51.7..166.1] MiB/s | 224,293.8 [86,754.4..334,805.6] | 262,073.0 [162,083.1..363,512.6] | 1,835.49 [1,684.38..1,949.29] | 15,892.86 [9,102.94..20,608.55] | - | 1.21/6.07 .. 2.39/3.46 |
| lan-knlinux-to-jvmmac | wireQuicHandshake1 | 5 | 93.8 [74.5..94.7] handshakes/s | 10,621.9 [10,544.0..10,764.8] | 12,979.7 [12,456.1..147,180.2] | 1,211.29 [1,140.75..1,273.43] | 7,305.26 [5,557.89..7,728.24] | - | 1.30/4.71 .. 2.17/5.47 |
| lan-knlinux-to-jvmmac | wireQuicHandshake8 | 5 | 93.7 [93.3..94.6] handshakes/s | 85,431.3 [84,303.5..85,882.3] | 87,549.5 [86,996.4..93,219.2] | 1,209.25 [1,181.47..1,278.83] | 4,937.50 [3,679.25..5,166.67] | - | 1.41/4.22 .. 1.91/4.85 |
| lan-knlinux-to-jvmmac | wireQuicPeers256 | 5 | 7,907.1 [4,835.5..8,364.2] rtts/s | 29,911.1 [28,853.6..52,977.5] | 43,826.9 [41,345.6..60,751.2] | 148.14 [135.23..160.81] | 168.44 [141.28..259.81] | - | 1.42/3.73 .. 1.76/4.26 |
| lan-knlinux-to-jvmmac | wireQuicRtt64 | 5 | 2,948.2 [2,631.1..3,062.0] ops/s | 337.1 [314.5..376.0] | 534.7 [492.7..592.7] | 80.54 [78.94..106.59] | 252.60 [224.87..345.83] | 18 obj | 1.16/5.38 .. 2.21/3.62 |
| lan-knlinux-to-jvmmac | wireTcpBulk | 5 | 273.4 [273.2..273.7] MiB/s | 58,537.4 [58,411.2..58,595.4] | 58,795.6 [58,787.8..58,867.3] | 340.82 [303.47..379.57] | 1,826.39 [1,756.94..1,923.61] | - | 1.26/2.66 .. 2.39/4.44 |
| lan-knlinux-to-jvmmac | wireUdpEcho64 | 5 | 3,860.4 [3,182.1..4,111.4] ops/s | 252.0 [232.2..311.4] | 400.5 [344.8..451.5] | 48.35 [47.59..66.24] | 152.68 [137.20..243.12] | 86 obj | 1.58/3.77 .. 1.44/3.68 |
| lan-knlinux-to-jvmmac | wireUdpWindow64 | 5 | 20,169.3 [19,093.6..45,413.1] pkts/s | 1,573.3 [608.3..1,663.6] | 1,935.6 [1,177.0..2,116.5] | 25.25 [14.80..27.69] | 49.47 [27.60..59.94] | 2,123 obj | 1.49/3.26 .. 1.43/3.07 |
| lan-nwmac-to-jvmlinux | wireQuicBulk | 5 | 251.8 [233.5..264.5] MiB/s | 63,639.7 [59,954.7..67,961.6] | 68,430.3 [68,247.0..80,588.0] | 5,811.82 [4,784.66..6,129.46] | 4,192.07 [3,225.81..5,822.98] | - | 2.41/2.97 .. 7.34/1.27 |
| lan-nwmac-to-jvmlinux | wireQuicHandshake1 | 5 | 389.9 [246.0..531.6] handshakes/s | 2,320.3 [1,609.3..3,505.8] | 5,758.4 [5,268.1..10,223.8] | 2,508.50 [1,868.60..3,596.79] | 2,390.06 [2,080.08..4,901.96] | - | 2.79/2.22 .. 6.36/1.62 |
| lan-nwmac-to-jvmlinux | wireQuicHandshake8 | 5 | 811.0 [681.6..813.6] handshakes/s | 8,999.8 [8,876.3..11,532.1] | 21,593.0 [20,057.9..28,579.0] | 1,988.73 [1,912.07..2,245.47] | 1,230.31 [982.32..1,988.64] | - | 2.68/2.02 .. 5.77/1.52 |
| lan-nwmac-to-jvmlinux | wireQuicPeers256 | 5 | 54,325.6 [44,176.5..58,391.8] rtts/s | 4,423.6 [3,920.5..5,481.1] | 31,215.0 [7,365.1..33,140.4] | 61.16 [59.38..74.54] | 43.24 [32.73..54.13] | - | 2.54/1.94 .. 5.35/1.64 |
| lan-nwmac-to-jvmlinux | wireQuicRtt64 | 5 | 3,389.8 [3,063.8..3,678.4] ops/s | 281.9 [258.8..306.5] | 484.8 [412.9..635.0] | 140.83 [109.34..163.66] | 115.98 [53.78..131.01] | 28 obj | 2.82/2.67 .. 7.34/1.62 |
| lan-nwmac-to-jvmlinux | wireTcpBulk | 5 | 274.6 [274.4..274.7] MiB/s | 58,257.7 [58,234.3..58,280.5] | 58,345.7 [58,287.8..58,613.8] | 1,183.88 [1,155.90..1,316.59] | 3,472.22 [2,777.78..3,472.22] | - | 2.01/1.61 .. 2.28/1.92 |
| lan-nwmac-to-jvmlinux | wireUdpEcho64 | 5 | 3,257.3 [2,697.2..3,733.6] ops/s | 302.2 [254.0..356.0] | 516.6 [440.9..628.2] | 99.11 [67.49..143.29] | 300.84 [214.92..435.82] | 54 obj | 3.50/1.64 .. 5.72/1.86 |
| lan-nwmac-to-jvmlinux | wireUdpWindow64 | 5 | 21,167.1 [14,582.9..24,662.1] pkts/s | 1,474.2 [1,155.8..2,148.4] | 2,219.5 [2,133.5..4,494.4] | 47.21 [42.43..55.75] | 56.04 [41.76..82.89] | 1,705 obj | 3.09/1.28 .. 5.13/1.74 |
| loop-jvm-linuxwsl | quicBulk | 5 | 225.0 [198.9..236.1] MiB/s | 70,897.7 [67,351.1..80,253.8] | 74,427.8 [71,233.6..88,296.4] | 4,451.01 [4,150.00..5,700.76] | - | - | 8.62/8.62 .. 8.22/8.22 |
| loop-jvm-linuxwsl | quicLongLived64 | 5 | 5,285.7 [2,897.7..5,893.5] ops/s | 178.1 [154.0..320.8] | 417.3 [336.4..703.0] | 99.64 [85.09..212.84] | - | - | 7.67/7.67 .. 8.84/8.84 |
| loop-jvm-linuxwsl | udpEcho64V6 | 5 | 6,748.3 [3,887.8..9,036.7] ops/s | 145.1 [114.1..237.4] | 308.0 [290.8..655.6] | 178.24 [151.95..246.79] | - | 2,647 B | 7.18/7.18 .. 9.18/9.18 |
| loop-jvm-linuxvps | quicBulk | 5 | 447.4 [429.0..535.2] MiB/s | 34,837.0 [28,149.1..37,582.5] | 46,133.7 [43,902.2..53,855.9] | 4,677.01 [4,125.74..5,009.19] | - | - | 0.13/0.13 .. 0.06/0.06 |
| loop-jvm-linuxvps | quicLongLived64 | 5 | 8,469.0 [4,061.9..8,786.5] ops/s | 109.7 [106.5..227.4] | 240.4 [215.4..905.0] | 173.05 [166.71..324.35] | - | - | 0.44/0.44 .. 0.51/0.51 |
| loop-jvm-linuxvps | udpEcho64V6 | 5 | 11,091.5 [8,580.5..11,411.5] ops/s | 81.9 [81.1..92.4] | 189.2 [162.2..653.8] | 108.32 [106.43..130.09] | - | 2,688 B | 0.24/0.24 .. 1.94/1.94 |
| loop-jvm-maclaptop | quicBulk | 5 | 1,450.1 [1,218.5..1,536.4] MiB/s | 11,004.7 [10,482.2..13,205.0] | 12,480.9 [11,147.4..17,361.2] | 1,491.18 [1,369.91..1,632.63] | - | - | 6.70/6.70 .. 3.90/3.90 |
| loop-jvm-maclaptop | quicLongLived64 | 5 | 22,720.3 [19,088.6..25,244.1] ops/s | 43.2 [38.9..44.4] | 54.9 [51.4..127.1] | 50.44 [43.72..54.73] | - | - | 7.13/7.13 .. 4.23/4.23 |
| loop-jvm-maclaptop | udpEcho64V6 | 5 | 20,476.4 [16,267.9..25,450.7] ops/s | 46.7 [37.8..54.7] | 95.7 [50.9..140.2] | 58.88 [50.30..74.46] | - | 2,697 B | 7.54/7.54 .. 4.28/4.28 |
| loop-kn-linuxwsl | quicBulk | 5 | 222.0 [217.9..235.9] MiB/s | 69,826.9 [68,047.7..73,494.6] | 75,697.5 [70,247.0..84,344.9] | 5,723.28 [5,097.86..6,043.33] | - | - | 8.29/8.29 .. 9.18/9.18 |
| loop-kn-linuxwsl | quicLongLived64 | 5 | 3,824.6 [3,756.0..4,663.0] ops/s | 222.2 [201.7..248.6] | 518.1 [422.4..606.5] | 142.16 [112.04..179.17] | - | - | 8.47/8.47 .. 9.25/9.25 |
| loop-kn-linuxwsl | udpEcho64V6 | 5 | 11,943.8 [6,644.9..16,333.0] ops/s | 71.9 [51.7..133.7] | 218.3 [206.4..431.0] | 63.74 [42.51..97.01] | - | 112 obj | 8.99/8.99 .. 9.05/9.05 |
| loop-kn-linuxvps | quicBulk | 5 | 409.7 [342.0..476.2] MiB/s | 39,225.9 [32,990.5..45,768.2] | 49,090.5 [45,648.6..60,509.6] | 4,959.14 [4,467.44..5,290.51] | - | - | 0.39/0.39 .. 1.53/1.53 |
| loop-kn-linuxvps | quicLongLived64 | 5 | 5,976.6 [5,657.6..6,245.8] ops/s | 158.1 [150.9..168.5] | 280.5 [268.1..421.7] | 229.59 [212.80..237.91] | - | - | 0.68/0.68 .. 3.12/3.12 |
| loop-kn-linuxvps | udpEcho64V6 | 5 | 9,972.5 [9,130.2..10,072.8] ops/s | 95.3 [85.8..97.1] | 186.8 [172.1..687.9] | 104.43 [90.16..106.67] | - | 112 obj | 0.59/0.59 .. 2.71/2.71 |
| loop-kn-maclaptop | quicBulk | 5 | 1,216.6 [1,088.5..1,347.2] MiB/s | 12,992.8 [11,801.4..14,134.1] | 15,387.8 [12,873.3..19,629.1] | 2,615.88 [2,325.30..2,791.90] | - | - | 7.32/7.32 .. 4.46/4.46 |
| loop-kn-maclaptop | quicLongLived64 | 5 | 14,280.4 [13,272.0..14,895.4] ops/s | 69.0 [65.5..73.6] | 85.8 [82.8..109.2] | 108.68 [101.16..113.15] | - | - | 7.30/7.30 .. 4.42/4.42 |
| loop-kn-maclaptop | udpEcho64V6 | 5 | 20,413.6 [19,204.7..22,007.5] ops/s | 48.8 [45.4..50.5] | 57.6 [51.9..80.2] | 62.71 [55.74..69.49] | - | 80 obj | 6.72/6.72 .. 5.01/5.01 |
| tb5-jvmmac-to-jvmmac | wireQuicBulk | 5 | 901.5 [562.9..1,004.1] MiB/s | 17,642.3 [15,142.2..26,490.1] | 22,066.0 [20,727.8..54,837.8] | 780.92 [656.40..938.21] | 1,529.78 [1,381.63..2,273.07] | - | 3.23/68.61 .. 2.83/7.31 |
| tb5-jvmmac-to-jvmmac | wireQuicHandshake1 | 5 | 825.7 [619.1..866.8] handshakes/s | 1,161.5 [1,098.2..1,567.5] | 1,955.7 [1,775.7..2,759.2] | 1,191.62 [1,054.15..1,383.73] | 1,429.68 [1,334.48..2,102.48] | - | 2.72/59.84 .. 2.46/7.46 |
| tb5-jvmmac-to-jvmmac | wireQuicHandshake8 | 5 | 1,457.6 [1,134.5..1,563.5] handshakes/s | 5,453.7 [5,088.7..7,083.2] | 8,191.8 [6,600.9..9,677.2] | 863.24 [759.49..956.23] | 974.65 [838.53..1,365.91] | - | 2.61/57.97 .. 2.61/7.15 |
| tb5-jvmmac-to-jvmmac | wireQuicPeers256 | 5 | 12,395.1 [7,859.1..14,556.5] rtts/s | 20,041.0 [17,383.6..32,211.0] | 27,560.4 [21,675.2..37,256.0] | 65.53 [61.50..89.15] | 115.15 [99.63..174.43] | - | 2.56/56.61 .. 2.44/7.46 |
| tb5-jvmmac-to-jvmmac | wireQuicRtt64 | 5 | 7,207.7 [5,644.6..8,091.2] ops/s | 139.3 [118.4..155.2] | 209.2 [199.7..385.5] | 33.27 [30.44..39.69] | 107.46 [83.44..183.44] | 417 B | 3.03/63.34 .. 2.55/7.34 |
| tb5-jvmmac-to-jvmmac | wireTcpBulk | 5 | 6,646.9 [6,484.5..7,586.6] MiB/s | 2,335.1 [2,031.3..2,389.8] | 4,846.3 [4,430.6..4,903.9] | 107.31 [99.93..115.29] | 208.94 [190.83..226.20] | - | 3.34/7.85 .. 4.13/10.86 |
| tb5-jvmmac-to-jvmmac | wireUdpEcho64 | 5 | 7,844.8 [5,881.6..10,029.5] ops/s | 128.1 [93.9..160.9] | 172.8 [151.5..281.7] | 37.65 [32.87..38.61] | 88.43 [71.26..184.77] | 1,824 B | 2.78/53.45 .. 2.33/7.42 |
| tb5-jvmmac-to-jvmmac | wireUdpWindow64 | 5 | 47,193.3 [32,466.4..58,056.1] pkts/s | 637.7 [515.0..974.7] | 1,056.9 [807.8..1,310.4] | 21.56 [20.03..28.92] | 28.92 [23.54..40.12] | 47,972 B | 2.51/49.77 .. 2.12/7.29 |
| tb5-jvmmac-to-nwmac | wireQuicBulk | 5 | 842.4 [550.3..1,063.5] MiB/s | 18,749.5 [15,028.0..28,397.4] | 24,299.7 [16,756.8..39,386.9] | 746.91 [644.83..1,017.20] | 1,575.98 [1,171.76..2,098.47] | - | 3.74/31.83 .. 2.35/7.16 |
| tb5-jvmmac-to-nwmac | wireQuicHandshake1 | 5 | 748.8 [563.6..859.0] handshakes/s | 1,237.6 [1,058.8..1,484.6] | 2,023.2 [1,980.9..4,453.7] | 1,183.58 [1,083.49..1,461.43] | 1,373.03 [919.29..1,576.39] | - | 4.39/27.46 .. 3.02/8.25 |
| tb5-jvmmac-to-nwmac | wireQuicHandshake8 | 5 | 1,341.5 [1,211.4..1,546.6] handshakes/s | 5,732.8 [5,108.1..6,467.2] | 8,334.1 [6,785.0..9,264.6] | 821.50 [785.22..909.01] | 937.15 [821.43..1,095.58] | - | 4.60/28.07 .. 2.95/13.48 |
| tb5-jvmmac-to-nwmac | wireQuicPeers256 | 5 | 11,904.9 [8,920.2..14,246.4] rtts/s | 21,153.0 [17,821.2..28,717.3] | 26,359.5 [21,569.5..32,498.4] | 65.02 [62.60..82.64] | 116.69 [102.45..155.13] | - | 4.98/26.62 .. 3.03/22.01 |
| tb5-jvmmac-to-nwmac | wireQuicRtt64 | 5 | 8,057.2 [5,732.8..9,225.4] ops/s | 113.6 [105.3..153.6] | 232.3 [139.9..369.8] | 31.20 [28.37..33.81] | 113.86 [74.76..188.47] | 417 B | 4.58/30.32 .. 3.10/7.30 |
| tb5-jvmmac-to-nwmac | wireTcpBulk | 5 | 2,834.3 [2,516.5..3,050.8] MiB/s | 5,570.0 [5,192.3..6,369.3] | 6,961.2 [6,415.5..7,220.7] | 179.56 [172.59..204.69] | 725.00 [674.57..821.45] | - | 5.03/5.58 .. 2.26/12.33 |
| tb5-jvmmac-to-nwmac | wireUdpEcho64 | 5 | 8,920.7 [5,846.7..10,221.9] ops/s | 108.2 [92.5..162.3] | 170.3 [158.1..304.5] | 35.62 [31.39..45.40] | 79.90 [54.67..176.88] | 1,824 B | 6.22/25.23 .. 5.90/21.11 |
| tb5-jvmmac-to-nwmac | wireUdpWindow64 | 5 | 28,452.5 [18,462.8..32,429.6] pkts/s | 1,085.2 [918.8..1,688.7] | 1,881.5 [1,768.5..2,564.9] | 29.35 [28.06..33.96] | 47.89 [41.92..71.99] | 55,036 B | 7.37/31.12 .. 5.46/19.30 |
| tb5-nwmac-to-jvmmac | wireQuicBulk | 5 | 900.2 [420.0..1,059.7] MiB/s | 17,581.0 [14,516.3..37,270.4] | 27,220.7 [19,726.8..69,999.2] | 1,455.85 [1,206.05..2,636.86] | 1,580.00 [1,299.62..3,078.01] | - | 2.50/46.44 .. 2.02/7.74 |
| tb5-nwmac-to-jvmmac | wireQuicHandshake1 | 5 | 453.9 [388.4..556.8] handshakes/s | 1,899.3 [1,561.9..2,271.5] | 4,957.5 [3,991.8..5,664.0] | 2,326.58 [1,822.21..2,710.55] | 1,841.43 [1,762.70..2,774.92] | - | 2.34/43.21 .. 2.61/8.73 |
| tb5-nwmac-to-jvmmac | wireQuicHandshake8 | 5 | 758.0 [637.4..785.5] handshakes/s | 10,256.2 [9,761.8..12,322.5] | 15,777.1 [15,180.8..18,999.5] | 2,056.95 [2,012.66..2,772.77] | 1,170.59 [1,090.26..1,325.67] | - | 2.29/39.49 .. 2.56/8.75 |
| tb5-nwmac-to-jvmmac | wireQuicPeers256 | 5 | 17,175.0 [12,250.0..18,153.0] rtts/s | 14,662.1 [13,902.9..20,350.8] | 18,660.5 [16,960.4..27,595.9] | 124.00 [110.72..164.66] | 90.35 [83.30..117.68] | - | 4.73/8.23 .. 2.31/8.18 |
| tb5-nwmac-to-jvmmac | wireQuicRtt64 | 5 | 5,236.6 [2,453.8..7,852.5] ops/s | 171.2 [121.4..387.9] | 357.7 [218.9..679.5] | 95.73 [71.63..246.30] | 161.79 [74.65..360.11] | 28 obj | 2.49/45.96 .. 2.63/8.11 |
| tb5-nwmac-to-jvmmac | wireTcpBulk | 5 | 4,044.7 [3,804.6..4,994.4] MiB/s | 3,943.3 [3,160.3..4,147.8] | 4,466.1 [3,817.4..5,128.0] | 345.77 [275.77..355.13] | 303.90 [278.22..358.56] | - | 4.56/8.64 .. 3.94/11.67 |
| tb5-nwmac-to-jvmmac | wireUdpEcho64 | 5 | 9,383.1 [6,384.7..9,709.2] ops/s | 103.6 [99.1..147.3] | 163.9 [155.0..263.4] | 50.12 [44.86..51.90] | 80.53 [71.94..164.38] | 54 obj | 3.15/37.03 .. 2.61/8.01 |
| tb5-nwmac-to-jvmmac | wireUdpWindow64 | 5 | 22,862.7 [17,752.6..25,669.3] pkts/s | 1,401.5 [1,228.3..1,567.7] | 1,509.3 [1,453.5..3,358.6] | 53.82 [47.02..61.49] | 38.33 [32.45..44.53] | 1,705 obj | 3.69/34.13 .. 2.51/7.62 |

**Reading it:**
- The switch caps LAN bulk near 2.35 Gbit/s (~280 MiB/s): `lan-jvmmac-to-jvmlinux` QUIC bulk (264 MiB/s) is link-bound, so gate that row on CPU per MiB. The Thunderbolt rows are where the stack's own ceiling shows: QUIC bulk 840-900 MiB/s there, TCP bulk in its own rows.
- The Linux box as the CLIENT to a Mac server is slow on both JVM and Kotlin/Native (bulk 63-71 MiB/s against 245-264 the other way, sequential handshakes 46-94 against 615-641 a second) while its plain-UDP echo and 32-in-flight numbers match the others. Same on two implementations, so it is below the library (the WSL2 sender path or the Mac as receiver); not investigated. Treat those rows as a baseline of the path, not of the engine.
- TCP bulk fills the switch from every client (273-275 MiB/s), including the Linux box to a Mac, so the slow Linux-client QUIC rows are UDP/QUIC-path specific. On the Thunderbolt bridge TCP bulk runs 2.8-6.6 GiB/s against QUIC's 0.85-0.9 GiB/s: that gap is the stack's own ceiling to watch (the JVM client to the K/N server is the slowest TCP pair, 2.8 GiB/s).
- The K/N Linux server answers the 32-in-flight UDP window at 41 k packets/s against 21 k for the JVM server on the same box.
- Apple NW as the QUIC client takes a lot more CPU per unit than the JVM client on every cell (RTT 96-141 us/op against 31-49) and handshakes 1.6-2 times slower (390-454 against 641-826 a second).
- The 256-peer cell opened with a raised descriptor limit: with macOS's default 256 the library refuses the 256th peer (`DescriptorsExhausted(Process, Soft 256)`, an uncaught exception in the Kotlin/Native client), which is the designed behaviour but a trap for a benchmark; `run.py` raises the soft limit.

**Not in this baseline (and why):** the Raspberry Pi 5 rows (no linux-arm64 libquiche/qnet cross-build, and the harness has no linuxArm64 target yet), the Pixel and Realme (an instrumented harness is needed, not built), the iPhone (needs a signed wrapper; ios-probe is not wired to knbench), the Windows JVM (the Linux box's Windows side), the internet path to the VPS (its UDP and ICMP do not answer from home: a provider firewall, not changed), the Android emulator (not cheap). The VPS has loopback rows only (native Linux kernel, 3 cores, nice 10). Apple on an iPhone, Pi and phones are the next additions to the same harness.

## 2026-12-12: a finished QUIC stream retains nothing (base `543197e05`, JVM 25 on macOS, `a6/quic-finished-stream-memory`)

**Question:** the 12-11 retained-memory entry found +80 KB direct a connection after one finished stream (`StreamInbox.kt:57`, `StreamOutbox.kt:48` were the guesses). What holds it, and what does a finished stream cost after the fix?

**Root causes (found with an allocation-site trace of one connection with one stream, then the retained slope):**
- `IdleRead` kept one 64 KiB read buffer *per connection* for the connection's life ("the one read buffer a connection keeps"), taken by the first stream's read and given back at its end. Fix: the buffers are the process's, four slots (`IdleReadBank`), taken and parked with no allocation; a buffer past the four is freed. A connection built on a factory of its own (tests' counting factories) keeps its own single buffer as before, so a buffer never crosses factories.
- A stream's first copy chunk was 16 KiB. The network pool hands a connection's small buffers a larger idle buffer it holds (one connection's 2 KiB request got the finished stream's 16 KiB chunk), so each finished stream left (16 KiB - 2 KiB) = 14,336 B a connection. Fix: the first chunk is 2 KiB, each next 2x the one before, up to 16 KiB (`copyChunkAfter`, derived from the count of chunks queued, so `StreamOutbox` gets no field: a field cost +4 B/op on `ReceiverAllocationTests`' gate of 1,596).
- Not a holder (tried, no effect, reverted): clearing `SendChunks.slots` when the chunks go back to the pool.
- Many streams on one connection never accumulated: 1,000 -> 5,000 finished streams on one connection leave 6 - 18 B heap and 0 B direct a stream both before and after. The residue was per connection (the first stream), not per stream.

**Retained, `:quic-quiche:retainedMemoryTest`, slope 1,000 -> 10,000 connections, bytes per idle connection:**

| Case | direct before | direct after | heap before | heap after |
|---|---|---|---|---|
| client, one finished stream | 90,112 | 10,240 | 99,279 - 105,417 | 105,322 |
| client, no stream | 10,240 | 10,240 | 102,564 - 103,985 | 104,053 |
| server, one finished stream | 86,016 | 6,144 | 36,846 | 36,508 |
| server, no stream | 6,144 | 6,144 | 35,518 | 35,554 |
| 1 connection, finished streams (per stream, 1k -> 5k) | 0 | 0 | 6 - 9 | 6 - 18 |

A finished stream now costs what a connection with no stream costs. Gates tightened: client direct 94,208 -> 14,336, server direct 90,112 -> 10,240; new gates 128 B heap / 2,048 B direct a finished stream on one connection (`quicManyFinishedStreamsOnOneConnection`). No gate raised. What is left per connection is not stream state: the client's 64 KiB `FlightRing` (`ClientSocketOpen.kt:130`, 2,048 records) and the server's 256-record one, ~30 KiB of connection objects, 10 KiB / 6 KiB of loop-owned direct buffers. A lazily grown flight ring is the next ~64 KiB on a client.

**A/B, JMH on the JMH jar of each side (JDK 25, FFM backend, loopback, Mac loaded by other agents so interleaved), 10 rounds A B / B A alternating, `-f 1 -wi 3 -i 5`, medians (range):**

| Benchmark | base | head |
|---|---|---|
| QuicLongLivedStreamRoundTrip 64 B, p50 us | 45.6 (43.4 - 64.9) | 45.8 (43.9 - 111.9) |
| QuicStreamPerRequest, p50 us | 111.5 (105.1 - 164.1) | 107.5 (104.8 - 279.6) |
| QuicBulkThroughput, ops/s | 1,117 (461 - 1,293) | 1,151 (900 - 1,351) |

The medians are the same within the spread; the ranges' tails are the loaded machine, on both sides. Not measured: Android (ART), Kotlin/Native (macOS, Linux) retained memory (no native counter harness exists; the changed code is common and a K/N buffer is freed on the spot, so the same two holders apply, but the figure is not taken), the alien Linux A/B.
Tests changed with the design: `StreamOutboxEncodeContract` runs its outboxes with a 16 KiB first chunk and on an unpooled factory (a pool-lent larger chunk broke its offsets), `OpenLeakCounts`/`OpenLeakRig` count a 2 KiB chunk and allow a handed read of the same size.

## 2026-12-12: the idle read bank at 64 and 256 live connections (base `543197e05` vs head, JVM 25 FFM on the Mac Studio, `a6/quic-finished-stream-memory`)

**Question:** the entry above measured one connection. With four bank slots and many connections opening streams at once, does a read that finds the bank empty (a 64 KiB direct allocation, and a free when the bank is full again) cost anything?

**Harness:** `:benchmark-jvm:multiConnectionLoad` (one in-process server, M client connections each on an application thread; 2 s warm-up, 4 s measured), now printing heap bytes a request, direct pool MiB, and, on a measurement build only (a throwaway counter in `IdleRead.take`, not committed), the idle read buffers allocated a request. 5 rounds, base and head alternating, the machine shared with other agents (36 cores, load 7 - 10), so medians with ranges. `loadArgs="64,256 2 4 rt,spr"` (rt = 64-byte round trips on one long-lived stream, spr = a new stream per request).

**Four slots, the first design (stream per request, medians):**

| M | side | op/s | p50 us | p99 us | cpu cores | read buffers made a request | direct bytes a request |
|---|---|---|---|---|---|---|---|
| 64 | base | 23,545 | 2,694 | 4,346 | 3.19 | 0 | 0 |
| 64 | 4 slots | 25,928 | 2,311 | 4,237 | 3.25 | 1.344 | 88,093 |
| 256 | base | 22,508 | 11,695 | 17,290 | 3.48 | 0 | 0 |
| 256 | 4 slots | 21,815 | 12,074 | 16,660 | 3.60 | 1.699 | 111,364 |

Throughput, p50 and p99 are the same within the spread (5 rounds, ranges overlap), but the head allocated and freed 88 - 111 KB of direct memory a request (about 2.2 GB/s at 25,000 requests a second) where the base allocated none: a connection of the base kept its 64 KiB for its life, which is the retained memory this branch removes. A cost that latency does not show here is still one on a phone's battery and on a loaded box, so the bank was sized, not left.

**Sizes tried (stream per request; read buffers made a request, M = 64 / 256):**

| slots | M=64 | M=256 | verdict |
|---|---|---|---|
| 4 | 1.344 | 1.699 | rejected: 88 - 111 KB of direct allocation a request |
| 16 | 0.698 | 1.353 | rejected |
| 64 | 0.027 | 0.652 | rejected: still 43 KB a request at 256 connections |
| 256 | 0.000 | 0.009 | kept |

The round trip phase (one long-lived stream, a buffer never returned) allocated 0 at every size, as it does on the base. Latency and throughput at every size were within the spread of the base (RT 64: 39.5k - 44.7k op/s against 43.5k; SPR 256 p50 12.0 - 12.5 ms against 11.7 ms).
Not tried: a bank per loop (a read's buffer is taken on the caller's thread, not the loop's, so there is no loop to key it by); freeing buffers parked longer than a time (a timer for 16 MiB at most). A bank of 256 keeps at most 256 x 64 KiB = 16 MiB, and only after the process once had that many reads in flight at once (a buffer is parked only after a read held it), so what rests is never more than what was in use. `claim` starts at the slot of the latest park, so one buffer going round costs one look, not a scan of 256.

**Final head (256 slots, `claim` from the latest park), 5 rounds alternating with the base, `loadArgs="1,16,64,256 2 4 rt,spr"`, medians:**

| phase | M | base op/s | head op/s | base p50 / p99 us | head p50 / p99 us | read buffers made a request (head) |
|---|---|---|---|---|---|---|
| RT | 1 | 19,733 | 21,349 | 45 / 138 | 44 / 102 | 0 |
| RT | 16 | 36,189 | 35,492 | 442 / 892 | 448 / 874 | 0 |
| RT | 64 | 42,814 | 39,573 | 1,536 / 3,191 | 1,581 / 3,365 | 0 |
| RT | 256 | 43,076 | 42,054 | 5,722 / 9,337 | 5,896 / 9,547 | 0 |
| SPR | 1 | 8,926 | 8,758 | 106 / 227 | 105 / 242 | 0 |
| SPR | 16 | 19,112 | 19,289 | 848 / 1,173 | 841 / 1,178 | 0 |
| SPR | 64 | 22,338 | 22,186 | 2,846 / 4,302 | 2,866 / 4,254 | 0 |
| SPR | 256 | 23,665 | 23,842 | 11,103 / 15,762 | 10,792 / 15,996 | 0.012 |

Heap bytes a request are the base's (585 vs 585 - 590 RT, 6,090 vs 6,093 SPR). The one RT 64 median that differs by 7 % (42.8k vs 39.6k) has ranges of 35.0 - 45.5k and 35.8 - 44.1k: the machine. No gate changed.

**Tests this adds:** `IdleReadBankLincheckTest` (model checks take/park/free/drain from three threads: no buffer held twice, none lost, none freed twice, a too-small kept buffer freed and not reused; mutating `claim`'s swap to an unconditional exchange turns it red: "a buffer was not freed exactly once: [2]"), `IdleReadBankInterleavingTest` (thread A loads the kept buffer and stops before its swap, B takes it: A must get nothing; the same test run over a swap that does not compare hands the buffer to both, and a buffer parked again before A's swap is taken once), `IdleReadRetentionTests` (5,000 reads ended at once leave exactly the bank's slots live, in buffers counted, so it runs on every target).

**Kotlin/Native A/B, linuxX64 on alien (`ab.sh`, `--cpuset 4-11`, 6 interleaved rounds, one process per benchmark per side, base = `dbfcfee5b` the integration head, head = this branch with the 256-slot bank), medians (range):**

| benchmark | base | head | verdict |
|---|---|---|---|
| quicLongLived64 p50 / p99 us | 244.8 (200 - 308) / 472.5 (427 - 1,407) | 224.1 (201 - 275) / 448.5 (311 - 495) | neutral |
| quicLongLived1024 p50 / p99 us | 246.7 (190 - 287) / 495.7 | 231.0 (208 - 318) / 472.8 | neutral |
| quicStreamPerRequest64 p50 / p99 us | 318.9 (294 - 384) / 618.2 | 317.7 (237 - 425) / 569.2 | neutral |
| quicBulk MiB/s | 223.5 (215 - 233) | 227.1 (202 - 232) | neutral |
| objects/op (LL64, LL1024, SPR64) | 30.02, 31.43, 201.5 | 30.06, 31.40, 201.5 | same |

**Retained memory off the JVM:** no native allocator counter a test can read exists on Kotlin/Native (the platform libraries expose neither `mallinfo` nor `malloc_zone_statistics`) nor on ART, and a figure in RSS is not a count of buffers. What the change does there is common code, so `IdleReadRetentionTests` (5,000 reads ended at once leave exactly the bank's slots live; one buffer going round makes one) counts buffers the bank holds, and runs on macosArm64 and linuxX64 (K/N) and on the JVM. It passes on macosArm64 (local) and linuxX64 (alien, with the quic-quiche jvmTest, coreAllocationTest, lincheckTest, 43 min, all green on the commit before the format-only and docs commits), and on the Pixel 10a (Android 17, ART: the same four tests and the chunk schedule). An RSS slope over 1k - 5k idle connections on K/N or ART was not built: it would measure the allocator's page retention, which the finished-stream holders do not change (the JVM `retainedMemoryTest` slope is the figure).


## Linux client to a macOS server: two causes (2026-12-12)

The S0 baseline had a Linux (WSL2) client 4x slower than the same pair the other way round: bulk 63-71 against 245-264 MiB/s, sequential handshakes 46-94 against 615-641 a second. Two unrelated causes, neither a loss or timeout (client stats: lost 0, PTO 0).

- Handshakes: a WSL2 (mirrored networking) artefact. `bind()` of an ephemeral UDP port takes 10.8 ms there (1-2 us on native Linux: Hetzner, a Raspberry Pi 5), and a connect binds once (Kotlin/Native 10.7 ms a handshake) or twice (JVM 21 ms). Nothing in the library: a plain `socket.bind((addr, 0))` loop shows it, and a Linux client on the same LAN that is not WSL2 (Pi 5 JVM) handshakes at the same rate in both directions. A fixed port binds in 0.76 ms. Not fixable here; read WSL2 handshake rows as bind-bound.
- Bulk: ours. A receive pass read up to 512 datagrams before it sent, so a loop that read a burst as it arrived (a macOS loop, a 2.5 GbE Linux sender) sent one ACK per 224-304 datagrams, 2-5 ms after the burst: a cwnd-limited sender sat at 50 MiB/s. The Linux server acked every 20-100 us. `MAX_PER_PASS` is now 128 (two batches).

| row (5 interleaved rounds, median [min..max]) | 512 | 128 |
|---|---|---|
| Linux KN client -> Mac JVM server, wireQuicBulk MiB/s | 56 [44..63] | 183 [179..189] |
| Mac JVM client -> Linux JVM server, wireQuicBulk MiB/s | 263 [246..266] | 264 [251..268] |
| same, wireQuicRtt64 ops/s (to Mac server / to Linux server) | 3125 [2038..3592] / 3980 [3678..4735] | 2986 [1687..3299] / 4405 [4319..4693] |
| wireQuicPeers256 rtts/s (to Mac server / to Linux server) | 10848 [9903..12102] / 76169 | 9854 [9336..12060] / 81611 |
| loopback quicBulk MiB/s, Mac JVM | 1599 [1544..1610] | 1603 [1590..1625] |
| loopback quicBulk MiB/s, Linux JVM (WSL2) | 227 [224..237] | 227 [223..242] |

wireQuicHandshake8 to a Linux server was unstable in both variants while other jobs ran on the Linux box (1 to 1400 a second, either side of the change), so it is not compared.

## 2026-12-12: one UDP engine S3, libditchoom_qnet and its bindings move from `quic-quiche` to `:udp-natives` (base `bec3352f3`)

**Question:** does moving the qnet C sources and the JNI and FFM bindings to another module, binding the JNI natives with `RegisterNatives` in `JNI_OnLoad` (one entry at a time, instead of the JVM's short-name lookup at the first call) and checking the library at load (`qn_abi_version`, the FFM export lookup), change what QUIC or UDP cost? The check runs once per process; no send or receive path changed.

**Method:** base `bec3352f3` against the head (`-PbufferVersion=7.0.0-a7local-tf5`). Kotlin/Native: `knbench` release executables (`scripts/native-bench/build.sh`, `ab.sh --host alien --cpuset 4-11`), linuxX64, 6 interleaved rounds (order flips each round), 5 x 1 s after 3 s warm-up, one process per benchmark per side per round. The Linux box was heavily shared: its 1-minute load was 1.8 to 46.9 over the 48 runs (another job ran 40 busy loops the whole time), so absolute values are 3 to 4 times the quiet-box values of the entries above and the ranges are wide; the comparison is the interleaved pair. JVM: the JMH jars of each side built on the Studio, run on the MacBook (arm64, Zulu 25.0.5, FFM backend), `-f 1 -wi 5 -i 8 -r 1s -prof gc`, 6 interleaved rounds, loopback, 1-minute load 2.5 to 5.3.

| benchmark | metric | old median (range) | new median (range) |
|---|---|---|---|
| quicBulk (K/N linuxX64) | MiB/s | 151.3 (133.8-239.5) | 163.2 (136.9-194.7) |
| quicLongLived64 (K/N) | p50 us | 718 (336-828) | 770 (331-790) |
| quicLongLived1024 (K/N) | p50 us | 773 (415-840) | 762 (729-812) |
| udpEcho64 (K/N) | p50 us | 642 (207-759) | 710 (599-755) |
| quicLongLived64 / 1024 / udpEcho64 (K/N) | objects/op | 30.09 / 31.43 / 102.3 | 30.08 / 31.43 / 102.2 |
| QuicBulkThroughput (JMH, Mac JVM) | MiB/s | 1602 (1460-1624) | 1609 (1589-1617) |
| QuicLongLivedStreamRoundTrip 64 B (JMH) | p50 us / p99 us | 35.0 (34.9-40.8) / 47.3 | 36.1 (34.7-40.6) / 48.1 |
| QuicLongLivedStreamRoundTrip 1 KiB (JMH) | p50 us / p99 us | 36.7 (36.3-41.9) / 47.3 | 37.1 (36.1-38.7) / 48.3 |
| JMH allocation, bulk / 64 B / 1 KiB | B/op | 11171 / 794.0 / 803.0 | 11161 / 794.9 / 803.5 |

Every new median is inside the old range. The tool marks every row neutral. The K/N rows only show that nothing moved beyond the load noise: the K/N build compiles the same C into the QNet cinterop and never loads the JNI or FFM binding, so a change there could only come from the module boundary, and allocation per op is identical. The JNI and FFM loads are once per process; the JMH rows (the FFM path) agree with the K/N rows.

**Found by the gates, fixed in this change:** `JNI_OnLoad` asked `GetEnv` for `JNI_VERSION_1_8`, which Android refuses, so every Android load was `JNI_ERR` ("JNI_ERR returned from JNI_OnLoad", found by `androidAllocationGate` on a Pixel 10a); it now asks for and returns `JNI_VERSION_1_6`. On a Windows JVM (no qnet for the host) the load tests now assert the typed `NoQnetForHost` refusal, where they had needed a library.


## Stream steering ages an idle gap's load window (2026-12-12)

A loop closes a load window only when it wakes, so the first step after a pause read the busy or saturated window the parked loop never closed, and could move a well-behaved stream, or the whole connection's crowd, to the workers. `LoopLoad` now stores the time each window closed (written before the window, read after it), a reader that has its step's time (the pool's own `ended` reading, no new clock read) takes a window closed 20 ms or more ago as the idle window the gap spans, and a new stream reads the load as of the step that accepted it. Correctness fix; the A/B below is the cost check.

Linux x64 knbench (alien, `--cpuset 4-11`, 6 interleaved rounds, box load 7-30 from other jobs), old bec3352f3 vs new, median [min..max]:

| row | old | new | |
|---|---|---|---|
| quicLongLived64 p50 us | 280 [193..805] | 289 [203..436] | neutral |
| quicLongLived64 objects/op | 30.08 | 30.09 | same |
| quicStreamPerRequest64 p50 us | 330 [288..803] | 326 [255..741] | neutral |
| quicStreamPerRequest64 objects/op | 199.5 | 198.6 | same |
| quicBulk MiB/s | 168 [151..230] | 196 [147..228] | neutral (spread 50%) |

Mac JVM `:benchmark-jvm:multiConnectionLoad` (FFM, 64 and 256 connections, 7 interleaved rounds), aggregate, median [min..max]:

| row | old | new |
|---|---|---|
| RT 64 op/s | 40102 [33035..44134] | 37773 [24407..50172] |
| RT 256 op/s | 36935 [28879..43324] | 37504 [34912..44018] |
| SPR 64 op/s | 21330 [18210..24252] | 21715 [16930..27205] |
| SPR 256 op/s | 20393 [18272..24534] | 19985 [17812..24264] |
| BULK 64 MiB/s | 906 [751..999] | 1009 [864..1129] |
| BULK 256 MiB/s | 557 [483..657] | 549 [408..686] |

Every difference is inside the run-to-run spread; the first 5-round JVM pass (RT 64 -11%, SPR 64 -13% at 4 new rounds) closed to -5.8% and +1.8% with 7 rounds, so those were noise. Rejected: a sentinel time (`JUST_RAN`) for the loop's own thread (an impossible-state value; the loop thread has `windowAsClosed()` and `Steer.steppedInPass`); reading the loop's clock for a new stream's start (a new clock site, which `CoreWorkCountAllocationTests` pins), the accept step's own reading is passed instead, and a start with no reading takes the crowd's settled side and reads no window.

## 2026-12-14: HTTP/1 line scans resume; the conformance tables lose their n^2 term (base `85db9526f`, new `8287404e5`)

Perf: 4000 B chunk extension, byte at a time 1 593 423 -> 24 100 ns/msg (-98.5%, clear: ranges 1 267 982..3 368 428 vs 20 453..28 714; `ChunkedDecoder.sizeLine` searched the size line from its first byte on every arrival); head whole (11 fields, 380 B) 566 -> 592 ns (+4.8%, noise); head byte at a time 2 582 -> 2 604 ns (+0.9%, noise); 8000 B field line byte at a time 41 985 -> 42 200 ns (+0.5%, noise); chunked whole (16 x 256 B) 240 -> 234 ns (-2.1%, noise); chunked byte at a time 15 033 -> 15 927 ns (+5.9%, noise: ranges 12 492..18 384 vs 13 425..18 818); clear on the one row the change targets, within noise on the rest
Rig: Linux x86-64 box, JDK 25, parsers only (no network), `LineResumeBench` pinned to 6 cores, 12 rounds of one fresh JVM per side with 700 ms warm-up and 700 ms measured per row, old and new interleaved with the order flipped each round; box load 7 to 13 during the rounds (other work ran on it); base `85db9526f` plus the bench file, new `8287404e5`

What it found, and what it did not. The request, response and trailer scans (`HeadScanner`) already remembered how far they had searched: an 8 000-byte header line fed a byte at a time costs 5 ns a byte (42 us), the same old and new, and `LineResumeTest` (bytes the parser looked at, counted by `ExaminedBuffer`) holds all of them to twice the whole-offer count. The chunk-size line was the one scan that started over: 4 000 extension bytes fed one at a time made the decoder look at 505 531 bytes (n^2 / 2) against 2 021 whole; it now looks at each once.

The conformance tables' squared term was not that scan. The harness shows a machine every byte it left unread again with each arrival (rule 1) and charged it each time (`offeredBytes`), so a scanner that resumes was charged n^2 / 2 for a line fed a byte at a time all the same. `Metering.Examined` charges the bytes the machine looked at instead; the six h1 tables with a `squaredPermille` (450 to 720 per 1000 per byte^2) are now `base + 7/byte` with the smallest base each allows (11 to 39 units), measured over 44 214 runs at every split. A planted machine that starts every arrival over still fails an examined budget (`WorkBudgetTest`).

Not measured: Kotlin/Native and JS throughput (the change is one counter in common code; the tables hold on both), and the client and server machines end to end (they call these parsers).

## 2026-12-12: a flight ring grows from 2 KiB as it records (base `bec3352f3`)

An idle QUIC client connection held a 64 KiB `FlightRing` (2048 records x 32 B, a heap `LongArray`; the server's 256 records were 8 KiB), the largest per-connection holder left after the finished-stream work. The ring is `@Confined` to the connection's loop, so the fix needs no cross-thread publication.

| option | verdict |
|---|---|
| allocate on first record | rejected: a connection records its first datagram in the handshake, so every connection that ever connected already holds the whole ring; saves nothing for the idle ones that matter |
| a small head that doubles up to the capacity (64 records = 2 KiB, 4 addresses; before the first wrap, so the records stay in order and read back exactly as from a whole ring) | **taken** |
| one process-shared ring keyed by connection | rejected without building: it mixes connections' records in one buffer, so a failed connection's flight bundle loses its own history (the CI and field failure rule), and needs a cross-thread publication story the confined ring does not have |
| fewer bytes per record | rejected: the 32-byte record (nanos, packed kind/sub/addresses/length, two payload words) is what the trace lines read; fewer words drops fields the bundles show |

Retained heap per idle connection, slope 1000 -> 10000 (`:quic-quiche:retainedMemoryTest`, JDK 25, Mac, one run after; before from the finished-stream entry's runs):

| case | before | after |
|---|---|---|
| client idle (echoed, stream finished) | 99,279 - 105,417 B | 39,266 B |
| client, handshake only | 102,564 - 103,985 B | 37,336 B |
| server idle | 36,846 B | 29,170 B |
| server, handshake only | 35,518 B | 28,064 B |

Direct bytes are unchanged (the ring is heap). Gates lowered to the measured figure plus about 10%: client 126,000 -> 43,000, client no-stream 125,000 -> 41,000, server 44,000 -> 32,500, server no-stream 42,500 -> 31,000. What is left of the client's 39 KB: 13 KB of `long[]` (11 arrays; `OpTrail`'s 256 x 5 words = 10 KiB is now the largest, any-thread so it needs its own design), 2.5 KB `Object[]`, the rest small objects. A ring that was driven hard once keeps what it grew to (no shrink).

Hot path, knbench linuxX64 (WSL2 box, `--cpuset 4-11`, 6 interleaved rounds, A = `bec3352f3`, B = this change; each ring allocates 5 times in its life, 2 KiB to 64 KiB): objects/op quicLongLived64 30.0 vs 30.0, quicStreamPerRequest64 200.8 vs 200.7, quicBulk neutral (MiB/s 228.6 vs 224.0, range rule neutral); quicLongLived64 p50 229.8 vs 236.8 us and quicStreamPerRequest64 p50 382.7 vs 312.5 us, both neutral by the range rule (load 3.5 - 9.8 from other jobs). No allocation gate was raised.

## 2026-12-13: alpha06 head `14f121220` against v5.0.0-alpha05 (`c1ac56829`), JVM and Kotlin/Native linuxX64

**Question:** is the alpha06 line faster than alpha05 on the shipped paths?

**Method:** JVM: the JMH jars of each tree built on the Mac Studio (OLD with its own buffer 6.31.5, NEW with buffer 7.0.0-alpha03), JDK 25 FFM, loopback, `-f 1 -wi 3 -i 5 -r 1s -prof gc`, 6 interleaved rounds, side order alternating; alpha05's `TcpRoundTrip` ran `backend=loop` (the macOS default). Alpha05 has no `TcpGatheredRoundTrip`: the NEW source was ported to its API and dropped into the OLD tree uncommitted. Studio 1-minute load 4.0 to 6.2 in rounds 1-5, 8.6 and 12.9 in round 6 (other agents); the verdicts below use rounds 1-5, the six-round table is in the same files. Netty and Ktor benchmarks in the same runs (identical code on both sides) are the control: every row inside noise. Kotlin/Native: `knbench` release executables on linuxX64 (alien, `ab.sh --cpuset 4-11`, 6 interleaved rounds, 3 s warm-up, 5 x 1 s, load 0.9 to 7.4, mostly 1 to 2.5). OLD is the alpha05 tree linked against the PUBLISHED 5.0.0-alpha05 artifacts with a throwaway port of the harness to alpha05's API (TCP `read()` returning `ReadResult`, `connectQuic`/`serveQuic`); NEW is the head's own harness. Verdict by the range rule.

**JVM, JMH (p50 us unless noted; median [min..max]):**

| case | OLD | NEW | delta | verdict |
|---|---|---|---|---|
| TCP round trip 64 B | 32.1 [32.0..32.5] | 32.1 [32.0..66.9] | 0% | noise |
| TCP round trip 1 KiB | 32.2 [32.0..33.8] | 32.2 [32.1..67.8] | 0% | noise |
| TCP gathered 64 B + 1 KiB | 38.8 [38.5..39.1] | 32.1 [32.1..67.1] | -17% | improvement |
| TCP gathered 64 B + 64 KiB | 50.5 [50.4..50.6] | 66.0 [65.9..105.2] | +31% | regression |
| QUIC long-lived 64 B | 59.3 [58.8..59.6] | 43.9 [43.5..81.3] | -26% | improvement |
| QUIC long-lived 1 KiB | 61.3 [60.5..62.3] | 44.6 [44.3..88.6] | -27% | improvement |
| QUIC stream per request 64 B | 88.2 [87.4..90.4] | 105.6 [104.4..180.7] | +20% | regression |
| QUIC bulk 16 MiB (MiB/s) | 1361 [1334..1444] | 1303 [1282..1395] | -4.2% | regression (ranges barely disjoint) |

Allocation (gc.alloc.rate.norm, B/op): TCP 64 B 2918 to 2934 (+0.6%), TCP 1 KiB 2918 to 2966 (+1.7%, clear); gathered 1 KiB 5112 to 2382 (-53%), 64 KiB 5628 to 3613 (-36%); QUIC long-lived 1057 to 810 (-23%); stream per request 6740 to 6301 (-6.5%); bulk 21761 to 12416 (-43%). The NEW TCP rows show an occasional fork at about 67 us (bimodal; the Netty and Ktor controls show the same), which widens the max, not the median.

**Kotlin/Native linuxX64, knbench (median [min..max]):**

| bench | OLD | NEW | delta | verdict |
|---|---|---|---|---|
| tcpRoundTrip64 p50 us | 191.3 [177.1..194.0] | 157.9 [149.0..221.7] | -17.5% | improvement |
| tcpRoundTrip64 objects/op | 274.6 | 100.2 | -63.5% | improvement |
| tcpGathered1024 p50 us | 330.5 [306.1..394.6] | 163.0 [151.9..175.8] | -50.7% | improvement |
| tcpGathered65536 p50 us | 425.3 [418.1..434.6] | 275.5 [267.0..300.5] | -35.2% | improvement |
| tcpBurst16 msgs/s | 135.1k [103.3k..139.0k] | 213.8k [177.1k..229.1k] | +58% | improvement |
| udpEcho64 p50 us | 163.9 [149.5..170.2] | 140.4 [137.2..171.3] | -14.3% | improvement |
| quicLongLived64 p50 us | 191.7 [178.9..220.3] | 199.2 [188.2..207.4] | +4.0% | neutral |
| quicLongLived1024 p50 us | 203.0 [188.2..224.4] | 192.5 [181.6..213.3] | -5.2% | neutral |
| quicStreamPerRequest64 p50 us | 317.7 [292.7..376.9] | 287.6 [253.3..307.0] | -9.5% | improvement |
| quicBulk MiB/s | 232.9 [223.0..238.4] | 228.2 [224.9..234.1] | -2.0% | neutral |
| objects/op quicLongLived64 / 1024 / streamPerRequest / bulk | 33.1 / 34.6 / 248.3 / 28.9k | 30.1 / 31.5 / 199.5 / 19.4k | -9% / -9% / -20% / -33% | improvement |

**Memory and size:** retained per idle QUIC connection on NEW (`:quic-quiche:retainedMemoryTest`, slope 1,000 to 10,000): client idle heap 38,817 B + direct 10,240 B, server idle heap 28,716 B + direct 6,144 B, a finished stream 0 B; alpha05 has no such test (the 12-11 entry above measured 99-105 KB a client before the finished-stream fix). Stripped natives: macOS arm64 2,571,248 B (alpha05 jar) to 2,073,704 B (-19.4%); Linux x86-64 3,098,824 B to 2,717,560 B (-12.3%); Android arm64 alpha05 2,796,544 B, alpha06 not rebuilt (the quiche-size entry gives libquiche 2,240,280 B).

**Reading:** the native-Linux TCP and UDP paths are clearly faster (the gathered write as one operation, the owned io_uring ring, the read lease; see the S1/F2 entries above), QUIC round trips are faster on the JVM (-26%) and neutral on K/N, allocation per op falls on every QUIC row. Three JVM rows are slower and not explained by this run: stream per request (+20%, the same shape as the 12-08 entry, cause not found there either; K/N shows the opposite sign), the 64 KiB gathered write (+31%, no entry covers it) and QUIC bulk (-4%).

**Not measured:** the Thunderbolt 5 and Linux-to-Mac wire rows (no alpha05 wire harness exists; the wire benchmarks are written against the alpha06 API), macOS K/N, Android, TLS (no TLS benchmark in either tree), idle-connection memory for alpha05, the Android arm64 library of alpha06.

## 2026-12-13: a server takes a timed-out handshake's client again (base `50084dfdc`, new `01198fee7`)

**Change:** `Demux` / `Admission` / `EndedIds`: an ended connection records how it ended. If quiche timed it out before its handshake completed, the client's next Initial to its first id starts it again under the same server id. Nothing changes per datagram. The new branch runs only on an Initial for an id with no route, and when a connection is unrouted (one atomic store when a handshake completes, one read at unroute).

**Rig:** Kotlin/Native linuxX64 release `knbench` on the Linux box, pinned `--cpuset 4-11`, load (1 min) 0.3-2.8, 7 interleaved rounds (`scripts/native-bench/ab.sh`). JVM `knbench` (`jvmBenchDist`, JDK 25 FFM) on the Mac Studio, shared with other agents' work (load 8-21), 7 interleaved rounds. Handshake rows: `wireQuicHandshake1/8` against each side's own `--serve` on 127.0.0.1, a fresh server per side per round, order alternating. On Linux the server is pinned to 12-15 and the client to 4-11. median [min..max].

| row | rig | OLD | NEW | delta | verdict |
|---|---|---|---|---|---|
| quicLongLived64 p50 us | K/N linuxX64 | 253.1 [167.2..269.8] | 250.4 [206.5..285.1] | -1.1% | noise |
| quicLongLived64 objects/op | K/N linuxX64 | 29.91 | 29.95 | +0.1% | noise |
| quicStreamPerRequest64 p50 us | K/N linuxX64 | 333.9 [294.8..355.8] | 335.2 [303.0..399.0] | +0.4% | noise |
| quicStreamPerRequest64 objects/op | K/N linuxX64 | 200.0 | 200.1 | +0.0% | noise |
| wireQuicHandshake1 handshakes/s | K/N linuxX64 | 93.34 [92.51..93.44] | 93.26 [92.93..94.04] | -0.1% | noise (bind-bound, see below) |
| wireQuicHandshake8 handshakes/s | K/N linuxX64 | 92.76 [92.37..93.24] | 92.83 [92.59..93.34] | +0.1% | noise (bind-bound) |
| quicLongLived64 p50 us | JVM macOS | 66.12 [46.38..115.0] | 66.21 [44.62..101.8] | +0.1% | noise |
| quicStreamPerRequest64 p50 us | JVM macOS | 153.3 [115.5..209.4] | 129.9 [103.1..203.5] | -15.3% | noise (ranges overlap, shared machine) |
| wireQuicHandshake1 handshakes/s | JVM macOS | 655.1 [588.3..777.3] | 645.9 [561.4..710.4] | -1.4% | noise |
| wireQuicHandshake8 handshakes/s | JVM macOS | 1500 [1190..1573] | 1560 [1211..1603] | +4.0% | noise |

**Reading:** no change on any row, as expected for a change off the per-datagram path. On the Linux box each handshake costs the client's ephemeral bind (about 10.7 ms there, the known WSL2 bind cost), so its handshake rows cannot see the server. The JVM handshake rows on the Mac (about 1.5 ms a handshake) are the server-sensitive ones, and they are flat.

**Not measured:** JMH, which has no handshake or accept benchmark (`benchmarks/jvm` has none; the knbench JVM harness above is the nearest). Also macOS K/N, Android, and the re-admission path itself, which runs only after a handshake idles out.

## 2026-12-13: alpha05 -> alpha06 JVM regressions, first pass (not fixed; two explanations rejected)

**TCP gathered 64 B + 64 KiB (+24% p50 on a quiet rig, 46.0 [45.8..50.6] us old against 57.1 [55.7..65.3] us new; 1 KiB is better, 33.8 against 31.0).** Rejected: (1) "a short write resumes on the loop" (0 short writes measured, `Short.java` probe and the write tally); (2) "the echo's 64 KiB read chunk splits a 65 600 B gather into 65 536 + 64 and the client waits for the tail": the raw-JDK probe (blocking echo, 64 KiB and 128 KiB chunks, 5 000 round trips x 9) shows the serial path also takes about 2 server reads for 65 600 B, and gather is not slower than serial there; alpha05's default read chunk was also 64 KiB (`IoTuning.readBufferSize = 64 * 1024`), so no default changed. (3) "the gather itself" [CORRECTED 2026-12-13, see "adaptive read size" below: the gather is not the cause, but "the base transport" was the read chunk: a 65 600 B arrival is read as 65 536 B plus a 64 B tail, one more serial hop; serial pays it too, only less visibly]: the same new jar with `mode=serial` (header then body as two writes) against `mode=gather` on the Studio (6 rounds, load 9-20): 64 KiB p50 93.9 [65.2..120.6] serial against 85.9 [71.8..116.4] gather, 1 KiB 76.1 against 48.0, B/op 4 590 against 3 343 and 4 658 against 2 389. So the slowdown versus alpha05 is in the base transport for large messages, not in `writeGathered`. A 128 KiB read chunk on both ends improved the 64 KiB row about 20% (p50 67.8 -> 54.2 us, noise by the range rule) and 131 136 B by 44%, which says fewer read wakeups per message help, not that the default is wrong. JFR (profile settings, 15 s) shows almost no CPU samples in the loop: the op is waiting, a hop or wake, not copying.

**QUIC stream per request (+19.7% p50 at load 5: 88.2 [87.4..90.4] against 105.6 [104.4..180.7] us in the alpha05/06 head-to-head).** Re-measured on the Studio at load 13-20 with other agents' JMH runs in between: 209.9 [117.8..300.5] old against 209.2 [125.7..387.1] new, paired B/A 0.894, new worse in 3 of 9 rounds. The difference does not survive load: it needs a quiet rig, so a bisect needs one too.

Method note: the Studio's 1-minute load stayed 9-120 (other agents), which turned 7-9 round sweeps into 117-3956 us ranges; the 64 KiB sweeps above are therefore not proofs. Added to `TcpGatheredRoundTrip`: `readChunkKib` and `mode` parameters (defaults keep the old behaviour).

## 2026-12-13: adaptive read size (`AdaptiveReadSize`); the 64 KiB gathered row, and perf-log item (3) above, explained

**Cause of the 64 B header + 64 KiB body gathered round trip being 56 us against 41 us.** A 65 600 B arrival is read in 64 KiB chunks: 65 536 B, then a 64 B tail, which is one more hop (wake, read, hand-off) on both the echo's end and the client's. The 128 KiB chunk experiment above showed it; this change makes it the default behaviour without a larger idle footprint. Item (3) above ("the slowdown is in the base transport, not in `writeGathered`") was right that the gather is not the cause and wrong about where the cost was: it is the read tail.

**Policy** (`AdaptiveReadSize`, `src/commonMain`, a pure state machine of a size and a count; table-driven `AdaptiveReadSizeTest`): the room of the next read starts at the configured `IoTuning.readBufferSize` (64 KiB, the floor), doubles when a read fills it (ceiling 2x = 128 KiB), halves when four reads in a row are under half of it, never below the floor. Floor = configured, so a connection that never reads more than 64 KiB holds exactly what it did. Ceiling 128 KiB, measured below. Used by the JVM/Android seat (plain: `PlainChunks`; TLS keeps the configured room, see the TLS paragraph below), the Linux io_uring reads (`LinuxClientSocket`, `LinuxSocketWrapper`) and Apple's `nw_connection_receive` maximum length (a hard-coded 65536 before; now the room). Left out: Node (`net.Socket` data events are sized by libuv, there is no read size to choose); there is no NIO2 engine in this tree (the owned loop is the only JVM/Android TCP transport).

**Rejected.** (a) Netty's decay of two reads: an arrival in fragments (a 64 B header read, a 65 600 B body in two or three segments) has reads under half the room, the room fell back to the floor between messages and split every one: 65 600 B serial 56.6 us (no gain over before) against 45.8 us with four (laptop, 5 rounds); a decay of eight is the same as four (45.4) and lingers longer, so four. (b) A ceiling of 256 KiB: 262 144 B serial 81.0 against 85.5 (128 KiB), gather 85.8 against 87.3, nothing else moves (7 rounds); not taken, a bulk connection that grew holds twice the memory for 2-5% on a 256 KiB message (the owner picks; the constant is `ceiling = floor * 2`). (c) Shrinking below the configured size: on the JVM an idle connection holds no read buffer and the pool's floor is the configured size, so there is nothing to give back; on io_uring the idle footprint stays what it was by design.

**A/B, laptop (quiet, load 2-4), JMH `TcpGatheredRoundTrip` / `TcpRoundTrip` / `TcpBurst`, p50 us (throughput rows: ops/s), median of rounds [min..max], interleaved, rotated order.** Old = the integration head, new = this change with a decay of two (7 rounds), the decay-of-four jar is the shipped one (5 rounds, last two columns).

| row | old | new (decay 2, 128 KiB) | new, 256 KiB | old | shipped (decay 4) |
|---|---|---|---|---|---|
| 64 B + 16 KiB gather | 32.3 | 32.3 | 32.3 | | |
| 64 B + 16 KiB serial | 34.4 | 34.4 | 34.3 | | |
| 64 B + 64 KiB gather | 56.0 [55.2..56.8] | 41.0 [40.7..43.8] | 41.1 | 56.1 | 40.8 [40.7..41.4] |
| 64 B + 64 KiB serial | 46.2 | 45.1 | 44.9 | 46.2 | 44.8 |
| 64 B + 65 600 B gather | 55.8 | 41.2 | 41.0 | 56.1 | 41.2 |
| 64 B + 65 600 B serial | 56.9 | 56.8 (not helped) | 56.6 | 56.9 | 45.8 |
| 64 B + 256 KiB gather | 89.6 | 87.3 | 85.8 | 89.2 | 86.3 |
| 64 B + 256 KiB serial | 88.4 | 85.5 | 81.0 | 87.9 | 79.4 |
| TLS 64 B + 64 KiB gather | 119.6 [109.7..152.6] | 119.6 | 120.4 | 112.3 | 130.9 (noise, ranges overlap) |
| TLS 64 B + 64 KiB serial | 121.5 | 124.8 | 112.9 | 138.2 | 111.5 (noise) |
| TLS 64 B + 256 KiB gather / serial | 253.2 / 254.7 | 258.3 / 257.8 | 259.1 / 258.8 | | |
| TcpRoundTrip 64 B | 58.8 | 58.9 | 58.4 | 58.3 | 58.8 |
| TcpRoundTrip 1 KiB | 59.3 | 59.3 | 59.1 | | |
| TcpBurst 16 B msgs/s | 900 169 | 899 655 | 903 516 | | |
| TcpBurst 64 KiB msgs/s (bulk, one way) | | | | 127 069 | 127 932 |
| 1 MiB gathered round trip (bulk) | | | | 239.6 | 218.1 |

Gathered 64 KiB: 56.0 to 41.0 us (-27%), the owner's 42.0 with a 128 KiB chunk on both ends; 1 MiB round trip -9%; the small rows and TLS (noise of 109-152 us on the Mac's TLS path) do not move. The 4 MiB gathered row is not a benchmark: the client writes all of it before it reads and both ends block on a full socket buffer (30 s write timeout on the old jar, intermittently on the new).

**Native Linux (alien WSL2, knbench, `--cpuset 4-11`, 7 interleaved rounds, load 1-6):** tcpRoundTrip64 p50 155.8 old, 154.9 new (-0.5%); tcpGathered1024 153.2 / 153.0; tcpGathered65536 277.0 / 273.8 (-1.2%), objects/op 147.8 to 134.4 (-9.1%, improvement); tcpBurst16 +9.4% msgs/s, neutral by the run-to-run spread. Neutral on latency, as expected: the rig's loopback does not split a 64 KiB arrival.

**Retained memory per idle connection** (`:tcp:retainedMemoryTest`, slope 1000 to 10000 connections), old / new: tcp-client-idle heap 2 846 / 2 893 B, direct 0 / 0; tcp-server-no-read 3 026 / 3 076 B, direct 0 / 0; tcp-server-parked-read 3 719 / 3 775 B, direct 0 / 0; tls-client-idle heap 8 116 / 8 176 B, direct 65 536 / 65 536; tls-server-parked-read heap 9 944 / 9 997 B, direct 131 072 / 131 072; (the NMT and RSS columns move by tens of KiB run to run in both). An idle connection holds no more: the policy's state is two fields. The growth is transient, in the shared read pool, and only on a connection whose reads fill the room.

**TLS on the JVM, settled 12-13 (laptop, JDK 25, `TcpGatheredRoundTrip -p tls=true`, old jar against the adaptive jar, interleaved with the order rotated each round, 15 rounds x 5 x 1 s after 3 x 1 s warm-up; laptop load1 median 3.8, max 11.8 while it ran).** us/op, median [min..max] over the 15 rounds, old | adaptive for every TLS read:

| row | old | adaptive (every read) |
|---|---|---|
| 1 KiB gather | 36.9 [36.5..42.5] | 37.0 [36.6..49.2] |
| 16 KiB gather / serial | 55.2 / 55.3 | 55.3 / 55.4 |
| 64 KiB gather / serial | 420 [292..648] / 456 [292..601] | 425 [314..584] / 421 [340..474] |
| 65 600 B gather / serial | 389 [315..481] / 383 [300..613] | 394 [334..519] / 382 [276..526] |
| 256 KiB gather / serial | 527 [253..948] / 489 [251..797] | 647 [255..999] / 598 [258..1029] |

Up to 64 KiB (and 65 600 B) it is neutral: medians within 1% except 64 KiB serial, 7.7% better, inside the spread. The 256 KiB rows are bimodal (about 250 us or 500 us and up) and the adaptive jar was 22-23% slower on both modes, ranges overlapping. A second 15-round run with three sides (old | adaptive for every read | adaptive for plain reads only, TLS at the configured room): 256 KiB gather 464 [253..828] | 676 [256..1233] | 510 [252..936]; 256 KiB serial 503 [253..1042] | 542 [254..994] | 582 [268..1241]; 65 600 B gather 384 | 397 | 362; serial 417 | 378 | 378 (median load1 3.5, max 8.7). What it supports: TLS gains nothing from the larger room (SSLEngine unwraps one record, at most 16 KiB, per call, and the chunk is copied into the ciphertext buffer either way: the 65 600 B row, the one the policy exists for, is flat), and the one row that moved moved against it, on a noisy row. So TLS reads stay at the configured room (`SeatClientSocket.tlsChunks`); plain reads adapt. The fixed-room TLS side is within the spread of old on every row (the 256 KiB serial median, 582 against 503, is inside ranges of 268..1241 and 253..1042; this row cannot resolve 15%). Raw data: `rchunk/out/tls1`, `rchunk/out/tls2`.

**Allocation gates unchanged.** `ScopedIoAllocationTest` and its observed variant count what a read of a known message size allocates (zero); they build the link with fixed reads (`adaptiveReads = false`, an internal constructor parameter) because they assume one read per message; `aReadWhoseRoomGrowsAllocatesNothing` is the same gate with the room adapting (zero as well). `ReadChunkSizeTest` asserted every read's buffer is exactly the chunk; it now asserts the first is the chunk and none is anything but the chunk or twice it (its point, never SO_RCVBUF's 4 MiB, stands). `LinuxDirectTcpTests.aReaderCancelledAtItsYield...` sent 100 KiB in 1 KiB reads to force 64 reads between yields; with the room growing to 2 KiB it sends 256 KiB.

**Bind and the descriptor budget, main-thread safe (12-13, laptop JVM 25, `ServerSocket.bind(0)` + close, a temporary test, old tree against new, rounds interleaved).** The first bind of a process read the descriptor limit on the caller's thread, which loads the JDK's `management` library (BlockHound caught it in `:testsuite:mainThreadSafetyTest`); `DescriptorBudget.onServerBind` is now `suspend` and does that first read on the platform's blocking dispatcher, every later bind in place (one atomic load). First bind in a fresh JVM, old / new: 23.6 ms / 23.7 ms and 23.8 / 25.4 ms (the library load is the same cost, now off the caller). Steady state, median us per bind+close of 2 000 binds, five rounds per run, old: 274 680 1393 947 443 | 149 268 800 1059 417; new: 328 487 1189 979 482 | 218 474 831 917 456. The rounds drift from 150 to 1400 us in both trees (ephemeral ports and TIME_WAIT churn on a loaded laptop, load1 about 10), far more than the one atomic load; the run medians (old 680 / 417, new 487 / 474) overlap. A bind costs no more.

## 2026-12-14: every deadline and age reads the clock its config holds, not the machine's (a7/deadline-clock; base `82d8f63ef`)

Perf: bounded read that waits (`ReadDeadlineMeasure`, 30s) 42.8 -> 47.8 ns, unbounded 36.9 -> 26.0 ns (a bound is measured on `Clocks.monotonic`, an interface call, where it was `TimeSource.Monotonic.markNow()`; an unbounded read reads no clock at all), `TcpRoundTrip` 30s 64 B p50 33.6 -> 32.5 us, 1 KiB 33.5 -> 33.9 us; within noise (bounded +5 ns is two clock reads on the path that already waits, 0.015% of a 32 us round trip)
Rig: Mac Studio, JDK 25 (Zulu), JMH jars of each tree, loopback, `-f 1 -wi 3 -i 5 -r 1s -prof gc`, 6 interleaved rounds (order alternating), load 5 to 9 from other sessions; base `82d8f63ef`, new `a7/deadline-clock`

**What changed.** `ChunkedReads` and `InPlaceReads` measured what is left of a read's `Deadline.Within` with `TimeSource.Monotonic`, the machine's clock, while the wait itself (`withTimeout`, `delay`) follows the coroutine scheduler. Under `runTest` with `FakeNetwork` the two clocks differ: a read that wants four bytes and gets two at 6 s of a 10 s budget waited the whole 10 s again (the real clock had moved nothing), so a message at 12 s arrived. `InPlaceReads` also began measuring only after its first wait, so its first wait was free. Both now read `Clocks.monotonic` (from `TransportConfig.clocks`; `FakeNetwork` supplies the test scheduler's), `InPlaceReads` starts measuring before its first wait, and a read with no bound reads no clock. Connect deadlines, handshake budgets, ages, observer timings and certificate validity read the same `Clocks`; `CoreDefaultsCheck` rule T fails the build on any other direct time read in a production source.

**Allocation.** `ScopeShapeAllocationTest.aBoundedReadThatWaitsAllocatesNothingOnTheProcessClock` (new, 0 B per 1,000 bounded reads that wait) is the gate for the changed path; it is 0 B on the base tree too. The micro-benchmark's 88 B/op is the benchmark's own coroutine, identical on both sides; `TcpRoundTrip` 2,934 / 2,966 B/op old, 2,946 / 2,975 new (64 B / 1 KiB, one round, the same within +-30).

**Not measured.** Windows, Android, Linux native and Kotlin/Native reads (the change is common code and the same two clock reads); the QUIC read path (`InPlaceReads` gets the same two reads, only when a wait loops).

## 2026-12-14: a close allocates no `Finished.All` of its own (base `38781d4e5`)

`HandlerAllocationTests.aHandlerThatReadsOnceThenClosesCostsLittleMorePerStream` (`:quic-quiche:coreAllocationTest`, JDK 21 launcher, FFM) allocated 1,529 to 1,531 B a stream on the pool against its gate of 1,525; it reproduced at 1,530 on the Mac Studio. The gate is unchanged.

**Cause.** Every stream a handler closes ends its send half with a write of no bytes, and that write's answer, `Finished.All(taken())`, was a new 16 B object each time with `taken() == 0`. A close is the last write of every stream, so every stream paid for it. (The drift was already there at the buffer 7.0.0-alpha03 bump `9455a024e`; the stream's per-read `PooledBuffer` and its `AtomicInteger` are about 100 B of the total and are the allocation a read makes by design.) What did not move it, measured: putting the acceptor's context interceptor last (the 100 to 250 B of `CombinedContext` objects a stream's launch makes are kotlinx's own `parentContext + job`), and tail-calling the stream's suspension (the value-class result keeps the continuation).

**Fix.** `Finished.All.of(bytes)` answers one shared instance for 0 bytes; a write that took bytes still makes its own. Nothing else changed; no I/O path moved.

**A/B, pool B/stream (exact thread allocation counters, 5,000 streams after 2,000 warm-up; 3 runs each, JDK 21 FFM, Mac Studio, load 11):**

| test | old (`38781d4e5`) | new |
|---|---|---|
| reads once, gate 1,525 | 1,530 | 1,514, 1,514, 1,514 |
| closes, gate 1,074 | 1,067 | 1,050, 1,051, 1,050 |
| loop B/stream (gate 40) | 34 | 34 |

**Round trip.** The same tests' wall time for 7,000 streams each (open, write 1 B, close, handler returns), old / new: reads once 1,948 ms / 1,928, 1,721, 1,891, 1,872 ms; closes 1,022 ms / 1,237, 777, 1,081, 860 ms. Within the run-to-run spread; a shared instance is a load where an allocation was.

**wasm test fixtures give their linear memory back; `QpackHuffman.decode` frees its one-shot scratch (12-14, Mac Studio, JVM 25 and Node, old tree against new, rounds interleaved).** wasm's linear memory is not garbage collected and never shrinks. `QpackHuffman.decode` with no scratch pool allocated its decode buffer from `BufferFactory.Default` and never gave it back (the pool path released it; the null path did not): one leaked `byteLength * 8 / 5 + 1` bytes a Huffman string, on wasm for good, and the direct-memory churn the GC has to find on the JVM. It frees it in the `finally` now. a 45-character value, 100 000 decodes a round, nine rounds, `decode(..., scratchPool = null)`: JVM median ns/decode, old 249.6 / 240.9 / 170.8, new 192.3 / 182.0 / 191.9 (fastest rounds: old 140.7 / 135.5 / 130.6, new 135.8 / 138.2 / 137.7; the slow rounds of the old tree are the unreclaimed direct memory, 330 to 550 ns, the new one's 360 to 540 ns share the load of a Studio at load1 12 to 16); Node/wasm median, old 809.9 / 820.2, new 819.3 / 879.7 (fastest rounds old 803.1 / 802.2, new 811.2 / 820.2: about +10 ns for the free, 1%; the 880 median is a loaded run). A decode costs the same; the old tree kept a scratch buffer of linear memory for each.

What else changed is test code: a fixture that took memory (`BufferPool`s over `BufferFactory.Default`, `buffer(ByteArray)` helpers, the in-memory test doubles) now takes it through `FixtureBuffers` (every buffer remembered, freed by an `@AfterTest`) or, for a double (`MemoryLink`, `FakeFileSystem`, `MemoryByteLink`, `MemoryByteStreams`, `bytesOf`), from heap memory, which wasm does collect. `MemoryLink` is `commonMain` but a test double (`@InternalSocketApi`, behind `FakeClientSocket`), so its change has no I/O path to A/B. `WasmLinearMemoryGuard` (test-shared, compiled into every module's `wasmJsTest`) fails a class that keeps more than 128 KiB or grows the pool by more than 32 MiB; two classes keep a warm `Staging` buffer of a 6 to 8 MiB frame (the library's choice, named in the guard) and one needs a 64 MiB pool. Linear memory kept after a class, worst first, before / after: `UnreadBoundTests` 56.1 MB / 8.4 MB (the `Staging` buffer), `PoolHitSizesTests` 45.3 / 0, `ReadBufferSourceReuseTest` 25.8 / 0, `ScopedUnreadOverScriptedChunksTests` 13.1 / 7.9 (`Staging`), `ScopedUnreadOverMemoryLinkTests` 6.3 / 0, `Http3RoundTripFuzzTests` 6.1 / 0, `OutstandingCounterTests` 4.2 / 0 (and the pool it grew by 80 MB, 64 MB now), `QpackReferenceTests` 2.7 / 0, `SamplesOverFakeFileSystemTests` 1.3 / 0, `Http3InPlaceReadTests` 1.3 / 0, `QpackConformanceTest` 1.2 / 0, the rest 0.9 MB or less, about 25 classes, all 0 or under 70 KB.

## 2026-12-14: QUIC key updates and AEAD limits (`patchQuicheKeyUpdate`) A/B

**Change.** quiche 0.30.0 answers a peer's key update and never starts one or counts what a key protects. The patch adds, per 1-RTT packet sealed, one compare of a counter against the AEAD's limit (`send_single`), one `u64` increment after the seal, and on a failed authentication one more compare. A key starts an update at 2^22 sealed packets (half of AES-GCM's 2^23 confidentiality limit, RFC 9001 section 6.6), and a limit reached with no update possible closes with AEAD_LIMIT_REACHED.

**A/B, Mac Studio (load 3-7), JMH `QuicBulkThroughput` (MiB/s, 16 MiB per op, loopback) and `QuicLongLivedStreamRoundTrip` (us/op), old = 85db9526f, new = this branch, 8 interleaved rounds with the order swapped each round, one fork of 3 x 1 s warm-up + 5 x 1 s each, median [min..max]; CPU = user+sys of the whole JMH process per run (`/usr/bin/time -l`):**

| row | old | new |
|---|---|---|
| bulk MiB/s | 1464.9 [1256.9..1561.5] | 1421.8 [877.3..1508.4] |
| bulk CPU s per run | 20.32 | 20.30 |
| long-lived stream round trip us | 44.2 [41.4..48.6] | 42.1 [41.3..53.7] |
| round trip CPU s per run | 23.48 | 23.19 |

Neutral: the bulk median is 2.9% lower, inside the old side's own 1257..1562 spread (one new round was 877 on a loaded Studio); the round trip is 4.8% better, also inside the spread. Not measured: the Linux and Hetzner rigs (no update ever starts in a bench run: 2^22 packets is 5 GB).

**Tests, not benchmarks, show the update path:** `KeyUpdateTestSuite` (JVM FFM and JNI, macOS arm64; Linux, iOS and Android members exist), and `SimKeyUpdateTests` / `SimKeyUpdateEngineTests` in `jvmSimTest` (the engine's own client and server move 1 MiB with the confidentiality limit at 400 packets: a connection that never updated would close at the 400th).

**ACK frequency (draft-ietf-quic-ack-frequency): not measured, quiche has none.** quiche 0.30.0 has no ACK_FREQUENCY or IMMEDIATE_ACK frame and no min_ack_delay transport parameter (`grep -ri 'ack_freq|min_ack_delay|immediate_ack'` over the source finds nothing); the ACK cadence is fixed (an ACK for every second ack-eliciting packet, or at max_ack_delay). A patch would need: the min_ack_delay parameter (0xff04de1b, draft-12 and later) parsed and sent in `transport_params.rs`; the two frames in `frame.rs` (ACK_FREQUENCY 0xaf, IMMEDIATE_ACK 0x1f) with their sequence-number rule; a receiver-side ack policy in `recovery` (packet tolerance, update max ack delay, reordering threshold) replacing the fixed every-second-packet rule in `lib.rs`; the sender side choosing the values (draft: ack_eliciting threshold from cwnd, max_ack_delay from min RTT), a PING-with-IMMEDIATE_ACK on tail probes; and FFI/config switches in all five bindings. Peers must also support it (quic-go and msquic do; neither default to sending it), so the win is on the receive path of our own sender only. Stopped here per the brief.

## 2026-12-14: the io_uring submit takes its clock from the caller (`a7/clock-injected-everywhere`)

`IoUringManager.submitAndWait(timeout, marks, ...)` replaces the manager's own `Clocks.System.marks`; TCP and UDP pass their config's marks. An unbounded submit takes no clock (its own overload). The poller now sleeps in the kernel one second at most at a time, because the kernel's timer does not follow a clock a simulation drives; the 1 s slice was already what an idle loop slept.

Rig: alien (Linux x86-64, K/N linuxX64), `IoUringSubmitCostMeasure` (scratch test, not committed): 100,000 sequential `nop` submits per round, 7 rounds, bounded and unbounded interleaved in one process, base `5f6c31dd7`. ns per submit, median of 7 (min-max):

| | base | new |
|---|---|---|
| bounded (10 s) | 41,938 (34,256-57,184) | 38,371 (35,104-48,227) |
| unbounded | 43,592 (34,000-50,809) | 35,147 (33,702-42,939) |

Within the spread on both. A submit is a cross-thread hand-off and an eventfd wake; the added work is one argument and, for TCP, one lambda call that reads `config.clocks`.

## 2026-12-14: the clock work's per-stream and per-read bytes are gone (`a7/clock-alloc`; base `cb290ca38`)

Perf: `ReadDeadlineMeasure` (`ChunkedReads`, untouched in this change) 30s 47.8 -> 49.9 ns, unbounded 26.0 -> 26.0 ns, 88 B/op both (6 interleaved rounds; the spread of both sides overlaps); the QUIC stream read and a new stream are measured below by the allocation gates' exact counters
Rig: Mac Studio, JDK 25 (Zulu), JMH jars of `cb290ca38` and the branch, `-f 1 -wi 3 -i 5 -r 1s -prof gc`, rounds alternating old/new and new/old, load 4 to 6; allocation rows from `:quic-quiche:coreAllocationTest` on the same machine (the gates are unchanged)

`ReceiverAllocationTests` (1,600 B against a gate of 1,596) and `PublicPathAllocationTests` (536 B against 535) failed on `a7/deadline-clock` and everything above it; alpha06 (`bcd810616`) passes both on the same machine. Both gates are as they were.

**Cause.** Two additions of `5f6c31dd7`, each a few bytes on a path every read or stream takes, in objects that exist per stream:

- `InPlaceReads.takeWaiting` and `frameWaiting` named `bound` (a `Duration`) and `began` (a `Long`) as locals before `ask(...)`. A local passed to a suspend call is spilled into that call's continuation, which every read allocates: `J$0` appeared in `InPlaceReads$takeWaiting$1` (`javap`), +16 B on every suspend read, bounded or not (368.5 -> 386.5 B per echo, 272 -> 288 B per download read, 504 -> 536 B for two keeping reads).
- `InPlaceReads` took the clock as a constructor property: a reference in every stream's reader, 4 B that the 8 B object alignment made 8 B per stream (1,592 -> 1,600 B per stream with a receiver).

**Fix.** The clock is a `protected abstract val` the reader answers from what it already holds (a QUIC stream reads its connection's `Clocks.monotonic`, `CoreConnection.clocks`, one reference per connection and none per stream; `ScriptedInPlace` holds its own), the bound is not named across the first wait (`policy.toDuration()` is read where it is used), and the reading a bounded wait began at is kept in the reader's `Scope`, not in the continuation. `ChunkedReads` is unchanged: its instance is per connection and its bounded-read gate is 0 B.

| row (exact thread counters) | alpha06 `bcd810616` | `cb290ca38` | now | gate |
|---|---|---|---|---|
| receiver, new stream, caller B | 1,591.7 | 1,599.2 to 1,600.0 | 1,591.5 | 1,596 |
| echo, keeping reads, caller B | 504.3 | 536.0 | 504.3 | 535 |
| echo, suspend read, caller B | 368.6 | 386.5 | 368.5 | 410 |
| download, per read, caller B | 272.0 | 288.0 | 272.0 | 290 |
| new stream, suspend reads, caller B | 2,088.0 | 2,127.6 | 2,095.9 (+8: the `Scope`'s one `Long`) | 2,170 |
| new stream, keeping reads, caller B | 2,111.9 | 2,151.8 | 2,119.9 (+8) | 2,190 |

## 2026-12-14: a bounded read that waits is allocation-free on C1 (`a7/chunkreads-erased`; base `673c35daa`)

`ChunkReads.next` answers an `Outcome<ReadBuffer>` erased to its own representation (the `ReadBuffer`, or the `Failure`): a suspend function returning an inline class is never a tail call, so `ChunkedReads.takeWaiting` kept a continuation (88 B on C1, where nothing is scalar-replaced). `takeWaiting` is now one tail call, `source.next(left)`, and the inline `read` verb, which has a continuation already, lands the answer (`landed` / `waitThrew`). Inlining `takeWaiting` itself was ruled out: it is an abstract member of `ScopedReads` with three implementers.

Gate: `:io:jvmAllocationC1Test` `ScopeShapeAllocationTest.aBoundedReadThatWaitsAllocatesNothingOnTheProcessClock` 88 B -> 0 B per round of waiting reads (gate unchanged). Default `jvmTest` gates, `:quic-quiche:coreAllocationTest` and `:tcp:macosArm64AllocationGateTest` pass unchanged.

Rig: Mac Studio, JDK 21 launcher, `benchmarks/jvm` JMH jars (`mainBenchmarkJar`) of base and branch, `-f 1 -wi 3 -i 5 -r 1s -prof gc`, 6 rounds alternating old/new and new/old; one gradle gate and other sessions ran at times, so ns are noisy. Per-round values below, old | new.

| row | old | new |
|---|---|---|
| `TcpRoundTrip` 30s/64, B/op | 2938, 2938, 2942, 2945, 2954, 2941 | 2746, 2732, 2733, 2734, 2760, 2738 |
| `TcpRoundTrip` 30s/1024, B/op | 2977, 2976, 2971, 2982, 3078, 2969 | 2775, 2775, 2800, 2765, 2849, 2774 |
| `TcpRoundTrip` 30s/64, p50 us | 40.6, 40.5, 54.0, 56.1, 67.7, 50.0 | 35.3, 47.3, 49.1, 55.7, 96.7, 66.4 |
| `TcpRoundTrip` 30s/1024, p50 us | 88.0, 52.4, 42.0, 54.9, 171.3, 36.4 | 32.5, 36.6, 100.4, 51.7, 204.7, 79.0 |
| `ReadDeadlineMeasure` 30s, ns | 61.8, 59.9, 61.0, 56.2, 59.6, 60.1 | 64.5, 63.9, 65.3, 59.4, 60.4, 67.9 |
| `ReadDeadlineMeasure` 30s, B/op | 88 (all) | 104 (all) |
| `ReadDeadlineMeasure` infinite, ns | 35.9, 30.0, 31.5, 33.2, 32.1, 30.7 | 33.6, 30.9, 38.6, 30.8, 34.6, 33.9 |
| `ReadDeadlineMeasure` infinite, B/op | 88 (all) | 88 (all) |

Reading: a read that really waits (TCP round trip, two reads) allocates about 200 B less (-6.7%), every round. The microbenchmark, whose wait never suspends, first showed 104 B/op for the 30s row (88 old): JFR allocation samples named no class that old lacked (the benchmark's own lambda continuation, one `Continuation` and a boxed `Integer`), so the 16 B was bisected in the source: with `leftOf` replaced by the bound itself the row was 88 B again, and `leftOf` written in `Duration` arithmetic (`bound - x.nanoseconds`, `isNegative()`) was the only difference between the old and new shapes. Under C2, once the wait is a tail call inside the read's own continuation, that arithmetic is no longer scalar-replaced. `leftOf` now works in whole nanoseconds (`bound.inWholeNanoseconds - (now - began)`, one `nanoseconds` at the end). After it, 3 interleaved rounds, old | new: 30s B/op 88, 88, 88 | 88, 88, 88; infinite 88 | 88; 30s ns 64.3, 58.8, 61.7 | 59.6, 62.2, 58.4; infinite ns 31.2, 35.9, 31.4 | 32.5, 35.3, 37.3 (same spread).

ART and K/N for the same change (`a7/chunkreads-erased`): `ChunkedReadsArtAllocationTest` (http3 `androidInstrumentedTest`, ART's allocation counter via `countOnArt`, 1000 bounded reads that wait per counted round, caller thread, min of 8 rounds), Pixel 10a: 673c35daa 88,080 B per 1000 reads (88.08 B/read), branch 80 B per 1000 reads (0.08 B/read, the operation's own one continuation). `:quic-quiche:macosArm64AllocationGateTest` (K/N heap counts, QUIC's InPlaceReads path, which this change does not touch), base | branch objects/op: 1 KiB in place 1.7 | 1.7; datagram echo 55.2 | 55.0; 64 B stream echo 68.0 | 68.0; stream echo with public send and scoped read 56.9 | 57.0; 12 B frame echo 43.1 | 43.1; all within their pins. K/N has no lane for `ChunkedReads` itself.

## 2026-12-15: a decoder demotion expires (DecodeDemotions re-probes)

**Changed:** `DecodeDemotions` (the one rule TCP's `LoopFrameAsk` and QUIC's `ReadInbox` share) no longer demotes for the life of the link. After three overruns in a row the decoder is the reader's; after `FIRST_REPROBE_FRAMES` = 64 frames asked about on the reader, one frame is placed on the loop again (a probe, only if `DecodePolicy.place` would put that frame on the loop). A fast probe restores the decoder (`restored`, wait back to 64, strikes back to 0); an overrunning one keeps it with the reader and doubles the wait, capped at `MAX_REPROBE_FRAMES` = 4096. New counters: `reprobes`, `restored` (rule), `decodersRestored` / `decodeReprobes` (`ChunkedReads`, `ConnCounts`). `demotions` still counts decoders taken back, a failed probe is not another demotion.

**Why 64 and 4096:** a frame on the reader pays one loop-to-reader hop, 8 to 25 us (the TLS hop measurements above, 15 us taken); an overrun stalls the loop for the decode's time, 20 us at the floor (`OVERRUN_FLOOR_NANOS`) and about a millisecond for a cold class on a slow emulator. 64 hops are about 1 ms, so the first probe is paid for by the hops it saved if it succeeds and costs at most one overrun if it fails; each failure doubles the wait, so a decoder that never recovers costs one overrun per 4096 frames, 0.25 us a frame against 15 us a frame of hops (bounded: 20 000 frames of a permanently slow decoder see 9 probes, `DecodeDemotionsTests`).

**Tests:** `DecodeDemotionsTests` (cold then warm: demoted, then the 64th ask is a probe, restored; permanently slow: 9 probes in 20 000 frames, 1 demotion; a restored decoder needs three strikes again and the wait starts over), `LoopFrameAskDemotionTests` (TCP link: three cold overruns, 63 frames on the reader, the probe restores, the next is the loop's). QUIC uses the same object (`CoreConnection.decodePlacement`); `CoreDecodePlacementTests` and `TcpFramePlacementTests` keep their rule assertions (a cold start may demote; five frames end before the first probe so `restored` is 0).

**A/B (steady state, no overruns; Studio, JVM, loopback, `DecodePlacementAb` with `-Dab.frame`, 5 interleaved rounds each, 20 000 warm + 20 000 round trips, old = d6f1a73c3, new = this change; median [min..max] p50 us / median p99 us / median server CPU us per op):**

| cell | old | new |
|---|---|---|
| tcp 64 B | 38.0 [32.8..43.3] / 108.8 / 25.9 | 36.6 [31.8..39.4] / 86.5 / 22.2 |
| tcp 64 KiB | 66.6 [53.0..111.2] / 124.5 / 34.7 | 65.4 [51.3..68.8] / 125.3 / 35.1 |
| quic 64 B | 50.0 [45.2..66.8] / 139.2 / 31.8 | 47.6 [44.3..53.5] / 113.5 / 28.6 |
| quic 64 KiB | 261.8 [257.4..423.8] / 531.9 / 172.5 | 259.2 [256.4..313.8] / 505.6 / 168.4 |

No change beyond the ranges (the steady-state path adds one boolean read in `settle`; `place` is the same reference compare as before). The 64 KiB cells are the reader's in both (a 64 KiB frame is past the turn budget).

**Baseline profiles (2026-12-15, Studio, Gradle-managed `pixel6Api34` AOSP emulator, `FirstRequestBenchmark` in `:benchmark-baselineprofile`):** `:io` (the loop, `ChunkedReads`, decode placement) and the buffer codec classes it calls were in no profile since the reorg: `distributeBaselineProfile` had no `:io` in its module list, and the app's workload ran no codec. The workload now also does a codec echo (`receive(codec)` / `send(value, codec)`) on TCP and QUIC, `:io` is a distribution target (buffer's `com.ditchoom.buffer.codec` rules, in no AAR here, ship with it), and `io/src/androidMain/baselineProfiles/baseline-prof.txt` (527 rules, 79 of them codec classes) is wired in `io/build.gradle.kts`; the other profiles were regenerated (root 368, network-monitor 219, quic-quiche 7158, tcp 594, udp 110). Time to full display, median [min..max] of the benchmark's iterations: without a profile 474.6 [443.5..698.8] ms, with the baseline profile 348.5 [288.8..392.9] ms (-27%); time to initial display 208.8 against 211.4 ms (no difference). An emulator's numbers are a signal, not a result.


## 2026-12-14: S1-S4 of ByteSegments adoption: memory from `BufferPool.io` (branch `a7/pool-io`, base 60fd7baaf)

What moved: QUIC `network()` is gone (`BufferPool.io`, or the injected `TransportConfig.bufferFactory`, which now defaults to it); TCP reads
(`ReadBufferSource`, Linux client read, UDP receive) draw from the injected factory; `Staging`, the receive-chunk memory and file chunks take the
injected factory instead of private pools or `BufferFactory.Default`. Buffer: `origin/a07/byte-segments` f09b3264, published locally as
`7.0.0-a07io-SNAPSHOT` (`-PbufferVersion`). JMH on the Mac Studio (JDK 25, FFM tier), old = 60fd7baaf, new = this branch, 3 interleaved rounds
(old/new, new/old, old/new), `-wi 3 -i 5 -prof gc`, median [min..max]. Machine noise: the Netty and Ktor control rows drifted up to +10% between sides.

| benchmark | metric | old median [min..max] | new median [min..max] | delta | verdict |
|---|---|---|---|---|---|
| QuicLongLivedStreamRoundTrip size=1024 | p50 us | 41.9 [41.8..54.8] | 46.3 [45.2..49.5] | +10.7% | noise (n=3/3) |
| QuicLongLivedStreamRoundTrip size=1024 | mean us | 43.0 [43.0..62.5] | 54.4 [50.2..58.2] | +26.5% | noise (n=3/3) |
| QuicLongLivedStreamRoundTrip size=1024 | p99 us | 64.4 [59.2..142.6] | 136.5 [126.5..165.9] | +111.8% | noise (n=3/3) |
| QuicLongLivedStreamRoundTrip size=1024 | B/op | 817.6 [817.0..835.8] | 826.3 [817.1..838.3] | +1.1% | noise (n=3/3) |
| QuicLongLivedStreamRoundTrip size=64 | p50 us | 41.4 [41.4..42.8] | 47.6 [43.6..49.0] | +15.0% | REGRESSION (n=3/3) |
| QuicLongLivedStreamRoundTrip size=64 | mean us | 42.7 [42.2..45.5] | 52.5 [44.4..54.6] | +22.8% | REGRESSION (n=3/3) |
| QuicLongLivedStreamRoundTrip size=64 | p99 us | 87.9 [74.1..110.5] | 123.1 [71.9..124.0] | +40.1% | REGRESSION (n=3/3) |
| QuicLongLivedStreamRoundTrip size=64 | B/op | 809.6 [809.1..814.2] | 817.0 [810.5..818.1] | +0.9% | neutral (n=3/3) |
| TcpBurst size=16 | MiB/s | 261014.1 [255583.1..275672.7] | 241537.7 [222732.1..276174.7] | -7.5% | REGRESSION (n=3/3) |
| TcpBurst size=16 | B/op | 809.3 [807.0..810.9] | 810.3 [806.5..810.8] | +0.1% | neutral (n=3/3) |
| TcpGatheredRoundTrip size=1024 | p50 us | 32.4 [31.8..43.6] | 40.3 [35.5..74.0] | +24.6% | noise (n=3/3) |
| TcpGatheredRoundTrip size=1024 | mean us | 36.4 [32.3..48.9] | 50.0 [38.6..79.7] | +37.3% | REGRESSION (n=3/3) |
| TcpGatheredRoundTrip size=1024 | p99 us | 103.4 [44.4..115.8] | 134.7 [91.9..181.6] | +30.2% | REGRESSION (n=3/3) |
| TcpGatheredRoundTrip size=1024 | B/op | 2386.9 [2382.4..2386.9] | 2390.9 [2384.3..2397.1] | +0.2% | neutral (n=3/3) |
| TcpGatheredRoundTrip size=65536 | p50 us | 53.6 [41.3..64.0] | 70.4 [69.2..71.3] | +31.4% | REGRESSION (n=3/3) |
| TcpGatheredRoundTrip size=65536 | mean us | 67.5 [42.7..76.0] | 78.3 [76.8..82.0] | +16.0% | REGRESSION (n=3/3) |
| TcpGatheredRoundTrip size=65536 | p99 us | 130.7 [61.0..201.7] | 152.6 [149.0..190.2] | +16.7% | noise (n=3/3) |
| TcpGatheredRoundTrip size=65536 | B/op | 2396.5 [2392.6..2400.0] | 3265.9 [3178.7..3345.0] | +36.3% | REGRESSION (n=3/3) |
| TcpRoundTrip size=1024 | p50 us | 32.2 [31.9..50.1] | 32.9 [32.0..37.6] | +2.2% | noise (n=3/3) |
| TcpRoundTrip size=1024 | mean us | 34.4 [33.2..60.2] | 36.1 [35.8..41.6] | +5.1% | noise (n=3/3) |
| TcpRoundTrip size=1024 | p99 us | 90.8 [53.5..182.0] | 87.3 [87.1..104.2] | -3.8% | noise (n=3/3) |
| TcpRoundTrip size=1024 | B/op | 2967.1 [2966.5..2974.3] | 2970.3 [2968.6..2971.5] | +0.1% | neutral (n=3/3) |
| TcpRoundTrip size=64 | p50 us | 32.5 [32.4..45.7] | 35.3 [31.9..39.4] | +8.8% | noise (n=3/3) |
| TcpRoundTrip size=64 | mean us | 35.1 [33.4..55.6] | 51.7 [33.8..54.9] | +47.0% | noise (n=3/3) |
| TcpRoundTrip size=64 | p99 us | 97.5 [54.0..182.5] | 205.1 [77.6..246.0] | +110.2% | REGRESSION (n=3/3) |
| TcpRoundTrip size=64 | B/op | 2935.3 [2934.3..2942.4] | 2944.9 [2936.7..2945.9] | +0.3% | neutral (n=3/3) |

Read: `TcpRoundTrip`, `TcpBurst` and `QuicLongLivedStreamRoundTrip` B/op are unchanged (within 1.1%); their latencies are inside the controls' drift except
`QuicLongLivedStreamRoundTrip` size=64 (p50 +15%, mean +23%), which is not explained and needs a quiet-machine rerun. `TcpGatheredRoundTrip` at 64 KiB regressed:
B/op +36% and p50 +31%. Bisected to S2: `AdaptiveReadSize` grows a read to 128 KiB, a pool of 64 KiB runs answers that with an unpooled allocation
(B/op +61% before the cap, 3850 against 2389), and holding the room at one run (`pooledReadSize`) cut it to +36%. The rest is the second read a 64 KiB message
now costs. Rejected: a fixed read size (B/op back to 2380, but it drops adaptive reads for every size).

Gates that moved: `ScopedIoAllocationTest` / `ObservedScopedIoAllocationTest` `aMessageSentAndOneReceivedAllocateAtMostTheirFrame`: send 16 B -> about 336 B per encoded
send (cause not isolated: the JMH rows that send a caller's buffer are unchanged, so it is on the staged-value path; Staging was tried on a non-pool factory, which allocates by design, and told nothing). `CoreClientMemoryTests` idle client: 327,680 B against 65,536 B (five small allocations are five 64 KiB runs).
Neither gate was changed.

## 2026-12-14: S1-S4 follow-up on buffer f4914f73 (small classes, 128 KiB class) — branch `a7/pool-io2`, base 673c35daa

Laptop JVM, JMH `-prof gc`, 5 interleaved rounds, machine load 9-20 (spreads wide). Old 673c35daa | new:
QUIC 64 p50 46.5 | 46.3 us; QUIC 1024 48.5 | 48.6; TcpRoundTrip 64 36.4 | 36.5; TcpRoundTrip 1024 38.6 | 35.3 (-8.6%);
TcpGathered 64 KiB 50.8 | 50.4 us, B/op 2416 | 2395; TcpBurst 16 237,400 | 238,767 MiB/s. B/op within 1% on every row.
The earlier +15% QUIC 64 p50 did not reproduce. TlsServerBench (4 runs): echo64 61.6 | 60.8 us, echo16384 87.0 | 85.3,
full handshake 2048 | 2066, resumed 1142 | 1176 (+3%, inside the ranges). FileReadBench (FakeFileSystem 64 MiB, 4 runs):
about 8.1 -> 26 GiB/s, 10.5 -> 5.4 KB allocated per MiB. knbench linuxX64 (alien, 3 rounds, CI runners alive): tcpRoundTrip64
266 | 256 us; udpEcho64 246 | 235 us but objects/op 108.4 | 112.4 (+4 per echo, deterministic, NOT yet explained);
tcpGathered65536 +4.6% p50 with overlapping ranges; GC collections 257 -> 13 and 469 -> 9. wireUdpEcho64/Window64 not run.

Gates back to their pins, none changed: idle client 327,680 -> 20,480 B (4/16 KiB classes); 336 B per encoded send ->
within 16 B (Staging pools over the injected factory with acquireRaw/releaseRaw; a non-pool factory allocated per send);
TcpGathered 64 KiB +31% p50 / +36% B/op gone (128 KiB class; `pooledReadSize` cap removed). Managed factories are staged
through `BufferPool.io` at the native boundary, counted, reported once per connection (`ManagedMemoryStaged`), and
testkit `strictNoManagedCopies()` fails on the first copy.

## 2026-12-14: the 4 extra objects of knbench `udpEcho64` (+4 an echo), the TB5 UDP rows, and a TLS send's continuation — branch `a7/pool-io3` on `a7/pool-io2` (14209331a)

**The 4 objects.** `udpEcho64` linuxX64 108.4 (673c35daa) -> 112.4 (branch) objects/op: an echo is two receives (the server's and the client's), and each receive
allocates its 64 KiB payload from the channel's factory, which is now `BufferPool.io` (it was `BufferFactory.deterministic()`). Isolated with four knbench
cases that do nothing but allocate 65,536 B and give it back (linuxX64 release, alien, cores 4-11, one process each, objects/op median):
`deterministic().allocate` + free 1.03; `BufferPool.io.allocate` + `freeNativeMemory` 3.03; `BufferPool.io.acquire` + free 3.03; `acquireRaw` + `releaseRaw` 0.03.
So a pooled allocation is +2 objects (the `PooledBuffer` handle plus its two `AtomicInt`s, a heap object each on Kotlin/Native) and a raw run is none; 2 receives x 2 = 4.
Not changed in the socket: the datagram payload is handed to the caller, who frees it with `freeNativeMemory()`, and a raw run refuses that call (it throws), while
a lighter handle of our own would lose `PooledBuffer`'s guard (use after free) and its slice reference counting. The cost is the buffer library's: `PooledBuffer` allocates
both its atomic counters on every acquire (its source says so), and one packed counter would be one object less a receive. In exchange a receive no longer allocates 64 KiB
of native memory (GC collections 257 -> 13 and 469 -> 9 in the earlier rows). TB5 wire rows below carry the same change and are neutral.

**TB5 wire, laptop client -> Studio server over `bridge0`, Kotlin/Native macOS arm64, `scripts/udp-baseline/run.py`**, old = 673c35daa, new = 14209331a (knbench
harness dropped in uncommitted on both; the new one also holds the four unused allocation cases above), 3 rounds, the order alternating each round, one fresh server per
row per round, 2 s warm-up then 5 x 1 s; median [min..max] over rounds; client load 2.4-2.9, server load 2.8-4.1:

| benchmark | metric | old | new | verdict |
|---|---|---|---|---|
| wireUdpEcho64 | ops/s | 8,830 [8,670..9,976] | 8,879 [8,386..8,965] | neutral (ranges overlap) |
| wireUdpEcho64 | p50 us | 112.7 [98.9..115.2] | 110.5 [102.8..118.7] | neutral |
| wireUdpEcho64 | p99 us | 146.2 [127.0..146.2] | 145.7 [144.0..216.0] | neutral |
| wireUdpEcho64 | client CPU us/op | 53.16 [53.07..53.48] | 52.04 [51.77..52.15] | -2.1%, ranges apart (only the client's objects: 54 -> 52 an op) |
| wireUdpWindow64 | pkts/s | 26,303 [24,948..26,453] | 26,391 [26,258..26,451] | neutral |
| wireUdpWindow64 | p50 us | 1,207 [1,203..1,278] | 1,196 [1,195..1,202] | neutral |
| wireUdpWindow64 | client CPU us/pkt | 48.45 [47.60..50.89] | 47.62 [47.36..47.75] | neutral |

JVM rows over the wire not run (the JVM harness is not built for this branch).

**A TLS send's continuation.** `:tcp:jvmAllocationC1Test` (C2 off) failed `TlsRecordsAllocationTest.aSingleWritersSealAndSendStaysUnderItsCeiling`: 264 B a one-record
write against the 256 B ceiling (256 on 673c35daa). `sendRecord` held both the pool lease and the storage it names across `rawWrite`'s suspension, two references in the
continuation of every send. It keeps the lease only and names the storage where it is used: 256 B again, the ceiling untouched. The same lane's
`ScopeShapeAllocationTest.aBoundedReadThatWaitsAllocatesNothingOnTheProcessClock` (88 B a wait) also fails in `:io:jvmAllocationC1Test`, and fails identically on 673c35daa:
not this branch's.

## QUIC stream queue adopts a run of the connection's own memory (a7/segpass-quic-zc)

`write { }` / `write(segments)` on a QUIC stream used to copy every run into the stream queue's own chunks. A native run of 16 KiB or more is now kept as it
is: the queue holds the run's link (a retained slice, the run's own address) and quiche reads from where the builder wrote; a smaller run, a managed run and a
full queue copy as before (counted by `copiedBytes` for managed memory). The first cut adopted every size: 64 B builder writes cost +300 B an op (the hold's three
objects, 4,888 -> 5,211 B/op) for nothing, so the threshold is `ADOPT_FROM_BYTES` (= one copy chunk).

New row `QuicBuilderWriteRoundTrip` (a new stream-less round trip: `write { }` of 64 B / 65,536 B in the connection's memory, echoed back); old = a835c6924 plus this row only.
Mac Studio (load 7-15 from other sessions), JDK 21 launcher, FFM, `mainBenchmarkJar`, `-f 1 -wi 3 -i 5 -r 1s -prof gc`, 3 rounds alternating new/old, old/new, new/old.
p50 us (round 1, 2, 3), then median; B/op in brackets.

| row | old | new | verdict |
|---|---|---|---|
| builder 64 B | 41.8, 39.9, 40.0 (med 40.0; 4,888 B) | 40.8, 41.5, 40.9 (med 40.9; 4,891 B) | same path (below the threshold) |
| builder 64 KiB | 158.0, 149.0, 153.1 (med 153.1; 5.4-5.7 kB) | 156.7, 230.7, 147.2 (med 156.7; 5.6 kB) | neutral: the copy saved (about 4 us) is under the loopback noise |
| long-lived 64 B (control, not touched) | 40.8, 41.5, 40.3 (806-810 B) | 42.6, 41.0, 40.7 (807-811 B) | neutral |
| long-lived 1 KiB (control) | 40.2, 42.2, 40.8 | 42.9, 48.6, 40.9 | neutral |

An earlier set (all sizes adopted, 3 rounds, same rig): bulk 1,008 -> 941 MiB/s median with ranges overlapping (870-1,022 vs 888-1,011), builder 64 B 44.7 -> 46.5 us, 64 KiB 163 -> 157 us:
noise-dominated. The reading rests on B/op: nothing the change touches moves it except the +300 B an adopted run, which only a run of 16 KiB or more pays.
`coreAllocationTest` is unchanged (it sends buffers and values, not runs).
## 2026-12-14: S6 REJECTED, a frame that spans reads looked for across held runs in a StreamProcessor (`a7/segpass-s6`, base a835c6924)

Change (reverted, not merged): `HeldChunk` keeps a second read's bytes as runs of a `StreamProcessor` (via `ChunkReads.handOver`) instead of copying
held + new into a staged buffer; `HeldFrames.find` peeks across the runs; a whole frame is taken as one buffer (the run
itself, or one copy across runs). Single-run path unchanged.

JVM (Mac Studio, JDK 25, JMH `-prof gc`, 3 interleaved rounds, load 14-30, so latency spreads are wide): B/op unchanged on
TcpRoundTrip 64/1024 (2742/2773 | 2750/2771), TcpGathered 1024/64 KiB (2190/2230 | 2204/2223), ReadDeadlineMeasure (88 | 88 after
the fix below; +16 B before it). TcpCodecRoundTrip (new bench, frames that straddle reads): 56 B 1604 | 1622, 64 KiB p50 183 | 196 us
(inside the ranges), B/op 3014 | 3179 (+5.5%), 256 KiB p50 434 | 423 us. No latency win and no deterministic loss.
knbench linuxX64 (alien, 3 rounds): tcpRoundTrip64 146 | 155 us (+5.8%, ranges overlap), objects/op 104.4 | 104.4; tcpGathered1024 158 | 144;
tcpGathered65536 258 | 273 (+5.5%, overlap); tcpCodecEcho56 172 | 174, 99.5 | 99.5 objects/op; tcpCodecEcho65536 1104 | 1136 us (+2.9%),
objects/op 174.7 | 200.3 (+14.6%).
Verdict: REJECTED for the TCP seat today (transport commits reverted; kept: the bench codec fix, TcpCodecRoundTrip, the test). The seat's plain-link chunks are raw (no handle), so `handOver` copies each chunk into
an owned run: the copy S6 removes comes back, with a segment handle per chunk. The win needs reads that arrive as runs (S7 Apple NW
regions, S9 provided buffer rings). Rejected: a `Held.remaining` member on the held-state interface: it cost the bounded read +16 B under C2.
Found on the way: `tcpCodecEcho65536` (native) never ran (its codec skipped the payload with `position`, which a chained write buffer
refuses), fixed with a written filler; buffer-pool `SegTable.retainedSlice` casts a run to `PlatformBuffer`, which an Apple NW slice is not (the
transport keeps the staged copy for non-`PlatformBuffer` chunks until buffer takes a `ReadBuffer`).

## 2026-12-14: a QUIC stream held 40 + 8 B more than it did before the segments pass (`ReceiverAllocationTests.aNewStreamPerEchoWithAReceiverCostsItsOpenAndLittleElse`, gate 1596)

Red on a835c6924 and on the assembled pass: caller 1640 B per new stream, gate 1596. Bisected over the pass's first-parent commits
with the test (3 runs each, JVM, caller thread): 33c6aacc2 1592, 2b6a1dc3d 1600, 3061cc6ab 1600, af6f4dba6 1599.4, eb98899ea 1639.7.
Two causes, both a field every stream pays:
- 2b6a1dc3d (+8): `CoreSendStream` kept its `connection` (a `private val` constructor parameter, so one more reference) to answer
  `memory`; the object crossed its 8 B alignment. Now the stream asks its outbox (`SendOutbox.bufferFactory`), which already has the host.
- eb98899ea (+40): `ScopedSends.chain()` got a `private val builds by lazy { Staging(memory) }`: a `Lazy` and its lambda in every link,
  QUIC streams included. A volatile field would still be 4 B in every stream (the superclass), so `chain()` is abstract: `ChunkedSends`
  answers from its `staging`, a QUIC stream from its connection's one `Staging` (`OutboxHost.chain()`, kept lazily by `CoreConnection`).
After: caller 1591.2, 1591.7, 1591.2 B/op (lane 48, loop 16), the gate unchanged at 1596. 1640 -> 1591 B per new stream.

## 2026-12-15 TLS borrows ciphertext and plaintext from the shared pool only while bytes are pending (a7/tls-pool)

Goal (owner): 1M idle TCP+TLS connections on 8 GB, at most about 10 KB of library memory per idle TLS connection.
Change: `TlsRecords` no longer owns a 64 KiB ciphertext buffer for the connection's life. A read parks holding nothing; the
seat's read asks the record layer for room (`CiphertextRoom.room()`) only after bytes arrived, which takes a pooled buffer
(the pool the plain seat uses), opens every record in it and gives it back. A pass that ends inside a record keeps only
those bytes in a small pooled buffer (4 KiB floor, `sharedPartialRecords`) until the next arrival. The handshake's inbound
buffer is pooled the same way (given back whenever it holds no bytes).

Retained per idle connection, `:tcp:retainedMemoryTest` slope 1,000 -> 10,000 connections, Mac, JDK 25, heap / direct bytes:

| case | old (b919768ca) | new |
|---|---|---|
| tls-client-idle | 8,057-8,214 / 65,536 | 8,060 / 0 |
| tls-client-parked-read | 9,520-9,663 / 131,072 | 9,050 / 0 |
| tls-server-no-read | 8,895 / 65,536 | 8,978 / 0 |
| tls-server-parked-read | 9,928 / 131,072 | 9,637 / 0 |

Gates lowered: direct 69,632 / 135,168 -> 4,096; heap gates to measured +10%.

A/B, `TlsServerBench ours ours` (echo, full and resumed handshake, one JVM per round, old and new alternated, 6 rounds, Mac,
JDK 25, loopback), median [min..max]:

| cell | old p50 us | new p50 us | old alloc B/op | new alloc B/op |
|---|---|---|---|---|
| echo 64 B | 61.7 [60.8..64.5] | 61.0 [58.2..63.8] | 10,826 | 10,719 |
| echo 16 KiB | 72.3 [71.5..75.0] | 73.3 [71.3..77.5] | 21,211 | 21,182 |
| full handshake | 2,001 [1,870..2,063] | 1,944 [1,875..2,030] | 438,469 | 436,865 |
| resumed handshake | 1,053 [1,010..1,132] | 1,059 [991..1,105] | 384,346 | 382,769 |

`TlsBulkBench jsse` (64 MiB from `openssl s_server`, 5 alternated rounds x 3 downloads): 1,068 [852..1,722] -> 1,127 [908..1,722]
MiB/s; client CPU 2.75 -> 3.03 ms/MiB median with fully overlapping spreads (1.14-5.78 vs 1.03-5.83): no difference beyond noise.
The extra cost on a record-split read is one copy of the partial record into and out of the small buffer (at most 16 KiB per
64 KiB read). Not run here: TcpGatheredRoundTrip (JMH), alien Linux numbers.

Follow-up (same day), what the first entry did not have:

- Alien Linux (JDK 25, retained slope 200 -> 1,200 connections: its ephemeral range is 4,096 ports, so the 1,000 -> 10,000 slope cannot run there), heap / direct bytes, old b919768ca -> new:
  tls-client-idle 8,508 / 65,536 -> 8,123 / 0; tls-client-parked-read 9,427 / 65,536 -> 9,021 / 0; tls-server-no-read 9,201 / 65,536 -> 8,892 / 0; tls-server-parked-read 10,210 / 65,536 -> 9,476 / 0.
- `TcpGatheredRoundTrip` tls=true, JMH sample mode, 1 fork, 3 x 1 s warm-up, 6 x 1 s, old and new alternated for 6 rounds, Mac JDK 25: p50 1 KiB 43.8 [43.5..44.4] -> 43.8 [43.5..44.3] us; 64 KiB 120.1 [114.6..129.7] -> 120.1 [115.2..123.1] us.
- `:http:jvmTest` TLS/HTTPS tests and every `.github/scripts/tests/*.test.sh` pass.

## 2026-12-16: a read's want is its real need; the loop clamps it to the buffer's room (not measured yet)

`CoreReceiveStream.ask` no longer clamps the want to the buffer's room; `ReadInbox.drain` does (one `minOf` per drain pass), and
`giveBack` tells a Debug fact only when observing is on and the bytes shown are fewer than the read needs. Not measured yet: no speed
A/B, one comparison per release on the assembled branch.

## 2026-12-16: TLS close sends close_notify; TLS buffers go back to the injected factory (not measured yet)

A TLS close on JVM and Android now seals and sends `close_notify` after every record already written (one `writeOrder` hold, off
the caller's turn), and the per-connection read pools are closed with the connection. The hot path gains one atomic load per
`giveBackRaw`, and `ChunkedSends.sendNow` counts a write once, after the route took it. Not measured yet: no speed A/B, one
comparison per release on the assembled branch; the allocation gates (`jvmAllocationTest`) are the check for now.

## 2026-12-16: more facts (buffers, close asked, HTTP/1.1, HTTP/2) add flag reads (not measured yet)

Each connection reads one flag at the places that can tell: `BufferSeat.of` once per connection (the factory itself comes back unless
`Buffers` is observed at Info or finer, so a connection nobody observes has the same buffers as before), `askedClose` once per `close()` and
`abort()` (a type check on the reads and an atomic flag only when observed), and `HttpWatch.tell` at each HTTP/1.1 and HTTP/2 trace point (one
type check; nothing built, no clock read, off). An HTTP/2 connection tracks window stalls only when its watch is on. Cost on at Info for the
buffer seat: +48 bytes per take and give-back (plain 184, seated 232), proven by `BufferSeatAllocationTest`; the off path allocates 0.0 bytes.
Not measured yet: no speed A/B, one comparison per release on the assembled branch (bisect if slower).

## 2026-12-17 a8/streams32: call traces of v5.0.0-alpha05 against the alpha07 candidate (f1a6a6674), why quicStreams32x64 and quicStreamPerRequest64 got slower; measurement only, no library change

Rows: `quicStreams32x64` (32 streams opened together, 64 B each with FIN, every echo read) and `quicStreamPerRequest64`, in-process client and server, JDK 25.
Rigs: Linux x86 desktop (CPUs 4-7, 3 interleaved rounds of 60 s windows with JFR `jdk.CPUTimeSample` at 2 ms, `/proc` per-thread CPU and context switches, kernel UDP counters, strace of the datagram sizes, timestamps in a copy of the harness) and an Apple-silicon laptop (4 interleaved rounds, JFR parks). Raw profiles are kept outside the repo.

**The slowdown is shared code, not Linux networking.** quicStreams32x64 p50 (median of rounds): Linux 706 -> 1035 us (+47%), laptop 308 -> 464 us (+51%); quicStreamPerRequest64 on the laptop 78 -> 101 us (+30%).
Less CPU, more time: CPU per op Linux 1329 -> 1061 us (-20%); voluntary context switches per op 59 -> 40; thread parks per op about 37 -> 25. So the work got cheaper and the path longer.

**Where the gap opens (one op as a timeline, medians of 4 runs, Linux, us from the start of the op).** Last write returned 201 -> 158 (opening is faster); last server first-read 485 -> 507 (the server has the first stream at 189 in the old and at 406 in the new: nothing overlaps any more); last echo read by the client 680 -> 1013. Split of the +333 us: start -43, middle (last write to last server read) +65, end (last server read to last client FIN) +311. On the laptop the end leg is 88% of the gap. The server needs 60 us (Linux, 115 us laptop) between echoing the data and seeing the client's FIN in the new version, 0 in the old: the FIN arrives one loop turn after the data, per stream, on both ends (the read's give-back schedules the stream's read inbox as a queued operation, `CoreReceiveStream.giveBack -> ReadLend.settle -> ReadInbox.schedule -> placed`, about 130 us of CPU per op inclusive). Not proven by an experiment (see below).

**Experiment, handlers on the worker pool (scratch build, `HandlerChoice` default read from a system property, never committed).** Linux p50, 4 interleaved rounds each: old 706 [688-726], new 1039 [983-1136], new with Workers on both ends 891 [827-942] (a second build 930 [835-1024]); with JFR on 727 / 1014 / 862. Laptop: 308 / 464 / 418 for quicStreams32x64 and 78 / 101 / 90 for quicStreamPerRequest64. So handler placement is 30-45% of the gap (-100 to -150 us Linux, -46 us laptop, -11 us on the single-stream row), as predicted from the timeline (it takes the serial run of 32 steps off the loop: end leg 506 -> 362). The rest, 160-190 us Linux, stays. The end leg with Workers is still 362 against 195 in the old; ACK rule Immediate or AcrossTurns and send rule ByLoop on top of Workers change nothing (920-950 us), so neither the held ACK nor in-place sends explain it.

**Per thread, cpu us per op (Linux, /proc, mean of 3 rounds), old / new / new with Workers:** client loop + its handlers 549 / 448 / 687; server loop + handlers 518 / 353 / 626; harness workers 193 / 219 / 220; timer thread (`DefaultExecutor`, old only) 31 / 0 / 0. In the new version nothing runs on handler threads in Auto mode, so each loop is the serial path: 448 us of CPU on the client loop in a 1000 us op.
Biggest self-time increases in the new version (us per op, JFR): buffer wrapper chain of buffer 7.0.0-alpha07 (`unwrapFully`, `IoRun.setLimit`, `PooledBuffer.getCapacity`) 45-75 on the two loops (first touch of a pooled buffer per stream; a bimorphic 104-byte method, 7 of 24 inline sites refused as too large), `CombinedContext.get` +17 to +28, `PoolLifeCell.enter/leave` +20, `LongObjectMap.slotOf` +8 to +17, `PoolReports.runStep` +6. Decreases: `udpSend` -56, `connSend` -29, `pollerWait` -27, `connRecv` -17, handler-pool bookkeeping -30. Differential table by function (self and inclusive) is in the profile folder.

**The wire.** Linux kernel UDP counters per op (a GSO send counts once, a coalesced receive once): sends 45.2 old, 21.8 new, 72.7 new with Workers; receives 33.6, 46.6, 65.9. strace of the datagrams (timing disturbed, shapes only): both versions put one stream's packet (about 106 B) in each datagram; datagrams per sendmmsg 1.25 old, 3.1 new; ACK-only datagrams (under 70 B) per data datagram 0.12 old, 0.62 new. With Workers the new version sends 52% more and receives 76% more datagrams per op than the old and uses 19% more CPU; that is the unexplained part's footprint, but changing the ACK rule did not move the time. No qlog on alpha05 (none taken); no packet capture allowed on the rig.

**Allocation sites (B per op, from JFR allocation samples scaled to the harness's exact bytes per op), old -> new.**
- tcpBurst16 639,240 -> 691,450 (+8.2%): `BytesWritten` boxing +17.1k, `PendingWrite` (an `AtomicReference` each) +16.9k, `SuspendedWrite` +7.9k, `PackingWriter.write` continuation +7.8k, `rawSocketWrite` continuation +5.7k, `Outcome` +3.6k, `SeatChunks` +1.9k; the write path's lambda classes are renamed and equal.
- wireTcpBulk 171,154 -> 187,453 (+9.5%): `WriteResult.Wrote` +4.7k (`Wrote.of`, 8.8k sampled), `SeatDeadlines.writeWithin` lambda +6.1k and its continuation +9.0k, `ByteBufferTcpConnection.writeAny` continuation +9.3k, `DispatchedContinuation` +6.7k, `BytesWritten` +4.8k, `ChildContinuation` +3.8k; less: `Integer` boxing -6.1k, `TimedWrite` -4.5k. (A 3.6k `byte[]` is `LinkFailures.<clinit>`, one time.)
- HTTP/1.1 one connection 2,890 -> 3,090 (+6.9%): `ChildContinuation` +210, `ByteStreamLink.write` +112, `BodyStream.readEach` +102, `SeatTcpConnection.write` +93, `PackingWriter.write` +77, `SeatChunks.lendable` +74; less: `AtomicInteger` -177, `CancellableContinuationImpl` -142.

**JVM and natives.** Kotlin 2.4.21 (old) against 2.5.0 (new): not separated (no build with the other compiler). Deoptimisations: 312 old, 238 new in the first 15 s, all class/array checks in startup; inlining output shows the same counts of refusals overall (3.3k and 3.7k "too large"). Natives are not a false alarm in the old's favour: both are rustc 1.95, `opt-level=3`, one codegen unit; the old library was built with the `qlog` feature and without LTO, the new one without qlog and with fat LTO and `panic=abort` (the build file measures that at +10% bulk, +26% 64 B echo). If anything the natives favour the new version.

**Not explained:** 160-190 us of the Linux gap with handlers on workers (the end leg, per-stream read hand-back and FIN turn, more datagrams); the per-stream cost on a single stream (quicStreamPerRequest64, 23 us on the laptop, where the new version has 1 park per op against 10: not lost parallelism but a longer chain of loop turns). Next step to prove or remove it: deliver the peer's FIN with the data read when it is already known, or let a block's give-back run the next read in the same turn, then re-run the timeline (server first-read to server FIN should go from 60 us to about 0).

## 2026-12-17 b1/interceptors: `TransportConfig.withInterceptor` on dials, QUIC stream opens, HTTP/3 requests and WebTransport session opens

Off: a config with no interceptor has the chain `Interceptors.None`; every entry point checks it once and runs the open itself, with no wrapper object and no extra suspension (the check is a reference compare in a function that tail-calls the open). The existing allocation gates (`:tcp:jvmAllocationTest`, `:quic-quiche:coreAllocationTest`, `:http3:http3AllocationTest`, `:http:jvmAllocationTest`) pass unchanged.
On, a pass-through interceptor on one dial (`DialInterceptorAllocationTest`, Mac JVM, JDK 25, calling thread, smallest of 8 windows, around a dial that answers at once): 496 B (the call, its attempt, one chain layer, the answer box, the boxed `Outcome`). Per read, write, packet or chunk: nothing, by construction: the interceptor is not on those paths. Not measured: a speed A/B (one comparison per release on the assembled branch), Android, Native, Node.
## 2026-12-17: TCP frame callback (`receiveFrames`), the echo on the connection's own thread

One 64-byte echo over loopback, one connection, JDK 25, `DecodePlacementAb` (arm `tcp-recv`: suspend `receive(codec)` and
`write`; arm `tcp-cb`: `receiveFrames(ViewCodec) { value, reply -> reply.trySend(value, codec) }`). Seven interleaved rounds, the
three cells rotated each round, 20,000 warm-up and 40,000 timed echoes per cell. Median (min to max). Evidence only: the full
speed comparison is the release's.

| cell | p50 us | p99 us | client CPU us/op | server CPU us/op |
|---|---|---|---|---|
| a8/assemble, tcp-recv | 43.5 (37.0 to 54.5) | 126.8 (88.7 to 290.1) | 18.6 (14.8 to 23.2) | 42.5 (33.1 to 55.0) |
| this branch, tcp-recv | 46.2 (38.3 to 60.5) | 134.3 (101.0 to 401.5) | 20.1 (17.6 to 25.5) | 46.8 (40.0 to 61.6) |
| this branch, tcp-cb | 31.0 (23.0 to 35.3) | 83.5 (39.3 to 117.0) | 19.3 (12.7 to 21.1) | 9.2 (6.4 to 9.9) |

The callback takes the server's CPU per echo from about 43 to 9 us (4.6x less) and p50 from 44 to 31 us. The suspend path is
unchanged by this work (its two rows overlap within the spread). Allocation: the loop thread allocates 0 B per echo over 2000
echoes, under C2 and under C1 (`TcpLoopCallbackAllocationTest`).

## 2026-12-18 b2/suspend-on-loop: a suspend frame handler that runs on the connection's own thread until it suspends (prototype)

`handleFrames(ViewCodec) { value, reply -> ... }` with `TcpFrameHandler.onFrame` a `suspend fun`, started on the loop thread
with one reusable completion per connection; design and reasoning in `socket-design-drafts/suspend-handler-on-loop-2026-12-18.md`.

Allocation on the loop thread per echo (`TcpSuspendHandlerAllocationTest`, smallest of 8 windows of 2,000 echoes, C2 / C1):
quick callback 0 / 0; suspend handler calling no suspend function 0 / 0; suspend handler whose last call is `reply.send` (returns
`Unit`, a tail call) 0 / 0; `send` then more code 48 / 48 (the handler's state-machine continuation, allocated at entry);
a `suspend (T, TcpReply) -> Unit` lambda 0 / 48 without a suspend call (its per-call copy, removed by C2 escape analysis only) and
48 / 48 with one; a handler that yields every frame 112 / 112. Rejected on the way: the standard library's
`startCoroutineUninterceptedOrReturn` on a function reference costs 24 B a start (`wrapWithContinuationImpl`); the JVM start
calls the reference's `Function2.invoke` directly (`HandlerStart.jvm.kt`).

CPU and latency (`DecodePlacementAb`, JDK 25, Mac Studio loopback, one connection, 64 B frame, 7 interleaved rounds of five
cells rotated, 20,000 warm + 40,000 timed echoes per cell, load average 10 to 17 from other agents; median (min to max)):

| arm | p50 us | p99 us | server CPU us/op | client CPU us/op |
|---|---|---|---|---|
| tcp-recv (worker) | 50.3 (42.0 to 91.9) | 147.1 (102.5 to 709.1) | 46.0 (42.4 to 95.6) | 20.7 (18.8 to 36.7) |
| tcp-cb (quick callback) | 32.3 (23.1 to 41.1) | 71.9 (35.5 to 183.7) | 8.9 (6.6 to 14.1) | 16.9 (11.5 to 32.4) |
| tcp-susp (tail send) | 30.0 (24.9 to 73.1) | 102.8 (66.5 to 1114.3) | 8.4 (8.2 to 16.8) | 17.7 (14.0 to 42.4) |
| tcp-susp-more (send, then more) | 34.0 (23.6 to 81.9) | 99.5 (67.1 to 495.5) | 9.8 (6.9 to 20.5) | 19.7 (13.0 to 52.7) |
| tcp-susp-yield (suspends every frame) | 44.1 (36.0 to 46.3) | 104.2 (92.6 to 231.3) | 32.5 (29.1 to 45.2) | 20.2 (17.3 to 27.1) |

The suspend handler that does not suspend matches the callback in server CPU and p50. Its p99 medians are higher in this
loaded run (overlapping ranges); to repeat on a quiet machine before it ships.

The 0 B tail `send` row needs our build's `-XXLanguage:-WrapContinuationForTailCallFunctions`. A handler compiled with Kotlin
2.5's default (as in a user's build; local experiment, not committed) gets `TailCallAsyncStackTraceEntryKt.wrapContinuation`
with an `Object[6]` before the tail call: still 0 B under C2, 40 B under C1 (lambda forms 88 B under C1).

## 2026-12-18 (b3): the one suspend frame handler (`receiveFrames`), `send` never fails, adaptive reply buffer

`TcpFrameCallback` is deleted; `receiveFrames(codec) { value, reply -> }` takes the suspend `TcpFrameHandler`. `send` returns `Unit`
and never fails (no `ReplyTooLarge`); `send(value, encoder)` and the new `send(maxBytes) { buffer -> }` write straight into the
reply buffer; `send(bytes)` copies up to 4,096 bytes into it and writes larger ones from where they are, in one gather behind what
is queued, returning once the socket took them. The reply buffer is adaptive (1 KiB, doubling when a pass found it full, fitted to a
single reply that needs more, halving after 256 quiet passes; cap `maxReplyBytes`, 64 KiB by default). A suspended handler continues
where the awaited operation completed: a resumption from the connection's loop thread is posted to the loop, any other goes to a
worker (`ResumeWhereItCompletes`, one `onLoopThread()` check in the dispatcher).

**Copy threshold (4,096 bytes).** `DecodePlacementAb` arm `tcp-reply` (64 B request, N-byte reply of the caller's own buffer), JDK 25,
Mac Studio loopback, 5 interleaved rounds per size, 20,000 warm + 30,000 timed, load average 8 to 14. Two builds: copy everything up to
the cap, or write everything from where it is. Median server CPU us/op (copy | gather): 1 KiB 6.9 | 7.5, 2 KiB 7.4 | 6.9, 4 KiB 6.9 | 7.2,
8 KiB 8.0 | 7.1, 16 KiB 8.2 | 7.8, 32 KiB 9.8 | 9.3; p50 23.3 to 28.5 us for both, equal within the spread. The two cross between 4 and
8 KiB, so up to 4,096 bytes is copied and above it is written from where it is (which also keeps a big reply from growing the buffer).

**Allocation on the loop thread (`TcpSuspendHandlerAllocationTest`, smallest of 8 windows of 2,000 echoes; C2 lane `:tcp:jvmAllocationTest`
/ C1 lane `:tcp:jvmAllocationC1Test`; the tail-`send` row in the C1 lane is 0 B only because our build sets
`-XXLanguage:-WrapContinuationForTailCallFunctions`; a user's Kotlin 2.5 default build adds 40 B there, see tailcall-wrap-cost-2026-12-18):**

| shape | C2 B/echo | C1 B/echo |
|---|---|---|
| handler calls no suspend function (`trySend`) | 0 | 0 |
| `reply.trySend(32.bytes) { buffer -> }` (direct write, no suspend) | 0 | 0 |
| last call `reply.send(value, encoder)` (tail) | 0 | 0 |
| last call `reply.send(32.bytes) { buffer -> }` (direct write, tail, lambda captures nothing) | 0 | 0 |
| `send` then more code (continuation) | 48 | 48 |
| `suspend` lambda through a handler, no suspend call | 0 | 48 |
| handler that yields every frame (resumes on the loop now) | 488 | 928 |

**CPU and latency vs today's callback (`DecodePlacementAb`, one connection, 64 B echo, 20,000 warm + 40,000 timed, 7 rounds, the
cells rotated each round; Base = a8/assemble `tcp-cb` (quick callback), New = this branch; median (min to max); load average 10 to 14,
other agents building and measuring, so the ranges are wide and bimodal: a run is either about 23 us p50 / 12 us client CPU or about
55 us / 45 us, whatever the arm):**

| arm | p50 us | p99 us | server CPU us/op | client CPU us/op |
|---|---|---|---|---|
| Base tcp-recv (worker loop) | 39.4 (36.7-99.0) | 104.8 (82.6-509.3) | 38.2 (32.3-133.9) | 16.7 (14.4-49.3) |
| Base tcp-cb (today's callback) | 24.1 (23.0-52.9) | 66.0 (33.4-240.2) | 6.9 (6.5-15.1) | 13.4 (11.5-42.4) |
| New tcp-recv | 49.9 (36.8-101.5) | 350.5 (70.9-497.4) | 73.8 (31.4-127.0) | 28.9 (14.0-48.2) |
| New tcp-try (`trySend`) | 35.3 (23.3-58.5) | 118.6 (43.3-269.5) | 11.3 (6.7-15.9) | 26.4 (11.9-44.1) |
| New tcp-susp (tail `send`) | 23.9 (22.8-56.6) | 42.7 (32.0-244.4) | 6.7 (6.4-15.6) | 12.4 (11.2-43.5) |
| New tcp-direct (direct-write tail `send`) | 24.5 (23.2-59.3) | 122.9 (33.0-243.3) | 8.0 (6.5-16.3) | 16.1 (11.4-43.1) |
| New tcp-susp-more (`send`, then more) | 24.3 (24.1-57.3) | 74.7 (60.6-278.8) | 7.7 (7.0-15.6) | 15.9 (13.5-44.5) |
| New tcp-susp-yield (yields every frame) | 39.1 (35.9-88.0) | 96.2 (66.1-318.3) | 13.3 (11.7-36.0) | 14.9 (13.3-48.4) |

A second run of only Base tcp-cb, New tcp-try and New tcp-susp, 7 rounds interleaved, load 9 to 17: p50 23.5 (23.2-36.5) / 28.1
(22.6-78.9) / 23.5 (22.5-26.6); server CPU 6.6 (6.4-12.5) / 10.1 (6.4-19.7) / 6.7 (6.4-10.1). Every fast-mode run of `tcp-try` equals
the callback's (p50 22.6 to 24.3 against 23.2 to 23.5); its medians are higher only because 4 of its 7 runs fell in the slow mode.
The code on the hot path of `tcp-try` and today's callback is the same call. To be confirmed on a quiet machine.


## No-copy TCP send A/B on Apple (2026-12-19): REJECTED, keep copying (v1, BIASED: superseded by v2 below)

Owner-gated step 1 of the zero-copy storage design (rule: continue only if no-copy wins at 64 KiB or more). Prototype and raw rows:
`benchmarks/native/nocopyab/` (`nocopy_ab.c`, `run_ab.sh`, `summarize.py`, `results-laptop-2026-12-19.jsonl`); not part of the Gradle build, never published.

**What was measured.** The laptop (MacBook Pro, macOS, load average 2.8 to 3.8 from the owner's idle apps, nothing of ours running), loopback
TCP, Network.framework. It is a plain C program, not Kotlin/Native: the send path under test is the C shim's call
(`nw_connection_send` of a `dispatch_data_t`, USER_INITIATED connection queue, no_delay), and Kotlin/Native adds nothing to it. Arm A (copy) is today's
`dispatch_data_create(.., DISPATCH_DATA_DESTRUCTOR_DEFAULT)`. Arm B (no-copy) hands a pooled buffer to `dispatch_data_create` with a destructor
block that stamps the release time and returns the buffer to the pool (32 buffers, mutex + semaphore, so not the lock-free list the design
wants). Both arms: at most 16 sends outstanding, the source is refilled with the next message's pattern before every send. The receiver is a
second process that checks every byte (message m, word j = (m+1)*K1 ^ (j+1)*K2, any region split). CPU = getrusage of the SENDER process (all
Network.framework threads included) per MB sent, the receiver's CPU is separate. Round trip = one message of the size out, the same size
echoed back, timed per exchange (warm-up 10%), receiver always copies. 7 interleaved rounds (copy, nocopy, copy, nocopy, ...), median (min to max).

| size | metric | copy | no-copy | no-copy vs copy |
|---|---|---|---|---|
| 64 B | bulk MB/s | 14 (13-14) | 11 (10-11) | -22% |
| | sender CPU ms/MB | 144 (143-149) | 234 (231-236) | +62% |
| | RT p50 / p99 us | 38.9 (38.5-39.1) / 49.2 (47.9-51.2) | 41.8 (41.5-42.9) / 50.5 (49.9-51.9) | +2.9 us / +1.3 us |
| | destructor latency p50 / p99 us (bulk; RT) | | 86.9 / 588.6 ; 12.0 / 17.3 | peak in flight 32 (pool-bound); 1 |
| 1 KiB | bulk MB/s | 207 (205-211) | 162 (160-164) | -22% |
| | sender CPU ms/MB | 9.37 (9.32-9.52) | 15.13 (15.07-15.22) | +61% |
| | RT p50 / p99 us | 39.6 (39.4-40.0) / 48.5 (47.6-52.3) | 43.3 (43.1-43.5) / 51.5 (50.4-52.6) | +3.7 us / +3.0 us |
| | destructor latency p50 / p99 us (bulk; RT) | | 90.5 / 588.3 ; 12.0 / 16.8 | peak 32 (pool-bound); 1 |
| 64 KiB | bulk MB/s | 6917 (6717-6996) | 6220 (6059-6338) | -10% |
| | sender CPU ms/MB | 0.271 (0.270-0.277) | 0.345 (0.338-0.353) | +27% |
| | RT p50 / p99 us | 71.0 (70.5-72.1) / 83.3 (82.7-84.3) | 74.1 (73.3-75.1) / 84.4 (83.3-86.0) | +3.1 us / +1.1 us |
| | destructor latency p50 / p99 us (bulk; RT) | | 163.2 / 201.8 ; 16.8 / 21.1 | peak in flight 19 (19-22); 1 |
| 1 MiB | bulk MB/s | 8214 (8130-8322) | 8219 (8069-8421) | +0.1% (noise) |
| | sender CPU ms/MB | 0.099 (0.096-0.110) | 0.087 (0.079-0.101) | -12% |
| | RT p50 / p99 us | 436.5 (435.8-439.3) / 466.4 (461.4-468.0) | 422.0 (418.5-423.9) / 448.0 (439.4-470.9) | -14.5 us / -18.4 us |
| | destructor latency p50 / p99 us (bulk; RT) | | 1989 / 2143 ; 90.4 / 110.7 | peak in flight 17 (17); 1 |

**Verdict: the rule fails. No-copy loses at 64 KiB (-10% throughput, +27% CPU per MB, +3.1 us per round trip), so the design stops here and sends keep
copying.** It only draws level or slightly ahead at 1 MiB (same throughput, -12% CPU/MB, -3% round trip), and that gain is small next to the loss below it.
Why it loses: at 64 KiB a memcpy is about 1-2 us, less than the destructor machinery's fixed cost (stamp, lock, return to the pool, a dispatch hop
to the global queue, about 5 us per message in this prototype); a lock-free return list would shave some of that but not the dispatch hop. Network.framework
also holds the buffer for a long time under load: the release came 160 us (64 KiB) to 2 ms (1 MiB) after the send in bulk, so a connection needs about 16-32 buffers
in flight to keep the window full (peak 17-22 at 64 KiB and 1 MiB), a real memory cost per busy connection; an idle request/response connection needs 1.

**Integrity.** All 112 runs of the rounds plus 24 extra runs with the destructor overwriting every released buffer with 0xDD and a 4-buffer pool
(constant reuse, 6.9 GB checked) had 0 bad bytes at the receiver and 0 at the client's echo check. The buffer was never reused before its destructor.

Not measured (rule stopped the work): UDP receive memcpy vs `dispatch_data_apply`; Linux SEND_ZC; JVM.

## No-copy send A/B v2 on Apple (2026-12-19): fair copy arm, 5 no-copy variants; only large messages gain, and little

Supersedes the entry above, which is BIASED against no-copy: (1) its copy arm refilled ONE hot 64 KiB scratch buffer each send while the no-copy arm cycled 32 pool
buffers (2 MiB working set), (2) every no-copy send paid a Block_copy'd destructor, a mutex in the hot path and in the destructor, a timestamp, and a hop to the
global DEFAULT queue, (3) the receiver verified every byte and could be the bottleneck. Harness `benchmarks/native/nocopyab/nocopy_ab.c` (v2), `run_ab2.sh`,
`summarize2.py`, raw rows `results-v2-laptop-2026-12-19.jsonl` (`run_ab.sh`/`summarize.py` belong to the v1 harness at ed5d56e15).

**Arms.** All arms cycle the SAME ring of source buffers in the same order (working set 8 MiB; 20 MiB at 1 MiB), refill each buffer with the message pattern before every send.
`copy` = today (`dispatch_data_create` DEFAULT, connection on USER_INITIATED global queue). `copysq` = copy with the connection on a serial queue (the fair baseline for `bc`).
`a` = the v1 no-copy (Block_copy per message, mutex, global queue, timestamp). `bq` = per-message destructor on a dedicated serial queue, atomic flag return, no timestamp.
`bc` = same, and the connection itself on that serial queue. `slab` = one 2 MiB region (4 MiB at 1 MiB messages) wrapped ONCE with one destructor, every message a
`dispatch_data_create_subrange` view, region returned when all views are released, 4 (5) regions. `free` = fresh malloc'd buffer per message + `DESTRUCTOR_FREE` (no block, no pool).
Receiver (timed runs) checks the first and last 8 bytes of each region in place so it is not the bottleneck; integrity runs check every byte. Laptop, loopback TCP,
Network.framework, plain C (same call as the shim). Sender CPU = getrusage of the sender process (all NW threads) per MB. 7 interleaved rounds (arm order rotated per round),
median (min-max); round 7 ran at load 18 (owner apps), visible only in the min-max tails. Percentages are against `copy`.

memcpy alone (us, median): 64 B 0.002 | 1 KiB 0.009 (ring 0.013) | 64 KiB 0.50 hot / 0.84 cycling the ring | 1 MiB 11.4 hot / 13.8 ring. `dispatch_data_create` copy: 0.026 / 0.047 / 0.96 / 13.9.
Per-message block destructor create+release: 0.15-0.21 us; subrange view: 0.02-0.035 us. A 64 KiB message costs about 10 us end to end, so the copy is at most 8% of it, at 1 MiB about 13%.
Over loopback the kernel copies on send regardless, so these are the ceiling of what hand-over can save.

| 64 B | MB/s | sender CPU ms/MB | RT p50 us |
|---|---|---|---|
| copy | 14 (13-14) | 145 (144-156) | 39.1 |
| copysq | 17 (+27%) | 116 (-20%) | 38.8 |
| a | 11 (-21%) | 238 (+64%) | 42.2 |
| bq | 10 (-22%) | 229 (+58%) | 42.8 |
| bc | 16 (+22%) | 122 (-16%) | 38.0 |
| slab | 14 (0%) | 146 (+1%) | 38.9 |
| free | 13 (-1%) | 147 (+1%) | 39.0 |

| 1 KiB | MB/s | sender CPU ms/MB | RT p50 us |
|---|---|---|---|
| copy | 202 (86-209) | 9.64 (9.36-19.8) | 39.8 |
| copysq | 258 (+28%) | 7.73 (-20%) | 39.4 |
| a | 168 (-17%) | 14.99 (+55%) | 43.4 |
| bq | 161 (-20%) | 14.62 (+52%) | 43.5 |
| bc | 257 (+28%) | 7.82 (-19%) | 38.5 |
| slab | 209 (+4%) | 9.31 (-3%) | 40.0 |
| free | 206 (+2%) | 9.43 (-2%) | 39.8 |

| 64 KiB | MB/s | sender CPU ms/MB | RT p50 / p99 us |
|---|---|---|---|
| copy | 6592 (5883-6769) | 0.287 (0.282-0.313) | 66.5 / 76.9 |
| copysq | 6654 (+1%) | 0.288 (0%) | 64.5 / 77.3 |
| a | 5697 (-14%) | 0.383 (+33%) | 66.8 / 76.8 |
| bq | 5646 (-14%) | 0.380 (+32%) | 66.8 / 77.4 |
| bc | 6770 (6352-6959) (+3%) | 0.267 (0.264-0.284) (-7%) | 67.5 / 77.9 |
| slab | 6670 (6262-6800) (+1%) | 0.268 (0.261-0.281) (-7%) | 67.6 / 77.7 |
| free | 6639 (+1%) | 0.272 (-5%) | 68.0 / 78.8 |

| 1 MiB | MB/s | sender CPU ms/MB | RT p50 / p99 us |
|---|---|---|---|
| copy | 10242 (8990-10378) | 0.138 (0.137-0.154) | 308.8 / 329.3 |
| copysq | 10167 (-1%) | 0.140 (+1%) | 308.5 / 336.4 |
| a | 10907 (+6%) | 0.118 (-14%) | 297.6 / 318.4 |
| bq | 10904 (+6%) | 0.119 (-14%) | 297.1 / 317.2 |
| bc | 11048 (9912-11432) (+8%) | 0.112 (-19%) | 296.0 / 314.5 |
| slab | 11024 (9486-11291) (+8%) | 0.114 (-17%) | 295.9 / 317.0 |
| free | 11350 (+11%) | 0.113 (-18%) | 292.9 / 312.0 |

Destructor latency (separate runs with timestamps): per-message destructors fire 95-105 us (bq) / 56-59 us (bc) after the send at 64 B-1 KiB, 170-210 us at 64 KiB, 1.9-2.0 ms at 1 MiB;
slab regions are held until their last view completes (0.56 ms at 64 KiB, 2.3 ms at 1 MiB, 12-230 ms at 1 KiB-64 B where a region holds 2000-32768 messages), so small messages cannot recycle a region quickly.

**Receive side** (server process CPU per MB, sender = copy arm; `apply` = `dispatch_data_apply` regions checked in place, `memcpy` = copy each region into a pooled buffer first, today's pattern):

| size | apply MB/s | apply server CPU ms/MB | memcpy MB/s | memcpy server CPU ms/MB |
|---|---|---|---|---|
| 64 B | 13 | 93.7 (90.5-100) | 14 | 92.0 (89.8-105) |
| 1 KiB | 205 | 6.06 | 206 | 6.06 |
| 64 KiB | 6572 | 0.189 (0.187-0.277) | 6702 | 0.176 (0.171-0.229) |
| 1 MiB | 10146 | 0.110 (0.107-0.121) | 9835 | 0.118 (0.114-0.125) |

No difference up to 64 KiB (the spread is receive-callback batching, not the copy; the full-verify receiver even used less CPU at 64 KiB because slower consumption coalesces receives).
At 1 MiB apply saves 7% receiver CPU and 3% throughput, about the memcpy cost (12-14 us of a ~100 us message).

**Integrity.** Timed runs: 0 bad bytes across all 392 runs. Integrity runs (16 per variant, a/bq/bc/slab/free, bulk and round trip, every byte checked both ways, destructor overwrites the buffer or whole slab
with 0xDD, 4-buffer pool / 2 slabs so every buffer is reused constantly, 4.59 GB each): 0 bad bytes. `free` cannot poison (the library frees); it relies on the receiver check only.

**Verdict.** The first result was mostly harness bias: against the FAIR copy arm, `slab` and `bc` are not slower, they win modestly. But the rule "wins at 64 KiB or more" is only barely met:
- At 64 KiB slab gives -7% sender CPU/MB (non-overlapping ranges) and +1% throughput (inside noise), RT latency +1 us (slightly worse, noise-level). The ceiling there is the memcpy cost, 5-8% of a message.
- At 1 MiB slab gives -17% CPU/MB, +8% throughput, -4% RT. Real, but it is the size where a copy is 13% of the work.
- Per-message destructors on a separate queue (`a`, `bq`) LOSE at 64 KiB (-14% throughput, +32% CPU) and below: the dispatch hop per message is the cost, not the block. Queue choice matters more than the block: `bc` (destructor on the connection's own serial queue) wins, but serializing the connection also moved 64 B-1 KiB numbers by +/-25% for the copy arm (`copysq`), so that is a threading effect, not no-copy.
- `free` (malloc + `DESTRUCTOR_FREE`, no pool, no block) is as good as slab (+1%/-5% at 64 KiB, +11%/-18% at 1 MiB), so most of the win is available without any pool or destructor block when the message is a one-shot allocation.
- 64 B and 1 KiB: no variant beats copy (slab/free within +/-4%); keep copying small messages.

Recommendation (data, not a decision): no-copy is worth carrying forward only as slab-style pooled regions with refcounted views, used for messages >= 64 KiB, and the gain is 7% CPU at 64 KiB and 17% at 1 MiB, bounded by memcpy. It is NOT a reason for a public API change on its own. The API shape slab implies is close to buffer 7's `retain()`: a pooled region whose release runs when the last retained view is dropped, the transport hands `dispatch_data_create_subrange` views of it to NW, and the region goes back to the pool in the (single, per-region) destructor; never one destructor block per message. Receive-side no-copy (`dispatch_data_apply` over regions) is worth only at 1 MiB (-7% CPU) and needs retained region lifetime, so it is not worth it either.

## 2026-12-19: TCP allocation gates red locally (b3/tcp-alloc-c1)

- `:tcp:jvmAllocationC1Test` was in no CI lane (every other module's C1 gate is in build-linux.yaml's Linux JVM list); added `:tcp:jvmAllocationC1Test` there.
- C1 red (Mac): `TcpLoopCallbackAllocationTest` and five `TcpSuspendHandlerAllocationTest` cases, 175,648 to 176,000 B over 2000 echoes (88 B/echo). Cause: the C1 task was not in `probeFreeTasks`, so it ran with `-ea` (kotlinx.coroutines debug mode: `CoroutineId.updateThreadContext` builds a thread-name StringBuilder/String per resume, JFR `jdk.ObjectAllocationSample` top frames) and the flight ring on. Not production code: `jvmAllocationTest` always set `kotlinx.coroutines.debug=off`. Fix: the task is probe-free (ring off, spill off, debug off). After: 0 B over 2000 echoes, all 40 gates green.
- `ConnectShapeAllocationTest` red in a full run (laptop, alien; Mac passed by 27 B): not test-order state, a stable offset. Per-thread split: the whole difference is on the calling thread (Test worker 34,235 vs 33,163 B per connect), none on the loop. `TcpConnection.connect` is held by no owner; the block form is held by the standalone owner (OwnedTcp, place, end signal ~700 B). Same-owner comparison: long-lived 36,760 vs block 37,229 B per connect = ~470 B for the block itself. The gate now compares like with like; the 1,024 B limit is unchanged and the 1.3 KB NonCancellable wrapper would still fail it.

## 2026-12-20 b4/alloc-trim: two small allocation increases found by the alpha09 comparison, named and trimmed (a10/assemble `604ebddb0` -> this branch)

**Rig.** Mac Studio (not pinned, `nice -n 5`, JDK 25 FFM, loopback), each tree's own JMH jar (`:benchmark-jvm:mainBenchmarkJar`), `-f 1 -wi 3 -i 4..5 -r 1s -prof gc`, runs interleaved (p1 b1 a10 f1 order rotated), JMH lock held. B/op is `gc.alloc.rate.norm`; the sites come from JFR `jdk.ObjectAllocationSample` (throttle 100000/s, stack depth 32), C2 and `-XX:TieredStopAtLevel=1` (a sample's class share is noisy by about 50 B per class between runs, so sites are named by class and by the commit diff, and the number is the JMH one). Jars: p1 = `c798f10eb` (parent of the first bad TCP merge), b1 = `014634a97`, a10 = `604ebddb0`, f1 = this branch's fix, q0 = `5d5dc085d`, q1 = `75d7223b6`.

**1. TCP echo / burst: the second atomic on every write (first bad merge `014634a97`, commit `60ae72ae6`).** The message rule added `PendingWrite.gaveUp = AtomicInt(...)` beside `state = AtomicInt(...)`. A `kotlin.concurrent.atomics.AtomicInt` is a `java.util.concurrent.atomic.AtomicInteger` on the JVM (16 B), and a write that has to wait is one object per operation (`TimedWrite` in `SeatDeadlines.writeWithin:138`, `SuspendedWrite`, group members); an echo makes two. No lost escape analysis: the C1 run (no EA) shows the same bytes as C2, so these are real objects: a pending write was 104 B (`PendingWriteAllocationTest`), now 88 B. The state (2 low bits) and the give-up (next 2 bits) share one atomic word; every move of the state is a short compare-and-set loop that keeps the other bits. Still present on a10 (a10 echo 64 B 2779..2813 against p1 2733..2778): the A5 halves kept `PendingWrite` as it was.

| row (B/op) | p1 (before 60ae72ae6) | b1 (014634a97) | a10 604ebddb0 | f1 (fix) |
|---|---|---|---|---|
| TCP echo 64 | 2736 2733 2757 2778 | 2806 2779 | 2801 2795 2813 2779 2812 | 2734 2743 2734 |
| TCP echo 1024 | 2778 2767 2806 2767 | 2815 2810 | 2812 2815 2833 2849 2849 | 2803 2810 2766 |
| TCP burst 16 | 809 804 799 808 | 830 820 | 827 826 828 832 831 | 804 804 806 |

Median echo 64: p1 2745, a10 2801, f1 2734 (-67 B, -2.4%); burst: a10 828, f1 804 (-24 B, -2.9%). f1 is at the level before the regression (spread of each side is about 25 B).

**2. QUIC stream per request (first bad merge `75d7223b6`, b3/quic-owner).** On this rig q0 5980 5981 6191, q1 6074 6073 6226, a08 6053..6060, a09 6088 6088 6199, a10 5957 6005 6160 (C1 JFR run: q0 6053, q1 6136, a10 6047). q1 is +83..93 B over q0 (about +1.5%, not the +116..190 the alien run showed; the alien JVM is a different CPU and compile pace); **a10 is back at the q0 level** (-6 B in the deterministic C1 run), so alpha10's rewrite (A3 halves) already removed it and nothing is left to fix. At q1 the classes that grew in the C1 sample (noisy, +-50 B): `ReadHold$Waiting` +68, `ReadInbox` +62, `Deadline$Within` +51, `CoreSendStream$sendHeld$1` +43, `CoreQuicConnection$openStreamBlock$2` +51, `DispatchedCoroutine` +37; the stream's own `CoreReceiveStream` moved from `PublicStreams.both:86` to `:102` (same object, one new line). No gate was tightened for this row: a10 is not above the old level.

**3. Core QUIC stream read, 208 B per read: named, not trimmed.** (The WebTransport neutral-read work found it: every core read parks on the connection's loop in `ReadLend.park`, even when bytes are there, because only the loop may touch quiche.) Objects of one read, `http3AllocationTest` lane (C2) and the C1 lane (identical, 83200 B per 400 reads, so none is escape analysis): the suspend frame of `InPlaceReads.takeWaiting` (~48 B), `DispatchedContinuation` from `raw.intercepted()` (~40 B), `ReadHold.Waiting` (40 B, pinned by `ReadHoldLayoutTests`), the kotlinx `InvokeOnCancelling` node of the caller's job watch (~32 B), and the lambda `{ _ -> cancelledAt(epoch) }` (24 B). Making `Waiting` its own watch handler removes the lambda and measured 208 -> 192 B (Waiting grows to 48 B), but `CoreDefaultsCheck --rules=all` refuses it (kotlinx's handler type is `(Throwable?) -> Unit`: rule N nullable, W lateinit, I fun interface, T): backed out, nothing kept. What is left to trim is not local: the loop hop itself (the read is answered on the loop's thread, so the caller suspends), the dispatcher wrapper and the job's node.

**Gate added:** `PendingWriteAllocationTest` (a pending write at most 88 B; 104 B with the second atomic).

## 2026-12-20: alpha09 candidate (a9/assemble `4948712b2`) against v5.0.0-alpha08 (`bb8b782ee`), JVM, one comparison for the release

**Question:** is the assembled a9 branch slower than the published alpha08 on the shipped JVM paths (TCP, TCP+TLS, QUIC, UDP, HTTP/3, allocation)?

**Method.** Each tree's own JMH jar (`:benchmark-jvm:mainBenchmarkJar`, JDK 25 FFM, loopback, `-f 1 -wi 3 -i 5 -r 1s -prof gc`), 6 rounds per side, interleaved with the side order alternating (a08 a09, a09 a08, ...). A round is one JMH run of every combination, so a noisy minute lands on both sides. Per metric: median and [min..max] over the 6 rounds. A side is called slower or faster only when its range lies wholly outside the other side's range; otherwise "noise". Every table row below is that rule; the delta is median against median.
- Rigs: **alien** (the Linux the box's ssh lands on, which is WSL2: one JVM and one to a few loopback connections per benchmark, nothing connect-heavy, so the 10 ms WSL bind cost does not enter the per-op numbers), benchmark lane (`flock ~/prepush/bench.lock`, `taskset -c 4-11`, JDK 25). The box was shared with other agents' gates on the gate lane (1-minute load 0.4 to 12.7 before a round), so absolute latencies are about 4x the Mac's and wide; **Mac Studio**, `nice -n 5`, every round through `scripts/bench-guard.sh` (no `Runner.Worker` overlap), load 3.9 to 30.5 before a round from other agents, no CPU pinning, so its p50s are bimodal (about 32 us or about 90 us) and its ranges are wide.
- Same JMH benchmark sources as each tree ships (TCP echo, TCP codec, gathered write, burst, QUIC long-lived / per request / bulk). Alpha08 has no UDP or HTTP/3 JMH benchmark, so two scratch benchmarks were written once per API (the old `UdpSocket.bind(host, 0)` / `withHttp3Server` shape and the owner shape) in scratch copies of both trees (not committed): a UDP echo of one datagram, and one HTTP/3 GET over a held connection to an in-process server, response of 0 and 16 KiB. TLS is `TcpGatheredRoundTrip` with `tls=true` (both ends over TLS, the harness certificate).
- HTTP/3 body read: both trees read it with `body.readEach { skip }` (no copy). A first harness read the body the way each tree's consumer API says (`readFullBody()` on alpha08, `body.readAll(64 MiB) { it.copy() }` on a9): that variant is 12.4 KB vs 29.7 KB B/op for a 16 KiB body (+140%), because `readAll` copies each chunk once as it arrives (an HTTP/3 body's bytes are its stream's own) and the shown `copy()` copies it again; it is the cost of that call shape, not of the transport, and it is in the raw files (`h-*`).
- Raw: JMH JSON and logs of every round, both rigs, are in the scratchpad of this run (`perf09-agent/alien-out`, `studio-out`, `bisect*`); not in the repo.

**Result: no latency or throughput metric is slower or faster outside both spreads, on either rig.** Every p50, p99 and throughput row is "noise" (p99 rows are in the raw tables and are all noise too). What is outside both spreads is allocation per operation, a few percent more on a9 on TCP, QUIC per request and HTTP/3; read the B/op rows.

**alien** (median [min..max] over 6 interleaved rounds):

| metric | unit | alpha08 median [min..max] | alpha09 median [min..max] | delta | verdict |
|---|---|---|---|---|---|
| QUIC bulk 16 MiB  | B/op | 32687 [25470..38675] | 28335 [20372..39759] | -13.3% | noise |
| QUIC bulk 16 MiB  | MiB/s | 220.5 [198.1..232.7] | 218.5 [192.2..227.6] | -0.9% | noise |
| QUIC long-lived stream 1024 | B/op | 927.3 [912.9..1074] | 955.8 [932.8..966.9] | +3.1% | noise |
| QUIC long-lived stream 1024 | p50 us | 164.5 [139.8..274.4] | 165.6 [150.8..172.3] | +0.7% | noise |
| QUIC long-lived stream 64 | B/op | 925.1 [906.4..1048] | 956.8 [936.8..1000] | +3.4% | noise |
| QUIC long-lived stream 64 | p50 us | 170.2 [156.2..296.4] | 168.6 [157.2..195.6] | -1.0% | noise |
| QUIC stream per request  | B/op | 6043 [6027..6141] | 6177 [6155..6196] | +2.2% | REGRESSION |
| QUIC stream per request  | p50 us | 208.4 [186.1..296.4] | 224.1 [198.1..250.4] | +7.6% | noise |
| TCP burst (16 msgs) 16 | B/op | 685.0 [683.9..697.3] | 710.4 [708.9..723.8] | +3.7% | REGRESSION |
| TCP burst (16 msgs) 16 | ops/s | 1218686 [751131..1302894] | 1187266 [694781..1295465] | -2.6% | noise |
| TCP codec echo 262144 | B/op | 5322 [5016..5437] | 5401 [5022..5642] | +1.5% | noise |
| TCP codec echo 262144 | p50 us | 1226 [894.0..1866] | 953.9 [916.5..1525] | -22.2% | noise |
| TCP codec echo 56 | B/op | 1635 [1621..1652] | 1622 [1620..1628] | -0.8% | noise |
| TCP codec echo 56 | p50 us | 200.4 [146.4..268.3] | 145.9 [142.6..156.9] | -27.2% | noise |
| TCP codec echo 65536 | B/op | 3482 [3444..3628] | 3454 [3190..3532] | -0.8% | noise |
| TCP codec echo 65536 | p50 us | 399.6 [385.0..612.4] | 389.4 [378.4..619.5] | -2.6% | noise |
| TCP gathered write+echo 1 KiB,plain | B/op | 2217 [2211..2237] | 2242 [2233..2268] | +1.1% | noise |
| TCP gathered write+echo 1 KiB,plain | p50 us | 153.5 [141.1..209.9] | 153.3 [126.7..247.8] | -0.1% | noise |
| TCP gathered write+echo 1 KiB,TLS | B/op | 22947 [22944..22978] | 23062 [23046..23106] | +0.5% | REGRESSION |
| TCP gathered write+echo 1 KiB,TLS | p50 us | 287.7 [267.3..289.3] | 299.8 [276.0..501.2] | +4.2% | noise |
| TCP gathered write+echo 64 KiB,plain | B/op | 2623 [2552..2693] | 2695 [2607..2790] | +2.7% | noise |
| TCP gathered write+echo 64 KiB,plain | p50 us | 275.2 [266.8..290.8] | 276.0 [271.4..409.1] | +0.3% | noise |
| TCP gathered write+echo 64 KiB,TLS | B/op | 64509 [63648..64692] | 64646 [63955..65217] | +0.2% | noise |
| TCP gathered write+echo 64 KiB,TLS | p50 us | 389.6 [377.9..409.1] | 377.6 [362.5..566.8] | -3.1% | noise |
| TCP echo 1024 | B/op | 2801 [2792..2841] | 2852 [2843..2879] | +1.8% | REGRESSION |
| TCP echo 1024 | p50 us | 155.3 [136.2..203.0] | 144.1 [130.9..232.4] | -7.2% | noise |
| TCP echo 64 | B/op | 2770 [2760..2778] | 2823 [2813..2832] | +1.9% | REGRESSION |
| TCP echo 64 | p50 us | 151.2 [132.6..170.0] | 148.6 [141.8..193.0] | -1.7% | noise |
| HTTP/3 GET body 0 | B/op | 10657 [10492..10690] | 10953 [10811..11048] | +2.8% | REGRESSION |
| HTTP/3 GET body 0 | p50 us | 301.8 [287.7..342.5] | 402.9 [288.8..538.6] | +33.5% | noise |
| HTTP/3 GET body 16384 | B/op | 12688 [12606..12755] | 12755 [12542..13017] | +0.5% | noise |
| HTTP/3 GET body 16384 | p50 us | 428.5 [399.9..625.7] | 436.0 [374.8..867.3] | +1.7% | noise |
| UDP echo 1024 | B/op | 1666 [1663..1687] | 1664 [1662..1677] | -0.1% | noise |
| UDP echo 1024 | p50 us | 155.4 [137.0..262.7] | 149.2 [138.5..208.9] | -4.0% | noise |
| UDP echo 64 | B/op | 1664 [1661..1671] | 1666 [1658..1684] | +0.1% | noise |
| UDP echo 64 | p50 us | 145.4 [137.7..156.2] | 155.6 [122.1..249.1] | +7.0% | noise |

**Mac Studio** (same rows; only the verdict column matters here, the ranges are wide because the machine was shared):

| metric | unit | alpha08 median [min..max] | alpha09 median [min..max] | delta | verdict |
|---|---|---|---|---|---|
| QUIC bulk 16 MiB  | B/op | 12652 [12322..15741] | 14695 [13829..14765] | +16.1% | noise |
| QUIC bulk 16 MiB  | MiB/s | 754.9 [489.7..1061] | 837.5 [469.2..1201] | +10.9% | noise |
| QUIC long-lived stream 1024 | B/op | 855.2 [820.8..885.7] | 861.7 [828.1..894.5] | +0.8% | noise |
| QUIC long-lived stream 1024 | p50 us | 72.5 [41.9..104.1] | 66.3 [44.1..96.3] | -8.5% | noise |
| QUIC long-lived stream 64 | B/op | 820.4 [812.3..942.5] | 847.8 [819.2..905.7] | +3.3% | noise |
| QUIC long-lived stream 64 | p50 us | 44.6 [41.9..63.8] | 51.0 [41.0..127.9] | +14.5% | noise |
| QUIC stream per request  | B/op | 6014 [5981..6078] | 6182 [6096..6286] | +2.8% | REGRESSION |
| QUIC stream per request  | p50 us | 85.1 [79.6..177.9] | 179.1 [82.7..258.0] | +110.4% | noise |
| TCP burst (16 msgs) 16 | B/op | 803.7 [796.9..809.5] | 827.0 [814.7..831.1] | +2.9% | REGRESSION |
| TCP burst (16 msgs) 16 | ops/s | 197485 [93014..284139] | 238670 [178808..273618] | +20.9% | noise |
| TCP codec echo 262144 | B/op | 4957 [4763..5165] | 4819 [4775..5061] | -2.8% | noise |
| TCP codec echo 262144 | p50 us | 463.1 [261.4..1358] | 269.3 [259.1..666.6] | -41.8% | noise |
| TCP codec echo 56 | B/op | 1602 [1588..1632] | 1598 [1589..1622] | -0.3% | noise |
| TCP codec echo 56 | p50 us | 55.2 [36.4..125.3] | 43.2 [37.2..101.0] | -21.9% | noise |
| TCP codec echo 65536 | B/op | 3015 [2965..3052] | 2993 [2991..3035] | -0.7% | noise |
| TCP codec echo 65536 | p50 us | 191.7 [87.0..232.2] | 84.2 [77.8..181.0] | -56.1% | noise |
| TCP gathered write+echo 1 KiB,plain | B/op | 2185 [2178..2250] | 2211 [2203..2231] | +1.2% | noise |
| TCP gathered write+echo 1 KiB,plain | p50 us | 34.7 [31.5..191.0] | 34.6 [32.0..74.6] | -0.4% | noise |
| TCP gathered write+echo 1 KiB,TLS | B/op | 22667 [22428..22872] | 22498 [22422..22668] | -0.7% | noise |
| TCP gathered write+echo 1 KiB,TLS | p50 us | 79.4 [42.4..121.1] | 60.4 [39.0..103.7] | -24.0% | noise |
| TCP gathered write+echo 64 KiB,plain | B/op | 2227 [2186..2273] | 2223 [2206..2268] | -0.2% | noise |
| TCP gathered write+echo 64 KiB,plain | p50 us | 80.3 [47.2..261.1] | 73.0 [38.5..133.6] | -9.1% | noise |
| TCP gathered write+echo 64 KiB,TLS | B/op | 64592 [63521..65607] | 64923 [63711..65796] | +0.5% | noise |
| TCP gathered write+echo 64 KiB,TLS | p50 us | 164.7 [111.2..545.8] | 191.4 [119.0..275.5] | +16.2% | noise |
| TCP echo 1024 | B/op | 2768 [2764..2804] | 2833 [2810..2891] | +2.3% | REGRESSION |
| TCP echo 1024 | p50 us | 33.2 [32.1..79.5] | 67.8 [31.8..108.9] | +104.0% | noise |
| TCP echo 64 | B/op | 2741 [2730..2775] | 2799 [2778..2834] | +2.1% | REGRESSION |
| TCP echo 64 | p50 us | 32.3 [31.6..86.3] | 38.9 [31.3..104.3] | +20.2% | noise |
| HTTP/3 GET body 0 | B/op | 10658 [10587..10693] | 10997 [10935..11337] | +3.2% | REGRESSION |
| HTTP/3 GET body 0 | p50 us | 97.9 [88.1..119.4] | 100.5 [94.6..343.0] | +2.7% | noise |
| HTTP/3 GET body 16384 | B/op | 12470 [12423..12492] | 13000 [12846..13164] | +4.3% | REGRESSION |
| HTTP/3 GET body 16384 | p50 us | 130.1 [128.6..140.3] | 147.8 [135.2..202.2] | +13.6% | noise |
| UDP echo 1024 | B/op | 1646 [1640..1664] | 1647 [1640..1661] | +0.0% | noise |
| UDP echo 1024 | p50 us | 38.3 [34.7..90.4] | 39.7 [35.6..86.1] | +3.5% | noise |
| UDP echo 64 | B/op | 1646 [1640..1663] | 1653 [1640..1661] | +0.5% | noise |
| UDP echo 64 | p50 us | 38.0 [35.4..91.6] | 40.7 [35.8..93.7] | +6.9% | noise |

**Allocation gates** (`:tcp:jvmAllocationTest`, `:tcp:jvmAllocationC1Test`, `:io`, `:sans-io-call`, `:http1`, `:udp`, `:http3`, and the quiche core's `coreAllocationTest`, run niced on the Mac Studio, `--tests '*Allocation*'`): a9 `4948712b2` all green: tcp 61 + 40 (C1), io 11, sans-io-call 7, http1 3, udp 3, http3 13, quiche core 161, 0 failures. alpha08: tcp 52 + 31, udp 2, the others the same counts, 0 failures. A grep of the allocation tests' diff between the tags shows no limit constant raised. The gates assert limits, not B/op, so the B/op above comes from `-prof gc`.

**Regressions and their bisected causes.** All are allocation per operation, deterministic across both rigs (ranges do not overlap on either), and small.
1. **TCP echo +47 to +53 B/op (+1.8 to +2.3%), TCP burst +25 B/op (+3.7%)**: first bad merge `014634a97` (`b3/write-message-rule`, its commit `60ae72ae6` "Message rule on writes: NotEncoded, deadline before any byte, finish after cancel"). Bisected on the first-parent merges with 4 forks per commit on alien: alpha08 2770 / 2800 (TcpRoundTrip 64 B / 1 KiB) and burst 695; fork point `e8d9683c1` 2770 / 2828 / 684; `b44eb8ebb` (owner-core) 2769 / 2795 / 685; `c798f10eb` (http-body-throws) 2767 / 2793 / 686; **`014634a97` 2817 / 2848 / 711**; a8 merge `750108488` 2831 / 2867 / 709; head 2817 / 2859 / 713. The merge changes the write hot path (`PackingWriter`, `NowWrite`, `ByteOutVerbs`, `WriteWithin`'s per-write `giveUpsWithBytesOut` read and `expiredSince`, the seat gather); which line allocates was not profiled. The same step probably carries the TLS gathered 1 KiB +115 B (+0.5%), not bisected.
2. **QUIC stream per request +116 to +190 B/op (+2.2 to +2.8%)**: first bad merge `75d7223b6` (`b3/quic-owner`, commits `91a2051bc` / `2e8e76713` "QUIC on the owner: connectQuic / bindQuic, close(Shutdown) / abort, QuicUnfinished, stream onThrow"; `PublicConnection` +300 lines, new `QuicOwned`, `QuicUnfinished`). Merges after the a8-merge point, scratch copy keeping only the QUIC benchmarks (the benchmark module does not compile between the owner merges): `5d5dc085d` 6048, **`75d7223b6` 6164**, `35d392eff` 6250, `4ad3931ba` 6181, head 6232 (alpha08 6042; threshold 6135). The HTTP/3 GET (+340 B at 0 B body, +2.8 to +3.2%) runs on one QUIC stream per request and probably follows from this step; it was not bisected (the harness needs a rewrite per API era). QUIC long-lived +3% B/op and the QUIC bulk row are inside their spreads.
Neither is a speed regression, and neither exceeds a gate. Not fixed here (measurement only). Whether the 47 B and 116 B are real objects or a C2 escape-analysis flip (the alloc gates depend on C2, see the 2026-12-07 entry) needs an allocation profile at `60ae72ae6^` and `60ae72ae6`.

**Not measured:** Android, Apple native / Network.framework, Kotlin/Native Linux (knbench), Windows, JS, TCP server CPU against Netty, many-connection scaling, wire links (TB5, 2.5 GbE), netem delay tests, 0-RTT / resumption. HTTP/3 and UDP numbers come from scratch harnesses written for this comparison, one per API era, and compare the two trees only against each other.

## File stream read-ahead (a11, JVM)

100 MB stream, page cache, Studio: 4087 -> 7415 MiB/s with one chunk read ahead after two reads in sequence (`withContext(IO)` around the whole file: 18,766). The 2x target was dropped: 7.4 GiB/s is faster than the disk or network behind it. Cost: one more chunk of memory per open file being streamed. The POSIX and Node engines keep plain reads (one chunk per hop) for now.

## Datagram contract v2 and the shared datagram loop (a11/datagram-v2, 2026-12-22)

M-series Mac Studio (macOS 27.2, JDK 25), other work running beside it, so only the spread of interleaved rounds is comparable.
Benches: `LinkHotPathBench`, `SharedLoopBench` in `:udp`'s `jvmTest` (`bench` package). "Before" is the assembled branch without contract v2 (47b0bd546).

**Hot path of a link**: one 1200-byte datagram sent and received on loopback, batches of 32, the thread's CPU time, processes in turn.

| engine | before, ns (min / median / max) | after | bytes before | bytes after |
|---|---|---|---|---|
| qnet (`sendmsg_x`, `recvmsg_x`), 15 rounds each | 9658 / 11075 / 17370 | 10238 / 11077 / 13744 | 0 | 0 |
| JDK channel, 15 rounds each | 11235 / 13728 / 21363 | 10433 / 13713 / 21338 | 0 | 0 (24 when first measured, fixed, see below) |

No difference in CPU, with the interface, hop limit and scope in every record (send record 56 to 72 bytes, receive record 64 to 80).

**Many machines, each with a socket, on few threads** (fixed, pre-touched 1 GiB heap; a thread each is what every session held before):

| machines | loops | threads | heap | resident growth outside the heap | echo on one of them, loop CPU per datagram | bytes |
|---|---|---|---|---|---|---|
| 1 | 1 | 1 | 0.2 MiB | 11 MiB (first use of the libraries) | 17.4 to 17.8 us | 0 |
| 100 | 100 | 100 | 2.1 MiB | 25 MiB | 15.7 to 16.9 us | 0 |
| 100 | 1 | 1 | 0.8 MiB | 10 MiB | 17.4 to 18.2 us | 0 |
| 5000 | 5000 | 5000 | 93 MiB | 709 MiB (growing heap, so heap included) | 15.7 to 16.0 us | 0 |
| 5000 | 4 | 4 | 27 MiB | 29 MiB | 19.2 to 19.5 us | 0 |
| 5000 | 1 | 1 | 27 MiB | 26 MiB | 16.2 to 16.8 us | 0 |
| 5000, JDK channel | 1 | 1 | 32 MiB | 8 MiB | 19.6 to 20.1 us | 3.5 to 4 (the selector's boxed descriptor) |

A waiting machine costs 5.5 KiB of heap and no datagram memory: the loop's machines share one inbox, and a send block is held only while its
datagrams wait for the socket. What the busy one pays does not depend on how many wait.

**Received datagrams from many peers** (bytes per datagram at 100 / 1,000 / 10,000 peers, with and without C2): qnet 0 / 40 / 40 before, 0 / 0 / 0 now.
JDK channel 120 / 224 / 216 before, 144 / 144 / 144 now, and 0 for a peer that keeps sending. The 144 are `Inet4Address` 24, `InetAddressHolder` 32,
`InetSocketAddress` 16, its holder 24, and two 4-byte arrays of 24 each: the JDK's own and the copy it gives out.

**Opening a connected qnet link** (JVM, 20 opens a round, taken in turns): 6.9 to 9.9 ms before, 0.43 to 0.63 ms now. With the host busier (load average 86)
the open before the change took 46 to 113 ms. The time was `NetworkInterface.getByInetAddress`, asked at every open for a payload limit QUIC never reads,
one connect after another on its setup thread: a 100 % busy thread and `NeverSent` after 10 s in the 64- and 1,024-connection tests under load. The limit is
now read when it is first asked for, with one qnet call. Whoever does ask shares one read of the
interface table with every other link (100 links asking at once: 1 read, was 100), on the JDK engine for the whole process. On the JDK engine a refused
send (port unreachable, a full queue) read the table on the loop as well; now only a refusal of its size can.

Rejected: a table of sender keys per link (it is what grew with the peers); reading IPv4 bits from `Inet4Address.hashCode()`, which would save the second
array but is not promised by the JDK. Found on the way: the JVM specialises the handle of a native call once, on the calling thread, after a number of calls
(47 KB under `Invokers.maybeCustomize`), so an allocation gate over FFM judges the cheapest warmed round and not the last one.

Rejected (2026-12-22): a route probe that only connects, to save one of the two binds of a QUIC dial (the probe's, and the connection's own socket). Under
WSL2 (kernel 6.18) the whole machine does about 92 UDP binds a second, one after another: 10.8 ms each for one process, 21.8 for two, 43.1 for four, 86.5 for
eight, and a connect without a bind takes 0.01 ms. That is all of the 85 to 235 ms a loopback dial takes there; the handshake is 2 to 5 ms. But the JDK's
channel binds by itself inside `connect`, so it needs a change in the native code and a probe through that engine, and the cost was only seen under WSL2.
Worth another look if a Linux that is not WSL2 shows a bind of milliseconds.

**Not measured:** Linux, Android, Kotlin/Native, Windows, a real network, thousands of machines that are busy at once.

## Library waits on the clock they are given (`Clock.within`, a11/clock-deadlines)

**HTTP/2 client exchange on a warm connection** (`Http2AllocationTest`, JVM, process clock, fake network): 3616 B on the newest a11/assemble, 3632 B with
`Clock.within`: +16 B per exchange, the pin stays at 3632 B. The cause is one spilled field in each of two continuations (`awaited` and the head wait); the
timer itself is the same `withTimeoutOrNull` as before on the process clock, written into the inline function so nothing wraps the block. The late branch of
the slot wait is its own function (it had added 16 B more while it sat inside `awaited`).

Found on the way: the gate had measured on a `VirtualClock`, which no user has. On a clock other than the process's the wait costs about 190 B more per exchange
(`coroutineScope`, the claim and the clock's one-shot instead of the dispatcher's timer), so the gate now measures on the process clock; the other allocation gates
of http, http2, http-json and tcp pass at their pins on both.

Rejected: raising the pin; a nullable answer for an elapsed budget (a block that returns null is a block that returned null).

**Not measured:** a real timer firing under load, Linux and Android.

## Files: `:file` against the system calls, java.nio, Node and tokio (b5/a12-files-on-loop)

`./gradlew :benchmark-file:fileCompare`: one process for each platform's contenders, rows interleaved, the order turning with the round; the C loop makes the
same system calls on the caller's thread and is the ceiling. **Provisional:** the macOS machine was busy with other work, Linux ran in a virtual
machine (ext4 on a virtual disk; 3 of 7 rounds disturbed). One file, median p50 in us, caller a coroutine:

| | C loop | `:file` | best candidate |
|---|---|---|---|
| Linux native, read 4 KiB / 64 KiB, cached | 0.5 / 6.6 | 26 / 35 | `preadv2(RWF_NOWAIT)` on the caller's thread 0.6 / 6.7 |
| Linux native, the same through the process's ring | | | asked from the ring's thread 1.4 / 8.2, from another 22 / 30 |
| Linux native, write 4 KiB / 64 KiB into the cache | 0.8 / 10.6 | 27 / 40 | a ring of its own 25 / 35, the process's ring 48 / 60 |
| macOS native, read 4 KiB / 64 KiB, cached | 0.5 / 4.6 | 33 / 41 | `pread` on a dispatch queue 3.3 / 8.0 (caller on `Dispatchers.Default`), `dispatch_io` 10 / 17 |
| JVM, read 4 KiB, Linux / macOS | 0.7 / 0.5 | 25 / 33 | `withContext(Dispatchers.IO)` 28 / 47 |
| Node, read 4 KiB, Linux / macOS | 1.3 / 1.5 (`readSync`) | 25 / 37 | `fs.promises` 29 / 39 |

Uncached reads of 4 KiB at random places, 32 files at once, Linux: C loop 32 MiB/s, `:file` 114, the process's ring 503 at a third of the CPU for each MiB.
macOS: C loop 49, `:file` 153, queue 508.

**A message store's records** (300 B). 64 in one operation, no sync: one append each 1.8 to 3 ms (64 hand-overs), one gather append 35 to 60 us (C: 5 to 10). One
record alone with a sync, C loop, `None` / `Ordered` / `Flushed`: macOS native 1.6 us / 0.3 ms / 3.6 to 4.4 ms; Linux 0.2 us / 1.4 ms / 1.4 ms; three Android phones (API 36 and 37, f2fs, a
plain C program) 2 to 3 us / 0.11 to 0.59 ms / 0.12 to 0.56 ms. The JVM and Node on a Mac pay for `Ordered` what `Flushed` costs. `Ordered` is cheaper than
`Flushed` only on Apple native.

**Reading:** the hand-over to another thread and back is the cost, not the disk and not the engine behind it, so a ring that is asked from another thread wins
nothing on a cached read. Worth building: cached reads where they are asked for and misses on the ring (Linux), a dispatch queue as the lane (Apple).

Rejected: io_uring for writes (ext4 hands a buffered write to a kernel thread: 25 us even with nothing around the ring) and for `fsync` or a linked write and
`fsync` (the drive's 1.4 ms is nearly all of it: the lane is 0 to 11 % above C on synced groups, linked entries up to 6 %); `dispatch_io` (slower than `pread` on a
queue in every cached row, and it brings memory of its own to copy out of); another engine on the JVM.

**Apple's lane on a dispatch queue (built).** The same `pread` and `write`, the lane's bound and order as before, its threads a global queue's instead of
`Dispatchers.IO`'s. Medians, busy machine (15 to 24 cores used by others), before from the run above. Caller on `Dispatchers.Default`:

| macOS native, p50 | before | after | C loop |
|---|---|---|---|
| read 4 KiB / 64 KiB / 1 MiB, cached | 33.5 / 41 / 112 us | 1.6 / 5.6 / 48 us | 0.5 / 3.0 / 39 us |
| write 4 KiB / 64 KiB | 48 / 61 us | 10 / 11 us | 3.2 / 7.9 us |
| 64 records of 300 B, one append each | 3.7 ms | 0.52 ms | 0.25 ms |
| CPU for each MiB, read 4 KiB | 8.6 ms | 0.9 ms | 0.13 ms |

A caller on a thread of its own that sleeps meanwhile (`runBlocking`) still pays for its own wake: 20 us [14..50] against 33 us [33..43], within noise.

**Linux reads where they are asked for, and the ring for what is not in memory (built).** `preadv2(RWF_NOWAIT)` first, on the caller's thread; what the
page cache does not hold goes to the ring the process's sockets are on, at most 64 at once, or, with no socket open, to the lane, now up to 32 threads
instead of 4. Linux desktop as above, 5 rounds, 2 disturbed:

| Linux native | before | after | C loop |
|---|---|---|---|
| read 4 KiB / 64 KiB / 1 MiB, cached, p50 | 26 / 35 / 156 us | 0.6 / 7.0 / 112 us | 0.5 / 7.0 / 109 us |
| in order, 64 KiB, uncached, p50 / MiB/s | 46 us / 953 | 4.3 us / 4161 | 4.3 us / 4510 |
| 4 KiB at random, 32 files, uncached, MiB/s | 114 | 370 on the lane, 539 beside an open socket | 34 |
| CPU for each MiB of those | 5.4 ms | 7.6 ms on the lane, 2.3 ms beside a socket | 2.5 ms |

Reads of many files by one caller thread give up parallel copies: 32 files, 64 KiB, cached, 6,729 MiB/s on the lane before, 5,368 on that one thread now, at 62 %
of the CPU.

**Do these reads hold up the sockets on that ring?** An operation that does nothing, sent round the ring again and again while 256 or 64 readers ask for uncached
bytes (`ring-delay`), p50 / p99: alone 21 / 52 to 66 us; 64 readers 46 to 62 / 195 to 215; 256 readers 111 to 120 / 312 to 354. With 24 writers that keep the drive's
own queue full, 47 to 53 / 226 to 231 with 64 readers: a slow drive adds nothing, the number of answers a turn does, hence the bound of 64. The longest single
wait of a run was 3 to 11 ms with readers and 1 to 15 ms without.

**And large reads?** The kernel copies the bytes of a read on the ring's thread, whether they were in the cache or come from the drive. Reads through `:file` while the
same operation goes round (`ring-delay-large`, 8 cores, 2 rounds of 2 passes each side, ranges over them), p50 / longest, and what was read:

| readers | before | at most 256 KiB on the ring at once | read, MiB/s, before / after |
|---|---|---|---|
| none | 20 to 23 us / 0.5 to 8.6 ms | 20 to 42 us / 2.1 to 21.8 ms | |
| 1 of 256 MiB, cached | 32 ms (in one pass 0.1, p99 58) / 98 to 170 ms | 21 to 31 us / 1.2 to 11.1 ms | 7,300 to 7,700 / 7,000 to 7,700 |
| 8 of 4 MiB, cached | 3.5 to 4.1 ms / 15 to 18 ms | 4 to 7 us / 2.8 to 7.3 ms | 7,600 to 9,100 / 25,700 to 49,900 |
| 64 of 1 MiB, uncached | 5.5 to 6.1 ms (in one pass 0.05) / 13 to 34 ms | 4 to 20 us / 10 to 17 ms | 350 to 580 / 2,400 to 3,300 |
| 64 of 64 KiB, uncached | 294 to 329 us / 5 to 11 ms | 44 to 54 us / 5.5 to 9.2 ms | 450 to 500 / 1,300 to 2,000 |

A read that finds no room goes to the lane's threads, which copy side by side. 64, 128 and 256 KiB were the same within the spread; 256 leaves room for all 64 reads of
4 KiB.

Rejected: `IOSQE_ASYNC`, which keeps the ring's thread out of the read altogether: three times the CPU for each MiB (5.1 ms against 1.5) and the same tail.

**A file over a TCP connection and back** (`fileCompare`, rows `ToSocket` and `FromSocket`; the peer is a C thread, the same for all; an operation ends when the other
side has every byte). Linux desktop, 14 quiet rounds, VALID; median ms and CPU us for each MiB:

| Linux native | `sendfile` in C | read and write in C | `copy(file.reader(), socket)` | the same, each read handed to another thread and back |
|---|---|---|---|---|
| 64 KiB to a socket | 0.19 / 501 | 0.20 / 589 | 0.24 / 1362 | 0.29 / 1854 |
| 1 MiB | 0.66 / 197 | 0.61 / 273 | 0.67 / 380 | 0.81 / 582 |
| 32 MiB | 17.2 / 182 | 13.9 / 299 | 14.6 / 387 | 14.7 / 430 |
| 32 MiB from a socket into a file | | 13.9 / 310 | 23.9 / 645 (larger and overlapping writes: the next section) | |

`sendfile` is not faster at any size here; from 1 MiB on it saves about half the CPU of `copy` (macOS, busy: no faster either, 21 to 41 % less CPU). What is left between
`copy` and the C loop is the socket's side for small files, and for a socket into a file the lane its writes go through, one 64 KiB chunk after the other.

**The One Billion Row Challenge over `:file`** (`benchmarks/onebrc`: buffer's solver, 1 MiB pieces that a free worker takes, 100 million rows, 2.5 GB, cached). With the same kind
of memory the reads cost what the mapping does; reading alone is 3 to 4 % of the CPU:

| | mapping | the mapping copied into our own memory | `:file` reads |
|---|---|---|---|
| Linux native, 8 workers | 1.27 s | 2.09 s (heap memory) | 1.31 s into native memory, 1.71 into heap memory |
| macOS native, 16 workers, busy | 0.76 s | | 0.72 s |
| JVM 25, Linux, 8 workers | 0.57 s | 1.24 s | 1.27 s |

So a mapping inside `:file` is not worth having. What the JVM loses, it loses on scanning the library's own memory (2.2 times the mapping's plain direct buffer) and not on reading:
the copied mapping is as slow. Put out of the cache first, Linux native: mapping 1.34 s, reads 1.81 s against 1.71 cached. The easy program, public API alone: Linux
native 4.0 s, JVM 1.24 s, macOS native 3.0 s.

**Android** has its own section below; the 639 us once written here came from a program without an app, back to back.

**Byte search** (`ReadBuffer.indexOf(byte)` on the JVM, a byte loop today) against a byte loop that turns to 8 bytes at a time after 16 or 32: up to 26 % faster on macOS from 200 bytes on,
19 % slower on Linux with heap memory at every length from 20 bytes to 4 KiB. Rejected: no switch wins or ties everywhere.

**Not measured:** bare-metal Linux, XFS and Btrfs (which may take buffered writes without a kernel thread), iOS, a quiet Mac, a real slow drive, TLS.

## A paced sender that wakes late (2026-12-23)

(Patch 0083, virtual time, 5 MB over a link of 0.4 MB/s for half a second and then 5 MB/s, wake-ups 1.2 ms late as on Android). quiche's pacer
never made up for the time it lost, so BBR took its own lateness for the link's rate:

| RTT | before | after | on-time wake-ups |
|---|---|---|---|
| 6 ms | 0.44 MB/s | 3.20 | 3.17 |
| 8 ms | 0.34 MB/s | 3.12 | 3.12 |
| 20 ms | 0.35 MB/s | 2.90 | 2.89 |
| 40 ms | 0.35 MB/s | 2.17 | 2.16 |

What is made up for is at most 10 ms. A sender held for 2 s (5 MB/s, 20 ms RTT, the ACKs waiting for it) sent 137 datagrams in its first millisecond back
without that bound and 38 with it; it sends 34 in 10 ms otherwise. The table was taken without the bound; with it, wake-ups up to 5 ms late still fill 70 % of the link or more (8 and 20 ms RTT). CUBIC is not paced by quiche at all.

## Recording a connection (2026-12-23)

**What a recorded datagram cost the loop that carried it.** Three transfers of 5 MB each way over loopback on a JVM (macOS, busy, 8 samples each, builds taking turns), CPU of the
client's loop thread, median (lowest to highest), and what it allocated:

| | not recorded | trace | trace and qlog |
|---|---|---|---|
| before | 57 ms (49 to 98), 1.4 MB | 122 ms (108 to 230), 127 MB | 165 ms (128 to 187), 127 MB |
| after | 56 ms (45 to 117), 1.4 MB | 59 ms (44 to 103), 3.2 MB | 62 ms (51 to 76), 3.2 MB |

Before, the loop made each datagram's hex text itself, and quiche wrote each qlog record (about three for a datagram) to the file with a `write` of its own. On a phone the loop's
thread used 7.4 to 11.9 s of CPU for 5 MB each way with both on and 2.0 to 2.4 s with neither; the upload fell from 3.2 to 4.2 MB/s to 0.44 to 1.06. Now the loop copies
the datagram into the trace's memory (8 MiB for the capture) and the record into the log's (512 KiB for a connection); a thread that gives way to the loops does the rest. What does not
fit is counted: at 200 MB/s, fifty times a phone's rate, about half of the qlog's records were lost. The phone was not measured again after the change.

Measured again once the memory was the capture's own and the delivery wrote at once when woken, on the same Mac with other work on it (6 samples each, every number about
twice as high as above, not recorded too): not recorded 129 ms (102 to 172), trace 129 ms (115 to 155), trace and qlog 138 ms (113 to 167).

## Files on Android, and a socket into a file on Linux (b5/a12-files-android)

    Perf: read 4 KiB cached, app's pace (one in 5 ms), caller on Default, speed-profile: slow phone 422 -> 32 us, second 197 -> 42 (kernel read on the caller's thread); clear
    Perf: the same back to back: 75 -> 5.9 us and 73 -> 1.8; clear. Append 300 B alone: 646 -> 622 and 456 -> 472; within noise
    Rig: two phones (kernel 5.15 / API 36, kernel 6.1 / API 37, f2fs), a release app (R8, not debuggable) in the foreground, screen on, on its cable, 28 to 31 C; three turns of old
    and new app, 5 rounds of 200 operations (67 with a pause) each; medians of the rounds [lowest..highest]; base c2af934b00

`benchmarks/android-app/file-compare.sh`. Read 4 KiB, cached, p50 in us, old engine -> new, and the channel on the caller's thread as the floor:

| | slow phone, back to back | slow phone, one in 5 ms | second, back to back | second, one in 5 ms |
|---|---|---|---|---|
| `verify`, Default | 106 -> 8.6 (4.4) | 584 -> 45 (28) | 99 -> 3.0 (3.5) | 327 -> 67 (37) |
| `verify`, main thread | 123 -> 8.5 (4.6) | 580 -> 39 (23) | 100 -> 2.6 (3.4) | 351 -> 67 (39) |
| `speed-profile`, Default | 75 -> 5.9 (4.5) | 422 [275..539] -> 32 [23..70] (22) | 73 -> 1.8 (3.3) | 197 [171..278] -> 42 [34..71] (33) |
| `speed-profile`, main thread | 86 -> 5.9 (4.7) | 444 -> 28 (22) | 71 -> 1.6 (2.8) | 215 -> 48 (32) |
| `speed`, Default | 71 -> 3.0 (3.5) | 375 -> 15 (18) | 76 -> 0.7 (2.8) | 195 -> 27 (27) |
| `speed`, main thread | 75 -> 3.0 (3.6) | 431 -> 15 (26) | 79 -> 1.0 (2.6) | 194 -> 24 (27) |

**Where the time went.** Compilation is 3 % of it at an app's pace (530 us not compiled, 513 all compiled; 9 rounds on the slow phone) and 20 % back to back (104, 81). The rest is
two threads woken, 250 us each on an idle CPU of the slow phone and 70 to 95 on the second; a hand-over with nothing to do costs 318 to 504 us.

**What the kernel says**, asked in an app: `preadv2(RWF_NOWAIT)` is let through by the seccomp filter for apps (bionic lists it since Android 9, a libc function came with 13).
f2fs and ext4 answer it; half of a range in memory answers that half, then EAGAIN; at the end of the file kernels 4.14 and 5.15 say EAGAIN, 6.1 and 6.6 say 0; shared storage
(FUSE, sdcardfs) says EOPNOTSUPP; kernel 4.4 ENOSYS. A buffered write that does not wait is refused by all (EINVAL on f2fs, EOPNOTSUPP on ext4), so appends keep the hand-over.

**How large a read in place?** On the main thread, one in 5 ms, slow phone / second, us: 4 KiB 39 / 28, 64 KiB 52 / 73, 128 KiB 96 / 137, 256 KiB 179 / 274, 1 MiB 739 / 787. 64 KiB stays under
0.1 ms, 1 % of a frame at 120 Hz.

**First calls** (a new process, main thread, open + read + close, 15 each, ms): slow phone old 71 [8..86], new 74 [11..83]; second 5.1 [2.2..46] and 7.3 [3.2..46]; the second call 3.6 -> 2.9 and
2.6 -> 1.4. The first is not faster and may be 1 to 2 ms slower. In about half the starts of the slow phone it waits some 70 ms for the main thread, which is busy with the start. The baseline
profile rules of `:file` changed the first call by nothing that shows (10.4 against 10.5 ms, 74 against 75), the second from 2.0 to 1.3 ms on the slow phone.

Rejected:
- A view of `Dispatchers.IO` as the lane: 530 -> 115 us on the slow phone for a caller on Default at an app's pace, but slower from the main thread on the second: 125 -> 165 back to
  back, 238 -> 295 paced. The way to the lane is what costs more there (49 -> 84 us), not the way back. When the app's own work holds all of `Dispatchers.IO` such a view still runs (122 us back to back; 679 from
  the main thread at an app's pace, a pool of its own 476), where a plain `withContext(Dispatchers.IO)` waits until that work ends.
- A lane thread that stays awake for 50 or 200 us: 81 -> 16 to 22 back to back, nothing at 5 ms, and it costs battery. A higher thread priority: nothing.
- `@FastNative` for the kernel's read: 1.6 to 2.7 us against 1.8 to 2.9, and the garbage collector would wait for the copy.
- 16 reads for one hand-over: 160 us back to back, 590 at an app's pace: worth it only for who knows the next 16 places. No API for it.

**A trap of this benchmark:** appends measured after reads looked 60 % slower with the new engine, since its reads no longer warm up the lane's code. Alone (`KIND=append`) they are the same.

**A socket into a file, native Linux** (32 MiB, median ms [range] / CPU us for each MiB; the desktop above, not quiet, 8 minutes interleaved; not built):

| | ms | CPU |
|---|---|---|
| read and write in C | 18.5 [15.7..33.3] | 468 |
| `copy`, 64 KiB, one after the other | 35.6 [28.2..62.2] | 1049 |
| 256 KiB writes, 1 / 2 / 4 on their way | 38.1 / 23.6 / 23.0 | 1344 / 1261 / 1320 |
| 1 MiB writes, 1 / 2 / 4 on their way | 28.6 / 21.8 / 22.0 | 1154 / 1180 / 1295 |
| 64 KiB writes, 1 / 2 / 4 on their way | 79.0 / 47.1 / 30.9 | 2242 / 2106 / 1937 |

"On their way" counts the one being filled from the socket. These gather into buffers of their own first, one copy more than `copy`. Two of 256 KiB take a third off the time for a fifth more CPU
and 512 KiB of memory; more in flight gives nothing. A single 64 KiB operation is the same with all of them (410 to 460 us).

**Not measured:** ext4 on a phone, a battery without its cable, Android 11 to 15, an app in the background, writes to shared storage.

### Files on Android, second round (b5/a12-files-android2): what the main thread is asked for, and what the first call costs

The cached read no longer asks the system for a size (a miss answers "missing" and the lane decides about the end, as native Linux does), and the library of the read is loaded where a file is opened, which is on the lane. Measured in an app (instrumented test, one new process per case, uncompiled code as after an install, both phones of the earlier section).

**First call of a process** (open, read 4 KiB, close, on the main thread; 30 new processes each, median, slow phone): the sum is 17.2 ms before and 21.0 ms after. The library load moved from the read (4.9 ms) to the open (9.5 ms to 17.2 ms): it costs more there, on the lane's thread, than on the main thread (the lane thread was seen to run on a slower core; not proven). So the earlier "1 to 2 ms slower" is not gone for the very first call of a process: it is 3.8 ms on the slow phone, and the second and third call are the same as before (5.4 and 5.3 ms against 5.2 and 5.4 ms, uncompiled). The other phone varies from 8 to 45 ms in the first call between processes and tells nothing finer. What changed is where the disk read happens: the main thread no longer does it.

**64 KiB in place on the main thread, one read in 5 ms, uncompiled** (800 reads, in microseconds):

| phone | p50 | p90 | p99 | max |
|---|---|---|---|---|
| slow | 175 | 342 | 468 | 1406 |
| second | 218 | 496 | 896 | 1287 |

p99 is under 1 ms on both, so `MOST_IN_PLACE` stays 64 KiB.

**64 KiB not in memory** (400 reads of holes in a 1 GiB sparse file, each once; this is the whole call, lane included, since the caller is suspended and not blocked): slow phone p50 1370, p99 2980; second phone p50 1580, p99 2700 microseconds. What the main thread pays for a miss is the one `preadv2` that answers EAGAIN, and no size call any more.

**Names against numbers in a replace** (JVM, Linux, strace of one replace): the JDK looked up the owner and group by name, which opened `nsswitch.conf` twice, `passwd` twice and `group` twice per replace; a replace now reads and gives them as numbers (`unix:uid,gid`; `android.system.Os` on Android) and opens none of them.

## A link's send budget counts the memory it holds (2026-12-23)

The budget of 256 KiB counts the empty rest of a filled run too (`PendingRuns`); messages of 5,500 bytes held 384 KiB of it before. `TcpPackingBench` (the bench is gone; it was removed with the always-on no-delay change, and is in `tcp/src/jvmTest/kotlin/com/ditchoom/tcp/bench/TcpPackingBench.kt` at commit `30a5260036`) with `modes=codec`, Linux, JDK 21, loopback, 8 CPUs, 2 s a cell; the same commit with and without the change, 6 pairs in turn, median (lowest to highest):

| message | writers | messages/s before | after | write calls per message before | after |
|---|---|---|---|---|---|
| 64 B | 1 | 35.7 M (34.5 to 36.3) | 35.1 M (34.0 to 36.3) | 0.001 | 0.001 |
| 64 B | 8 | 2.98 M (2.88 to 4.04) | 2.99 M (2.90 to 7.12) | 0.0015 (0.001 to 0.003) | 0.002 (0.001 to 0.004) |
| 5,500 B | 1 | 1.30 M (1.09 to 1.36) | 1.20 M (1.14 to 1.27) | 0.048 (0.047 to 0.048) | 0.066 (0.063 to 0.066) |
| 5,500 B | 8 | 824 k (677 to 857) | 764 k (701 to 822) | 0.072 (0.072 to 0.073) | 0.092 (0.091 to 0.096) |
| 64 KiB | 1 | 118 k (108 to 125) | 118 k (104 to 125) | 1.083 (1.073 to 1.089) | 1.075 (1.071 to 1.092) |
| 64 KiB | 8 | 70.1 k (66.4 to 79.5) | 74.2 k (64.4 to 75.1) | 1.137 (1.125 to 1.146) | 1.132 (1.127 to 1.140) |

Messages of 5,500 bytes pay for the true bound: 37 % and 28 % more write calls each, 8 % and 7 % fewer a second, where the ranges overlap. The others do not change beyond their spread. A larger budget only to win this back is refused; a message that goes on in the next run would leave no rest, and is not built.

## 2026-12-25 (rejected): quiche's pacer burst after idle (upstream 21ef07c)

Upstream refills the pacer's burst tokens when the flight drains without loss. Tried as a patch of ours, then taken out before a release: it works against
our own burst rule (0083). `PacerBurstTests.aLateSenderAndAPunctualOneShareALineWithAShallowQueue`: a sender whose timers are 5 ms late gets 39% of a shared
line with it and 49% without (floor 40%), on the Mac (FFM, JNI) and on Linux. `PacerAfterIdleVirtualTests` (20 ms round trip, 40 Mbit, 100 KB after 1 MB) takes
30 ms with BBR2 after 10 s idle and without the idle, measured without the patch: there was no loss of time for it to cure. To be looked at again when
quiche itself is updated, where the change comes along.

## 2026-12-25: plain TCP on native Linux, epoll against io_uring

`scripts/native-bench/ab.sh`, linuxX64 release binaries, loopback, 8 CPUs, 8 interleaved rounds of one process per benchmark and side (3 s warm-up, 5 x 1 s); medians, ranges in brackets. A is the commit before the switch (io_uring), B the commit with it (epoll). The machine was not idle (load 1.5 to 7.7, builds on other CPUs), so the ranges are wide.

| benchmark | io_uring | epoll | objects an op, io_uring | epoll |
|---|---|---|---|---|
| round trip 64 B, mean us | 196 (173 to 283) | 195 (175 to 280) | 96.4 | 32.2 |
| gathered round trip 64 B + 1 KiB, mean us | 207 (169 to 242) | 192 (158 to 258) | 108 | 38 |
| gathered round trip 64 B + 64 KiB, mean us | 327 (301 to 387) | 337 (312 to 432) | 116 | 41 |
| codec echo 56 B, mean us | 230 (186 to 274) | 231 (178 to 300) | 81.5 | 27.3 |
| codec echo 64 KiB, mean us | 1135 (1089 to 1432) | 1159 (1109 to 1287) | 157 | 88 |
| burst of 16 B messages, messages/s | 219 k (203 to 239) | 226 k (190 to 244) | 16.8 k | 16.2 k |
| bulk in 64 KiB writes, MiB/s | 2254 (1960 to 2295) | 2258 (1839 to 2297) | 5181 | 2053 |

No speed difference: the median of the eight paired rounds is 0.97 to 1.01 of io_uring in every row. The epoll engine makes a third to a half of the objects (the burst excepted, where the callers' coroutines are most of them), and the collector runs half to a third as often.

**The same for `UdpSocket`** (A: UDP on io_uring, B: on epoll; TCP on epoll in both; 8 interleaved rounds):

| benchmark | io_uring, mean us | epoll, mean us | epoll / io_uring in each round | objects an op, io_uring | epoll |
|---|---|---|---|---|---|
| echo 64 B, IPv4 | 167 (148 to 330) | 186 (151 to 343) | 0.88 to 1.39, median 1.02 | 76.4 | 48.2 |
| echo 64 B, IPv6 | 73.6 (57.6 to 88.9) | 72.8 (69.4 to 91.7) | 0.87 to 1.29, median 1.12 | 78.4 | 50.2 |
| one TCP and one UDP round trip at once | 237 (192 to 321) | 253 (202 to 478) | 0.88 to 1.28, median 1.08 | 153 | 127 |

Within the spread, but the pairs lean to epoll being a few per cent slower for a lone datagram back and forth: its receive that finds nothing arms the loop, and the receiver reads again once woken, where the ring's one operation brings the datagram along. A loop that reads for the waiting receiver, as it does for TCP, would save both; not built.

## 2026-12-26: a turn for the others of a thread before every 64th call answered at once

A read or a send that never has to wait gives its thread up before every 64th such call (`InlineRun`); the section after this one says where the turn is now. JVM 25 on Linux, loopback, 8 CPUs, interleaved rounds of one process per benchmark and side (3 s warm-up, 5 x 1 s); medians, ranges in brackets; "ratio" is the median of the paired rounds. The machine was not idle.

| benchmark | rounds | before | after | ratio | bytes an op, before | after |
|---|---|---|---|---|---|---|
| TCP round trip 64 B, mean us | 16 | 154 (138 to 226) | 154 (138 to 165) | 1.00 | 2040 | 2041 |
| TCP bulk in 64 KiB writes, MiB/s | 8 | 2338 (2144 to 2381) | 2325 (2269 to 2337) | 0.99 | 168.5 k | 168.2 k |
| UDP echo 64 B, mean us | 8 | 154 (138 to 161) | 152 (135 to 170) | 1.04 | 1616 | 1618 |
| QUIC round trip 64 B, mean us | 8 | 177 (163 to 182) | 181 (167 to 195) | 1.03 | 625 | 738 |
| QUIC bulk, MiB/s | 8 | 229 (225 to 249) | 227 (225 to 237) | 1.00 | | |

An earlier 8 rounds of the TCP round trip gave a ratio of 1.08, and the build before against itself gave 1.04 in 7: the spread of this machine. The TCP bulk row compares builds that also differ in the epoll work, which the JVM does not run. A read or a send that is answered at once still allocates nothing (the allocation gates). The QUIC round trip makes 113 bytes more an operation: 112 of them are the caller's own frame (64 B of `writeBounded` and two `Deadline.Within` of 24 B), which the JIT can no longer optimise away once a send can suspend; the library itself allocates nothing more (allocation samples of JFR on both sides). The 1.3 objects more an operation of the native TCP round trip are not profiled.

## 2026-12-26: the turn belongs to the calls: before a read, after a write's message, whatever answered it

Every read counts, also one of bytes that were held already, and a write's turn comes after its whole message. JVM 25 on macOS arm64, loopback, one read verb and one write verb of 64 B an end, 10 interleaved rounds with one process a round, side and kind, 5 x 20,000 round trips after 40,000; medians of the rounds' medians, ranges in brackets; "ratio" is the median of the paired rounds. The machine was not idle.

| benchmark | before | after | ratio | bytes a round trip, before | after |
|---|---|---|---|---|---|
| TCP round trip 64 B, p50 us | 22.6 (21.4 to 26.0) | 22.4 (21.6 to 38.8) | 1.00 | 480 | 480 |
| TLS round trip 64 B, p50 us | 26.8 (24.1 to 40.8) | 26.9 (24.6 to 38.8) | 0.98 | 7080 | 7080 |

Live heap of an idle JVM connection (`retainedMemoryTest`), bytes. "Without" is the build before there were any turns; the gates did not move.

| case | without | now | gate |
|---|---|---|---|
| TCP client | 3897 | 3906 | 3950 |
| TCP client, a read waits | 4615 | 4623 | 4670 |
| TCP server | 4576 | 4581 | 4630 |
| TCP server, a read waits | 5145 | 5153 | 5190 |
| TLS client | 9207 | 9215 | 9270 |
| TLS client, a read waits | 10091 | 10099 | 10160 |
| TLS server | 10346 | 10358 | 10410 |
| TLS server, a read waits | 10894 | 10905 | 10960 |
| session client | 9342 | 9351 | 9400 |
| session client over TLS | 15915 | 15928 | 15990 |

A counter object for each direction, and an owner of the socket made of three objects, had cost 14 to 38 bytes over those gates: the count is a field now, the owner is one cell that holds the socket itself, and two once-only flags share a cell.

## 2026-12-26: a UDP socket on epoll keeps its interest between two receives

Every wait of a receiver cost an `EPOLL_CTL_ADD` and a `DEL`. The socket is now watched edge triggered (`Reports.OnArrival`) and the interest stays for the next wait; an arrival nobody waits for drops it, so a socket nobody reads wakes its loop once. linuxX64 release binaries, 8 interleaved rounds, otherwise as above; objects an operation in the last columns.

| benchmark | before | after | ratio | objects before | after |
|---|---|---|---|---|---|
| UDP echo 64 B, IPv4, mean us | 164 (153 to 172) | 169 (153 to 175) | 1.01 | 48.2 | 48.2 |
| UDP echo 64 B, IPv6, mean us | 71.6 (69.8 to 74.9) | 59.9 (58.1 to 64.1) | 0.84 | 50.2 | 50.2 |
| one TCP and one UDP round trip at once, mean us | 203 (194 to 207) | 198 (188 to 214) | 0.97 | 122 | 124 |
| TCP round trip 64 B, mean us | 164 (162 to 178) | 166 (160 to 171) | 1.01 | 32.2 | 33.5 |
| TCP bulk in 64 KiB writes, MiB/s | 2346 (2316 to 2371) | 2339 (2055 to 2363) | 1.00 | 2125 | 2190 |

The IPv4 echo gained nothing. The TCP rows carry the turn before every 64th call, which is the one object more a round trip.

## 2026-12-28: one machine decides about a client's paths

Old = 527e08b927, new = cefeda1345. Mac, JDK 25, the machine busy with other builds.

| QUIC echo 64 B on one connection, 36 pairs, half of them with the sides swapped | old | new | ratio of a pair, median (middle half) |
|---|---:|---:|---:|
| mean, us | 107.6 | 124.0 | 1.01 (0.82 to 1.16) |
| median, us | 92.9 | 103.4 | 1.00 (0.87 to 1.22) |
| CPU per echo | | | 1.01 |
| allocated per echo, B | 691 | 691 | 1.00 |

The spread is about 15 %: a difference of a few percent would not be seen here. A first run of 9 pairs, always the old one first, read 1.08 (0.66 to 1.50).

| Kept by a client that moved four times, its server side included (200 clients, runs in turn) | old | new |
|---|---:|---:|
| live heap, B | 77,322 to 77,503 | 77,480 to 77,885 |
| native, B | 245,465 to 249,784 | 243,338 to 246,951 |
| sockets | 2 | 2 |
| native per further move, 1,600 moves on 8 clients, B | 180 and 449 | 179 and 475 |

About 100 B more heap a client are ends of paths (`PathEnd`). A further move leaves no object of ours behind on either side.

## 2026-12-28: a QUIC loop that looks at its sockets before every pass, quiet and on a busy machine

Asked: does the pass that was made without a look at the sockets, when other threads had handed over work, explain why QUIC loses speed on a busy machine? Not in this set-up.

One connection over loopback on a Mac with 36 cores, JDK 25, `QuicMultiConnectionLoad` (2 s warm-up, 4 s measured), 6 rounds, old and new in turn and the order changed each round. Busy: 36 threads that
compute, of the same priority as the benchmark. Other work ran on the machine as well. Median (lowest to highest):

| | old | new |
|---|---:|---:|
| bulk, quiet, MiB/s | 792 (708 to 939) | 773 (691 to 873) |
| bulk, busy, MiB/s | 748 (661 to 796) | 737 (680 to 821) |
| 64-byte round trips, quiet, a second | 12,157 (10,462 to 14,805) | 13,345 (11,796 to 15,587) |
| 64-byte round trips, busy, a second | 9,708 (7,753 to 11,074) | 9,849 (8,993 to 10,884) |

Old and new are within each other's spread, which is about 30 %: a smaller difference would not be seen. Bulk lost about 5 % on the busy machine and not the half that was measured over a cable on
2026-12-23, so that loss was not reproduced here and stays unexplained.

## 2026-12-28: `receiveFrames`, every reply within the write policy, a handler's coroutines in turns

Old = e781fe7141, new = d136ca8767. Mac, JDK 25, loopback, one connection, `DecodePlacementAb` arm `tcp-susp`, 20,000 warm and 60,000 timed round trips a run, 9 rounds
taking turns, the machine busy with other builds. Median (range).

| | old | new | ratio of a round, median |
|---|---:|---:|---:|
| 64 B, p50, us | 22.9 (22.6 to 33.5) | 23.1 (21.9 to 26.9) | 0.99 |
| 64 B, server CPU per echo, us | 7.3 (6.7 to 11.2) | 6.9 (6.4 to 9.6) | 0.96 |
| 32 KiB, p50, us | 60.0 (56.4 to 68.7) | 59.0 (56.8 to 60.1) | 0.98 |
| 32 KiB, server CPU per echo, us | 29.1 (22.9 to 34.8) | 27.2 (25.0 to 30.1) | 0.92 |

Within noise. New row of the retained memory gate, `tcp-server-receiving` (a connection with `receiveFrames` that answered one frame and went idle), live heap a connection:
6,203 B before the frame feed's rework (e324a87ace), 6,187 B at e781fe7141, 6,235 B with the turns behind a `lazy`, 6,164 and 6,188 B (two runs)
with them behind one field. Native 5.0 to 5.1 KiB in all of them:
the reply buffer, which stays for the next frame.

## 2026-12-30 alpha19 -> alpha20: one comparison on the assembled branch (401cfc6df3 -> 4a7d6bcc3e)

Perf: no difference outside the noise on any benchmark of TCP plain and TLS (64 B / 1 KiB round trip, 8 connections at once, 64 MiB bulk, TLS handshakes a second), QUIC (long-lived
stream round trip 64 B / 1 KiB, a stream a request, bulk), HTTP/1.1, HTTP/2 and HTTP/3 (GET, 1 and 32 calls at once: requests a second, p50, p99, CPU and bytes a request); within noise.
Allocation a request or an operation: equal to 1 % everywhere (TLS handshake +0.25 % on x64 Linux, +0.5 % on arm64: 1.4 KB and 3 KB of 570 KB and 600 KB).

- x64 Linux (WSL box, 8 pinned cores, JDK 25, 127.0.0.1): TCP rt 64 B p50 148.5 -> 147.6 us, QUIC rt 64 B 183 -> 176 us, HTTP/2 32 calls 55.0k -> 54.7k a second, HTTP/3 32 calls 37.8k -> 37.7k,
  TLS handshakes 1185 -> 1192 a second, bulk TCP 2176 -> 2242 MiB/s (8 rounds of 3 builds: old, new, old again; the old/old difference is 0 to 10 %, the old/new one inside it).
- The same over ::1 (the box's 127.0.0.1 is a virtual NIC, ::1 the real loopback, 3x faster): all within noise; QUIC bulk 987 (first 8 rounds) vs 859 looked 13 % slower, did not repeat
  in 10 more rounds with a second old build beside it: 962 / 961 / 952 MiB/s.
- arm64 Linux in a container on a laptop (6 CPUs, loopback of the container): every row within 1-2 % except bulk TCP (13.9 vs 13.0 GiB/s, ranges overlap).
- Raspberry Pi 5 (4 cores): within noise, QUIC round trip 64 B p50 is bimodal (89-139 us old, 93-351 us new) and 1 KiB shows the reverse: no direction, not a finding.
- Writes: both trees' own benchmarks were used, so `queue(value, codec)` in the new tree is `write(value, codec)` of the old one (same operation); `write(buffer)` is the same call in both.

Rig: as above, rounds interleaved, a fresh JVM each, 8 rounds (10 for the QUIC bulk repeat), base 401cfc6df3, new 4a7d6bcc3e. A difference counted only outside the range of old and old-again.
Not measured: WebTransport and HTTP/3 close waits as such, 1,000s of connections, the HTTP/2 SendWatch under a slow client, Windows, Apple, Android, Kotlin/Native, a real wire (laptop to Mac over Thunderbolt),
QUIC/HTTP/3 over a real NIC. The Pi and the container ran old and new only (noise from the x64 box's old/old).

## 2026-12-31 An idle server connection keeps 75 to 82 B more: one handler runner for every server (open)

`:tcp:retainedMemoryTest`, x64 Linux on CI, JDK 25, live bytes per idle connection, before -> after:

| Row | Before | After |
|---|---|---|
| tcp-server-no-read | 4,377 | 4,452 |
| tcp-server-parked-read | 4,951 | 5,030 |
| tcp-server-receiving | 5,952 | 6,034 |
| tls-server-no-read | 10,183 | 10,264 |
| tls-server-parked-read | 10,735 | 10,817 |

The client rows did not move (at most 2 B). The accept loop moved into `HandlerRunner`, which TCP and the HTTP servers share; between the accept and
the app's handler there are now a seat, what its owner does with a throw, and one lambda more. That these are the bytes is read from the code, not
from a class histogram. The gates follow the new values. To be looked at with the rest of a connection's memory, in one pass, before the final 5.0.

## 2026-12-31 The native Linux io_uring loop keeps its last 512 steps: +83 ns on a turn that does nothing, nothing measurable on an operation

What it is: `RingRecorder`, a ring of 512 entries of native memory (5 words each: number, kind and turn, result, argument, time), written by the loop's
thread only and read by a failure report from any thread (a sequence lock per entry). It records submit, wait (before and after, with the time asked
and the answer), reap, cancelNow, pause, turn begin, queue drained (how many), loop started/stopped/gave up/threw. The clock is read twice a turn.

Rig: alien, `taskset -c 4-11` under `bench.lock`, release test binaries of the tree before (3381098c5f) and after, 12 rounds, each round one
process of each, base first then new, so a drifting box hits both. `RingLoopCostBench` (RING_BENCH=1).

| What | Before (median [min..max]) | After |
|---|---|---|
| turn_ns: a loop whose wait answers at once, so a turn is the loop's own work | 85 [83..107] | 168 [166..170] |
| nop_seq_ns: one `nop` after another, each awaited (the turn plus a wake-up) | 25,070 [23,752..28,592] | 25,117 [24,349..29,127] |
| nop_par_ns: 64 callers at once | 2,622 [2,517..2,755] | 2,686 [2,508..2,950] |

- The recorder is not free: an idle turn costs 83 ns more (four steps, two clock reads). It is the worst case, a turn with no work. On a real
  operation it is inside the noise: the ranges of before and after overlap in both `nop` rows (+0.2 % and +2.4 % of the medians).
- TCP round trip, `knbench` release, linuxX64, loopback, 10 rounds interleaved (`tcpRoundTrip64`, `tcpRoundTrip64x100`):
  64 B p50 159.2 us -> 155.5 us [147.0..167.7 / 141.4..163.4]; 100 in a row 73.97k -> 72.32k messages a second [71.0k..77.8k / 70.1k..79.2k]. Within noise, no direction.
- Allocation: 0 objects a step (`RingRecorderTests.aStepAllocatesNothing`, 4 million steps, a few objects of other threads; a pointer made per step
  was one object a step and is made once now).
- Left out: the wake-up another thread writes. Recording it would need a shared write on the submitting path; `wakeupsWritten` still counts them.

## 2027-01-01 Every IO loop keeps its last 512 steps (`LoopRecorder`): +7 to +114 ns a turn, nothing measurable on an operation, no allocation

What it is: io_uring's recorder (the entry above) as common code, written by every loop over `LoopPort`: turn began, work taken and ran, wait began and ended, seat
served, handlers run. No clock is read for it. Base 915e3cddba.

`loopTurns` (`:benchmark-native`): a loop's own calls for one turn with one socket ready and one item of work, without a system call, a thousand an operation. Median of 4 to 5 processes each, base and new in turn:

| ns a turn | Before | After |
|---|---|---|
| arm64 Mac, JDK 25 | 11.6 | 64.7 |
| arm64 Mac, Kotlin/Native | 40.2 | 154.5 |
| x64 Linux, JDK 25 | 51.1 | 57.7 |
| x64 Linux, Kotlin/Native | 73.7 | 167.0 |

- Passes an operation, counted (`LoopPort.passesBegun`, both ends): TCP 64 B 4, UDP 6, QUIC 3.9 to 4.1. Each taken as a full turn, that is at most 0.9 %, 0.8 % and 0.4 % of the
  operation's CPU on the Mac's JVM, and 0.4 % of a native QUIC round trip.
- Native UDP on the Mac: its passes were not counted. With the JVM's six it is at most 1.4 %; measured +0.6 % (base again: +1.3 %).
- End to end, `knbench` 64 B round trips, three arms in turn (base, new, the same base again), CPU an operation, in brackets base again to base: x64 Linux, 20 rounds: native TCP -1.5 % (-0.3 %), native UDP
  +0.0 % (-0.2 %), JVM TCP +0.9 % (+2.5 %), JVM UDP +2.6 % (+2.0 %); 9 rounds: native QUIC +0.3 % (+0.1 %), JVM QUIC -2.8 % (-4.3 %). Mac native, 12 rounds: QUIC +0.2 % (+3.5 %), UDP +0.6 % (+1.3 %). JVM UDP
  read +6.2 % (-1.4 %) in a first run of 9 rounds and was run again for that. None of these rows resolves one percent: the turn's cost above is what stands for them.
- A first run on the Mac showed +15 to +20 % on native TCP, a path with no recorder: other work ran beside it. Without the third arm it would have been read as a result.
- Allocation: equal in every row (objects and bytes an operation).
- Tried: the code of a step as a constant instead of from its `LoopStepKind` object: 158 -> 154 ns on the Mac's native turn, kept. A step for each seat that a wait named: dropped from the last steps (178 -> 158 ns); a
  whole recording for a test keeps it.

## 2027-01-02 An idle QUIC server connection holds 308 to 312 bytes more heap than when its gate was set (1.4 %)

`:quic-quiche:retainedMemoryTest`, x64 Linux on CI (JDK 25), live heap bytes per idle connection, the gate's own measurement -> alpha23 round 5 (b3982ee8c0):

| Row | When the gate was set | Now | Gate before | Gate now |
|---|---|---|---|---|
| quic-server-idle | 22 124 | 22 436 | 22 380 | 22 690 |
| quic-server-idle-multipath | 23 069 | 23 381 | 23 330 | 23 640 |
| quic-server-no-stream | 21 627 | 21 935 | 21 880 | 22 190 |

The growth came in small steps that each stayed under the gate. Read from the code, not measured one by one: the record of
where a path stopped answering and the close report's first answer are among them. The client's rows and every native row stayed under their gates. Nothing was hunted: memory per connection is the beta's work as a whole. A
place to begin there: a server never moves, and holds the same record of its silence as a client.
