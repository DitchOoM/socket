package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.socket.quic.QuicCloseChoice
import com.ditchoom.socket.quic.QuicConnection
import com.ditchoom.socket.quic.QuicStream
import com.ditchoom.socket.quic.core.loop.LoopSet
import com.ditchoom.socket.quic.core.sched.HandlerHome
import com.ditchoom.socket.quic.core.sched.serverHandlerHome
import com.ditchoom.socket.quic.core.testing.testNetStack
import com.ditchoom.socket.quic.dispatcher
import com.ditchoom.socket.quic.getOrElse
import com.ditchoom.socket.quic.network
import com.ditchoom.socket.quic.read
import com.ditchoom.socket.quic.skipOnMissingNativeLib
import com.ditchoom.socket.testkit.flight.recordedBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/** PROTOTYPE: what `withContext(connection.dispatcher)` guarantees, on a real client and a server whose handlers run on its loop. */
class ConnectionDispatcherTests {
    private val loops = LoopSet(2, stack = testNetStack)
    private val read = ReadPolicy.Bounded(20.seconds)
    private val write = WritePolicy.Bounded(20.seconds)

    @BeforeTest
    fun serverOnLoop() = serverHandlerHome(HandlerHome.ConnectionLoop)

    @AfterTest
    fun reset() {
        serverHandlerHome(HandlerHome.Workers)
        loops.close()
    }

    private fun run(body: suspend CoroutineScope.(Int) -> Unit) =
        recordedBlocking {
            skipOnMissingNativeLib(ConnectionDispatcherTests::class) {
                withCoreServer(onConnection = { echo(it) }) { server -> withTimeout(120.seconds) { body(server.port) } }
            }
        }

    private suspend fun echo(core: CoreConnection) {
        core.public().handleStreams { incoming ->
            val s = incoming as QuicStream
            val buf = BufferFactory.Default.allocate(64 * 1024)
            while (true) {
                val more =
                    s.receive.seam.read(read) {
                        buf.resetForWrite()
                        buf.write(it)
                    }.fold({ true }, { false })
                if (!more) break
                buf.resetForRead()
                s.send.seam.write(buf, policy = write)
            }
            s.send.finish()
        }
    }

    private suspend fun connect(port: Int): QuicConnection = connectCore(port, loops = loops, factory = BufferFactory.network()).connection.public()

    private fun msg(): PlatformBuffer = BufferFactory.Default.allocate(64).apply { repeat(64) { writeByte(1) }; resetForRead() }

    /** One 64 B echo on [s]. */
    private suspend fun trip(s: QuicStream) {
        val m = msg()
        s.send.seam.write(m, policy = write)
        var got = 0
        while (got < 64) s.receive.seam.read(read) { got += it.remaining(); it.position(it.limit()) }.fold({ }, { fail("ended $it") })
    }

    private fun onLoop() = Thread.currentThread().name.startsWith("quic-core")

    @Test
    fun aBlockRunsOnTheLoopThreadAndEveryStepOfItStaysThere() =
        run { port ->
            val c = connect(port)
            val seen = HashSet<Thread>()
            withContext(c.dispatcher) {
                val s = c.openStream().getOrElse { fail("$it") }
                seen += Thread.currentThread()
                repeat(300) { trip(s); seen += Thread.currentThread() }
                assertTrue(onLoop(), "on a loop thread: ${Thread.currentThread().name}")
            }
            assertEquals(1, seen.size, "no hop: ${seen.map { it.name }}")
        }

    @Test
    fun nestedWithContextOnTheSameDispatcherStaysAndAnotherDispatcherComesBack() =
        run { port ->
            val c = connect(port)
            withContext(c.dispatcher) {
                val outer = Thread.currentThread()
                withContext(c.dispatcher) {
                    assertSame(outer, Thread.currentThread())
                    withContext(c.dispatcher) { assertSame(outer, Thread.currentThread()) }
                }
                withContext(Dispatchers.Default) { assertNotSame(outer, Thread.currentThread()) }
                assertSame(outer, Thread.currentThread())
                withContext(Dispatchers.IO) { delay(5) }
                assertSame(outer, Thread.currentThread(), "back on the loop thread after another dispatcher")
            }
        }

    @Test
    fun delayInsideResumesOnTheLoopThread() =
        run { port ->
            val c = connect(port)
            withContext(c.dispatcher) {
                val t = Thread.currentThread()
                repeat(5) { delay(10); assertSame(t, Thread.currentThread()) }
            }
        }

    @Test
    fun aCancelledBlockRunsItsFinallyOnTheLoopThread() =
        run { port ->
            val c = connect(port)
            val s = c.openStream().getOrElse { fail("$it") }
            val entered = CompletableDeferred<Unit>()
            val finallyOn = AtomicReference<Thread>()
            val job =
                launch(c.dispatcher) {
                    try {
                        entered.complete(Unit)
                        // Nothing was sent: the echo never answers, so this read waits.
                        s.receive.seam.read(ReadPolicy.Bounded(60.seconds)) { it.position(it.limit()) }
                    } finally {
                        finallyOn.set(Thread.currentThread())
                        withContext(NonCancellable) { trip2(c) }
                    }
                }
            entered.await()
            delay(50)
            job.cancelAndJoin()
            assertTrue(finallyOn.get()?.name?.startsWith("quic-core") == true, "finally on ${finallyOn.get()?.name}")
        }

