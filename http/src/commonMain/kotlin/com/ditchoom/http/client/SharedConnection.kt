@file:OptIn(com.ditchoom.io.InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.BegunCall
import com.ditchoom.http.CallEvents
import com.ditchoom.http.ClientConnection
import com.ditchoom.http.ConnectionStanding
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.MessageContent
import com.ditchoom.http.ReceivedHead
import com.ditchoom.io.Begins
import com.ditchoom.io.Deadline
import com.ditchoom.io.startOwed
import com.ditchoom.io.within
import com.ditchoom.outcome.Busy
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.OneShot
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.after
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.coroutines.resume
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/** What came of asking a [SharedConnection] for a place. */
internal sealed interface Taken {
    object Got : Taken

    /** It is asked for a sign of life: [SharedConnection.settled] tells what comes of it. */
    object NotNow : Taken

    /**
     * It was asked for a sign of life, and none came in the time worth waiting. Not retired: it may still answer, and then it takes calls
     * again; a caller dials beside it.
     */
    object Passed : Taken

    /** It takes no call ever again, and the pool dials another. */
    object Gone : Taken
}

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
    private val ages: AgeClock,
    private val scope: CoroutineScope,
) : Carrier {
    private val born = ages.now().raw
    private val word = AtomicLong(0)
    private val idleSince = AtomicLong(born)
    private val reaping = AtomicInt(0)

    /** How many of its calls have their stream, and when, in the server's time, the last one gave it back. */
    private val running = AtomicInt(0)
    private val ranUntil = AtomicLong(0)

    /** Whether it carried a call that is over. */
    private val carried = AtomicInt(0)

    /** Whether a call it carried was answered: from then on it is a connection the server may close for being idle. */
    private val answered = AtomicInt(0)

    /** The idle time a call taken now is told: [Pool.FRESH] on a connection that has answered none. */
    fun idleNanos(): Long = if (answered.load() == 0) Pool.FRESH else ages.now().raw - idleSince.load()

    fun answeredOne() = answered.store(1)

    fun streamBegan() = running.addAndFetch(1).let { }

    fun streamOver() {
        // The time first: who finds none running reads it.
        ranUntil.store(connection.peersTime(clock.now()).raw)
        running.addAndFetch(-1).let { }
    }

    fun hasStreams(): Boolean = running.load() != 0

    fun streamsUntil(): Long = ranUntil.load()

    /** Whether it can take one more call now: one that can take none ever again is retired. */
    private fun fit(): Taken {
        when (val stands = connection.standing) {
            ConnectionStanding.Open -> if (!isTooOld()) return Taken.Got
            is ConnectionStanding.Suspect -> return if (clock.now().raw < stands.worthWaiting.raw) Taken.NotNow else Taken.Passed
            ConnectionStanding.Draining, is ConnectionStanding.Ended -> Unit
        }
        retire()
        return Taken.Gone
    }

    /**
     * Waits while it is suspect and an answer worth waiting for: [Taken.Got] when it takes calls, [Taken.Gone] when it is retired,
     * [Taken.Passed] when it is still suspect and the time is up.
     */
    suspend fun settled(): Taken {
        while (true) {
            when (val stands = connection.standing) {
                is ConnectionStanding.Suspect -> {
                    val left = stands.worthWaiting.raw - clock.now().raw
                    if (left > 0) clock.within(left.nanoseconds, { }) { connection.awaitSign() }
                }
                ConnectionStanding.Open, ConnectionStanding.Draining, is ConnectionStanding.Ended -> Unit
            }
            when (fit()) {
                Taken.Got -> return Taken.Got
                Taken.Gone -> return Taken.Gone
                Taken.Passed -> return Taken.Passed
                Taken.NotNow -> Unit
            }
        }
    }

    /** Takes one more call. */
    fun take(): Taken {
        val fit = fit()
        if (fit !== Taken.Got) return fit
        while (true) {
            val w = word.load()
            if (w and LEAVING != 0L) return Taken.Gone
            // As the reaper would have, had it not slept with the device.
            if (w == 0L && isIdleTooLong()) {
                if (!word.compareAndSet(w, LEAVING)) continue
                sayGoodbye()
                return Taken.Gone
            }
            if (word.compareAndSet(w, w + 1)) return Taken.Got
        }
    }

    private fun isTooOld(): Boolean =
        when (val life = limits.lifetime) {
            Lifetime.Unbounded -> false
            is Lifetime.Bounded -> ages.now().raw - born >= life.lifetime.inWholeNanoseconds
        }

    private fun isIdleTooLong(): Boolean =
        !limits.idleFor.isInfinite() && ages.now().raw - idleSince.load() >= keptIdle().inWholeNanoseconds

    /** How long it is kept with nothing on it: before its first call at least [Pool.FIRST_CALL], for whoever it was dialled for to come. */
    private fun keptIdle(): Duration = if (carried.load() == 0) maxOf(limits.idleFor, Pool.FIRST_CALL) else limits.idleFor

    /** A call it carried is over. */
    fun giveBack() {
        idleSince.store(ages.now().raw)
        carried.store(1)
        while (true) {
            val w = word.load()
            if (w == 1L && limits.idleFor == Duration.ZERO) {
                // None is kept idle: this was its last call, and nobody can take it in between.
                if (!word.compareAndSet(w, LEAVING)) continue
                sayGoodbye()
                return
            }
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
        val limit = clock.wakeAt(clock.now().after(GOODBYE), scope.coroutineContext) { connection.abort() }
        scope.startOwed(begins = Begins.WhileActive, work = { connection.drain() }) { limit.cancel() }
    }

    /**
     * Ends it once it has carried nothing for as long as the pool keeps an idle connection. While it carries a call there is no timer: the
     * last call's end starts it again.
     */
    fun startReaper() {
        if (limits.idleFor.isInfinite() || !reaping.compareAndSet(0, 1)) return
        scope.launch {
            while (true) {
                val due = Nanos(idleSince.load()).after(keptIdle())
                ages.sleepUntil(due)
                if (state.isClosed || word.load() and LEAVING != 0L) break
                if (word.load() == 0L && isIdleTooLong() && word.compareAndSet(0L, LEAVING)) {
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
    fun boundWait(call: SharedCall): OneShot =
        when (val wait = limits.wait) {
            Deadline.UntilClosed -> NoWait
            is Deadline.Within ->
                clock.wakeAt(clock.now().after(wait.duration), scope.coroutineContext) { call.waitedTooLong() }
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
private val NoWait = OneShot { }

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

        /** Its stream came as its time was up: some of the request may have gone out before the reset. */
        object StartedLate : Wait
    }

    private val begun = AtomicReference<Begun>(Begun.NotYet)
    private val wait = AtomicReference<Wait>(Wait.Open)
    private var bound: OneShot = NoWait

    override fun submit(seq: Seq) {
        val content = if (reception.hasContent) this else MessageContent.None
        bound = on.boundWait(this)
        val call = on.connection.begin(reception.head, content, this)
        // The caller may have left while the call was being begun: it is told now.
        if (!begun.compareAndSet(Begun.NotYet, Begun.Is(call))) {
            call.leave()
            return
        }
        // The lane runs beside this thread: it may have opened its stream and asked for the content, and the writer's first piece may have said
        // it was ready, before [begun] was set, and [contentReady] then had nobody to tell. A lane that found nothing waits for that wake and
        // for no other (alone on its connection, for ever), so it is asked once more: it looks at the content again, and finds none at worst.
        if (reception.hasContent) call.contentReady()
    }

    override fun left(
        seq: Seq,
        lease: Long,
    ) = cut(lease)

    override fun cut(lease: Long) {
        val was = begun.exchange(Begun.Left)
        if (was is Begun.Is) was.call.leave()
    }

    override fun letGo(lent: ReadBuffer) = on.connection.letGo(lent)

    override fun serversTime(now: Long): Long = on.connection.peersTime(Nanos(now)).raw

    override fun givesRoom(): Boolean = on.connection.givesRoom()

    override fun needsStream(): Boolean = wait.load() === Wait.Open

    override fun othersRun(): Boolean = on.hasStreams()

    override fun othersRanUntil(): Long = on.streamsUntil()

    override fun noStreamCame() = waitedTooLong()

    override fun contentReady() {
        val now = begun.load()
        if (now is Begun.Is) now.call.contentReady()
    }

    fun waitedTooLong() {
        if (wait.compareAndSet(Wait.Open, Wait.TooLong)) cut(0)
    }

    // ── the lane ─────────────────────────────────────────────────────────────────────────────────────────────────

    override fun started() {
        on.streamBegan()
        if (!wait.compareAndSet(Wait.Open, Wait.Started)) wait.store(Wait.StartedLate)
        unbound()
        reception.started(turn)
    }

    override fun requestMoved() = reception.moved(turn)

    override fun requestLeft() = reception.requestLeft(turn)

    override fun requestStopped(code: EndCode) = reception.requestStopped(turn, code)

    override fun head(response: ReceivedHead) = reception.head(turn, response)

    override fun piece(content: ByteSegments) = reception.piece(turn, content)

    override fun writeTo(out: ContentOutlet) = reception.writeContent(turn, out)

    override fun ended(
        end: End,
        trailers: Fields,
    ) {
        // A connection that only says that the call was given up: it had no stream, so nothing of it was sent.
        if (wait.load() === Wait.TooLong) return notProcessed(BUSY)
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
        over(Reception.O_NOT_PROCESSED, if (gaveUpWaiting()) BUSY else why)
    }

    private fun gaveUpWaiting(): Boolean =
        when (wait.load()) {
            Wait.TooLong, Wait.StartedLate -> true
            Wait.Open, Wait.Started -> false
        }

    private fun hadStream(): Boolean =
        when (wait.load()) {
            Wait.Started, Wait.StartedLate -> true
            Wait.Open, Wait.TooLong -> false
        }

    private fun over(
        outcome: Int,
        end: Failure,
    ) {
        unbound()
        reception.settle(turn, outcome, end)
        val into = reception.begun
        val caller = reception.finish(turn)
        if (hadStream()) on.streamOver()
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
