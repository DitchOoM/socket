@file:OptIn(ExperimentalAtomicApi::class, InternalIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.io.ByteLink
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LinkReads
import com.ditchoom.io.LinkWrites
import com.ditchoom.io.Portion
import com.ditchoom.io.loop.Published
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.quic.QuicAbortCodes
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.asEnd
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.Inside
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.stream.StreamBytes
import com.ditchoom.quic.quiche.core.stream.StreamTable
import com.ditchoom.sansio.LinkInfo
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.intercepted
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.coroutines.resume

/** Where the link of a [LinkedStream] stands. */
internal sealed interface LinkSeat {
    /** Not seated: the link takes the stream's directions, then the connection seats it in its next turn. */
    sealed interface Coming : LinkSeat

    data object Asked : Coming

    /** Asked for, and a caller stopped the stream meanwhile: [plain] does it if the stream stays its callers'. */
    class Owes(
        val plain: () -> Unit,
    ) : Coming

    /** Asked for, and cut meanwhile: the link is cut as it is seated; [plain] does it if the stream stays its callers'. */
    class CutFirst(
        val send: QuicAppErrorCode,
        val receive: QuicAppErrorCode,
        val plain: () -> Unit,
    ) : Coming

    /** A direction was not free: the stream is its callers' again. */
    data object Refused : LinkSeat

    /** What the asking is answered with. */
    sealed interface Answered : LinkSeat

    /** [link] has the stream, its calls made on [lane]. */
    class Seated(
        val link: InsideLink,
        val lane: InsideLane,
    ) : Answered

    /** The connection had ended, with [end], before the link was seated. */
    class TooLate(
        val end: End,
    ) : Answered

    /** The link gave the stream back, both its sides over. */
    data object Left : LinkSeat
}

/** Whether a link's block ran, which then closes the link itself. */
private enum class BlockRan { No, Yes }

/** What a stream's link needs of its connection. */
internal interface LinkHost {
    /** The pool a copy of memory quiche cannot address comes from. */
    val bufferFactory: BufferFactory

    val codes: QuicAbortCodes

    /** Any thread: [work] runs inside the connection, or is told it is gone; one that a caller in [context] waits for. */
    fun submit(
        work: ConnWork,
        context: CoroutineContext,
    )

    /** Any thread: [work] runs inside the connection, on the loop, or is told it is gone. */
    fun handToLoop(work: ConnWork)

    /** Inside: this connection's lane, made by its first link. */
    fun laneOn(table: StreamTable): InsideLane

    /** The connection's end, once it ended. */
    fun endNow(): End

    /** What the connection's end kept of [stream], in the memory a read gives. */
    fun keptOf(stream: QuicStreamId): StreamBytes

    /** Any thread, after the end: what was kept of [stream] is dropped. */
    fun letGo(stream: QuicStreamId)
}

/** A stream given to one link for good: no other call reads or sends on it from here. */
@Published
internal class LinkedStream(
    private val connection: LinkHost,
    private val stream: QuicStreamId,
) {
    private val seat = AtomicReference<LinkSeat>(LinkSeat.Asked)

    /** Runs [block] on the stream's link, inside the connection; the block closes the link, and what it leaves open is cut. */
    suspend fun <R> run(block: suspend (ByteLink) -> R): R =
        when (val seated = seated()) {
            is LinkSeat.Seated -> {
                var ran = BlockRan.No
                try {
                    withContext(seated.lane) {
                        ran = BlockRan.Yes
                        block(seated.link)
                    }
                } finally {
                    when (ran) {
                        BlockRan.Yes ->
                            when (seated.link.plainState()) {
                                PlainState.Done -> seat.store(LinkSeat.Left)
                                // It left the link open, as one that threw does: nobody has the stream any more.
                                PlainState.Open -> cutSeated(LEFT_OPEN, LEFT_OPEN)
                            }
                        BlockRan.No -> cutSeated(LEFT_OPEN, LEFT_OPEN)
                    }
                }
            }
            is LinkSeat.TooLate -> block(EndedLink(connection, stream, seated.end))
        }

    /** Open until the link left. */
    fun plainState(): PlainState =
        when (seat.load()) {
            is LinkSeat.Coming, is LinkSeat.Seated, is LinkSeat.Refused -> PlainState.Open
            is LinkSeat.TooLate, is LinkSeat.Left -> PlainState.Done
        }

    /**
     * Any thread: the stream's owner ends what is open of it, our side with [send] and the peer's with [receive], whether the link is
     * seated or still comes; when it never comes the stream is its callers', and [plain] ends it.
     */
    fun cut(
        send: QuicAppErrorCode,
        receive: QuicAppErrorCode,
        plain: () -> Unit,
    ) {
        while (true) {
            when (val now = seat.load()) {
                is LinkSeat.Asked, is LinkSeat.Owes ->
                    if (seat.compareAndSet(now, LinkSeat.CutFirst(send, receive, plain))) return
                is LinkSeat.Seated -> return cutSeated(send, receive)
                is LinkSeat.Refused -> return plain()
                is LinkSeat.CutFirst, is LinkSeat.TooLate, is LinkSeat.Left -> return
            }
        }
    }

    /** Any thread: a caller stopped the stream, which [plain] does if the link never comes; a link that has it is not touched. */
    fun owes(plain: () -> Unit) {
        while (true) {
            when (val now = seat.load()) {
                is LinkSeat.Asked -> if (seat.compareAndSet(now, LinkSeat.Owes(plain))) return
                is LinkSeat.Refused -> return plain()
                is LinkSeat.Owes, is LinkSeat.CutFirst, is LinkSeat.Seated, is LinkSeat.TooLate, is LinkSeat.Left -> return
            }
        }
    }

    /** The link never comes, and the stream is its callers' again: what they asked of it meanwhile is done now. */
    fun refused() =
        when (val was = seat.exchange(LinkSeat.Refused)) {
            is LinkSeat.Owes -> was.plain()
            is LinkSeat.CutFirst -> was.plain()
            is LinkSeat.Asked, is LinkSeat.Refused, is LinkSeat.Seated, is LinkSeat.TooLate, is LinkSeat.Left -> Unit
        }

    private fun cutSeated(
        send: QuicAppErrorCode,
        receive: QuicAppErrorCode,
    ) = connection.handToLoop(CutLinkWork(this, send, receive))

    /** Inside. */
    fun cutInside(
        send: QuicAppErrorCode,
        receive: QuicAppErrorCode,
    ) {
        when (val now = seat.load()) {
            is LinkSeat.Seated -> cut(now, send, receive)
            is LinkSeat.Coming, is LinkSeat.Refused, is LinkSeat.TooLate, is LinkSeat.Left -> Unit
        }
    }

    private fun cut(
        seated: LinkSeat.Seated,
        send: QuicAppErrorCode,
        receive: QuicAppErrorCode,
    ) {
        seated.lane.turn { seated.link.cut(send, receive) }
        seat.store(LinkSeat.Left)
    }

    /** Inside: the link has the stream; one that was cut on its way here finds both sides over. */
    fun seatedOn(table: StreamTable): LinkSeat.Answered {
        val lane = connection.laneOn(table)
        val seated = LinkSeat.Seated(InsideLink(connection, stream, lane, table), lane)
        when (val was = seat.exchange(seated)) {
            is LinkSeat.CutFirst -> cut(seated, was.send, was.receive)
            is LinkSeat.Asked, is LinkSeat.Owes, is LinkSeat.Refused, is LinkSeat.Seated, is LinkSeat.TooLate, is LinkSeat.Left -> Unit
        }
        return seated
    }

    fun tooLate(end: ConnEnd): LinkSeat.Answered = LinkSeat.TooLate(publicEndOf(end).asEnd()).also { seat.store(it) }

    /** Not cancellable: the connection's next turn, or its end, answers. */
    private suspend fun seated(): LinkSeat.Answered =
        suspendCoroutineUninterceptedOrReturn { caller ->
            connection.submit(SeatLinkWork(this, caller.intercepted()), caller.context)
            COROUTINE_SUSPENDED
        }

    private companion object {
        val LEFT_OPEN = QuicAppErrorCode(0)
    }
}

/** Work of a link's, which needs nothing of its connection but the streams. */
internal sealed class LinkWork : ConnWork() {
    override fun run(inside: Inside) = on(inside.streams)

    /** Inside. */
    abstract fun on(table: StreamTable)
}

private class SeatLinkWork(
    private val linked: LinkedStream,
    private val caller: Continuation<LinkSeat.Answered>,
) : LinkWork() {
    override fun on(table: StreamTable) = caller.resume(linked.seatedOn(table))

    override fun gone(end: ConnEnd) = caller.resume(linked.tooLate(end))
}

private class CutLinkWork(
    private val linked: LinkedStream,
    private val send: QuicAppErrorCode,
    private val receive: QuicAppErrorCode,
) : LinkWork() {
    override fun on(table: StreamTable) = linked.cutInside(send, receive)

    // The connection's end ended both sides.
    override fun gone(end: ConnEnd) = Unit
}

/** The link of a stream whose connection had ended before anything was read or sent on it: what was received by then is read first. */
private class EndedLink(
    private val connection: LinkHost,
    private val stream: QuicStreamId,
    private val end: End,
) : ByteLink {
    private val kept = connection.keptOf(stream)

    override val info: LinkInfo get() = LinkInfo.ByteStream

    override suspend fun read(
        into: WriteBuffer,
        to: LinkReads,
    ) {
        val at = into.position()
        val step = kept.takeInto(into) { connection.bufferFactory }
        step.fold(
            more = { took ->
                into.position(at + took)
                to.bytes(took)
            },
            last = { to.finished() },
            nothingYet = { to.ended(end) },
            gone = { to.ended(end) },
            reset = { code -> to.ended(End.PeerReset(code)) },
            error = { to.ended(end) },
        )
    }

    override suspend fun write(
        portion: Portion,
        to: LinkWrites,
    ) = to.ended(end)

    override suspend fun finish(to: LinkWrites) = to.ended(end)

    override fun stop(code: EndCode) = connection.letGo(stream)

    override suspend fun abort(code: EndCode) = connection.letGo(stream)

    override suspend fun close() = connection.letGo(stream)
}
