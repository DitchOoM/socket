---
id: testing-with-a-fake-socket
title: Testing code that reads and sends on a socket
sidebar_label: Testing with a fake socket
---

`FakeTcpConnection` (in `com.ditchoom:testkit`) is a TCP engine whose peer is your test; its `connection` property is the `TcpConnection` your code takes. Queue the bytes the
code under test should receive, then check what it sent. Add `testkit` to your test source set:

```kotlin skip="Gradle build script"
// commonTest
dependencies {
    implementation("com.ditchoom:testkit:<version>")
}
```

The code under test takes a `TcpConnection`:

```kotlin
suspend fun greet(socket: TcpConnection, name: String): Outcome<String, Failure> =
    socket.write { writeText("hello $name\n") }
        .fold({ socket.read { readString() } }, { Outcome.failed(it) })
```

The test:

```kotlin
import com.ditchoom.testkit.FakeTcpConnection

@Test
fun greetsAndReadsTheAnswer() = runTest {
    val socket = FakeTcpConnection()
    socket.enqueue("hi!")          // one enqueue = one chunk the code reads
    socket.finish()                // after it, the peer finishes (or reset(), or lose(LossKind.NetworkGone))

    val answer = greet(socket.connection, "ada")

    assertEquals("hi!", answer.fold({ it }, { error(it) }))
    assertEquals("hello ada\n", socket.sentText())   // socket.sent is a new buffer each time: read it again if you like
}
```

Interruptions are scripted in order, each a line:

```kotlin given="socket: FakeTcpConnection"
import com.ditchoom.testkit.FakeTcpConnection

socket.enqueue("par"); socket.lose(LossKind.NetworkGone)   // the network drops mid-message (any LossKind)
socket.enqueue("a"); socket.stallReads(); socket.enqueue("b")  // nothing arrives until resumeReads(); "b" still comes
socket.stallSends(afterBytes = 2.bytes)   // a slow peer: sends wait for resumeSends() or their deadline, 2 bytes having gone
// socket.finish() and socket.reset(): the peer finishes or resets; our close(within) or abort() ends a pending read or send
```

It is the real read and send code over bytes held in memory, so guards, unread bytes, closing and deadlines behave as on a
socket. It has no clock or thread: a read deadline ends in `runTest`'s virtual time. `stallSends()` makes sends wait until
`resumeSends()` or their deadline; without it sends succeed at once, unless the peer reset or was lost.

## Clients and servers together: `FakeNetwork`

`FakeNetwork` (in `testkit` too) is a whole network in one test: the client and the server are your real code, and there is no socket and no real time.

```kotlin
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.testkit.net.connectTcp

@Test
fun theServerEchoes() = runTest {
    val net = FakeNetwork(this)
    net.host("echo.test") {
        launch { net.bindTcp(BindTo.anyAddress(Port(7000)), ServerTls.Plaintext) { serve { readEach { write(this) } } }.let { } }
    }
    net.path(oneWay = 40.milliseconds)
    val answer = net.connectTcp(Dial("echo.test", 7000), ClientTls.Plaintext) {
        write { writeText("hi") }.fold({ read { readString() } }, { Outcome.failed(it) })
    }
    println(answer)
}
```

`offline()`, `partition()`, `changeNetwork(...)` and a `FaultSchedule` on the path are the bad days; `refuse`, `noAnswer` and `unknown` are the dials that fail. TLS is
not simulated: a config's TLS settings are taken and the bytes are plain. For TLS itself use a real loopback `TcpListener`.

## Streams without a socket: `MemoryConnection`

Code that takes a `BidiStreams` (what a QUIC connection and a WebTransport session are) runs over the two ends of a `MemoryConnection`, from `com.ditchoom:io-testkit`:

```kotlin
import com.ditchoom.io.testkit.MemoryConnection

@Test
fun theOtherSideReadsWhatWasSent() = runTest {
    val connection = MemoryConnection()
    connection.completeHandshake()
    backgroundScope.launch {
        connection.remote.acceptEach { stream -> stream.readEach { println(readString()) } }
    }
    connection.local.open().fold(
        { stream -> println(stream.write("hi".toReadBuffer())) },
        { why -> println("no stream: $why") },
    )
}
```

