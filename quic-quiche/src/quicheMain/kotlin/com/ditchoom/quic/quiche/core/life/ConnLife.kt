@file:OptIn(ExperimentalAtomicApi::class, InternalIoApi::class)

package com.ditchoom.quic.quiche.core.life

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeText
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Published
import com.ditchoom.io.loop.SingleOwner
import com.ditchoom.io.utf8Front
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.HandshakeRefusal
import com.ditchoom.quic.quiche.RefusedInHandshake
import com.ditchoom.quic.quiche.core.observe.DriverActions
import com.ditchoom.quic.quiche.core.time.WakeSink
import com.ditchoom.quic.quiche.core.udp.Addressed
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * A connection's life, as any thread may read it:
 *
 *     Running → Flushing → Handed → Lingering → Ended
 *
 * where a step may be skipped: an immediate close goes from [Running] to [Handed], and an end from any open state goes
 * to [Lingering] or [Ended]. Only a [Running] connection accepts stream data: a [Closing] one is past its close point.
 * Callers may use it while it is [Open]; once it is [Over] they have its end. What it still does on the wire is its
 * [Linger]'s.
 */
@SingleOwner(owner = "life/ConnLife.kt")
internal sealed interface Life {
    sealed interface Open : Life

    data object Running : Open

    /** Past its close point; it ends with its end ([endOf]) once its CONNECTION_CLOSE is out, or quiche ends it first. */
    sealed interface Closing : Open

    /** A graceful close delivers what was written before its point, as [waits] says, until [until] at the latest. */
    class Flushing(
        val end: ConnEnd,
        val until: Nanos,
        val waits: DrainUntil,
        /** What its CONNECTION_CLOSE will tell the peer. */
        val says: CloseWords,
    ) : Closing

    /** The CONNECTION_CLOSE is quiche's to send, or quiche is closing on its own; [outcome] is how the close went. */
    class Handed(
        val end: ConnEnd,
        val outcome: CloseOutcome,
    ) : Closing

    sealed interface Over : Life

    /** Callers have [end]; the connection still holds its ids, to send its close or answer late packets with it. */
    class Lingering(
        val end: ConnEnd,
    ) : Over

    /** Nothing is left on the wire: its ids, socket and memory may go. */
    class Ended(
        val end: ConnEnd,
    ) : Over
}

/** Where a graceful close's flush stands at a serve. */
internal enum class Flush { Waiting, Drained, LimitReached }

/**
 * Lifecycle and the connection's end. [end] is the only writer of the end; quiche's own close is read here and nowhere
 * else, so how a connection ended has one decider. Owns the connection's [linger]; [noError] is what a close with
 * NO_ERROR and no choice of its own asks for. Written inside the connection only.
 */
