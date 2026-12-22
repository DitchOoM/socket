@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.BegunCall
import com.ditchoom.http.CallEvents
import com.ditchoom.http.ClientConnection
import com.ditchoom.http.ConnectionStanding
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.MessageContent
import com.ditchoom.http.ReceivedHead
import com.ditchoom.io.Deadline
import com.ditchoom.outcome.Busy
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.after
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.coroutines.resume
import kotlin.time.Duration.Companion.seconds

/**
 * One connection of an origin that carries its calls together (HTTP/2, HTTP/3), as the pool counts it. One word holds how many calls it
 * carries and whether it is [LEAVING] (no new call; its goodbye is said when the last one ends), moved only by compare-and-set, so the
 * goodbye is said exactly once.
 */
internal class SharedConnection(
    val connection: ClientConnection,
    private val state: PoolState,
    private val limits: PoolLimits,
    private val clock: Clock,
    private val scope: CoroutineScope,
) : Carrier {
    private val born = clock.now().raw
    private val word = AtomicLong(0)
    private val idleSince = AtomicLong(born)
    private val reaping = AtomicInt(0)

    /** Whether a call it carried was answered: from then on it is a connection the server may close for being idle. */
    private val answered = AtomicInt(0)

    /** The idle time a call taken now is told: [Pool.FRESH] on a connection that has answered none. */
    fun idleNanos(): Long = if (answered.load() == 0) Pool.FRESH else clock.now().raw - idleSince.load()

    fun answeredOne() = answered.store(1)

    /** Takes one more call: false once it is leaving, draining or over, and the pool then dials another. */
    fun take(): Boolean {
        if (connection.standing !== ConnectionStanding.Open || isTooOld()) {
            retire()
            return false
        }
        while (true) {
            val w = word.load()
            if (w and LEAVING != 0L) return false
            if (word.compareAndSet(w, w + 1)) return true
        }
    }

    private fun isTooOld(): Boolean =
        when (val life = limits.lifetime) {
            Lifetime.Unbounded -> false
            is Lifetime.Bounded -> clock.now().raw - born >= life.lifetime.inWholeNanoseconds
        }

    /** A call it carried is over. */
    fun giveBack() {
        idleSince.store(clock.now().raw)
        while (true) {
            val w = word.load()
            if (!word.compareAndSet(w, w - 1)) continue
            if (w - 1 == LEAVING) sayGoodbye()
            if (w - 1 == 0L) startReaper()
            return
        }
    }

    /** Takes no more calls: its goodbye is said now, or when the last call it carries ends. */
    fun retire() {
        while (true) {
            val w = word.load()
            if (w and LEAVING != 0L) return
            if (word.compareAndSet(w, w or LEAVING)) {
                if (w == 0L) sayGoodbye()
                return
            }
        }
    }

    /** As [retire], for a connection that never carried a call. */
    fun retireUnused() {
        if (answered.load() == 0 && word.compareAndSet(0L, LEAVING)) sayGoodbye()
    }

    // A peer that does not answer the goodbye of a connection with nothing on it does not keep the socket.
    private fun sayGoodbye() {
        scope.launch {
            val limit =
                launch {
                    clock.sleepUntil(clock.now().after(GOODBYE))
                    connection.abort()
                }
            connection.drain()
            limit.cancel()
        }
    }

    /**
     * Ends it once it has carried nothing for as long as the pool keeps an idle connection. While it carries a call there is no timer: the
     * last call's end starts it again.
     */
    fun startReaper() {
        if (limits.idleFor.isInfinite() || !reaping.compareAndSet(0, 1)) return
        scope.launch {
            while (true) {
                val due = Nanos(idleSince.load()).after(limits.idleFor)
                clock.sleepUntil(due)
                if (state.isClosed || word.load() and LEAVING != 0L) break
                val idleLongEnough = clock.now().raw - idleSince.load() >= limits.idleFor.inWholeNanoseconds
                if (word.load() == 0L && idleLongEnough && word.compareAndSet(0L, LEAVING)) {
                    sayGoodbye()
                    break
                }
                if (word.load() != 0L) break
            }
            state.pause(Pool.BEFORE_REAPER_RESTS)
            reaping.store(0)
            // The last call ended since it looked, and found this running.
            if (word.load() == 0L && !state.isClosed) startReaper()
        }
    }

    override fun place(
        reception: Reception,
        turn: Turn,
        lease: Long,
    ): Boolean {
        reception.placed(SharedCall(this, reception, turn), Seq(0))
        return true
    }

    override fun unplaced(lease: Long) = giveBack()

    /** Ends a call that waits for a stream longer than the pool allows. */
    fun boundWait(call: SharedCall): Job =
        when (val wait = limits.wait) {
            Deadline.UntilClosed -> NoWait
            is Deadline.Within ->
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    clock.sleepUntil(clock.now().after(wait.duration))
                    call.waitedTooLong()
                }
        }

    fun refuseLate() = state.refuseLate()

    fun wasCut(
        reception: Reception,
        end: End,
    ) {
        if (reception.owes) state.wasCut(reception.owedRequest(), end)
    }

    override fun toString(): String = "SharedConnection($connection)"

    private companion object {
        const val LEAVING = 1L shl 62
        val GOODBYE = 5.seconds
    }
}

