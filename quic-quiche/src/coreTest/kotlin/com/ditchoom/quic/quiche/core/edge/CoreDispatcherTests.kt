@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.Deadline
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.sched.HandlerChoice
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.currentThreadName
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.currentThreadId
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/** What `withContext(connection.dispatcher)` guarantees, between a client and a server whose handlers run on its loop's thread. */
class CoreDispatcherTests {
    private val loops = LoopSet(2, clock = realClock, stack = testNetStack)
    private val oneLoop = LoopSet(1, clock = realClock, stack = testNetStack)
    private val handledOn = AtomicLong(0L)

    @AfterTest
    fun closeLoops() {
        loops.close()
        oneLoop.close()
    }

    private fun run(
        handler: suspend (QuicStream) -> Unit = ::echo,
        body: suspend CoroutineScope.(Int) -> Unit,
    ) = recordedBlocking {
        withCoreServer(
            realClock,
            config = ServerConfig(handlers = HandlerChoice.ConnectionLoop, clocks = realClock.clocks),
            onConnection = { core -> core.public().acceptEachStream { handler(this as QuicStream) } },
        ) { server -> withTimeout(60.seconds) { body(server.port) } }
    }

    private suspend fun echo(stream: QuicStream) {
        val buffer = BufferPool.io.allocate((64 * 1024).bytes)
        try {
            while (true) {
                val more =
                    stream.receive.seam
                        .read(READ) {
                            buffer.resetForWrite()
                            buffer.write(it)
                        }.fold({ true }, { false })
                handledOn.store(if (onTheServersLoop()) 1L else -1L)
                if (!more) break
                buffer.resetForRead()
                stream.send.seam.write(buffer, policy = WRITE)
            }
            stream.send.closeWrite()
        } finally {
            // The write copies what it is given: the buffer stays the handler's, and goes back to its pool.
            buffer.freeNativeMemory()
        }
    }

    private suspend fun connect(
        port: Int,
        on: LoopSet = loops,
    ): QuicConnection = connectCore(realClock, port, loops = on, factory = leakedMemory()).connection.public()

    private suspend fun QuicConnection.openOrFail(): QuicStream = open().getOrElse { fail("$it") }

    private fun bytes(size: Int): PlatformBuffer =
        BufferFactory.deterministic().allocate(size.bytes).apply {
            repeat(size) { writeByte(1) }
            resetForRead()
        }

    /** One 64-byte echo. */
    private suspend fun trip(stream: QuicStream) {
        stream.send.seam.writeAndFree(bytes(64), policy = WRITE)
        var got = 0
        while (got < 64) {
            stream.receive.seam
                .read(READ) {
                    got += it.remaining()
                    it.position(it.limit())
                }.fold({ }, { fail("the stream ended: $it") })
        }
    }

    /** One echo on a stream of its own, which ends. */
    private suspend fun tripOn(connection: QuicConnection) {
        val stream = connection.openOrFail()
        trip(stream)
        stream.send.closeWrite()
        stream.receive.seam
            .read(READ) { it.position(it.limit()) }
            .fold({ fail("more than was sent") }, { })
    }

    private fun onTheServersLoop(): Boolean = currentThreadName().startsWith(SERVER_THREAD) && !currentThreadName().contains("handler")

    private fun onAClientLoop(): Boolean = currentThreadName().startsWith(LOOP_THREAD) && !currentThreadName().contains("handler")

    @Test
    fun everyStepOfABlockRunsOnTheLoopsThreadAndSoDoTheServersHandlers() =
        run { port ->
            val c = connect(port)
            val seen = HashSet<Long>()
            withContext(c.dispatcher) {
                val s = c.openOrFail()
                repeat(200) {
                    trip(s)
                    seen += currentThreadId()
                }
                assertTrue(onAClientLoop(), "on ${currentThreadName()}")
            }
            assertEquals(1, seen.size, "no step left the loop's thread")
            assertEquals(1L, handledOn.load(), "the server's handlers ran on its loop's thread")
        }

    @Test
    fun anInnerContextComesBackToTheLoopsThread() =
        run { port ->
            val c = connect(port)
            withContext(c.dispatcher) {
                val outer = currentThreadId()
                withContext(c.dispatcher) { assertEquals(outer, currentThreadId()) }
                withContext(Dispatchers.Default) {
                    assertNotEquals(outer, currentThreadId())
                    tripOn(c)
                }
                assertEquals(outer, currentThreadId())
                withContext(Dispatchers.Unconfined) { assertEquals(outer, currentThreadId()) }
            }
        }

