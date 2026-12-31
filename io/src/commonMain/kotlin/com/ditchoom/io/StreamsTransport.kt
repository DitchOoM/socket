@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.outcome.Busy
import com.ditchoom.outcome.BusyKind
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Redial
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.asEnd
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * A sans-io [Transport] over the streams of one connection, for any carrier whose streams reset and stop: every [run] opens a stream and
 * pumps the session over it until the stream ends, so a session that dials again gets the next stream of the same connection. Once the
 * connection has ended, every run answers how it ended. QUIC's and WebTransport's `streamTransport()` are this class.
 *
 * What a machine does on such a stream: `Mark.Finished` ends its direction (a FIN), `Want.stop(code)` asks the peer to stop sending,
 * `Next.abort(code)` resets and stops with that code, and a direction still open when the run ends is reset and stopped with
 * [EndCode.None]. A run that is given up while it waits for a stream opens none.
 *
 * A carrier says only what is its own: its codes ([codeOf]), its memory, and where they differ from the defaults, what an open that
 * brought no stream reads as ([failureOf]) and a link better than the stream's own calls ([onLink]).
 *
 * ```kotlin skip="the relay is a made-up protocol"
 * class RelayTransport(private val relay: Relay) : StreamsTransport<RelayCode, RelayStream>(relay, relay.clock) {
 *     override val memory get() = relay.memory
 *
 *     override fun codeOf(code: EndCode) = when (code) {
 *         EndCode.None -> RelayCode(0)
 *         is WireCode -> RelayCode(code.wire)
 *     }
 * }
 * ```
 */
@EngineApi
@ExperimentalSansIoApi
abstract class StreamsTransport<C : StreamCode, S>(
    private val streams: BidiStreams<S>,
    final override val clock: Clock,
) : Transport where S : ResettableSendStream<C>, S : StoppableReceiveStream<C> {
    /**
     * A machine's [code] in the carrier's code space; [EndCode.None] is what a direction that ends without a code is reset or stopped with.
     * One that the carrier cannot carry is thrown ([com.ditchoom.outcome.CodeOutOfRange]): the machine's mistake, never another code.
     */
    protected abstract fun codeOf(code: EndCode): C

    /** What a run answers when no stream was opened, for [why]. */
    protected open fun failureOf(why: StreamNotOpened): Failure =
        when (why) {
            is StreamNotOpened.ConnectionEnded -> why.end
            StreamNotOpened.DeadlinePassed -> Busy(BusyKind.Streams)
            is StreamNotOpened.Intercepted -> why.failure
        }

    /** Gives [stream], fresh from its open, to a link and runs [pump] on it, which closes the link. The default goes through the stream's own calls. */
    protected open suspend fun onLink(
        stream: S,
        pump: suspend (ByteLink) -> End,
    ): End = pump(StreamLink(stream, this))

    final override suspend fun run(session: Driven): Failure {
        val dialed =
            session.dialUnlessAbandoned<Outcome<S, Failure>>(Outcome.failed(End.WeFinished)) {
                when (val opened = streams.open()) {
                    is StreamOpen.Opened -> Outcome.ok(opened.stream)
                    is StreamNotOpened -> Outcome.failed(failureOf(opened))
                }
            }
        val stream = dialed.getOrElse { return it }
        return onLink(stream) { drive(it, session, clock, Limits.Default, CHUNK_BYTES.bytes, memory) }
    }

    override suspend fun idle(
        until: Nanos,
        redial: Redial,
    ): Unit = clock.sleepUntilOrRung(until, redial)

    /** [codeOf] for the link. */
    internal fun carried(code: EndCode): C = codeOf(code)

    private companion object {
        const val CHUNK_BYTES = 16 * 1024
    }
}

/** A [ByteLink] over the calls of one stream, whose codes are [carrier]'s. */
private class StreamLink<C : StreamCode, S>(
    private val stream: S,
    private val carrier: StreamsTransport<C, S>,
) : ByteLink where S : ResettableSendStream<C>, S : StoppableReceiveStream<C> {
    override val info: LinkInfo get() = LinkInfo.ByteStream

    /** Which directions this side has ended: bits [SENT] (FIN or reset) and [STOPPED] (stopped, or read to its end). */
    private val ended = AtomicInt(0)

    /** A stream lends its bytes once they are there: a read that waits holds no chunk of the pump's. */
    override val readsWithoutBuffer: Boolean get() = true

    override suspend fun read(
        into: WriteBuffer,
        to: LinkReads,
    ) = read(ReadRoomOf(into), to)

    override suspend fun read(
        room: ReadRoom,
        to: LinkReads,
    ) {
        while (true) {
            stream.read(Deadline.UntilClosed) { readInto(room.take()) }.fold(
                { return to.bytes(it) },
                { why ->
                    when (why) {
                        End.PeerFinished -> {
                            mark(STOPPED)
                            return to.finished()
                        }
                        is End -> return if (isOurStop(why)) to.finished() else to.ended(why)
                        // Reads never time out here; a read that says so is asked again.
                        else -> Unit
                    }
                },
            )
        }
    }

    /** Whether [why] is this side having stopped reading, so nothing more comes, and not the connection having ended under the read. */
    private fun isOurStop(why: End): Boolean = ended.load() and STOPPED != 0 && (why is End.WeReset || why is End.WeClosed)

    override suspend fun write(
        portion: Portion,
        to: LinkWrites,
    ) {
        val segments = portion.segments
        for (i in segments.indices) {
            stream.write(segments[i], Deadline.UntilClosed).orReturn { return to.ended(it.asEnd()) }
        }
        to.written()
    }

    override suspend fun finish(to: LinkWrites) {
        val finished = stream.closeWrite()
        mark(SENT)
        finished.fold({ to.written() }, { to.ended(it.asEnd()) })
    }

    override fun stop(code: EndCode) {
        val carried = carrier.carried(code)
        if (mark(STOPPED)) stream.stop(carried)
    }

    override suspend fun abort(code: EndCode) = endBoth(code)

    /** A direction still open when the link ends is reset (sending) and stopped (receiving), as an abandoned stream is. */
    override suspend fun close() {
        if (ended.load() != SENT or STOPPED) endBoth(EndCode.None)
    }

    private fun endBoth(code: EndCode) {
        val carried = carrier.carried(code)
        if (mark(SENT)) stream.reset(carried)
        if (mark(STOPPED)) stream.stop(carried)
    }

    /** Marks [bit] ended; true for the call that marked it first. */
    private fun mark(bit: Int): Boolean {
        while (true) {
            val now = ended.load()
            if (now and bit != 0) return false
            if (ended.compareAndSet(now, now or bit)) return true
        }
    }

    private companion object {
        const val SENT = 1
        const val STOPPED = 2
    }
}
