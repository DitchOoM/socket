@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class, InternalOutcomeApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DEFAULT_MAX_FRAME_BYTES
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.io.chunk.CopiesInto
import com.ditchoom.io.chunk.HandsOver
import com.ditchoom.io.chunk.HeldChunk
import com.ditchoom.io.chunk.HeldFrames
import com.ditchoom.io.chunk.LeaseTable
import com.ditchoom.io.chunk.Leases
import com.ditchoom.io.chunk.NoLookToWaitFor
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.chunk.ReadTurn
import com.ditchoom.io.chunk.Staging
import com.ditchoom.io.chunk.UnusedBytes
import com.ditchoom.io.decode.LoopFrameAsk
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FrameKind
import com.ditchoom.outcome.InternalOutcomeApi
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.NotDecoded
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.sansio.Clock
import kotlinx.coroutines.CompletableDeferred
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/**
 * The [ScopedReads] of a link that answers one buffer after another: what a read left is kept here, and joined by copy.
 * Every byte source with a [ChunkReads] runs through this one turn, lease and frame logic: a socket, a file, an in-memory
 * stream. [source] answers [End.PeerFinished] when the bytes are over, and any other [Failure] ends the reads the same way.
 *
 * What a source throws is its own: a transport maps its exceptions to a [Failure] by overriding [failureOf] (a file's
 * source never throws), and counts what it carries by overriding [counted]. A [Throwable] no one maps is a bug and is
 * thrown on.
 *
 * Every override here is final: an open override of a suspend member spills `this` into its continuation, which measured
 * +16 B a round trip on the JVM against the same code in a final class.
 */
