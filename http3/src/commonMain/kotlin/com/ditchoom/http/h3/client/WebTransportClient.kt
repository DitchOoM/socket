@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.h3.client

import com.ditchoom.http.Status
import com.ditchoom.http.h3.H3Code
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
import com.ditchoom.http.h3.asHttp3End
import com.ditchoom.http.h3.resetQuietly
import com.ditchoom.http.h3.toQpack
import com.ditchoom.http.h3.webtransport.Http3WebTransportSession
import com.ditchoom.http.h3.webtransport.LinkDatagrams
import com.ditchoom.http.h3.webtransport.PeerTransportSeen
import com.ditchoom.http.h3.webtransport.ProtocolEncoding
import com.ditchoom.http.h3.webtransport.RawStream
import com.ditchoom.http.h3.webtransport.SessionAdmit
import com.ditchoom.http.h3.webtransport.SessionDatagrams
import com.ditchoom.http.h3.webtransport.SessionNotSent
import com.ditchoom.http.h3.webtransport.SessionOpened
import com.ditchoom.http.h3.webtransport.SessionRejected
import com.ditchoom.http.h3.webtransport.SettingsSender
import com.ditchoom.http.h3.webtransport.WebTransportAdvertisement
import com.ditchoom.http.h3.webtransport.WebTransportEndpoint
import com.ditchoom.http.h3.webtransport.WebTransportPeerSupport
import com.ditchoom.http.h3.webtransport.WebTransportProtocolResolution
import com.ditchoom.http.h3.webtransport.WebTransportProtocols
import com.ditchoom.http.h3.webtransport.WebTransportRequest
import com.ditchoom.http.h3.webtransport.WebTransportRequirement
import com.ditchoom.http.h3.webtransport.WebTransportSessionCore
import com.ditchoom.http.h3.webtransport.WebTransportVersion
import com.ditchoom.http.h3.webtransport.WebTransportWire
import com.ditchoom.http.h3.webtransport.handOverBoth
import com.ditchoom.http.h3.webtransport.run
import com.ditchoom.http.h3.webtransport.tell
import com.ditchoom.http.tell
import com.ditchoom.io.Begins
import com.ditchoom.io.startOwed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.WireCode
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.sansio.Where
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.webtransport.SessionNotOpened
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
    /** Opens a session, which runs in [scope] until its caller closes it or the connection ends. */
    suspend fun connect(
        request: WebTransportRequest,
        scope: CoroutineScope,
    ): Outcome<Http3WebTransportSession, SessionNotOpened>

    data object Off : WebTransportClient {
        override suspend fun connect(
            request: WebTransportRequest,
            scope: CoroutineScope,
        ): Outcome<Http3WebTransportSession, SessionNotOpened> = Outcome.failed(SessionNotOpened.BadSetup.NotEnabledLocally)
    }

    class On(
        private val connection: Http3Connection,
        private val endpoint: WebTransportEndpoint,
    ) : WebTransportClient {
        override suspend fun connect(
            request: WebTransportRequest,
            scope: CoroutineScope,
        ): Outcome<Http3WebTransportSession, SessionNotOpened> =
            when (val opened = establish(request)) {
                is Establish.NotEstablished -> Outcome.failed(opened.why)
                is Establish.Open -> {
                    val core = opened.session.core
                    scope.startOwed(
                        begins = Begins.Always,
                        work = { core.run(opened.stream, endpoint.link.pool, connection.config) { core.awaitEnd() }.let { } },
                    ) { }
                    Outcome.ok(opened.session)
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
                    val limit = SessionNotOpened.CannotWebTransport.PeerSessionLimit(rejected)
                    connection.link.watch.tell { SessionRejected(it, limit) }
                    return Establish.NotEstablished(limit)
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
                    PeerSettingsSeen.DeadlinePassed -> return refuse(SessionNotOpened.CannotWebTransport.SettingsDeadlinePassed)
                    PeerSettingsSeen.ConnectionEnded -> return refuse(ended())
                }
            if (connection.goingAway) return refuse(SessionNotOpened.CannotWebTransport.ConnectionGoingAway)
            val seen =
                when (val seen = endpoint.peerTransport()) {
                    is PeerTransportSeen.Seen -> seen
                    is PeerTransportSeen.ConnectionEnded -> return refuse(connectionEnded(seen.room.end))
                }
            val version =
                when (val support = settings.webTransport(SettingsSender.Server, WebTransportEndpoint.LocalReliableReset, seen.transport)) {
                    is WebTransportPeerSupport.Supported -> support.version
                    is WebTransportPeerSupport.Lacking -> return refuse(
                        SessionNotOpened.CannotWebTransport
                            .PeerDoesNotSupport(
                                PlatformDetail.Text(
                                    support.missing.joinToString(
                                        ", ",
                                    ) {
                                        it.name
                                    },
                                ),
                            ),
                    )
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
                        SessionNotOpened.CannotWebTransport.PeerDoesNotSupport(
                            PlatformDetail.Text(WebTransportRequirement.TransportDatagrams.name),
                        ),
                    )
                }
            val open = endpoint.sessions.size.toUInt()
            if (open >= sessionLimit(settings)) return refuse(SessionNotOpened.CannotWebTransport.SessionLimitReached(open))
            val fields =
                when (val built = requestFields(request, version)) {
                    is RequestFields.Built -> built.fields
                    is RequestFields.Unencodable -> return refuse(SessionNotOpened.BadSetup.ProtocolUnencodable(built.name))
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
                        return refuse(SessionNotOpened.CannotWebTransport.SessionLimitReached(endpoint.sessions.size.toUInt()))
                    }
                    SessionAdmit.GoingAway -> {
                        stream.resetQuietly(Http3ErrorCode.REQUEST_CANCELLED, ResetWhy.Cancelled)
                        return refuse(SessionNotOpened.CannotWebTransport.ConnectionGoingAway)
                    }
                }
            // Registered before the CONNECT goes out: a datagram the server sends on answering it is already routed.
            val datagrams = endpoint.datagramsOf(core, carried)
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
                            is Http3Violation.StreamResetByPeer -> SessionNotOpened.Ended(End.PeerReset(H3Code.decode(violation.resetCode)))
                            else -> SessionNotOpened.NotKnown.MalformedConnectResponse(PlatformDetail.Text(violation.toString()))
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
                    return fail(stream, SessionNotOpened.CannotWebTransport.ConnectDeadlinePassed)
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
                    SessionNotOpened.Refused(Status(head.status)),
                )
            }
            val protocol =
                when (val resolved = WebTransportProtocols.resolve(request.protocols, head.headers)) {
                    is WebTransportProtocolResolution.Agreed -> resolved.protocol
                    is WebTransportProtocolResolution.Mismatch -> {
                        reader.release()
                        stream.resetQuietly(WebTransportWire.WT_ALPN_ERROR, ResetWhy.ProtocolMismatch)
                        core.notEstablished(stream)
                        return fail(stream, SessionNotOpened.NotKnown.ProtocolMismatch(resolved.answered))
                    }
                }
            reader.release()
            val raw = stream.handOverBoth()
            core.tell { SessionOpened(it, H3Role.Client, version, protocol) }
            return Establish.Open(Http3WebTransportSession(core, protocol, datagrams), raw)
        }

        // Sends nothing for [refusal], and tells the observer first.
        private fun refuse(refusal: SessionNotOpened): Establish {
            connection.link.watch.tell { SessionNotSent(it, refusal) }
            return Establish.NotEstablished(refusal)
        }

        // The CONNECT on [stream] made no session, for [failure]; the observer is told first.
        private fun fail(
            stream: H3Stream,
            failure: SessionNotOpened,
        ): Establish {
            connection.link.watch.tell { SessionRejected(Where.Stream(it, stream.streamId.id), failure) }
            return Establish.NotEstablished(failure)
        }

        // The fewer of this end's limit and the server's; a server that enabled sessions without stating a limit allows one.
        private fun sessionLimit(settings: Http3Settings): UInt =
            minOf(endpoint.sessionLimit, settings.wtMaxSessions.coerceIn(1L, UInt.MAX_VALUE.toLong()).toUInt())

        private suspend fun ended(): SessionNotOpened = connectionEnded(connection.link.awaitEnd())

        private suspend fun endedBy(failure: Http3TransportFailure): SessionNotOpened =
            when (failure) {
                is Http3TransportFailure.Gone.ConnectionEnded -> connectionEnded(failure.end)
                else -> ended()
            }

        private suspend fun failureOf(
            failure: Http3TransportFailure,
            stream: H3Stream,
        ): SessionNotOpened =
            when (failure) {
                is Http3TransportFailure.Gone.ConnectionEnded -> connectionEnded(failure.end)
                is Http3TransportFailure.Gone.PeerStopped -> SessionNotOpened.Ended(End.PeerReset(H3Code.decode(failure.code.value)))
                is Http3TransportFailure.NotNow.ReadDeadlinePassed -> {
                    stream.resetQuietly(Http3ErrorCode.REQUEST_CANCELLED, ResetWhy.PeerStalled(failure.deadline))
                    SessionNotOpened.CannotWebTransport.ConnectDeadlinePassed
                }
                else -> connectionEnded(connection.link.awaitEnd())
            }
    }
}

