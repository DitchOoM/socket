@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.h3.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.http.Status
import com.ditchoom.http.h3.H3Role
import com.ditchoom.http.h3.H3Stream
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.Http3StreamException
import com.ditchoom.http.h3.Http3StreamReader
import com.ditchoom.http.h3.Http3TransportException
import com.ditchoom.http.h3.Http3TransportFailure
import com.ditchoom.http.h3.Http3Violation
import com.ditchoom.http.h3.QpackHeaderField
import com.ditchoom.http.h3.ResetWhy
import com.ditchoom.http.h3.StreamFrames
import com.ditchoom.http.h3.Waiting
import com.ditchoom.http.h3.WaitingFor
import com.ditchoom.http.h3.fieldsOfSection
import com.ditchoom.http.h3.resetQuietly
import com.ditchoom.http.h3.toQpack
import com.ditchoom.http.h3.webtransport.LinkDatagrams
import com.ditchoom.http.h3.webtransport.PeerTransportSeen
import com.ditchoom.http.h3.webtransport.SessionAdmit
import com.ditchoom.http.h3.webtransport.SessionDatagrams
import com.ditchoom.http.h3.webtransport.SessionNotSent
import com.ditchoom.http.h3.webtransport.SessionOpened
import com.ditchoom.http.h3.webtransport.SessionRejected
import com.ditchoom.http.h3.webtransport.SettingsSender
import com.ditchoom.http.h3.webtransport.SubprotocolEncoding
import com.ditchoom.http.h3.webtransport.WebTransportAdvertisement
import com.ditchoom.http.h3.webtransport.WebTransportBlockRun
import com.ditchoom.http.h3.webtransport.WebTransportConnect
import com.ditchoom.http.h3.webtransport.WebTransportConnectFailure
import com.ditchoom.http.h3.webtransport.WebTransportEndpoint
import com.ditchoom.http.h3.webtransport.WebTransportFacts
import com.ditchoom.http.h3.webtransport.WebTransportPeerSupport
import com.ditchoom.http.h3.webtransport.WebTransportRefusal
import com.ditchoom.http.h3.webtransport.WebTransportRequest
import com.ditchoom.http.h3.webtransport.WebTransportRequirement
import com.ditchoom.http.h3.webtransport.WebTransportSession
import com.ditchoom.http.h3.webtransport.WebTransportSessionControl
import com.ditchoom.http.h3.webtransport.WebTransportSessionCore
import com.ditchoom.http.h3.webtransport.WebTransportSessionId
import com.ditchoom.http.h3.webtransport.WebTransportSubprotocolResolution
import com.ditchoom.http.h3.webtransport.WebTransportSubprotocols
import com.ditchoom.http.h3.webtransport.WebTransportVersion
import com.ditchoom.http.h3.webtransport.WebTransportWire
import com.ditchoom.http.h3.webtransport.handOverBoth
import com.ditchoom.http.h3.webtransport.run
import com.ditchoom.http.h3.webtransport.tell
import com.ditchoom.http.tell
import com.ditchoom.io.Begins
import com.ditchoom.io.startOwed
import com.ditchoom.sansio.Where
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlin.time.Duration

/** What waiting for the server's SETTINGS came to. */
internal sealed interface PeerSettingsSeen {
    class Got(
        val settings: Http3Settings,
    ) : PeerSettingsSeen

    data object DeadlinePassed : PeerSettingsSeen

    data object ConnectionEnded : PeerSettingsSeen
}

/** A CONNECT's final response head: its status and its fields other than pseudo-headers. */
internal class ConnectHead(
    val status: Int,
    val headers: List<QpackHeaderField>,
)

/** A client's WebTransport sessions on one connection, or none when the connection was made without them. */
internal sealed interface WebTransportClient {
    suspend fun <R> connect(
        request: WebTransportRequest,
        block: suspend (WebTransportSession) -> R,
    ): WebTransportConnect<R>

    suspend fun connect(
        request: WebTransportRequest,
        scope: CoroutineScope,
    ): WebTransportConnect<WebTransportSession>

    data object Off : WebTransportClient {
        override suspend fun <R> connect(
            request: WebTransportRequest,
            block: suspend (WebTransportSession) -> R,
        ): WebTransportConnect<R> = WebTransportConnect.Refused(WebTransportRefusal.NotEnabledLocally)

        override suspend fun connect(
            request: WebTransportRequest,
            scope: CoroutineScope,
        ): WebTransportConnect<WebTransportSession> = WebTransportConnect.Refused(WebTransportRefusal.NotEnabledLocally)
    }

