@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(ExperimentalSansIoApi::class, InternalBufferApi::class)

package com.ditchoom.http

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.CallParts
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Reply
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.UploadSource
import com.ditchoom.sansio.UploadStep

/**
 * How an HTTP request call is written into a recording and read back, the same for every version: the method, the target, the
 * version, the fields, and whether the call uploads content. A client's operation says what it asked with [describe]; a protocol's
 * session rebuilds it with [read]. The content itself is not in the call: the pieces the connection takes are the recording's
 * `UploadSent` facts, kept by an [UploadTap] and played back by [ReplayedContent].
 */
@InternalHttpApi
@ExperimentalHttpApi
public object HttpCalls {
    /**
     * Writes [head] into [into] as a call of [kind]; [hasContent] says the call uploads content (its [MessageContent] is not
     * [MessageContent.None]). [hiding] is the connection's own: what stands for a secret field here is what its recording has on the wire.
     */
    public fun describe(
        into: CallBuilder,
        kind: String,
        head: RequestHead,
        hasContent: Boolean = false,
        hiding: FieldHiding = FieldHiding.Off,
    ) {
        into.kind(kind).text(head.method.token).text(head.target.text)
        into.number(head.fields.size.toLong()).number(if (hasContent) 1L else 0L).number(head.version.major * 10L + head.version.minor)
        for (i in 0 until head.fields.size) hiding.describe(into, head.fields, i)
    }

    /** The request a [describe]d call asked, its fields copied into memory from [factory]. */
    public fun read(
        parts: CallParts,
        factory: BufferFactory,
    ): RecordedRequest {
        val fields = parts.number(0).toInt()
        val hasContent = parts.number(1).toInt()
        val version = HttpVersion.of(parts.number(2).toInt() / 10, parts.number(2).toInt() % 10)
        val list = FieldList(factory)
        for (i in 0 until fields) list.add(FieldName(parts.textOf(2 + 2 * i)), parts.textOf(3 + 2 * i))
        val head = RequestHead(Method(parts.textOf(0)), RequestTarget(parts.textOf(1)), version, list)
        return RecordedRequest(head, hasContent)
    }
}

/** A request read back from a recording: its head, and [hasContent] (1 when it uploaded content, 0 when not). */
@InternalHttpApi
@ExperimentalHttpApi
public class RecordedRequest(
    public val head: RequestHead,
    public val hasContent: Int,
)

/**
 * Keeps what a connection takes of the content a call uploads in the session's recording: each piece, in the turn the connection
 * took it, and the end. [over] gives the connection's [ContentOutlet] itself when the session does not record, so a call that is
 * not recorded allocates and copies nothing.
 */
@InternalHttpApi
@ExperimentalHttpApi
public class UploadTap(
    private val session: Session,
    private val hiding: FieldHiding = FieldHiding.Off,
) : ContentOutlet {
    private var out: ContentOutlet = Unplaced
    private var seq = Seq(-1)

    // The steps (pieces, then the end) of the call at [seq] the connection took so far: a step it refuses is the one at this number.
    private var step = 0

    /** The outlet the content of the call at place [seq] is written to: [out], or this over it while the session records. */
    public fun over(
        out: ContentOutlet,
        seq: Seq,
    ): ContentOutlet {
        if (!session.recordsUploads) return out
        this.out = out
        // The same call is offered its content again at each flush: the count of steps taken goes on; a new call starts it over.
        if (this.seq != seq) step = 0
        this.seq = seq
        return this
    }

    override fun piece(piece: ByteSegments): Put {
        // The connection may close the piece the moment it takes it: the copy is made before.
        val copy = session.uploadCopy(piece)
        val put =
            try {
                out.piece(piece)
            } catch (e: Throwable) {
                session.uploadDropped(copy)
                throw e
            }
        if (put == Put.Taken) {
            session.uploadSent(seq, copy)
            step++
        } else {
            session.uploadDropped(copy)
            session.uploadRefused(seq, step, piece.size.inWholeBytes.toInt())
        }
        return put
    }

    override fun finish(trailers: Fields): Put {
        var put = Put.Full
        // What stands for a secret is settled before the connection writes the trailers, and so is what it says of them.
        hiding.shown(trailers) { shown ->
            put = out.finish(trailers)
            if (put == Put.Taken) {
                session.uploadEnded(seq, shown)
                step++
            } else {
                session.uploadRefused(seq, step, -1)
            }
        }
        return put
    }

    private object Unplaced : ContentOutlet {
        override fun piece(piece: ByteSegments): Put = Put.Full

        override fun finish(trailers: Fields): Put = Put.Full
    }
}

