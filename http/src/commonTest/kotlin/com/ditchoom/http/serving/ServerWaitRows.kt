@file:OptIn(
    com.ditchoom.http.InternalHttpApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
    ExperimentalCoroutinesApi::class,
)

package com.ditchoom.http.serving

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.buffer.writeText
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Responded
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.h2.client.Http2Peer
import com.ditchoom.http.h2.server.Http2ClientPeer
import com.ditchoom.http.h2.server.Http2ServerExchange
import com.ditchoom.http.h2.server.StreamedAnswer
import com.ditchoom.http.h2.server.http2Kind
import com.ditchoom.http.server.HttpListener
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.http.server.ServerExchange
import com.ditchoom.http.server.ServerWaits
import com.ditchoom.io.Deadline
import com.ditchoom.io.ReceiveStream
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Fields
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.testkit.FakeTcpConnection
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.testkit.net.connectTcp
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/** What a client of one version says, as bytes, and how it hears that the server ends the connection. */
internal interface Speaks {
    /** What comes before the first request. */
    val hello: ByteArray

    fun head(method: String): ByteArray

    /** One byte of a request's content. */
    val piece: ByteArray

    /** Whether [heard], all the server said, says that the connection is ending. */
    fun saysTheEnd(heard: ByteArray): Boolean
}

internal object SpeaksHttp1 : Speaks {
    override val hello = ByteArray(0)

    override fun head(method: String) =
        "$method / HTTP/1.1\r\nHost: h\r\n${if (method == "POST") "Content-Length: 100\r\n" else ""}\r\n".encodeToByteArray()

    override val piece = byteArrayOf('x'.code.toByte())

    override fun saysTheEnd(heard: ByteArray) = "connection: close" in heard.decodeToString()
}

/** A client that opens stream windows of [window] bytes. */
internal class SpeaksHttp2(
    window: Int = 8 * 1024 * 1024,
) : Speaks {
    override val hello =
        "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".encodeToByteArray() +
            Http2ClientPeer.frame(Http2Peer.SETTINGS, 0, 0, byteArrayOf(0, 4) + Http2ClientPeer.int32(window)) +
            Http2ClientPeer.frame(Http2Peer.SETTINGS, Http2Peer.ACK, 0) +
            Http2ClientPeer.frame(Http2Peer.WINDOW_UPDATE, 0, 0, Http2ClientPeer.int32(8 * 1024 * 1024))

    // :method from the static table (RFC 7541), :scheme http, :path /, and :authority as a literal.
    override fun head(method: String): ByteArray {
        val get = method == "GET"
        val block = byteArrayOf(if (get) 0x82.toByte() else 0x83.toByte(), 0x86.toByte(), 0x84.toByte(), 0x01, 1, 'h'.code.toByte())
        return Http2ClientPeer.frame(Http2Peer.HEADERS, Http2Peer.END_HEADERS or if (get) Http2ClientPeer.END_STREAM else 0, 1, block)
    }

    override val piece = Http2ClientPeer.frame(Http2Peer.DATA, 0, 1, byteArrayOf('x'.code.toByte()))

    override fun saysTheEnd(heard: ByteArray) = framesOf(heard).any { it == Http2Peer.GOAWAY }

    companion object {
        /** The types of the whole frames in [bytes]. */
        fun framesOf(bytes: ByteArray): List<Int> {
            val types = ArrayList<Int>()
            var at = 0
            while (at + 9 <= bytes.size) {
                types += bytes[at + 3].toInt()
                at +=
                    9 +
                    ((bytes[at].toInt() and 0xFF) shl 16 or ((bytes[at + 1].toInt() and 0xFF) shl 8) or (bytes[at + 2].toInt() and 0xFF))
            }
            return types
        }
    }
}

