@file:OptIn(ExperimentalSansIoApi::class, InternalHttpApi::class)

package com.ditchoom.http.h1

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.FieldHiding
import com.ditchoom.http.HttpCall
import com.ditchoom.http.HttpCalls
import com.ditchoom.http.HttpWatch
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.MessageContent
import com.ditchoom.http.RecordedRequest
import com.ditchoom.http.ReplayedContent
import com.ditchoom.http.RequestHead
import com.ditchoom.http.ResponseEvents
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.BytesEncoding
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.CallParts
import com.ditchoom.sansio.CloseAsker
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.Protocol
import com.ditchoom.sansio.ProtocolSession
import com.ditchoom.sansio.Reply
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session

/**
 * HTTP/1.1 client connections as a sans-io [Protocol]: each session is one connection, an [H1Client] with [settings], and a
 * recorded request is sent again on it. A recording of these connections (`withReplay`) is played on the test kit with this:
 *
 * ```
 * replayTest(file, Http1Protocol(memory)) { played -> played.assertSameAsRecorded() }
 * ```
 *
 * What is replayed is each connection's machine, not the pool above it: the recording holds the bytes each connection read and
 * wrote and the requests sent on it, so a change in the connection's parsing or framing shows as the first difference; a change
 * in how the pool picks a connection does not.
 */
@ExperimentalHttpApi
public class Http1Protocol(
    private val memory: BufferFactory,
    private val settings: H1Settings = H1Settings.Default,
    /** Where the fields of the requests a replay repeats come from; nobody gives them back, so a factory that counts leaks is not meant for them. */
    private val heads: BufferFactory = memory,
    /** Whether each connection tells facts ([Http1]): every connection of the protocol shares the one link name in it. */
    private val watch: HttpWatch = HttpWatch.Off,
) : Protocol(NAME) {
    override val bytesEncoding: BytesEncoding get() = BytesEncoding.Plain

    override fun newSession(onMessage: (Any) -> Unit): ProtocolSession = Http1Session(settings, heads, watch)

    public companion object {
        /** The call kind of a request this protocol sends, as it is recorded. */
        public const val SEND: String = "h1.send"
        internal const val GOODBYE: String = "h1.goodbye"
        internal const val NAME: String = "http1-client/1"
    }
}

/**
 * One HTTP/1.1 connection of [Http1Protocol]: one request in flight, no reconnect, and an [H1Client] that tells a caller why a
 * connection failed. The pooled client and a replay use this same class, so what a live call is told and what a replay is
 * told cannot differ.
 */
@ExperimentalHttpApi
public class Http1Session(
    settings: H1Settings,
    /**
     * Where the fields of the requests a replay repeats come from, and where a request head larger than a link's output room is built; nobody
     * gives the fields back. The replayed content comes from the recording.
     */
    private val heads: BufferFactory,
    /** Whether the connection tells facts ([Http1]), and as which link. */
    watch: HttpWatch = HttpWatch.Off,
    /** What its recording has in the place of secret fields; a replay needs none, its recording says it already. */
    public val hiding: FieldHiding = FieldHiding.Off,
) : ProtocolSession {
    private val machine = H1Client(settings, heads, watch, hiding)

    /** What the operations of this connection run on. Its goodbye is an operation too ([goodbye]), so its recording has it. */
    public val client: H1Calls get() = machine

    /** The operation that closes the connection in order ([H1Client.close]) for [by], to be reserved in [session]. */
    @InternalHttpApi
    public fun goodbye(
        session: Session,
        by: CloseAsker,
    ): Http1Goodbye = Http1Goodbye(session, machine, by)

    override val limits: Limits get() = Limits.Default.withMaxInFlightOps(1)

    override fun machine(
        session: Session,
        link: LinkAttempt,
    ): Machine = machine

    override fun verdict(end: Failure): Failure = machine.verdict(end)

    override fun replay(
        call: CallParts,
        reply: Reply<Any>,
    ): Op {
        if (call.kind == Http1Protocol.GOODBYE) return RepeatedGoodbye(machine, reply)
        val request = HttpCalls.read(call, heads)
        return HttpCall(Http1Protocol.SEND, request.head, content(request, call), reply, client::send, hiding)
    }

    private fun content(
        request: RecordedRequest,
        call: CallParts,
    ): MessageContent = if (request.hasContent != 0) ReplayedContent(call.upload) else MessageContent.None
}

/** What the operations of a recorded HTTP/1.1 connection ([Http1Session]) do on its machine, and what they may ask it. */
@ExperimentalHttpApi
@SubclassOptInRequired(InternalHttpApi::class)
public interface H1Calls {
    /** As [H1Client.send]: from an operation's `run`, which its recording has. */
    public fun send(
        request: RequestHead,
        content: MessageContent,
        events: ResponseEvents<ReceivedResponse>,
    ): Begun

    /** As [H1Client.readiness]. */
    public fun readiness(): Begun

    /** As [H1Client.requestHeadSent]. */
    public fun requestHeadSent(): Boolean

    /** As [H1Client.responseBegan]. */
    public fun responseBegan(): Boolean

    /** As [H1Client.requestContentSent]. */
    public fun requestContentSent(): Long

    /** As [H1Client.verdict]. */
    public fun verdict(link: Failure): Failure
}

/** The goodbye of one connection, run on its lane: the machine closes in order, then the place is free. */
@InternalHttpApi
@ExperimentalHttpApi
public class Http1Goodbye internal constructor(
    private val session: Session,
    private val machine: H1Client,
    private val by: CloseAsker,
) : Op() {
    private var seq = Seq(0)

    /** It has place [seq]: the lane is to run it. */
    public fun submitted(seq: Seq) {
        this.seq = seq
        session.submit(seq).let { }
    }

    override fun run(now: Nanos) {
        machine.close(by)
        session.settle(seq, OpResult(0)).let { }
    }

    override fun settled(outcome: OpResult): Unit = Unit

    override fun ended(end: Failure): Unit = Unit

    override fun save(into: CallBuilder) {
        into.kind(Http1Protocol.GOODBYE)
    }
}

/** A recorded goodbye on the machine of a replay. */
private class RepeatedGoodbye(
    private val machine: H1Client,
    private val reply: Reply<Any>,
) : Op() {
    override fun run(now: Nanos) {
        machine.close()
        reply.ok("closed").let { }
    }

    override fun settled(outcome: OpResult) = Unit

    override fun ended(end: Failure) {
        reply.failed(end).let { }
    }

    override fun save(into: CallBuilder) {
        into.kind(Http1Protocol.GOODBYE)
    }
}
