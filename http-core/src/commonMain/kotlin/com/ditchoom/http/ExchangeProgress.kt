@file:OptIn(ExperimentalSansIoApi::class, InternalSansIoApi::class, InternalHttpApi::class)

package com.ditchoom.http

import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.outcome.End
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.InternalSansIoApi
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.TransferMeter
import com.ditchoom.sansio.TransferProgress

/** Who counts the bytes of an upload as sent. */
@InternalHttpApi
@ExperimentalHttpApi
public enum class UploadCount {
    /** The wrapper: a piece the connection takes is in its output at once (HTTP/1.1). */
    WhenTaken,

    /** The machine, as bytes go into its output (HTTP/2: a taken piece may wait for a window). */
    ByMachine,
}

/**
 * The progress of one exchange, for every HTTP version: how far its request content went out ([upload]) and its response content came
 * in ([download]). A client puts [content] around the request's [MessageContent] and [events] around the exchange's
 * [ResponseEvents]; the machine under them is not touched, so HTTP/1.1, HTTP/2 and any other machine that offers content through
 * [ContentOutlet] and hands pieces to [ResponseEvents] count the same way, on its lane, and its session tells the callbacks at the
 * end of the pass ([Session.transfer]).
 *
 * A request's Content-Length is the upload's total, a response's the download's; without one the total is unknown. One object per
 * exchange, no allocation per pass or per piece.
 */
@InternalHttpApi
@ExperimentalHttpApi
public class ExchangeProgress(
    session: Session,
) {
    private val up: TransferMeter = session.transfer()
    private val down: TransferMeter = session.transfer()

    /** The request content's progress: [TransferProgress.sent]. */
    public val upload: TransferProgress get() = up.progress

    /** The response content's progress: [TransferProgress.received]. */
    public val download: TransferProgress get() = down.progress

    /**
     * The meter a machine that counts its own writes takes ([content] with [UploadCount.ByMachine]): it adds the bytes as they go into the output
     * handed to the link.
     */
    @InternalHttpApi
    public val uploadMeter: TransferMeter get() = up

    /**
     * [inner] as the exchange of [request] offers its content. One per exchange; offered again each pass. With [UploadCount.WhenTaken] the
     * bytes a piece offer the connection takes count as sent (HTTP/1.1: a taken piece is in the output at once). With [UploadCount.ByMachine] the machine
     * counts them itself, as they go into the output ([uploadMeter]): HTTP/2 holds a taken piece back until a window opens, and that
     * piece is still queued.
     */
    public fun content(
        request: RequestHead,
        inner: MessageContent,
        counting: UploadCount = UploadCount.WhenTaken,
    ): MessageContent {
        declaredOf(request.fields) { up.declared(it) }
        if (inner === MessageContent.None) {
            up.declared(0)
            up.over(End.WeFinished)
            return inner
        }
        return CountedContent(inner, up, counting)
    }

    /** [inner] as the response's events: counts the pieces, learns the response's size from its head, and ends both transfers. */
    public fun <H : ReceivedHead> events(inner: ResponseEvents<H>): ResponseEvents<H> = CountedEvents(inner, up, down)

    override fun toString(): String = "ExchangeProgress($upload, $download)"

    private class CountedContent(
        private val inner: MessageContent,
        private val up: TransferMeter,
        private val counting: UploadCount,
    ) : MessageContent,
        ContentOutlet {
        private var out: ContentOutlet = Unplaced

        override fun writeTo(out: ContentOutlet) {
            this.out = out
            try {
                inner.writeTo(this)
            } finally {
                this.out = Unplaced
            }
        }

        override fun piece(piece: ByteSegments): Put {
            // The connection may close the piece the moment it takes it: its size is read first.
            val n = piece.size.inWholeBytes
            val put = out.piece(piece)
            if (put == Put.Taken && counting == UploadCount.WhenTaken) up.sent(n)
            return put
        }

        override fun finish(trailers: Fields): Put {
            val put = out.finish(trailers)
            if (put == Put.Taken) up.over(End.WeFinished)
            return put
        }
    }

    private class CountedEvents<H : ReceivedHead>(
        private val inner: ResponseEvents<H>,
        private val up: TransferMeter,
        private val down: TransferMeter,
    ) : ResponseEvents<H> {
        override fun head(response: H) {
            if (response.status.code >= 200) declaredOf(response.fields) { down.declared(it) }
            inner.head(response)
        }

        override fun piece(content: ByteSegments) {
            down.received(content.size.inWholeBytes)
            inner.piece(content)
        }

        override fun ended(
            end: End,
            trailers: Fields,
        ) {
            down.over(end)
            up.over(end)
            inner.ended(end, trailers)
        }
    }

    private object Unplaced : ContentOutlet {
        override fun piece(piece: ByteSegments): Put = Put.Full

        override fun finish(trailers: Fields): Put = Put.Full
    }

    private companion object {
        // The count a Content-Length declares, when it is one: nothing is told for none, or one that cannot be held.
        inline fun declaredOf(
            fields: Fields,
            known: (Long) -> Unit,
        ) {
            var bound = BodyBound.None
            for (i in 0 until fields.size) {
                if (fields.nameIs(i, FieldNames.ContentLength)) bound = fields.valueBytes(i) { b, from, to -> bound.declare(b, from, to) }
            }
            bound.fold(none = { }, exactly = { known(it) }, invalid = { })
        }
    }
}
