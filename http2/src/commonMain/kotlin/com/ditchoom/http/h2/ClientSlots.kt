@file:OptIn(
    InternalHttpApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.sansio.InternalSansIoApi::class,
    com.ditchoom.buffer.InternalBufferApi::class,
)

package com.ditchoom.http.h2

import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.forEachRunInPlace
import com.ditchoom.http.BodyBound
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.NoExchangeOutlet
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.RequestHead
import com.ditchoom.http.ResponseEvents
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Backlog
import com.ditchoom.sansio.Credit
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Put

/** The client's stream table: one [Slot] per stream the connection may run, and what a slot holds. */

internal enum class Send { Head, Content, Done }

internal enum class Receive { Head, Body, Done }

/**
 * One stream's octets handed up and not yet seen released. The caller's releases add to [credit] on any thread; the
 * lane takes them. Outlives its stream while pieces are held, so a late release never credits the stream after it.
 */
internal open class Flow {
    val credit = Credit()
    var held = 0L

    /** What of [held] the reader has had time to read, said to the inlet with each piece. */
    val backlog = Backlog()
    private var offer = 0
    private var ofOffer = 0L

    /** [n] octets that came in the lane's offer number [offer] are about to be handed up. */
    fun grows(
        n: Int,
        offer: Int,
    ) {
        if (this.offer != offer) {
            this.offer = offer
            ofOffer = 0
        }
        backlog.unread = maxOf(0, held - credit.waiting.inWholeBytes - ofOffer)
        held += n
        ofOffer += n
    }

    /**
     * The next [n] octets at the front of [input], which came in the lane's offer number [offer], go to [to] in pieces. The last of them may lie
     * [gathered][Backlog.gathered] until more come, the reader has read on ([handUpDue]), or the content ends ([handUpRest]).
     */
    inline fun handUp(
        input: Inlet,
        n: Int,
        offer: Int,
        to: (ByteSegments) -> Unit,
    ) {
        grows(n, offer)
        var left = n
        while (left > 0) {
            val taken = input.gather(left, backlog)
            if (taken > 0) {
                left -= taken
                handUpDue(to)
                continue
            }
            handUpRest(to)
            val piece = input.keep(left, credit, backlog)
            left -= piece.size.inWholeBytes.toInt()
            to(piece)
        }
    }

    inline fun handUpDue(to: (ByteSegments) -> Unit) {
        if (backlog.isDue) to(backlog.handUp(credit))
    }

    /** Before anything else is said of the flow. */
    inline fun handUpRest(to: (ByteSegments) -> Unit) {
        if (backlog.gathered > 0) to(backlog.handUp(credit))
    }
}

/** One stream of the connection: free while [id] is 0. */
internal class Slot : SendSide() {
    var request: RequestHead = NoRequest.head

    // RFC 8441: set when the stream is an extended CONNECT tunnel; [NoExtended] for a request.
    var extended: ExtendedConnect = NoExtended
    var content: MessageContent = MessageContent.None
    var events: ResponseEvents<ReceivedHead> = NoEvents
    var receive = Receive.Done
    var resetCode: H2Code = H2Code.NoError
    var receiveWindow = 0L
    var consumed = 0L
    var flow = Flow()
    var noContent = Owed.No
    var expected = BodyBound.None
    var received = 0L

    // The server answered "no" (an error status) while the request content was going out: the content stopped, and
    // RST_STREAM(NO_ERROR) is owed once the response is whole (§8.1), so the response is read to its end first.
    var stopped = Owed.No

    override fun wrote(n: Int) {
        super.wrote(n)
        content.wrote(n)
    }
}

internal const val NOT_STALLED = -1L

internal val NoSlot = Slot()

internal object NoEvents : ResponseEvents<ReceivedHead> {
    override fun head(response: ReceivedHead) = Unit

    override fun piece(content: ByteSegments) = content.close()

    override fun ended(
        end: End,
        trailers: Fields,
    ) = Unit
}

internal object NoOutlet : Outlet {
    override fun buffer(): WriteBuffer = throw NoExchangeOutlet()

    override fun cut(mark: Mark): Unit = throw NoExchangeOutlet()

    override fun link(
        body: ByteSegments,
        mark: Mark,
    ): Put = throw NoExchangeOutlet()
}

internal object NoRequest {
    val head: RequestHead =
        RequestHead(Method.Get, com.ditchoom.http.RequestTarget.Root, HttpVersion.Http2, Fields.Empty)
}

/** A slot was asked for with every slot taken: send's own check failed (a bug here, never the caller's). */
internal class NoFreeSlot : IllegalStateException()

// [count] bytes of [segments] from byte [from] on, copied into [to]: a frame the windows cut out of a held-back piece.
internal fun copyRange(
    segments: ByteSegments,
    from: Int,
    count: Int,
    to: WriteBuffer,
) {
    var skip = from
    var left = count
    segments.forEachRunInPlace { run ->
        if (left == 0) return@forEachRunInPlace
        val size = run.remaining()
        if (skip >= size) {
            skip -= size
            return@forEachRunInPlace
        }
        val start = run.position() + skip
        val take = minOf(size - skip, left)
        to.write(run, start, take)
        skip = 0
        left -= take
    }
}
