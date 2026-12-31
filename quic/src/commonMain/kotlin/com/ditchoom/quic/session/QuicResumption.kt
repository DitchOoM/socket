package com.ditchoom.quic.session

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.Deadline
import com.ditchoom.io.StreamNotOpened
import com.ditchoom.io.copyRemainingTo
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.Value
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicFullHandshakeReason
import com.ditchoom.quic.QuicHandshakeFacts
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicStream
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.tls.ApplicationProtocol

/**
 * A session a server issued to this client in a TLS 1.3 NewSessionTicket (RFC 8446 §4.6.1), together
 * with the server's transport parameters (RFC 9000 §7.4.1) — everything a later connection needs to
 * resume the session and send 0-RTT.
 *
 * Opaque: the bytes are the QUIC engine's own serialization, meaningful only when offered back to the
 * same kind of engine. They include the session's resumption secret, so store them like a credential.
 *
 * [protocol] travels with them because it decides what the bytes *mean*: a session speaks one
 * application protocol, and it is the ticket — never a caller-supplied string — that names the
 * protocol a [QuicResumption.ResumeWithEarlyData] connection offers.
 *
 * So does the server name and the [certificate check][com.ditchoom.quic.trust.QuicCertificateCheck] of the session's first, full
 * handshake, as a fingerprint: resuming skips the certificate, so a connection to another name or with another check does not offer the
 * ticket and makes a full handshake ([QuicFullHandshakeReason.TicketNotOffered]).
 *
 * A connection hands each ticket its server issues to a [QuicSessionStore.Supplied] cache's [QuicSessionCache.keep];
 * offer it with [QuicResumption.Resume] or [QuicResumption.ResumeWithEarlyData].
 */
class QuicSessionTicket private constructor(
    /** The application protocol (RFC 7301 ALPN) this session speaks. */
    val protocol: ApplicationProtocol,
    /** The serialized form: a [TicketForm] head, then the engine's session. */
    private val bytes: ReadBuffer,
    private val wonUnder: WonUnder,
) {
    /** The serialized form, for storage: a read-only view positioned at its first byte. */
    fun serialized(): ReadBuffer = bytes.slice()

    /** The session, for the engine of a connection with [trust]; or why that connection does not offer it. */
    @InternalQuicApi
    fun offerUnder(trust: SessionTrust): TicketOffer =
        when (wonUnder) {
            is WonUnder.Known ->
                if (wonUnder.trust == trust) {
                    TicketOffer.Session(TicketForm.session(bytes))
                } else {
                    TicketOffer.Withheld(QuicFullHandshakeReason.TicketNotOffered.WonUnderAnotherCheck)
                }
            WonUnder.VerifiersNotWritten -> TicketOffer.Withheld(QuicFullHandshakeReason.TicketNotOffered.WonUnderAnotherCheck)
            WonUnder.NotSaid -> TicketOffer.Withheld(QuicFullHandshakeReason.TicketNotOffered.Unreadable)
        }

    override fun equals(other: Any?): Boolean =
        other is QuicSessionTicket &&
            protocol == other.protocol &&
            wonUnder == other.wonUnder &&
            bytes.slice().contentEquals(other.bytes.slice())

    override fun hashCode(): Int {
        var result = protocol.hashCode()
        for (i in 0 until bytes.limit()) result = 31 * result + bytes[i]
        return result
    }

    override fun toString(): String = "QuicSessionTicket($protocol, ${bytes.limit()}B)"

    companion object {
        /**
         * A ticket from its [serialized] form and the [protocol] it was stored with — store the two
         * together, since offering a session says which protocol the connection speaks. Copies the
         * remaining bytes of [serialized] without consuming them. Bytes that are not a ticket, or were written before 5.0.0-alpha19, are not
         * rejected here: a connection does not offer them and says so, as [QuicFullHandshakeReason.TicketNotOffered.Unreadable] or, when only
         * the engine can tell, [QuicFullHandshakeReason.TicketUnusable].
         */
        fun restore(
            serialized: ReadBuffer,
            protocol: ApplicationProtocol,
        ): QuicSessionTicket {
            val copy = BufferFactory.managed().allocate(serialized.remaining().bytes)
            serialized.copyRemainingTo(copy)
            copy.resetForRead()
            return QuicSessionTicket(protocol, copy, TicketForm.wonUnder(copy))
        }

        /** The ticket of [session], the engine's own form of it, that a connection with [trust] received. Copies its remaining bytes. */
        @InternalQuicApi
        fun issued(
            session: ReadBuffer,
            protocol: ApplicationProtocol,
            trust: SessionTrust,
        ): QuicSessionTicket {
            val form = BufferFactory.managed().allocate((TicketForm.HEAD + session.remaining()).bytes)
            TicketForm.writeHead(form, trust)
            session.copyRemainingTo(form)
            form.resetForRead()
            return QuicSessionTicket(protocol, form, WonUnder.Known(trust))
        }
    }
}

