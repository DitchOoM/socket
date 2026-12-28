@file:OptIn(
    com.ditchoom.transport.InternalSocketApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.io.Clocks
import com.ditchoom.io.chunk.WriteCounting
import com.ditchoom.io.decode.DecodeCost
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.Observer
import com.ditchoom.transport.SlowStep
import com.ditchoom.transport.StepHeld
import com.ditchoom.transport.StepSite
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** [TickCodec]'s frames and decode, but not a view codec: its value is not borrowed from the bytes. */
internal class PlainTickCodec(
    private val of: TickCodec,
) : Codec<Tick> by of,
    FrameDetector by of

/**
 * Where a TCP frame callback runs on the JVM's owned loops: a small frame on the loop's thread, in the pass that read it; a large
 * or costly one on a worker; the order the sender's across both. Replies of one pass leave in one send, and a callback that held
 * the loop past its turn is told to the observer, on a clock the test moves.
 */
class TcpLoopCallbackTests {
    private fun tick(
        id: Int,
        payload: Int,
    ) = Tick().also {
        it.id = id
        it.payload = payload
    }

    private suspend fun readIds(
        wire: Wire,
        codec: TickCodec,
        count: Int,
    ): List<Int> {
        val ids = ArrayList<Int>()
        repeat(count) { wire.client.read(codec) { t: Tick -> ids += t.id }.orReturn { error("read failed: $it") } }
        return ids
    }

    @Test
    fun aSmallFrameRunsOnTheLoopAndALargeOneOnAWorkerInTheSendersOrder() =
        runTestNoTimeSkipping {
            val wire = Wire(leakedConfig())
            wire.open()
            try {
                // Transform cost, no size bound: 64 KiB is far past the loop's turn at its rate, 56 B is well inside it.
                val codec = TickCodec(WireSize.atLeast(8.bytes), DecodeCost.Transform)
                val threads = CopyOnWriteArrayList<String>()
                assertEquals(
                    TcpReceiving.Receiving,
                    wire.served.receiveFrames(codec, maxReplyBytes = (128 * 1024).bytes) { t: Tick, reply ->
                        threads += "${t.id}:${Thread.currentThread().name}"
                        reply.trySend(t, codec)
                    },
                )
                val sizes = listOf(1 to 48, 2 to 64 * 1024, 3 to 48, 4 to 112)
                val answered = ArrayList<Int>()
                for ((id, payload) in sizes) {
                    // One frame at a time: the next is sent once the last was answered, so each arrives in a pass of its own.
                    wire.client.write(tick(id, payload), codec).orReturn { error("send $it") }
                    answered += withTimeout(20.seconds) { readIds(wire, codec, 1) }
                }
                assertEquals(listOf(1, 2, 3, 4), answered)
                val onLoop = threads.map { it.substringBefore(':').toInt() to it.substringAfter(':').startsWith("io-loop") }
                // Placement of 1 and 2 is fixed by their size. Where 3 and 4 run is not: the worker's reply to 2 can reach the client
                // before it hands the stage back, so 3 may still land on the worker. The hand-back itself is proven on a
                // controlled scope in FrameFeedPlacementTests; here only what is deterministic is asserted, and order is the rest.
                assertEquals(listOf(1 to true, 2 to false), onLoop.take(2), "$threads")
                assertEquals(listOf(1, 2, 3, 4), onLoop.map { it.first }, "$threads")
            } finally {
                wire.close()
            }
        }

    @Test
    fun aCodecThatIsNotAViewCodecIsNeverRunOnTheLoop() =
        runTestNoTimeSkipping {
            val wire = Wire(leakedConfig())
            wire.open()
            try {
                val view = TickCodec()
                val plain = PlainTickCodec(view)
                val where = CopyOnWriteArrayList<String>()
                wire.served.receiveFrames<Tick, PlainTickCodec>(plain) { t: Tick, reply ->
                    where += Thread.currentThread().name
                    reply.trySend(t, view)
                }
                wire.client.write(tick(1, 24), view).orReturn { error("send $it") }
                assertEquals(listOf(1), withTimeout(10.seconds) { readIds(wire, view, 1) })
                assertTrue(where.none { it.startsWith("io-loop") }, "$where")
            } finally {
                wire.close()
            }
        }

    @Test
    fun repliesOfOnePassLeaveInOneSend() =
        runTestNoTimeSkipping {
            // Counting is chosen when a link's seat is made: on before the connection exists.
            WriteCounting.enable()
            val wire = Wire(leakedConfig())
            wire.open()
            try {
                val codec = TickCodec(WireSize.exact(32.bytes), DecodeCost.Parse)
                wire.served.receiveFrames(codec) { t: Tick, reply -> reply.trySend(t, codec) }
                val before = osCalls()
                // Three frames in one client write reach the server in one read, so one pass answers all three.
                val batch = BufferFactory.Default.allocate(96.bytes)
                for (id in 1..3) codec.encode(batch, tick(id, 24), EncodeContext.Empty)
                batch.resetForRead()
                wire.client.write(batch).orReturn { error("send $it") }
                assertEquals(listOf(1, 2, 3), withTimeout(10.seconds) { readIds(wire, codec, 3) })
                // The client's one write, and the server's one send of three replies.
                assertEquals(2L, osCalls() - before)
            } finally {
                WriteCounting.disable()
                wire.close()
            }
        }

    private fun osCalls(): Long = WriteCounting.snapshots().values.sumOf { it.osCalls }

    @Test
    fun aCallbackThatHeldTheLoopPastItsTurnIsToldToTheObserverAndAQuickOneIsNot() =
        runTestNoTimeSkipping {
            val facts = CopyOnWriteArrayList<Any>()
            val told = kotlinx.coroutines.CompletableDeferred<StepHeld>()
            val clock = ControlledClock()
            val config =
                leakedConfig()
                    .observe(
                        Tcp.Warning,
                        Observer { fact ->
                            facts += fact
                            if (fact is StepHeld) told.complete(fact)
                        },
                    ).withClocks(Clocks(clock, kotlin.time.Clock.System))
                    // The bound is the config's slow step: 1 ms, so the 5 ms callback is told and the instant ones are not.
                    .withSlowStep((SlowStep.Over.of(1.milliseconds) as SlowStep.Over.Made.Ok).slowStep)
            val wire = Wire(config)
            wire.open()
            try {
                val codec = TickCodec(WireSize.exact(16.bytes), DecodeCost.Parse)
                val calls = AtomicInteger()
                wire.served.receiveFrames(codec) { t: Tick, reply ->
                    // The second callback "takes" 5 ms on the link's clock; the first and third take none.
                    if (calls.incrementAndGet() == 2) clock.advance(5.milliseconds)
                    reply.trySend(t, codec)
                }
                for (id in 1..3) {
                    wire.client.write(tick(id, 8), codec).orReturn { error("send $it") }
                    assertEquals(listOf(id), withTimeout(10.seconds) { readIds(wire, codec, 1) })
                }
                val held =
                    kotlinx.coroutines.withTimeoutOrNull(10.seconds) { told.await() }
                        ?: error("no StepHeld; told: $facts, calls=${calls.get()}")
                assertEquals(StepSite.LoopCallback, held.site)
                assertEquals(5.milliseconds, held.held)
                assertEquals(1.milliseconds, held.bound)
            } finally {
                wire.close()
            }
            assertEquals(1, facts.filterIsInstance<StepHeld>().size, "only the slow callback is told: $facts")
        }

    @Test
    fun aSuspendHandlerThatHeldTheLoopBeforeItSuspendedIsToldAgainstTheConfigsSlowStep() =
        runTestNoTimeSkipping {
            val facts = CopyOnWriteArrayList<Any>()
            val told = kotlinx.coroutines.CompletableDeferred<StepHeld>()
            val clock = ControlledClock()
            val config =
                leakedConfig()
                    .observe(
                        Tcp.Warning,
                        Observer { fact ->
                            facts += fact
                            if (fact is StepHeld) told.complete(fact)
                        },
                    ).withClocks(Clocks(clock, kotlin.time.Clock.System))
                    .withSlowStep((SlowStep.Over.of(1.milliseconds) as SlowStep.Over.Made.Ok).slowStep)
            val wire = Wire(config)
            wire.open()
            try {
                val codec = TickCodec(WireSize.exact(16.bytes), DecodeCost.Parse)
                val calls = AtomicInteger()
                wire.served.receiveFrames(codec) { t: Tick, reply ->
                    // The second handler holds the loop 5 ms on the link's clock before it suspends; the time it is suspended
                    // is not the loop's, so only those 5 ms count. The first and third return at once.
                    if (calls.incrementAndGet() == 2) {
                        clock.advance(5.milliseconds)
                        kotlinx.coroutines.yield()
                    }
                    reply.send(t, codec)
                }
                for (id in 1..3) {
                    wire.client.write(tick(id, 8), codec).orReturn { error("send $it") }
                    assertEquals(listOf(id), withTimeout(10.seconds) { readIds(wire, codec, 1) })
                }
                val held =
                    kotlinx.coroutines.withTimeoutOrNull(10.seconds) { told.await() }
                        ?: error("no StepHeld; told: $facts, calls=${calls.get()}")
                assertEquals(StepSite.LoopCallback, held.site)
                assertEquals(5.milliseconds, held.held)
                assertEquals(1.milliseconds, held.bound)
            } finally {
                wire.close()
            }
            assertEquals(1, facts.filterIsInstance<StepHeld>().size, "only the slow handler is told: $facts")
        }

    @Test
    fun aSecondReceiverAndARawReadAreRefusedWhileOneHasTheConnection() =
        runTestNoTimeSkipping {
            val wire = Wire(leakedConfig())
            wire.open()
            try {
                val codec = TickCodec()
                wire.served.receiveFrames(codec) { _: Tick, _ -> }
                assertEquals(TcpReceiving.NotReceiving.AlreadyReading, wire.served.receiveFrames(codec) { _: Tick, _ -> })
                var refused = false
                try {
                    wire.served.read { remaining }
                } catch (_: com.ditchoom.io.ReadInProgress) {
                    refused = true
                }
                assertTrue(refused)
            } finally {
                wire.close()
            }
        }

    @Test
    fun aHandlerContinuesWhereItsAwaitedOperationCompletesOnTheLoopOrOnAWorker() =
        runTestNoTimeSkipping {
            val wire = Wire(leakedConfig())
            wire.open()
            try {
                val codec = TickCodec(WireSize.exact(16.bytes), DecodeCost.Parse)
                val log = CopyOnWriteArrayList<String>()
                val firstStarted = kotlinx.coroutines.CompletableDeferred<Unit>()

                fun name() = Thread.currentThread().name.let { if (it.startsWith("io-loop")) "loop" else "worker" }
                val big = BufferFactory.Default.allocate((16 * 1024 * 1024).bytes)
                big.position(big.limit())
                big.resetForRead()
                wire.served.receiveFrames(codec) { t: Tick, reply ->
                    log += "${t.id}:start:${name()}"
                    if (t.id == 1) firstStarted.complete(Unit)
                    when (t.id) {
                        // The peer does not read: the socket takes part of it and the handler waits for the loop to say the rest went.
                        1 -> {
                            reply.send(big)
                            log += "1:sent:${name()}"
                        }
                        // Resumed by a thread that is not the loop's: a worker. The worker resumes only once the loop's thread has left the
                        // handler (it is suspended), because a resume that lands before the suspension returns inline on the loop and the
                        // continuation is never handed anywhere: that race, not the loop, decided the answer when an empty
                        // `withContext(Dispatchers.IO) {}` stood here.
                        2 -> {
                            val handlerThread = Thread.currentThread()
                            kotlinx.coroutines.suspendCancellableCoroutine<Unit> { parked ->
                                Thread({
                                    while (handlerThread.stackTrace.any {
                                            it.className.startsWith(
                                                "com.ditchoom.tcp.TcpLoopCallbackTests",
                                            )
                                        }
                                    ) {
                                        Thread.yield()
                                    }
                                    parked.resumeWith(Result.success(Unit))
                                }, "foreign-worker").start()
                            }
                            log += "2:foreign:${name()}"
                        }
                        // The loop's own dispatcher resumes it: the loop.
                        3 -> {
                            kotlinx.coroutines.yield()
                            log += "3:yield:${name()}"
                        }
                    }
                    reply.trySend(t, codec)
                }
                wire.client.write(tick(1, 8), codec).orReturn { error("send $it") }
                withTimeout(20.seconds) { firstStarted.await() }
                // 16 MiB is more than the two socket buffers hold: the send cannot finish before the peer reads.
                assertEquals(listOf("1:start:loop"), log.toList(), "the handler waits while the peer does not read")
                var got = 0L
                while (got < 16L * 1024 * 1024) {
                    got += withTimeout(20.seconds) { wire.client.read { remaining.also { skip(it) } }.orReturn { error("read $it") } }
                }
                withTimeout(20.seconds) { while ("1:sent:loop" !in log) kotlinx.coroutines.delay(5) }
                for (id in 2..3) {
                    wire.client.write(tick(id, 8), codec).orReturn { error("send $it") }
                    withTimeout(
                        20.seconds,
                    ) { while (log.none { it.startsWith("$id:") && it.split(':')[1] != "start" }) kotlinx.coroutines.delay(5) }
                }
                assertEquals(
                    listOf("1:start:loop", "1:sent:loop", "2:start:loop", "2:foreign:worker", "3:start:loop", "3:yield:loop"),
                    log.toList(),
                )
            } finally {
                wire.close()
            }
        }
}
