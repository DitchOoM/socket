@file:OptIn(ExperimentalIoApi::class, InternalIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.QuicConnectionStats
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStatsRead
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.core.demux.SERVER_LOOP_THREAD
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.testing.withDescriptorsAbove127
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testkit.scaled
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import java.lang.management.ManagementFactory
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * Design D5.8, measured as counts: what each shape of datagram receive costs per datagram delivered. Reported, not
 * gated. Shapes: (A) the core's `receiveDatagram()`, one suspend per datagram; (B) the public `receiveStep`, which
 * reads each datagram in place from the batch the connection lent.
 * Per shape, on one JVM over loopback: the bytes the loop thread and the receiving caller's thread allocate, the
 * caller's dispatcher dispatches (each one a continuation resumed by the loop), and the UDP packets per datagram.
 */
class DatagramReceiveShapeCounts {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    /**
     * Where the flood's reader runs: on a thread of its own, resumed by a dispatch, or unconfined, resumed in place on
     * the loop (no dispatch, so its resumes are not counted).
     */
    private enum class Placement { OwnThread, Unconfined }

    /** A way to receive datagrams: answers how many were delivered, 0 once none will come. */
    private sealed interface Shape {
        val label: String

        suspend fun receive(): Int
    }

    private class Suspending(
        private val channel: CoreDatagramChannel,
    ) : Shape {
        override val label = "A suspend receive()"

        override suspend fun receive(): Int =
            when (val received = channel.receiveDatagram()) {
                is SingleDatagramReceive.Received -> {
                    received.buffer.freeIfNeeded()
                    1
                }
                is SingleDatagramReceive.Closed, SingleDatagramReceive.Overlapped -> 0
            }
    }

    /** The step of `Datagrams.OnePeer`: the datagram is read in place inside the handler, not copied out. */
    private class Stepping(
        private val channel: CoreDatagramChannel,
    ) : Shape {
        override val label = "B receiveStep, read in place"

        private val handler = DatagramHandler { it.payload.remaining }

        override suspend fun receive(): Int =
            when (channel.receiveStep(handler)) {
                ReceiveStep.Delivered -> 1
                ReceiveStep.Overlapped, is DatagramReceipt.Closed -> 0
            }
    }

    @Test
    fun pingPongOf64ByteDatagrams() =
        recordedBlocking {
            withDescriptorsAbove127 {
                skipOnMissingNativeLib(DatagramReceiveShapeCounts::class) {
                    withCoreServer(
                        realClock,
                        options = ON.forServer(),
                        onConnection = { echo(it.coreDatagrams, losing = LOST_ECHO) },
                    ) { server ->
                        val payload = payloadOf(ECHO_BYTES)
                        for (make in listOf<(CoreConnection) -> Shape>({ Suspending(it.coreDatagrams) }, { Stepping(it.coreDatagrams) })) {
                            val client = connectCore(realClock, server.port, loops = loops, factory = leakedMemory(), options = ON)
                            val shape = make(client.connection)
                            val dispatcher = CountingDispatcher("dgram-shape-echo")
                            val before = statsOf(client.connection)
                            val echoed = AtomicLong()
                            val resender = Resender(client.connection.coreDatagrams, echoed)
                            val row =
                                onDispatcher(dispatcher) {
                                    val channel = client.connection.coreDatagrams

                                    suspend fun once() {
                                        payload.position(0)
                                        assertIs<DatagramAnswer.Queued>(channel.offer(payload))
                                        if (shape.receive() != 1) fail("the echo ended early")
                                        echoed.incrementAndGet()
                                    }
                                    repeat(ECHO_WARM_UP) { once() }
                                    measuredRow(
                                        threadId(client.loop.name),
                                        Thread.currentThread().id,
                                        dispatcher,
                                    ) { repeat(ECHOES) { once() } }
                                }
                            val resent = resender.stop()
                            assertTrue(resent > 0, "${shape.label}: the echo the server lost was never sent again")
                            val after = statsOf(client.connection)
                            val wire = (after.packetsSent + after.packetsReceived - before.packetsSent - before.packetsReceived).toDouble()
                            report("echo 64 B", shape.label, row, ECHOES.toLong(), wire / (ECHO_WARM_UP + ECHOES), "resent $resent")
                            client.connection.close(QuicError.NoError)
                            dispatcher.close()
                        }
                    }
                }
            }
        }

    @Test
    fun oneWayFloodOf1000ByteDatagrams() =
        recordedBlocking {
            withDescriptorsAbove127 {
                skipOnMissingNativeLib(DatagramReceiveShapeCounts::class) {
                    val accepted = Channel<CoreConnection>(Channel.UNLIMITED)
                    withCoreServer(realClock, options = ON.forServer(), onConnection = { accepted.send(it) }) { server ->
                        val payload = payloadOf(FLOOD_BYTES)
                        for ((make, placement) in listOf<Pair<(CoreConnection) -> Shape, Placement>>(
                            { c: CoreConnection -> Suspending(c.coreDatagrams) } to Placement.OwnThread,
                            { c: CoreConnection -> Stepping(c.coreDatagrams) } to Placement.OwnThread,
                            { c: CoreConnection -> Suspending(c.coreDatagrams) } to Placement.Unconfined,
                        )) {
                            val client = connectCore(realClock, server.port, loops = loops, factory = leakedMemory(), options = ON)
                            val sending = client.connection.coreDatagrams
                            // The first datagram makes the server's connection; the receiver starts once it is handed over.
                            payload.position(0)
                            sending.send(payload)
                            val receiving = withTimeout(10.seconds) { accepted.receive() }
                            val shape = make(receiving)
                            val dispatcher = CountingDispatcher("dgram-shape-flood")
                            val delivered = AtomicLong()
                            val ended = CompletableFuture<kotlin.Result<Unit>>()
                            suspend {
                                while (true) {
                                    val got = shape.receive()
                                    if (got == 0) break
                                    delivered.addAndGet(got.toLong())
                                }
                            }.startCoroutine(
                                Continuation(
                                    when (placement) {
                                        Placement.OwnThread -> dispatcher
                                        Placement.Unconfined -> Dispatchers.Unconfined
                                    } + Job(),
                                ) { ended.complete(it) },
                            )
                            flood(sending, payload, FLOOD_WARM_UP_MS)
                            settle(delivered)
                            val loopId = threadId(SERVER_LOOP_THREAD)
                            // Unconfined, the loop resumes the reader in place: the reader's thread is the loop's.
                            val callerId =
                                when (placement) {
                                    Placement.OwnThread -> dispatcher.threadId()
                                    Placement.Unconfined -> loopId
                                }
                            val before = statsOf(receiving)
                            val deliveredBefore = delivered.get()
                            val load = ManagementFactory.getOperatingSystemMXBean().systemLoadAverage
                            val row =
                                measuredRow(loopId, callerId, dispatcher) {
                                    flood(sending, payload, FLOOD_MS)
                                    settle(delivered)
                                }
                            val after = statsOf(receiving)
                            val got = delivered.get() - deliveredBefore
                            val received = after.datagramsReceived - before.datagramsReceived
                            val dropped = after.datagramDrops.receiveQueue - before.datagramDrops.receiveQueue
                            val wire = (after.packetsSent + after.packetsReceived - before.packetsSent - before.packetsReceived).toDouble()
                            report(
                                "flood 1000 B",
                                "${shape.label}, $placement",
                                row,
                                got,
                                wire / got,
                                "%.4f (%d of %d, load1 %.2f, %.0f delivered/s) | %s".format(
                                    dropped.toDouble() / received,
                                    dropped,
                                    received,
                                    load,
                                    got * 1000.0 / FLOOD_MS,
                                    row.cpu(got),
                                ),
                            )
                            client.connection.close(QuicError.NoError)
                            ended.get(10, TimeUnit.SECONDS)
                            dispatcher.close()
                            assertTrue(got > 0, "${shape.label}: nothing was delivered")
                        }
                    }
                }
            }
        }

    /** Sends [payload] as fast as the send queue takes it for [millis], waiting for room when it is full. */
    private suspend fun flood(
        channel: CoreDatagramChannel,
        payload: PlatformBuffer,
        millis: Long,
    ) {
        val until = System.nanoTime() + millis * 1_000_000
        while (System.nanoTime() < until) {
            payload.position(0)
            when (channel.offer(payload)) {
                is DatagramAnswer.Queued -> Unit
                is DatagramAnswer.QueueFull -> channel.awaitRoom()
                else -> fail("the flood's send was refused")
            }
        }
        yield()
    }

    /** Waits until the receiver has delivered all it will: its count holds still for 50 ms. */
    private suspend fun settle(delivered: AtomicLong) {
        var last = -1L
        while (true) {
            delay(50)
            val now = delivered.get()
            if (now == last) return
            last = now
        }
    }

    private class Row(
        val loop: Long,
        val caller: Long,
        val dispatches: Long,
        val loopCpu: Long,
        val callerCpu: Long,
        val wall: Long,
    ) {
        /** The CPU each thread spent per [datagrams], in ns, and its share of the wall time. */
        fun cpu(datagrams: Long) =
            "loop cpu %.0f ns/op (%.2f of wall), reader cpu %.0f ns/op (%.2f of wall)".format(
                loopCpu.toDouble() / datagrams,
                loopCpu.toDouble() / wall,
                callerCpu.toDouble() / datagrams,
                callerCpu.toDouble() / wall,
            )
    }

    /**
     * The two threads' allocation and CPU and the caller's dispatches over one run of [block]. A TOTAL, once, and no gate: this
     * class prints what each receive shape costs (nothing here asserts a number), and its flood runs for a time, not a count, so
     * there is no round to repeat.
     */
    private inline fun measuredRow(
        loop: Long,
        caller: Long,
        dispatcher: CountingDispatcher,
        block: () -> Unit,
    ): Row {
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val dispatchesFrom = dispatcher.dispatches.get()
        val loopCpuFrom = threads.getThreadCpuTime(loop)
        val callerCpuFrom = threads.getThreadCpuTime(caller)
        val wallFrom = System.nanoTime()
        var loopBytes = 0L
        val callerBytes = AllocationWindows.totalOfOneRunOn(caller) { loopBytes = AllocationWindows.totalOfOneRunOn(loop) { block() } }
        return Row(
            loopBytes,
            callerBytes,
            dispatcher.dispatches.get() - dispatchesFrom,
            threads.getThreadCpuTime(loop) - loopCpuFrom,
            threads.getThreadCpuTime(caller) - callerCpuFrom,
            System.nanoTime() - wallFrom,
        )
    }

    private fun report(
        workload: String,
        shape: String,
        row: Row,
        datagrams: Long,
        wirePer: Double,
        drops: String,
    ) = println(
        "[dgram shape] %s | %s | loop %.1f B/op | caller %.1f B/op | resumes %.3f/op | dispatches %.3f/op | wire %.3f/op | drops %s | n=%d"
            .format(
                workload,
                shape,
                row.loop.toDouble() / datagrams,
                row.caller.toDouble() / datagrams,
                row.dispatches.toDouble() / datagrams,
                row.dispatches.toDouble() / datagrams,
                wirePer,
                drops,
                datagrams,
            ),
    )

    /**
     * Echoes each datagram back, except the one numbered [losing] (from 1), which it lets go as the network would: a
     * DATAGRAM frame is never retransmitted (RFC 9221), so every run proves the ping-pong outlives a lost echo.
     */
    private suspend fun echo(
        channel: CoreDatagramChannel,
        losing: Int,
    ) {
        var number = 0
        while (true) {
            when (val received = channel.receiveDatagram()) {
                is SingleDatagramReceive.Received -> {
                    if (++number != losing) channel.offer(received.buffer)
                    received.buffer.freeIfNeeded()
                }
                is SingleDatagramReceive.Closed, SingleDatagramReceive.Overlapped -> return
            }
        }
    }

    /**
     * Sends the ping again each time [echoed] holds still for [LOST_AFTER]: a lost DATAGRAM frame is never retransmitted
     * (RFC 9221), so without this a lost ping or echo parks the ping-pong until the idle timeout ends the connection. Off
     * the measured threads: the loop sees only the pings sent again.
     */
    private inner class Resender(
        channel: CoreDatagramChannel,
        echoed: AtomicLong,
    ) {
        private val spare = payloadOf(ECHO_BYTES)
        private val resent = AtomicLong()
        private val job =
            CoroutineScope(Dispatchers.Default).launch {
                var seen = echoed.get()
                while (true) {
                    delay(LOST_AFTER)
                    val now = echoed.get()
                    if (now == seen) {
                        spare.position(0)
                        if (channel.offer(spare) is DatagramAnswer.Queued) resent.incrementAndGet()
                    }
                    seen = now
                }
            }

        /** Stops sending again; answers how many pings were. */
        suspend fun stop(): Long {
            job.cancelAndJoin()
            spare.freeIfNeeded()
            return resent.get()
        }
    }

    private fun <T> onDispatcher(
        dispatcher: CoroutineDispatcher,
        block: suspend () -> T,
    ): T {
        val done = CompletableFuture<kotlin.Result<T>>()
        block.startCoroutine(Continuation(dispatcher + Job()) { done.complete(it) })
        return done.get(120, TimeUnit.SECONDS).getOrThrow()
    }

    private suspend fun statsOf(connection: CoreConnection): QuicConnectionStats = assertIs<QuicStatsRead.Read>(connection.stats()).stats

    private fun payloadOf(size: Int) =
        BufferPool.io.allocate(size.bytes).apply {
            repeat(size) { writeByte(it.toByte()) }
            resetForRead()
        }

    private fun threadId(name: String): Long =
        Thread
            .getAllStackTraces()
            .keys
            .first { it.name == name }
            .id

    private companion object {
        val ON = coreTestOptions.withDatagrams(DatagramSupport.Enabled())
        const val ECHO_BYTES = 64
        const val FLOOD_BYTES = 1000
        const val ECHO_WARM_UP = 2_000

        /** The warm-up echo the server loses on purpose, as the network may lose any. */
        const val LOST_ECHO = 100

        /** How long the ping-pong holds still before its ping is sent again; well inside the idle timeout at any scale. */
        val LOST_AFTER = 500.milliseconds.scaled
        const val ECHOES = 5_000
        const val FLOOD_WARM_UP_MS = 500L
        const val FLOOD_MS = 2_500L
    }
}

/** An [ArrayQueueDispatcher] that counts its dispatches: here, each one is a continuation the loop resumed. */
internal class CountingDispatcher(
    private val name: String,
) : CoroutineDispatcher() {
    private val inner = ArrayQueueDispatcher(name)
    val dispatches = AtomicLong()

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        dispatches.incrementAndGet()
        inner.dispatch(context, block)
    }

    fun threadId(): Long =
        Thread
            .getAllStackTraces()
            .keys
            .first { it.name == name }
            .id

    fun close() = inner.close()
}
