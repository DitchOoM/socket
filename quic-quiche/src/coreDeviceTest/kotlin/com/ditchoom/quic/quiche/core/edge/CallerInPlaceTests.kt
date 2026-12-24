package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.writeFully
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.ScopedReadResult
import com.ditchoom.quic.quiche.core.conn.CallerPlace
import com.ditchoom.quic.quiche.core.conn.Conn
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.Inside
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.observe.OpPlace
import com.ditchoom.quic.quiche.core.sched.SendRule
import com.ditchoom.quic.quiche.core.sched.StreamSteer
import com.ditchoom.quic.quiche.core.testing.HeldClock
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.udp.DatagramBatchIo
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SendBatchResult
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.testkit.flight.holdingALoopOnPurpose
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.ToConvert)

/** Callers that are not on a main dispatcher enter the connection and send in place; one that finds another inside leaves its work for them. */
class CallerInPlaceTests {
    private val clock = HeldClock()

    /** Loops whose sockets lend callers lanes, whatever this host's own rule. */
    private val loops = LoopSet(1, clock = clock, sends = SendRule.InPlace, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun callersOnDefaultSendInPlace() =
        recordedBlocking {
            skipOnMissingNativeLib(CallerInPlaceTests::class) {
                withEchoServer(realClock) { port ->
                    val recorder = arrayOfNulls<RecordingIo>(1)
                    val client = connectCore(realClock, port, loops = loops) { RecordingIo(it).also { io -> recorder[0] = io } }
                    val io = recorder[0]!!
                    val connection = client.connection
                    val before = client.loop.callerCounts.loopWakes
                    val payload = Random(11).nextBytes(ECHO_BYTES)
                    val sent = sendWithTheLoopHeld(client, io, payload)
                    assertTrue(sent.sendsInPlace > 0 && sent.sendsByThread.keys.none { it.startsWith(LOOP_THREAD) }, "$sent")
                    withContext(Dispatchers.Default) {
                        val stream = connection.openStream()
                        repeat(ECHOES) { assertContentEquals(payload, echoOver(stream, payload), "echo $it") }
                    }
                    val wakes = client.loop.callerCounts.loopWakes - before
                    val inPlace = client.loop.callerCounts.sendsInPlace
                    val enteredInPlace = client.conn.counts.enteredInPlace
                    val sendsByThread = io.sendsByThread()
                    val breakdown =
                        "[core in-place] $ECHOES echoes of $ECHO_BYTES B: caller-caused loop wakes=$wakes, in-place sends=$inPlace, " +
                            "caller entries=$enteredInPlace, left for holder=${client.conn.counts.leftForHolder}, " +
                            "handed to loop=${client.conn.counts.handedToLoop}, deferred=${client.loop.callerCounts.sendsDeferred}, " +
                            "sends by thread=$sendsByThread"
                    println(breakdown)
                    // Measurements, not gates: how often a caller's read finds something to send, and how often the loop is asleep when a
                    // thread other than itself has news for it (a datagram's arrival, a lane busy when a caller came, a timer armed
                    // earlier than its sleep), depends on how fast this machine runs the loop between two echoes.
                    println("[core in-place] wakes per echo=${wakes.toDouble() / ECHOES}")
                    connection.close(QuicError.NoError)
                }
            }
        }

    /**
     * A caller does not send a connection's datagrams ahead of ones the loop wrote for it and has not sent: the loop
     * leaves the connection only once its batch went to the socket. One that left first let a caller's later packet
     * number reach the peer before the loop's ACK, and the peer's acknowledgement of the later one set quiche's loss
     * timer for the earlier: a timer per echo, which callers armed earlier than the loop slept and so woke it.
     *
     * The two writes are on two streams: a stream has one sender, and a second write on it answers SenderBusy while the first is still in
     * its call, which it can be when the loop already sends its bytes.
     */
    @Test
    fun aCallerNeverSendsAheadOfDatagramsTheLoopWroteAndHasNotSent() =
        recordedBlocking {
            skipOnMissingNativeLib(CallerInPlaceTests::class) {
                withEchoServer(realClock) { port ->
                    val held = arrayOfNulls<HeldLoopSend>(1)
                    val client = connectCore(realClock, port, loops = loops) { HeldLoopSend(it).also { io -> held[0] = io } }
                    val io = held[0]!!
                    val counts = client.conn.counts
                    val payload = Random(3).nextBytes(ECHO_BYTES)
                    withContext(Dispatchers.Default) {
                        val stream = client.connection.openStream()
                        val another = client.connection.openStream()
                        assertContentEquals(payload, echoOver(stream, payload), "the first echo")
                        io.holdNextLoopSend()
                        // A main-thread caller hands its write to the loop, which writes it; that send waits in [HeldLoopSend].
                        val handed = async { withContext(MainCaller) { stream.writeFully(bytes(payload), 10.seconds) } }
                        assertTrue(io.holding.await(10, TimeUnit.SECONDS), "the loop sent, and its send is held")
                        val placedBefore = counts.enteredInPlace + counts.leftForHolder + counts.handedToLoop
                        val written = async { another.writeFully(bytes(payload), 10.seconds) }
                        withTimeout(10.seconds) {
                            while (counts.enteredInPlace + counts.leftForHolder + counts.handedToLoop == placedBefore) delay(1)
                        }
                        io.release.countDown()
                        handed.await()
                        written.await()
                    }
                    println("[core order] caller sends while the loop's send was held: ${io.overtaking.get()}")
                    assertEquals(0, io.overtaking.get(), "a caller sent the connection's datagrams while the loop's were unsent")
                    client.connection.close(QuicError.NoError)
                }
            }
        }

    /**
     * A caller that finds another caller inside the connection does not enter, hand its work to the loop or wake it: it
     * leaves the work, and the one inside runs it before leaving. The order is forced: the first caller is held inside until
     * the second has placed its work, and by the loop's clock its stay takes no time.
     */
    @Test
    fun aCallerThatFindsAnotherInsideLeavesItsWorkForThemAndHandsNothingToTheLoop() =
        workLeftForACallerInside(stay = 0L) { holder, left ->
            assertEquals(holder.heldBy, left.thread, "on the thread that was inside, not the loop")
        }

    /** One that was inside for a long step leaves at its bound: the loop runs what was left for it. */
    @Test
    fun workLeftForACallerAtItsBoundIsRunByTheLoop() =
        workLeftForACallerInside(stay = StreamSteer.LONG_STEP_NANOS) { _, left ->
            assertTrue(left.thread.startsWith(LOOP_THREAD), "on the loop: ${left.thread}")
        }

    private fun workLeftForACallerInside(
        stay: Long,
        ran: (HoldWork, NoteWork) -> Unit,
    ) = recordedBlocking {
        skipOnMissingNativeLib(CallerInPlaceTests::class) {
            withEchoServer(realClock) { port ->
                val client = connectCore(realClock, port, loops = loops)
                val holder = HoldWork()
                val left = NoteWork()
                clock.hold()
                val held = holdAsCaller(client.conn, holder)
                try {
                    assertTrue(holder.entered.await(10, TimeUnit.SECONDS), "a caller entered the connection")
                    val place = withContext(Dispatchers.Default) { client.conn.placed(left, CallerPlace.MayEnter) }
                    assertEquals(OpPlace.LeftForHolder, place, "the second caller found the first inside and left its work")
                    assertEquals(1L, left.ranOn.count, "it has not run: the one inside has not left")
                    clock.moveOn(stay)
                } finally {
                    holder.release.countDown()
                    held.join()
                    clock.letGo()
                }
                assertTrue(left.ranOn.await(10, TimeUnit.SECONDS), "the left work ran")
                ran(holder, left)
                client.connection.close(QuicError.NoError)
            }
        }
    }

    @Test
    fun aDatagramThatArrivesWhileACallerIsInsideIsCopiedAndRunNotDropped() = aDatagramArrivesWhileACallerIsInside(stay = 0L)

    @Test
    fun aDatagramCopiedForACallerAtItsBoundIsRunNotDropped() = aDatagramArrivesWhileACallerIsInside(stay = StreamSteer.LONG_STEP_NANOS)

    private fun aDatagramArrivesWhileACallerIsInside(stay: Long) =
        recordedBlocking {
            skipOnMissingNativeLib(CallerInPlaceTests::class) {
                val serverMayWrite = kotlinx.coroutines.CompletableDeferred<Unit>()
                val payload = Random(5).nextBytes(8_000)
                withEchoServer(
                    realClock,
                    unsolicited = {
                        serverMayWrite.await()
                        openStream().writeFully(bytes(payload), 10.seconds)
                    },
                ) { port ->
                    val client = connectCore(realClock, port, loops = loops, options = acceptingClientOptions)
                    val holder = HoldWork()
                    clock.hold()
                    val held = holdAsCaller(client.conn, holder)
                    try {
                        assertTrue(holder.entered.await(10, TimeUnit.SECONDS), "a caller entered the connection")
                        serverMayWrite.complete(Unit)
                        // The server's datagrams reach the loop while the caller is inside: they are copied, not dropped.
                        withTimeout(10.seconds) {
                            while (client.conn.counts.datagramsCopied == 0L) delay(10)
                        }
                        clock.moveOn(stay)
                    } finally {
                        holder.release.countDown()
                        held.join()
                        clock.letGo()
                    }
                    val received = ByteArrayOutputStream()
                    withTimeout(10.seconds) {
                        val stream = client.connection.acceptStream()
                        while (received.size() < payload.size) {
                            if (stream.read(
                                    10.seconds,
                                ) { received.write(it.readByteArray(it.remaining())) } !is ScopedReadResult.Data<*>
                            ) {
                                break
                            }
                        }
                    }
                    println(
                        "[core copy] copied=${client.conn.counts.datagramsCopied} dropped=${client.conn.counts.datagramsDropped} " +
                            "held by ${holder.heldBy}",
                    )
                    assertContentEquals(payload, received.toByteArray(), "what the server sent while the caller held the connection")
                    assertTrue(client.conn.counts.datagramsCopied >= 1L, "a datagram was copied")
                    assertEquals(0L, client.conn.counts.datagramsDropped, "no datagram was dropped")
                    client.connection.close(QuicError.NoError)
                }
            }
        }

    /**
     * Makes a caller thread enter [conn] and block in [holder] until released. Work that finds the loop inside runs on
     * the loop instead; [HoldWork] declines that and the hold is tried again, so a caller always ends up holding.
     */
    private fun holdAsCaller(
        conn: Conn,
        holder: HoldWork,
    ): Thread {
        val thread =
            Thread {
                while (holder.entered.count > 0) {
                    val target = holder.ran.get() + 1
                    conn.submit(holder, CallerPlace.MayEnter)
                    while (holder.ran.get() < target) Thread.sleep(1)
                }
            }
        thread.name = "test-caller"
        thread.start()
        return thread
    }

    private fun bytes(payload: ByteArray) =
        BufferFactory.Default.allocate(payload.size.bytes).apply {
            writeBytes(payload)
            resetForRead()
        }

    private companion object {
        const val ECHOES = 300
        const val ECHO_BYTES = 1024
    }
}

/** Work that notes the thread that ran it. */
private class NoteWork : ConnWork() {
    val ranOn = CountDownLatch(1)

