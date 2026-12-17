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
