package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.h3.SeamReceiveStream
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.outcome.End
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicStreamClosedException
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.QuicStreamSide
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.WaitEnd
import kotlinx.coroutines.Runnable
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.Volatile
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.startCoroutine
import kotlin.coroutines.suspendCoroutine
import kotlin.reflect.KFunction
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/*
 * The handshake between a read of a session's stream and the session's end, model checked.
 *
 * What is REAL here: the session core (`settle`, `sessionGone`), `LiveStream` (`readBegan`, `readEnded`, `sessionEnded`,
 * `stopUnread`), the public inline `read` over [SessionReceiveStream] (called as an app calls it, so the steps that run are the ones
 * it inlines), and `WebTransportSessionStreams.sweep`: the HTTP/3 side runs as shipped.
 *
 * What is a MODEL: the QUIC stream under it, [EndReadStream]. quic-quiche's `StreamTable`, `StreamEntry` and `ReadInbox` are
 * `@Confined` to one loop thread and cannot be driven from several threads, so the stream is a small model that takes the real
 * order of their operations, each step of the loop under one lock (the loop's turn): a read's `begin` (take what is held, else
 * park, then look at `stopAsked`, the real `StreamEntry.stopAfterLooking`: `ReadInbox.run`), `looked` (`StreamTable.looked`: keep `stopAsked`, wake the parked read to
 * look, stop only when it is still parked), and `stopAfterLooking`'s hand to the loop (`CoreReceiveStream.stopAfterLooking`).
 * A stop is applied where it is decided (the real `half.stop` hands a StopWork to the same loop; what arrives between is later
 * than the look).
 *
 * The claims: bytes and FIN QUIC held when the session ended are answered by the read that is out or the next one, exactly once;
 * no read waits for ever once the session has ended; the stream is stopped at most once, and never while it holds bytes the app
 * has not been told of, unless the app is done with the session.
 */

/** The wait of a read that takes what is held and waits for nothing. */
private val NOW = Deadline.Within(Duration.ZERO)