/** What a connection does with a [QuicSessionTicket]. */
@InternalQuicApi
sealed interface TicketOffer {
    /** It offers the session whose engine form [serialized] is, from its position to its limit. */
    @Value
    class Session(
        val serialized: ReadBuffer,
    ) : TicketOffer

    /** It offers none and makes a full handshake, for [why]. */
    @Value
    class Withheld(
        val why: QuicFullHandshakeReason.TicketNotOffered,
    ) : TicketOffer
}

/** What is known of the check a ticket was won under. */
private sealed interface WonUnder {
    @Value
    class Known(
        val trust: SessionTrust,
    ) : WonUnder

    /** Restored, and won under a check with verifiers, which the form cannot say. */
    data object VerifiersNotWritten : WonUnder

    /** Restored from bytes that are not this form. */
    data object NotSaid : WonUnder
}

/**
 * A ticket's serialized form: [MARK], whether the check had verifiers, the [SessionTrust]'s fingerprint, then the engine's session. The form
 * before it was the session alone, which begins with its length in eight bytes: a zero byte, which [MARK] is not.
 */
private object TicketForm {
    /** "QST" and the form's number. */
    private const val MARK = 0x51535401
    private const val ALL_WRITTEN: Byte = 0
    private const val HAD_VERIFIERS: Byte = 1

    /** The bytes before the engine's session. */
    const val HEAD = Int.SIZE_BYTES + 1 + SessionTrust.BYTES

    fun writeHead(
        out: WriteBuffer,
        trust: SessionTrust,
    ) {
        out.writeInt(MARK)
        out.writeByte(if (trust.isWritable) ALL_WRITTEN else HAD_VERIFIERS)
        trust.writeTo(out)
    }

    fun wonUnder(form: ReadBuffer): WonUnder {
        val from = form.slice()
        if (from.remaining() < HEAD || from.readInt() != MARK) return WonUnder.NotSaid
        return when (from.readByte()) {
            ALL_WRITTEN -> WonUnder.Known(SessionTrust.read(from))
            HAD_VERIFIERS -> WonUnder.VerifiersNotWritten
            else -> WonUnder.NotSaid
        }
    }

    fun session(form: ReadBuffer): ReadBuffer = form.slice().also { it.position(HEAD) }.slice()
}

/** Whether a server has issued this client connection a [QuicSessionTicket]. */
sealed interface QuicSessionTicketState {
    /** No ticket has arrived: the server has not sent one yet, or this is a server-accepted connection. */
    data object NotIssued : QuicSessionTicketState

    /** The newest ticket the server has sent on this connection. */
    @Value
    class Issued(
        val ticket: QuicSessionTicket,
    ) : QuicSessionTicketState
}

/**
 * Which session a client connection offers the server. See [QuicClientOptions.resumption].
 *
 * A reconnect — after a path is lost for good, or any network change the connection cannot migrate
 * across — offers the ticket the previous connection received, which the app's [QuicSessionCache] kept:
 *
 * ```kotlin given="cache: QuicSessionCache, server: QuicSessionKey, peer: Dial, alpn: Alpn, options: QuicClientOptions, hello: suspend QuicEarlyDataScope.() -> Unit"
 * val resumption =
 *     when (val last = cache.take(server)) {
 *         QuicSessionTicketState.NotIssued -> QuicResumption.None
 *         is QuicSessionTicketState.Issued -> QuicResumption.ResumeWithEarlyData(last.ticket) { hello() }
 *     }
 * connectQuic(Quiche, peer, alpn, options.withResumption(resumption)) { openStream { write { writeText("hi") } } }
 * ```
 */
sealed interface QuicResumption {
    /**
     * Offer no ticket of the app's own: a full handshake, unless [QuicClientOptions.sessionStore] kept a ticket for this
     * server, which the run-to-completion core then offers as [Resume].
     */
    data object None : QuicResumption