@InternalIoApi
open class ChunkedReads(
    private val source: ChunkReads,
    private val leases: LeaseTable = Leases,
    /** The most bytes held for a block that uses none of them. */
    var mostUnused: ByteCount = DEFAULT_MAX_FRAME_BYTES,
    /** The clock a bounded wait is measured on: the connection's, so a simulation's time moves it. No default: a link that forgot to pass it on measured its waits on real time beside a virtual one. */
    @property:InternalIoApi val clock: Clock,
    /** Where the bytes this link stages, joins and keeps live: the transport's injected factory (`TransportConfig.bufferFactory`). */
    private val memory: BufferFactory = BufferPool.io,
) : ScopedReads(),
    ThrownFailures {
    final override val keepsIn: BufferFactory get() = memory
    private val stripe = leases.stripe()

    // Everything below belongs to whoever has the turn.
    private val staging = Staging(memory)
    private val held = HeldChunk(source, staging)
    private val turn = ReadTurn(held)

    // A block that keeps what it was lent takes the link's own buffer when the link lets it go, and a copy otherwise.
    private lateinit var copiesMade: CopiesInto

    private fun copies(): CopiesInto {
        if (!::copiesMade.isInitialized) copiesMade = CopiesInto(memory)
        return copiesMade
    }

    private val keeper =
        object : HandsOver {
            override fun handOverTo(kept: MutableList<ByteSegments>): Boolean {
                kept += held.handOver() ?: return false
                return true
            }

            override fun keep(bytes: ReadBuffer): ByteSegments = held.handOver() ?: copies().keep(bytes)
        }
    private val frames = HeldFrames()
    private val unused = UnusedBytes()

    @Volatile
    private var ending: Ending = Ending.None

    /** What [thrown], which the source threw or answered as a value, ended the link with; null for a bug, which is thrown on. */
    protected open fun failureOf(thrown: Throwable): TransferFailed? = null

    /** [bytes] came from the source: a transport counts them for its observer. Called inside the read, after its own resumption. */
    open fun counted(bytes: ReadBuffer) {}

    /** How the end of the reads is told: nothing, here. A transport's observer hears it. */
    protected open fun closed(end: End) {}

    /** Made by the first receive on a source that [ChunkReads.placesFrames]; nothing is made for any other link. */
    private var frameAsk: LoopFrameAsk? = null

    private var decodedByReader = 0L

    /** How many frames of this link's receives were decoded where the bytes arrived, the transport's own thread, in the pass that read them. */
    val framesDecodedAtArrival: Long get() = frameAsk?.decodedHere ?: 0L

    /** How many frames of this link's receives were decoded by the reader, after it resumed. */
    val framesDecodedByReader: Long get() = decodedByReader

    /** How many decodes on the transport's thread took longer than their class said ([DecodePolicy.overran][com.ditchoom.io.decode.DecodePolicy.overran]). */
    val arrivalDecodesOverran: Long get() = frameAsk?.overruns ?: 0L

    /** How many decoders this link stopped placing on the transport's thread, after a run of overruns. */
    val decodersDemoted: Long get() = frameAsk?.demotions ?: 0L

    /** How many demoted decoders a good probe gave back to the transport's thread (a demotion expires). */
    val decodersRestored: Long get() = frameAsk?.restored ?: 0L

    /** How many frames of a demoted decoder were placed on the transport's thread again as probes. */
    val decodeReprobes: Long get() = frameAsk?.reprobes ?: 0L

    /** The lease of the read whose block runs; stale otherwise. */
    private var open = Lent(0)

    final override val lent: Lent get() = open

    final override val decoded: Any? get() = frames.value

    /** How the link's reads ended: once they did, every later read answers the same. */
    private sealed interface Ending {
        data object None : Ending

        sealed interface Over : Ending {
            val end: End
        }

        /** The link gives no more bytes; those held are still read. */
        class OfLink(
            override val end: End,
        ) : Over

        /** The link's bytes cannot be read on: where the next message starts is not known, or nobody uses them. None is lent again. */
        class OfBytes(
            override val end: End,
        ) : Over
    }

    final override fun linkOwesTurn(): Boolean = source.owesTurn()

    final override suspend fun passTurn() = source.giveTurn()

    final override fun takeNow(atLeast: Int): Any =
        when (turn.start()) {
            ReadTurn.Start.Took -> within { look(atLeast) }
            ReadTurn.Start.Closed -> ourEnd()
            // A look has the turn: the wait that follows is for its end, and then the read starts again.
            ReadTurn.Start.Marked -> NotNow
        }

    /** The bound of the wait that is under way, and when it began; [inWait] is whether one is. */
    private var inWait = false
    private var bound = Duration.INFINITE
    private var waitBegan = 0L

    /** One tail call: what the source answers is [landed] by the read, which has a continuation already. */
    final override suspend fun takeWaiting(
        policy: Deadline,
        atLeast: Int,
    ): Any {
        val gate = turn.gate
        // Both are tail calls: a wait on the link allocates no continuation of its own.
        if (gate !== NoLookToWaitFor) return lookEnded(gate)
        held.waitsForMore()
        return source.next(timeLeft(policy))
    }

    /** The read started during a half-close's look: it waits for the look's end, a bounded wait that no deadline cuts. */
    private suspend fun lookEnded(gate: CompletableDeferred<Unit>): Any {
        gate.await()
        return LookEnded
    }

    /** The look that had the turn when a read started has ended. */
    private object LookEnded

    /** The turn after the look that the read waited for: its, or why not. */
    private inline fun afterLook(look: () -> Any): Any {
        turn.marked()
        return when (turn.start()) {
            ReadTurn.Start.Took -> within { look() }
            ReadTurn.Start.Closed -> ourEnd()
            ReadTurn.Start.Marked -> NotNow
        }
    }

    private fun timeLeft(policy: Deadline): Duration {
        if (!inWait) {
            inWait = true
            bound = policy.toDuration()
            waitBegan = if (bound.isInfinite()) 0L else clock.now().raw
        }
        return if (bound.isInfinite()) bound else leftOf(bound, waitBegan)
    }

    final override fun landed(
        answer: Any,
        atLeast: Int,
    ): Any {
        if (answer === LookEnded) return afterLook { look(atLeast) }
        val got =
            within {
                val arrived = arrived(answer)
                if (arrived === this) look(atLeast) else arrived
            }
        if (got !== NotNow) inWait = false
        return got
    }

    final override fun waitThrew(thrown: Throwable): Any {
        if (turn.gate !== NoLookToWaitFor) {
            // Cancelled while it waited for a look: it never had the turn.
            turn.unmark()
            throw thrown
        }
        try {
            if (thrown is CancellationException) {
                keepLate()
                throw thrown
            }
            if (thrown !is Exception) throw thrown
            return failureOf(thrown) ?: throw thrown
        } catch (again: Throwable) {
            inWait = false
            turn.finish()
            throw again
        }
    }

    final override fun blockThrew() = unused.threw()

    final override fun readDone() {
        leases.end(open.lease)
        unused.over(held.remaining)
        held.dropIfRead()
        turn.finish()
    }

    final override fun <D> frameNow(
        decoder: D,
        maxFrameBytes: ByteCount,
    ): Any where D : Decoder<*>, D : FrameDetector =
        when (turn.start()) {
            ReadTurn.Start.Took -> within { lookForFrame(decoder, maxFrameBytes) }
            ReadTurn.Start.Closed -> ourEnd()
            ReadTurn.Start.Marked -> NotNow
        }

    final override suspend fun <D> frameWaiting(
        decoder: D,
        maxFrameBytes: ByteCount,
        policy: Deadline,
    ): Any where D : Decoder<*>, D : FrameDetector {
        while (turn.gate !== NoLookToWaitFor) {
            // A look had the turn when the receive started: wait for its end, then start again.
            val gate = turn.gate
            try {
                gate.await()
            } catch (cancelled: CancellationException) {
                turn.unmark()
                throw cancelled
            }
            val got = afterLook { lookForFrame(decoder, maxFrameBytes) }
            // Not now with the turn: the wait below. Marked again: another wait for a look.
            if (got !== NotNow) return got
        }
        val ask = askFor(decoder, maxFrameBytes)
        return waiting(policy, ask) { lookForFrame(decoder, maxFrameBytes) }
    }

    /** The ask a wait for [decoder]'s next frame offers its source, armed; null for a source with no thread to decode on. */
    private fun <D> askFor(
        decoder: D,
        maxFrameBytes: ByteCount,
    ): LoopFrameAsk? where D : Decoder<*>, D : FrameDetector {
        if (!source.placesFrames) return null
        val ask = frameAsk ?: LoopFrameAsk(clock = clock).also { frameAsk = it }
        ask.arm(decoder, decoder, maxFrameBytes.toIntClamped())
        return ask
    }

    final override fun frameDone() {
        leases.end(open.lease)
        leaveFrame()
        turn.finish()
    }

    final override fun close() {
        turn.close()
        staging.close()
        closed(
            when (val seen = ending) {
                is Ending.Over -> seen.end
                Ending.None -> LinkFailures.weClosed
            },
        )
    }

    /**
     * Our side asked to close the link: its reads end as ours from now, one place deciding it. A cut the peer makes after the ask, while
     * a read waits or a goodbye is said, is not told as the end; an end the reads saw before it stays what it was (the first cause wins).
     * The close itself follows ([close]).
     */
    @InternalIoApi
    fun closing() = turn.close()

    /**
     * The reader left for good: what the reads hold of the link goes back, now or when the block that has it ends. The link is not closed
     * by it: a later read still says how the link ended. A link that is used again is [close]d after this, then [renew]ed.
     */
    @InternalIoApi
    fun leave() {
        turn.leave()
        staging.close()
    }

    /** [end] as the link's end: ours once our side asked to close, the peer's or the link's before. */
    private fun asEnd(end: End): End =
        if (end !is End.ByUs && turn.ourSide == OurSide.Closed) {
            // The link's end is ours from our ask, and a peer's cut after it is told nowhere else: kept, so a close that waits can say the peer was gone.
            if (end !== End.PeerFinished) peerCutAfterOurAsk(end)
            ourEnd()
        } else {
            end
        }

    @Volatile
    private var cutAfterAsk: LinkLoss = LinkLoss.NotSeen

    /** The first [end] of the peer's, or of the network, found after our side asked to close (a reset, a loss), which the link's own end does not say: it is ours. Two finds at once keep one of them. */
    private fun peerCutAfterOurAsk(end: End) {
        if (cutAfterAsk === LinkLoss.NotSeen) {
            cutAfterAsk = LinkLoss.Seen(end)
            cutWatch(end)
        }
    }

    @Volatile
    private var cutWatch: (End) -> Unit = {}

    /** From now [watch] is told, once, at the moment a read or a send finds the peer's or the network's cut after our side asked to close: what the link still owes is then counted. Set before the link is handed out. */
    fun onCutAfterClose(watch: (End) -> Unit) {
        cutWatch = watch
    }

    /** What the peer or the network did to the link after our side asked to close it, as far as a read or a send found it: [LinkLoss.NotSeen] when neither did. Any thread. */
    fun cutAfterClose(): LinkLoss = cutAfterAsk

    /** What a link that our side closed answers: that we closed it, or why a transport had to. */
    protected open fun ourEnd(): End = LinkFailures.weClosed

    final override fun afterOurClose(): TransferFailed = ourEnd()

    /** What a send that threw [thrown] came to: a link its reads already saw lost is closed for that, not by us. */
    final override fun failure(thrown: Throwable): TransferFailed {
        val told = failureOf(thrown) ?: throw thrown
        val failure = if (told is End) asEnd(told) else told
        if (failure is End && failure !is End.ByUs && ourSide == OurSide.Open) sendsFoundTheEnd(failure)
        val seen = ending
        return if (failure === LinkFailures.weClosed &&
            ourSide == OurSide.Open &&
            seen is Ending.OfLink &&
            seen.end !== End.PeerFinished
        ) {
            seen.end
        } else {
            failure
        }
    }

    /**
     * Whether the reads saw the peer reset the link before our side closed it: that end, which no FIN can follow.
     * The peer's graceful end is not a loss (our direction is still ours to end), and neither is a close of ours.
     */
    fun lossSeen(): LinkLoss {
        val seen = ending
        return if (ourSide == OurSide.Open && seen is Ending.OfLink && seen.end is End.PeerReset) {
            LinkLoss.Seen(seen.end)
        } else {
            LinkLoss.NotSeen
        }
    }

    /** A send found that the link ended with [end] while our side was open, which the reads may not have seen yet. Kept where [endSeen] is asked of the link. */
    protected open fun sendsFoundTheEnd(end: End) = Unit

    /** The first of [sendsFoundTheEnd], where it is kept. */
    protected open val endFoundBySends: LinkLoss get() = LinkLoss.NotSeen

    /**
     * How the link ended, as far as its reads, its sends and our own side know: the first cause, so a loss seen before our close stays what it
     * was. The peer's graceful end is not one: it ends the peer's direction only, and ours is still open.
     */
    fun endSeen(): LinkLoss {
        val seen = ending
        val sends = endFoundBySends
        return when {
            seen is Ending.OfLink && seen.end !== End.PeerFinished -> LinkLoss.Seen(seen.end)
            sends is LinkLoss.Seen -> sends
            ourSide == OurSide.Closed -> LinkLoss.Seen(ourEnd())
            else -> LinkLoss.NotSeen
        }
    }

    /**
     * One look at the link, with no wait, for a half-close on a transport whose own shutdown cannot say that the link was reset (the
     * JDK swallows ENOTCONN there): what arrives is held for the next read, a loss is noted for [lossSeen], and nothing is lent. A read
     * in progress (it will see the loss itself), a link that closed, and a source with nothing there now are left as they are.
     */
    fun lookForLoss(): LinkLoss {
        if (turn.startLook()) {
            try {
                more(source.look())
            } finally {
                turn.finish()
            }
        }
        return lossSeen()
    }

    /**
     * A receiver takes the place of the reads: [take] puts it in and is given what they hold ([ReadsGiven]), while no read runs. Instead,
     * [inRead] when a read has the link, its block included, and [over] when the reads came to an end that no receiver can go on after: our own
     * close, or bytes of which nobody knows where the next message begins. An end of the link is for [take]: what is held comes before it.
     */
    @InternalIoApi
    fun <R> handOver(
        inRead: () -> R,
        over: (End) -> R,
        take: (ReadsGiven) -> R,
    ): R {
        if (!turn.startLook()) return if (ourSide == OurSide.Closed) over(ourEnd()) else inRead()
        try {
            val now = ending
            return if (now is Ending.OfBytes) over(now.end) else take(ReadsGiven(held))
        } finally {
            turn.finish()
        }
    }

    /** Which side closed the link, as the reads saw it. */
    protected val ourSide: OurSide get() = turn.ourSide

    private fun look(atLeast: Int): Any {
        while (true) {
            when (val now = ending) {
                is Ending.Over -> return lookAtTheLast(atLeast, now.end)
                Ending.None -> Unit
            }
            if (held.remaining >= maxOf(atLeast, unused.needed)) {
                unused.lend(held.remaining)
                return lend()
            }
            if (unused.needed.bytes > mostUnused) return unreadable(End.Overrun(Limit.HeldBytes, mostUnused.inWholeBytes))
            if (source.owesTurn()) return NotNow
            val got = more()
            if (got !== this) return got
        }
    }

    /** No more bytes come, for [end]: those held are lent while a block uses some, and once more when it does not. */
    private fun lookAtTheLast(
        atLeast: Int,
        end: End,
    ): Any {
        if (end is End.ByUs || held.remaining < maxOf(atLeast, 1) || !unused.lastRunIsLeft) return end
        unused.lendLast(held.remaining)
        return lend()
    }

    private fun lend(): Any {
        open = Lent(leases.lend(held.bytes, stripe, keeper))
        return this
    }

    private fun <D> lookForFrame(
        decoder: D,
        maxFrameBytes: ByteCount,
    ): Any where D : Decoder<*>, D : FrameDetector {
        while (true) {
            when (frames.find(held.bytes, decoder, maxFrameBytes)) {
                HeldFrames.Next.Whole -> return decode(decoder)
                HeldFrames.Next.TooLong -> return unreadable(End.Overrun(Limit.MessageBytes, maxFrameBytes.inWholeBytes))
                HeldFrames.Next.Endless -> return unreadable(LinkFailures.endless)
                HeldFrames.Next.Partial -> Unit
            }
            when (val now = ending) {
                is Ending.Over -> return truncated(now.end)
                Ending.None -> Unit
            }
            if (source.owesTurn()) return NotNow
            val got = more()
            if (got !== this) return got
        }
    }

    /** Decodes the frame found: this, or why the decoder would not have it, with the frame skipped. */
    private fun decode(decoder: Decoder<*>): Any {
        frames.enter(held.bytes)
        lend()
        val ask = frameAsk
        val placed = if (ask != null && ask.frameBytes == frames.size) ask.answer else LoopFrameAsk.Answer.None
        try {
            when (placed) {
                // The thread that read these bytes decoded the frame in its own pass: the value is taken, not decoded again.
                LoopFrameAsk.Answer.Decoded -> frames.adopt(ask!!.takeValue())
                LoopFrameAsk.Answer.Rejected -> throw ask!!.takeFailure().asTheAppThrewIt()
                LoopFrameAsk.Answer.None -> {
                    decodedByReader++
                    frames.decode(held.bytes, decoder, open.lease)
                }
            }
            return this
        } catch (thrown: Throwable) {
            leases.end(open.lease)
            leaveFrame()
            // The decoder saw only the peer's bytes, so what it threw is about them, unless it used another read's.
            if (thrown !is Exception || thrown is CancellationException || thrown is LentAfterScope) throw thrown
            return NotDecoded(thrown)
        }
    }

    private fun leaveFrame() {
        frames.leave(held.bytes)
        held.dropIfRead()
        unused.used()
    }

    /** The end of a receive: the peer may have finished inside a frame. */
    private fun truncated(end: End): End =
        if (end === End.PeerFinished && held.remaining > 0) {
            End.Truncated(FrameKind.None, frames.size.toLong(), held.remaining.toLong())
        } else {
            end
        }

    /** What the link has now, [got]: this once there is something new (bytes, or its end in [ending]), else why not, or [NotNow]. */
    private fun more(got: Any = source.now()): Any =
        when (got) {
            is ReadBuffer ->
                this.also {
                    counted(got)
                    held.add(got)
                }
            is Throwable -> ended(failureOf(got) ?: throw got)
            else -> got
        }

    /** The link answered [failure]: this, with the [ending] noted, when it is an end. */
    private fun ended(failure: TransferFailed): Any {
        if (failure !is End) return failure
        val end = asEnd(failure)
        ending = if (end === End.PeerFinished) Finished else Ending.OfLink(end)
        return this
    }

    /** The link's bytes cannot be read on: they go back, and every later read answers [end]. */
    private fun unreadable(end: End): End {
        held.drop()
        ending = Ending.OfBytes(end)
        return end
    }

    /** Runs [look] with the turn: it is kept while bytes are lent or the read must wait, and given back otherwise. */
    private inline fun within(look: () -> Any): Any {
        val got =
            try {
                look()
            } catch (thrown: Throwable) {
                turn.finish()
                throw thrown
            }
        if (got is Failure) turn.finish()
        return got
    }

    private suspend inline fun waiting(
        policy: Deadline,
        ask: LoopFrameAsk? = null,
        look: () -> Any,
    ): Any {
        val deadline = policy.toDuration()
        val began = if (deadline.isInfinite()) 0L else clock.now().raw
        return within {
            var got: Any = NotNow
            try {
                while (got === NotNow) {
                    held.waitsForMore()
                    val left = if (deadline.isInfinite()) deadline else leftOf(deadline, began)
                    // Only a wait with nothing held can be decoded for: the frame the thread reads is then the first one held.
                    if (ask != null) source.placing(if (held.remaining == 0) ask else null)
                    got =
                        try {
                            arrived(source.next(left))
                        } catch (e: CancellationException) {
                            keepLate()
                            throw e
                        } catch (e: Exception) {
                            ended(failureOf(e) ?: throw e)
                        }
                    if (got === this) got = look()
                }
            } finally {
                if (ask != null) {
                    source.placing(null)
                    ask.disarm()
                }
            }
            got
        }
    }

    /**
     * What is left of [bound], which began at [began], now. In whole nanoseconds, not `Duration` arithmetic: neither `maxOf`
     * (generic: boxes both durations until C2 compiles it) nor `Duration.minus` / `isNegative` held at 0 B once the wait
     * is a tail call in a read's continuation (+16 B a bounded read under C2, JMH `ReadDeadlineMeasure`).
     */
    private fun leftOf(
        bound: Duration,
        began: Long,
    ): Duration {
        val left = bound.inWholeNanoseconds - (clock.now().raw - began)
        return if (left <= 0L) Duration.ZERO else left.nanoseconds
    }

    /** What [ChunkReads.next] answered: this once its bytes are held, or the end it came to. */
    private fun arrived(read: Any): Any =
        when (read) {
            NotNow -> this
            is ReadBuffer ->
                this.also {
                    counted(read)
                    held.add(read)
                }
            is Failure -> ended(transferFailed(read))
            else -> error("a chunk read answers a buffer or a failure, not $read")
        }

    /**
     * Open again, for another direction over the same source: what a stream that is used again calls once it was [close]d and nothing it lent
     * is out. A read that still has the turn, its last look at the source included, is not over: then nothing changes, the answer is
     * [Renewal.InUse], and these reads and their source are that read's for good. Otherwise no read begins until [source] has renewed what is
     * under them, for which it gets the [AtRest] that asks for. Their [memory] must be a pool or be backed by one, which a close leaves as it is.
     */
    inline fun renew(source: (AtRest) -> Unit): Renewal {
        if (!rests()) return Renewal.InUse
        source(AtRest.Now)
        renewed()
        return Renewal.Renewed
    }

    @PublishedApi
    internal fun rests(): Boolean = turn.rests()

    @PublishedApi
    internal fun renewed() {
        ending = Ending.None
        inWait = false
        unused.used()
        allAgain()
        turn.renew()
    }

    /** The wait was cancelled just as its bytes came: they are the next read's. */
    private fun keepLate() {
        val late = source.late()
        if (late.hasRemaining()) held.add(late)
    }

    private companion object {
        /** How most links end, noted without an object for each. */
        val Finished = Ending.OfLink(End.PeerFinished)
    }
}

/** Whether what was read is ready for another reader, or a read of the last one still has it: then its owner makes a new one. */
@InternalIoApi
enum class Renewal { Renewed, InUse }

/** No read has the turn, nor gets it: what [ChunkedReads.renew] gives whoever renews the source below, which nobody else can. */
@InternalIoApi
class AtRest private constructor() {
    @PublishedApi
    internal companion object {
        @PublishedApi
        internal val Now = AtRest()
    }
}