/** The QUIC stream under one receiving direction, and its loop. */
internal class EndReadStream(
    /** The control: `looked` finds no reader parked and forgets the ask, instead of keeping it for the read that parks. */
    private val forgetsAsk: Boolean,
) : SeamReceiveStream() {
    override val id: QuicStreamId = QuicStreamId(3)
    override val readPolicy: Deadline = Deadline.Within(15.seconds)

    private val lock = Any()
    private val work = ConcurrentLinkedQueue<(MutableList<() -> Unit>) -> Unit>()

    // Inside the loop only (under [lock]).
    private var open = true
    private var heldBytes = false
    private var heldFin = false
    private var parked: Continuation<Any>? = null
    private var stopAsked: Runnable? = null

    // Bytes that came before the end's look found the stream empty are owed an answer; those after it are not (the look was made).
    @Volatile var arrivedOpen = false

    private var foundEmpty = false

    private var arrivedAfterEmpty = false

    @Volatile var bytesAnswered = 0

    @Volatile var finAnswered = 0

    @Volatile var stopCalls = 0

    @Volatile var effectiveStops = 0

    @Volatile var appDone = false

    @Volatile var droppedHeldBeforeAppDone = false

    @Volatile var droppedHeldByApp = false

    /** The read the reader side is making: begins in the loop; answered when it finds bytes, the end, or the stop. */
    override suspend fun readNext(policy: Deadline): Any =
        suspendCoroutine { cont -> work.add { pending -> begin(cont, policy === NOW, pending) } }

    override suspend fun readNextKeeping(
        until: WaitEnd,
        atLeast: com.ditchoom.quic.ReadAtLeast,
    ): Any = readNext(if (until.left(clock) == Duration.ZERO) NOW else Deadline.UntilClosed)

    override fun receive(receiver: com.ditchoom.quic.QuicStreamReceiver): com.ditchoom.quic.StreamReceive =
        throw UnsupportedOperationException()

    override suspend fun <T> receiveNext(
        decoder: com.ditchoom.buffer.codec.Decoder<T>,
        framing: com.ditchoom.buffer.codec.FrameDetector,
        maxFrameBytes: com.ditchoom.buffer.ByteCount,
        until: WaitEnd,
    ): com.ditchoom.quic.NextFrame<T> = throw UnsupportedOperationException()

    override fun receiveDone() {}

    override fun readDone(bytes: ReadBuffer) {}

    override fun readKept(bytes: ReadBuffer) {}

    /** [CoreReceiveStream.stopAfterLooking]: nothing to do for a closed stream, else the look is handed to the loop. */
    override fun stopAfterLooking(code: QuicAppErrorCode) {
        if (!open) return
        work.add { pending -> looked(Runnable { stopNow(code) }, pending) }
    }

    override fun stop(code: QuicAppErrorCode) {
        work.add { _ -> stopNow(code) }
    }

    /** The peer's bytes and FIN reach the stream, in one pass. */
    fun arrive() {
        work.add { pending ->
            if (open) {
                if (foundEmpty) arrivedAfterEmpty = true else arrivedOpen = true
                heldBytes = true
                heldFin = true
                wake(pending)
            }
        }
    }

    /** The loop's turn: every piece of work handed to it runs, each whole; what it resumes runs after. */
    fun turn() {
        while (true) {
            val next = work.poll() ?: return
            val pending = ArrayList<() -> Unit>()
            synchronized(lock) { next(pending) }
            pending.forEach { it() }
        }
    }

    /** `ReadInbox.run` for a read that begins: take what is held, else park; a parked read looks at what a stop asked. */
    private fun begin(
        cont: Continuation<Any>,
        now: Boolean,
        pending: MutableList<() -> Unit>,
    ) {
        if (!open) return answerClosed(cont, pending)
        if (heldBytes) {
            heldBytes = false
            bytesAnswered++
            return answer(cont, pending, ReadBufferFor())
        }
        if (heldFin) {
            heldFin = false
            finAnswered++
            open = false
            return answer(cont, pending, ScopedRead.End.PeerFinished)
        }
        // A read that waits for nothing (the session has ended) is answered at once when nothing is held.
        if (now) {
            foundEmpty = true
            return answer(cont, pending, ScopedRead.DeadlinePassed)
        }
        parked = cont
        val asked = stopAsked
        if (asked != null) {
            stopAsked = null
            asked.run()
        }
        flush(pending)
    }

    /** `StreamTable.looked`: the parked read is woken to look; only a stream it found empty is stopped. */
    private fun looked(
        nothing: Runnable,
        pending: MutableList<() -> Unit>,
    ) {
        if (!open) return nothing.run()
        if (forgetsAsk && parked == null) return
        stopAsked = nothing
        if (parked == null) return
        wake(pending)
        if (parked != null) {
            foundEmpty = true
            stopAsked = null
            nothing.run()
        }
        flush(pending)
    }

    // The parked read takes what is held (bytes first, then the FIN).
    private fun wake(pending: MutableList<() -> Unit>) {
        val cont = parked ?: return
        when {
            heldBytes -> {
                heldBytes = false
                bytesAnswered++
                parked = null
                answer(cont, pending, ReadBufferFor())
            }
            heldFin -> {
                heldFin = false
                finAnswered++
                open = false
                parked = null
                answer(cont, pending, ScopedRead.End.PeerFinished)
            }
        }
    }

    private fun flush(pending: MutableList<() -> Unit>) = Unit

    /** What stopping does: what is held is dropped, and the read parked meets the stop. */
    private fun stopNow(code: QuicAppErrorCode) {
        stopCalls++
        if (!open) return
        if ((heldBytes || heldFin) && !appDone && !arrivedAfterEmpty) droppedHeldBeforeAppDone = true
        if (heldBytes || heldFin) droppedHeldByApp = true
        effectiveStops++
        open = false
        heldBytes = false
        heldFin = false
        val cont = parked
        parked = null
        if (cont != null) cont.resumeWithException(QuicStreamClosedException(id.id, QuicStreamSide.Read))
    }

    private fun answer(
        cont: Continuation<Any>,
        pending: MutableList<() -> Unit>,
        value: Any,
    ) {
        pending += { cont.resume(value) }
    }

    private fun answerClosed(
        cont: Continuation<Any>,
        pending: MutableList<() -> Unit>,
    ) {
        pending += { cont.resumeWithException(QuicStreamClosedException(id.id, QuicStreamSide.Read)) }
    }

    @Suppress("FunctionName")
    private fun ReadBufferFor(): ReadBuffer =
        BufferFactory
            .managed()
            .allocate(1.bytes)
            .also { it.writeByte(1) }
            .also { it.resetForRead() }
}

