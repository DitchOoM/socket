@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.Deadline
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.handleStreams
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.observe.LoopCounts
import com.ditchoom.quic.quiche.core.observe.MoveWhy
import com.ditchoom.quic.quiche.core.observe.OpKind
import com.ditchoom.quic.quiche.core.observe.OpStage
import com.ditchoom.quic.quiche.core.observe.StreamSide
import com.ditchoom.quic.quiche.core.observe.records
import com.ditchoom.quic.quiche.core.observe.said
import com.ditchoom.quic.quiche.core.sched.ConnSteer
import com.ditchoom.quic.quiche.core.sched.CrowdWord
import com.ditchoom.quic.quiche.core.sched.HandlerChoice
import com.ditchoom.quic.quiche.core.sched.StreamSteer
import com.ditchoom.quic.quiche.core.testing.currentThreadName
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testkit.skip.SkipGate
import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.concurrent.atomics.update
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Where the library places a server's stream handlers by default: each starts on its connection's loop and moves to the
 * workers when a step runs long, one stream at a time; its steps keep their order and never overlap across a move; a
 * handler that runs in a dispatcher of its own is pinned there.
 */
class CoreStreamPlacementTests {
    private val loops = LoopSet(1, stack = testNetStack)

    /** Each served message's place, in the order served and of each stream apart: 'L' on the server's loop, 'W' off it. */
    private val served = AtomicReference(Served("", emptyMap()))

    @AfterTest
    fun closeLoops() = loops.close()

    /** The server's side of the connection, once it is offered. */
    private val serverSide = CompletableDeferred<CoreConnection>()

    private fun run(
        handler: suspend (QuicConnection, QuicStream) -> Unit = { _, s -> serve(s) },
        config: ServerConfig = ServerConfig(handlers = HandlerChoice.Auto),
        body: suspend CoroutineScope.(QuicConnection) -> Unit,
    ) = recordedBlocking {
        withCoreServer(
            config = config,
            onConnection = { core ->
                serverSide.complete(core)
                val connection = core.public()
                connection.handleStreams { handler(connection, this as QuicStream) }
            },
        ) { server ->
            withTimeout(60.seconds) {
                val connection = connectCore(server.port, loops = loops, factory = leakedMemory()).connection.public()
                warmUp(connection)
                body(connection)
            }
        }
    }

    /**
     * Serves the stream; [WITH_SIBLING] gives its handler a second, paced coroutine that steps with it once [RELEASE] is
     * served, and not before: its short steps are not in a window between long steps the test sends.
     */
    private val withSibling: suspend (QuicConnection, QuicStream) -> Unit =
        { _, stream ->
            val serving = AtomicInt(0)
            val released = CompletableDeferred<Unit>()
            coroutineScope {
                serve(stream, serving, released) { command ->
                    // The busy stream's handler has a second coroutine: it moves with the stream, and never runs beside
                    // its sibling. Paced, so its steps interleave with the sibling's without saturating the loop.
                    if (command == WITH_SIBLING) {
                        launch {
                            released.await()
                            repeat(300) {
                                if (serving.incrementAndFetch() != 1) fail("two steps of one stream ran at once")
                                serving.decrementAndFetch()
                                delay(1)
                            }
                        }
                    }
                }
            }
        }

    /**
     * Serves 8-byte messages until the stream ends: each is a sequence number and a command, and is answered as it came.
     * Command [SPIN] holds the step that serves it for longer than a step may hold the loop.
     */
    private suspend fun serve(
        stream: QuicStream,
        /** The steps of this stream's handler running now: never more than one. */
        serving: AtomicInt = AtomicInt(0),
        /** Completed when [RELEASE] is served. */
        released: CompletableDeferred<Unit> = CompletableDeferred(),
        /** Told the first message's command, as it is served. */
        first: (Int) -> Unit = { },
    ) {
        var firstSeen = false
        val message = BufferPool.io.allocate(MESSAGE.bytes)
        try {
            while (true) {
                message.resetForWrite()
                while (message.position() < MESSAGE) {
                    val more =
                        stream.receive.seam
                            .read(READ) { message.write(it) }
                            .fold({ true }, { false })
                    if (!more) return stream.send.finish().let { }
                }
                message.resetForRead()
                if (serving.incrementAndFetch() != 1) fail("two steps of one stream ran at once")
                val command = commandOf(message.readLong())
                message.resetForRead()
                if (!firstSeen) {
                    firstSeen = true
                    first(command)
                }
                if (command == SPIN) spin()
                if (command == RELEASE) released.complete(Unit)
                val place = if (onTheServersLoop()) 'L' else 'W'
                served.update { it.with(stream.id.id, place) }
                serving.decrementAndFetch()
                stream.send.seam.write(message, policy = WRITE)
            }
        } finally {
            message.freeNativeMemory()
        }
    }

