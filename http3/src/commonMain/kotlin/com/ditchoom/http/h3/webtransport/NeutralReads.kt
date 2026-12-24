@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.Deadline
import com.ditchoom.io.InPlaceReads
import com.ditchoom.io.InternalIoApi
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.LossKind
import com.ditchoom.quic.ReadAtLeast
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.asEnd
import com.ditchoom.webtransport.WebTransportAppErrorCode
import com.ditchoom.webtransport.end
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration
import com.ditchoom.http.h3.webtransport.WebTransportReceiveStream as RichReceive

/**
 * The scoped reads of a neutral WebTransport stream: a read is lent the buffer QUIC's stream holds, and gives it back when its block
 * ends, so the neutral stream copies nothing, as a core stream does ([InPlaceReads]). What the block leaves unread stays in the
 * stream for the next read. Only at the end of a stream that holds fewer bytes than a read asked for are they copied out.
 *
 * The rich stream answers in WebTransport's own results; this maps them to the library's ends. The first end a direction comes to
 * stays: a stop of ours after the peer finished does not change what later reads answer.
 */
internal class NeutralReads(
    private val rich: RichReceive,
) : InPlaceReads<Any>() {
    private val direction = AtomicReference<Direction>(Direction.Open)

    /** How many bytes the read in flight asked for: an end that answers a read that asked for more than one may have bytes still held. */
    private var asking = 1

    // The policy of the wait last asked: a stream's reads wait as long as each other's, so a bounded wait makes its policy once.
    private var waited: Duration = Duration.INFINITE
    private var policy: Deadline = Deadline.UntilClosed

    override val clock: Clock get() = rich.live.session.table.link.clock

    override val mostBytes: ByteCount get() = ReadAtLeast.MAX_BYTES

    // One tail call, no frame of its own: the answer is mapped by [settle].
    override suspend fun ask(
        atLeast: Int,
        wait: Duration,
    ): Any {
        when (val now = direction.load()) {
            is Direction.Over -> return now.end
            Direction.Open -> Unit
        }
        asking = atLeast
        if (wait != waited) {
            waited = wait
            policy = policyOf(wait)
        }
        return rich.readNextKeeping(policy, ReadAtLeast.of(atLeast.bytes))
    }

    override fun settle(asked: Any): Any =
        when (asked) {
            is ReadBuffer -> asked
            // The direction was over before the read asked.
            is End -> asked
            WebTransportRead.End.PeerFinished -> ended(End.PeerFinished)
            is WebTransportRead.End.PeerReset -> ended(End.PeerReset(asked.code.end))
            is WebTransportRead.End.SessionEnded -> ended(asked.end.toEnd())
            WebTransportRead.DeadlinePassed -> DEADLINE_PASSED
            is WebTransportRead.Broken -> ended(asked.failure.asEnd())
            // A stream's read answers bytes or why there are none: nothing else is its answer.
            else -> ended(End.Lost(LossKind.Other))
        }

    override fun giveBack(
        bytes: ReadBuffer,
        need: Int,
    ) = rich.readKept(bytes)

    // The reads' end is told to the app; the bytes the stream still holds go with the stream when its block returns.
    override fun unreadable() = Unit

    /**
     * Our side stopped the direction with [code]: whether this call made the end, so the stream is to be stopped. An end the
     * reads already came to stays.
     */
    fun stopped(code: WebTransportAppErrorCode): Boolean {
        val ours = End.WeClosed(code.end)
        if (over(ours) !== ours) return false
        weEnded(ours)
        return true
    }

    // An end that answers a read of more than one byte may leave fewer bytes than that held: the reads gather those first, and ask again.
    private fun ended(end: End): Any = if (asking > 1) Short else over(end)

    private fun over(end: End): End {
        while (true) {
            val now = direction.load()
            if (now is Direction.Over) return now.end
            if (direction.compareAndSet(now, Direction.Over(end))) return end
        }
    }

    private companion object {
        val DEADLINE_PASSED = DeadlinePassed(0)
    }
}
