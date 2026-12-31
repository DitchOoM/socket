@file:OptIn(
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
)

package com.ditchoom.http.tunnel

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.ExtendedConnectNotEnabled
import com.ditchoom.http.FieldList
import com.ditchoom.http.NotProcessed
import com.ditchoom.http.Origin
import com.ditchoom.http.OriginParse
import com.ditchoom.http.RequestNotSent
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.client.HttpBusy
import com.ditchoom.http.h2.ExtendedConnect
import com.ditchoom.http.h2.H2Code
import com.ditchoom.http.h2.H2Settings
import com.ditchoom.http.h2.H2StreamCode
import com.ditchoom.http.h2.client.Http2Connection
import com.ditchoom.http.h2.client.Http2NotOpened
import com.ditchoom.http.h2.client.Http2Options
import com.ditchoom.http.h2.client.Http2Response
import com.ditchoom.http.h2.client.Http2Tunnel
import com.ditchoom.http.h2.client.connectHttp2
import com.ditchoom.io.Begins
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.ScopedSends
import com.ditchoom.io.ownWork
import com.ditchoom.io.startOwed
import com.ditchoom.outcome.Busy
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.Transport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Shutdown
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlin.concurrent.atomics.AtomicReference
import kotlin.coroutines.ContinuationInterceptor
import kotlin.time.Duration.Companion.seconds

/**
 * HTTP/2 tunnels over one [Http2Connection]: extended CONNECT streams (RFC 8441), on the same connection that carries requests.
 * Made over a [Transport], the connection is dialled by the first [open] and shared by every tunnel after it, until it ends: the open that finds it
 * ended dials another; made over a connection,
 * that connection is used as it is, and ends with its owner. Each tunnel is one stream, so one ending never touches another. Nothing
 * is sent for a tunnel before the server's SETTINGS were read; a server that did not enable the method answers
 * [TunnelRefusal.ExtendedConnectNotEnabled] (RFC 8441 section 3). A tunnel that finds every stream the connection may run in use
 * waits for one, at most the connection's slot wait, then answers [TunnelRefusal.Busy].
 *
 * Once the stream is open the server's answer has the opener's `answerWait` in all, 15 seconds by default, whatever interim answers or parts of a head
 * come meanwhile; then the open is [TunnelRefusal.Unavailable] with a [com.ditchoom.outcome.DeadlinePassed] and the stream is reset. It is a wait of
 * its own: it follows neither the transport's bound of connecting nor the connection's `readPolicy`. [Deadline.UntilClosed] waits for as long as
 * the connection is open.
 *
 * A tunnel's bytes are DATA frames in each direction under the stream's flow control. [TunnelStream.closeWrite] is END_STREAM
 * (the peer's bytes keep coming), the peer's END_STREAM is `End.PeerFinished` on a read, and a RST_STREAM either way ends both
 * directions ([TunnelStream.abort] is RST_STREAM(CANCEL); an [H2PipeStream] resets with any
 * [H2StreamCode], [H2PipeStream.reset]).
 */
