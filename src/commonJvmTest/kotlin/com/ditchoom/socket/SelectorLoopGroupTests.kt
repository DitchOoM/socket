package com.ditchoom.socket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.flow.writeFully
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.data.readString
import com.ditchoom.data.writeString
import com.ditchoom.socket.nio.BaseClientSocket
import com.ditchoom.socket.nio.SelectorServerSocket
import com.ditchoom.socket.nio.seat.JvmTcpTransport
import com.ditchoom.socket.nio.seat.jvmTcpTransport
import com.ditchoom.socket.nio.util.SelectorLoop
import com.ditchoom.socket.nio.util.SelectorLoopGroup
import com.ditchoom.socket.nio.util.read
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.channels.SelectableChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.IdentityHashMap
import kotlin.coroutines.CoroutineContext
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The non-blocking NIO path (`useAsyncChannels = false`, `useNioBlocking = false`, and a listener built with
 * `SelectorServerSocket`) runs every connection on a few shared selector loops: no thread and
 * no selector per connection, deadlines owned by the loop, a closed socket failing its own waiters, and no
 * user code on a loop thread.
 */
class SelectorLoopGroupTests {
    private var savedAsync = true
    private var savedBlocking = false
    private var savedTransport = JvmTcpTransport.Default

    @BeforeTest
    fun useTheSelectorLoops() {
        savedAsync = useAsyncChannels
        savedBlocking = useNioBlocking
        useAsyncChannels = false
        useNioBlocking = false
        savedTransport = jvmTcpTransport
        // These tests are about the NIO and NIO2 implementations themselves: they run on them whatever -PjvmTcpTransport says.
        jvmTcpTransport = JvmTcpTransport.Default
    }

    @AfterTest
    fun restore() {
        jvmTcpTransport = savedTransport
        useAsyncChannels = savedAsync
        useNioBlocking = savedBlocking
    }

    private fun loopThreads() = Thread.getAllStackTraces().keys.count { it.name.startsWith("socket-nio") }

    private fun listener() = SelectorServerSocket()

    private suspend fun parkedOn(socket: ClientSocket) = (socket as BaseClientSocket).parkedWaiters()

    /** Runs [block] with a connected pair: the accepted side and a client. */
    private suspend fun usingPair(block: suspend CoroutineScope.(server: ClientSocket, client: ClientSocket) -> Unit) =
        coroutineScope {
            val listener = listener()
            val accepted = CompletableDeferred<ClientSocket>()
            val flow = listener.bind(0, "127.0.0.1")
            val acceptor = launch { flow.collect { accepted.complete(it) } }
            val client = ClientSocket.connect(listener.port(), "127.0.0.1")
            val server = accepted.await()
            try {
                block(server, client)
            } finally {
                client.close()
                server.close()
                listener.close()
                acceptor.cancel()
            }
        }

    private fun withPair(block: suspend CoroutineScope.(server: ClientSocket, client: ClientSocket) -> Unit) =
        runBlocking(Dispatchers.IO) { withTimeout(30.seconds) { usingPair(block) } }

    /** Forty connections cost a registration each on at most four loop threads. */
    @Test
    fun manyConnectionsShareAFewLoopThreads() =
        runBlocking(Dispatchers.IO) {
            withTimeout(60.seconds) {
                val connections = 40
                val listener = listener()
                val flow = listener.bind(0, "127.0.0.1")
                val echoes =
                    launch {
                        flow.collect { peer ->
                            launch {
                                try {
                                    peer.writeString(peer.readString())
                                } finally {
                                    peer.close()
                                }
                            }
                        }
                    }
                val clients = List(connections) { ClientSocket.connect(listener.port(), "127.0.0.1") }
                try {
                    clients
                        .mapIndexed { i, c ->
                            async {
                                c.writeString("ping-$i")
                                assertEquals("ping-$i", c.readString())
                            }
                        }.awaitAll()
                    val threads = loopThreads()
                    assertTrue(threads in 1..4, "$connections connections ran on $threads loop threads, expected 1..4")
                } finally {
                    clients.forEach { it.close() }
                    listener.close()
                    echoes.cancel()
                }
            }
        }

