@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.http.Status
import com.ditchoom.http.h3.H3Role
import com.ditchoom.http.h3.H3Stream
import com.ditchoom.http.h3.Http3Frame
import com.ditchoom.http.h3.Http3StreamException
import com.ditchoom.http.h3.Http3StreamReader
import com.ditchoom.http.h3.Http3StreamWriter
import com.ditchoom.http.h3.Http3TransportException
import com.ditchoom.http.h3.Http3TransportFailure
import com.ditchoom.http.h3.Http3Violation
import com.ditchoom.http.h3.QpackHeaderField
import com.ditchoom.http.h3.toQpack
import com.ditchoom.http.tell
import com.ditchoom.io.IoDsl
import com.ditchoom.outcome.Value
import com.ditchoom.quic.SendEnd
import com.ditchoom.sansio.Fields
import com.ditchoom.transport.TransportConfig
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract

/** Whether a client's CONNECT named the page it came from. A browser always sends one. */
sealed interface WebTransportOrigin {
    data object Absent : WebTransportOrigin

    @Value
    class Present(
        val value: String,
    ) : WebTransportOrigin
}

/** How a server answers a session's CONNECT with 2xx. */
class WebTransportAnswer(
    /** The subprotocol chosen from the client's offer, sent as `WT-Protocol`. */
    val subprotocol: WebTransportSubprotocol = WebTransportSubprotocol.None,
    /** Extra response fields, sent after `:status`. */
    val headers: Fields = Fields.Empty,
    /** How the session's received datagrams reach the application. */
    val datagrams: WebTransportDatagramDelivery = WebTransportDatagramDelivery.Queued,
)

/** What [WebTransportOffer.accept] came to. */
sealed interface WebTransportAccept<out R> {
    /** The session ran, as [end] says it ended, and its block returned [value]. */
    @Value
    class Served<out R>(
        val value: R,
        val end: WebTransportSessionEnd,
    ) : WebTransportAccept<R> {
        override fun toString(): String = "Served($end)"
    }

    /** No session ran. */
    sealed interface NotServed : WebTransportAccept<Nothing>

    /** The offer was answered before; nothing was sent. */
    data object AlreadyAnswered : NotServed

    /** The answer named [name], which the client did not offer; nothing was sent and the offer is still open. */
    @Value
    class SubprotocolNotOffered(
        val name: String,
    ) : NotServed

    /** The answer's fields break HTTP/3's rules, as [violation] says; nothing was sent and the offer is still open. */
    @Value
    class AnswerUnsendable(
        val violation: Http3Violation,
    ) : NotServed

    /** The 2xx could not be written, as [failure] says: the client reset the stream, or the connection ended. */
    @Value
    class ClientGone(
        val failure: Http3TransportFailure,
    ) : NotServed
}

/** What [WebTransportOffer.reject] came to. */
sealed interface WebTransportReject {
    /** The status went out and the CONNECT stream was finished. */
    data object Rejected : WebTransportReject

    /** The offer was answered before; nothing was sent. */
    data object AlreadyAnswered : WebTransportReject

    /** [status] is not a 4xx or 5xx; nothing was sent and the offer is still open. */
    @Value
    class NotAnErrorStatus(
        val status: Status,
    ) : WebTransportReject

    /** The status could not be written, as [failure] says. */
    @Value
    class ClientGone(
        val failure: Http3TransportFailure,
    ) : WebTransportReject
}

/**
 * One Extended CONNECT for WebTransport, before it is answered. It is answered once, by [accept] or [reject]; a handler
 * that returns without answering has rejected it with 404, and one that throws before answering with 500.
 */