/** A server over a [FakeNetwork] and one client that says bytes to it, in virtual time. */
internal class Waited(
    private val test: TestScope,
    private val kind: (TransportConfig, ServerWaits, CoroutineDispatcher) -> ServerKind<ServerExchange>,
) {
    private val net = FakeNetwork(test)
    val link = CompletableDeferred<FakeTcpConnection>()
    var heard = ByteArray(0)
        private set

    /** When the server said that it ends the connection, or ended it. */
    val told = CompletableDeferred<Long>()

    suspend fun serving(
        waits: ServerWaits,
        speaks: Speaks,
        onRequest: suspend ServerExchange.(FakeTcpConnection) -> Responded = { respond(Status.Ok) },
    ): TcpConnection {
        val config = net.config(TransportConfig.Default.leaked())
        val inner = kind(config, waits, StandardTestDispatcher(test.testScheduler))
        val seen =
            ServerKind(inner.name, inner.protocols) { connection, handler, onThrow, runner ->
                link.complete(connection.engine as FakeTcpConnection)
                inner.links.of(connection, handler, onThrow, runner)
            }
        val bound = CompletableDeferred<HttpListener<ServerExchange>>()
        net.host("server.test") {
            launch {
                val owner = ConnectionScope(test.backgroundScope, config)
                val listener = net.bindTcp(owner, BindTo.anyAddress(Port(80)), ServerTls.Plaintext).fold({ it }, { fail("not bound: $it") })
                val server = owner.serverOn(listener, seen, config, OnThrow.Cut).fold({ it }, { fail("not bound: $it") })
                bound.complete(server)
                server.serve { onRequest(link.await()) }
            }
        }
        bound.await().let { }
        val client =
            net
                .connectTcp(ConnectionScope(test.backgroundScope, config), Dial("server.test", 80), ClientTls.Plaintext)
                .fold({ it }, { fail("no connection: $it") })
        test.backgroundScope.launch {
            client
                .readEach {
                    while (remaining > 0) heard += readByte()
                    if (speaks.saysTheEnd(heard)) told.complete(test.currentTime)
                }.let { }
            told.complete(test.currentTime)
        }
        if (speaks.hello.isNotEmpty()) client.say(speaks.hello)
        return client
    }

    /** Let what was said arrive and be answered, in no time. */
    fun settle() = test.testScheduler.runCurrent()
}

internal suspend fun TcpConnection.say(bytes: ByteArray) = write { bytes.forEach { writeByte(it) } }.fold({}, { fail("not written: $it") })

/** No wait at all, so that a row sets the one it is about and nothing else can be what ended it. */
private val none =
    ServerWaits.Default
        .withHead(Deadline.UntilClosed)
        .withContent(Deadline.UntilClosed)
        .withWrite(Deadline.UntilClosed)
        .withIdle(Deadline.UntilClosed)

private val WAIT = 20.seconds

/**
 * Each of [ServerWaits], the same rows for every version and every bind: a client that makes the server wait is let go of when that wait passed and not
 * at another time, and a server told to wait for good does. In virtual time.
 */
abstract class ServerWaitRows internal constructor(
    private val kind: (TransportConfig, ServerWaits, CoroutineDispatcher) -> ServerKind<ServerExchange>,
    private val speaks: Speaks,
) {
    /** Says a head but for its last byte, one byte of it ten seconds late, and answers when the server ended that. */
    private suspend fun TestScope.slowHead(waits: ServerWaits): Waited {
        val run = Waited(this, kind)
        val client = run.serving(waits, speaks)
        delay(1.seconds)
        val head = speaks.head("GET")
        client.say(head.copyOf(head.size - 2))
        delay(10.seconds)
        client.say(byteArrayOf(head[head.size - 2]))
        return run
    }

    @Test
    fun aHeadIsWaitedForInAllFromItsFirstByte() =
        runTest { assertEquals(1_000 + WAIT.inWholeMilliseconds, slowHead(none.withHead(WAIT)).told.await()) }

    /** Says a request whose content comes a byte every fifteen seconds, three of them, and answers when the handler's reads ended. */
    private suspend fun TestScope.slowContent(waits: ServerWaits): Pair<Waited, CompletableDeferred<Long>> {
        val ended = CompletableDeferred<Long>()
        val run = Waited(this, kind)
        val client =
            run.serving(waits, speaks) {
                request.body.readEach { skip() }.let { ended.complete(currentTime) }
                respond(Status.Ok)
            }
        client.say(speaks.head("POST"))
        repeat(3) {
            delay(15.seconds)
            client.say(speaks.piece)
        }
        return run to ended
    }

    @Test
    fun contentIsWaitedForFromItsLastByte() =
        runTest { assertEquals(45_000 + WAIT.inWholeMilliseconds, slowContent(none.withContent(WAIT)).second.await()) }

    /** The client takes nothing from the first byte of the answer's content on: when the handler's writes ended. */
    private suspend fun TestScope.untaken(waits: ServerWaits): CompletableDeferred<Long> {
        val ended = CompletableDeferred<Long>()
        val run = Waited(this, kind)
        val client =
            run.serving(waits, speaks) { link ->
                respond(Status.Ok, Fields.Empty) {
                    link.stallSends()
                    var why: Failure? = null
                    while (why == null) why = write { writeText(BLOCK) }.fold({ null }, { it })
                    ended.complete(currentTime)
                }
            }
        client.say(speaks.head("GET"))
        return ended
    }

    @Test
    fun aClientThatTakesNothingIsWaitedFor() =
        runTest {
            val at = untaken(none.withWrite(WAIT)).await()
            assertTrue(at in WAIT.inWholeMilliseconds..(WAIT * 5 / 4).inWholeMilliseconds, "ended after $at ms")
        }

    @Test
    fun aConnectionWithNoRequestIsKeptForItsIdleWait() =
        runTest {
            val run = Waited(this, kind)
            run.serving(none.withIdle(WAIT), speaks).let { }
            assertEquals(WAIT.inWholeMilliseconds, run.told.await())
        }

    @Test
    fun theIdleWaitBeginsWithTheEndOfTheLastRequest() =
        runTest {
            val run = Waited(this, kind)
            val client =
                run.serving(none.withIdle(WAIT), speaks) {
                    delay(60.seconds)
                    respond(Status.Ok)
                }
            delay(5.seconds)
            client.say(speaks.head("GET"))
            assertEquals(65_000 + WAIT.inWholeMilliseconds, run.told.await())
        }

    @Test
    fun aServerToldToWaitForGoodDoes() =
        runTest {
            val head = slowHead(none)
            val (content, read) = slowContent(none)
            val written = untaken(none)
            val quiet = Waited(this, kind).also { it.serving(none, speaks).let { } }
            delay(1.days)
            assertFalse(head.told.isCompleted, "a head")
            assertFalse(content.told.isCompleted || read.isCompleted, "content")
            assertFalse(written.isCompleted, "a write")
            assertFalse(quiet.told.isCompleted, "a connection at rest")
        }

    private companion object {
        val BLOCK = "x".repeat(16 * 1024)
    }
}

