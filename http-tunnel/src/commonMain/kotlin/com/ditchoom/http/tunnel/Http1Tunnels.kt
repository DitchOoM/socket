@file:OptIn(
    com.ditchoom.sansio.InternalSansIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.buffer.InternalBufferApi::class,
)

package com.ditchoom.http.tunnel

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.FieldList
import com.ditchoom.http.FieldNames
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.ResponseEvents
import com.ditchoom.http.h1.Begun
import com.ditchoom.http.h1.H1Client
import com.ditchoom.http.h1.H1Settings
import com.ditchoom.http.h1.ReceivedResponse
import com.ditchoom.http.nameIs
import com.ditchoom.http.valueText
import com.ditchoom.io.Begins
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.WorkEnd
import com.ditchoom.io.pipe.StreamEnder
import com.ditchoom.io.pipe.TunnelPipe
import com.ditchoom.io.startOwed
import com.ditchoom.io.within
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.asEnd
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * HTTP/1.1 tunnels over [transport]: each [open] dials its own connection (a tunnel is the whole connection from the switch on),
 * sends the request, and answers when the head comes back. An `Upgrade` takes a 101 that names the protocol asked for (RFC 9110
 * section 7.8); a `CONNECT` takes any 2xx (section 9.3.6); anything else is [TunnelRefusal.Declined] with the server's head.
 *
 * Once the request is on its way the answer has [answerWait] in all, 15 seconds by default, whatever interim answers or parts of a head come
 * meanwhile; then the open is [TunnelRefusal.Unavailable] with a [DeadlinePassed] and the connection is reset. It is a wait of its own:
 * connecting has the transport's bound, and one does not follow the other. A proxy that dials for a long time before it answers a `CONNECT` needs
 * more; [Deadline.UntilClosed] waits for as long as the connection is open.
 *
 * The connection runs in [scope] for as long as the tunnel lives. Half-close: [TunnelStream.closeWrite] is the connection's FIN,
 * which a TCP peer may keep reading after; a peer that closes on seeing it ends the tunnel, and HTTP/1.1 has no way to say "I am
 * done sending, keep your bytes coming" beyond that. There is no reset of one direction: [TunnelStream.abort] resets the connection.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
public class Http1Tunnels(
    private val transport: Transport,
    private val scope: CoroutineScope,
    private val settings: H1Settings = H1Settings.Default,
    private val answerWait: Deadline = ANSWER_WAIT,
) : TunnelOpener {
    override suspend fun open(request: TunnelRequest): TunnelOpen {
        val answer = CompletableDeferred<TunnelOpen>()
        val asked = CompletableDeferred<Unit>()
        val pipe = TunnelPipe(transport.memory, transport.clock, Int.MAX_VALUE)
        val head = headOf(request)
        val machines = Http1Machines(settings, head, request, pipe, answer, asked, transport.memory, scope)
        val session = Session(machines, Limits.Default, Reconnect.Never)
        machines.session = session
        var last: Failure = End.WeClosed(EndCode.None)
        val running =
            scope.startOwed(begins = Begins.WhileActive, work = { last = session.runOn(transport).last }) { how ->
                // The link is over, or never was: whoever still waits is answered, and the stream's ends are told.
                val end = if (how is WorkEnd.Threw) End.Threw(how.thrown) else last
                pipe.readsEnded(end.asEnd())
                val opened = answer.isCompleted && answer.getCompleted() is TunnelOpen.Opened
                answer.complete(TunnelOpen.Refused(TunnelRefusal.Unavailable(end)))
                asked.complete(Unit)
                // An opened stream's reader still has what arrived to read: it is the stream's to release.
                if (!opened) pipe.release()
            }
        // The pipe is this call's until its caller has the stream: from then on what arrived is the stream's to release.
        return try {
            asked.await()
            val opened =
                transport.clock.within(answerWait.toDuration(), elapsed = {
                    // The answer that came in the same moment is the answer; one that comes later finds this in its place.
                    val late = TunnelOpen.Refused(TunnelRefusal.Unavailable(DeadlinePassed(0)))
                    if (answer.complete(late)) {
                        session.close(Duration.ZERO, EndCode.None)
                        running.cancel()
                    }
                    answer.getCompleted()
                }) { answer.await() }
            opened.also { if (it !is TunnelOpen.Opened) pipe.release() }
        } catch (cancelled: CancellationException) {
            // An answer that came already is nobody's, and one that comes later finds this in its place ([refused]).
            val left = TunnelOpen.Refused(TunnelRefusal.Unavailable(End.WeClosed(EndCode.None)))
            if (!answer.complete(left)) answer.getCompleted().giveBackHead()
            session.close(Duration.ZERO, EndCode.None)
            running.cancel()
            pipe.release()
            throw cancelled
        }
    }

    override suspend fun close() = Unit

    private fun headOf(request: TunnelRequest): RequestHead {
        val fields = FieldList(BufferFactory.managed())
        fields.add(FieldNames.Host, request.authority.text)
        return when (request) {
            is TunnelRequest.Connect -> RequestHead(Method.Connect, RequestTarget(request.authority.text), HttpVersion.Http11, fields)
            is TunnelRequest.Upgrade -> {
                fields.add(FieldNames.Connection, "Upgrade")
                fields.add(FieldNames.Upgrade, request.protocol.text)
                val extra = request.fields
                for (i in 0 until extra.size) fields.add(extra.name(i), extra.valueText(i))
                RequestHead(Method.Get, request.path, HttpVersion.Http11, fields)
            }
        }
    }
}

