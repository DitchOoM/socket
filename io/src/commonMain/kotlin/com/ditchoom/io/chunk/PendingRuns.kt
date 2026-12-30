@file:OptIn(ExperimentalAtomicApi::class, ExperimentalSansIoApi::class, InternalIoApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoded
import com.ditchoom.buffer.codec.encodeIfFits
import com.ditchoom.buffer.codec.encodeOwned
import com.ditchoom.buffer.codec.shouldEncodeOffThread
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.Begins
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LinkFailures
import com.ditchoom.io.OwedWork
import com.ditchoom.io.ThrownFailures
import com.ditchoom.io.WorkEnd
import com.ditchoom.io.heldUntilReturned
import com.ditchoom.io.startOwed
import com.ditchoom.io.takeOnce
import com.ditchoom.io.within
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.ExperimentalSansIoApi
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration

/**
 * How much memory a link may hold unsent of what was queued ([PendingRuns]): a writer that would take what is held to [highBytes] or
 * more waits until the link has sent it down to [lowBytes] (the gap stops a writer waking on every message). The check is
 * made before a message is encoded, so one message may carry the total past the high mark, never further.
 */
@InternalIoApi
class SendBudget(
    val highBytes: Int,
    val lowBytes: Int,
    /** The size of one run of memory taken from the link's buffer factory; a message that needs more than a whole run goes the owned way. */
    val runBytes: Int = RUN_BYTES,
    /** Which run leaves as soon as it fills, while the writer goes on encoding the next; the rest leave in the gather at the end of the writer's turn. */
    val early: EarlyRuns = EarlyRuns.FirstRun,
) {
    init {
        require(runBytes > 0 && lowBytes in 0 until highBytes && highBytes >= runBytes) {
            "a send budget needs 0 <= low < high and high >= run, got low=$lowBytes high=$highBytes run=$runBytes"
        }
    }

    override fun equals(other: Any?): Boolean =
        other is SendBudget &&
            highBytes == other.highBytes &&
            lowBytes == other.lowBytes &&
            runBytes == other.runBytes &&
            early == other.early

    override fun hashCode(): Int = ((highBytes * 31 + lowBytes) * 31 + runBytes) * 31 + early.hashCode()

    override fun toString(): String = "SendBudget(high=$highBytes, low=$lowBytes, run=$runBytes, early=$early)"

    companion object {
        /** One run: 16 KiB, a quarter of the pooled link, so a burst of small messages seals a run every few hundred. */
        const val RUN_BYTES: Int = 16 * 1024

        /** 256 KiB high, 64 KiB low: sixteen runs in flight at most, roughly the socket send buffer, resumed at a quarter. */
        val Default = SendBudget(highBytes = 256 * 1024, lowBytes = 64 * 1024)
    }
}

/**
 * Which run of a turn's writes leaves the moment it fills. Measured (docs/perf-log.md): the first run alone ([FirstRun]) takes the
 * first message's wait for a burst back to about a send's, at no loss of messages a second; every run leaving as it fills lost up to
 * 31% of messages a second on a Mac for 512-byte messages in bursts of 1000 (32 operating-system calls a burst, against 2).
 */
@InternalIoApi
enum class EarlyRuns {
    /** None: every run leaves in the one gather at the end of the writer's turn. */
    Never,

    /** The first run of a turn: the first message is not held for the whole burst; the rest leave in one gather at the end. */
    FirstRun,
}

/**
 * The queue of a link ([com.ditchoom.io.queue]): the bytes it owes the peer, held as runs of the link's own buffer factory: a small message is
 * encoded straight into the open run ([appendNow]: no handle, no chain, no thread hop), and every run that has filled, with
 * the open one, leaves in ONE gather when the writer's dispatcher has run what it held ([flushTask]), so a burst is one
 * operating-system call and nothing waits on a timer. A value too large for a run is encoded on [worker] into an owned chain and
 * written whole after what was queued before it.
 *
 * - **Order**: runs leave oldest first and one flush is in flight at a time; a plain send waits for [drained] first.
 * - **Backpressure**: [budget] bounds the memory of the bytes owed (queued and in flight), the empty rest of a run a message did not fit with it; [awaitRoom] parks a writer past the high mark
 *   until completions bring it to the low mark.
 * - **Failure**: a flush that fails is sticky: every later append, plain write ([allWent]) and [drained] answers it, and nothing more is written.
 *
 * Shared state is under [lock], a spin lock held for a few instructions plus one encode.
 */
@InternalIoApi
internal class PendingRuns(
    private val factory: BufferFactory,
    private val budget: SendBudget,
    private val route: WriteRoute,
    private val failures: ThrownFailures,
    private val worker: CoroutineDispatcher,
    private val wait: Deadline,
    private val handedOver: (ReadBuffer) -> Unit,
) {
    private val lock = AtomicBoolean(false)

    /** Runs kept for the next burst: as many as the budget lets be owed, so a burst up to the high mark takes none from the factory. */
    private val maxSpare = (budget.highBytes / budget.runBytes).coerceAtLeast(1)

    // Under lock.
    private var open: PlatformBuffer? = null
    private val sealed = ArrayList<PlatformBuffer>(INITIAL_RUNS)
    private val writing = ArrayList<PlatformBuffer>(INITIAL_RUNS)
    private val spare = ArrayList<PlatformBuffer>(INITIAL_RUNS)
    private var inFlight = false
    private var writingBytes = 0L
    private val roomWaiters = ArrayList<CancellableContinuation<Unit>>(0)
    private val drainWaiters = ArrayList<CancellableContinuation<Unit>>(0)

    /** Bytes appended and not yet written, including the batch in flight. */
    private val owed = AtomicLong(0L)

    /** What is empty in the runs that take no more bytes and are not written yet: a message that did not fit the rest of a run left it so. */
    private val emptyTails = AtomicLong(0L)
    private var writingTails = 0L
    private val armed = AtomicBoolean(false)

    /** A run left early in this turn already ([EarlyRuns.FirstRun]); cleared where the turn's tail is written. */
    private val earlySent = AtomicBoolean(false)
    private val stuck = AtomicReference<Failure?>(null)

    /** Set once by the link's close: nothing is queued after it. */
    private val closed = AtomicBoolean(false)

    // Under lock: after the link's close, a run that comes back is freed, not kept.
    private var released = false

    private var armedContext: CoroutineContext? = null
    private var armedDispatcher: CoroutineDispatcher? = null
    private var scope: CoroutineScope? = null

    fun owes(): Boolean = owed.load() != 0L

    /** Whether all that was queued went to the link: a write may go now. Not when some is still owed, and not when some never went ([drained] says why). */
    fun allWent(): Boolean = !owes() && stuck.load() == null

    /** The bytes owed now (queued and in flight). */
    fun owedBytes(): Long = owed.load()

    /** The memory that what is owed holds: what [budget] bounds. */
    private fun heldBytes(): Long = owed.load() + emptyTails.load()

    /** Under lock: [run] takes no more bytes and is written next. */
    private fun seal(run: PlatformBuffer) {
        emptyTails.addAndFetch((run.capacity - run.position()).toLong()).let { }
        run.resetForRead()
        sealed.add(run)
    }

    private fun acquire() {
        while (!lock.compareAndSet(expectedValue = false, newValue = true)) { /* spin: held for an encode at most */ }
    }

    private fun release() = lock.store(false)

    // ---- the small path -------------------------------------------------------------------------------------------

    /**
     * Encodes [value] into the open run when it fits what is left of it and a flush is (or can be) scheduled on the caller's
     * dispatcher. [Unit] once appended, the sticky [Failure], or [NotNow] with nothing appended: wait for room, a fresh run, an
     * owned encode or a dispatcher, in [appendWaiting].
     */
    fun <T> appendNow(
        codec: Codec<T>,
        value: T,
        context: CoroutineContext,
    ): Any {
        stuck.load()?.let { return it }
        if (closed.load()) return failures.afterOurClose()
        if (heldBytes() >= budget.highBytes) return NotNow
        if (!armed.load() && !dispatches(context)) return NotNow
        if (codec.wireSize(value, EncodeContext.Empty).shouldEncodeOffThread()) return NotNow
        if (!lock.compareAndSet(expectedValue = false, newValue = true)) return NotNow
        val written: Long
        try {
            val run = open ?: takeRun().also { open = it }
            written = encodeInto(run, codec, value)
            counted(written)
            if (written < 0) {
                if (released && run.position() == 0) {
                    open = null
                    run.freeIfNeeded()
                }
                return NotNow
            }
        } finally {
            release()
        }
        seeOff(context)
        return Unit
    }

    /**
     * What was just appended leaves with the flush on its way, or, when none is, with one asked for now: on the caller's dispatcher, or here
     * for a caller who has none. Looked at after the append, never before it alone: a flush that was on its way then may have run
     * without these bytes. One still on its way now takes what is owed after it cleared [armed], so these are in it.
     */
    private fun seeOff(context: CoroutineContext) {
        if (armed.load()) return
        val dispatcher = context[ContinuationInterceptor]
        if (dispatcher is CoroutineDispatcher && dispatcher.isDispatchNeeded(context)) {
            arm(context, dispatcher)
        } else if (take() > 0) {
            startWriting()
        }
    }

    /** Whether a flush asked for in [context] comes once its caller's turn is over. */
    private fun dispatches(context: CoroutineContext): Boolean {
        val dispatcher = context[ContinuationInterceptor]
        return dispatcher is CoroutineDispatcher && dispatcher.isDispatchNeeded(context)
    }

    /** [value]'s bytes in [run], or -1 when it does not fit what is left (nothing is left of it in [run]). */
    private fun <T> encodeInto(
        run: PlatformBuffer,
        codec: Codec<T>,
        value: T,
    ): Long {
        val start = run.position()
        try {
            return codec.encodeIfFits(run, value).fold(written = { it.inWholeBytes }, tooLarge = { _, _ -> -1L })
        } catch (thrown: Throwable) {
            run.position(start)
            throw thrown
        }
    }

    private fun dispatcherOf(context: CoroutineContext): CoroutineDispatcher? {
        val dispatcher = context[ContinuationInterceptor] as? CoroutineDispatcher ?: return null
        return if (dispatcher.isDispatchNeeded(context)) dispatcher else null
    }

    private fun arm(
        context: CoroutineContext,
        dispatcher: CoroutineDispatcher,
    ) {
        if (!armed.compareAndSet(expectedValue = false, newValue = true)) return
        armedContext = context
        armedDispatcher = dispatcher
        dispatcher.dispatch(context, flushTask)
    }

    /** What the dispatcher runs once its turn comes: take everything owed and write it as one gather. */
    private val flushTask =
        Runnable {
            armed.store(false)
            earlySent.store(false)
            val batch = take()
            if (batch > 0) startWriting()
        }

    /** The slow path of [appendNow]: waits for room, then appends, continues in a fresh run, or encodes off the caller's thread. */
    suspend fun <T> appendWaiting(
        codec: Codec<T>,
        value: T,
        deadline: Deadline,
        context: CoroutineContext,
    ): Any {
        if (closed.load()) return failures.afterOurClose()
        val bound = boundOf(deadline)
        awaitRoom(bound)?.let { return it }
        val dispatcher = dispatcherOf(context)
        val offThread = codec.wireSize(value, EncodeContext.Empty).shouldEncodeOffThread()
        if (!offThread) {
            var tries = 0
            while (tries++ < 2) {
                acquire()
                val written: Long
                var filled = false
                try {
                    stuck.load()?.let { return it }
                    val run = open ?: takeRun().also { open = it }
                    written = encodeInto(run, codec, value)
                    counted(written)
                    if (written < 0) {
                        filled = true
                        // It does not fit what is left: this run is sealed and the value continues in a fresh one.
                        if (run.position() > 0) seal(run) else keep(run)
                        open = null
                    }
                } finally {
                    release()
                }
                // A run that has filled leaves now, while the writer goes on encoding the next one, when the budget says so.
                if (filled && early() && take() > 0) startWriting()
                if (written >= 0) {
                    if (dispatcher != null) arm(context, dispatcher) else return flushNow() ?: Unit
                    return Unit
                }
            }
        }
        return appendOwned(codec, value, bound)
    }

    /** A value too large for a run: encoded on the worker, then written whole after everything queued before it. */
    private suspend fun <T> appendOwned(
        codec: Codec<T>,
        value: T,
        bound: CallBound,
    ): Any {
        val encoded =
            heldUntilReturned<Encoded, Encoded>(
                { it.close() },
            ) { hold -> withContext(worker) { codec.encodeOwned(value).also { hold(it) } } }
        try {
            drained(bound).let { if (it is Failure) return it }
            while (true) {
                acquire()
                val mine =
                    try {
                        stuck.load()?.let { return it }
                        if (!inFlight && sealed.isEmpty() && open.untouched) {
                            inFlight = true
                            true
                        } else {
                            false
                        }
                    } finally {
                        release()
                    }
                if (mine) break
                drained(bound).let { if (it is Failure) return it }
            }
            val size = encoded.size.inWholeBytes
            owed.addAndFetch(size).let { }
            encoded.handOff()
            val links = ArrayList<ReadBuffer>(encoded.linkCount())
            encoded.forEachLink { links.add(it) }
            val failed =
                try {
                    val left = bound.left(route.clock).coerceAtLeast(Duration.ZERO)
                    for (link in links) handedOver(link)
                    if (links.size == 1) route.write(links[0], left) else route.writeGroup(links, left)
                    null
                } catch (thrown: Throwable) {
                    failures.failure(thrown)
                }
            // A bound that passed with none of it out ends this call and not the link: what is written next goes.
            completed(size, if (failed is DeadlinePassed && failed.bytesTaken == 0L) null else failed, emptyList())
            return failed ?: Unit
        } finally {
            encoded.close()
        }
    }

    private val PlatformBuffer?.untouched: Boolean get() = this == null || position() == 0

    // ---- backpressure ---------------------------------------------------------------------------------------------

    /** Waits while the link owes the high mark or more, until it owes the low mark or less; the sticky or deadline [Failure] if it comes to that. */
    private suspend fun awaitRoom(bound: CallBound): Failure? {
        while (true) {
            stuck.load()?.let { return it }
            if (heldBytes() < budget.highBytes) return null
            waitFor(bound, roomWaiters) { heldBytes() < budget.highBytes || stuck.load() != null }.let { if (it is Failure) return it }
        }
    }

    /** Waits until nothing is owed and nothing is in flight, flushing on the caller's own turn when no dispatcher flushes. The sticky or deadline [Failure], or null. */
    suspend fun drained(deadline: Deadline): Any = drained(boundOf(deadline))

    /** [drained] as a part of a call that waits for more than this. */
    suspend fun drained(bound: CallBound): Any {
        while (true) {
            stuck.load()?.let { return it }
            if (isDrained()) return Unit
            flushNow()?.let { return it }
            if (isDrained()) return Unit // the link took it at once: nothing to wait for, so no continuation
            waitFor(bound, drainWaiters) { isDrained() || stuck.load() != null }.let { if (it is Failure) return it }
        }
    }

    private fun isDrained(): Boolean = owed.load() == 0L

    /** Takes what is owed now and writes it, in this coroutine if no flush is in flight; null when written, queued behind the flush in flight, or nothing owed. */
    private suspend fun flushNow(): Failure? {
        earlySent.store(false)
        val batch = take()
        if (batch == 0) return stuck.load()
        startWriting()
        return stuck.load()
    }

    /** One bound for a call, from here on, whatever it waits for: room, the drain, its own write. */
    private fun boundOf(deadline: Deadline): CallBound = CallBound.of(deadline.toDuration(), route.clock)

    /** [Unit] once [done], also when that came in the moment [bound] passed; else the bound's [Failure]. */
    private suspend fun waitFor(
        bound: CallBound,
        waiters: ArrayList<CancellableContinuation<Unit>>,
        done: () -> Boolean,
    ): Any {
        suspend fun park() {
            suspendCancellableCoroutine<Unit> { cont ->
                acquire()
                val ready =
                    try {
                        if (done()) true else waiters.add(cont).let { false }
                    } finally {
                        release()
                    }
                if (ready) {
                    cont.resumeWith(Result.success(Unit))
                } else {
                    cont.invokeOnCancellation {
                        acquire()
                        try {
                            waiters.remove(cont)
                        } finally {
                            release()
                        }
                    }
                }
            }
        }
        val left = bound.left(route.clock)
        if (left.isInfinite()) park() else route.clock.within(left, { }) { park() }
        return if (left.isInfinite() || done()) Unit else LinkFailures.deadline
    }

    private fun wake(waiters: ArrayList<CancellableContinuation<Unit>>) {
        acquire()
        val woken: Array<CancellableContinuation<Unit>>
        try {
            if (waiters.isEmpty()) return
            woken = waiters.toTypedArray()
            waiters.clear()
        } finally {
            release()
        }
        for (cont in woken) cont.resumeWith(Result.success(Unit))
    }

    // ---- writing ----------------------------------------------------------------------------------------------------

    /** Moves every sealed run, and the open one, into the batch to write, unless a batch is in flight. How many runs; 0 for none. */
    private fun take(): Int {
        acquire()
        try {
            if (inFlight || stuck.load() != null) return 0
            val run = open
            if (run != null && run.position() > 0) {
                seal(run)
                open = null
            }
            if (sealed.isEmpty()) return 0
            var bytes = 0L
            var tails = 0L
            for (i in 0 until sealed.size) {
                val r = sealed[i]
                bytes += r.remaining()
                tails += r.capacity - r.remaining()
                writing.add(r)
            }
            sealed.clear()
            writingBytes = bytes
            writingTails = tails
            inFlight = true
            return writing.size
        } finally {
            release()
        }
    }

    // The batch is `writing`, owned by whoever set inFlight until completed().
    private fun startWriting() {
        for (i in 0 until writing.size) handedOver(writing[i])
        val answer =
            try {
                route.nowRuns(writing)
            } catch (thrown: Throwable) {
                thrown
            }
        when (answer) {
            Unit -> completed(writingBytes, null, writing)
            is Throwable -> completed(writingBytes, failures.failureOrNull(answer), writing)
            is NowWrite -> writeInBackground(Ask.Begun(answer))
            else -> writeInBackground(Ask.Whole)
        }
    }

    /** How the batch in flight is written: the link took it and says when it is over, or it is written now. */
    private sealed interface Ask {
        class Begun(
            val write: NowWrite,
        ) : Ask

        data object Whole : Ask
    }

    private var asked: Ask = Ask.Whole

    /** What the write of the batch in flight came to. */
    private sealed interface BatchEnd {
        data object Written : BatchEnd

        class Failed(
            val why: Failure,
        ) : BatchEnd
    }

    private var batchEnd: BatchEnd = BatchEnd.Written

    /**
     * The write of the batch in flight, one at a time: every writer that waits for room or for the drain waits for its end. A write that
     * fails is this link's to answer, never its scope's to hear.
     */
    private val batchWrite =
        object : OwedWork {
            override suspend fun work() {
                batchEnd =
                    try {
                        when (val ask = asked) {
                            is Ask.Begun -> ask.write.await()
                            Ask.Whole ->
                                if (writing.size == 1) {
                                    route.write(writing[0], wait.toDuration())
                                } else {
                                    route.writeGroup(writing, wait.toDuration())
                                }
                        }
                        BatchEnd.Written
                    } catch (thrown: Throwable) {
                        BatchEnd.Failed(failures.failure(thrown))
                    }
            }

            override fun onEnd(how: WorkEnd) {
                val end = if (how is WorkEnd.Threw) BatchEnd.Failed(End.Threw(how.thrown)) else batchEnd
                when (end) {
                    BatchEnd.Written -> completed(writingBytes, null, writing)
                    is BatchEnd.Failed -> completed(writingBytes, end.why, writing)
                }
            }
        }

    private fun writeInBackground(ask: Ask) {
        asked = ask
        val owner =
            scope
                ?: CoroutineScope(armedDispatcher ?: worker).also { scope = it }
        owner.startOwed(batchWrite)
    }

    private fun ThrownFailures.failureOrNull(thrown: Throwable): Failure = failure(thrown)

    /** The batch is over (any thread): its runs are free again, its bytes no longer owed, and what queued meanwhile is flushed next. */
    private fun completed(
        bytes: Long,
        failed: Failure?,
        batch: List<PlatformBuffer>,
    ) {
        var more = false
        acquire()
        try {
            // Before its bytes are owed no more: who finds nothing owed finds the failure ([allWent]).
            if (failed != null) stuck.store(failed)
            for (i in 0 until batch.size) {
                val run = batch[i]
                run.resetForWrite()
                keep(run)
            }
            // Nothing more is written after a failure: what queued behind it has no one to go to once the link ended.
            if (released && failed != null) dropQueued()
            if (batch === writing) {
                writing.clear()
                emptyTails.addAndFetch(-writingTails).let { }
            }
            inFlight = false
            more = sealed.isNotEmpty() || (open != null && open!!.position() > 0)
        } finally {
            release()
        }
        val left = owed.addAndFetch(-bytes)
        if (failed != null || left + emptyTails.load() <= budget.lowBytes) wake(roomWaiters)
        if (failed != null || left == 0L) wake(drainWaiters)
        if (more && failed == null) {
            val context = armedContext
            val dispatcher = armedDispatcher
            if (context != null && dispatcher != null) {
                arm(context, dispatcher)
            } else if (take() > 0) {
                startWriting()
            }
        } else if (more) {
            wake(drainWaiters)
        }
    }

    // ---- close ------------------------------------------------------------------------------------------------------

    /**
     * The link's close. Nothing owed (or a flush that failed, which the writer was told): the runs are freed and false
     * answers, the caller closes at once. Otherwise true: the caller returns, and in the background what is owed is
     * written, then [then] closes the link, then the runs are freed. The wait ends when everything is written, when a write
     * fails, when [deadline] passes (a bounded policy only), or when a second close finds the first still waiting (it
     * answers false: the caller closes at once, which fails the write in flight). [owed] runs once, before the background work
     * can start, when the answer is true; [then] runs once.
     */
    fun closeAfterFlush(
        deadline: Deadline,
        owed: () -> Unit,
        then: suspend () -> Unit,
    ): Boolean {
        if (!closed.compareAndSet(expectedValue = false, newValue = true)) return false
        if (stuck.load() != null || !owes()) {
            freeRuns()
            return false
        }
        owed()
        CoroutineScope(
            worker,
        ).startOwed(takeOnce(then) { it() }, begins = Begins.WhileActive, work = { drained(deadline) }) { freeRuns() }
        return true
    }

    /** The link ended: every run held but the batch in flight goes back now, and that batch's when the link is done with it. */
    fun end() = freeRuns()

    /** Frees every run held but the batch in flight, whose runs [completed] frees when the link is done with them. */
    private fun freeRuns() {
        acquire()
        val dropped: Long
        try {
            released = true
            dropped = dropQueued()
            for (i in 0 until spare.size) spare[i].freeIfNeeded()
            spare.clear()
        } finally {
            release()
        }
        // What was dropped is owed no more: a writer or a finish waiting for it goes on, and is answered by the link's own end.
        if (dropped > 0) {
            owed.addAndFetch(-dropped).let { }
            wake(roomWaiters)
            wake(drainWaiters)
        }
    }

    /** Under lock: frees the runs queued and not in flight; how many bytes they held. */
    private fun dropQueued(): Long {
        var bytes = 0L
        for (i in 0 until sealed.size) {
            bytes += sealed[i].remaining()
            emptyTails.addAndFetch(-(sealed[i].capacity - sealed[i].remaining()).toLong()).let { }
            sealed[i].freeIfNeeded()
        }
        sealed.clear()
        open?.let {
            bytes += it.position()
            it.freeIfNeeded()
        }
        open = null
        return bytes
    }

    /** Under lock: [run], empty, is kept for the next burst; freed when enough are kept, or the link ended. */
    private fun keep(run: PlatformBuffer) {
        if (released || spare.size >= maxSpare) run.freeIfNeeded() else spare.add(run)
    }

    /**
     * Under lock, with [bytes] just put into the open run (-1: they did not fit): they are owed before a flush can take them. Counted later, a
     * flush that already wrote them made what is owed less than it was, and hid as many bytes of another caller: his `write` went in front of
     * what he had queued, and his `flush` answered with it still here.
     */
    private fun counted(bytes: Long) {
        if (bytes > 0) owed.addAndFetch(bytes).let { }
    }

    /** Whether the run that just filled leaves now, as [SendBudget.early] says; a first run only once a turn. */
    private fun early(): Boolean = budget.early == EarlyRuns.FirstRun && earlySent.compareAndSet(expectedValue = false, newValue = true)

    private fun takeRun(): PlatformBuffer = spare.removeLastOrNull() ?: factory.allocate(budget.runBytes.bytes)

    private companion object {
        const val INITIAL_RUNS = 16
    }
}
