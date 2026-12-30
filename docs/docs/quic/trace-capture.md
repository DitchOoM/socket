---
sidebar_position: 4
title: Trace Capture & Retrace
---

# Trace Capture & Retrace

QUIC connections can record a **deterministic-replay trace** — every datagram, state transition,
error, path-stats snapshot, and (optionally) connectivity change, stamped against one clock. Capture
is **opt-in and zero-cost when off** (the default): a `null` trace is byte-identical to the
pre-capture path.

A trace is useful for three things:

- **Field diagnostics** — attach the trace to a bug report; it's a packet-level record of what the
  connection actually did.
- **Deterministic replay** — feed the input events back through the simulation harness to reproduce a
  failure offline (see `RFC_DETERMINISTIC_SIMULATION.md`).
- **Post-hoc retrace** — on an obfuscated release build, class names in the trace are renamed by
  R8/ProGuard; a companion tool maps them back using your app's `mapping.txt`.

## The sink is typed

Capture is driven by a `TraceSink` — a functional interface that receives a typed
[`TraceEvent`](#event-types), not a string:

```kotlin skip="the library's own declaration, shown for its shape"
fun interface TraceSink {
    fun emit(event: TraceEvent)
}
```

`TraceEvent.toString()` renders the canonical **`v1`** line (one event per line, space-delimited), so
a file/network sink is just `event.toString()`. But because the event is typed, a sink can also match
on it directly — filter, count, or react without parsing. `TraceEvent.parse(line)` / `parseAll(lines)`
decode a persisted trace back into events, and `parse(e.toString()) == e` holds for every event.

## Enabling capture on a client

Set the options' `trace` to `Tracing.Captured(capture)` (it is `Tracing.Off` by default). The engine then wraps the connection's UDP channels
in a recording decorator and mirrors state/error/stats transitions onto your sink.

```kotlin
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.trace.NetworkObservations
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import java.io.File
import kotlin.time.Duration.Companion.seconds

// Events reach the sink one at a time, in the order they were recorded. Write each as one whole line.
val out = File("captured.trace").bufferedWriter()
val capture = QuicTraceCapture
    .sharing(TraceSink { event -> out.write(event.toString() + "\n") })
    // Optional: also fold connectivity into the SAME trace: the connection's network monitor's capability once
    // (NET_CAP), then every NetworkState emission (NET), such as the airplane-mode toggle or a
    // Wi-Fi to cellular handoff, not just QUIC traffic. Client-only.
    .withNetworkObservations(NetworkObservations.Recorded)

connectQuic(
    Quiche,
    Dial("example.com", 443),
    Alpn("myproto"),
    QuicClientOptions.Default.withTrace(Tracing.Captured(capture)),
    TransportConfig.Default.withConnectTimeout(15.seconds),
) {
    openStream {
        // … normal QUIC usage; every datagram, state change, error, and stats snapshot is recorded …
    }
}
out.flush()
```

### Consuming typed events instead of lines

```kotlin given="out: java.io.BufferedWriter"
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink

TraceSink { event ->
    when (event) {
        is TraceEvent.State -> println("state → ${event.name} ${event.detail}")
        is TraceEvent.Error -> println("error → ${event.type}: ${event.message}")
        else -> out.write(event.toString() + "\n")
    }
}
```

## Enabling capture on a server

A server handles many connections; the `v1` grammar carries **no connection identifier** and each
connection records against its own clock origin. So for replayable per-connection traces, use the
`sinkFor` **factory** constructor — it's invoked **once per accepted connection**, and returning a
*fresh* sink each time keeps the connections isolated:

```kotlin given="tlsConfig: QuicTlsConfig, quicOptions: QuicServerOptions"
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.trace.TraceSink
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

val connections = AtomicInteger(0)
val capture = QuicTraceCapture.perConnection {
    val writer = File("connection-${connections.incrementAndGet()}.trace").bufferedWriter()
    TraceSink { event -> writer.write(event.toString() + "\n") }
}

bindQuic(Quiche, BindTo.anyAddress(Port(4433)), Alpn("myproto"), tlsConfig, quicOptions.withTrace(Tracing.Captured(capture))) {
    serve { /* this: QuicConnection */ }
}.orReturn { return Outcome.failed(it) }
```

The single-`TraceSink` factory (`QuicTraceCapture.sharing(sink)`) is the opposite choice
on purpose: it hands the **same** sink to every connection (log-sink semantics) — fine for a single
connection or aggregate diagnostics, but it interleaves concurrent connections onto one stream.

## When the records reach the sink

By default a connection's thread copies what it records into memory and goes on; another thread calls your sink and writes the qlog, at
once when nothing waits. The memory is the recording's own, never a connection's: 8 MiB for the whole process, however many captures you
build, made with the first recorded connection and freed after the last. Choose another size, a buffer factory of your own, or no memory
at all. Captures that say the same size and factory share one memory. Each sink is called by one thread at a time, and one that blocks
loses its own oldest events and holds up no other connection; the room is shared equally by the sinks that have events waiting. At most 64 threads of a process call sinks, and 16 your `captureFor`: while that many
are stuck the others wait, lose their oldest events once the room is taken and hear how many, and the connections go on. An accepted connection
that ends while its factory still waits is not traced; the next trace that is made tells how many were not (a `Drop` of the type `com.ditchoom.quic.quiche.trace.Untraced`). Of sinks that are stuck after their connections closed about 1,000 are held; the oldest past
that is never called again, and the next trace recorded says so (`DROP` of type `...TraceDeliveryQueue.SinksLetGo`). A sink is the object
you return: a new lambda for each connection is a sink of its own, and may be called at the same time as another. A sink must not wait for its
own connection's `close()`: that waits up to 5 s for the sink. A caller of `close()` on a dispatcher is suspended meanwhile and takes no thread. One on
`Dispatchers.Unconfined` goes on on a thread of ours: past 64 of them at once the report is there immediately and incomplete, with one unseen, and the
connection closes beside the caller. Your buffer factory must outlive the recording, which a stuck sink may keep going after its
connections closed: `Quiche.awaitMemoryBack(writes)` returns once the memory is back. A factory that cannot make the memory gets the connect or the serve refused (`QuicRefusal.CaptureMemory`):

```kotlin given="sink: com.ditchoom.trace.TraceSink"
import com.ditchoom.buffer.MiB
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.quic.trace.RecordingWrites

val gathered =
    when (val made = RecordingWrites.Gathered.of(2.MiB)) {
        is RecordingWrites.Gathered.Made.Ok -> made.writes
        is RecordingWrites.Gathered.Made.OutOfRange -> RecordingWrites.Gathered.Default
    }
val small = QuicTraceCapture.sharing(sink).withWrites(gathered)
val through = QuicTraceCapture.sharing(sink).withWrites(RecordingWrites.Through)
```

- `Gathered`: a sink that is too slow loses the **oldest** events and hears how many, as a `Drop` event before the next one it gets. An
  event your sink throws at counts as lost too. A
  recording with such a gap is not the whole connection, and the replay refuses it. What is still in memory is handed on when a
  connection ends, when a JVM shuts down, at an uncaught exception on Android and Kotlin/Native, and when an iOS app goes to the
  background. That takes 2 s at most in all. On Android and Kotlin/Native the library sets the process's uncaught-exception handler for it
  with the first recording, for good, and calls the handler it found there afterwards. A process that is killed, or dies of a native fault, loses it: the last few milliseconds, more under load.
- `Through`: every event is in your sink, and every qlog record in its file, before the connection goes on. For tests that kill their
  processes. The connection waits for your sink and the disk, and so does every other connection on its thread.

A gathered qlog waits in 512 KiB of the QUIC library's own memory. At most 128 connections of a process (64 MiB) write one at once; the next one has none, and its trace says `QLOG_REFUSED`.

## Pairing quiche's qlog with the trace

quiche can write its own frame-level record of a connection (a `.sqlog`) beside the replay trace.
The `captureFor` factory mints both for a connection in one call, so one sequence number the
consumer owns names the two records together:

```kotlin given="dir: FilePath"
import com.ditchoom.file.path.FilePath
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.trace.QlogDeclaration
import com.ditchoom.quic.trace.QlogTarget
import com.ditchoom.quic.trace.QuicConnectionCapture
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.trace.TraceSink
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

val connections = AtomicInteger(0)
val capture = QuicTraceCapture.minting(
    {
        val name = "conn-%04d".format(connections.incrementAndGet())
        val writer = File("$dir/$name.trace").bufferedWriter()
        QuicConnectionCapture(
            sink = TraceSink { event -> writer.write(event.toString() + "\n") },
            qlog = QlogTarget.File(dir.resolve("$name.sqlog").getOrElse { error("$it") }),
        )
    },
    QlogDeclaration.NotBudgeted,
)
```

quiche opens the qlog with `create_new`, so the path must be unique per connection — a repeated
name is refused and that connection has no qlog.

A `QlogTarget.File` grows for the connection's whole life. For a long-running capture, name a
`QlogTarget.Budgeted(directory, name)` instead: quiche writes the connection's qlog as a run of
segments (`<name>.sqlog`, then `<name>_seg0002.sqlog` and on), and the shared `QlogDirectory` holds
every connection in it to a `QlogBudget` — per-connection segments, directory bytes and connection
records — keeping each connection's head and latest segment and reporting every segment it drops or
connection it refuses as a `QlogEvent`:

```kotlin given="dir: String"
import com.ditchoom.file.path.FilePath
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.trace.QlogBudget
import com.ditchoom.quic.trace.QlogDirectory
import com.ditchoom.quic.trace.QlogTarget

val qlogs = QlogDirectory(FilePath.of(dir).getOrElse { error("$it") }, QlogBudget.forWalk(minutes = 4500, echoInterval = 250.milliseconds, lanes = 1)) { event -> println(event) }
// ...then per connection, and declare it: QuicTraceCapture.minting(captureFor, QlogDeclaration.Budgeted)
val target = QlogTarget.Budgeted(qlogs, "conn-0001")
```

`QUIC_QLOG_DIR` (or the `quic.qlog.dir` system property on the JVM) is the door for a capture that
names no qlog: every connection then writes `quiche-<role>-<session id>.sqlog` segments there, under
one budget per directory (`QUIC_QLOG_WALK_MINUTES`, `QUIC_QLOG_WALK_ECHO_MS`,
`QUIC_QLOG_WALK_LANES`), with every drop recorded in the directory's `qlog-budget.log`.

## Event types

Each `TraceEvent` is either a replayable **input** or an observed **observation** (RFC §2):

| Event | `v1` tag | Role | Carries |
|-------|----------|------|---------|
| `DgramOut` | `DGRAM_OUT` | observation | datagram sent (len, path, hex), at the time quiche wrote it; where its pacer wants it on the wire later, a `Departs` driver call just before it says how much later |
| `DgramIn` | `DGRAM_IN` | input | datagram received (len, path, hex) |
| `DgramOverwritten` | `DGRAM_IN_OVERWRITTEN` / `DGRAM_OUT_OVERWRITTEN` | observation | a datagram the core's flight recorder recorded whose payload its shared payload memory overwrote before the trace was written (len, path; no hex) |
| `State` | `STATE` | observation | connection phase change (**qualified** class name + detail) |
| `PathState` | `PATH_STATE` | observation | migration phase + local host/port |
| `Error` | `ERROR` | input | typed error (**qualified** class name + message) |
| `Stats` | `STATS` | observation | quiche path-stats snapshot |
| `Net` | `NET` | input | `NetworkMonitor.state` emission — the whole `NetworkState`, identity included |
| `NetGap` | `NET_GAP` | input | observations lost before the **next** `NET` line (the relay's `DROP_OLDEST` buffer overran) |
| `NetCapability` | `NET_CAP` | input | the monitor's `MonitorCapability` (mechanism + resolution), emitted once at subscribe |
| `Liveness` | `LIVENESS` | input | liveness probe outcome |
| `Unrecognized` | any other | observation | a line of a newer version, as written |

On the wire, `NET` is `NET <rung> [<id> [<internet>]]` — only the rungs that carry a link spend
fields on identity, so an `Offline` line is just `NET Offline` while a full line reads
`NET Routable Link:Wifi:441492361229 Confirmed`. `NET_CAP` is `NET_CAP <mechanism> <resolution>`,
e.g. `NET_CAP PlatformSignalled RouteAndInternet`.

`NET_GAP` is `NET_GAP <dropped>`, e.g. `NET_GAP 36`, and always *precedes* the `NET` it modifies
(sharing its timestamp): 36 platform observations were lost, **then** this state was seen. An intact
stream writes no line at all rather than a confirmed zero, so a trace recorded before `NET_GAP`
existed and a gap-free one recorded today mean the same thing — `networkMonitorScriptFromTrace`
replays both with `droppedBefore = 0`. On replay, `ScriptedNetworkMonitor` jumps its observation
sequence by `dropped + 1`, so re-recording a replayed ride reproduces the same gap instead of
erasing it.

> **Migration note.** Traces recorded before the single-`NetworkState`-flow migration contain
> `NET_AVAIL` / `NET_ID` lines. Those tags no longer exist: they read as `Unrecognized`, a network script
> made from such a trace is empty, and it must be re-captured.

### A trace from a newer version

`v1` grows by tags; the fields of a tag never change. `TraceEvent.parse` returns a line with a tag it does not
know as `TraceEvent.Unrecognized` (its tag and the rest of the line) and reads on. Nothing is skipped in
silence: count them to know how much of a file your version did not understand.

```kotlin given="text: String"
import com.ditchoom.trace.TraceEvent

val events = TraceEvent.parseAll(text)
val notRead = events.count { it is TraceEvent.Unrecognized }
```

Versions before this one throw on a tag they do not know.

`State.name` and `Error.type` are captured as **qualified** class names (`::class.qualifiedName`),
never `simpleName`. That's what makes the next section work.

## Retracing an obfuscated trace

On a minified release build (R8 on Android, or ProGuard/R8 over a JVM app), the class names in
`STATE` and `ERROR` are renamed — a trace line reads `STATE a.b.c` instead of
`STATE …ConnectionPhase.Established`. There are **no keep-rules to add**: capture uses qualified
names precisely so the rename is reversible after the fact, the way a crash reporter symbolicates a
stack trace. You just need to keep the build's `mapping.txt`.

The retrace tool is a separate, JVM-only artifact (it pulls `com.android.tools:r8`, so add Google's
Maven repo):

```kotlin skip="Gradle build script"
repositories {
    google()        // com.android.tools:r8 (runtime-transitive)
    mavenCentral()
}
dependencies {
    implementation("com.ditchoom:quic-trace-tools:<latest-version>")
}
```

```kotlin
import com.ditchoom.quic.trace.tools.TraceDeobfuscator
import java.io.File

// mapping.txt from the release build (e.g. app/build/outputs/mapping/release/mapping.txt).
val deobfuscator = TraceDeobfuscator.fromMapping(File("mapping.txt").readText())

val readable = deobfuscator.deobfuscateAll(File("captured.trace").readLines())
File("captured.deobf.trace").writeText(readable.joinToString("\n"))
```

Only the `STATE`/`ERROR` class-name tokens are rewritten; every other event and field passes through
untouched, and a name absent from the mapping (a non-obfuscated trace, or a Kotlin/Native or JS trace
— those aren't obfuscated) is a clean identity pass-through. It handles both R8 and plain ProGuard
mappings (same grammar).

### From Gradle

If you build from this repository, the same tool is wired as a Gradle task:

```bash
./gradlew :quic-trace-tools:retraceQuicTrace \
    -PtraceIn=captured.trace -Pmapping=mapping.txt -PtraceOut=captured.deobf.trace
```

## Playing a folder of recordings again

If you build from this repository, two commands play everything a trip brought back, whatever the depth of the files in the folder.
The folder stays outside the repository: recordings of real devices hold addresses and payloads.

```bash
# TCP, HTTP/1 and HTTP/2: every rec*.gz
TRIP_RECORDINGS=<folder> ./gradlew :http-testkit:jvmTest --tests '*TripRecordingsReplayTests' --rerun

# QUIC, and the HTTP/3 and WebTransport on it: every connection traced at both ends
TRIP_RECORDINGS=<folder> ./gradlew :quic-quiche:jvmSimTest --tests '*TripTracesReplayTests' --rerun
```

A `TRIP` line of the output says what came of each recording, and the `TRIP TOTAL` lines count them. A recording that differs says where
first, and what its format lacks. The output can hold bytes of the recordings, so keep it as private as the folder. Keep three things in
mind on a trip:

- A QUIC connection plays only with the traces of **both** ends: trace the server too, for the whole trip.
- A trace plays on the quiche it was recorded with. A later one that sends its size probes or paces otherwise leaves it, with nothing
  wrong in the recording.
- A trace from before the skipped packet numbers were recorded is played without any, and can leave for that alone. The server's
  certificate, its name and a ticket it declined are in no trace, and need not be: the player reads their lengths from the first datagrams.
- Without `TRIP_RECORDINGS` both tests are skipped.

## End-to-end

1. **Capture** — set `trace = Tracing.Captured(QuicTraceCapture(…))` and persist each `event.toString()`.
2. **Ship** the app minified (R8/ProGuard) and archive its `mapping.txt`. `STATE`/`ERROR` names land
   obfuscated in traces from the field.
3. **Retrace** offline — feed the captured trace + `mapping.txt` to `TraceDeobfuscator` (or the
   Gradle task) to get readable class names back.

## Next Steps

- [Connections & Streams](./connection) — the stream model you're tracing
