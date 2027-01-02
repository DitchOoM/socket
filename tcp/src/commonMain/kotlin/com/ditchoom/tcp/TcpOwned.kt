@file:OptIn(ExperimentalSansIoApi::class, ExperimentalAtomicApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.io.ChunkedReads
import com.ditchoom.io.LinkLoss
import com.ditchoom.io.within
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.CloseAsker
import com.ditchoom.sansio.CloseWaits
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.Unfinished
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Counted
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Owned
import com.ditchoom.transport.Placed
import com.ditchoom.transport.ScopeEnded
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.askedClose
import com.ditchoom.transport.handedOver
import com.ditchoom.transport.isDrain
import com.ditchoom.transport.shutdownReportOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

/**
 * What a TCP connection (and a TLS one: its counts are plaintext) left at its end. Only a connection
 * that ended with something missing has one; a connection that ended gracefully, in time, leaves none.
 *
 * ```kotlin given="report: ShutdownReport, sendAgain: (ByteCount) -> Unit"
 * if (report is ShutdownReport.Incomplete) for (u in report.unfinished) if (u is TcpUnfinished) sendAgain(u.notSent)
 * ```
 */
@Value
class TcpUnfinished internal constructor(
    override val at: Where.Link,
    override val why: UnfinishedWhy,
    /** Bytes written that never left our library: safe to send again. */
    val notSent: ByteCount,
    /**
     * Bytes handed to the system that the peer has not acknowledged: counted where the system shows it (Linux native: the
     * kernel's send queue; Apple: what Network.framework still holds), [Counted.NotVisible] on JVM, Android and Node. Never a guess.
     */
    val sentNoAck: Counted,
) : Unfinished {
    override fun describe(out: FactWriter) {
        out.put("notSent", notSent)
        when (sentNoAck) {
            is Counted.Known -> out.put("sentNoAck", sentNoAck.bytes)
            Counted.NotVisible -> out.put("sentNoAck", Shown("NotVisible"))
        }
    }
}

/** What a connection owes at one moment. */
private class Owing(
    val notSent: Long,
    val delivery: ArrivalAtClose,
)

/**
 * A TCP connection as its owner holds it. Every end may come twice or at once (a handler may close it while the owner
 * ends it): the first graceful end issues the close, the immediate end resets, and each answers from
 * what the connection owed when it began.
 *
 * May it say Confirmed? Only when the engine's [ArrivalAtClose] is `All` (the kernel's or Network.framework's acknowledgement counter,
 * read after the goodbye showed nothing unacknowledged); `Unseen` (JVM, Android, Node, or a counter that can no longer be read) is
 * HandedOver of one.
 */
internal class OwnedTcp(
    val connection: TcpConnection,
    private val reads: TcpReads?,
    private val clock: Clock,
    override val at: Where.Link,
    override val onThrow: OnThrow,
    private val onDrain: suspend TcpConnection.() -> Unit,
) : Owned,
    TcpOwnership {
    private val held = AtomicReference<Held?>(null)

    /** What the connection owed when a read or a send found the peer's or the network's cut after our ask: once the link is over, what was queued is dropped. */
    private val owingAtCut = AtomicReference<Owing?>(null)

    init {
        (reads as? ChunkedReads)?.onCutAfterClose { owingAtCut.compareAndSet(null, owing()).let { } }
    }

    private val over = CompletableDeferred<End>()
    private val closeIssued = AtomicBoolean(false)
    private val threwTold = AtomicBoolean(false)

    private class Held(
        val owner: ConnectionScope,
        val place: Placed,
    )

    fun placedOn(
        owner: ConnectionScope,
        place: Placed,
    ) {
        held.store(Held(owner, place))
        // A link that was over before its place came leaves it now; the owner's table tells a place that left once, so an end beside this one adds nothing.
        if (over.isCompleted) leaveOnce(over.getCompleted())
    }

    /** The link is over (its final close ran): it leaves its owner, and an end that waits for it goes on. */
    fun ended(end: End) {
        over.complete(end)
        leaveOnce(end)
    }

    private fun leaveOnce(end: End) {
        held.load()?.let { it.owner.leave(it.place, leftWhenOver(end)) }
    }

    /** What the link's own end leaves for its owner: a peer that reset it, or a break, is a peer gone (what [gracefully] says too); our own ends are as before. */
    private fun leftWhenOver(end: End): ShutdownReport =
        when (end) {
            End.PeerFinished, End.WeFinished, is End.WeClosed -> leftAtOurEnd(end)
            is End.PeerClosed, is End.PeerReset, is End.Lost, is End.Truncated, is End.Overrun ->
                unfinishedBy(
                    UnfinishedWhy.PeerGone(end),
                    owing(),
                )
            else -> cutAtClose(end)
        }

    /**
     * The goodbye ended the link ([end] is ours or the peer's finish). The link's end is ours from our ask on, so a reset or a loss that a
     * read or a send found after it is not in [end]: it is asked of the reads, and a peer that was gone is reported as gone, also when
     * nothing of ours was left to send.
     */
    private fun leftAtOurEnd(end: End): ShutdownReport =
        when (val cut = (connection.scopedReads as? ChunkedReads)?.cutAfterClose() ?: LinkLoss.NotSeen) {
            is LinkLoss.Seen -> unfinishedBy(UnfinishedWhy.PeerGone(cut.end), owingAtCut.load() ?: owing())
            LinkLoss.NotSeen -> cutAtClose(end)
        }

    /** What the background part of a graceful close cut, for a system that can lose the end of an answered write there. */
    private fun cutAtClose(end: End): ShutdownReport =
        when (val left = leftAtClose()) {
            AtClose.Nothing -> gracefulEnd(end, connection.scopedSends.owedBytes(), connection.engine.arrivalAtClose())
            is AtClose.Cut -> shutdownReportOf(TcpUnfinished(at, left.why, 0L.bytes, counted(connection.engine.arrivalAtClose())))
        }

    /** What the engine's close left undelivered, for an engine that can tell; else nothing is known to be missing. */
    private fun leftAtClose(): AtClose =
        when (val leaves = connection.engine.given.leaves) {
            EnginePart.No -> AtClose.Nothing
            is EnginePart.By -> leaves.part.leftAtClose()
        }

    private fun owing(): Owing = Owing(connection.scopedSends.owedBytes(), connection.engine.arrivalAtClose())

    private fun counted(delivery: ArrivalAtClose): Counted =
        when (delivery) {
            ArrivalAtClose.All -> Counted.Known(0L.bytes)
            is ArrivalAtClose.Missing -> delivery.bytes
            ArrivalAtClose.Unseen -> Counted.NotVisible
        }

    /**
     * The goodbye finished ([end] is ours or the peer's finish): what the engine knows of the last bytes is the report. Bytes known missing
     * are left, and the type has no word for "closed while unacknowledged", so the honest nearest is named: the peer's finish before it
     * acknowledged them is `PeerGone`, our own end with them still in the system is the goodbye's limit.
     */
    private fun gracefulEnd(
        end: End,
        notSent: Long,
        delivery: ArrivalAtClose,
    ): ShutdownReport =
        when {
            notSent > 0L || delivery is ArrivalAtClose.Missing ->
                shutdownReportOf(
                    TcpUnfinished(
                        at,
                        if (end ==
                            End.PeerFinished
                        ) {
                            UnfinishedWhy.PeerGone(end)
                        } else {
                            UnfinishedWhy.LimitReached
                        },
                        notSent.bytes,
                        counted(delivery),
                    ),
                )
            delivery === ArrivalAtClose.Unseen -> handedOver()
            else -> ShutdownReport.Clean.Confirmed
        }

    override suspend fun endGracefully(
        by: ScopeEnd,
        within: Duration,
    ): ShutdownReport {
        if (by.isDrain()) runDrain()
        return gracefully(CloseAsker.Owner(by))
    }

    override suspend fun endImmediately(
        by: ScopeEnd,
        why: UnfinishedWhy,
    ): ShutdownReport = immediately(CloseAsker.Owner(by), why)

    /**
     * Our own "please move": runs once, right before a drain's graceful end. What it throws is told to the observer
     * ([com.ditchoom.transport.ScopeDrainThrew]) and changes nothing else: the goodbye comes next whatever [onThrow] says.
     */
    private suspend fun runDrain() {
        try {
            connection.onDrain()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            held.load()?.owner?.drainThrew(at, t)
        }
    }

    /** Asks for the graceful close once and returns: it finishes in the background, as [TcpConnection.close] does, and the connection leaves its owner when it is over. */
    suspend fun askClose(by: CloseAsker) {
        if (!over.isCompleted && closeIssued.compareAndSet(expectedValue = false, newValue = true)) {
            val owed = connection.scopedSends.owedBytes()
            reads?.askedClose(if (owed > 0L) CloseWaits.OwedWrites else CloseWaits.Nothing, by)
            connection.engine.close()
            if (reads == null) over.complete(End.WeClosed(EndCode.None))
        }
    }

    /** What the connection owed when an [aborting] cut it: set once, and the wait of a close that is cut by it ends with it. */
    private val owingAtAbort = AtomicReference<Owing?>(null)

    /**
     * [TcpConnection.abort] was called: a close that waits ends now, and reports that it was cut, with what the connection owed at that
     * moment. Never suspends; any thread; once the link is over, or after the first call, it does nothing.
     */
    fun aborting() {
        if (over.isCompleted) return
        if (owingAtAbort.compareAndSet(null, owing())) over.complete(End.WeReset(EndCode.None))
    }

    /**
     * Said goodbye and closed: what is written leaves first, in the background; answers when the link is over. Gives way to a cancel, which
     * leaves the goodbye to finish in the background. A connection whose reads are not ours (a test's fake, an outsider's) has no end to
     * watch: its engine's own close is the end, so that runs apart from the caller, where an [aborting] can still end the wait.
     */
    private suspend fun gracefully(by: CloseAsker): ShutdownReport {
        if (reads == null) {
            val apart = CoroutineScope(currentCoroutineContext().minusKey(Job) + SupervisorJob())
            apart.launch(start = CoroutineStart.UNDISPATCHED) { askClose(by) }
        } else {
            askClose(by)
        }
        val end = over.await()
        owingAtAbort.load()?.let { return unfinishedBy(UnfinishedWhy.Immediate, it) }
        return when (end) {
            End.PeerFinished, End.WeFinished, is End.WeClosed -> leftAtOurEnd(end)
            else -> unfinishedBy(UnfinishedWhy.PeerGone(end), owing())
        }
    }

    /** Resets the connection now: what is unsent is dropped, no close_notify, no FIN. */
    private fun immediately(
        by: CloseAsker,
        why: UnfinishedWhy,
    ): ShutdownReport {
        // A close that waits on this connection ends with it, and reports that it was cut.
        if (why === UnfinishedWhy.Immediate) aborting()
        val before = owing()
        reads?.askedClose(CloseWaits.Immediate, by)
        connection.engine.abort()
        if (reads == null) over.complete(End.WeReset(EndCode.None))
        return unfinishedBy(why, before)
    }

    /**
     * The connection was cut, or the peer or the network ended it, for [why]. What is missing is what this side still owed and what the
     * engine knows of the system's part. A peer that is gone is always reported, also when nothing was missing (it then says so: nothing
     * unsent, and the acknowledgement count known as zero, or not visible); a cut that lost nothing is `Clean.Confirmed`, or `Clean.HandedOver` where the
     * engine cannot see what arrived.
     */
    private fun unfinishedBy(
        why: UnfinishedWhy,
        owing: Owing,
    ): ShutdownReport {
        val sentNoAck = counted(owing.delivery)
        val missing = owing.notSent > 0L || owing.delivery is ArrivalAtClose.Missing
        return when {
            missing || why is UnfinishedWhy.PeerGone -> shutdownReportOf(TcpUnfinished(at, why, owing.notSent.bytes, sentNoAck))
            // Nobody can see whether the last bytes arrived, and the end was not the peer's answer to our goodbye.
            owing.delivery === ArrivalAtClose.Unseen -> handedOver()
            else -> ShutdownReport.Clean.Confirmed
        }
    }

    /** The code of the app's that runs for this connection threw: end it as [onThrow] says. A second throw does nothing. */
    override fun handlerThrew(cause: Throwable) {
        if (!threwTold.compareAndSet(expectedValue = false, newValue = true)) return
        reads?.threw(cause)
        when (onThrow) {
            OnThrow.Cut -> {
                connection.abort()
                if (reads == null) over.complete(End.WeReset(EndCode.None))
            }
            OnThrow.Finish ->
                inBackground {
                    withContext(NonCancellable) { gracefully(CloseAsker.App) }
                }
        }
    }

    /** One connection ending alone, [how]: its own report; it leaves its owner. */
    suspend fun closeAlone(how: Shutdown): ShutdownReport {
        val end =
            when (how) {
                Shutdown.Immediate -> immediately(CloseAsker.App, UnfinishedWhy.Immediate)
                is Shutdown.Graceful ->
                    if (how.within == Duration.INFINITE) {
                        gracefully(CloseAsker.App)
                    } else {
                        clock.within(
                            how.within,
                            { withContext(NonCancellable) { immediately(CloseAsker.App, UnfinishedWhy.LimitReached) } },
                        ) {
                            gracefully(CloseAsker.App)
                        }
                    }
            }
        held.load()?.let { it.owner.leave(it.place, end) }
        return end
    }

    override fun toString(): String = "OwnedTcp($at)"
}

/**
 * Takes this connection onto [owner]: it ends with the owner, and leaves it when it ends by itself. Answers null when the owner
 * began to end meanwhile: the connection was closed (nothing waits for it) and the open answers `ScopeEnded`.
 */
internal suspend fun TcpConnection.takenOnto(
    owner: ConnectionScope,
    at: Where.Link,
    onThrow: OnThrow,
    onDrain: suspend TcpConnection.() -> Unit = NoDrain,
): OwnedTcp? {
    val reads = scopedReads as? TcpReads
    val owned = OwnedTcp(this, reads, reads?.clock ?: TransportConfig.Default.clocks.monotonic, at, onThrow, onDrain)
    val place = owner.admit(owned)
    if (place == null) {
        owner.refuse(owned)
        return null
    }
    owned.placedOn(owner, place)
    closedBy(owned)
    reads?.heldBy(owned)
    reads?.onEnded { owned.ended(it) }
    return owned
}

/** An `onDrain` that says nothing: the connection's goodbye alone. */
internal val NoDrain: suspend TcpConnection.() -> Unit = {}

/** What a connection's facts are named by: the name it was dialled or accepted under, else one made now. */
internal fun TcpConnection.linkName(): Where.Link = (scopedReads as? TcpReads)?.observedAt ?: LinkNames.next("tcp")

/**
 * Takes [connection], which just connected, onto this owner (see [takenOnto]): `ScopeEnded` when the owner began to end between
 * the open's first check and now.
 */
internal suspend fun ConnectionScope.holding(
    connection: TcpConnection,
    onThrow: OnThrow,
): Outcome<TcpConnection, ScopeEnded> {
    val owned = connection.takenOnto(this, connection.linkName(), onThrow)
    return if (owned != null) Outcome.ok(connection) else Outcome.failed(refusal() ?: ScopeEnded(ScopeEnd.ShutdownCalled))
}