    /** The loop enforces the deadline, and a read that timed out leaves the connection readable (and a new operation works). */
    @Test
    fun aReadDeadlineIsEnforcedByTheLoopAndLeavesTheConnectionUsable() =
        withPair { server, client ->
            val started = System.nanoTime()
            assertFailsWith<SocketTimeoutException> { client.read(200.milliseconds) }
            val waited = (System.nanoTime() - started).nanoseconds
            assertTrue(waited >= 150.milliseconds && waited < 5.seconds, "timed out after $waited")
            server.writeString("late")
            assertEquals("late", client.readString())
            // And a fresh round trip on the same socket after the timeout.
            client.writeString("again")
            assertEquals("again", server.readString())
        }

    /** A read parked with no deadline ends, typed, when its own socket closes: the shared selector stays open. */
    @Test
    fun closingASocketFailsItsPendingRead() =
        withPair { _, client ->
            val pending = async(Dispatchers.IO) { runCatching { client.read(Duration.INFINITE) } }
            delay(200)
            client.close()
            val ended = withTimeout(5.seconds) { pending.await() }.exceptionOrNull()
            assertTrue(ended is SocketClosedException, "the read ended as $ended")
        }

    /** One connection closing does not disturb another that shares its loop. */
    @Test
    fun aClosedSocketLeavesItsNeighbourOnTheLoopWorking() =
        withPair { server, client ->
            usingPair { server2, client2 ->
                client2.close()
                server2.close()
                server.writeString("still here")
                assertEquals("still here", client.readString())
            }
        }

    /** A continuation with no dispatcher to leave through must not run on the loop thread. */
    @Test
    fun aCallerWithNoDispatcherIsNotResumedOnALoopThread() =
        withPair { server, client ->
            val thread = resumedOnWhenReadUnder(Dispatchers.Unconfined, server, client)
            assertTrue(!thread.startsWith("socket-nio"), "the caller's code ran on the loop thread $thread")
        }

    /** The same for a dispatcher that says it needs no dispatch (an `UnconfinedTestDispatcher` does): not only an identity check. */
    @Test
    fun aDispatcherThatNeverDispatchesIsNotResumedOnALoopThread() =
        withPair { server, client ->
            val thread = resumedOnWhenReadUnder(InlineDispatcher, server, client)
            assertTrue(!thread.startsWith("socket-nio"), "the caller's code ran on the loop thread $thread")
        }

    /** An interceptor that is not a dispatcher at all is unknown, so it is treated as inline. */
    @Test
    fun aCustomInterceptorIsNotResumedOnALoopThread() =
        withPair { server, client ->
            val thread = resumedOnWhenReadUnder(PassThroughInterceptor, server, client)
            assertTrue(!thread.startsWith("socket-nio"), "the caller's code ran on the loop thread $thread")
        }

    private suspend fun CoroutineScope.resumedOnWhenReadUnder(
        context: CoroutineContext,
        server: ClientSocket,
        client: ClientSocket,
    ): String {
        val resumedOn = CompletableDeferred<String>()
        val reader =
            launch(context) {
                val result = client.read(10.seconds)
                (result as? ReadResult.Data)?.buffer?.freeIfNeeded()
                resumedOn.complete(Thread.currentThread().name)
            }
        delay(200)
        server.writeString("x")
        val thread = withTimeout(5.seconds) { resumedOn.await() }
        reader.join()
        return thread
    }

