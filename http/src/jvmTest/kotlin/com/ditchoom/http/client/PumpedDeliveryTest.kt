package com.ditchoom.http.client

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.readText
import com.ditchoom.http.Authority
import com.ditchoom.http.Method
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpOptions
import com.ditchoom.tcp.transport
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Pieces delivered on the connection's thread ([PieceDelivery.ConnectionThread]) over real sockets, on the pump
 * threads: a handler that blocks holds up its own connection and those pinned to the same pump thread, and no
 * connection pinned to another; content arriving in several reads reaches the handler whole; what it throws is
 * rethrown by the call.
 */
class PumpedDeliveryTest {
    private val route = Route(Method.Get, ReplaySafety.Safe)
    private val origin = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val accepted = LinkedBlockingQueue<Socket>()
    private val acceptor =
        thread(isDaemon = true, name = "pumped-delivery-accept") {
            try {
                while (true) accepted.put(origin.accept())
            } catch (_: Exception) {
                // closed
            }
        }

    @AfterTest
    fun close() {
        origin.close()
        acceptor.join(5_000)
        accepted.forEach { it.close() }
    }

    private fun http(pumps: kotlinx.coroutines.CoroutineDispatcher): Http =
        httpForTest(
            TcpConnection.transport(
                Dial("127.0.0.1", origin.localPort),
                TransportConfig.Default.leaked(),
                options = TcpOptions.Default.withNoDelay(),
            ),
            Authority("127.0.0.1:${origin.localPort}"),
            BufferFactory.Default,
            HttpSettings.Default.withDispatcher(pumps),
        )

    /** The next connection's server side, once its request head was read whole. */
    private fun nextRequest(): Socket {
        val s = accepted.poll(10, TimeUnit.SECONDS) ?: error("no connection")
        s.readRequestHead { "a new connection" }
        return s
    }

    /** Reads one request head whole; fails at once at the end of the stream, or after 10 s without a byte. */
    private fun Socket.readRequestHead(evidence: () -> String) {
        soTimeout = 10_000
        val got = StringBuilder()
        var tail = 0
        while (tail != 0x0D0A0D0A) {
            val b =
                try {
                    getInputStream().read()
                } catch (e: SocketTimeoutException) {
                    throw AssertionError("no request head within 10 s, got \"$got\": ${evidence()}", e)
                }
            if (b < 0) throw AssertionError("the client ended the connection before a request head, got \"$got\": ${evidence()}")
            got.append(b.toChar())
            check(got.length <= 16 * 1024) { "a request head past 16 KiB: ${evidence()}" }
            tail = (tail shl 8) or b
        }
    }

    private fun Socket.send(text: String) {
        getOutputStream().write(text.toByteArray(Charsets.ISO_8859_1))
        getOutputStream().flush()
    }

    private suspend fun get(
        http: Http,
        each: PieceHandler,
    ): Outcome<Unit> {
        val ex = http.begin(route)
        ex.path("/")
        return ex.readEach(PieceDelivery.ConnectionThread(each))
    }

    private suspend fun getText(http: Http): Outcome<String> {
        val ex = http.begin(route)
        ex.path("/")
        return ex.read(Bodies.Text)
    }

    /**
     * [pumps] that says when the second connection's first turn is handed to its lane: the moment, with nothing else running on
     * a held lane, at which "B waits" is true or false, so the test needs no clock to give it the chance to go on.
     */
    private class WatchedPumps(
        private val pumps: Pumps,
    ) : kotlinx.coroutines.CoroutineDispatcher(),
        PinnedPumps {
        private val pins =
            java.util.concurrent.atomic
                .AtomicInteger()
        val secondHandedOver = CountDownLatch(1)

        /** The thread the second connection's first turn ran on: a turn runs only when its thread is free. */
        val secondRanOn = AtomicReference<Thread?>(null)

        override fun pin(): kotlinx.coroutines.CoroutineDispatcher {
            val lane = pumps.pin()
            if (pins.incrementAndGet() != 2) return lane
            return object : kotlinx.coroutines.CoroutineDispatcher() {
                override fun dispatch(
                    context: kotlin.coroutines.CoroutineContext,
                    block: Runnable,
                ) {
                    val recording =
                        Runnable {
                            secondRanOn.compareAndSet(null, Thread.currentThread())
                            block.run()
                        }
                    lane.dispatch(context, recording)
                    secondHandedOver.countDown()
                }
            }
        }

        override fun dispatch(
            context: kotlin.coroutines.CoroutineContext,
            block: Runnable,
        ) = pumps.dispatch(context, block)
    }