`acceptEach` holds a stream that came before `completeHandshake()` until then. For code that takes 0-RTT, the host's own `acceptEachEarly` hands it over at once, as
`Arrival.Early`.

There is no fake QUIC engine to `connectQuic` with: test that part against a real loopback server.

## Files without a disk: `FakeFileSystem`

`FakeFileSystem`, in `io-testkit` too, is a `FileSystem` in memory that fails when you tell it to. See [Files](./files#testing).

## Testing an app that makes HTTP calls: `appReplayTest`

`http-testkit` replays a recorded file to your app. Your code runs unchanged: it is given the HTTP client the replay
makes (`httpClient(owner)`), and the kit answers every call from the file, after the time it took when it was
recorded, on `runTest`'s virtual time (a 120 ms answer advances the clock by 120 ms and no real time passes).

```kotlin top
import com.ditchoom.http.testkit.HttpPeer
import com.ditchoom.http.testkit.httpClient
import com.ditchoom.testkit.app.RealBytes
import com.ditchoom.testkit.app.appReplayTest

@OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class) // the replay files are sans-io: a test opts in once
fun ordersAreShown(file: com.ditchoom.sansio.testkit.RecordingSource) =
    appReplayTest(
        file,
        // A generated id and a timestamp are named, and then ignored; every other field must match the recording.
        HttpPeer.Default.withIgnoredJson("requestId").withIgnoredQuery("ts"),
        realBytes = RealBytes.Allow, // this file was recorded unscrubbed, and the test says so by name
    ) {
        val http = httpClient(ConnectionScope(backgroundScope, config))
        // ... the app's own code, called with `http` ...
        assertAllCallsMade() // calls in the file the app never made are only listed, unless the test asks for this
    }
```

The calls may come in another order or in parallel. A call the file does not hold (another path, another query value, another
body) fails the test even when the app catches the error and shows "try again": the failure lists the call, the closest recorded
one and what differs. A body must match the recording unless a field is ignored by name; headers only choose among equal
candidates. A call made more often than recorded fails, unless `HttpPeer.Default.withRepeats(Repeats.LastAnswer)` says the
app polls. HTTP/1.1 and HTTP/2 files are both served, as HTTP/1.1.

## Bad networks on the same file: cut answers, slow, offline

The file you recorded on a good day also tests the bad ones. `HttpPeer` serves an answer as the pieces it came in (a body read as
three chunks is served as three, with their recorded gaps), and ends it as it ended:

- An answer a recorded loss cut is cut at the same piece, by the same loss: the app reads the head, that much of the body, then the loss.
- A call that failed fails again, in the same way and at the same time: one the server hung up on or closed early, and one it never answered,
  where your app's own time limit ends the wait again. Only a call whose connection never came up is not in the file.
- `withAnswersCutAfter(n)` cuts every answer after its first `n` body pieces (`0` is after the head), so one test per `n` cuts the
  answer at every piece. A cut after the last piece is the whole answer.
- `net` is the test's network: `net.path(oneWay = 300.milliseconds)` makes it slow, `net.offline()` and
  `net.changeNetwork(NetworkKind.Cellular)` end the connections that are open, as a real network does. A call the network took
  before its answer arrived is still the recording's, so the app's retry is answered by it and is not an unknown call.

```kotlin top
import com.ditchoom.http.testkit.HttpPeer
import com.ditchoom.network.NetworkKind
import com.ditchoom.testkit.app.AppReplay
import com.ditchoom.testkit.app.RealBytes
import com.ditchoom.testkit.app.replayApp
import kotlin.time.Duration.Companion.milliseconds

@OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)
suspend fun kotlinx.coroutines.test.TestScope.theAppSurvivesEveryCut(
    file: com.ditchoom.sansio.testkit.RecordingSource,
    pieces: Int,
    app: suspend AppReplay.() -> Unit,
) {
    for (cutAfter in 0 until pieces) {
        replayApp(file, HttpPeer.Default.withAnswersCutAfter(cutAfter), realBytes = RealBytes.Allow, body = app)
    }
    replayApp(file, HttpPeer.Default, realBytes = RealBytes.Allow) {
        net.path(oneWay = 300.milliseconds) // slow from here on
        launch {
            delay(400.milliseconds)
            net.changeNetwork(NetworkKind.Cellular) // Wi-Fi to cellular in the middle of the next call
        }
        app()
    }
}
```

## Network changes in a recording

What the app's network monitor told is recorded in the same file, in order with the calls. `recordedTo` wraps the monitor: it
keeps its capability and each state it tells (and a gap line when the platform lost some), as lines of the trace format, so a
recording and a device trace file are read by the same tools (`NetworkRecordings.eventsOf(recording)` and
`networkMonitorScriptFromTrace`). The wrapper is the monitor itself when the recording is off.

In a test, `NetworkPeer` tells the same states at the same virtual times. A recorded network change is a hint: the test network's
monitor tells it and nothing else happens. A session waiting to dial again hears it and dials sooner; a connection that is open stays
open until its own recorded end (`TcpPeer` plays the loss where the recording had one). The recording keeps what the monitor told, not
why the system changed the network.

```kotlin top
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.Replaying
import com.ditchoom.testkit.app.NetworkPeer
import com.ditchoom.testkit.app.TcpPeer
import com.ditchoom.transport.network.NetworkRecordings
import com.ditchoom.transport.network.connection
import com.ditchoom.transport.network.recordedTo

/** The monitor the app gives its config (`withNetworkMonitor { monitor }`) while it records; its states go to [replaying]'s recording. */
@OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)
fun recordedMonitor(
    monitor: NetworkMonitor,
    replaying: Replaying,
    scope: kotlinx.coroutines.CoroutineScope,
): NetworkMonitor = monitor.recordedTo(replaying, scope) // the file's connection list adds NetworkRecordings.connection()

@OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)
fun theAppMovesToCellular(file: com.ditchoom.sansio.testkit.RecordingSource) =
    appReplayTest(file, TcpPeer.Default, NetworkPeer.Default, realBytes = RealBytes.Allow) {
        // `net.monitor` tells the recorded states at the recorded times, on the same clock as the calls
    }
```

## Recording an app's real session: `recordApp`

`recordApp` runs the app's own code once, on the real network, and saves what it did as the file `appReplayTest` replays. One
thing comes in from outside the app, as in a replay: its HTTP client (`httpClient`). Write the app's story as one function of `AppRun` and use it twice:

```kotlin top
import com.ditchoom.file.path.FilePath
import com.ditchoom.http.testkit.HttpPeer
import com.ditchoom.http.testkit.httpClient
import com.ditchoom.outcome.getOrElse
import com.ditchoom.sansio.Secrets
import com.ditchoom.testkit.app.AppRecorded
import com.ditchoom.testkit.app.AppRun
import com.ditchoom.testkit.app.recordApp

/** The app's own code: the same when it records and when a test replays. */
@OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)
suspend fun AppRun.buyTea() {
    val http = httpClient(ConnectionScope(backgroundScope, config))
    // ... the app's own code, called with `http` ...
}

@OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class, com.ditchoom.sansio.RecordsRealBytes::class)
suspend fun recordOnce(token: String) {
    val orders = FilePath.of("src/test/recordings/orders.rec").getOrElse { error("$it") }
    val made = recordApp(orders, HttpPeer.Default, secrets = Secrets.of(token)) { buyTea() }
    when (made) {
        is AppRecorded.Saved -> println(made.report)
        is AppRecorded.Held -> println("nothing written to the project: ${made.why}; the raw file is ${made.raw}")
        AppRecorded.RefusedOnCi -> println("record on your machine: a recording of real bytes is not made on CI")
    }
}
```

**What a recording never holds.** The values of `Authorization`, `Proxy-Authorization`, `Cookie` and `Set-Cookie` are not in it, not even
in the raw file: a placeholder stands in their place. **The length of a secret stays visible, so do not record with one whose length alone
helps to guess it.** Give the fields of your own once: `httpClient(owner, httpSettings(SecretFields.Default.with(FieldName("x-api-key"))))`.
URLs and bodies are recorded as they are, and so is everything a raw TCP connection read (`RecordingNetwork`), which knows no fields.

The file is **scrubbed by recording again**: the calls are decoded, the secrets are replaced, a real client makes the scrubbed calls
against a peer that serves the scrubbed answers, and what that client kept is the file. So a header, a query, a body, an HTTP/2
header and a base64 form of a secret you named are gone, the lengths are right, and no checksum of the old bytes is left.
`authorization`, `proxy-authorization`, `cookie`, `set-cookie` and `x-api-key` are always replaced.

- **Nothing reaches the project unless the file is scrubbed.** A body in a coding the kit cannot read (a `content-encoding`, an
  image, protobuf) or calls to more than one host give `AppRecorded.Held`: the file of real bytes is kept in the build directory,
  outside the project, and the answer says why. Such a file is refused by `appReplayTest` unless the test says `RealBytes.Allow`.
- It does not find a secret nobody named (in a body or a path), names, e-mail addresses or phone numbers; the report lists what to
  look at yourself. Scrubbed means the places the kit could read were searched, not that anybody looked.
- The file starts with the wall-clock time the session began, so a test can set "today" to the day of the recording.
- `recordApp` is refused on a CI machine (`AppRecorded.RefusedOnCi`); a test never records by itself.
- A scrubbed value is `x` repeated: a test that replays the file gives the app the scrubbed values (the same length).

The file is binary, so a review cannot read it. `describe(file, HttpPeer.Default)` prints it as text (its label, when it began, its
connections and one line per call); set it as the text conversion of `git diff` for the recordings:

```text
# .gitattributes
*.rec diff=socketrec
# git config diff.socketrec.textconv "<a program that prints describe(file, HttpPeer.Default)>"
```

## Recording and replaying an app's raw TCP connections

Below HTTP, MQTT and WebSocket there is the socket itself, and it can be recorded too. `RecordingNetwork` wraps the operating
system's sockets (or a test's `FakeNetwork`): each dial's answer, every chunk the socket read, the size of every send, our half
close and how the connection ended go to a `Recorder`. Over TLS it records above the TLS (plaintext, no keys). The recording holds
real bytes, so the call asks for the opt-in by name, and the file is not for sharing until it is scrubbed.

