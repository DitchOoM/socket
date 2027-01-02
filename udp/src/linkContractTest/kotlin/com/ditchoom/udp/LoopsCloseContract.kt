@file:OptIn(
    InternalIoApi::class,
    InternalDatagramLoopApi::class,
    InternalSocketApi::class,
    ExperimentalSansIoApi::class,
    ExperimentalAtomicApi::class,
)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.HostOptions
import com.ditchoom.io.datagram.LinkAdded
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.NextDue
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.ReadyTokens
import com.ditchoom.io.loop.WakeCause
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import com.ditchoom.io.loop.Nanos as LoopNanos

/** [DatagramLoops.close] that waits: when it returns, a pool the loops and their links were given has everything back. */
internal abstract class LoopsCloseContract {
    protected abstract fun engineOver(factory: BufferFactory): DatagramEngine

    /** The caller's pool, which counts what it made. */
    private class CallersPool : BufferFactory {
        private class Made : BufferFactory by linkTestFactory {
            val count = AtomicInt(0)

            override fun allocate(
                size: ByteCount,
                byteOrder: ByteOrder,
            ): PlatformBuffer = linkTestFactory.allocate(size, byteOrder).also { count.incrementAndFetch() }
        }

        private val made = Made()
        private val pool = BufferPool(ThreadingMode.MultiThreaded, maxPoolSize = 4096, defaultBufferSize = 2048.bytes, factory = made)

        /** Runs in the call that asks for memory, before it gets any. */
        @Volatile
        var asked: () -> Unit = {}

        val out: Int get() = made.count.load() - pool.stats().currentPoolSize

        override val allocatesNativeMemory: Boolean get() = linkTestFactory.allocatesNativeMemory

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            asked()
            return pool.allocate(size, byteOrder)
        }

        override fun wrap(
            array: ByteArray,
            byteOrder: ByteOrder,
        ): PlatformBuffer = pool.wrap(array, byteOrder)