/** [content] as a call of [session] uploads it, kept in its recording: what a client without its own [UploadTap] puts in an [HttpCall]. */
@InternalHttpApi
@ExperimentalHttpApi
public class RecordedContent(
    session: Session,
    private val content: MessageContent,
    hiding: FieldHiding = FieldHiding.Off,
) : MessageContent {
    private val tap = UploadTap(session, hiding)
    private var seq = Seq(-1)

    /** The call took place [seq]: its content is kept under it. Before the call runs. */
    public fun placed(seq: Seq) {
        this.seq = seq
    }

    override fun writeTo(out: ContentOutlet): Unit = content.writeTo(tap.over(out, seq))

    // What the recorded content lent is told as the content itself is: the recording lends nothing of its own.
    @OptIn(InternalHttpApi::class)
    override fun gone(end: End): Unit = content.gone(end)
}

/**
 * The content a replayed call uploads: what [upload] holds, offered to the connection as the recorded turns come. A piece the
 * connection does not take is offered again on the next turn.
 */
@InternalHttpApi
@ExperimentalHttpApi
public class ReplayedContent(
    private val upload: UploadSource,
) : MessageContent {
    override fun writeTo(out: ContentOutlet) {
        while (true) {
            when (val step = upload.next()) {
                UploadStep.Nothing -> return
                is UploadStep.Piece ->
                    if (out.piece(step.bytes) == Put.Taken) {
                        upload.taken()
                    } else {
                        upload.refused()
                        return
                    }
                is UploadStep.End ->
                    if (out.finish(step.trailers) == Put.Taken) {
                        upload.taken()
                    } else {
                        upload.refused()
                        return
                    }
            }
        }
    }
}

/**
 * Takes a response as a replay's answer: its status, how many fields, how many content bytes, and how it ended. It keeps
 * nothing of the content, and gives each piece back.
 */
@InternalHttpApi
@ExperimentalHttpApi
public class AnsweredBy<H : ReceivedHead>(
    private val finished: (String) -> Unit,
) : ResponseEvents<H> {
    private val heads = ArrayList<String>()
    private var bytes = 0L

    override fun head(response: H) {
        heads += "${response.status.code} with ${response.fields.size} fields"
    }

    override fun piece(content: ByteSegments) {
        bytes += content.size.inWholeBytes
        content.close()
    }

    override fun ended(
        end: End,
        trailers: Fields,
    ) {
        finished("${heads.joinToString(", ")}, $bytes content bytes, ended $end")
    }
}

/**
 * An HTTP request as a session's operation, the same for HTTP/1.1 and HTTP/2: it hands [head] and its [content] to [send] (a client
 * machine's own `send`) when the session runs it, and answers [reply] with how the response went (its status, its fields, its
 * content size, how it ended), or with why it ended before. It saves itself as a call of [kind].
 */
@InternalHttpApi
@ExperimentalHttpApi
public class HttpCall<H : ReceivedHead>(
    private val kind: String,
    private val head: RequestHead,
    private val content: MessageContent,
    private val reply: Reply<Any>,
    private val send: (RequestHead, MessageContent, ResponseEvents<H>) -> Any,
    private val hiding: FieldHiding = FieldHiding.Off,
) : Op() {
    override fun save(into: CallBuilder): Unit = HttpCalls.describe(into, kind, head, content !== MessageContent.None, hiding)

    override fun run(now: Nanos) {
        val _ = send(head, content, AnsweredBy<H> { text -> val _ = reply.ok(text) })
    }

    override fun settled(outcome: OpResult): Unit = Unit

    override fun ended(end: Failure) {
        val _ = reply.failed(end)
    }
}