    /**
     * Offer [ticket] for resumption (RFC 8446 §2.2) and send nothing before the handshake completes.
     * Resuming still skips the certificate exchange. The connection offers its connect's [com.ditchoom.quic.Alpn],
     * as any other connection does — nothing is written before the protocol is negotiated.
     *
     * A connection to another server name, or with another [com.ditchoom.quic.trust.QuicCertificateCheck] than the one the ticket was won
     * under, does not offer it: the handshake is full, the certificate is checked, and [QuicHandshakeFacts.resumption] says
     * [QuicFullHandshakeReason.TicketNotOffered].
     */
    @Value
    class Resume(
        val ticket: QuicSessionTicket,
    ) : QuicResumption

    /**
     * Offer [ticket] and run [write] before the client's first flight leaves, so what it writes travels
     * in that flight as 0-RTT when the session permits it.
     *
     * ## ⚠️ 0-RTT data can be replayed
     * An attacker who captures a client's first flight can deliver it to the server again, and the
     * server cannot tell (RFC 8446 §8, RFC 9001 §9.2). Nothing is sent as 0-RTT unless it is written
     * here, and everything written here must be safe for the server to act on more than once.
     *
     * ## One certificate check
     * As with [Resume], a ticket won under another check is not offered. No byte goes as 0-RTT then: [write] runs once the server passed its
     * check, and never when it did not.
     *
     * ## One protocol, by construction
     * A connection built from this offers exactly one application protocol —
     * [QuicSessionTicket.protocol], the one the session speaks — instead of
     * the connect's [com.ditchoom.quic.Alpn]. There is no protocol to pass and no list to widen, so early bytes
     * cannot be read under a protocol other than the one they were written for: not when the server
     * accepts 0-RTT, and not when it declines and they are replayed after the handshake.
     * The connect's [com.ditchoom.quic.Alpn] must still list that protocol — it is what the caller says this
     * connection may speak — or the connect answers [com.ditchoom.quic.QuicRejected] with
     * [QuicRefusal.Option.EarlyData.ProtocolNotOffered] before anything is opened.
     *
     * [write] runs before the connection is handed out. Its writes are queued, not sent, until it
     * returns — so it must not wait on the peer; a read, or a write the session's remembered flow
     * control cannot take whole, releases the first flight at that point. On the connection that
     * results the bytes reach the server exactly once, and [write] runs once.
     *
     * ## When the server rejects 0-RTT
     * The streams the rejected 0-RTT opened are reset (RFC 9001 §4.6.2). The connection keeps a copy of
     * the bytes [write] wrote, never [write] itself, and replays them on the same streams in 1-RTT,
     * under the limits the server now grants and paced by its flow control, when the server kept the
     * protocol, the stream limits the bytes need and its datagram size; it frees the copy once the
     * server accepted 0-RTT or the replay is handed over. When the server changed what they relied on,
     * nothing is replayed and the connect answers [com.ditchoom.quic.EarlyDataRefused],
     * whose [QuicEarlyDataChange] says what changed.
     * [QuicHandshakeFacts.resumption] says which happened.
     *
     * ## ⚠️ One connect is not one attempt
     * A connect races its peer's candidate endpoints ([com.ditchoom.address.Dial]), and each attempt is its own
     * connection — so [write] runs **once per attempt the race reaches, concurrently**, and an attempt
     * that loses has already sent what it wrote. Write it to be correct run that way:
     *
     *  - hold no state of its own, and read no one-shot source — a `Channel`, a single-use stream, a
     *    counter — because every attempt reads the same one;
     *  - publish nothing to the connection's block. A `CompletableDeferred` completed inside [write] is
     *    completed by whichever attempt reached it first, which need not be the one that won, so the
     *    block would be handed a stream on a connection that is already closed. Open the streams the
     *    connection's block needs there; what [write] opens belongs to its own attempt.
     *
     * This is the local half of the replay warning above: what is written here must be safe for the
     * server to act on more than once, and racing is one of the ways that happens.
     */
    @Value
    class ResumeWithEarlyData(
        val ticket: QuicSessionTicket,
        val write: suspend QuicEarlyDataScope.() -> Unit,
    ) : QuicResumption
}