/** The session, one stream of it, and the reader, the end, the app and the loop acting on it. */
internal class EndReadRun(
    /** The control: a read looks at the session's state before it says it has begun, instead of after. */
    private val swapped: Boolean,
    /** The control: the loop's look forgets the ask when the read has not parked yet. */
    forgetsAsk: Boolean = false,
) {
    private val session = (testSessions().admit(QuicStreamId(0)) as SessionAdmit.Admitted).session
    val quic = EndReadStream(forgetsAsk)
    private val live = (session.streams.adopt(RawStream.ReceiveOnly(quic)) as StreamAdoption.Adopted).stream
    private val receive = SessionReceiveStream(quic, live)

    private val outstanding = AtomicReference<String?>(null)
    private val started =
        java.util.concurrent.atomic
            .AtomicInteger()
    private val answers = ConcurrentLinkedQueue<String>()

    /** The reader makes its next read, unless one is out. */
    fun read() {
        if (!outstanding.compareAndSet(null, "out")) return
        started.incrementAndGet()
        val body: suspend () -> String = if (swapped) ({ swappedRead() }) else ({ shippedRead() })
        body.startCoroutine(
            Continuation(EmptyCoroutineContext) { result ->
                answers += result.getOrElse { "threw ${it::class.simpleName}" }
                outstanding.set(null)
            },
        )
    }

    // A function of its own, not the body of the lambda that starts it. Lincheck 4.0 notes when an inlined call begins and ends by the ranges of
    // its marker variable, which a suspension point cuts into pieces: a read that goes from one piece into another without suspending ends more
    // calls than it began ("Shadow stack cannot be empty"). It leaves suspend functions out of that, and knows one by its Continuation
    // parameter, which a suspend lambda's `invokeSuspend` has not.
    private suspend fun shippedRead(): String = receive.read(quic.readPolicy) { skip() }.fold({ "bytes" }, ::why)

    // The control: the steps of [SessionReceiveStream.ask] with its first two swapped, the session's state read before the read says it has
    // begun.
    private suspend fun swappedRead(): String {
        val over = live.session.state() is SessionState.Ended
        live.readBegan()
        val got =
            try {
                quic.readNext(if (over) NOW else quic.readPolicy)
            } catch (stopped: QuicStreamClosedException) {
                stopped
            } finally {
                live.readEnded()
            }
        if (over && got === ScopedRead.DeadlinePassed) {
            live.stopUnread(WebTransportWire.WT_SESSION_GONE)
            return "session"
        }
        return when (got) {
            is ReadBuffer -> "bytes".also { quic.readDone(got) }
            ScopedRead.End.PeerFinished -> "fin"
            else -> "other $got"
        }
    }

    private fun why(told: Any): String =
        when (told) {
            End.PeerFinished -> "fin"
            is End.PeerClosed -> "session"
            else -> "other $told"
        }

    /** The peer ends the session. */
    fun end() {
        session.settle(PeerClosedClean)
    }

    /** The app is done with the session. */
    fun appDone() {
        quic.appDone = true
        session.streams.sweep()
    }

    fun arrive() = quic.arrive()

    fun turn() = quic.turn()

    /** After every thread has finished: the loop runs what is left, then the claims. */
    fun audit() {
        quic.turn()
        val ended = session.state() is SessionState.Ended
        check(!ended || outstanding.get() == null) { "a read waits for ever on an ended session; answers=$answers" }
        check(quic.bytesAnswered <= 1) { "bytes answered ${quic.bytesAnswered} times; answers=$answers" }
        check(quic.finAnswered <= 1) { "the FIN was answered ${quic.finAnswered} times; answers=$answers" }
        check(quic.effectiveStops <= 1) { "stopped ${quic.effectiveStops} times" }
        check(!quic.droppedHeldBeforeAppDone) { "the stream was stopped while it held bytes, before the app was done; answers=$answers" }
        // Only when a read was made: bytes nobody asked for are not owed an answer.
        check(!ended || started.get() == 0 || !quic.arrivedOpen || quic.bytesAnswered == 1 || quic.droppedHeldByApp) {
            "bytes held when the session ended were never answered (and the app did not drop them); answers=$answers"
        }
    }
}

/** The operations a scenario is made of, as one test class names them. */
private class Ops(
    val read: KFunction<*>,
    val end: KFunction<*>,
    val appDone: KFunction<*>,
    val arrive: KFunction<*>,
    val turn: KFunction<*>,
)

private fun ModelCheckingOptions.theScenarios(ops: Ops) =
    addCustomScenario {
        parallel {
            thread {
                actor(ops.read)
                actor(ops.read)
                actor(ops.read)
            }
            thread {
                actor(ops.end)
                actor(ops.appDone)
            }
            thread {
                actor(ops.arrive)
                actor(ops.turn)
                actor(ops.turn)
            }
        }
    }.addCustomScenario {
        parallel {
            thread {
                actor(ops.read)
                actor(ops.read)
            }
            thread {
                actor(ops.end)
            }
            thread {
                actor(ops.turn)
                actor(ops.arrive)
                actor(ops.turn)
            }
        }
    }.addCustomScenario {
        // Nothing arrives and the app is not done: a read the end missed has nothing to wake it.
        parallel {
            thread {
                actor(ops.read)
                actor(ops.read)
            }
            thread {
                actor(ops.end)
            }
            thread {
                actor(ops.turn)
                actor(ops.turn)
            }
        }
    }