private val both: (TransportConfig, ServerWaits, CoroutineDispatcher) -> ServerKind<ServerExchange> =
    { config, waits, pump -> httpKind(config, HttpServerOptions.Default.withWaits(waits).withDispatcher(pump)) }

private val http2: (TransportConfig, ServerWaits, CoroutineDispatcher) -> ServerKind<ServerExchange> =
    { config, waits, pump -> http2Kind(config, HttpServerOptions.Default.withWaits(waits).withDispatcher(pump)) }

/** [ServerWaitRows] of `bindHttp`, with an HTTP/1.1 client. */
class BindHttpWaitsByHttp1Test : ServerWaitRows(both, SpeaksHttp1)

/** [ServerWaitRows] of `bindHttp`, with an HTTP/2 client. */
class BindHttpWaitsByHttp2Test : ServerWaitRows(both, SpeaksHttp2())

/** [ServerWaitRows] of `bindHttp2`, and what only a stream has. */
class Http2ServerWaitsTest : ServerWaitRows(http2, SpeaksHttp2()) {
    /** The link takes everything and the client opens no window: its stream is reset, and the connection stays. */
    @Test
    fun aClientThatOpensNoWindowIsWaitedFor() =
        runTest {
            val ended = CompletableDeferred<Long>()
            val run = Waited(this, http2)
            val speaks = SpeaksHttp2(window = 0)
            val client =
                run.serving(none.withWrite(WAIT), speaks) {
                    respond(Status.Ok, Fields.Empty) {
                        while (write { writeText("x") }.fold({ true }, { false })) Unit
                        ended.complete(currentTime)
                    }
                }
            client.say(speaks.head("GET"))
            assertEquals(WAIT.inWholeMilliseconds, ended.await())
            run.settle()
            assertTrue(SpeaksHttp2.framesOf(run.heard).any { it == Http2Peer.RST_STREAM }, "the stream was reset")
            assertFalse(run.told.isCompleted, "the connection stays")
        }

    /** A stream whose answer is open is a tunnel to who holds it: nobody owes it a byte, and its silence ends nothing. */
    @Test
    fun aStreamedAnswerIsNotEndedByTheWaitForContent() =
        runTest {
            val read = ArrayList<Long>()
            val run = Waited(this, http2)
            val speaks = SpeaksHttp2()
            val client =
                run.serving(none.withContent(WAIT), speaks) {
                    val begun = (this as Http2ServerExchange).answerStreaming(ResponseHead(Status.Ok, HttpVersion.Http2, Fields.Empty))
                    val stream = (begun as StreamedAnswer.Begun).stream
                    val reads =
                        object : ReceiveStream {
                            override val readPolicy: Deadline get() = Deadline.UntilClosed

                            @com.ditchoom.io.InternalIoApi
                            override val scopedReads: ScopedReads get() = stream.scopedReads
                        }
                    reads
                        .readEach {
                            skip()
                            read += currentTime
                        }.let { read += -currentTime }
                    stream.ended()
                }
            client.say(speaks.head("POST"))
            val quiet: Duration = 5.hours
            repeat(2) {
                delay(quiet)
                client.say(speaks.piece)
            }
            run.settle()
            assertEquals(listOf(quiet.inWholeMilliseconds, 2 * quiet.inWholeMilliseconds), read)
        }
}