    private fun spin() {
        val until = TimeSource.Monotonic.markNow() + (StreamSteer.LONG_STEP_NANOS * 3 / 2).nanoseconds
        while (until.hasNotPassedNow()) Unit
    }

    private fun onTheServersLoop(): Boolean = currentThreadName().startsWith(SERVER_THREAD) && !currentThreadName().contains("handler")

    private suspend fun QuicConnection.open(): QuicStream = openStream().getOrElse { fail("$it") }

    /** Sends message [seq] with [command] and waits for it to come back whole and unchanged. */
    private suspend fun QuicStream.trip(
        seq: Int,
        command: Int = ECHO,
    ) {
        val out =
            BufferPool.io.allocate(MESSAGE.bytes).apply {
                writeLong(message(seq, command))
                resetForRead()
            }
        val back = BufferPool.io.allocate(MESSAGE.bytes)
        try {
            send.seam.write(out, policy = WRITE)
            while (back.position() < MESSAGE) {
                receive.seam.read(READ) { back.write(it) }.fold({ }, { fail("the stream ended: $it") })
            }
            back.resetForRead()
            assertEquals(seq, seqOf(back.readLong()), "messages came back in the order sent")
        } finally {
            // the write borrowed `out`; both are the caller's to give back
            out.freeNativeMemory()
            back.freeNativeMemory()
        }
    }

    /**
     * A first stream's worth of echoes, so what the process does once (loading classes, compiling) is done before a test's
     * own streams: a first step that loads classes can run long enough to move its stream.
     */
    private suspend fun warmUp(connection: QuicConnection) {
        val s = connection.open()
        repeat(WARM_UP) { s.trip(it) }
        s.send.finish()
        served.store(Served("", emptyMap()))
    }

    private fun servedNow(): String = served.load().all

    /**
     * A step of the stream that took as long as a long step ([StreamSteer.LONG_STEP_NANOS]) other than the two the test spins
     * is a pause of the process (a collection, a descheduled thread): the stream then moves at its first spin, not its second,
     * as the steer is meant to. A run with such a pause says nothing of the claim, and is run again like a saturated one.
     */
    private suspend fun onlyTheTwoSpinsRanLong(stream: QuicStream) {
        val held =
            serverSide
                .await()
                .ops.trail
                .records()
                .filter { it.mark.kind == OpKind.Handler && it.stream == stream.id.id }
                .mapNotNull { it.stage as? OpStage.Held }
        if (held.size != 2 || held.any { it.on != StreamSide.Loop }) throw PausedProcess(held.map { "${it.on} ${it.nanos}ns" })
    }

    /** Where the server's side of the connection has its placed streams together, and how often they left the loop. */
    private suspend fun together(): CrowdWord = serverSide.await().handlers.together()

    /**
     * Echoes on a stream of its own until the connection's streams are together on the loop: answers that state. An echo a
     * window, not back to back: a connection returns to the loop after calm windows ([ConnSteer]), and echoes sent as fast as
     * they come back are the load that keeps the loop of a slow runner (a phone's, after a long suite, at about 2.7 ms an
     * echo) from ever being calm, so the connection stays on the workers for as long as the test echoes. Each echo is the
     * step that reads the loop's last window; the pause between them is what lets the windows be calm.
     */
    private suspend fun settled(connection: QuicConnection): CrowdWord {
        val s = connection.open()
        var seq = 0
        while (true) {
            val now = together()
            if (now.side == StreamSide.Loop) return now.also { s.send.finish() }
            s.trip(seq++)
            paced()
        }
    }

    /**
     * The pause after an echo whose steps are not the load the claim is about. The steer moves a stream whose steps fill a
     * quarter of its loop's windows, and a slow runner's echo is not a few tens of microseconds: a phone's cores sit at a
     * third of their clock when only a ping-pong wakes them, and an echo is then near a millisecond of each side's loop. Sent
     * back to back, such echoes are the hog the steer exists to move, and every claim about where a stream stays would be
     * about the runner. A window between echoes leaves the loop calm at any speed a step fits a window in.
     */
    private suspend fun paced() = delay((LoopCounts.LOAD_WINDOW_NANOS * 2).nanoseconds)

