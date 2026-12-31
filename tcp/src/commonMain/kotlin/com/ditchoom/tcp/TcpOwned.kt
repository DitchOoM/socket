@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class, ExperimentalAtomicApi::class, InternalIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.within
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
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
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Owned
import com.ditchoom.transport.OwnedEnd
import com.ditchoom.transport.Placed
import com.ditchoom.transport.ScopeEnded
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.askedClose
import com.ditchoom.transport.isDrain
import com.ditchoom.transport.shutdownReportOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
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
    val sentNoAck: Counted,
)

/**
 * A TCP connection as its owner holds it. Every end may come twice or at once (a handler may close it while the owner
 * ends it): the first graceful end issues the close, the immediate end resets, and each answers from
 * what the connection owed when it began.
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
    }

    /** The link is over (its final close ran): it leaves its owner, and an end that waits for it goes on. */
    fun ended(end: End) {
        over.complete(end)
        held.load()?.let { it.owner.leave(it.place, cutAtClose()) }
    }

    /** What the background part of a graceful close cut, for a system that can lose the end of an answered write there. */
    private fun cutAtClose(): OwnedEnd =
        when (val left = if (connection is LeavesAtClose) connection.leftAtClose() else AtClose.Nothing) {
            AtClose.Nothing -> OwnedEnd.Clean
            is AtClose.Cut -> OwnedEnd.of(TcpUnfinished(at, left.why, 0L.bytes, Counted.NotVisible))
        }

    private fun owing(): Owing {
        val acks = connection as? KernelAcks
        val unacked = acks?.unackedBytes() ?: -1L
        return Owing(
            connection.scopedSends.owedBytes(),
            if (unacked >= 0L) Counted.Known(unacked.bytes) else Counted.NotVisible,
        )
    }

    override suspend fun endGracefully(
        by: ScopeEnd,
        within: Duration,
    ): OwnedEnd {
        if (by.isDrain()) runDrain()
        return gracefully(CloseAsker.Owner(by))
    }

    override suspend fun endImmediately(
        by: ScopeEnd,
        why: UnfinishedWhy,
    ): OwnedEnd = immediately(CloseAsker.Owner(by), why)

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
            connection.close()
            if (reads == null) over.complete(End.WeClosed(EndCode.None))
        }
    }

    /** Said goodbye and closed: what is written leaves first, in the background; answers when the link is over. Gives way to a cancel. */
    private suspend fun gracefully(by: CloseAsker): OwnedEnd {
        askClose(by)
        val end = over.await()
        return when (end) {
            End.PeerFinished, End.WeFinished, is End.WeClosed -> cutAtClose()
            else -> unfinishedBy(UnfinishedWhy.PeerGone(end), owing())
        }
    }

    /** Resets the connection now: what is unsent is dropped, no close_notify, no FIN. */
    private fun immediately(
        by: CloseAsker,
        why: UnfinishedWhy,
    ): OwnedEnd {
        val before = owing()
        reads?.askedClose(CloseWaits.Immediate, by)
        connection.abort()
        if (reads == null) over.complete(End.WeReset(EndCode.None))
        return unfinishedBy(why, before)
    }

    private fun unfinishedBy(
        why: UnfinishedWhy,
        owing: Owing,
    ): OwnedEnd {
        val acked = owing.sentNoAck
        val missing = owing.notSent > 0L || (acked is Counted.Known && acked.bytes.inWholeBytes > 0L)
        return when {
            missing -> OwnedEnd.of(TcpUnfinished(at, why, owing.notSent.bytes, acked))
            // Nobody can see whether the last bytes arrived, and the end was not the peer's answer to our goodbye.
            acked is Counted.NotVisible -> OwnedEnd.unseen()
            else -> OwnedEnd.Clean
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
                    clock.within(how.within, { withContext(NonCancellable) { immediately(CloseAsker.App, UnfinishedWhy.LimitReached) } }) {
                        gracefully(CloseAsker.App)
                    }
            }
        held.load()?.let { it.owner.leave(it.place, end) }
        return shutdownReportOf(end.unfinished, end.unseen)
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
): Outcome<TcpConnection, Failure> {
    val owned = connection.takenOnto(this, connection.linkName(), onThrow)
    return if (owned != null) Outcome.ok(connection) else Outcome.failed(refusal() ?: ScopeEnded(ScopeEnd.ShutdownCalled))
}

/**
 * Ends this connection on its own, [how], and answers its report: [ShutdownReport.Clean], or what it left undelivered as a
 * [TcpUnfinished]. [Shutdown.Graceful] says what was written, says goodbye (under TLS: close_notify first) and closes, within its
 * limit; what is left at the limit ends as with [Shutdown.Immediate], a reset. The connection leaves its owner. Safe to call twice.
 * `close()` is the same as `close(Shutdown.Graceful())` without waiting for the end.
 *
 * A program that ends right after a close must use this one and wait for its answer: a `close()`, or a connect block that returned,
 * goes on in the background, and what is still in the process when it exits is lost.
 */
suspend fun TcpConnection.close(how: Shutdown): ShutdownReport {
    val owned = (scopedReads as? TcpReads)?.ownership as? OwnedTcp
    if (owned != null) return owned.closeAlone(how)
    // A connection no owner holds (a test's fake): the plain close or reset, and nothing to report.
    when (how) {
        Shutdown.Immediate -> abort()
        is Shutdown.Graceful -> close()
    }
    return ShutdownReport.Clean
}