    private suspend fun threadAfterADelay(): Long {
        delay(10)
        return currentThreadId()
    }

    @Test
    fun aDelayAndATimeoutResumeOnTheLoopsThread() =
        run { port ->
            val c = connect(port)
            val s = c.openOrFail()
            withContext(c.dispatcher) {
                val loop = currentThreadId()
                assertEquals(
                    loop,
                    threadAfterADelay(),
                    "a delay resumes on the loop's thread (the thread is asserted, not how long it took)",
                )
                val timedOut = withTimeoutOrNull(30.milliseconds) { s.receive.seam.read(READ) { it.position(it.limit()) } }
                assertEquals(null, timedOut, "nothing was sent, so nothing was read")
                assertEquals(loop, currentThreadId())
                trip(s)
            }
        }

    /** The named wait, cancelled while it waits; the connection then still works and the block's `finally` ran on the loop's thread. */
    private suspend fun CoroutineScope.cancelled(
        c: QuicConnection,
        name: String,
        wait: suspend () -> Unit,
    ) {
        val entered = CompletableDeferred<Unit>()
        val ended = CompletableDeferred<Boolean>()
        val finished = AtomicInt(0)
        val job =
            launch(c.dispatcher) {
                try {
                    entered.complete(Unit)
                    wait()
                    finished.incrementAndFetch()
                } finally {
                    // A suspending call in a cancelled block's finally still works: its steps are run, not dropped.
                    withContext(NonCancellable) { delay(1) }
                    ended.complete(onAClientLoop())
                }
            }
        entered.await()
        // Once this step ran, the block's first one returned: it waits, as the lane runs one step at a time.
        withContext(c.dispatcher) { }
        job.cancelAndJoin()
        assertTrue(ended.await(), "$name: the finally ran on the loop's thread")
        assertEquals(0, finished.load(), "$name: a cancelled wait never reports that it ended")
    }

    @Test
    fun aBlockCancelledAtEachOfItsWaitsEndsAndTheConnectionGoesOn() =
        run(handler = { if (it.id.id % 8L == 0L) echo(it) else delay(60.seconds) }) { port ->
            val c = connect(port)
            try {
                val echoed = c.openOrFail()
                trip(echoed)
                val unread = c.openOrFail()
                coroutineScope {
                    cancelled(c, "read") { unread.receive.seam.read(Deadline.Within(60.seconds)) { it.position(it.limit()) } }
                    cancelled(c, "write past the room") {
                        while (true) unread.send.seam.writeAndFree(bytes(256 * 1024), policy = Deadline.Within(60.seconds))
                    }
                    cancelled(c, "delay") { delay(60.seconds) }
                    cancelled(c, "yield") { while (true) yield() }
                    cancelled(c, "another dispatcher") { withContext(Dispatchers.Default) { delay(60.seconds) } }
                }
                withContext(c.dispatcher) { repeat(20) { trip(echoed) } }
            } finally {
                // The bytes the write past the room left queued go back with the connection.
                c.abort(QuicAppErrorCode(0))
            }
        }

    @Test
    fun aHandlerThatThrowsEndsNeitherItsLoopNorAnotherConnection() {
        val first = AtomicInt(0)
        run(handler = {
            if (first.incrementAndFetch() == 1) throw IllegalStateException("planted") else echo(it)
        }) { port ->
            val a = connect(port)
            val b = connect(port)
            a
                .openOrFail()
                .send.seam
                .write(bytes(64), policy = WRITE)
            while (first.load() == 0) delay(1)
            repeat(20) { tripOn(b) }
        }
    }

    @Test
    fun aBlockThatThrowsRaisesToItsCallerAndTheLoopGoesOn() =
        run { port ->
            val c = connect(port)
            val raised = runCatching { withContext(c.dispatcher) { throw IllegalStateException("planted") } }
            assertEquals("planted", raised.exceptionOrNull()?.message)
            withContext(c.dispatcher) { tripOn(c) }
        }

    @Test
    fun twoConnectionsOfOneLoopRunTheirStepsOnItsThreadAndOneClosingLeavesTheOther() =
        run { port ->
            val a = connect(port, oneLoop)
            val b = connect(port, oneLoop)
            val loop = withContext(a.dispatcher) { currentThreadId() }
            coroutineScope {
                val trips = async(b.dispatcher) { b.openOrFail().let { s -> repeat(300) { trip(s) } } }
                launch(a.dispatcher) {
                    repeat(50) { tripOn(a) }
                    a.abort(QuicAppErrorCode(0))
                    assertEquals(loop, currentThreadId())
                }
                trips.await()
            }
            assertEquals(loop, withContext(b.dispatcher) { currentThreadId() })
        }