    /** A blocks in its handler on the first pump thread while B, pinned after it, goes through; then A finishes. */
    private fun blockedHandlerAgainst(
        lanes: Int,
        otherGoesOn: Boolean,
    ) = runBlocking(Dispatchers.Default) {
        val pumps = WatchedPumps(Pumps(lanes, name = "pumped-delivery-$lanes"))
        val a = http(pumps)
        val b = http(pumps)
        try {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            var got = 0
            val handlerThread = AtomicReference<Thread?>(null)
            val callA =
                async {
                    get(a) { piece ->
                        got += piece.remaining()
                        handlerThread.compareAndSet(null, Thread.currentThread())
                        entered.countDown()
                        release.await(10, TimeUnit.SECONDS)
                    }
                }
            val serverA = nextRequest()
            serverA.send("HTTP/1.1 200 OK\r\ncontent-length: 10\r\n\r\nhello")
            assertTrue(entered.await(10, TimeUnit.SECONDS), "A's handler got its first piece")
            val callB = async { getText(b) }
            if (otherGoesOn) {
                nextRequest().send("HTTP/1.1 200 OK\r\ncontent-length: 3\r\n\r\ntwo")
                assertEquals("two", withTimeout(5.seconds) { callB.await() }.value(), "B, on another pump thread, goes on")
            } else {
                // Its dial is a turn on the blocked thread too: not even its connection is made until A's handler returns.
                assertTrue(pumps.secondHandedOver.await(10, TimeUnit.SECONDS), "B's first turn went to A's blocked pump thread")
                assertFalse(callB.isCompleted, "B, pinned to the same pump thread, waits for A's handler")
            }
            release.countDown()
            serverA.send("world")
            if (!otherGoesOn) nextRequest().send("HTTP/1.1 200 OK\r\ncontent-length: 3\r\n\r\ntwo")
            withTimeout(5.seconds) { callA.await() }.value()
            assertEquals(10, got)
            if (!otherGoesOn) {
                // B's first turn could only run once A's handler left the one thread of the lane: it ran on that very thread.
                assertSame(handlerThread.get(), pumps.secondRanOn.get(), "B's turn ran on the thread A's handler held")
            }
            assertEquals("two", withTimeout(5.seconds) { callB.await() }.value())
        } finally {
            a.endNow()
            b.endNow()
        }
    }

    @Test
    fun aBlockedHandlerHoldsUpNoConnectionOnAnotherPumpThread() = blockedHandlerAgainst(lanes = 2, otherGoesOn = true)

    @Test
    fun aBlockedHandlerHoldsUpTheConnectionsOnItsOwnPumpThread() = blockedHandlerAgainst(lanes = 1, otherGoesOn = false)

    @Test
    fun contentInSeveralReadsReachesTheHandlerWholeAndTheConnectionIsReused() =
        runBlocking(Dispatchers.Default) {
            val http = http(Pumps(1, name = "pumped-delivery-whole"))
            try {
                val text = StringBuilder()
                val call = async { get(http) { piece -> text.append(piece.readText(piece.remaining())) } }
                val server = nextRequest()
                server.send("HTTP/1.1 200 OK\r\ntransfer-encoding: chunked\r\n\r\n5\r\nhello\r\n")
                delay(50.milliseconds)
                server.send("6\r\n world\r\n0\r\n\r\n")
                withTimeout(5.seconds) { call.await() }.value()
                assertEquals("hello world", text.toString())
                val next = async { getText(http) }
                // The same connection: no new accept, the next request read on it.
                server.readRequestHead {
                    val pool = http.core.pool
                    "${pool.dialled.load()} dialled, ${pool.idleCount()} idle, ${pool.lentCount()} lent, ${accepted.size} accepted beside this one"
                }
                server.send("HTTP/1.1 200 OK\r\ncontent-length: 2\r\n\r\nok")
                assertEquals("ok", withTimeout(5.seconds) { next.await() }.value())
                assertTrue(accepted.isEmpty(), "the connection was reused")
            } finally {
                http.endNow()
            }
        }

    @Test
    fun whatTheHandlerThrowsIsRethrownAndTheConnectionEnded() =
        runBlocking(Dispatchers.Default) {
            val http = http(Pumps(1, name = "pumped-delivery-throw"))
            val boom = IllegalStateException("boom")
            try {
                val call = async { runCatching { get(http) { throw boom } } }
                val server = nextRequest()
                server.send("HTTP/1.1 200 OK\r\ncontent-length: 10\r\n\r\nhello")
                assertSame(boom, withTimeout(5.seconds) { call.await() }.exceptionOrNull())
                // The connection the handler left is aborted, not finished: the caller left mid-content, so the connection
                // is retired through Conn.abort (a zero-deadline close, Next.abort), which a transport carries as a reset
                // (owner 12-11: abort = RST on every platform). The server sees the reset, never a graceful end.
                server.soTimeout = 5_000
                val seen = runCatching { server.getInputStream().read() }
                assertTrue(
                    seen.exceptionOrNull() is java.net.SocketException,
                    "the connection was reset by the client, saw ${seen.getOrNull() ?: seen.exceptionOrNull()}",
                )
                val next = async { getText(http) }
                nextRequest().send("HTTP/1.1 200 OK\r\ncontent-length: 2\r\n\r\nok")
                assertEquals("ok", withTimeout(5.seconds) { next.await() }.value())
            } finally {
                http.endNow()
            }
        }
}