    /** A dispatcher that throws when asked to dispatch (a closed single-thread context) must not take the loop, or its neighbours, with it. */
    @Test
    fun aDispatcherThatThrowsDoesNotFailOtherSockets() =
        withPair { server, client ->
            usingPair { server2, client2 ->
                val dispatcher = ClosingDispatcher()
                // Its own scope: a coroutine whose dispatcher refuses its resume can never finish, so nothing may wait for it.
                CoroutineScope(dispatcher).launch {
                    runCatching { client.read(10.seconds) }
                }
                delay(200)
                // Now the caller's dispatcher closes under the parked read, as a closed single-thread context does.
                dispatcher.closed = true
                server.writeString("to the broken one")
                delay(300)
                // The loop is alive and another socket on the same loops is served.
                server2.writeString("hello")
                assertEquals("hello", client2.readString())
            }
        }

    /** A loop whose thread cannot start is not left reachable: the caller gets a typed error, and the next call starts a loop. */
    @Test
    fun aLoopThatFailsToStartIsNotLeftBehind() {
        val selector = Selector.open()
        try {
            val failure =
                assertFailsWith<SocketConnectionException.Other> {
                    SelectorLoop.of(selector) { throw OutOfMemoryError("unable to create native thread") }
                }
            assertEquals(ConnectionFailureReason.OutOfMemory, failure.reason)
            assertTrue(SelectorLoop.of(selector).isRunning)
            val group = SelectorLoopGroup(1) { throw OutOfMemoryError("unable to create native thread") }
            assertFailsWith<SocketConnectionException.Other> { group.next() }
            assertTrue(group.running().isEmpty())
        } finally {
            selector.close()
        }
    }

    @Test
    fun theLoopCountIsClampedToASaneRange() {
        assertEquals(1, SelectorLoopGroup.loopCount(0))
        assertEquals(1, SelectorLoopGroup.loopCount(-3))
        assertEquals(16, SelectorLoopGroup.loopCount(1000))
        assertEquals(4, SelectorLoopGroup.loopCount(SelectorLoopGroup.defaultLoopCount(64)))
        assertEquals(1, SelectorLoopGroup.loopCount(SelectorLoopGroup.defaultLoopCount(1)))
        assertEquals(3, SelectorLoopGroup.loopCount(3))
    }

    /** A read and a write waiting on one socket are cancelled independently: each leaves the other waiting and nothing dead behind. */
    @Test
    fun cancellingAReadAndAWriteIndependentlyLeavesNoWaiterBehind() =
        withPair { server, client ->
            val reader = launch(Dispatchers.IO) { runCatching { client.read(Duration.INFINITE) } }
            val chunk = BufferFactory.Default.allocate(1 shl 20)
            val writer =
                launch(Dispatchers.IO) {
                    try {
                        while (true) {
                            chunk.position(0)
                            chunk.setLimit(chunk.capacity)
                            client.writeFully(chunk, Duration.INFINITE)
                        }
                    } catch (_: Exception) {
                        // cancelled, or the connection closed under it
                    }
                }
            // The peer reads nothing, so the send buffer fills and the writer waits for OP_WRITE.
            awaitUntil(
                state = { "parked=${parkedOn(client)} writerActive=${writer.isActive} readerActive=${reader.isActive} client=$client" },
            ) {
                parkedOn(client) == 2 && writer.isActive && reader.isActive
            }
            writer.cancelAndJoin()
            awaitUntil { parkedOn(client) == 1 }
            assertTrue(reader.isActive, "cancelling the writer must not end the reader")
            // The reader still waits and is still woken by the peer.
            server.writeString("x")
            withTimeout(5.seconds) { reader.join() }
            awaitUntil { parkedOn(client) == 0 }
            // Cancel the other way round: a reader cancelled while a later write completes does not hit a dead continuation.
            val second = launch(Dispatchers.IO) { runCatching { client.read(Duration.INFINITE) } }
            awaitUntil { parkedOn(client) == 1 }
            second.cancelAndJoin()
            awaitUntil { parkedOn(client) == 0 }
            server.writeString("y")
            assertEquals("y", client.readString())
        }