class WebTransportOffer internal constructor(
    val authority: String,
    val path: String,
    val origin: WebTransportOrigin,
    /** The client's `WT-Available-Protocols`, in its preference order; empty when it offered none. */
    val offeredSubprotocols: List<String>,
    /** The request's fields other than its pseudo-headers. */
    val headers: Fields,
    private val connect: ServedConnect,
) {
    private val answered = AtomicInt(OPEN)

    /** The handler was cancelled before answering: the session never was, and nothing is answered. */
    internal suspend fun abandon() {
        if (answered.compareAndSet(OPEN, ANSWERED)) connect.notEstablished()
    }

    /**
     * Answers 2xx with [answer] and runs [block] with the session as its receiver; the session is closed when [block] ends, cleanly after a
     * return. What [block] throws ends the session and reaches the caller.
     */
    @OptIn(ExperimentalContracts::class)
    suspend fun <R> accept(
        answer: WebTransportAnswer = WebTransportAnswer(),
        block: @IoDsl suspend WebTransportSession.() -> R,
    ): WebTransportAccept<R> {
        contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
        val chosen =
            when (val sub = answer.subprotocol) {
                WebTransportSubprotocol.None -> emptyList()
                is WebTransportSubprotocol.Chosen -> {
                    if (sub.name !in offeredSubprotocols) return WebTransportAccept.SubprotocolNotOffered(sub.name)
                    when (val encoded = WebTransportSubprotocols.encodeChosen(sub.name)) {
                        is SubprotocolEncoding.Encoded -> listOf(QpackHeaderField(WebTransportSubprotocols.PROTOCOL_FIELD, encoded.value))
                        SubprotocolEncoding.NothingToOffer, is SubprotocolEncoding.Unencodable ->
                            return WebTransportAccept.SubprotocolNotOffered(sub.name)
                    }
                }
            }
        val section =
            try {
                connect.encode(listOf(QpackHeaderField(":status", "200")) + chosen + answer.headers.toQpack())
            } catch (unsendable: Http3StreamException) {
                return WebTransportAccept.AnswerUnsendable(unsendable.violation)
            }
        if (!answered.compareAndSet(OPEN, ANSWERED)) {
            section.freeIfNeeded()
            return WebTransportAccept.AlreadyAnswered
        }
        // Registered before the 2xx goes out: a datagram the client sends on receiving it is already routed to the session.
        val datagrams = connect.registerDatagrams(answer.datagrams)
        when (val written = connect.write(section, SendEnd.More)) {
            HeadWrite.Written -> Unit
            is HeadWrite.Refused -> return WebTransportAccept.ClientGone(written.failure)
        }
        connect.core.tell { SessionOpened(it, H3Role.Server, connect.version, answer.subprotocol) }
        val facts = WebTransportFacts(WebTransportSessionId(connect.core.id), connect.version, answer.subprotocol)
        val run = WebTransportBlockRun<R>()
        val end = connect.run(facts, datagrams) { session -> run.run { session.block() } }
        return run.after { WebTransportAccept.Served(it, end) }
    }

    /** Answers [status], a 4xx or 5xx, and finishes the CONNECT stream. */
    suspend fun reject(status: Status = Status.NotFound): WebTransportReject {
        if (status.code !in 400..599) return WebTransportReject.NotAnErrorStatus(status)
        val section = connect.encode(listOf(QpackHeaderField(":status", status.code.toString())))
        if (!answered.compareAndSet(OPEN, ANSWERED)) {
            section.freeIfNeeded()
            return WebTransportReject.AlreadyAnswered
        }
        return when (val written = connect.write(section, SendEnd.Finish)) {
            HeadWrite.Written -> {
                connect.core.tell { SessionRefusedByUs(it, WebTransportServerRefusal.Answered(status.code)) }
                connect.notEstablished()
                WebTransportReject.Rejected
            }
            is HeadWrite.Refused -> WebTransportReject.ClientGone(written.failure)
        }
    }

    override fun toString(): String = "WebTransportOffer($authority$path)"

    private companion object {
        const val OPEN = 0
        const val ANSWERED = 1
    }
}

/** The CONNECT stream behind one [WebTransportOffer] and what answering it takes. */
internal class ServedConnect(
    val core: WebTransportSessionCore,
    val version: WebTransportVersion,
    private val stream: H3Stream,
    private val reader: Http3StreamReader,
    private val endpoint: WebTransportEndpoint,
    /** The connection's datagrams, which the client's transport parameters and SETTINGS agreed to carry. */
    private val carried: LinkDatagrams.Negotiated,
    private val config: TransportConfig,
    /** Encodes a response field section for [stream], or raises the violation that makes it unsendable. */
    val encode: suspend (List<QpackHeaderField>) -> ReadBuffer,
) {
    /** Writes [section] as the response's HEADERS and frees it; a write that did not go leaves the session never established. */
    suspend fun write(
        section: ReadBuffer,
        end: SendEnd,
    ): HeadWrite =
        try {
            Http3StreamWriter.writeFrame(stream, Http3Frame.Headers(section), end)
            HeadWrite.Written
        } catch (gone: Http3TransportException) {
            notEstablished()
            HeadWrite.Refused(gone.failure)
        } finally {
            section.freeIfNeeded()
        }

    /** The CONNECT was refused or could not be answered: the session never was. */
    suspend fun notEstablished() {
        reader.release()
        core.notEstablished(stream)
    }

    /** The session's datagrams, delivered as [delivery] says; they leave with the session, or with a CONNECT never answered. */
    fun registerDatagrams(delivery: WebTransportDatagramDelivery): SessionDatagrams = endpoint.datagramsOf(core, carried, delivery)

    /** Hands the CONNECT stream to the session, runs it with [block] until it ends, and answers how. */
    suspend fun run(
        facts: WebTransportFacts,
        datagrams: SessionDatagrams,
        block: suspend (WebTransportSession) -> Unit,
    ): WebTransportSessionEnd {
        reader.release()
        val raw = stream.handOverBoth()
        val session = WebTransportSession(WebTransportSessionControl(core), facts, datagrams)
        // The app is done with the session when this returns or throws: what its streams held unread goes back.
        return core.runApp(raw, endpoint.link.pool, config) { block(session) }
    }
}

/** This request stream's two directions, handed to its session. */
internal fun H3Stream.handOverBoth(): RawStream.Both =
    when (val handed = handOver()) {
        is StreamHandOver.Handed ->
            handed.stream as? RawStream.Both ?: error("a request stream has both directions") // unreachable: opened bidirectional
        StreamHandOver.AlreadyHandedOver -> error("a CONNECT stream is handed over once") // unreachable: one owner
    }

/** What writing a CONNECT's answer came to. */
internal sealed interface HeadWrite {
    data object Written : HeadWrite

    class Refused(
        val failure: Http3TransportFailure,
    ) : HeadWrite
}