@Published
internal class ConnLife(
    private val q: QuicheConnRef,
    val linger: Linger,
    val noError: CloseChoice,
    private val factory: BufferFactory,
    /** Where each close asked of quiche is recorded. */
    private val actions: DriverActions,
    /** What is known of who the peer is. */
    val proof: ServerProof = ServerProof(ServerCheckedBy.Nobody),
    /** What is said of a server that the handshake refused. */
    private val refused: RefusedInHandshake = RefusedInHandshake.Nobody,
    private val idle: () -> ConnEnd.IdleTimeout,
) {
    private val life = AtomicReference<Life>(Life.Running)

    private val peer = PeersWord(q, factory, proof)

    fun view(): Life = life.load()

    /** A datagram reached quiche: only one can bring the peer's CONNECTION_CLOSE. */
    fun heard() = linger.heard()

    /** [read] hands quiche a datagram that anybody can have written: a CONNECTION_CLOSE it brings proves nothing of who sent it. */
    inline fun hearsAnybody(read: () -> Unit) {
        val closedBefore = q.api.connIsDraining(q.handle)
        read()
        if (!closedBefore && q.api.connIsDraining(q.handle)) peer.byAnybody()
    }

    /**
     * The serve's one reading, before anything else is stepped: closed, or draining with no close of ours to send once
     * the peer's CONNECTION_CLOSE arrived, which quiche is asked only after a datagram reached it.
     */
    fun observe(): LifeStep {
        if (q.api.connIsClosed(q.handle)) return LifeStep.Closed
        return when {
            linger.takeHeard() == Heard.Nothing || linger.sending() -> LifeStep.Open
            q.api.connIsDraining(q.handle) -> LifeStep.Draining
            else -> LifeStep.Open
        }
    }

    /** Whether quiche has closed: it sends nothing more. */
    fun quicheClosed(): Boolean = q.api.connIsClosed(q.handle)

    /** Whether quiche, holding our close, has sent its CONNECTION_CLOSE: it drains and sends nothing more. */
    fun closeSent(): Boolean = q.api.connIsDraining(q.handle)

    /**
     * How quiche's closed connection ended: as the close asked of it said, unless quiche timed out first; else timed
     * out, closed by the peer, by us, or with nothing recorded.
     */
    fun quicheEnd(): ConnEnd {
        if (q.api.connIsTimedOut(q.handle)) return idle()
        when (val now = life.load()) {
            is Life.Closing -> return endOf(now)
            is Life.Running, is Life.Over -> Unit
        }
        when (val said = peer.end()) {
            is PeerEnd.Closed -> return said.end
            is PeerEnd.NotClosed -> Unit
        }
        return endBy(q.api.connLocalError(q.handle) ?: return ConnEnd.NoErrorRecorded)
    }

    /** The end that quiche's own error [local] is: with the reason, where that is the refusal of the server's certificate. */
    private fun endBy(local: QuicError): ConnEnd =
        // quiche closes with NO_VIABLE_PATH when it has no path left to send on, and sends nothing.
        if (local is QuicError.NoViablePath) {
            ConnEnd.NoUsablePath
        } else if (local is QuicError.CryptoError) {
            when (val said = refused.read(q, factory)) {
                HandshakeRefusal.None -> ConnEnd.ByLocal(local)
                is HandshakeRefusal.Of -> ConnEnd.ServerCertificateRefused(said.why)
            }
        } else {
            ConnEnd.ByLocal(local)
        }

    /**
     * [end], or what it was when quiche closed and recorded nothing, [quietNanos] after the peer's last datagram. The peer keeps the shorter of
     * the two idle timeouts too, and answers what comes after it with a stateless reset: silence as long as [ours] or the peer's is the idle
     * timeout, whoever counted it first.
     */
    fun afterQuiet(
        end: ConnEnd,
        quietNanos: Long,
        ours: IdleTimeout,
    ): ConnEnd =
        if (end is ConnEnd.NoErrorRecorded && (ours.passedIn(quietNanos) || q.peersIdleTimeout().passedIn(quietNanos))) idle() else end

    /**
     * How a connection whose quiche refused to write a datagram ended: as quiche recorded, the peer's close or its own
     * error (a TLS alert raised in the handshake it ran while writing), else [otherwise]. Asked once, at the refusal.
     */
    fun refusedEnd(otherwise: ConnEnd): ConnEnd {
        when (val said = peer.end()) {
            is PeerEnd.Closed -> return said.end
            is PeerEnd.NotClosed -> Unit
        }
        return endBy(q.api.connLocalError(q.handle) ?: return otherwise)
    }

    /**
     * The close point, at [now]: the connection ends with [end] once its CONNECTION_CLOSE is out, and [point] is told
     * the end the moment the connection passes it, so nothing after it accepts stream data. A graceful [choice] flushes
     * first; an immediate one asked while flushing cuts the flush short. A connection whose peer closed first ends as
     * quiche says, and sends nothing.
     */
    fun close(
        choice: CloseChoice,
        end: ConnEnd,
        now: Nanos,
        point: (ConnEnd, Written) -> Unit,
    ) {
        when (val at = life.load()) {
            is Life.Running -> {
                if (q.api.connIsClosed(q.handle) || q.api.connIsDraining(q.handle)) {
                    val ending = quicheEnd()
                    life.store(Life.Handed(ending, CloseOutcome.EndedFirst(ending)))
                    linger.draining()
                    return point(ending, Written.Dropped)
                }
                when (choice) {
                    is CloseChoice.Graceful -> {
                        life.store(Life.Flushing(end, now + choice.limitNanos, choice.waits, choice.says))
                        point(end, Written.Delivered)
                    }
                    is CloseChoice.Immediate -> {
                        hand(Life.Handed(end, CloseOutcome.Immediate), choice.says)
                        point(end, Written.Dropped)
                    }
                }
            }
            is Life.Flushing ->
                when (choice) {
                    is CloseChoice.Immediate -> hand(Life.Handed(at.end, CloseOutcome.Immediate), choice.says)
                    is CloseChoice.Graceful -> Unit
                }
            is Life.Handed, is Life.Over -> Unit
        }
    }

    /**
     * quiche refused a datagram: where it holds its own close to send, the connection is past its close point, told to
     * [point], and ends once that close is out, as one it was asked for. Closed or draining, [observe] says how it ends.
     */
    fun quicheCloses(point: (ConnEnd, Written) -> Unit) {
        if (q.api.connIsClosed(q.handle) || q.api.connIsDraining(q.handle)) return
        val error = q.api.connLocalError(q.handle) ?: return
        if (error is QuicError.NoViablePath) return
        val refused = endBy(error)
        val handed =
            when (val at = life.load()) {
                is Life.Running -> Life.Handed(refused, CloseOutcome.NotAsked)
                is Life.Flushing -> Life.Handed(at.end, CloseOutcome.EndedFirst(refused))
                is Life.Handed, is Life.Over -> return
            }
        life.store(handed)
        linger.handedToQuiche()
        point(handed.end, Written.Dropped)
    }

    /**
     * Each serve, after [observe] found quiche open and after its write: a flush that is over at [now] hands quiche the
     * close, which the serve writes next, unless it closed quiche at once with nothing to send. A flush for the peer's
     * acknowledgements is not over while a stream's queue [holdsWritten] bytes quiche has not taken.
     */
    inline fun flushStep(
        now: Nanos,
        holdsWritten: () -> Boolean,
    ): Flushed {
        val flushing =
            when (val at = life.load()) {
                is Life.Flushing -> at
                is Life.Running, is Life.Handed, is Life.Over -> return Flushed.Waiting
            }
        when (flushed(flushing, now, holdsWritten)) {
            Flush.Waiting -> return Flushed.Waiting
            Flush.Drained -> hand(Life.Handed(flushing.end, CloseOutcome.Drained), flushing.says)
            Flush.LimitReached -> hand(Life.Handed(flushing.end, CloseOutcome.LimitReached), flushing.says)
        }
        return if (q.api.connIsClosed(q.handle)) Flushed.Closed else Flushed.Handed
    }

    private inline fun flushed(
        flushing: Life.Flushing,
        now: Nanos,
        holdsWritten: () -> Boolean,
    ): Flush {
        val delivered =
            when (flushing.waits) {
                DrainUntil.Acknowledged -> !q.api.connStreamDataUnacknowledged(q.handle) && !holdsWritten()
                DrainUntil.PeerDone -> false
            }
        return when {
            delivered -> Flush.Drained
            now >= flushing.until -> Flush.LimitReached
            else -> Flush.Waiting
        }
    }

    /** quiche drains with no close of ours: the ids stay until [until]; a flush waiting for the peer drained, else not. */
    fun drains(until: Nanos) {
        linger.silent(until)
        val flushing =
            when (val at = life.load()) {
                is Life.Flushing -> at
                is Life.Running, is Life.Handed, is Life.Over -> return
            }
        val outcome =
            when (flushing.waits) {
                DrainUntil.PeerDone -> CloseOutcome.Drained
                DrainUntil.Acknowledged ->
                    when (val said = peer.end()) {
                        is PeerEnd.Closed -> CloseOutcome.EndedFirst(said.end)
                        is PeerEnd.NotClosed -> CloseOutcome.EndedFirst(ConnEnd.NoErrorRecorded)
                    }
            }
        life.store(Life.Handed(flushing.end, outcome))
    }

    /** Offers the time the close next needs the connection served: a flush's limit, or the linger's end. */
    fun offerWake(sink: WakeSink) {
        when (val at = life.load()) {
            is Life.Flushing -> sink.offer(at.until)
            is Life.Running, is Life.Handed, is Life.Over -> Unit
        }
        linger.offerWake(sink)
    }

    /**
     * Records [end], once, and answers how a close asked of the connection went. A flush the end cuts short hands quiche
     * its CONNECTION_CLOSE, which leaves only if the connection is served again: by a caller inside it, or the loop's
     * next pass; an end on the loop's own paths (a stopped loop, a server past its drain bound, a release) serves it no
     * more, so nothing is sent there.
     */
    fun end(end: ConnEnd): Ending {
        val outcome =
            when (val at = life.load()) {
                is Life.Over -> return Ending.Already
                is Life.Running -> CloseOutcome.NotAsked
                is Life.Handed -> at.outcome
                is Life.Flushing -> CloseOutcome.EndedFirst(end).also { hand(Life.Handed(at.end, it), at.says) }
            }
        life.store(
            when (linger.afterEnd()) {
                AfterEnd.Lingers -> Life.Lingering(end)
                AfterEnd.Released -> Life.Ended(end)
            },
        )
        return Ending.First(outcome)
    }

    /** The linger is over: nothing is left on the wire. */
    fun settle() {
        linger.done()
        when (val now = life.load()) {
            is Life.Lingering -> life.store(Life.Ended(now.end))
            is Life.Running, is Life.Closing, is Life.Ended -> Unit
        }
    }

    private fun hand(
        handed: Life.Handed,
        says: CloseWords,
    ) {
        life.store(handed)
        actions.closeAsked(says.error)
        if (told(says) == QUICHE_OK) linger.handedToQuiche() else linger.draining()
    }

    /** quiche is given the close with its words; it copies the reason, whose memory is this call's. Memory without an address leaves the reason out. */
    private fun told(says: CloseWords): Int {
        val reason = says.reason.utf8Front(CloseWords.MAX_REASON_BYTES)
        if (reason.isEmpty()) return q.api.connClose(q.handle, says.error, 0L, 0)
        val buffer = factory.allocate(Utf8.Lenient.size(reason).bytes)
        try {
            buffer.writeText(reason, Utf8.Lenient)
            return when (val made = NativeBytes.of(buffer)) {
                is Addressed.Native -> q.api.connClose(q.handle, says.error, made.bytes.address, buffer.position())
                is Addressed.NotAddressable -> q.api.connClose(q.handle, says.error, 0L, 0)
            }
        } finally {
            buffer.freeNativeMemory()
        }
    }

    /** The error a close this connection still has to hand quiche will carry: NO_ERROR when none is asked. */
    fun closesWith(): QuicError =
        when (val at = life.load()) {
            is Life.Flushing -> at.says.error
            is Life.Running, is Life.Handed, is Life.Over -> QuicError.NoError
        }
}

private const val QUICHE_OK = 0