/**
 * What a [QuicResumption.ResumeWithEarlyData] block can do: open streams and write to them. Opens wait and answer as
 * [QuicConnection]'s do; a stream opened here belongs to the block's attempt, and ends with its connection.
 */
@MustUseReturnValues
@SubclassOptInRequired(InternalSocketApi::class)
interface QuicEarlyDataScope {
    /** The connection's [QuicConnection.bufferFactory]. */
    val bufferFactory: BufferFactory

    /** Opens a bidirectional stream, waiting as [wait] allows; what is written to it here may travel as 0-RTT. */
    suspend fun open(wait: Deadline = Deadline.UntilClosed): Outcome<QuicStream, StreamNotOpened>

    /** Opens a stream this side only sends on, waiting as [wait] allows; what is written to it here may travel as 0-RTT. */
    suspend fun openUni(wait: Deadline = Deadline.UntilClosed): Outcome<QuicSendStream, StreamNotOpened>
}

/** What happened to 0-RTT on a resumed connection. */
sealed interface QuicEarlyDataOutcome {
    /** The server accepted 0-RTT: what the client wrote as early data was processed before the handshake completed. */
    data object Accepted : QuicEarlyDataOutcome

    /** 0-RTT was not accepted, for [reason]. Early data, if any was written, was replayed in 1-RTT. */
    @Value
    class NotAccepted(
        val reason: QuicEarlyDataRejection,
    ) : QuicEarlyDataOutcome
}

/**
 * Why 0-RTT was not accepted — TLS's own account (BoringSSL's `ssl_early_data_reason_t`), from this
 * endpoint's side of the handshake.
 */
sealed interface QuicEarlyDataRejection {
    /**
     * This endpoint did not enable 0-RTT: a client that offered [QuicResumption.Resume], or a server
     * without [QuicServerOptions.earlyData].
     */
    data object NotEnabled : QuicEarlyDataRejection

    /** The peer did not take part: a server that declined the client's 0-RTT, or a client that offered none. */
    data object DeclinedByPeer : QuicEarlyDataRejection

    /** The ticket does not permit 0-RTT: its server did not accept early data when it issued it. */
    data object NotPermittedBySession : QuicEarlyDataRejection

    /** The server sent a HelloRetryRequest, which always rejects 0-RTT (RFC 8446 §4.1.4). */
    data object HelloRetryRequest : QuicEarlyDataRejection

    /** The application protocol is not the one the session was established with. */
    data object AlpnMismatch : QuicEarlyDataRejection

    /** The ticket's age as the client reports it disagrees with the server's clock (RFC 8446 §8.3). */
    data object TicketAgeSkew : QuicEarlyDataRejection

    /** The server's transport parameters changed since the session was issued (RFC 9000 §7.4.1). */
    data object TransportParametersChanged : QuicEarlyDataRejection

    /** A reason this library does not model; [code] is TLS's value for it. */
    @Value
    class Unrecognized(
        val code: Int,
    ) : QuicEarlyDataRejection
}

/**
 * What a server that rejected 0-RTT changed since its ticket that the client's early bytes relied on, so they were not
 * replayed (RFC 9000 §7.4.1, RFC 9001 §4.6.2). Carried by [QuicConnectionEnd.Refused.EarlyData].
 */
sealed interface QuicEarlyDataChange {
    /** The server negotiated [negotiated], not the [remembered] protocol the bytes were written for. */
    @Value
    class ApplicationProtocol(
        val remembered: com.ditchoom.transport.tls.ApplicationProtocol,
        val negotiated: com.ditchoom.transport.tls.ApplicationProtocol,
    ) : QuicEarlyDataChange

    /** The server grants [granted] bidirectional streams; the early bytes were written on [opened]. */
    @Value
    class BidirectionalStreams(
        val remembered: Long,
        val granted: Long,
        val opened: Long,
    ) : QuicEarlyDataChange

    /** The server grants [granted] unidirectional streams; the early bytes were written on [opened]. */
    @Value
    class UnidirectionalStreams(
        val remembered: Long,
        val granted: Long,
        val opened: Long,
    ) : QuicEarlyDataChange

    /** The server takes DATAGRAM frames of at most [granted] bytes, fewer than the [remembered]; 0 is none (RFC 9221 §3). */
    @Value
    class DatagramFrameSize(
        val remembered: Long,
        val granted: Long,
    ) : QuicEarlyDataChange
}