    /**
     * A saturated loop moves every stream of the connection to the workers together ([ConnSteer]), the quiet ones too: on a
     * runner short of CPU the warm-up's echoes alone can saturate it, and then a claim about where steps ran is about the
     * runner. So [claim] is shown on a run whose connection's streams stayed on the loop together from before it opened its
     * streams to its last step, which [together] counts; a run whose loop saturated (its claim held or not) is run again,
     * with new streams, and [SATURATED_RUNS] of them fail naming the saturation.
     */
    private suspend fun onACalmLoop(
        connection: QuicConnection,
        claim: suspend () -> Unit,
    ) {
        val saturated = ArrayList<String>()
        while (true) {
            val before = settled(connection)
            served.store(Served("", emptyMap()))
            val broken = runCatching { claim() }.exceptionOrNull()
            if (broken is PausedProcess) {
                saturated += "${servedNow()} (${broken.held})"
                if (saturated.size >= SATURATED_RUNS) fail("the process paused on every run, long steps beside the spins: $saturated")
                continue
            }
            if (together().outings == before.outings) {
                if (broken != null) throw broken
                return
            }
            saturated += servedNow()
            if (saturated.size >=
                SATURATED_RUNS
            ) {
                fail("the loop saturated on every run, moving the connection's streams together: $saturated")
            }
        }
    }

    @Test
    fun aStreamsHandlerStartsOnItsConnectionsLoop() =
        run { c ->
            onACalmLoop(c) {
                val s = c.open()
                repeat(50) {
                    s.trip(it)
                    paced()
                }
                val seen = servedNow()
                // The claim is where the stream STARTS. Echoes alone have no long step, so a stream that began on the loop and
                // left it later was moved by the hog rule: its loop's last windows were busy, with a quarter of them in handler
                // steps (a runner pause or a descheduled thread fills them; the steps themselves are tens of microseconds). That
                // is the loop's load, the run's to repeat like a saturated one, not a stream started elsewhere.
                val left = seen.indexOf('W')
                if (left > 0 && seen.drop(left).all { it == 'W' }) {
                    throw PausedProcess(listOf("began on the loop, moved to the workers after $left echoes: $seen"))
                }
                assertEquals("L".repeat(50), seen)
            }
        }

    @Test
    fun aStreamWhoseStepRunsLongMovesToTheWorkersAndKeepsItsOrder() =
        run(config = ServerConfig(handlers = HandlerChoice.Auto, handlerStallBound = StreamSteer.LONG_STEP_NANOS.nanoseconds)) { c ->
            onACalmLoop(c) {
                val s = c.open()
                repeat(20) {
                    s.trip(it)
                    paced()
                }
                s.trip(20, SPIN)
                s.trip(21, SPIN)
                // Back to back: a stream on the workers returns after calm windows, and paced echoes are calm ones.
                repeat(20) { s.trip(22 + it) }
                theStepsAfterTheSpinsRanOnTheWorkersUntilTheStreamCameBack(s)
            }
        }

    /**
     * The same stream with its echoes after the move a window apart, which are the calm windows a stream returns after: the
     * workers keep its steps in order until the steer brings it back, and then the loop does. The first claim's echoes go back to back, and
     * on a runner slow enough to spread twenty of them over four windows (an iOS simulator at 5 ms an echo, CI 49362577386) it
     * returns before the last of them, which is the steer doing as it is meant to.
     */
    @Test
    fun aStreamOnTheWorkersComesBackToTheLoopAfterItsCalmWindowsAndKeepsItsOrder() =
        run(config = ServerConfig(handlers = HandlerChoice.Auto, handlerStallBound = StreamSteer.LONG_STEP_NANOS.nanoseconds)) { c ->
            onACalmLoop(c) {
                val s = c.open()
                repeat(20) {
                    s.trip(it)
                    paced()
                }
                s.trip(20, SPIN)
                s.trip(21, SPIN)
                repeat(20) {
                    s.trip(22 + it)
                    paced()
                }
                theStepsAfterTheSpinsRanOnTheWorkersUntilTheStreamCameBack(s)
            }
        }

