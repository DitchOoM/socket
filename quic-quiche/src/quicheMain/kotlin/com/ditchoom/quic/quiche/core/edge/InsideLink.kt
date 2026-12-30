@file:OptIn(InternalIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.ByteLink
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LetGo
import com.ditchoom.io.LinkReads
import com.ditchoom.io.LinkWrites
import com.ditchoom.io.Portion
import com.ditchoom.io.ReadRoom
import com.ditchoom.io.ReadRoomOf
import com.ditchoom.io.loop.Confined
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.WireCode
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicLoss
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.asEnd
import com.ditchoom.quic.quiche.StreamRecvStep
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.stream.Awaits
import com.ditchoom.quic.quiche.core.stream.StreamBytes
import com.ditchoom.quic.quiche.core.stream.StreamSink
import com.ditchoom.quic.quiche.core.stream.StreamTable
import com.ditchoom.quic.quiche.core.stream.WriteEnd
import com.ditchoom.quic.quiche.core.stream.seat
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.sansio.LinkInfo
import kotlinx.coroutines.Runnable
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.intercepted
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.coroutines.resume

/** The number [this] goes on the wire as; an end without a code sends 0. */
private fun EndCode.app(): QuicAppErrorCode =
    when (this) {
        EndCode.None -> QuicAppErrorCode(0)
        is WireCode -> QuicAppErrorCode(wire)
    }

/** How far this side of a link's stream got in one direction. */
private sealed interface LinkSide {
    data object Open : LinkSide

    /** Nothing more moves this way, and every call after is told [how]. */
    class Over(
        val how: End,
    ) : LinkSide

    companion object {
        val FINISHED = Over(End.PeerFinished)
        val WE_FINISHED = Over(End.WeFinished)
    }
}

/** Whether quiche may hold bytes of the stream that no read asked for since. */
private enum class LinkArrivals { Dry, Maybe }

/** Whether a call of the pump has its answer. */
private enum class LinkTold { No, Yes }

/** The buffer of the read under way, which its room gives once. */
private sealed interface ReadInto {
    data object Untaken : ReadInto

    /** A read that was told of bytes and found none: it goes on with the buffer it took. */
    class Taken(
        val buffer: WriteBuffer,
    ) : ReadInto
}

/** The room and the answers of calls while none is under way: none of it is ever asked. */
private object NoCall : ReadRoom, LinkReads, LinkWrites {
    override fun take(): WriteBuffer = raise(Raised.OutsideConnection, QuicCloseCircumstance.Ended)

    override fun bytes(count: Int) = Unit

    override fun finished() = Unit

    override fun written() = Unit

    override fun ended(end: End) = Unit
}

/** Where a parked call waits, when none does. */
private object NobodyWaits : Continuation<Unit> {
    override val context: CoroutineContext get() = EmptyCoroutineContext

    override fun resumeWith(result: Result<Unit>) = Unit
}

/**
 * The parked call of one direction. To answer it is to [take] it, which leaves nobody here: what the answer calls may end the
 * direction, which looks for a call to answer again, and finds none. One that got no answer is [park]ed again.
 */
@Confined
private class ParkedCall {
    private var caller: Continuation<Unit> = NobodyWaits

    fun park(call: Continuation<Unit>) {
        caller = call
    }

    /** The call that waits, or [NobodyWaits]; from here it is the taker's. */
    fun take(): Continuation<Unit> = caller.also { caller = NobodyWaits }
}

/** Whether the rest of a write waits for the loop's next pass, asked for once. */
private enum class RestAsked { No, Yes }

/** The copy a write of memory without an address goes from. */
private sealed interface Copied {
    data object None : Copied

    class Into(
        val buffer: PlatformBuffer,
    ) : Copied
}

/**
 * One bidirectional stream as a [ByteLink] whose calls run inside the connection, on its [InsideLane]: a read is quiche
 * writing into the memory the pump gave, a write is quiche reading the pump's segments, and neither changes threads. A call
 * that cannot be answered parks in plain fields, a read holding no buffer; what the stream says next answers it, in that
 * very turn, and resumes the pump. No call makes an object.
 *
 * In one pass of the loop the stream gives quiche [TURN_BYTES] at most, over all its writes: quiche's room is the whole
 * connection's, had by whoever asks first. The rest goes on as a step of the lane's in the next pass, not when the walk over the streams comes by again: quiche
 * lists a stream it was given bytes of once more, so that walk would not end.
 */
@Confined
internal class InsideLink(
    private val connection: LinkHost,
    private val stream: QuicStreamId,
    private val lane: InsideLane,
    table: StreamTable,
) : ByteLink,
    StreamSink {
    private val turn = table.seat(stream, this)
    private val kept = connection.keptOf(stream)

    // ---- the read under way ----
    private var arrivals = LinkArrivals.Dry
    private var receiving: LinkSide = LinkSide.Open
    private val reader = ParkedCall()
    private var room: ReadRoom = NoCall
    private var readTo: LinkReads = NoCall
    private var given: ReadInto = ReadInto.Untaken

    // ---- the write under way: [sent] of the [length] bytes at [address], which are [segments]' [index]th ----
    private var sending: LinkSide = LinkSide.Open
    private val writer = ParkedCall()
    private var writeTo: LinkWrites = NoCall
    private var segments: List<ReadBuffer> = emptyList()
    private var end = WriteEnd.More
    private var index = 0
    private var address = NO_BYTES
    private var length = 0
    private var sent = 0
    private var copied: Copied = Copied.None

    /** What the stream gave in the loop's pass [gaveIn]. */
    private var gave = 0
    private var gaveIn = 0L
    private var rest = RestAsked.No

    /** A step of the lane's: the write under way goes on. After the connection's end it finds nobody waiting: [ended] answered. */
    private val restOfWrite =
        Runnable {
            rest = RestAsked.No
            answerWriter()
        }

    override val info: LinkInfo get() = LinkInfo.ByteStream

    override val readsWithoutBuffer: Boolean get() = true

    // ---- what the stream says ----

    override fun readable() {
        arrivals = LinkArrivals.Maybe
        answerReader()
    }

    override fun room() = answerWriter()

    override fun stopped(code: QuicAppErrorCode) = sendingOver(End.PeerReset(code))

    override fun ended(end: ConnEnd) {
        arrivals = LinkArrivals.Maybe
        answerReader()
        answerWriter()
    }

    // ---- the pump's calls ----

    override suspend fun read(
        into: WriteBuffer,
        to: LinkReads,
    ) = read(ReadRoomOf(into), to)

    override suspend fun read(
        room: ReadRoom,
        to: LinkReads,
    ) = suspendCoroutineUninterceptedOrReturn<Unit> { c ->
        this.room = room
        readTo = to
        given = ReadInto.Untaken
        when (ofThisStream({}, { rethrownUnchanged(it) }) { read() }) {
            LinkTold.Yes -> Unit
            LinkTold.No -> {
                reader.park(c.intercepted())
                turn.awaits(Awaits.Reply)
                COROUTINE_SUSPENDED
            }
        }
    }

    override suspend fun write(
        portion: Portion,
        to: LinkWrites,
    ) = writing(portion.segments, WriteEnd.More, to)

    /**
     * Quiche keeps bytes of its own of what it took, until the peer acknowledged them: what is left is all that is read again, and that goes on
     * from a copy. In the lane like every call, so no step of the write is under way.
     */
    override suspend fun letGo(portion: Portion): LetGo {
        val underWay = segments === portion.segments
        if (underWay) putBehindWhatWent()
        portion.letGo()
        if (underWay) {
            freeCopy()
            index = 0
            length = 0
            sent = 0
        }
        return LetGo.Now
    }

    /** Each segment's position is behind the bytes of it that quiche took, which a write moves only here. */
    private fun putBehindWhatWent() {
        for (i in 0 until index) {
            val bytes = segments[i]
            bytes.position(if (i < index - 1) bytes.limit() else bytes.limit() - length + sent)
        }
    }

    override suspend fun finish(to: LinkWrites) = writing(emptyList(), WriteEnd.Finish, to)

    private suspend fun writing(
        segments: List<ReadBuffer>,
        end: WriteEnd,
        to: LinkWrites,
    ) = suspendCoroutineUninterceptedOrReturn<Unit> { c ->
        this.segments = segments
        this.end = end
        writeTo = to
        index = 0
        length = 0
        sent = 0
        when (ofThisStream({}, { rethrownUnchanged(it) }) { write() }) {
            LinkTold.Yes -> Unit
            LinkTold.No -> {
                writer.park(c.intercepted())
                COROUTINE_SUSPENDED
            }
        }
    }

    override fun stop(code: EndCode) = stopReceiving(code.app(), LinkSide.FINISHED)

    override suspend fun abort(code: EndCode) {
        val how = LinkSide.Over(End.WeReset(code))
        resetSending(code.app(), how)
        stopReceiving(code.app(), how)
    }

    /** A direction still open is reset (sending) and stopped (receiving), as an abandoned stream is. */
    override suspend fun close() {
        resetSending(LEFT_OPEN, LinkSide.WE_FINISHED)
        stopReceiving(LEFT_OPEN, LinkSide.FINISHED)
        if (lane.place() == StepPlace.Inside) turn.leave()
    }

    /** Whether a direction is still open: nobody ended, reset or stopped it. */
    fun plainState(): PlainState = if (sending is LinkSide.Open || receiving is LinkSide.Open) PlainState.Open else PlainState.Done

    /** Inside a turn of the lane's: the stream's owner ends what is open of it, and the pump finds it so. */
    fun cut(
        send: QuicAppErrorCode,
        receive: QuicAppErrorCode,
    ) {
        if (sending is LinkSide.Open) {
            turn.reset(send)
            sendingOver(End.WeReset(send))
        }
        if (receiving is LinkSide.Open) {
            turn.stop(receive)
            receivingOver(LinkSide.Over(End.WeReset(receive)))
        }
        turn.leave()
    }

    // ---- reading ----

    /** Tells the read under way what the stream has for it: bytes, else its end; nothing while it has neither. */
    private fun read(): LinkTold {
        if (receiving is LinkSide.Open && arrivals == LinkArrivals.Maybe) {
            val now = given
            val into =
                when (now) {
                    is ReadInto.Untaken -> room.take()
                    is ReadInto.Taken -> now.buffer
                }
            val took =
                when (lane.place()) {
                    StepPlace.Inside -> take(turn, into)
                    StepPlace.AfterEnd -> take(kept, into)
                }
            if (took > 0) {
                readTo.bytes(took)
                return LinkTold.Yes
            }
            if (now is ReadInto.Untaken) given = ReadInto.Taken(into)
        }
        when (val now = receiving) {
            is LinkSide.Open -> return LinkTold.No
            is LinkSide.Over -> if (now === LinkSide.FINISHED) readTo.finished() else readTo.ended(now.how)
        }
        return LinkTold.Yes
    }

    /** What [from] has for the read's buffer, which it is written straight into; zero when it had nothing, or the end alone. */
    private fun take(
        from: StreamBytes,
        into: WriteBuffer,
    ): Int {
        val at = into.position()
        val room = into.remaining()
        val step = from.takeInto(into) { connection.bufferFactory }
        val took =
            step.fold(
                more = { it },
                last = { read ->
                    receiving = LinkSide.FINISHED
                    read
                },
                nothingYet = { 0 },
                gone = {
                    receiving = LinkSide.Over(connection.endNow())
                    0
                },
                reset = { code ->
                    receiving = LinkSide.Over(End.PeerReset(code))
                    0
                },
                error = {
                    receiving = LinkSide.Over(End.Lost(QuicLoss.ReadRefused))
                    0
                },
            )
        into.position(at + took)
        // A read that left room had all there is: quiche tells the turn that finds more.
        arrivals = if (took == room || from === kept) LinkArrivals.Maybe else LinkArrivals.Dry
        return took
    }

    private fun answerReader() {
        val waiting = reader.take()
        if (waiting === NobodyWaits) return
        val told =
            ofThisStream({ turn.awaits(Awaits.Nothing) }, { threw -> return waiting.resumeThrown(threw) }) { read() }
        if (told == LinkTold.No) return reader.park(waiting)
        turn.awaits(Awaits.Nothing)
        waiting.resume(Unit)
    }

    private fun receivingOver(how: LinkSide.Over) {
        receiving = how
        answerReader()
    }

    private fun stopReceiving(
        code: QuicAppErrorCode,
        how: LinkSide.Over,
    ) {
        if (receiving is LinkSide.Over) return
        when (lane.place()) {
            StepPlace.Inside -> turn.stop(code)
            StepPlace.AfterEnd -> connection.letGo(stream)
        }
        receivingOver(how)
    }

    // ---- writing ----

    /** Hands quiche what is left of the write under way, and tells it once all went or our side is over. */
    private fun write(): LinkTold {
        while (true) {
            when (val now = sending) {
                is LinkSide.Over -> return writeOver(now)
                is LinkSide.Open -> Unit
            }
            if (sent == length && end == WriteEnd.More && !nextSegment()) return written()
            when (lane.place()) {
                StepPlace.AfterEnd -> sending = LinkSide.Over(connection.endNow())
                StepPlace.Inside -> {
                    val offer = minOf(length - sent, leftOfTurn())
                    if (offer == 0 && end == WriteEnd.More) return restNextPass()
                    turn.give(
                        address + sent,
                        offer,
                        end,
                        took = { count ->
                            sent += count
                            gave += count
                            if (count < offer) return LinkTold.No
                            if (end == WriteEnd.Finish) return finished()
                        },
                        full = { return LinkTold.No },
                        stopped = { code -> sending = LinkSide.Over(End.PeerReset(code)) },
                        over = { how -> sending = LinkSide.Over(publicEndOf(how).asEnd()) },
                    )
                }
            }
        }
    }

    private fun leftOfTurn(): Int {
        val pass = lane.passNow()
        if (gaveIn != pass) {
            gaveIn = pass
            gave = 0
        }
        return TURN_BYTES - gave
    }

    private fun restNextPass(): LinkTold {
        if (rest == RestAsked.No) {
            rest = RestAsked.Yes
            lane.nextPass(restOfWrite)
        }
        return LinkTold.No
    }

    /** Whether the write has another segment with bytes: the next ones to go. */
    private fun nextSegment(): Boolean {
        freeCopy()
        while (index < segments.size) {
            val bytes = segments[index++]
            if (bytes.remaining() == 0) continue
            length = bytes.remaining()
            sent = 0
            val from = bytes.position()
            address = NativeBytes.addressing(bytes, { it + from }, { copyOf(bytes) })
            return true
        }
        return false
    }

    /** Memory quiche cannot read in place is copied once, into the connection's own, until it went. */
    private fun copyOf(bytes: ReadBuffer): Long {
        val copy = connection.bufferFactory.allocate(length.bytes)
        copied = Copied.Into(copy)
        connection.bufferFactory.copiedAcross(length)
        copy.set(0, bytes, bytes.position(), length)
        return NativeBytes.addressing(copy, { it }, { notNative(copy) })
    }

    private fun freeCopy() {
        when (val now = copied) {
            is Copied.Into -> now.buffer.freeNativeMemory()
            is Copied.None -> return
        }
        copied = Copied.None
    }

    private fun written(): LinkTold {
        segments = emptyList()
        writeTo.written()
        return LinkTold.Yes
    }

    private fun writeOver(how: LinkSide.Over): LinkTold {
        freeCopy()
        segments = emptyList()
        writeTo.ended(how.how)
        return LinkTold.Yes
    }

    private fun finished(): LinkTold {
        sending = LinkSide.WE_FINISHED
        writeTo.written()
        return LinkTold.Yes
    }

    private fun answerWriter() {
        val waiting = writer.take()
        if (waiting === NobodyWaits) return
        val told = ofThisStream({}, { threw -> return waiting.resumeThrown(threw) }) { write() }
        if (told == LinkTold.No) return writer.park(waiting)
        waiting.resume(Unit)
    }

    /**
     * [answer] calls code that is not ours: the pump's room and answers, and the connection's buffer factory. What that throws ends
     * this stream, both its sides, and goes to the call it answered, by [threw]; the connection and its other streams go on. The
     * call is [answered] first, and was taken from where it waited: the end of its side finds nobody to answer once more.
     */
    private inline fun ofThisStream(
        answered: () -> Unit,
        threw: (Exception) -> Nothing,
        answer: () -> LinkTold,
    ): LinkTold =
        userCode({ failure ->
            answered()
            given = ReadInto.Untaken
            freeCopy()
            val code = connection.codes.handlerFailed
            val how = LinkSide.Over(End.WeReset(code))
            resetSending(code, how)
            stopReceiving(code, how)
            threw(failure)
        }) { answer() }

    private fun sendingOver(how: End) {
        if (sending is LinkSide.Open) sending = LinkSide.Over(how)
        answerWriter()
    }

    private fun resetSending(
        code: QuicAppErrorCode,
        how: LinkSide.Over,
    ) {
        if (sending is LinkSide.Over) return
        if (lane.place() == StepPlace.Inside) turn.reset(code)
        sendingOver(how.how)
    }

    private companion object {
        /** No memory: what a FIN alone is sent from. */
        const val NO_BYTES = 0L

        /** As much as a stream's send queue holds, which is the most that queue gives in one turn. */
        const val TURN_BYTES = OUTBOX_CAPACITY

        val LEFT_OPEN = QuicAppErrorCode(0)
    }
}

/** What this has for [into], written straight into the room it has left; its position stays. Memory without an address costs a copy through [factory]'s. */
internal inline fun StreamBytes.takeInto(
    into: WriteBuffer,
    factory: () -> BufferFactory,
): StreamRecvStep {
    val at = into.position()
    val room = into.remaining()
    return NativeBytes.writingTo(into, { take(it + at, room) }, { takeCopied(into, room, factory()) })
}

/** Memory quiche cannot write to is read into through the connection's own, of [factory], copied once. */
internal fun StreamBytes.takeCopied(
    into: WriteBuffer,
    room: Int,
    factory: BufferFactory,
): StreamRecvStep {
    val copy = factory.allocate(room.bytes)
    try {
        val step = NativeBytes.writingTo(copy, { take(it, room) }, { notNative(copy) })
        val count = step.fold(more = { it }, last = { it }, nothingYet = { 0 }, gone = { 0 }, reset = { 0 }, error = { 0 })
        into.set(into.position(), copy, 0, count)
        factory.copiedAcross(count)
        return step
    } finally {
        copy.freeNativeMemory()
    }
}

/** The connection's own factory made [buffer] without an address. */
internal fun notNative(buffer: ReadBuffer): Nothing = raise(Raised.FactoryNotNative(buffer), QuicCloseCircumstance.Ended)