    class On(
        private val connection: Http3Connection,
        private val endpoint: WebTransportEndpoint,
    ) : WebTransportClient {
        override suspend fun <R> connect(
            request: WebTransportRequest,
            block: suspend (WebTransportSession) -> R,
        ): WebTransportConnect<R> =
            when (val opened = establish(request)) {
                is Establish.NotEstablished -> opened.why
                is Establish.Open -> {
                    val run = WebTransportBlockRun<R>()
                    try {
                        opened.run { session -> run.run { block(session) } }
                    } finally {
                        // The app is done with the session (the block returned or threw, or the caller was cancelled).
                        opened.session.sweepStreams()
                    }
                    run.after { WebTransportConnect.Established(it, opened.session.facts) }
                }
            }

        override suspend fun connect(
            request: WebTransportRequest,
            scope: CoroutineScope,
        ): WebTransportConnect<WebTransportSession> =
            when (val opened = establish(request)) {
                is Establish.NotEstablished -> opened.why
                is Establish.Open -> {
                    // The session runs in the connection's scope until the caller closes it or the connection ends.
                    scope.startOwed(begins = Begins.Always, work = { opened.run { it.awaitEnd() }.let { } }) { }
                    WebTransportConnect.Established(opened.session, opened.session.facts)
                }
            }

        // Sends the CONNECT and reads its answer. A server that carries one session and still counts an earlier one answers
        // a CONNECT that raced that session's end with H3_REQUEST_REJECTED, which RFC 9114 §8.1 says is safe to send again:
        // it is sent again once every session this connection ended has put its end on the wire, up to MAX_REJECTED_RETRIES.
        private suspend fun establish(request: WebTransportRequest): Establish {
            var rejected = 0
            while (true) {
                val answered = attempt(request)
                if (!answered.wasRequestRejected()) return answered
                rejected++
                if (rejected > MAX_REJECTED_RETRIES) {
                    val limit = WebTransportConnectFailure.PeerSessionLimit(rejected)
                    connection.link.watch.tell { SessionRejected(it, limit) }
                    return failed(limit)
                }
                if (endpoint.sessions.finishingCount != 0) {
                    connection.link.watch.tell { Waiting(it, WaitingFor.EarlierSessionsEnding, Duration.INFINITE) }
                }
                endpoint.sessions.awaitNoneFinishing()
            }
        }

        // One CONNECT and its answer: the session, handed its stream but not yet run, or why there is none.
        private suspend fun attempt(request: WebTransportRequest): Establish {
            val settings =
                when (val seen = connection.awaitPeerSettings()) {
                    is PeerSettingsSeen.Got -> seen.settings
                    PeerSettingsSeen.DeadlinePassed -> return refuse(WebTransportRefusal.SettingsDeadlinePassed)
                    PeerSettingsSeen.ConnectionEnded -> return refuse(ended())
                }
            if (connection.goingAway) return refuse(WebTransportRefusal.ConnectionGoingAway)
            val seen =
                when (val seen = endpoint.peerTransport()) {
                    is PeerTransportSeen.Seen -> seen
                    is PeerTransportSeen.ConnectionEnded -> return refuse(WebTransportRefusal.ConnectionEnded(seen.room.end))
                }
            val version =
                when (val support = settings.webTransport(SettingsSender.Server, WebTransportEndpoint.LocalReliableReset, seen.transport)) {
                    is WebTransportPeerSupport.Supported -> support.version
                    is WebTransportPeerSupport.Lacking -> return refuse(WebTransportRefusal.PeerLacks(support.missing))
                    is WebTransportPeerSupport.Malformed -> {
                        connection.abortFor(support.violation)
                        return refuse(ended())
                    }
                }
            // Supported means the peer allowed datagrams, which is the connection's negotiated answer: the other arm names the same refusal.
            val carried =
                when (val datagrams = seen.datagrams) {
                    is LinkDatagrams.Negotiated -> datagrams
                    LinkDatagrams.NotNegotiated -> return refuse(
                        WebTransportRefusal.PeerLacks(setOf(WebTransportRequirement.TransportDatagrams)),
                    )
                }
            val open = endpoint.sessions.size.toUInt()
            if (open >= sessionLimit(settings)) return refuse(WebTransportRefusal.SessionLimit(open))
            val fields =
                when (val built = requestFields(request, version)) {
                    is RequestFields.Built -> built.fields
                    is RequestFields.Unencodable -> return refuse(WebTransportRefusal.SubprotocolUnencodable(built.name))
                }
            connection.checkRequestSendable(fields)
            val stream =
                try {
                    connection.openRequestStream()
                } catch (gone: Http3TransportException) {
                    return refuse(endedBy(gone.failure))
                }
            val core =
                when (val admitted = endpoint.sessions.admit(stream.streamId)) {
                    is SessionAdmit.Admitted -> admitted.session
                    SessionAdmit.OverLimit -> {
                        stream.resetQuietly(Http3ErrorCode.REQUEST_CANCELLED, ResetWhy.OverSessionLimit)
                        return refuse(WebTransportRefusal.SessionLimit(endpoint.sessions.size.toUInt()))
                    }
                    SessionAdmit.GoingAway -> {
                        stream.resetQuietly(Http3ErrorCode.REQUEST_CANCELLED, ResetWhy.Cancelled)
                        return refuse(WebTransportRefusal.ConnectionGoingAway)
                    }
                }
            // Registered before the CONNECT goes out: a datagram the server sends on answering it is already routed.
            val datagrams = endpoint.datagramsOf(core, carried, request.datagrams)
            return try {
                answer(request, version, stream, core, datagrams, fields)
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) {
                    stream.resetQuietly(Http3ErrorCode.REQUEST_CANCELLED, ResetWhy.Cancelled)
                    core.notEstablished(stream)
                }
                throw cancelled
            }
        }