    /**
     * After the two long steps (the 22 first, on the loop) every step ran on the workers until the steer returned the stream
     * to the loop, and every one after the return ran on the loop. The return is the steer's own rule: it needs [StreamSteer.FIRST_NEED]
     * calm windows, one counted for each step that finds a window closed since the last, so how many of twenty back-to-back
     * steps run before it is how fast the runner runs them. The trail says which happened, and a stream that never returned
     * ran all twenty on the workers.
     */
    private suspend fun theStepsAfterTheSpinsRanOnTheWorkersUntilTheStreamCameBack(stream: QuicStream) {
        val seen = servedNow()
        onlyTheTwoSpinsRanLong(stream)
        assertEquals("L".repeat(22), seen.take(22), "the long steps themselves ran where the stream was: $seen")
        val after = seen.drop(22)
        val moved =
            serverSide
                .await()
                .ops.trail
                .records()
                .filter { it.mark.kind == OpKind.Handler && it.stream == stream.id.id }
                .mapNotNull { it.stage as? OpStage.Moved }
        assertEquals(StreamSide.Workers, moved.firstOrNull()?.to, "the long steps moved the stream to the workers: $moved")
        val returned = moved.drop(1)
        if (returned.isEmpty()) {
            val message = "no return was recorded, so every step after the second ran on the workers: $seen"
            assertEquals("W".repeat(after.length), after, message)
        } else {
            assertEquals(listOf(StreamSide.Loop), returned.map { it.to }, "the stream returned once: $moved")
            val why = returned.single().why
            assertTrue(why is MoveWhy.Return && why.calmWindows >= why.need, "the return waited for its calm windows: $why")
            assertTrue(Regex("W+L*").matches(after), "the steps ran on the workers until the return and on the loop after it: $seen")
        }
    }

    /**
     * The median round trip of [ECHOES] paced echoes: what a step costs on this runner, from above. A claim that a quiet
     * stream stays on the loop beside a stream the steer moved holds only where a quiet stream's step is far under what
     * makes a stream the hog of a busy window ([StreamSteer.HOG_STREAM_NANOS]); where one is not (a phone's cores at a
     * third of their clock), the steer is right to move it, and there is nothing for the claim to say.
     */
    private suspend fun echoRoundTripNanos(connection: QuicConnection): Long {
        val s = connection.open()
        val trips =
            List(ECHOES) { n ->
                val begun = TimeSource.Monotonic.markNow()
                s.trip(n)
                begun.elapsedNow().inWholeNanoseconds.also { paced() }
            }
        s.send.finish()
        return trips.sorted()[ECHOES / 2]
    }

    @Test
    fun aMovedStreamsOwnCoroutinesNeverOverlapAndTheConnectionsOtherStreamsStayOnTheLoop() =
        run(handler = { _, stream ->
            val serving = AtomicInt(0)
            coroutineScope {
                serve(stream, serving) { command ->
                    // The busy stream's handler has a second coroutine: it moves with the stream, and never runs beside
                    // its sibling. Paced, so its steps interleave with the sibling's without saturating the loop.
                    if (command == WITH_SIBLING) {
                        launch {
                            repeat(300) {
                                if (serving.incrementAndFetch() != 1) fail("two steps of one stream ran at once")
                                serving.decrementAndFetch()
                                delay(1)
                            }
                        }
                    }
                }
            }
        }) { c ->
            val roundTrip = echoRoundTripNanos(c)
            if (roundTrip > SLOW_RUNNER_NANOS) {
                recordSkip(
                    CoreStreamPlacementTests::class,
                    SkipReason.HostBehaviourDiffers(
                        "an echo takes ${roundTrip / 1_000} us here, over the ${SLOW_RUNNER_NANOS / 1_000} us under which a quiet " +
                            "stream's step is far below the ${StreamSteer.HOG_STREAM_NANOS / 1_000} us that makes it a hog",
                    ),
                    SkipGate.HostCannotProvideIt("a runner whose steps are short beside the steer's bounds"),
                )
                return@run
            }
            onACalmLoop(c) {
                val busy = c.open()
                val quiet = c.open()
                busy.trip(0, WITH_SIBLING)
                quiet.trip(0)
                busy.trip(1, SPIN)
                busy.trip(2, SPIN)
                busy.trip(3, RELEASE)
                // The loop's windows that the long steps filled pass: a loop that stays saturated moves every stream.
                delay((LoopCounts.LOAD_WINDOW_NANOS * 3).nanoseconds)
                repeat(30) {
                    busy.trip(4 + it)
                    quiet.trip(1 + it)
                    paced()
                }
                busy.send.finish()
                quiet.send.finish()
                val now = served.load()
                val busySteps = now.of[busy.id.id].orEmpty()
                val quietSteps = now.of[quiet.id.id].orEmpty()
                assertTrue(busySteps.substring(3).startsWith("W"), "the busy stream moved after its long steps: $busySteps")
                assertEquals("L".repeat(31), quietSteps, "the quiet stream stayed on the loop")
            }
        }