```kotlin top
import com.ditchoom.sansio.Began
import com.ditchoom.sansio.FromStart
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.encode

/** The app: it takes where its sockets come from, so a test can give it another network. */
suspend fun subscribe(connect: suspend (Dial) -> Outcome<TcpConnection, Failure>): String {
    val socket = connect(Dial("ticker.example.com", 7000)).fold({ it }, { error("not connected: $it") })
    socket.write { writeText("SUB\n") }.fold({ }, { error("not sent: $it") })
    var heard = ""
    socket.readEach { heard += readString() }
    socket.close(5.seconds)
    return heard
}

@OptIn(RecordsRealBytes::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)
suspend fun recordOneSession(startedAtMillis: Long): PlatformBuffer {
    val recorder = Recorder<FromStart>(8.MiB, WhenFull.Stop)
    val net = RecordingNetwork.of(recorder)
    subscribe { dial -> net.connect(dial, ClientTls.Plaintext) } // the app's own code, its sockets from the recording network
    // The bytes the app puts where it chose; the connections name the address each one went to.
    return recorder.recording().encode(BufferFactory.Default, net.connections(), Began.At(startedAtMillis))
}
```

A test then runs the app's own code against the file, on virtual time. The other end of each recorded connection is played by
`TcpPeer`:

- A recorded read comes once the app has sent as many bytes on that connection as it had sent before that read, and then the
  recorded time since the step before it has passed. An answer never arrives before its question.
- `withCutAt(offset)` plays the same bytes with a read boundary at that byte, and `withEveryByteCut()` with a read per byte. A
  parser that depends on where TCP happened to cut the stream is red there while the recording stays the same.
- An app that never sends what the recording had sent, or connects more often than recorded, fails the test even when it
  catches the error.

```kotlin top
import com.ditchoom.testkit.app.RealBytes
import com.ditchoom.testkit.app.TcpPeer
import com.ditchoom.testkit.app.appReplayTest
import com.ditchoom.testkit.net.connect

@OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)
fun theTickerSurvivesEveryCut(file: com.ditchoom.sansio.testkit.RecordingSource) =
    appReplayTest(file, TcpPeer.Default.withEveryByteCut(), realBytes = RealBytes.Allow) {
        assertEquals("1.25\n1.26\n", subscribe { dial -> net.connect(dial, ClientTls.Plaintext, config = config) })
    }
```