    /** A suspend call inside a cancelled block's finally still works: it runs, it is not dropped. */
    private suspend fun trip2(c: QuicConnection) {
        val s = c.openStream().getOrElse { fail("$it") }
        trip(s)
    }

    @Test
    fun aConnectionClosedUnderADispatchedBlockEndsItsReadAndStillRunsItsFinallyAndLaterBlocks() =
        run { port ->
            val c = connect(port)
            val s = c.openStream().getOrElse { fail("$it") }
            val finallyRan = CompletableDeferred<Thread>()
            val result = CompletableDeferred<String>()
            val job =
                launch(c.dispatcher) {
                    try {
                        val r = s.receive.seam.read(ReadPolicy.Bounded(60.seconds)) { it.position(it.limit()) }
                        result.complete("read ended: ${r.fold({ "data" }, { it.toString() })}")
                    } finally {
                        finallyRan.complete(Thread.currentThread())
                    }
                }
            delay(100)
            c.close(QuicCloseChoice.Immediate())
            withTimeout(20.seconds) { finallyRan.await() }
            job.join()
            assertTrue(result.isCompleted, "the read answered")
            // After the end, a block handed to the dispatcher still runs.
            val after = withTimeout(10.seconds) { withContext(c.dispatcher) { Thread.currentThread() } }
            assertTrue(after.name.startsWith("quic-core"), "a block after the end runs on ${after.name}")
        }

    @Test
    fun runBlockingOnAnotherThreadCompletesAndRunsOnTheLoopThread() =
        run { port ->
            val c = connect(port)
            val on = AtomicReference<Thread>()
            val failure = AtomicReference<Throwable>()
            val t =
                Thread {
                    try {
                        runBlocking {
                            withContext(c.dispatcher) {
                                val s = c.openStream().getOrElse { fail("$it") }
                                trip(s)
                                on.set(Thread.currentThread())
                            }
                        }
                    } catch (e: Throwable) {
                        failure.set(e)
                    }
                }
            t.start()
            t.join(30_000)
            assertTrue(!t.isAlive, "runBlocking returned")
            failure.get()?.let { throw it }
            assertTrue(on.get().name.startsWith("quic-core"))
            assertNotSame(t, on.get())
        }

    @Test
    fun twoConnectionsCallingEachOtherDoNotDeadlock() =
        run { port ->
            val a = connect(port)
            val b = connect(port)
            val ta = withContext(a.dispatcher) { Thread.currentThread() }
            val tb = withContext(b.dispatcher) { Thread.currentThread() }
            val toB = CompletableDeferred<Unit>()
            val toA = CompletableDeferred<Unit>()
            val x =
                async(a.dispatcher) {
                    val sa = a.openStream().getOrElse { fail("$it") }
                    trip(sa)
                    withContext(b.dispatcher) {
                        assertSame(tb, Thread.currentThread())
                        toB.complete(Unit)
                        toA.await()
                        trip(b.openStream().getOrElse { fail("$it") })
                        withContext(a.dispatcher) { assertSame(ta, Thread.currentThread()) }
                    }
                    assertSame(ta, Thread.currentThread())
                }
            val y =
                async(a.dispatcher, start = CoroutineStart.DEFAULT) {
                    toB.await()
                    withContext(b.dispatcher) { toA.complete(Unit) }
                }
            withTimeout(30.seconds) { x.await(); y.await() }
            println("[dispatcher] two connections on loops ${ta.name} and ${tb.name}")
        }

    @Test
    fun aBlockHandedAfterTheLoopsStoppedStillRunsOffTheLoop() =
        run { port ->
            val c = connect(port)
            val s = c.openStream().getOrElse { fail("$it") }
            val ranOn = CompletableDeferred<Thread>()
            val pending = CompletableDeferred<Unit>()
            val job =
                launch(c.dispatcher) {
                    try {
                        pending.complete(Unit)
                        s.receive.seam.read(ReadPolicy.Bounded(60.seconds)) { it.position(it.limit()) }
                    } finally {
                        ranOn.complete(Thread.currentThread())
                    }
                }
            pending.await()
            delay(50)
            loops.close()
            job.cancel()
            // The stop itself resumes the waiting read, so the loop's thread may run the finally as it stops; either way it ran.
            withTimeout(20.seconds) { ranOn.await() }
            val later = withTimeout(10.seconds) { withContext(c.dispatcher) { Thread.currentThread() } }
            assertTrue(!later.name.startsWith("quic-core"), "a later block ran off the stopped loop: ${later.name}")
        }
}