    @Test
    fun aBlockThatNeverPausesHoldsUpNeitherItsOwnConnectionNorAnotherNorADeadline() =
        run { port ->
            val busy = connect(port, oneLoop)
            val quiet = connect(port, oneLoop)
            val endless = launch(busy.dispatcher) { while (true) yield() }
            for (c in listOf(busy, quiet)) {
                withContext(c.dispatcher) {
                    val s = c.openOrFail()
                    repeat(50) { trip(s) }
                    delay(10)
                }
            }
            tripOn(quiet)
            endless.cancelAndJoin()
        }

    @Test
    fun twoConnectionsThatCallIntoEachOtherDoNotDeadlock() =
        run { port ->
            for (set in listOf(loops, oneLoop)) {
                val a = connect(port, set)
                val b = connect(port, set)
                coroutineScope {
                    for ((x, y) in listOf(a to b, b to a)) {
                        launch(x.dispatcher) {
                            repeat(50) {
                                tripOn(x)
                                withContext(y.dispatcher) {
                                    tripOn(y)
                                    withContext(x.dispatcher) { tripOn(x) }
                                }
                            }
                        }
                    }
                }
            }
        }

    @Test
    fun aConnectionClosedUnderABlockEndsItsWaitAndLaterBlocksStillRunOnTheLoopsThread() =
        run { port ->
            val c = connect(port)
            val s = c.openOrFail()
            val ended = CompletableDeferred<Unit>()
            val job =
                launch(c.dispatcher) {
                    s.receive.seam.read(Deadline.Within(60.seconds)) { it.position(it.limit()) }
                    ended.complete(Unit)
                }
            withContext(c.dispatcher) { }
            c.abort(QuicAppErrorCode(0))
            job.join()
            assertTrue(ended.isCompleted, "the read answered")
            assertTrue(withContext(c.dispatcher) { onAClientLoop() }, "a block after the end runs on the loop's thread")
        }

    @Test
    fun aBlockOfAStoppedLoopStillEndsAndLaterBlocksRunOffIt() =
        run { port ->
            val c = connect(port)
            val s = c.openOrFail()
            val ended = CompletableDeferred<Unit>()
            launch(c.dispatcher) {
                try {
                    s.receive.seam.read(Deadline.Within(60.seconds)) { it.position(it.limit()) }
                } finally {
                    ended.complete(Unit)
                }
            }
            withContext(c.dispatcher) { }
            loops.close()
            ended.await()
            delay(100)
            val ranOnALoop = CompletableDeferred<Boolean>()
            c.dispatcher.dispatch(EmptyCoroutineContext, Runnable { ranOnALoop.complete(onAClientLoop()) })
            assertEquals(false, withTimeout(10.seconds) { ranOnALoop.await() }, "a later step runs, off the stopped loop")
        }

    /** Steps from several threads while the connection, then its loop, ends: none is lost, run twice, run beside another, or reordered. */
    @Test
    fun noStepIsLostOrOverlappedOrReorderedWhileTheConnectionAndItsLoopEnd() =
        run { port ->
            repeat(5) {
                val set = LoopSet(1, clock = realClock, stack = testNetStack)
                val c = connect(port, set)
                val inside = AtomicInt(0)
                val lasts = IntArray(LAUNCHERS) { -1 }
                val ran = AtomicInt(0)
                val problems = AtomicInt(0)
                coroutineScope {
                    repeat(LAUNCHERS) { l ->
                        launch(Dispatchers.Default) {
                            repeat(STEPS) { i ->
                                val step =
                                    Runnable {
                                        if (inside.incrementAndFetch() != 1) problems.incrementAndFetch()
                                        if (lasts[l] != i - 1) problems.incrementAndFetch()
                                        lasts[l] = i
                                        inside.store(0)
                                        ran.incrementAndFetch()
                                    }
                                c.dispatcher.dispatch(EmptyCoroutineContext, step)
                                if (i == STEPS / 3 && l == 0) c.abort(QuicAppErrorCode(0))
                                if (i == STEPS / 2 && l == 0) set.close()
                            }
                        }
                    }
                }
                eventually { ran.load() == LAUNCHERS * STEPS }
                assertEquals(LAUNCHERS * STEPS, ran.load(), "every step ran once")
                assertEquals(0, problems.load(), "steps overlapped or out of their launcher's order")
            }
        }

    private companion object {
        val READ = Deadline.Within(20.seconds)
        val WRITE = Deadline.Within(20.seconds)
        const val LAUNCHERS = 4
        const val STEPS = 2_000
    }
}