/** The shipped order: a read says it has begun, then looks at the session's state; the end sets the state, then looks at the read. */
class EndReadLincheckTest {
    private val run = EndReadRun(swapped = false)

    @Operation(nonParallelGroup = "reader")
    fun read() = run.read()

    @Operation(nonParallelGroup = "app")
    fun end() = run.end()

    @Operation(nonParallelGroup = "app")
    fun appDone() = run.appDone()

    @Operation(nonParallelGroup = "loop")
    fun arrive() = run.arrive()

    @Operation(nonParallelGroup = "loop")
    fun turn() = run.turn()

    @Validate
    fun audit() = run.audit()

    @Test
    fun aReadAndTheSessionsEndLoseNothingAndLeaveNoReadWaiting() {
        ModelCheckingOptions()
            .theScenarios(
                Ops(
                    EndReadLincheckTest::read,
                    EndReadLincheckTest::end,
                    EndReadLincheckTest::appDone,
                    EndReadLincheckTest::arrive,
                    EndReadLincheckTest::turn,
                ),
            ).minimizeFailedScenario(false)
            .iterations(0)
            .invocationsPerIteration(6_000)
            .check(this::class)
    }
}

/** The two steps swapped: the read looks at the session's state, then says it has begun. MUST fail. */
class SwappedEndReadLincheckTest {
    private val run = EndReadRun(swapped = true)

    @Operation(nonParallelGroup = "reader")
    fun read() = run.read()

    @Operation(nonParallelGroup = "app")
    fun end() = run.end()

    @Operation(nonParallelGroup = "app")
    fun appDone() = run.appDone()

    @Operation(nonParallelGroup = "loop")
    fun arrive() = run.arrive()

    @Operation(nonParallelGroup = "loop")
    fun turn() = run.turn()

    @Validate
    fun audit() = run.audit()

    @Test
    fun theSwappedOrderLosesBytesOrLeavesAReadWaiting() {
        val failed =
            assertFailsWith<LincheckAssertionError> {
                ModelCheckingOptions()
                    .theScenarios(
                        Ops(
                            SwappedEndReadLincheckTest::read,
                            SwappedEndReadLincheckTest::end,
                            SwappedEndReadLincheckTest::appDone,
                            SwappedEndReadLincheckTest::arrive,
                            SwappedEndReadLincheckTest::turn,
                        ),
                    ).minimizeFailedScenario(false)
                    .iterations(0)
                    .invocationsPerIteration(6_000)
                    .check(this::class)
            }
        // It fails on the claim the order protects: a read left waiting on an ended session, or bytes held at the end not answered.
        val message = failed.message.orEmpty()
        assertTrue("waits for ever" in message || "never answered" in message, "failed for another reason: $message")
    }
}

/** The loop's look finds the read not parked and forgets the ask the end made, so the read that parks next is never stopped. MUST fail. */
class ForgottenAskEndReadLincheckTest {
    private val run = EndReadRun(swapped = false, forgetsAsk = true)

    @Operation(nonParallelGroup = "reader")
    fun read() = run.read()

    @Operation(nonParallelGroup = "app")
    fun end() = run.end()

    @Operation(nonParallelGroup = "app")
    fun appDone() = run.appDone()

    @Operation(nonParallelGroup = "loop")
    fun arrive() = run.arrive()

    @Operation(nonParallelGroup = "loop")
    fun turn() = run.turn()

    @Validate
    fun audit() = run.audit()

    @Test
    fun aLookThatForgetsItsAskLeavesAReadWaiting() {
        val failed =
            assertFailsWith<LincheckAssertionError> {
                ModelCheckingOptions()
                    .theScenarios(
                        Ops(
                            ForgottenAskEndReadLincheckTest::read,
                            ForgottenAskEndReadLincheckTest::end,
                            ForgottenAskEndReadLincheckTest::appDone,
                            ForgottenAskEndReadLincheckTest::arrive,
                            ForgottenAskEndReadLincheckTest::turn,
                        ),
                    ).minimizeFailedScenario(false)
                    .iterations(0)
                    .invocationsPerIteration(6_000)
                    .check(this::class)
            }
        // It fails on the claim the order protects: a read left waiting on an ended session, or bytes held at the end not answered.
        val message = failed.message.orEmpty()
        assertTrue("waits for ever" in message || "never answered" in message, "failed for another reason: $message")
    }
}
