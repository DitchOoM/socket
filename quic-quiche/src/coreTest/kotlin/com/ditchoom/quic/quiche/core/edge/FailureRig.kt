@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.loop.LoopPort
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QuicCloseLinger
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.core.conn.CallerPlace
import com.ditchoom.quic.quiche.core.conn.Conn
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.Inside
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.loop.Loop
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.sched.LoopWork
import com.ditchoom.quic.quiche.core.sched.SendRule
import com.ditchoom.quic.quiche.core.stream.Streams
import com.ditchoom.quic.quiche.core.stream.WriteEnd
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.currentThreadName
import com.ditchoom.quic.quiche.core.testing.runOnANewThread
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.udp.BatchSent
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.core.udp.ReadAddress
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.fetchAndDecrement
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private val realClock = RealClock(RealTime.ToConvert)

/** A core client on a loop of its own against a core echo server, so a failure planted in its loop ends no other test's. */
internal class FailureRig(
    val connection: CoreConnection,
    val conn: Conn,
    val loop: Loop,
    val io: RefusingIo,
    private val loops: LoopSet,
) {
    /** How the connection ended, waiting up to ten seconds for it. */
    suspend fun ended(): ConnEnd {
        val started = TimeSource.Monotonic.markNow()
        while (started.elapsedNow() < 10.seconds) {
            when (val end = connection.end()) {
                is EdgeEnd.Ended -> return end.end
                is EdgeEnd.Open -> delay(5)
            }
        }
        throw AssertionError("the connection did not end")
    }

    /** The loop's pass count as the loop thread sees it. */
    suspend fun runOnLoop(): Long {
        val work = PassesWork(loop)
        loop.port.submit(work)
        return withTimeout(5.seconds) { work.passes.await() }
    }

    /** Stops the rig's loop and returns once it has stopped, the connection's end run and its buffers back. */
    suspend fun stop() =
        withContext(NonCancellable) {
            withTimeout(10.seconds) { loops.stop().done.awaitAll() }
        }

    companion object {
        suspend fun start(
            port: Int,
            sends: SendRule,
            factory: BufferFactory,
        ): FailureRig {
            val loops = LoopSet(1, clock = realClock, sends = sends, stack = testNetStack)
            val wrapped = ArrayList<RefusingIo>(1)
            val client = connectCore(realClock, port, loops = loops, factory = factory) { RefusingIo(it).also { io -> wrapped.add(io) } }
            return FailureRig(client.connection, client.conn, client.loop, wrapped[0], loops)
        }
    }
}

/** The rules every failure case runs under, unless it needs a caller inside the connection. */
private val EVERY_RULE = listOf(SendRule.ByLoop, SendRule.InPlace)

/**
 * Runs a core test against a fresh rig and core echo server for each rule of [sends], bounded by
 * 30 seconds each. A case that needs a caller inside the connection passes [SendRule.InPlace] alone: only that rule lends lanes.
 */
internal fun withFailureRig(
    sends: List<SendRule> = EVERY_RULE,
    factory: BufferFactory = leakedMemory(),
    body: suspend CoroutineScope.(FailureRig) -> Unit,
) = recordedBlocking {
    for (rule in sends) {
        // The rig's client dies by a planted error with its bytes undelivered: the server does not wait for an acknowledgement that cannot come.
        val serving = coreTestOptions.forServer().withCloseLinger(QuicCloseLinger.Immediate)
        withCoreEchoServer(realClock, sends = rule, options = serving) { server ->
            withContext(Dispatchers.IO) {
                val rig = FailureRig.start(server.port, rule, factory)
                try {
                    withTimeout(30.seconds) { body(rig) }
                } finally {
                    rig.stop()
                }
            }
        }
    }
}

/** The real socket's io, refusing the next sends a thread other than the loop makes when told to. */
internal class RefusingIo(
    private val real: EndpointLinks,
) : EndpointLinks by real {
    private val refusals = AtomicInt(0)

    /** The next [count] sends from a thread other than the loop's are refused as a full socket, taking nothing. */
    fun refuseCallerSends(count: Int) = refusals.store(count)

    override fun send(batch: SendBatch): BatchSent =
        if (!onTheLoop() && refusals.fetchAndDecrement() > 0) BatchSent.UpTo(0, DatagramRefusal.NotNow.WouldBlock) else real.send(batch)
}

internal fun onTheLoop(): Boolean = currentThreadName().startsWith(LOOP_THREAD)

/** Once [armed], answers an allocation with a real buffer that throws [planted] the first time it is limited to the bytes that came: inside the connection. */
internal class ThrowingFactory(
    private val planted: Throwable,
) : BufferFactory by BufferPool.io {
    @Volatile
    var armed = false

    private val out = AtomicInt(0)

    /** Throwing buffers not given back. */
    fun unfreed(): Int = out.load()

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer {
        val real = BufferPool.io.allocate(size, byteOrder)
        if (!armed) return real
        out.incrementAndFetch()
        return ThrowingBuffer(planted, real) { out.decrementAndFetch() }
    }
}

/** Counts the buffers it gave that are not back, and once [armed] refuses to give any: it throws [planted]. */
internal class RefusingFactory(
    private val planted: Throwable,
) : BufferFactory by BufferPool.io {
    @Volatile
    var armed = false

    private val out = AtomicInt(0)

    /** Buffers not given back. */
    fun unfreed(): Int = out.load()

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer {
        if (armed) throw planted
        out.incrementAndFetch()
        return CountedOut(BufferPool.io.allocate(size, byteOrder)) { out.decrementAndFetch() }
    }
}