    @Test
    fun aHandlerInTheConnectionsDispatcherIsPinnedToTheLoop() =
        run(handler = { connection, stream -> withContext(connection.dispatcher) { serve(stream) } }) { c ->
            val s = c.open()
            repeat(10) { s.trip(it, SPIN) }
            repeat(10) { s.trip(10 + it) }
            assertEquals("L".repeat(20), servedNow(), "long steps did not move a handler pinned to the loop")
        }

    @Test
    fun aHandlerInADispatcherOfItsOwnIsPinnedOffTheLoop() =
        run(handler = { _, stream -> withContext(Dispatchers.Default) { serve(stream) } }) { c ->
            val s = c.open()
            repeat(20) { s.trip(it) }
            assertEquals("W".repeat(20), servedNow(), "short steps did not bring a handler pinned off the loop to it")
        }

    @Test
    fun theConnectionsTrailRecordsAHeldStepAndAMove() =
        run(config = ServerConfig(handlers = HandlerChoice.Auto, handlerStallBound = 1.milliseconds)) { c ->
            onACalmLoop(c) {
                val s = c.open()
                // A window between the echoes before the spins, as the other claims about long steps: the stream's first step
                // reads the window the loop closed last, and right after the settling's and the warm-up's echoes that window
                // is busy with other streams' handler steps (the bundle of a run on an API 36 emulator: busy 720, handler 389,
                // the stream's own 0), where a first 3 ms step is a hog and moves the stream at once, not after the second.
                s.trip(0)
                paced()
                s.trip(1, SPIN)
                s.trip(2, SPIN)
                s.trip(3)
                onlyTheTwoSpinsRanLong(s)
                val stages =
                    serverSide
                        .await()
                        .ops.trail
                        .records()
                        .filter { it.mark.kind == OpKind.Handler && it.stream == s.id.id }
                val held = stages.mapNotNull { it.stage as? OpStage.Held }
                assertEquals(2, held.size, "each long step was recorded held: ${stages.map { it.stage.said() }}")
                assertTrue(held.all { it.on == StreamSide.Loop && it.nanos >= 1_000_000L }, stages.map { it.stage.said() }.toString())
                val moved = stages.mapNotNull { it.stage as? OpStage.Moved }
                assertEquals(listOf(StreamSide.Workers), moved.map { it.to }, "the move was recorded: ${stages.map { it.stage.said() }}")
            }
        }

    private companion object {
        val READ = Deadline.Within(20.seconds)
        val WRITE = Deadline.Within(20.seconds)
        const val MESSAGE = Long.SIZE_BYTES
        const val WARM_UP = 2_000
        const val ECHO = 0
        const val SPIN = 1
        const val WITH_SIBLING = 2
        const val RELEASE = 3

        const val ECHOES = 15

        /**
         * A round trip over this (ten of the steer's hog bounds) is a runner whose steps are not short beside the steer's
         * bounds: a Pixel 10a, its cores at a third of their clock between echoes, took 5.9 ms.
         */
        const val SLOW_RUNNER_NANOS = StreamSteer.HOG_STREAM_NANOS * 10

        /** Runs whose loop saturated before the claim is given up on: each is a runner too short of CPU for it. */
        const val SATURATED_RUNS = 5
    }
}

/** A run in which a step of the stream other than the test's spins ran as long as a long step: [held] are the long steps. */
private class PausedProcess(
    val held: List<String>,
) : Exception("long steps beside the spins: $held")

/** One message: [seq] in the high 32 bits, [command] in the low 32. */
private fun message(
    seq: Int,
    command: Int,
): Long = (seq.toLong() shl 32) or (command.toLong() and 0xFFFF_FFFFL)

private fun seqOf(message: Long): Int = (message ushr 32).toInt()

private fun commandOf(message: Long): Int = message.toInt()

/** The places messages were served at, in order: all of them, and each stream's. */
private class Served(
    val all: String,
    val of: Map<Long, String>,
) {
    fun with(
        stream: Long,
        place: Char,
    ) = Served(all + place, of + (stream to (of[stream].orEmpty() + place)))
}