/** Nothing bounds the call's wait for a stream. */
private val NoWait: Job = Job().also { it.complete() }

/** One attempt on a [SharedConnection]: what its connection's lane says goes to the [reception] it was made for, under its [turn]. */
internal class SharedCall(
    private val on: SharedConnection,
    private val reception: Reception,
    private val turn: Turn,
) : Placement,
    CallEvents,
    MessageContent {
    private sealed interface Begun {
        object NotYet : Begun

        class Is(
            val call: BegunCall,
        ) : Begun

        object Left : Begun
    }

    private sealed interface Wait {
        object Open : Wait

        object Started : Wait

        object TooLong : Wait
    }

    private val begun = AtomicReference<Begun>(Begun.NotYet)
    private val wait = AtomicReference<Wait>(Wait.Open)
    private var bound: Job = NoWait

    override fun submit(seq: Seq) {
        val content = if (reception.hasContent) this else MessageContent.None
        bound = on.boundWait(this)
        val call = on.connection.begin(reception.head, content, this)
        // The caller may have left while the call was being begun: it is told now.
        if (!begun.compareAndSet(Begun.NotYet, Begun.Is(call))) call.leave()
    }

    override fun left(
        seq: Seq,
        lease: Long,
    ) = cut(lease)

    override fun cut(lease: Long) {
        val was = begun.exchange(Begun.Left)
        if (was is Begun.Is) was.call.leave()
    }

    override fun contentReady() {
        val now = begun.load()
        if (now is Begun.Is) now.call.contentReady()
    }

    fun waitedTooLong() {
        if (wait.compareAndSet(Wait.Open, Wait.TooLong)) cut(0)
    }

    // ── the lane ─────────────────────────────────────────────────────────────────────────────────────────────────

    override fun started() {
        wait.compareAndSet(Wait.Open, Wait.Started).let { }
        unbound()
    }

    override fun head(response: ReceivedHead) = reception.head(turn, response)

    override fun piece(content: ByteSegments) = reception.piece(turn, content)

    override fun writeTo(out: ContentOutlet) = reception.writeContent(turn, out)

    override fun ended(
        end: End,
        trailers: Fields,
    ) {
        val complete = end == End.PeerFinished && reception.status != 0
        if (complete) on.answeredOne()
        if (!complete) {
            reception.cutByEnd(turn, headSent = true, contentSent = reception.contentTaken)
            on.wasCut(reception, end)
        }
        reception.trailers(turn, trailers)
        over(if (complete) Reception.O_ANSWERED else Reception.O_ENDED, end)
    }

    override fun notProcessed(why: Failure) {
        reception.cutByEnd(turn, headSent = false, contentSent = 0)
        on.wasCut(reception, End.WeFinished)
        over(Reception.O_NOT_PROCESSED, if (wait.load() === Wait.TooLong) BUSY else why)
    }

    private fun over(
        outcome: Int,
        end: Failure,
    ) {
        unbound()
        reception.settle(turn, outcome, end)
        val into = reception.begun
        val caller = reception.finish(turn)
        // The connection first, the caller last: its next call finds this stream free.
        on.giveBack()
        caller.resume(Unit)
        if (end is End) reception.endDelivery(into, end)
    }

    // Cancelling a job that bounds nothing would still make the exception it is cancelled with.
    private fun unbound() {
        if (bound !== NoWait) bound.cancel()
    }

    override fun toString(): String = "SharedCall($turn on $on)"

    private companion object {
        val BUSY = Busy(HttpBusy.Streams)
    }
}
