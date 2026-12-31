@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.h3.ResetWhy
import com.ditchoom.http.h3.StreamResetByUs
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.ScopedSends
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicSendSeam
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.sansio.Disclosure
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.Where
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * One stream of a session as the session tracks it while either direction is open: [abandon] is how the session's end
 * reaches it, and each direction says when it is left. Once both are, the session forgets it.
 */
internal class LiveStream(
    val session: WebTransportSessionCore,
    private val raw: RawStream,
) {
    private val open =
        AtomicInt(
            when (raw) {
                is RawStream.Both -> SEND or RECEIVE
                is RawStream.ReceiveOnly -> RECEIVE
                is RawStream.SendOnly -> SEND
            },
        )

    /** [side] ([SEND], [RECEIVE] or both) is over; the last side to leave takes the stream out of its session. Answers whether any of it was open. */
    fun left(side: Int): Boolean {
        while (true) {
            val now = open.load()
            if (now and side == 0) return false
            val next = now and side.inv()
            if (open.compareAndSet(now, next)) {
                if (now and side and SEND != 0) sendOver()
                if (next and (SEND or RECEIVE) == 0) session.streams.forget(this)
                if (now and side and RECEIVE != 0) session.streams.receiveLeft()
                return true
            }
        }
    }

    /** Whether a stop now reaches the peer: the receiving direction is open and the peer did not reset it. */
    fun asksPeerToStop(): Boolean = open.load() and (RECEIVE or RESET_MET) == RECEIVE

    /** Whether the peer's reset of the receiving direction, still open, is met now for the first time. */
    fun resetMet(): Boolean {
        while (true) {
            val now = open.load()
            if (now and RECEIVE == 0 || now and RESET_MET != 0) return false
            if (open.compareAndSet(now, now or RESET_MET)) return true
        }
    }

    /** The memory the sending direction's writes keep for reuse: none kept, kept by its sends, or over and kept no more. */
    private sealed interface SendMemory {
        data object None : SendMemory

        class Kept(
            val by: ScopedSends,
        ) : SendMemory

        data object Over : SendMemory
    }

    private val sendMemory = AtomicReference<SendMemory>(SendMemory.None)

    /** [sends] write on the sending direction: they are closed when it is over, however it ends; at once when it is over already. */
    internal fun sendsBy(sends: ScopedSends) {
        if (!sendMemory.compareAndSet(SendMemory.None, SendMemory.Kept(sends))) sends.close()
    }

    /** The sending direction is over: finished, reset, refused by the peer, left by its handler, or ended with its session. */
    private fun sendOver() {
        when (val was = sendMemory.exchange(SendMemory.Over)) {
            is SendMemory.Kept -> was.by.close()
            SendMemory.None, SendMemory.Over -> Unit
        }
    }

    /**
     * The sending direction was asked to end, by its finish or by a reset that waits for what was written, and will: a session that ends in order
     * lets that arrive first ([EndsUnderWay]). Told once, before the direction is [left].
     */
    fun endBegins() {
        while (true) {
            val now = open.load()
            if (now and SEND == 0 || now and ENDING != 0) return
            if (open.compareAndSet(now, now or ENDING)) return session.streams.ending.add(this)
        }
    }

    /** The finish [endBegins] told of was refused, and the direction goes on. */
    fun endRefused() {
        while (true) {
            val now = open.load()
            if (now and ENDING == 0) return
            if (open.compareAndSet(now, now and ENDING.inv())) return session.streams.ending.remove(listOf(this))
        }
    }

    /** The peer has everything of the sending direction, its end included: the session's end has nothing to reset there. */
    fun arrived() {
        while (true) {
            val now = open.load()
            if (open.compareAndSet(now, now or ARRIVED)) break
        }
        left(SEND).let { }
    }

    /** Whether [arrived] was told: then the direction was finished, whoever left it. */
    fun hasArrived(): Boolean = open.load() and ARRIVED != 0

    /**
     * The sending direction ends with its session at the end of a graceful limit, before the peer had all of it: it is reset with the HTTP/3
     * [code], also when it was finished, so that what the peer has does not look whole.
     */
    fun cutUndelivered(code: Long) {
        left(SEND).let { }
        val quic = QuicAppErrorCode(code)
        when (raw) {
            is RawStream.Both -> raw.send.reset(quic)
            is RawStream.SendOnly -> raw.send.reset(quic)
            is RawStream.ReceiveOnly -> return
        }
        tell { StreamResetByUs(it, quic, ResetWhy.SessionGone) }
    }

    /** Whether [side] ([SEND] or [RECEIVE]) is still open. */
    fun isOpen(side: Int): Boolean = open.load() and side != 0

    /** Resets the sending direction and stops the receiving one with the HTTP/3 [code]. */
    fun abandon(code: Long) {
        val quic = QuicAppErrorCode(code)
        when (raw) {
            is RawStream.Both -> {
                raw.send.reset(quic)
                raw.receive.stop(quic)
            }
            is RawStream.ReceiveOnly -> raw.receive.stop(quic)
            is RawStream.SendOnly -> raw.send.reset(quic)
        }
    }

    /**
     * The block that had the stream threw: each direction still open is reset or stopped with the HTTP/3 [code]. One that this side
     * left already keeps its end, as [sessionEnded] says.
     */
    internal fun cut(code: Long) {
        cutSend(code)
        stopUnread(code)
    }

    /**
     * The block that had the stream was cancelled: what it did not finish is reset with the HTTP/3 [code] as QUIC does it for a stream of its own
     * ([QuicSendSeam.resetUnfinished]: a finish under way stays, and what was written arrives first), and what it did not read is stopped.
     */
    internal fun abandonUnfinished(code: Long) {
        if (isOpen(SEND)) {
            val quic = QuicAppErrorCode(code)
            when (raw) {
                is RawStream.Both -> raw.send.seam.resetUnfinished(quic)
                is RawStream.SendOnly -> raw.send.seam.resetUnfinished(quic)
                is RawStream.ReceiveOnly -> Unit
            }
            left(SEND)
        }
        stopUnread(code)
    }

    /** The sending direction, when it is still open, is reset with the HTTP/3 [code]: what was to be written on it did not all leave. */
    internal fun cutSend(code: Long) {
        // Who takes the direction decides its end: a finish that finds it taken is not told that it went ([SessionSendStream]).
        if (!left(SEND)) return
        val quic = QuicAppErrorCode(code)
        when (raw) {
            is RawStream.Both -> raw.send.reset(quic)
            is RawStream.SendOnly -> raw.send.reset(quic)
            is RawStream.ReceiveOnly -> Unit
        }
    }

    /**
     * The session ended (draft-17 §6): each direction still open is reset or stopped with the HTTP/3 [code]. A direction this
     * side already left is not touched: a sending direction whose FIN was taken has nothing left to abort, and a RESET_STREAM
     * on it would make the peer drop bytes and the FIN it already received. What QUIC took with a finish is delivered.
     */
    fun sessionEnded(code: Long) {
        val quic = QuicAppErrorCode(code)
        val send = left(SEND)
        // A read out now is woken to look once at what QUIC holds for the stream and answers it; only a stream found empty is stopped
        // (a stop drops what QUIC holds). A stream nobody is reading keeps what QUIC holds: the next read takes it, and stops the
        // stream once it holds no more (or the stream's owner leaves).
        val readOut = isOpen(RECEIVE) && reading.load() != 0
        when (raw) {
            is RawStream.Both -> {
                if (send) raw.send.reset(quic)
                if (readOut) raw.receive.seam.stopAfterLooking(quic)
            }
            is RawStream.ReceiveOnly -> if (readOut) raw.receive.seam.stopAfterLooking(quic)
            is RawStream.SendOnly -> if (send) raw.send.reset(quic)
        }
    }

    /**
     * Nobody reads this stream any more (the app is done with the session, or with the stream): what it still holds is stopped with [code] and given
     * back. Answers whether it was: false for a stream whose receiving direction was already left.
     */
    fun stopUnread(code: Long): Boolean {
        if (!isOpen(RECEIVE)) return false
        val quic = QuicAppErrorCode(code)
        when (raw) {
            is RawStream.Both -> raw.receive.seam.stop(quic)
            is RawStream.ReceiveOnly -> raw.receive.seam.stop(quic)
            is RawStream.SendOnly -> return false
        }
        left(RECEIVE)
        return true
    }

    /** The stream's id: the one both its directions share. */
    val id: QuicStreamId get() = raw.id

    /** Tells what [make] builds about this stream, as its connection's observer's disclosure decides; with no observer nothing is built. */
    internal inline fun tell(crossinline make: Disclosure.(Where.Stream) -> Fact) = session.tell { make(Where.Stream(it.link, id.id)) }

    // 1 while a read of the receiving direction is out. A read sets it before it looks at the session's state, and the end sets
    // the state before it looks at this, so a read the end missed saw the end.
    private val reading = AtomicInt(0)

    /** A read is about to wait on the receiving direction. */
    fun readBegan() = reading.store(1)

    /** The read that began has come back. */
    fun readEnded() = reading.store(0)

    companion object {
        const val SEND = 1
        const val RECEIVE = 2

        // Beside the open directions: a read met the peer's reset, with bytes kept from before it.
        private const val RESET_MET = 4

        // Beside them too: the sending direction's end is on its way, and it came whole to the peer.
        private const val ENDING = 8
        private const val ARRIVED = 16
    }
}