        // Writes the CONNECT on [stream] and reads its answer.
        private suspend fun answer(
            request: WebTransportRequest,
            version: WebTransportVersion,
            stream: H3Stream,
            core: WebTransportSessionCore,
            datagrams: SessionDatagrams,
            fields: List<QpackHeaderField>,
        ): Establish {
            val reader = Http3StreamReader(stream, StreamFrames.Message)
            val head =
                try {
                    connection.writeRequestHead(stream, fields)
                    connection.readConnectHead(stream, reader, request.answerWait)
                } catch (violated: Http3StreamException) {
                    reader.release()
                    connection.reactToConnectError(stream, violated)
                    core.notEstablished(stream)
                    return fail(
                        stream,
                        when (val violation = violated.violation) {
                            is Http3Violation.StreamResetByPeer -> WebTransportConnectFailure.StreamReset(violation.resetCode)
                            else -> WebTransportConnectFailure.MalformedResponse(violation)
                        },
                    )
                } catch (gone: Http3TransportException) {
                    reader.release()
                    core.notEstablished(stream)
                    return fail(stream, failureOf(gone.failure, stream))
                } catch (late: TimeoutCancellationException) {
                    reader.release()
                    stream.resetQuietly(Http3ErrorCode.REQUEST_CANCELLED, ResetWhy.PeerStalled(request.answerWait.toDuration()))
                    core.notEstablished(stream)
                    return fail(stream, WebTransportConnectFailure.DeadlinePassed)
                } catch (cancelled: CancellationException) {
                    // Before the stream is reset, by who called this: the reader gives back what it holds of it.
                    reader.release()
                    throw cancelled
                }
            if (head.status !in 200..299) {
                reader.release()
                stream.resetQuietly(Http3ErrorCode.NO_ERROR, ResetWhy.ConnectNotEstablished)
                core.notEstablished(stream)
                return fail(
                    stream,
                    WebTransportConnectFailure.Rejected(Status(head.status), fieldsOfSection(BufferFactory.managed(), head.headers)),
                )
            }
            val subprotocol =
                when (val resolved = WebTransportSubprotocols.resolve(request.subprotocols, head.headers)) {
                    is WebTransportSubprotocolResolution.Agreed -> resolved.subprotocol
                    is WebTransportSubprotocolResolution.Mismatch -> {
                        reader.release()
                        stream.resetQuietly(WebTransportWire.WT_ALPN_ERROR, ResetWhy.SubprotocolMismatch)
                        core.notEstablished(stream)
                        return fail(stream, WebTransportConnectFailure.SubprotocolMismatch(resolved.answered))
                    }
                }
            reader.release()
            val raw = stream.handOverBoth()
            core.tell { SessionOpened(it, H3Role.Client, version, subprotocol) }
            val facts = WebTransportFacts(WebTransportSessionId(stream.streamId), version, subprotocol)
            val session = WebTransportSession(WebTransportSessionControl(core), facts, datagrams)
            return Establish.Open(session) { block -> core.run(raw, endpoint.link.pool, connection.config) { block(session) } }
        }

        // Sends nothing for [refusal], and tells the observer first.
        private fun refuse(refusal: WebTransportRefusal): Establish {
            connection.link.watch.tell { SessionNotSent(it, refusal) }
            return refused(refusal)
        }