    @Volatile
    var thread = "nobody"

    override fun run(inside: Inside) {
        thread = Thread.currentThread().name
        ranOn.countDown()
    }

    override fun gone(end: ConnEnd) = Unit
}

/** Work that blocks the thread inside the connection until released, unless it landed on the loop, where it declines. */
private class HoldWork : ConnWork() {
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    var heldBy = "nobody"
    val ran = AtomicInteger()

    override fun run(inside: Inside) {
        if (Thread.currentThread().name.startsWith(LOOP_THREAD)) {
            ran.incrementAndGet()
            return
        }
        ran.incrementAndGet()
        heldBy = Thread.currentThread().name
        entered.countDown()
        release.await()
    }

    override fun gone(end: ConnEnd) = Unit
}

/** A main dispatcher, so the caller's work is handed to the loop; it resumes on whichever thread answers. */
internal object MainCaller : MainCoroutineDispatcher() {
    override val immediate: MainCoroutineDispatcher get() = this

    override fun isDispatchNeeded(context: CoroutineContext) = false

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) = block.run()
}

/**
 * A socket io whose first loop-thread send after [holdNextLoopSend] waits for [release]; it counts the sends other
 * threads make while that one waits.
 */
private class HeldLoopSend(
    private val real: DatagramBatchIo,
) : DatagramBatchIo by real {
    val holding = CountDownLatch(1)
    val release = CountDownLatch(1)
    val overtaking = AtomicInteger()
    private val phase = AtomicInteger(SENDING)

    fun holdNextLoopSend() = phase.set(ARMED)

    override fun send(batch: SendBatch): SendBatchResult {
        if (!Thread.currentThread().name.startsWith(LOOP_THREAD)) {
            if (phase.get() == HOLDING) overtaking.incrementAndGet()
            return real.send(batch)
        }
        if (batch.pending == 0 || !phase.compareAndSet(ARMED, HOLDING)) return real.send(batch)
        holding.countDown()
        holdingALoopOnPurpose("the loop's send is held to prove a caller never sends ahead of it") { release.await(10, TimeUnit.SECONDS) }
        phase.set(SENDING)
        return real.send(batch)
    }

    private companion object {
        const val SENDING = 0
        const val ARMED = 1
        const val HOLDING = 2
    }
}