    /** Closing a socket under both a waiting reader and a waiting writer fails each of them exactly once, typed. */
    @Test
    fun closingUnderAReaderAndAWriterFailsEachOnce() =
        withPair { _, client ->
            val readerOutcomes =
                java.util.concurrent.atomic
                    .AtomicInteger()
            val writerOutcomes =
                java.util.concurrent.atomic
                    .AtomicInteger()
            val reader =
                async(Dispatchers.IO) {
                    runCatching { client.read(Duration.INFINITE) }.also { readerOutcomes.incrementAndGet() }
                }
            val chunk = BufferFactory.Default.allocate(1 shl 20)
            val writer =
                async(Dispatchers.IO) {
                    runCatching {
                        while (true) {
                            chunk.position(0)
                            chunk.setLimit(chunk.capacity)
                            client.writeFully(chunk, Duration.INFINITE)
                        }
                    }.also { writerOutcomes.incrementAndGet() }
                }
            awaitUntil(
                state = { "parked=${parkedOn(client)} writerActive=${writer.isActive} readerActive=${reader.isActive} client=$client" },
            ) {
                parkedOn(client) == 2 && reader.isActive && writer.isActive
            }
            delay(300)
            client.close()
            val read = withTimeout(5.seconds) { reader.await() }.exceptionOrNull()
            val write = withTimeout(5.seconds) { writer.await() }.exceptionOrNull()
            assertIs<SocketClosedException>(read, "the read ended as $read")
            assertTrue(write is SocketClosedException || write is SocketException, "the write ended as $write")
            delay(200)
            assertEquals(1, readerOutcomes.get())
            assertEquals(1, writerOutcomes.get())
        }

    /**
     * After many open/close cycles the shared loops hold no parked entry and no key for this test's closed sockets.
     * Only this test's own channels are counted: other sockets in the JVM may hold registrations on the shared loops.
     */
    @Test
    fun theLoopsReturnToNothingParkedAfterManyOpenCloseCycles() =
        runBlocking(Dispatchers.IO) {
            withTimeout(120.seconds) {
                val owners = IdentityHashMap<SelectableChannel, String>()
                repeat(60) {
                    val listener = listener()
                    val flow = listener.bind(0, "127.0.0.1")
                    listener.boundChannels().forEach { channel -> owners[channel] = "iteration $it's listener" }
                    val accepted = CompletableDeferred<ClientSocket>()
                    val acceptor = launch { flow.collect { accepted.complete(it) } }
                    val client = ClientSocket.connect(listener.port(), "127.0.0.1")
                    owners[(client as BaseClientSocket).channel] = "iteration $it's client"
                    val server =
                        withTimeoutOrNull(10.seconds) { accepted.await() }
                            ?: fail(
                                "iteration $it: the listener on port ${listener.port()} accepted nothing in 10 s, though client " +
                                    "${client.localPort()} -> ${client.remotePort()} connected to that port",
                            )
                    owners[(server as BaseClientSocket).channel] = "iteration $it's accepted socket"
                    client.writeString("a")
                    assertEquals("a", server.readString())
                    // Leave a read waiting on each side when the sockets close, half of the time.
                    val pendingClient = if (it % 2 == 0) async { runCatching { client.read(Duration.INFINITE) } } else null
                    delay(5)
                    client.close()
                    server.close()
                    listener.close()
                    acceptor.cancel()
                    pendingClient?.await()
                }
                awaitUntil(10.seconds, state = { "registrations left behind: ${leftBehind(owners)}" }) { leftBehind(owners).isEmpty() }
            }
        }

    /** Each of [owners]' channels still on a shared loop: its owner, the loop, and how many waiters are parked on it. */
    private suspend fun leftBehind(owners: IdentityHashMap<SelectableChannel, String>): List<String> =
        SelectorLoopGroup.shared.running().flatMap { loop ->
            loop
                .registeredChannels()
                .filter { owners.containsKey(it) }
                .map { "${owners[it]} on ${loop.name} with ${loop.parkedWaiters(it)} parked" }
        }