        fun close() {
            assertEquals(0, out, "pieces that did not come back")
            assertTrue(made.count.load() > 0, "nobody used it")
            pool.trim(0.bytes)
        }
    }

    /** A poller whose close goes on only when it is let: the last thing its thread gives back. */
    private class Held(
        private val real: LoopWaiting,
    ) : LoopWaiting by real {
        val closing = CompletableDeferred<Unit>()
        private val mayGo = AtomicBoolean(false)

        fun letGo() = mayGo.store(true)

        override val poller: Poller =
            object : Poller by real.poller {
                override fun close() {
                    closing.complete(Unit)
                    while (!mayGo.load()) Unit
                    real.poller.close()
                }
            }
    }

    private val pool = CallersPool()
    private val engine by lazy { engineOver(pool) }

    /**
     * A loop that hosted machines cannot see what their links sent arrive: [hosted] machines make the close `HandedOver(hosted)`, never Confirmed.
     * One that never hosted a machine (`oneThatNeverRanIsClean...`) is Confirmed.
     */
    private fun assertHandedOver(
        hosted: Int,
        report: ShutdownReport,
        message: String? = null,
    ) = assertEquals(hosted, assertIs<ShutdownReport.Clean.HandedOver>(report, message).connections, message)

    private fun loops(
        threads: Int = 1,
        clock: Clock = TransportConfig.Default.clocks.monotonic,
        makeWaiting: () -> LoopWaiting = { waitingFor(engine) },
    ) = SharedLinkLoops(engine, clock, pool, LoopsOptions.Default.withThreads(threads), makeWaiting)

    private suspend fun DatagramLoops.echo(number: Int): PeerKey {
        val opened = openOn(engine, specOf(loopback4()))
        val added = CompletableDeferred<LinkAdded>()
        host(NumberedEcho(number)).post { host, _ -> added.complete(host.add(opened.local, opened.link)) }
        assertSame(LinkAdded.Added, added.await())
        return opened.local
    }

    @Test
    fun aPoolClosedRightAfterHasEverythingBack(): TestResult =
        runTest {
            for (how in listOf(Shutdown.Graceful(), Shutdown.Immediate)) {
                val loops = loops(threads = 2)
                val client = LinkRig(openOn(engine, specOf(loopback4())))
                try {
                    for (number in 0 until 6) {
                        val at = loops.echo(number)
                        client.queue(at, bytesOf(7))
                        client.flush()
                        assertEquals(at to listOf<Byte>(7, number.toByte()), client.receive(1).single())
                    }
                } finally {
                    client.close()
                }
                assertTrue(pool.out > 0, "the loops hold nothing of it")
                assertHandedOver(6, loops.close(how))
                assertEquals(0, pool.out, "$how")
            }
            pool.close()
        }

    /** The thread has given back the memory and not the poller, and a close that does not wait is over long before. */
    @Test
    fun itWaitsForTheLastThingAThreadGivesBack(): TestResult =
        runTest {
            lateinit var held: Held
            val loops = loops { Held(waitingFor(engine)).also { held = it } }
            loops.echo(1)
            loops.close()
            val closing = async(start = CoroutineStart.UNDISPATCHED) { loops.close(Shutdown.Graceful()) }
            held.closing.await()
            testScheduler.runCurrent()
            assertFalse(closing.isCompleted, "its thread is still at work")
            held.letGo()
            assertHandedOver(1, closing.await())
            pool.close()
        }

    @Test
    fun aThreadThatDoesNotEndIsReportedAtTheLimit(): TestResult =
        runTest {
            lateinit var held: Held
            val clock = LinkTestClock()
            val loops = loops(clock = clock) { Held(waitingFor(engine)).also { held = it } }
            loops.echo(1)
            val closing = async(start = CoroutineStart.UNDISPATCHED) { loops.close(Shutdown.Graceful(5.seconds)) }
            held.closing.await()
            clock.awaitSleeperUntil(5.seconds)
            clock.advance(5.seconds)
            val left = assertIs<ShutdownReport.Incomplete>(closing.await()).unfinished.single()
            assertSame(UnfinishedWhy.LimitReached, left.why)
            assertEquals("datagram-loop", left.at.name)
            held.letGo()
            assertHandedOver(1, loops.close(Shutdown.Immediate), "asked again when it has ended")
            pool.close()
        }

    /** The clock does not start at zero, where a limit that wraps would look like a late one. */
    @Test
    fun withoutALimitItWaitsUntilAllIsBack(): TestResult =
        runTest {
            lateinit var held: Held
            val clock = LinkTestClock().apply { advance(1.seconds) }
            val loops = loops(clock = clock) { Held(waitingFor(engine)).also { held = it } }
            loops.echo(1)
            val closing = async(start = CoroutineStart.UNDISPATCHED) { loops.close(Shutdown.Graceful(Duration.INFINITE)) }
            held.closing.await()
            clock.awaitSleeperUntil(Duration.INFINITE)
            assertFalse(closing.isCompleted, "its thread is still at work")
            held.letGo()
            assertHandedOver(1, closing.await())
            pool.close()
        }

    private fun loop(
        makeWaiting: () -> LoopWaiting = { waitingFor(engine) },
        onFailed: () -> Unit = {},
    ) = LinkLoop(
        "loop",
        makeWaiting,
        TransportConfig.Default.clocks.monotonic,
        pool,
        LoopsOptions.Default.slots,
        onFailed,
        onKept = { throw AssertionError("not given back", it) },
        stopped = Job(),
    )

    /** Whoever hosts it had found the loop open, and the close was quicker. Both are done in the one pass that is left. */
    @Test
    fun aMachineThatIsHandedOverRightAfterTheCloseIsToldAndLeavesNothing() {
        val loop = loop()
        val told = ArrayList<LoopEnd>()
        loop.host(NumberedEcho(1), pool, HostOptions.Default) { told += it }
        loop.close()
        loop.host(NumberedEcho(2), pool, HostOptions.Default) { told += it }
        loop.run()
        assertEquals(listOf<LoopEnd>(LoopEnd.Closed, LoopEnd.Closed), told)
        pool.close()
    }

    /** What ends the thread is not the wait and not a close: no word of it came to the machines. */
    @Test
    fun aThreadThatEndsInAnyOtherWayEndsItsMachinesToo() {
        val broken = IllegalStateException("on its way out")
        val real = waitingFor(engine)
        val cannotWait =
            object : LoopWaiting by real {
                override val poller: Poller =
                    object : Poller by real.poller {
                        override fun await(
                            until: NextDue,
                            ready: ReadyTokens,
                            now: LoopNanos,
                        ): WakeCause = throw IllegalStateException("cannot wait")
                    }
            }
        val loop = loop({ cannotWait }, onFailed = { throw broken })
        val told = ArrayList<LoopEnd>()
        loop.host(NumberedEcho(1), pool, HostOptions.Default) { told += it }
        assertSame(broken, assertFailsWith<IllegalStateException> { loop.run() })
        assertIs<LoopEnd.LoopFailed>(told.single())
        pool.close()
    }

    @Test
    fun aThreadThatCannotBeStartedLeavesNothingAndTheNextMachineGetsOne(): TestResult =
        runTest {
            val none = IllegalStateException("no more threads")
            val starts = AtomicInt(0)
            val loops =
                SharedLinkLoops(
                    engine,
                    TransportConfig.Default.clocks.monotonic,
                    pool,
                    startThread = { name, body -> if (starts.incrementAndFetch() == 1) throw none else startLoopThread(name, body) },
                    settlesOn = { it() },
                )
            assertSame(none, assertFailsWith<IllegalStateException> { loops.host(NumberedEcho(1)) })
            assertEquals(0, loops.running)
            assertEquals(0, pool.out)
            loops.echo(2)
            assertHandedOver(1, loops.close(Shutdown.Graceful()))
            pool.close()
        }

    /** It found a loop that ran, and that one is gone before it asks for its memory. */
    @Test
    fun aMachineThatComesDuringTheCloseIsWaitedForUntilItsMemoryIsBack(): TestResult =
        runTest {
            val clock = LinkTestClock()
            val loops = loops(clock = clock)
            loops.echo(1)
            val asks = CompletableDeferred<Unit>()
            val mayGo = AtomicBoolean(false)
            pool.asked = {
                pool.asked = {}
                asks.complete(Unit)
                while (!mayGo.load()) Unit
            }
            val told = CompletableDeferred<LoopEnd>()
            val hosting = async(Dispatchers.Default) { loops.host(NumberedEcho(2)) { told.complete(it) } }
            asks.await()
            val closing = async(start = CoroutineStart.UNDISPATCHED) { loops.close(Shutdown.Graceful(5.seconds)) }
            clock.awaitSleeperUntil(5.seconds)
            clock.advance(5.seconds)
            val said = closing.await()
            mayGo.store(true)
            hosting.await()
            assertIs<ShutdownReport.Incomplete>(said, "a machine was taking memory")
            assertSame(LoopEnd.Closed, told.await())
            // The machine that came during the close was counted when it was handed to a loop that then refused it: the count is of machines handed over, never fewer.
            assertHandedOver(2, loops.close(Shutdown.Immediate))
            pool.close()
        }

    /** Its place is another loop's by then, and it still has its memory. */
    @Test
    fun aLoopThatFailedIsWaitedForAsWell(): TestResult =
        runTest {
            val failing = CompletableDeferred<Unit>()
            val hosted = AtomicBoolean(false)
            val mayEnd = AtomicBoolean(false)
            val opens = AtomicInt(0)
            val loops =
                loops {
                    if (opens.incrementAndFetch() == 1) {
                        // Before that the machine would be told on this test's own thread.
                        while (!hosted.load()) Unit
                        throw IllegalStateException("no poller")
                    }
                    waitingFor(engine)
                }
            loops.host(NumberedEcho(1)) {
                failing.complete(Unit)
                while (!mayEnd.load()) Unit
            }
            hosted.store(true)
            failing.await()
            loops.echo(2)
            val closed = async(start = CoroutineStart.UNDISPATCHED) { loops.close(Shutdown.Graceful()) }
            testScheduler.runCurrent()
            assertFalse(closed.isCompleted, "the one that failed is still at work")
            mayEnd.store(true)
            assertHandedOver(2, closed.await())
            pool.close()
        }

    @Test
    fun oneThatNeverRanIsCleanAndAMachineAfterThatIsToldAtOnce(): TestResult =
        runTest {
            val loops = loops()
            assertSame(ShutdownReport.Clean.Confirmed, loops.close(Shutdown.Graceful()))
            val told = ArrayList<LoopEnd>()
            loops.host(NumberedEcho(1)) { told += it }.post(
                object : LoopCommand {
                    override fun run(
                        host: DatagramHost,
                        now: Nanos,
                    ) = error("it ran after the end")

                    override fun gone(how: LoopEnd) {
                        told += how
                    }
                },
            )
            assertEquals(listOf<LoopEnd>(LoopEnd.Closed, LoopEnd.Closed), told)
            assertEquals(0, loops.running)
            assertEquals(0, pool.out)
        }
}