@ExperimentalHttpApi
@ExperimentalIoApi
public class Http2Tunnels private constructor(
    private val source: Source,
    private val scope: CoroutineScope,
    private val answerWait: Deadline,
) : TunnelOpener {
    /**
     * Tunnels over a connection this opener dials on [transport] at the first [open]. [policy] is how long a tunnel's writes wait for
     * the peer's flow-control window, and the bound of a graceful close's goodbye (at most five seconds): a write that waits longer
     * answers [com.ditchoom.outcome.DeadlinePassed], and a peer that does not end its direction within the goodbye has its stream
     * reset and the reads end `End.Lost(LossKind.EndUnconfirmed)`. [answerWait] is how long the server's answer to a tunnel may take, in all.
     * The connection is pumped where [scope] runs.
     */
    public constructor(
        transport: Transport,
        scope: CoroutineScope,
        settings: H2Settings = H2Settings.Default,
        policy: Deadline = Deadline.UntilClosed,
        answerWait: Deadline = ANSWER_WAIT,
    ) : this(
        Source.Dials(
            transport,
            Http2Options.Default
                .withSettings(settings)
                .withWritePolicy(policy)
                .withDispatcher(pumpedBy(scope)),
            ConnectionScope(scope),
        ),
        scope,
        answerWait,
    )

    /**
     * Tunnels over [connection], next to whatever else it carries. The connection is its owner's: [close] leaves it running. A
     * tunnel's writes and goodbye are bounded by the connection's write policy, and [answerWait] is how long the server's answer to a tunnel
     * may take, in all.
     */
    public constructor(
        connection: Http2Connection,
        scope: CoroutineScope,
        answerWait: Deadline = ANSWER_WAIT,
    ) : this(Source.Given(connection), scope, answerWait)

    override suspend fun open(request: TunnelRequest): TunnelOpen {
        if (request !is TunnelRequest.Upgrade) return TunnelOpen.Refused(TunnelRefusal.NotSupported)
        val connect = ExtendedConnect(request.protocol, request.scheme, request.authority, request.path, request.fields)
        var connection = source.connection(request, scope).orReturn { return TunnelOpen.Refused(refusalOf(it)) }
        var asked = connection.tunnel(connect)
        // An end before the request left is a NotProcessed (or the client's own close): the tunnel may go on another connection.
        val isUnsent = asked.fold({ false }, { it is NotProcessed || it === RequestNotSent.ClientClosed })
        if (isUnsent && source.isOver(connection)) {
            // The connection had ended or takes no more, and nothing was sent on it for this tunnel: another one may carry it, asked for once.
            connection = source.connection(request, scope).orReturn { return TunnelOpen.Refused(refusalOf(it)) }
            asked = connection.tunnel(connect)
        }
        val tunnel = asked.orReturn { return TunnelOpen.Refused(refusalOf(it)) }
        val answer =
            try {
                connection.answerTo(tunnel, answerWait)
            } catch (cancelled: CancellationException) {
                // The caller gave up waiting for the answer: the stream is reset if it opened, and let go.
                tunnel.reset(H2StreamCode(H2Code.Cancel))
                tunnel.close()
                throw cancelled
            }
        val response =
            answer.orReturn { why ->
                tunnel.close()
                return TunnelOpen.Refused(TunnelRefusal.Unavailable(why))
            }
        // RFC 8441 section 4: a 2xx opens the tunnel; any other final status is the server's refusal.
        if (response.head.status.code in 200..299) return TunnelOpen.Opened(H2PipeStream(tunnel, response, scope))
        val declined = declinedBy(response, connection)
        response.close()
        return TunnelOpen.Refused(TunnelRefusal.Declined(declined))
    }

    override suspend fun close() {
        source.close()
    }

    private fun refusalOf(failure: Failure): TunnelRefusal =
        when {
            failure === ExtendedConnectNotEnabled -> TunnelRefusal.ExtendedConnectNotEnabled
            failure is RequestNotSent.AllBusy && failure.what == HttpBusy.Streams -> TunnelRefusal.Busy
            else -> TunnelRefusal.Unavailable(failure)
        }

    // The refusal's head outlives the response, so it is a copy (the response's own is valid until it is closed).
    private fun declinedBy(
        response: Http2Response,
        connection: Http2Connection,
    ): ResponseHead {
        val fields = FieldList(connection.memory)
        val head = response.head
        for (i in 0 until head.fields.size) fields.addBinary(head.fields.name(i), head.fields.value(i))
        return ResponseHead(head.status, head.version, fields)
    }

    /** Where the connection comes from: dialled at the first open, or given. */
    private sealed interface Source {
        suspend fun connection(
            request: TunnelRequest.Upgrade,
            scope: CoroutineScope,
        ): Outcome<Http2Connection, Http2NotOpened>

        /** [connection] has ended: whether this source has another one to give. */
        fun isOver(connection: Http2Connection): Boolean

        suspend fun close()

        class Given(
            private val connection: Http2Connection,
        ) : Source {
            override suspend fun connection(
                request: TunnelRequest.Upgrade,
                scope: CoroutineScope,
            ): Outcome<Http2Connection, Http2NotOpened> = Outcome.ok(connection)

            override fun isOver(connection: Http2Connection): Boolean = false

            override suspend fun close() = Unit
        }

        class Dials(
            private val transport: Transport,
            private val options: Http2Options,
            private val owner: ConnectionScope,
        ) : Source {
            private val dial = AtomicReference<Dial>(Dial.Not)

            /** Answers every open that waits for [started]. A dial that failed is nobody's after them: the next open dials again. */
            private fun settle(
                started: Dial.Started,
                came: Outcome<Http2Connection, Http2NotOpened>,
            ) {
                // The end of the work after its dial was answered: that connection is served from here on.
                if (started.answer.isCompleted) return
                came.fold({ }, { dial.compareAndSet(started, Dial.Not).let { } })
                started.answer.complete(came).let { }
            }

            override suspend fun connection(
                request: TunnelRequest.Upgrade,
                scope: CoroutineScope,
            ): Outcome<Http2Connection, Http2NotOpened> {
                while (true) {
                    when (val now = dial.load()) {
                        is Dial.Started -> return now.answer.await()
                        Dial.Not -> {
                            val answer = CompletableDeferred<Outcome<Http2Connection, Http2NotOpened>>()
                            val started = Dial.Started(answer)
                            if (!dial.compareAndSet(now, started)) continue
                            val origin =
                                when (val parsed = Origin.parse("${request.scheme.text}://${request.authority.text}")) {
                                    is OriginParse.Parsed -> parsed.origin
                                    is OriginParse.Invalid -> {
                                        settle(started, Outcome.failed(Http2NotOpened.ConnectionEnded(End.Lost(LossKind.Other))))
                                        return answer.await()
                                    }
                                }
                            // The dial is every opener's: one that leaves does not end it, and its scope's end answers them all.
                            scope.startOwed(begins = Begins.WhileActive, work = {
                                settle(
                                    started,
                                    try {
                                        owner.connectHttp2(transport, origin, options)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (t: Throwable) {
                                        Outcome.failed(Http2NotOpened.ConnectionEnded(End.Threw(t)))
                                    },
                                )
                            }) { settle(started, Outcome.failed(Http2NotOpened.ConnectionEnded(End.WeClosed(EndCode.None)))) }
                            return answer.await()
                        }
                    }
                }
            }

            override fun isOver(connection: Http2Connection): Boolean {
                val now = dial.load()
                // Another open found it ended first, and dials or has dialled since: that connection is this one's too.
                if (now is Dial.Started && now.has(connection)) dial.compareAndSet(now, Dial.Not).let { }
                return true
            }

            override suspend fun close() {
                owner.shutdown(Shutdown.Graceful(GOODBYE)).let { }
            }
        }
    }

    private sealed interface Dial {
        object Not : Dial

        class Started(
            val answer: CompletableDeferred<Outcome<Http2Connection, Http2NotOpened>>,
        ) : Dial {
            @OptIn(ExperimentalCoroutinesApi::class)
            fun has(connection: Http2Connection): Boolean =
                answer.isCompleted && answer.getCompleted().fold({ it === connection }, { false })
        }
    }

    private companion object {
        val GOODBYE = 1.seconds
    }
}

/**
 * An HTTP/2 tunnel's stream: a [TunnelStream] that also resets its stream with a code. It is NOT a
 * [com.ditchoom.io.ResettableSendStream]: that contract leaves the other direction alone, and RST_STREAM ends both (RFC 9113
 * sections 5.1 and 6.4), so [reset] lives here, on the stream. Its reads and sends are the connection's stream's own: a piece is read
 * in place and a write is lent as it is.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
public class H2PipeStream internal constructor(
    private val tunnel: Http2Tunnel,
    private val response: Http2Response,
    private val scope: CoroutineScope,
) : TunnelStream {
    override val readPolicy: Deadline = Deadline.UntilClosed
    override val writePolicy: Deadline get() = tunnel.body.writePolicy

    @com.ditchoom.io.InternalIoApi
    override val scopedReads: ScopedReads get() = response.body.scopedReads

    @com.ditchoom.io.InternalIoApi
    override val scopedSends: ScopedSends get() = tunnel.body.scopedSends

    override suspend fun closeWrite(): Outcome<Unit, TransferFailed> = tunnel.body.closeWrite()

    /** Says our finish and returns; the goodbye then runs in the opener's scope, bounded by the write policy and five seconds. */
    override suspend fun close() {
        orAborted { tunnel.body.closeWrite().fold({ }, { }) }
        val bound = goodbyeLimit(writePolicy)
        // However the goodbye ends the tunnel is released; once more does nothing.
        scope.startOwed(begins = Begins.WhileActive, work = { tunnel.goodbye(bound).let { } }) { tunnel.close() }
    }

    override fun abort() = tunnel.close()

    /**
     * RST_STREAM([code]): BOTH directions end at once. The peer's reads end `End.PeerReset(code)`, our writes fail and our reads
     * end `End.WeReset(code)`. Never suspends. Idempotent: the first end wins.
     */
    public fun reset(code: H2StreamCode) = tunnel.reset(code)
}

// Where the opener's scope runs, so a connection it dials is pumped there (a test scope keeps its virtual time); a scope with no
// dispatcher of its own pumps on the default one.
private fun pumpedBy(scope: CoroutineScope): CoroutineDispatcher =
    when (val running = scope.coroutineContext[ContinuationInterceptor]) {
        is CoroutineDispatcher -> running
        else -> ownWork
    }