/** How long an opener waits for the answer to a tunnel it asked for, in all, when it is told nothing else: the figure `:http3` has for a CONNECT. */
internal val ANSWER_WAIT: Deadline = Deadline.Within(15.seconds)

/** The session's machine for one HTTP/1.1 tunnel. */
@ExperimentalHttpApi
@ExperimentalIoApi
internal class Http1Machines(
    private val settings: H1Settings,
    private val head: RequestHead,
    private val request: TunnelRequest,
    private val pipe: TunnelPipe,
    private val answer: CompletableDeferred<TunnelOpen>,
    private val asked: CompletableDeferred<Unit>,
    private val memory: BufferFactory,
    private val scope: CoroutineScope,
) : MachineFactory {
    lateinit var session: Session

    override fun machine(
        session: Session,
        link: LinkAttempt,
    ): Machine {
        pipe.wakeWith(session.laneWake)
        return Http1TunnelMachine(settings, head, request, pipe, answer, asked, memory, session, scope)
    }

    override fun verdict(end: Failure): Failure = end
}

/**
 * [H1Client] with the one exchange of a tunnel begun on it, and a machine above it that carries the tunnel's bytes. The client
 * hands every byte after the switch to [Tunnelled]; before it, it is an ordinary exchange.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
internal class Http1TunnelMachine(
    settings: H1Settings,
    private val head: RequestHead,
    private val request: TunnelRequest,
    private val pipe: TunnelPipe,
    private val answer: CompletableDeferred<TunnelOpen>,
    /** Completed as the request goes out: the wait for its answer begins. */
    private val asked: CompletableDeferred<Unit>,
    private val memory: BufferFactory,
    private val session: Session,
    private val scope: CoroutineScope,
) : Machine {
    private val client = H1Client(settings)
    private val above = Tunnelled(pipe)
    private var begun = false
    private var abortOwed = false

    private val events =
        object : ResponseEvents<ReceivedResponse> {
            override fun head(response: ReceivedResponse) {
                val status = response.status
                val switching =
                    when (request) {
                        is TunnelRequest.Connect -> status.code in 200..299
                        is TunnelRequest.Upgrade -> status.code == 101
                    }
                if (!switching) {
                    if (status.code >= 200) {
                        refused(TunnelRefusal.Declined(response.toHead(memory)))
                        // The exchange is answered and this connection has nothing more to carry.
                        abortOwed = true
                    }
                    return
                }
                if (request is TunnelRequest.Upgrade && !names(response.fields, request.protocol.text)) {
                    refused(TunnelRefusal.WrongProtocol(response.toHead(memory)))
                    abortOwed = true
                    return
                }
                answer.complete(TunnelOpen.Opened(PipeStream(pipe, Http1Ender(session), scope, Deadline.UntilClosed)))
            }

            override fun piece(content: ByteSegments) = content.close()

            override fun ended(
                end: End,
                trailers: Fields,
            ) = Unit
        }

    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want = client.onBytes(input, mark, now)

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next {
        if (abortOwed) return Next.abort(EndCode.None)
        if (!begun) {
            begun = true
            if (client.upgrade(head, MessageContent.None, events, above) != Begun.Started) abortOwed = true
            asked.complete(Unit)
        }
        return client.onFlush(out, now)
    }

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) = client.onEnd(end, now)

    /** Answers the open with [why]; its caller may have left, and the head is given back then. */
    private fun refused(why: TunnelRefusal) {
        val refusal = TunnelOpen.Refused(why)
        if (!answer.complete(refusal)) refusal.giveBackHead()
    }

    // RFC 9110 section 7.8: the Upgrade field of the 101 lists what the server switched to.
    private fun names(
        fields: com.ditchoom.http.NamedFields,
        protocol: String,
    ): Boolean {
        for (i in 0 until fields.size) {
            if (!fields.nameIs(i, FieldNames.Upgrade)) continue
            for (candidate in fields.valueText(i).split(',')) if (candidate.trim().equals(protocol, ignoreCase = true)) return true
        }
        return false
    }
}

