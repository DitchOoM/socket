package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.io.LinkFailures
import com.ditchoom.io.flush
import com.ditchoom.io.queue
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.orReturn
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.connectTcp
import com.ditchoom.transport.TextCodec
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.bytesOf
import com.ditchoom.transport.readString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The scoped verbs on real loopback connections, plain and TLS. Every platform with sockets (Node, not the browser). */
class ScopedSocketTests {
    private suspend fun withPair(
        net: FakeNetwork,
        test: suspend CoroutineScope.(client: TcpConnection, served: TcpConnection) -> Unit,
    ) = coroutineScope {
        val server = net.server()
        val accepted = CompletableDeferred<TcpConnection>()
        val flow = net.bindLoopback(server)
        val serving = launch { flow.collect { accepted.complete(it.asTestConnection()) } }
        val client = net.client()
        client.open(Dial(FAKE_SERVER, server.port()))
        val served = withTimeout(10.seconds) { accepted.await() }
        try {
            test(client.asTestConnection(), served)
        } finally {
            client.close()
            served.closeInBackground()
            server.close()
            serving.cancel()
        }
    }

    private suspend fun echo(socket: TcpConnection): Failure {
        while (true) {
            val text = socket.read(TextCodec) { text: String -> text }.orReturn { return it }
            socket.write(text, TextCodec).orReturn { return it }
        }
    }

    private fun Outcome<*, *>.ok() = fold({ }, { error("failed: $it") })

    @Test
    fun messagesGoThereAndBackUntilThePeerFinishes() =
        runTest {
            val net = FakeNetwork(this)
            withPair(net) { client, served ->
                val echo = async { echo(served) }
                for (size in listOf(1, 100, 60_000, 3)) {
                    val text = "m".repeat(size)
                    client.write(text, TextCodec).ok()
                    assertEquals(text, client.read(TextCodec) { got: String -> got }.orReturn { error("failed: $it") })
                }
                client.closeInBackground()
                assertIs<End>(withTimeout(10.seconds) { echo.await() })
                assertEquals(LinkFailures.weClosed, client.read { }.fold({ error("read") }, { it }))
            }
        }

    @Test
    fun rawBytesAreReadUntilThePeersEnd() =
        runTest {
            val net = FakeNetwork(this)
            withPair(net) { client, served ->
                val got = StringBuilder()
                val end = async { served.readEach { got.append(readString()) } }
                val sent = bytesOf("hello")
                client.write(sent).ok()
                assertEquals(0, sent.remaining(), "the position moved past what was sent")
                client.closeWriteOrFail()
                assertEquals(End.PeerFinished, withTimeout(10.seconds) { end.await() })
                assertEquals("hello", got.toString())
                // The peer's end is of its direction only.
                served.write(bytesOf("bye")).ok()
                assertEquals("bye", client.read { readString() }.orReturn { error("failed: $it") })
            }
        }

    @Test
    fun aCloseEndsAWaitingRead() =
        runTest {
            val net = FakeNetwork(this)
            withPair(net) { client, _ ->
                val waiting = async { client.readEach { } }
                delay(100.milliseconds)
                client.closeInBackground()
                assertEquals<Any>(LinkFailures.weClosed, withTimeout(10.seconds) { waiting.await() })
            }
        }

    @Test
    fun theDeprecatedReadAnswersWhatAScopedOneKept() =
        runTest {
            val net = FakeNetwork(this)
            withPair(net) { client, served ->
                served.write(bytesOf("abc")).ok()
                client.read(atLeast = 3) { readByte() }.ok()
                served.write(bytesOf("d")).ok()
                assertEquals("bc", client.readString())
                assertEquals("d", client.readString())
            }
        }

    @Test
    fun concurrentSendsKeepEveryMessageWholeAndEachSendersInOrder() =
        runTest {
            val net = FakeNetwork(this)
            withPair(net) { client, served -> sendFromMany(client, served) }
        }

    @Test
    fun concurrentSendsOverTlsDoToo() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            if (cannotStartNodeTlsServerHere(ScopedSocketTests::class)) return@runTestNoTimeSkipping
            val server = startAlpnTlsServer(ServerAlpn.Absent)
            try {
                // It echoes, so the client reads its own messages back.
                connectTcp(
                    Dial(LOOPBACK, server.port),
                    TlsConfig.Insecure,
                    config = (TransportConfig.Default.leaked().withConnectTimeout(10.seconds)),
                ) {
                    val it = this
                    sendFromMany(it, it)
                }.orReturn { error("no connection: $it") }
            } finally {
                server.close()
            }
        }

    /** [SENDERS] at once on [to]: every message read on [from] is whole, and each sender's come in its order. */
    private suspend fun sendFromMany(
        to: TcpConnection,
        from: TcpConnection,
    ) = coroutineScope {
        val reading =
            async {
                val next = IntArray(SENDERS)
                repeat(SENDERS * EACH) {
                    from
                        .read(TextCodec) { text: String ->
                            val (sender, number, pad) = text.split(':')
                            assertEquals(next[sender.toInt()]++, number.toInt(), "sender $sender's order")
                            assertTrue(pad.length == sizeOf(sender.toInt(), number.toInt()) && pad.all { it == 'x' }, "torn: $text")
                        }.ok()
                }
            }
        (0 until SENDERS)
            .map { sender ->
                async {
                    repeat(EACH) { number -> to.queue("$sender:$number:${"x".repeat(sizeOf(sender, number))}", TextCodec).ok() }
                    to.flush().ok()
                }
            }.awaitAll()
        reading.await()
    }

    private fun sizeOf(
        sender: Int,
        number: Int,
    ): Int = (sender * 7919 + number * 104729) % 5000

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val SENDERS = 8
        const val EACH = 50
    }
}