    /**
     * Commands posted from many threads against a loop that is about to sleep: every wait is woken within a bound
     * (a lost wake-up would hang one of them, and this fails on the timeout).
     */
    @Test
    fun manyConcurrentWaitsAreAllWokenWithinABound() =
        runBlocking<Unit>(Dispatchers.IO) {
            withTimeout(90.seconds) {
                val listener = listener()
                val flow = listener.bind(0, "127.0.0.1")
                val echoes =
                    launch {
                        flow.collect { peer ->
                            launch {
                                try {
                                    while (true) {
                                        val r = peer.read(Duration.INFINITE)
                                        if (r !is ReadResult.Data) break
                                        peer.writeFully(r.buffer, Duration.INFINITE)
                                        r.buffer.freeIfNeeded()
                                    }
                                } catch (_: Exception) {
                                }
                            }
                        }
                    }
                val clients = List(32) { ClientSocket.connect(listener.port(), "127.0.0.1") }
                try {
                    clients
                        .map { c ->
                            async(Dispatchers.Default) {
                                repeat(100) { i ->
                                    c.writeString("m$i")
                                    assertEquals("m$i", c.readString(deadline = 5.seconds))
                                }
                            }
                        }.awaitAll()
                } finally {
                    clients.forEach { it.close() }
                    listener.close()
                    echoes.cancel()
                }
            }
        }

    // The loop's own API, on a selector of the test's own and two raw loopback channels.

    /** Readiness wins a tie with the deadline: data already queued and a deadline already past is readiness. */
    @Test
    fun aWaitWhoseDeadlineHasPassedButWhoseChannelIsReadyIsReady() =
        withRawPair { quiet, _, feed ->
            val selector = Selector.open()
            try {
                feed()
                Thread.sleep(50)
                val loop = SelectorLoop.of(selector)
                runBlocking { loop.awaitReady(quiet, SelectionKey.OP_READ, 1.nanoseconds) }
            } finally {
                selector.close()
            }
        }

    /** Two waits with equal deadlines are both timed out, each once, and neither is lost to the ordered set. */
    @Test
    fun twoWaitsWithTheSameDeadlineBothTimeOut() =
        withRawPair { quiet, busy, _ ->
            val selector = Selector.open()
            try {
                val loop = SelectorLoop.of(selector)
                val outcomes =
                    runBlocking {
                        listOf(quiet, busy)
                            .map { channel ->
                                async(Dispatchers.IO) { runCatching { loop.awaitReady(channel, SelectionKey.OP_READ, 150.milliseconds) } }
                            }.awaitAll()
                    }
                outcomes.forEach { assertIs<SocketTimeoutException>(it.exceptionOrNull(), "ended as $it") }
            } finally {
                selector.close()
            }
        }

    /** A timeout near the largest duration must not overflow into an immediate timeout. */
    @Test
    fun aHugeFiniteTimeoutDoesNotTimeOutAtOnce() =
        withRawPair { quiet, _, _ ->
            val selector = Selector.open()
            try {
                val loop = SelectorLoop.of(selector)
                val waiting =
                    CoroutineScope(Dispatchers.IO).async {
                        runCatching { loop.awaitReady(quiet, SelectionKey.OP_READ, Duration.parse("100000d")) }
                    }
                Thread.sleep(300)
                if (!waiting.isActive) kotlin.test.fail("a 100000-day wait ended after 300 ms")
                waiting.cancel()
            } finally {
                selector.close()
            }
        }

