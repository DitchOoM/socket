---
id: testing-with-a-fake-socket
title: Testing code that reads and sends on a socket
sidebar_label: Testing with a fake socket
---

`FakeTcpConnection` (in `com.ditchoom:testkit`) is a `TcpConnection` whose peer is your test. Queue the bytes the
code under test should receive, then check what it sent. Add `testkit` to your test source set:

```kotlin skip="Gradle build script"
// commonTest
dependencies {
    implementation("com.ditchoom:testkit:<version>")
}
```

The code under test takes a `TcpConnection`:

```kotlin
suspend fun greet(socket: TcpConnection, name: String): Outcome<String> =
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

    val answer = greet(socket, "ada")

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
// socket.finish() and socket.reset(): the peer finishes or resets; our close() ends a pending read or send
```

It is the real read and send code over bytes held in memory, so guards, unread bytes, closing and deadlines behave as on a
socket. It has no clock or thread: a read deadline ends in `runTest`'s virtual time. `stallSends()` makes sends wait until
`resumeSends()` or their deadline; without it sends succeed at once, unless the peer reset or was lost. There is no connect,
TLS or server fake: for those, use a real loopback `TcpListener`.

## Testing an app that makes HTTP calls: `appReplayTest`

`http-testkit` replays a recorded file to your app. Your code runs unchanged: it builds its `Http` client on the transport the
replay gives it (`transport(origin.dial)`), and the kit answers every call from the file, after the time it took when it was
recorded, on `runTest`'s virtual time (a 120 ms answer advances the clock by 120 ms and no real time passes).

```kotlin top
import com.ditchoom.http.client.http
import com.ditchoom.http.testkit.HttpPeer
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
        val origin = Origin.Https("api.shop.test")
        val owner = ConnectionScope(backgroundScope, config)
        val http = owner.http(transport(origin.dial), origin)
        // ... the app's own code, called with `http` ...
        assertAllCallsMade() // calls in the file the app never made are only listed, unless the test asks for this
    }
```

The calls may come in another order or in parallel. A call the file does not hold (another path, another query value, another
body) fails the test even when the app catches the error and shows "try again": the failure lists the call, the closest recorded
one and what differs. A body must match the recording unless a field is ignored by name; headers only choose among equal
candidates. A call made more often than recorded fails, unless `HttpPeer.Default.withRepeats(Repeats.LastAnswer)` says the
app polls. HTTP/1.1 and HTTP/2 files are both served, as HTTP/1.1.
