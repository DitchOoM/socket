@file:OptIn(ExperimentalAtomicApi::class, InternalSocketApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.Authority
import com.ditchoom.http.Status
import com.ditchoom.http.h3.H3Role
import com.ditchoom.http.h3.H3Stream
import com.ditchoom.http.h3.Http3StreamException
import com.ditchoom.http.h3.Http3StreamReader
import com.ditchoom.http.h3.Http3TransportException
import com.ditchoom.http.h3.Http3TransportFailure
import com.ditchoom.http.h3.QpackHeaderField
import com.ditchoom.http.h3.SectionToSend
import com.ditchoom.http.h3.asHttp3End
import com.ditchoom.http.h3.toQpack
import com.ditchoom.http.tell
import com.ditchoom.io.IoDsl
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.SendEnd
import com.ditchoom.sansio.Fields
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.TransportConfig
import com.ditchoom.webtransport.WebTransportAnswer
import com.ditchoom.webtransport.WebTransportFailure
import com.ditchoom.webtransport.WebTransportOffer
import com.ditchoom.webtransport.WebTransportOrigin
import com.ditchoom.webtransport.WebTransportProtocol
import com.ditchoom.webtransport.WebTransportRejected
import com.ditchoom.webtransport.WebTransportServerSession
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * One Extended CONNECT for WebTransport, before it is answered. It is answered once, by [accept] or [refuse]; a handler
 * that returns without answering has refused it with 404, and one that throws before answering with 500.
 */
internal class Http3WebTransportOffer(
    /** The CONNECT's `:authority`, read by the rules every host is read by. */
    override val authority: Authority,
    override val path: String,
    override val origin: WebTransportOrigin,
    override val offeredProtocols: List<String>,
    /** The request's fields other than its pseudo-headers. */
    override val headers: Fields,
    private val connect: ServedConnect,
) : WebTransportOffer {
    private val answered = AtomicInt(OPEN)

    /** The handler was cancelled before answering: the session never was, and nothing is answered. */
    suspend fun abandon() {
        if (answered.compareAndSet(OPEN, ANSWERED)) connect.notEstablished()
    }

    override suspend fun <R> accept(
        answer: WebTransportAnswer,
        block: @IoDsl suspend WebTransportServerSession.() -> R,
    ): Outcome<R, Failure> {
        val chosen =
            when (val sub = answer.protocol) {
                WebTransportProtocol.None -> emptyList()
                is WebTransportProtocol.Chosen -> {
                    if (sub.name !in offeredProtocols) return notAnswered(WebTransportFailure.Offer.ProtocolNotOffered(sub.name))
                    when (val encoded = WebTransportProtocols.encodeChosen(sub.name)) {
                        is ProtocolEncoding.Encoded -> listOf(QpackHeaderField(WebTransportProtocols.PROTOCOL_FIELD, encoded.value))
                        ProtocolEncoding.NothingToOffer, is ProtocolEncoding.Unencodable ->
                            return notAnswered(WebTransportFailure.Offer.ProtocolNotOffered(sub.name))
                    }
                }
            }
        val section =
            try {
                connect.encode(listOf(QpackHeaderField(":status", "200")) + chosen + answer.headers.toQpack())
            } catch (unsendable: Http3StreamException) {
                return notAnswered(WebTransportFailure.Offer.AnswerNotSendable(PlatformDetail.Text(unsendable.violation.describe())))
            }
        if (!answered.compareAndSet(OPEN, ANSWERED)) {
            section.release()
            return notAnswered(WebTransportFailure.Offer.AlreadyAnswered)
        }
        // Registered before the 2xx goes out: a datagram the client sends on receiving it is already routed to the session.
        val datagrams = connect.registerDatagrams()
        when (val written = connect.write(section, SendEnd.More)) {
            HeadWrite.Written -> Unit
            is HeadWrite.Refused -> return notAnswered(WebTransportFailure.Offer.ClientGone(written.failure.clientsEnd()))
        }
        connect.core.tell { SessionOpened(it, H3Role.Server, connect.version, answer.protocol) }
        val session = Http3ServerSession(connect.core, answer.protocol, datagrams)
        val run = WebTransportBlockRun<R>()
        connect.run { run.run { session.block() } }
        return run.after { Outcome.ok(it) }
    }

    override suspend fun refuse(status: Status): Outcome<Unit, Failure> {
        if (status.code !in 400..599) return notAnswered(WebTransportFailure.Offer.NotAnErrorStatus(status))
        val section = connect.encode(listOf(QpackHeaderField(":status", status.code.toString())))
        if (!answered.compareAndSet(OPEN, ANSWERED)) {
            section.release()
            return notAnswered(WebTransportFailure.Offer.AlreadyAnswered)
        }
        return when (val written = connect.write(section, SendEnd.Finish)) {
            HeadWrite.Written -> {
                connect.core.tell { SessionRefusedByUs(it, WebTransportServerRefusal.Answered(status.code)) }
                connect.notEstablished()
                Outcome.Ok
            }
            is HeadWrite.Refused -> notAnswered(WebTransportFailure.Offer.ClientGone(written.failure.clientsEnd()))
        }
    }

    private fun notAnswered(why: WebTransportFailure.Offer): Outcome<Nothing, Failure> = Outcome.failed(WebTransportRejected(why))

    override fun toString(): String = "WebTransportOffer($authority$path)"

    private companion object {
        const val OPEN = 0
        const val ANSWERED = 1
    }
}

/** How the request ended whose answer could not be written, for this. */
private fun Http3TransportFailure.clientsEnd(): End =
    when (this) {
        is Http3TransportFailure.Gone.ConnectionEnded -> end.asHttp3End()
        is Http3TransportFailure.Gone.PeerStopped -> End.PeerReset(code)
        // This side cut its answer's stream: the client did not take it in time, or the stream was no longer to be written.
        is Http3TransportFailure.Gone.WriteDeadlinePassed, is Http3TransportFailure.Gone.WriteCut,
        is Http3TransportFailure.Gone.ReadingStopped,
        is Http3TransportFailure.NotNow, is Http3TransportFailure.NeverThis, is Http3TransportFailure.ReadRefused,
        -> End.WeReset(EndCode.None)
    }

/** The CONNECT stream behind one [Http3WebTransportOffer] and what answering it takes. */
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
    val encode: suspend (List<QpackHeaderField>) -> SectionToSend,
) {
    /** Writes [section] as the response's HEADERS and ends it; a write that did not go leaves the session never established. */
    suspend fun write(
        section: SectionToSend,
        end: SendEnd,
    ): HeadWrite =
        try {
            section.sendOn(stream, end)
            HeadWrite.Written
        } catch (gone: Http3TransportException) {
            notEstablished()
            HeadWrite.Refused(gone.failure)
        }

    /** The CONNECT was refused or could not be answered: the session never was. */
    suspend fun notEstablished() {
        reader.release()
        core.notEstablished(stream)
    }

    /** The session's datagrams; they leave with the session, or with a CONNECT never answered. */
    fun registerDatagrams(): SessionDatagrams = endpoint.datagramsOf(core, carried)

    /** Hands the CONNECT stream to the session and runs it with [block] until it ends. */
    suspend fun run(block: suspend () -> Unit) {
        reader.release()
        // The app is done with the session when this returns or throws: what its streams held unread goes back.
        core.runApp(stream.handOverBoth(), endpoint.link.pool, config, block)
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