        // The CONNECT on [stream] made no session, for [failure]; the observer is told first.
        private fun fail(
            stream: H3Stream,
            failure: WebTransportConnectFailure,
        ): Establish {
            connection.link.watch.tell { SessionRejected(Where.Stream(it, stream.streamId.id), failure) }
            return failed(failure)
        }

        // The fewer of this end's limit and the server's; a server that enabled sessions without stating a limit allows one.
        private fun sessionLimit(settings: Http3Settings): UInt =
            minOf(endpoint.sessionLimit, settings.wtMaxSessions.coerceIn(1L, UInt.MAX_VALUE.toLong()).toUInt())

        private suspend fun ended(): WebTransportRefusal = WebTransportRefusal.ConnectionEnded(connection.link.awaitEnd())

        private suspend fun endedBy(failure: Http3TransportFailure): WebTransportRefusal =
            when (failure) {
                is Http3TransportFailure.Gone.ConnectionEnded -> WebTransportRefusal.ConnectionEnded(failure.end)
                else -> ended()
            }

        private suspend fun failureOf(
            failure: Http3TransportFailure,
            stream: H3Stream,
        ): WebTransportConnectFailure =
            when (failure) {
                is Http3TransportFailure.Gone.ConnectionEnded -> WebTransportConnectFailure.ConnectionEnded(failure.end)
                is Http3TransportFailure.Gone.PeerStopped -> WebTransportConnectFailure.StreamReset(failure.code.value)
                is Http3TransportFailure.NotNow.ReadDeadlinePassed -> {
                    stream.resetQuietly(Http3ErrorCode.REQUEST_CANCELLED, ResetWhy.PeerStalled(failure.deadline))
                    WebTransportConnectFailure.DeadlinePassed
                }
                else -> WebTransportConnectFailure.ConnectionEnded(connection.link.awaitEnd())
            }
    }
}

/** How many times a CONNECT the server rejected with `H3_REQUEST_REJECTED` is sent again before the peer's session limit is reported. */
private const val MAX_REJECTED_RETRIES = 3

/** Whether the server reset this CONNECT with `H3_REQUEST_REJECTED`: it did not process it. */
private fun Establish.wasRequestRejected(): Boolean {
    val failure = ((this as? Establish.NotEstablished)?.why as? WebTransportConnect.Failed)?.failure
    return failure is WebTransportConnectFailure.StreamReset && failure.code == Http3ErrorCode.REQUEST_REJECTED
}

/** What sending a CONNECT came to before the session runs. */
private sealed interface Establish {
    class NotEstablished(
        val why: WebTransportConnect.NotEstablished,
    ) : Establish

    /** The session is established; [run] runs it with a block until it ends. */
    class Open(
        val session: WebTransportSession,
        val run: suspend (suspend (WebTransportSession) -> Unit) -> Unit,
    ) : Establish
}

private fun refused(refusal: WebTransportRefusal): Establish = Establish.NotEstablished(WebTransportConnect.Refused(refusal))

private fun failed(failure: WebTransportConnectFailure): Establish = Establish.NotEstablished(WebTransportConnect.Failed(failure))

/** A CONNECT's fields, or the offered subprotocol that cannot be encoded. */
internal sealed interface RequestFields {
    class Built(
        val fields: List<QpackHeaderField>,
    ) : RequestFields

    class Unencodable(
        val name: String,
    ) : RequestFields
}

internal fun requestFields(
    request: WebTransportRequest,
    version: WebTransportVersion,
): RequestFields {
    val offered =
        when (val encoded = WebTransportSubprotocols.encodeAvailable(request.subprotocols)) {
            is SubprotocolEncoding.Encoded -> listOf(QpackHeaderField(WebTransportSubprotocols.AVAILABLE_PROTOCOLS_FIELD, encoded.value))
            SubprotocolEncoding.NothingToOffer -> emptyList()
            is SubprotocolEncoding.Unencodable -> return RequestFields.Unencodable(encoded.name)
        }
    return RequestFields.Built(
        buildList {
            add(QpackHeaderField(":method", "CONNECT"))
            add(QpackHeaderField(":protocol", WebTransportAdvertisement.protocolToken(version)))
            add(QpackHeaderField(":scheme", "https"))
            add(QpackHeaderField(":authority", request.authority.text))
            add(QpackHeaderField(":path", request.path))
            addAll(offered)
            // RFC 9114 section 4.3.1: `:authority` is the host. A Host beside it could name another one, and a hop that reads the other would
            // route the session elsewhere, so none is sent.
            addAll(request.headers.toQpack().filterNot { it.name.equals("host", ignoreCase = true) })
        },
    )
}
