@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.h1

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.FieldHiding
import com.ditchoom.http.HttpCall
import com.ditchoom.http.HttpCalls
import com.ditchoom.http.HttpWatch
import com.ditchoom.http.MessageContent
import com.ditchoom.http.RecordedRequest
import com.ditchoom.http.ReplayedContent
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.BytesEncoding
import com.ditchoom.sansio.CallParts
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.Protocol
import com.ditchoom.sansio.ProtocolSession
import com.ditchoom.sansio.Reply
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
    /** Where the fields of the requests a replay repeats come from; nobody gives them back. The replayed content comes from the recording. */
    private val heads: BufferFactory,
    /** Whether the connection tells facts ([Http1]), and as which link. */
    watch: HttpWatch = HttpWatch.Off,
    /** What its recording has in the place of secret fields; a replay needs none, its recording says it already. */
    public val hiding: FieldHiding = FieldHiding.Off,
) : ProtocolSession {
    /** The connection's machine. */
    public val client: H1Client = H1Client(settings, watch, hiding)

    override val limits: Limits get() = Limits.Default.withMaxInFlightOps(1)

    override fun machine(
        session: Session,
        link: LinkAttempt,
    ): Machine = client

    override fun verdict(end: Failure): Failure = client.verdict(end)

    override fun replay(
        call: CallParts,
        reply: Reply<Any>,
    ): Op {
        val request = HttpCalls.read(call, heads)
        return HttpCall(Http1Protocol.SEND, request.head, content(request, call), reply, client::send, hiding)
    }

    private fun content(
        request: RecordedRequest,
        call: CallParts,
    ): MessageContent = if (request.hasContent != 0) ReplayedContent(call.upload) else MessageContent.None
}