    /** A wait that outlives its deadline fails with the typed context of what it waited for, not a message to parse. */
    @Test
    fun aWaitThatTimesOutSaysWhatItWaitedFor() =
        runBlocking {
            withRawPair { quiet, _, _ ->
                val loop = SelectorLoopGroup.shared.next()
                val read = assertFailsWith<SocketTimeoutException> { loop.awaitReady(quiet, SelectionKey.OP_READ, 50.milliseconds) }
                assertEquals(TimeoutContext.Read(50.milliseconds), read.context)
                // An established channel never becomes connectable, so this wait reaches its deadline.
                val connect = assertFailsWith<SocketTimeoutException> { loop.awaitReady(quiet, SelectionKey.OP_CONNECT, 50.milliseconds) }
                assertEquals(TimeoutContext.Connect(50.milliseconds, host = null, port = -1), connect.context)
            }
        }

    /** Callers racing to start a loop on one selector all get the same running loop. */
    @Test
    fun concurrentCallersShareOneLoopPerSelector() {
        val selector = Selector.open()
        try {
            val pool =
                java.util.concurrent.Executors
                    .newFixedThreadPool(8)
            try {
                val loops = (1..8).map { pool.submit<SelectorLoop> { SelectorLoop.of(selector) } }.map { it.get() }
                assertEquals(1, loops.distinct().size)
                assertTrue(loops.first().isRunning)
            } finally {
                pool.shutdownNow()
            }
        } finally {
            selector.close()
        }
    }

    /** A non-blocking channel read with no selector of the caller's waits on the shared loops. */
    @Test
    fun aReadWithoutASelectorWaitsOnTheSharedLoops() =
        runBlocking {
            withRawPair { quiet, _, feed ->
                val buffer = java.nio.ByteBuffer.allocate(8)
                val read = async(Dispatchers.IO) { quiet.read(buffer, null as Selector?, 5.seconds) }
                feed()
                assertEquals(1, withTimeout(5.seconds) { read.await() })
            }
        }

    private inline fun withRawPair(block: (quiet: SocketChannel, busy: SocketChannel, feed: () -> Unit) -> Unit) {
        ServerSocketChannel.open().use { server ->
            server.bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
            SocketChannel.open(server.localAddress).use { quiet ->
                val peerOfQuiet = server.accept()
                SocketChannel.open(server.localAddress).use { busy ->
                    server.accept().use {
                        peerOfQuiet.use {
                            quiet.configureBlocking(false)
                            busy.configureBlocking(false)
                            block(quiet, busy) { peerOfQuiet.write(java.nio.ByteBuffer.wrap(byteArrayOf(1))) }
                        }
                    }
                }
            }
        }
    }

    /** Waits for [condition]; if it never holds, fails with [state] (what the test saw) instead of a bare timeout. */
    private suspend fun awaitUntil(
        bound: Duration = 5.seconds,
        state: suspend () -> String = { "" },
        condition: suspend () -> Boolean,
    ) {
        try {
            withTimeout(bound) { while (!condition()) delay(10) }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError("the condition did not hold within $bound: ${state()}", e)
        }
    }

    private suspend fun Job.cancelAndJoin() {
        cancel()
        join()
    }
}

/** A dispatcher that never dispatches: every resume runs on the thread that resumes. */
private object InlineDispatcher : CoroutineDispatcher() {
    override fun isDispatchNeeded(context: CoroutineContext) = false

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) = block.run()
}

/** A dispatcher that works until [closed] is set, then fails to dispatch, as a closed single-thread executor does. */
private class ClosingDispatcher : CoroutineDispatcher() {
    @Volatile var closed = false

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        if (closed) throw java.util.concurrent.RejectedExecutionException("closed")
        Dispatchers.IO.dispatch(context, block)
    }
}

/** An interceptor that is not a dispatcher: it only passes the continuation through. */
private object PassThroughInterceptor :
    kotlin.coroutines.AbstractCoroutineContextElement(kotlin.coroutines.ContinuationInterceptor),
    kotlin.coroutines.ContinuationInterceptor {
    override fun <T> interceptContinuation(continuation: kotlin.coroutines.Continuation<T>) = continuation
}
