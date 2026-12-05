package com.ditchoom.sansio.testkit

import com.ditchoom.sansio.EndKind
import com.ditchoom.sansio.FrameKind
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Kept
import com.ditchoom.sansio.LinkEnd
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.ResetCode
import com.ditchoom.sansio.Truncation
import com.ditchoom.sansio.Want

/** What [LengthPrefixedMachine] hands up. A consumer releases every kept piece once it is done with it. */
interface LengthPrefixedEvents {
    /** A piece of a message's body; [mark] is [Mark.EndOfMessage] on its last piece. */
    fun piece(
        kept: Kept,
        mark: Mark,
    )

    fun ended(end: LinkEnd)
}

/** The sample protocol's codes and frame kinds. */
object LengthPrefixed {
    const val HEADER_BYTES = 2
    const val ACK_BYTES = 4
    val Header = FrameKind(1)
    val Message = FrameKind(2)
    val TooLarge = ResetCode(1)
    val Truncated = ResetCode(2)
    val IdleTimeout = ResetCode(3)
}

/**
 * The reference third-party machine: frames are a 2-byte big-endian body length, then the body. Each body is handed up
 * in zero-copy pieces as it arrives, and each complete message is acknowledged with a 4-byte running count, one
 * message unit per ack. A body longer than [maxBody] is refused from its header. No inbound byte for [idleAfterNanos]
 * aborts the stream. The peer finishing between frames is answered by our own finish; inside a frame it is a
 * [Truncation].
 *
 * Steady state allocates nothing: its state is a few primitives, and the only object it makes is the end's detail.
 */
class LengthPrefixedMachine(
    private val maxBody: Int,
    private val idleAfterNanos: Long,
    private val events: LengthPrefixedEvents,
) : Machine {
    private var phase = HEADER
    private var bodyLength = 0
    private var bodyLeft = 0
    private var acksOwed = 0
    private var acked = 0
    private var lastHeard = 0L
    private var ending = OPEN
    private var cutFrame = LengthPrefixed.Header
    private var cutExpected = 0L
    private var cutReceived = 0L

    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want {
        val bytes = input.bytes
        if (bytes.hasRemaining()) lastHeard = now.raw
        while (true) {
            if (phase == HEADER) {
                if (bytes.remaining() < LengthPrefixed.HEADER_BYTES) break
                val length = bytes.readUnsignedShort().toInt()
                if (length > maxBody) {
                    ending = REFUSED
                    return Want.stop(LengthPrefixed.TooLarge)
                }
                bodyLength = length
                bodyLeft = length
                phase = BODY
            } else {
                val n = minOf(bytes.remaining(), bodyLeft)
                if (n == 0 && bodyLeft > 0) break
                bodyLeft -= n
                events.piece(input.keep(n), if (bodyLeft == 0) Mark.EndOfMessage else Mark.None)
                if (bodyLeft == 0) {
                    phase = HEADER
                    acksOwed++
                }
            }
        }
        if (mark == Mark.Finished) peerFinished(bytes.remaining())
        return if (phase == HEADER && bytes.hasRemaining()) Want.atLeast(LengthPrefixed.HEADER_BYTES) else Want.More
    }

    private fun peerFinished(headerBytes: Int) {
        val received = if (phase == HEADER) headerBytes else LengthPrefixed.HEADER_BYTES + bodyLength - bodyLeft
        if (received == 0) {
            ending = PEER_FINISHED
            return
        }
        ending = TRUNCATED
        cutFrame = if (phase == HEADER) LengthPrefixed.Header else LengthPrefixed.Message
        cutExpected = (if (phase == HEADER) LengthPrefixed.HEADER_BYTES else LengthPrefixed.HEADER_BYTES + bodyLength).toLong()
        cutReceived = received.toLong()
    }

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next {
        when (ending) {
            REFUSED -> return Next.abort(LengthPrefixed.TooLarge)
            TRUNCATED -> return Next.abort(LengthPrefixed.Truncated)
            CLOSED -> return Next.Idle
        }
        val room = out.buffer()
        while (acksOwed > 0 && room.remaining() >= LengthPrefixed.ACK_BYTES) {
            room.writeInt(++acked)
            acksOwed--
            out.cut(Mark.EndOfMessage)
        }
        if (ending == PEER_FINISHED && acksOwed == 0) {
            out.cut(Mark.Finished)
            ending = CLOSED
            return Next.Idle
        }
        val deadline = lastHeard + idleAfterNanos
        return if (now.raw >= deadline) Next.abort(LengthPrefixed.IdleTimeout) else Next.wakeAt(Nanos(deadline))
    }

    override fun onEnd(
        end: LinkEnd,
        now: Nanos,
    ) {
        if (ending == TRUNCATED) {
            events.ended(LinkEnd(EndKind.Truncated, LengthPrefixed.Truncated, Truncation(cutFrame, cutExpected, cutReceived)))
        } else {
            events.ended(end)
        }
    }

    private companion object {
        const val HEADER = 0
        const val BODY = 1

        const val OPEN = 0
        const val PEER_FINISHED = 1
        const val TRUNCATED = 2
        const val REFUSED = 3
        const val CLOSED = 4
    }
}

/** Reports a [LengthPrefixedMachine] to an [EventLog]. */
class LoggedEvents(
    private val log: EventLog,
) : LengthPrefixedEvents {
    override fun piece(
        kept: Kept,
        mark: Mark,
    ) = log.piece(kept, mark)

    override fun ended(end: LinkEnd) = log.ended(end)
}
