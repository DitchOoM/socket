@file:MustUseReturnValues
@file:Suppress("ktlint:standard:backing-property-naming")
@file:OptIn(ExperimentalSansIoApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.transport.datagram

import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.Unfinished
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.after
import com.ditchoom.sansio.group
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Owned
import com.ditchoom.transport.Placed
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.handedOver
import com.ditchoom.transport.shutdownReportOf
import com.ditchoom.transport.unseenCount
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** Datagrams queued for one peer that never left: safe to send again. */
@InternalSocketApi
class PeerNotSent(
    val peer: PeerKey,
    val notSent: Int,
) {
    override fun toString(): String = "PeerNotSent($peer, $notSent)"
}

/**
 * What a datagram link left at its end: datagrams the link queued that the system never took, in [notSent] and per peer in
 * [perPeer]. A datagram the system took has no ack and is never reported (its word is `Sent`). Only a link that ended with
 * something queued, or whose close failed, has one.
 *
 * ```kotlin skip="sending again is the app's own"
 * for (u in report.unfinished) if (u is LinkUnfinished) u.perPeer.forEach { resend(it.peer, it.notSent) }
 * ```
 */
@InternalSocketApi
@Value
class LinkUnfinished(
    override val at: Where.Link,
    override val why: UnfinishedWhy,
    /** Datagrams queued and not sent, over every peer. */
    val notSent: Int,
    /** The same count by the peer each was addressed to; empty when [notSent] is 0. */
    val perPeer: List<PeerNotSent>,
) : Unfinished {
    /** The peers' addresses are not written: each peer is its place in [perPeer]. */
    override fun describe(out: FactWriter) {
        out.put("notSent", notSent)
        perPeer.forEachIndexed { i, peer -> out.group("peer$i", Shown("PeerNotSent")) { put("notSent", peer.notSent) } }
    }
}

/** What one attempt to send what a link has queued did. */
@InternalSocketApi
sealed interface Flush {
    /** Nothing is queued any more. */
    data object Drained : Flush

    /** The system would not take the rest now: try again later. */
    data object Waiting : Flush

    /** The socket refused for good: what is queued will not leave. */
    class Stuck(
        val failure: Failure,
    ) : Flush
}

/**
 * What an owned datagram socket is, to its owner: the queue it keeps (a link's outbox; a channel has none, because its send
 * suspends until the system took the datagram) and the sockets it holds. Ownership is built once, in [OwnedUdp], over this seam: the
 * link and every `UdpSocket` channel form sit on it, so graceful, immediate, the report and the owner's groups are one thing.
 */
@InternalSocketApi
interface UdpBody {
    /** Sends what is queued, as much as the system takes now. */
    fun flushQueued(): Flush

    /** What is queued now, by peer, empty when nothing is. */
    fun queuedNow(): List<PeerNotSent>

    /** Drops what is queued: it will not be sent. */
    fun discardQueued()

    /** Closes every socket and frees the memory; null when it closed, else why not. */
    fun closeSockets(): Failure?

    /** Whether the system has every socket back: a close may leave one to whoever still holds it. */
    val isGone: Boolean get() = true

    /** Returns once [isGone]. */
    suspend fun awaitGone() = Unit
}

/**
 * One datagram socket (a link, or a `UdpSocket` channel) as its owner holds it. Every end may come twice or at once (the app
 * may close it while the owner ends it): the first end that gets in does the work, a later one tells
 * that first end's report again (it adds nothing, and claims nothing the first did not). The owner counts each socket once: through [ConnectionScope.leave]
 * when the socket's own end came before the owner took it, else through the end the owner asked.
 *
 * May it say Confirmed? Only when no datagram ever went to the system through it: UDP has no acknowledgement, so a datagram handed
 * over is never seen arriving and the end says HandedOver of one; a socket that sent nothing says Confirmed. The graceful end sends what is queued and then closes; the immediate end drops the queue and closes, and says how
 * many datagrams per peer it dropped.
 *
 * Mid-end the app's calls on the link are refused (see [enter]), so the queue the end counts is the queue the end drops.
 *
 * A suspending end also waits until the system has the socket back ([UdpBody.awaitGone]), so its port can be bound again, and never
 * longer than its limit: a handler of the app's that does not return holds the socket, and is not waited for beyond that.
 */
@InternalSocketApi
class OwnedUdp(
    private val body: UdpBody,
    override val at: Where.Link,
    override val onThrow: OnThrow,
    private val clock: Clock,
) : Owned {
    private val lane = AtomicReference<Lane>(Lane.Idle)

    /** Whether a datagram was ever handed to the system through this socket: then its end can never say Confirmed, for nobody sees it arrive. */
    private val sentAny = AtomicBoolean(false)
    private val held = AtomicReference<Held?>(null)

    /** Where the socket is in its life, in one word: [Ended] keeps the report of the end that came first. */
    private sealed interface Lane {
        object Idle : Lane

        object Busy : Lane

        /** An end is running: its own, for the one that [takeLane] answers this. */
        object Ending : Lane, Taken

        class Ended(
            val report: ShutdownReport,
        ) : Lane,
            Taken

        companion object {
            /** The usual end of a socket that sent nothing: shared, so that keeping the report of the first end costs it no word. */
            val EndedConfirmed = Ended(ShutdownReport.Clean.Confirmed)
        }
    }

    /** What [takeLane] answers: the lane is the caller's to end ([Lane.Ending]), or another end came first and left its report ([Lane.Ended]). */
    private sealed interface Taken

    private class Held(
        val owner: ConnectionScope,
        val place: Placed,
    )

    fun placedOn(
        owner: ConnectionScope,
        place: Placed,
    ) {
        held.store(Held(owner, place))
        // A socket that ended before its place came leaves it now; the owner's table tells a place that left once, so an end beside this one adds nothing.
        val now = lane.load()
        if (now is Lane.Ended) owner.leave(place, now.report)
    }

    /** A datagram was handed to the system (or the send may have been: anything but a drop that says nothing left). */
    fun sent() {
        sentAny.store(true)
    }

    /** [send] is what a channel's send answered: anything but a drop may have gone to the system. */
    fun afterSend(send: DatagramSend): DatagramSend {
        if (send !is DatagramSend.Dropped) sent()
        return send
    }

    /** Whether it ended: every call of the app's is refused then. */
    val isEnded: Boolean get() = lane.load() is Lane.Ended

    /** The app's call begins: false when the end is under way or done (the call is refused). One thread at a time is the link's contract. */
    fun enter(): Boolean = lane.compareAndSet(Lane.Idle, Lane.Busy)

    /** The app's call that [enter] let in is over. */
    fun exit() {
        lane.compareAndSet(Lane.Busy, Lane.Idle).let { }
    }

    override suspend fun endGracefully(
        by: ScopeEnd,
        within: Duration,
    ): ShutdownReport {
        val limit = limitOf(within)
        val end = gracefully()
        // Bounded here, and not by the owner's cancel: that one's limit may run on a test's virtual time (see [awaitGoneUntil]).
        withContext(NonCancellable) { awaitGoneUntil(limit) }
        return end
    }

    override suspend fun endImmediately(
        by: ScopeEnd,
        why: UnfinishedWhy,
    ): ShutdownReport = immediately(why)

    /**
     * Sends what is queued, then closes. Gives way to a cancel (the owner's limit): the end is left open, so the immediate end that
     * follows counts what is still queued.
     */
    private suspend fun gracefully(): ShutdownReport {
        when (val taken = takeLane()) {
            is Lane.Ended -> return taken.report
            Lane.Ending -> Unit
        }
        var done = false
        if (body.queuedNow().isNotEmpty()) sentAny.store(true)
        try {
            while (true) {
                when (val sent = body.flushQueued()) {
                    Flush.Drained -> break
                    Flush.Waiting -> clock.sleepUntil(clock.now().after(BLOCKED_RETRY))
                    is Flush.Stuck -> {
                        done = true
                        return finish(UnfinishedWhy.CloseFailed(sent.failure))
                    }
                }
            }
            done = true
            return finish(UnfinishedWhy.Immediate)
        } finally {
            if (!done) lane.store(Lane.Idle)
        }
    }

    /** Drops what is queued and closes now. Waits only for a call of the app's that is running. */
    private suspend fun immediately(why: UnfinishedWhy): ShutdownReport =
        when (val taken = takeLane()) {
            is Lane.Ended -> taken.report
            Lane.Ending -> finish(why)
        }

    /**
     * Takes the right to end it, or answers the end that came first: a second end tells that one's report and adds nothing. Another end running at once, or an app call, is waited for (both are short: nothing here blocks).
     */
    private suspend fun takeLane(): Taken {
        while (true) {
            when (val now = lane.load()) {
                is Lane.Ended -> return now
                Lane.Idle -> if (lane.compareAndSet(Lane.Idle, Lane.Ending)) return Lane.Ending
                else -> yield()
            }
        }
    }

    /** Counts what is queued, drops it, closes, leaves the owner. The lane is [Lane.Ending] on entry and [Lane.Ended], holding the report, on exit. */
    private fun finish(why: UnfinishedWhy): ShutdownReport {
        val queued = body.queuedNow()
        body.discardQueued()
        val closeFailed = body.closeSockets()
        val end =
            when {
                queued.isNotEmpty() -> shutdownReportOf(LinkUnfinished(at, why, queued.sumOf { it.notSent }, queued))
                closeFailed != null -> shutdownReportOf(LinkUnfinished(at, UnfinishedWhy.CloseFailed(closeFailed), 0, emptyList()))
                // A datagram that went to the system is never seen arriving: HandedOver. A socket that sent nothing has nothing to be missing.
                sentAny.load() -> handedOver()
                else -> ShutdownReport.Clean.Confirmed
            }
        lane.store(if (end === ShutdownReport.Clean.Confirmed) Lane.EndedConfirmed else Lane.Ended(end))
        held.load()?.let { it.owner.leave(it.place, end) }
        return end
    }

    /** The channel's own `close()`: ends it at once and leaves the owner. Nothing when an end is already running or done. */
    fun closeNow() {
        if (!lane.compareAndSet(Lane.Idle, Lane.Ending)) return
        // Told to the owner; this call has nobody to tell.
        val _ = finish(UnfinishedWhy.Immediate)
    }

    /**
     * One socket ending alone, [how]: its own report; it leaves its owner. Returns once the system has the socket back, or says that it
     * does not have it at the limit ([UnfinishedWhy.LimitReached]).
     */
    suspend fun closeAlone(how: Shutdown): ShutdownReport {
        val limit = clock.limitOf(how)
        val end =
            when (how) {
                Shutdown.Immediate -> immediately(UnfinishedWhy.Immediate)
                is Shutdown.Graceful -> gracefullyWithin(how.within)
            }
        awaitGoneUntil(limit)
        val said = if (end is ShutdownReport.Clean && !body.isGone) heldAtTheLimit(end) else end
        return said
    }

    /** Nothing was left unsent, but somebody still holds the socket: its port may be taken for as long as they do. */
    private fun heldAtTheLimit(ended: ShutdownReport): ShutdownReport =
        shutdownReportOf(LinkUnfinished(at, UnfinishedWhy.LimitReached, 0, emptyList()), ended.unseenCount)

    private fun limitOf(within: Duration) = clock.now().after(within)

    /** Returns once the system has the socket back, or at [limit]. */
    private suspend fun awaitGoneUntil(limit: Nanos) {
        if (!body.isGone) clock.awaitOrUntil(limit) { body.awaitGone() }
    }

    private suspend fun gracefullyWithin(within: Duration): ShutdownReport =
        supervisorScope {
            val deadline = limitOf(within)
            val attempt = async { gracefully() }
            val limit = async { clock.sleepUntil(deadline) }
            val finished =
                select {
                    attempt.onAwait { it }
                    limit.onAwait { null }
                }
            if (finished != null) {
                limit.cancel()
                finished
            } else {
                // The graceful end has unwound before the immediate one starts: two ends never run at once from here.
                attempt.cancel()
                attempt.join()
                withContext(NonCancellable) { immediately(UnfinishedWhy.LimitReached) }
            }
        }

    /**
     * The code of the app's that runs for this socket threw: end it as [onThrow] says. A second end does nothing. The finishing end
     * is uncancellable, so it keeps the graceful limit on the config's clock: a socket that never takes its queue is cut there.
     */
    suspend fun threw() {
        val within = Shutdown.Graceful().within
        val limit = limitOf(within)
        when (onThrow) {
            OnThrow.Cut -> withContext(NonCancellable) { immediately(UnfinishedWhy.Cut) }
            OnThrow.Finish -> withContext(NonCancellable) { gracefullyWithin(within) }
        }
        withContext(NonCancellable) { awaitGoneUntil(limit) }
    }

    override fun toString(): String = "OwnedUdp($at)"

    private companion object {
        /** How long a send the system would not take waits before the end tries again, on the owner's clock. */
        val BLOCKED_RETRY: Duration = 1.milliseconds
    }
}

/** When a close that waits, [how], stops waiting: an immediate one waits as long as a graceful one does by default. */
@InternalSocketApi
fun Clock.limitOf(how: Shutdown): Nanos {
    val within =
        when (how) {
            is Shutdown.Graceful -> how.within
            Shutdown.Immediate -> Shutdown.DEFAULT_WITHIN
        }
    return now().after(within)
}

/**
 * Returns when [gone] does, or at [limit]. Off the caller's dispatcher: the system takes its time in real time, and under `runTest` the system
 * clock's sleep would be virtual, and over at once. On no other dispatcher either: a caller may block every thread there is of the default one
 * in this very wait. So both run on, for a few instructions, where they are resumed: on the thread that let go and on the timer's.
 */
@InternalSocketApi
suspend fun Clock.awaitOrUntil(
    limit: Nanos,
    gone: suspend () -> Unit,
) = withContext(Dispatchers.Unconfined) {
    val isGone = async { gone() }
    val over = async { sleepUntil(limit) }
    select {
        isGone.onAwait { }
        over.onAwait { }
    }
    isGone.cancel()
    over.cancel()
}

/**
 * Takes [owned] onto this owner after it was opened: its place, which it leaves when it ends; null when the owner began to end since
 * the open's first check, and then [owned] was ended at once and nothing waits for it.
 */
@InternalSocketApi
suspend fun ConnectionScope.admitted(owned: OwnedUdp): Boolean {
    val place = admit(owned)
    if (place == null) {
        refuse(owned)
        return false
    }
    owned.placedOn(this, place)
    return true
}
