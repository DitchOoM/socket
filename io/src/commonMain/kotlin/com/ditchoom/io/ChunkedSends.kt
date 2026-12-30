package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.ChainedWriteBuffer
import com.ditchoom.io.chunk.CallBound
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.chunk.NowWrite
import com.ditchoom.io.chunk.PendingRuns
import com.ditchoom.io.chunk.SendBudget
import com.ditchoom.io.chunk.Staging
import com.ditchoom.io.chunk.WriteRoute
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.ExperimentalSansIoApi
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.yield
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration

/**
 * The [ScopedSends] of a link that writes one buffer after another through [route]: a socket, a file, an in-memory sink.
 * What the route throws means a [Failure] for the link by [failures]; a transport counts what it hands over by overriding
 * [counted].
 *
 * That the caller's buffer is behind its last byte once a write went ([ByteOut.write]) is kept here, for every route and every way through
 * it ([gone]): a route may read what it is lent in place. How far a write got that failed or was cancelled only the route knows, and it says
 * so ([WriteRoute]).
 *
 * Every override here is final: an open override of a suspend member spills `this` into its continuation, which measured
 * +16 B a round trip on the JVM against the same code in a final class.
 */
@OptIn(ExperimentalAtomicApi::class, ExperimentalSansIoApi::class)
@InternalIoApi
open class ChunkedSends(
    internal val route: WriteRoute,
    private val failures: ThrownFailures,
    /** Where staging and the queue take memory from, read at the first one: the link's own factory, never a private allocator. */
    private val memoryOf: () -> BufferFactory = { BufferFactory.Default },
    /** How much a link may hold queued before `queue` waits. */
    private val budget: () -> SendBudget = { SendBudget.Default },
    /** Where a value too large for a run is encoded. */
    private val worker: CoroutineDispatcher = ownWork,
) : ScopedSends() {
    /** Staging of this link: made at the first write (as [memory] is read then), and ended with the link. */
    private sealed interface StagingCell {
        data object NotMade : StagingCell

        class Made(
            val staging: Staging,
        ) : StagingCell

        /** The link ended before any write made staging: one made after that is made ended. */
        data object Ended : StagingCell
    }

    private val cell = AtomicReference<StagingCell>(StagingCell.NotMade)

    private fun staging(): Staging {
        while (true) {
            when (val now = cell.load()) {
                is StagingCell.Made -> return now.staging
                StagingCell.NotMade -> StagingCell.Made(Staging(memoryOf())).let { if (cell.compareAndSet(now, it)) return it.staging }
                StagingCell.Ended -> StagingCell.Made(Staging.ended(memoryOf())).let { if (cell.compareAndSet(now, it)) return it.staging }
            }
        }
    }

    final override val memory: BufferFactory get() = memoryOf()

    // A builder writes into the same memory the link stages in.
    final override fun chain(): ChainedWriteBuffer = staging().chain()

    /** How long queued bytes wait for the peer once they leave: nobody waits for them with a bound of his own. Forever, but where a link ends a peer that takes nothing. */
    protected open val owedWait: Deadline get() = Deadline.UntilClosed

    // Made by the first `queue`: a link that never has one holds nothing for it.
    private val pending = AtomicReference<PendingRuns?>(null)

    private fun runs(): PendingRuns {
        pending.load()?.let { return it }
        val made = PendingRuns(memoryOf(), budget(), route, failures, worker, owedWait, ::counted)
        if (!pending.compareAndSet(null, made)) return pending.load()!!
        // Made after the close, or while it ran and did not see them: they keep nothing either ([over] is set before the close looks).
        if (over) made.end()
        return made
    }

    /** The link is over ([close]). */
    @Volatile
    private var over = false

    // The messages sent with no turn for the others of the caller's thread. Several senders may count at once: a count can be lost then, and
    // the run is longer by it. Not an [InlineRun]: some links make their sends for every message.
    private var calls = 0

    final override fun turnDue(): Boolean {
        if (calls >= InlineRun.LONGEST - 1) return true
        calls++
        return false
    }

    final override suspend fun giveTurn() {
        calls = 0
        yield()
    }

    final override fun sendNow(
        bytes: ReadBuffer,
        policy: Deadline,
    ): Any =
        when {
            !allQueuedWent() -> NotNow // what was queued before this one leaves first, or [sendWaiting] says why it never will
            !bytes.hasRemaining() -> Unit
            policy == Deadline.UntilClosed -> {
                // Counted when the route took them: an answer of NotNow takes nothing, and [sendWaiting] counts them then.
                val owed = bytes.remaining().toLong()
                val answer = route.now(bytes)
                if (answer !== NotNow && answer !is Throwable) counted(owed)
                if (answer === Unit) gone(bytes)
                settled(answer)
            }
            else -> {
                val owed = bytes.remaining().toLong()
                val answer = route.atOnce(bytes)
                if (answer === Unit) {
                    counted(owed)
                    gone(bytes)
                }
                answer
            }
        }

    final override suspend fun sendWaiting(
        now: Any,
        bytes: ReadBuffer,
        policy: Deadline,
    ): Any =
        try {
            if (now is NowWrite) {
                now.await()
            } else {
                // Nothing is kept across the wait: one more reference is 8 B in the continuation of each send that waits.
                if (policy is Deadline.Within && isOwing()) {
                    sendBehind(bytes, policy).let { if (it is Failure) return it }
                } else {
                    pending.load()?.drained(policy)?.let { if (it is Failure) return it }
                    if (!bytes.hasRemaining()) return Unit
                    counted(bytes)
                    route.write(bytes, policy.toDuration())
                }
            }
            gone(bytes)
        } catch (e: Exception) {
            failures.failure(e)
        }

    /** [PendingRuns.allWent]. */
    internal fun allQueuedWent(): Boolean = pending.load()?.allWent() ?: true

    private fun isOwing(): Boolean = pending.load()?.owes() == true

    /** A bounded write behind what is queued: one bound for both waits, from here on. [Unit], or the failure of what was ahead of it. */
    private suspend fun sendBehind(
        bytes: ReadBuffer,
        policy: Deadline.Within,
    ): Any {
        val bound = CallBound.of(policy.duration, route.clock)
        pending.load()?.drained(bound)?.let { if (it is Failure) return it }
        if (!bytes.hasRemaining()) return Unit
        counted(bytes)
        route.write(bytes, bound.left(route.clock).coerceAtLeast(Duration.ZERO))
        return Unit
    }

    /** [sendBehind] for the one message several buffers are. */
    private suspend fun sendRunsBehind(
        segments: ByteSegments,
        policy: Deadline.Within,
    ): Any {
        val bound = CallBound.of(policy.duration, route.clock)
        pending.load()?.drained(bound)?.let { if (it is Failure) return it }
        counted(segments.size.inWholeBytes)
        route.writeGroup(segments.runsInPlace(), bound.left(route.clock).coerceAtLeast(Duration.ZERO))
        return Unit
    }

    final override fun sendRunsNow(
        segments: ByteSegments,
        policy: Deadline,
    ): Any = groupNow(policy, { segments.runsInPlace() }, { segments.size.inWholeBytes })

    /** Tries [buffers] ([count] bytes, two buffers or more) as the ONE message they are, asked for only once the link may take them. */
    private inline fun groupNow(
        policy: Deadline,
        buffers: () -> List<ReadBuffer>,
        count: () -> Long,
    ): Any {
        if (policy != Deadline.UntilClosed || !allQueuedWent()) return NotNow
        val answer = route.nowGroup(buffers())
        // A group in flight is waited for by [sendRunsWaiting], as one buffer is by [sendWaiting].
        if (answer !== NotNow && answer !is Throwable) counted(count())
        return settled(answer)
    }

    final override suspend fun sendRunsWaiting(
        now: Any,
        segments: ByteSegments,
        policy: Deadline,
    ): Any =
        try {
            if (now is NowWrite) {
                now.await()
            } else {
                if (policy is Deadline.Within && isOwing()) {
                    sendRunsBehind(segments, policy).let { if (it is Failure) return it }
                } else {
                    pending.load()?.drained(policy)?.let { if (it is Failure) return it }
                    counted(segments.size.inWholeBytes)
                    route.writeGroup(segments.runsInPlace(), policy.toDuration())
                }
            }
            Unit
        } catch (e: Exception) {
            failures.failure(e)
        }

    /**
     * Sends [portion] now, whose buffers stay the caller's, as the one message it is: as [sendRunsNow], or [sendNow] for a single buffer.
     * What the pump of a machine writes through ([write]).
     */
    fun sendPortionNow(portion: Portion): Any {
        // Its memory is being taken back this moment: the write that waits has it from the copy.
        if (!portion.beginNow()) return NotNow
        var reader = LetsGo.NoMemory
        try {
            return portionNow(portion).also {
                if (it is NowWrite) {
                    reader = it
                } else if (it === Unit) {
                    portion.wentWhole()
                }
            }
        } finally {
            portion.passTo(reader)
        }
    }

    private fun portionNow(portion: Portion): Any {
        if (portion.size == 0) return Unit
        if (!allQueuedWent()) return NotNow
        val answer = route.nowRuns(portion.segments)
        if (answer !== NotNow && answer !is Throwable) counted(portion.size.toLong())
        return settled(answer)
    }

    /** After [sendPortionNow] answered neither [Unit] nor a [Failure]: the rest of it, waiting for as long as the peer takes. */
    suspend fun sendPortionWaiting(
        now: Any,
        portion: Portion,
    ): Any =
        try {
            if (now is NowWrite) {
                now.await()
            } else {
                pending.load()?.drained(Deadline.UntilClosed)?.let { if (it is Failure) return it }
                counted(portion.size.toLong())
                route.writePortion(portion)
            }
            if (portion.beginNow() || portion.begin()) {
                portion.wentWhole()
                portion.rest()
            }
            Unit
        } catch (e: Exception) {
            failures.failure(e)
        }

    /** While a write of [portion] is under way: its memory is not read any more from the return on ([ByteLink.letGo]). */
    suspend fun letGo(portion: Portion) = portion.letGo()

    final override fun <T> valueNow(
        value: T,
        encoder: Encoder<T>,
    ): Any = staging().encoded(value, encoder)

    override fun <T> appendNow(
        codec: Codec<T>,
        value: T,
        context: CoroutineContext,
    ): Any = runs().appendNow(codec, value, context)

    override suspend fun <T> appendWaiting(
        codec: Codec<T>,
        value: T,
        policy: Deadline,
        context: CoroutineContext,
    ): Any =
        try {
            runs().appendWaiting(codec, value, policy, context)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException || e is RuntimeException && e !is IllegalStateException) throw e
            failures.failure(e)
        }

    final override fun closeAfterFlush(
        policy: Deadline,
        owed: () -> Unit,
        then: suspend () -> Unit,
    ): Boolean = pending.load()?.closeAfterFlush(policy, owed, then) ?: false

    final override fun owedBytes(): Long = pending.load()?.owedBytes() ?: 0L

    final override fun close() {
        over = true
        // The runs `queue` filled (idle, open or sealed) are freed before the staging's own pool is closed.
        pending.load()?.end()
        while (true) {
            when (val now = cell.load()) {
                is StagingCell.Made -> return now.staging.close()
                StagingCell.NotMade -> if (cell.compareAndSet(now, StagingCell.Ended)) return
                StagingCell.Ended -> return
            }
        }
    }

    final override fun chainDone() {
        val now = cell.load()
        if (now is StagingCell.Made) now.staging.settled()
    }

    final override suspend fun flushed(policy: Deadline): Any = pending.load()?.drained(policy) ?: Unit

    /** Never: [valueNow] answers the buffer. */
    final override suspend fun <T> valueWaiting(
        value: T,
        encoder: Encoder<T>,
        policy: Deadline,
    ): Any = NotNow // bound not used: nothing waits

    final override fun sendDone(bytes: PlatformBuffer) = staging().giveBack(bytes)

    /** [bytes] are handed to the link: a transport counts them for its observer. */
    protected open fun counted(bytes: ReadBuffer) = counted(bytes.remaining().toLong())

    /** [count] bytes are handed to the link, once each however the write went: a transport counts them for its observer. */
    protected open fun counted(count: Long) {}

    /** All of [bytes] went: its position is behind the last one, whether or not the route moved it. */
    private fun gone(bytes: ReadBuffer) {
        if (bytes.hasRemaining()) bytes.position(bytes.limit())
    }

    private fun settled(answer: Any): Any =
        when (answer) {
            is Throwable -> failures.failure(answer)
            else -> answer
        }
}