@OptIn(InternalBufferApi::class)
private class CountedOut(
    private val real: PlatformBuffer,
    private val freed: () -> Unit,
) : PlatformBuffer by real,
    BufferWrapper {
    override fun wrapped(): PlatformBuffer = real

    override fun freeNativeMemory() {
        freed()
        real.freeNativeMemory()
    }
}

@OptIn(InternalBufferApi::class)
private class ThrowingBuffer(
    private val planted: Throwable,
    private val real: PlatformBuffer,
    private val freed: () -> Unit,
) : PlatformBuffer by real,
    BufferWrapper {
    private val threw = AtomicInt(0)

    override fun wrapped(): PlatformBuffer = real

    override fun freeNativeMemory() {
        freed()
        real.freeNativeMemory()
    }

    override fun setLimit(limit: Int) {
        if (limit < real.capacity && threw.compareAndSet(expectedValue = 0, newValue = 1)) throw planted
        real.setLimit(limit)
    }
}

internal class ThrowingLoopWork(
    private val planted: Throwable,
) : LoopWork() {
    override fun run(port: LoopPort<LoopWork, ConnEnd>) = throw planted

    override fun gone(end: ConnEnd) = Unit
}

/** Holds the loop's thread until released. */
internal class HoldLoop : LoopWork() {
    val inside = CompletableDeferred<Unit>()
    private val released = AtomicInt(0)

    fun release() = released.store(1)

    override fun run(port: LoopPort<LoopWork, ConnEnd>) {
        inside.complete(Unit)
        while (released.load() == 0) Unit
    }

    override fun gone(end: ConnEnd) {
        inside.complete(Unit)
    }
}

/** Answers on the loop thread with the number of passes the loop has made. */
private class PassesWork(
    private val loop: Loop,
) : LoopWork() {
    val passes = CompletableDeferred<Long>()

    override fun run(port: LoopPort<LoopWork, ConnEnd>) {
        passes.complete(loop.counts.passes)
    }

    override fun gone(end: ConnEnd) {
        passes.completeExceptionally(IllegalStateException("the loop had stopped"))
    }
}

internal class ThrowingWork(
    private val planted: Throwable,
) : ConnWork() {
    override fun run(inside: Inside) = throw planted

    override fun gone(end: ConnEnd) = Unit
}

/** Holds the connection from inside until released, then throws what it is given. */
internal class HoldThenThrow(
    private val planted: Throwable,
) : ConnWork() {
    val inside = CompletableDeferred<Unit>()
    private val released = AtomicInt(0)

    fun release() = released.store(1)

    override fun run(inside: Inside) {
        this.inside.complete(Unit)
        while (released.load() == 0) Unit
        throw planted
    }

    override fun gone(end: ConnEnd) {
        inside.complete(Unit)
    }
}

/** Throws what it is given when a caller runs it, and does nothing when the loop does. */
internal class OnACaller(
    private val planted: Throwable,
) : ConnWork() {
    val settled = CompletableDeferred<Unit>()

    @Volatile
    var ranOnACaller = false

    override fun run(inside: Inside) {
        ranOnACaller = !onTheLoop()
        settled.complete(Unit)
        if (ranOnACaller) throw planted
    }

    override fun gone(end: ConnEnd) {
        settled.complete(Unit)
    }
}

/** Writes [bytes] to [stream] when a caller runs it, and does nothing when the loop does. */
internal class SendOnACaller(
    private val stream: QuicStreamId,
    private val bytes: ReadBuffer,
) : ConnWork() {
    val settled = CompletableDeferred<Unit>()

    @Volatile
    var sent = false

    override fun run(inside: Inside) {
        if (!onTheLoop()) {
            val address = (NativeBytes.addressOf(bytes) as ReadAddress.At).address
            (inside.streams.state as Streams.Open).send.send(stream, address, bytes.remaining(), WriteEnd.More)
            sent = true
        }
        settled.complete(Unit)
    }

    override fun gone(end: ConnEnd) {
        settled.complete(Unit)
    }
}

internal class LateWork : ConnWork() {
    val gone = CompletableDeferred<Int>()

    override fun run(inside: Inside) {
        gone.completeExceptionally(IllegalStateException("ran on a failed connection"))
    }

    override fun gone(end: ConnEnd) {
        gone.complete(1)
    }
}

/** Sends [bytes] on [stream] from a caller thread, not the loop: work that finds the loop inside runs there and is tried again. */
internal suspend fun sendOnACaller(
    rig: FailureRig,
    stream: QuicStreamId,
    bytes: ReadBuffer,
) {
    repeat(1_000) {
        val work = SendOnACaller(stream, bytes)
        runOnANewThread("core-test-caller") { rig.conn.submit(work, CallerPlace.MayEnter) }
        withTimeout(10.seconds) { work.settled.await() }
        if (work.sent) return
    }
    throw AssertionError("no caller ever sent")
}

/**
 * Submits the work [make] builds from a caller thread until a caller, not the loop, ran it: work that finds the loop
 * inside runs on the loop, where [OnACaller] declines.
 */
internal suspend fun runOnACaller(
    rig: FailureRig,
    make: () -> OnACaller,
) {
    repeat(100) {
        val work = make()
        runOnANewThread("core-test-caller") { rig.conn.submit(work, CallerPlace.MayEnter) }
        withTimeout(10.seconds) { work.settled.await() }
        if (work.ranOnACaller) return
    }
    throw AssertionError("the work never ran on a caller")
}