/** The machine above the HTTP/1.1 client: the tunnel's bytes, in and out. */
@ExperimentalHttpApi
@ExperimentalIoApi
internal class Tunnelled(
    private val pipe: TunnelPipe,
) : Machine {
    // The lent segments the link had no room for (their handle), offered again at the next flush.
    private var held = TunnelPipe.NONE
    private var finished = false

    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want {
        val n = input.bytes.remaining()
        if (n > 0) pipe.deliver(input.keepForReader(n))
        if (mark == Mark.Finished) pipe.readsEnded(End.PeerFinished)
        return Want.More
    }

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next {
        while (!finished) {
            val step = if (held != TunnelPipe.NONE) held else pipe.takeOutbound()
            held = TunnelPipe.NONE
            when (step) {
                TunnelPipe.NONE -> return Next.Idle
                TunnelPipe.FINISH -> {
                    out.cut(Mark.Finished)
                    finished = true
                }
                else ->
                    if (out.link(byteSegmentsOf(step), Mark.None) == Put.Full) {
                        held = step
                        return Next.Idle
                    }
            }
        }
        return Next.Idle
    }

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) {
        if (held != TunnelPipe.NONE) byteSegmentsOf(held).close()
        held = TunnelPipe.NONE
        pipe.readsEnded(end.asEnd())
        pipe.endWrites(end.asEnd())
    }
}

/** HTTP/1.1: closing waits a moment for the peer's FIN, then the connection goes; aborting resets it. */
internal class Http1Ender(
    private val session: Session,
) : StreamEnder {
    override fun closed() = session.close(GOODBYE, EndCode.None)

    override fun aborted() = session.close(Duration.ZERO, EndCode.None)

    private companion object {
        val GOODBYE = 1.seconds
    }
}

/** Nobody hears this answer: the memory of the head it carries goes back. */
@ExperimentalHttpApi
@ExperimentalIoApi
private fun TunnelOpen.giveBackHead() {
    if (this !is TunnelOpen.Refused) return
    val fields =
        when (val refusal = why) {
            is TunnelRefusal.Declined -> refusal.head.fields
            is TunnelRefusal.WrongProtocol -> refusal.head.fields
            else -> return
        }
    if (fields is FieldList) fields.release()
}