/** How many times a CONNECT the server rejected with `H3_REQUEST_REJECTED` is sent again before the peer's session limit is reported. */
private const val MAX_REJECTED_RETRIES = 3

/** Whether the server reset this CONNECT with `H3_REQUEST_REJECTED`: it did not process it. */
private fun Establish.wasRequestRejected(): Boolean {
    val failure = (this as? Establish.NotEstablished)?.why
    if (failure !is SessionNotOpened.Ended) return false
    val end = failure.end
    if (end !is End.PeerReset) return false
    val code = end.code
    return code is WireCode && code.wire == Http3ErrorCode.REQUEST_REJECTED
}

/** What sending a CONNECT came to before the session runs. */
private sealed interface Establish {
    /** No session came of it, for [why]. */
    class NotEstablished(
        val why: SessionNotOpened,
    ) : Establish

    /** The session is established on [stream], and is to be run on it. */
    class Open(
        val session: Http3WebTransportSession,
        val stream: RawStream.Both,
    ) : Establish
}

/** The connection ended, as [end] says, with no session made. */
private fun connectionEnded(end: QuicConnectionEnd): SessionNotOpened = SessionNotOpened.Ended(end.asHttp3End())

/** A CONNECT's fields, or the offered protocol that cannot be encoded. */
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
        when (val encoded = WebTransportProtocols.encodeAvailable(request.protocols)) {
            is ProtocolEncoding.Encoded -> listOf(QpackHeaderField(WebTransportProtocols.AVAILABLE_PROTOCOLS_FIELD, encoded.value))
            ProtocolEncoding.NothingToOffer -> emptyList()
            is ProtocolEncoding.Unencodable -> return RequestFields.Unencodable(encoded.name)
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
