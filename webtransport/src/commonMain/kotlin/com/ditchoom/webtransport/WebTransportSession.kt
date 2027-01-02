@file:MustUseReturnValues

package com.ditchoom.webtransport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.BidiStreams
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.UniStreams
import com.ditchoom.io.datagram.DatagramDelivery
import com.ditchoom.io.datagram.Datagrams
import com.ditchoom.outcome.CloseCode
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import kotlin.time.Duration

/**
 * An established WebTransport session (RFC 9220 + draft-ietf-webtrans-http3) — **platform-neutral**.
 *
 * This is the one type common code names. It is backed by:
 *  - jvm / android / native → an Extended-CONNECT session over HTTP/3 on QUIC (the `http3` module implements it, for a client and a server), and
 *  - the browser            → the platform's `WebTransport` object (HTTP/3 done inside the browser).
 *
 * A client opens one with [connectWebTransport]; a server is offered each as a [WebTransportOffer] and has a [WebTransportServerSession].
 * Both backings expose the same capabilities — streams + datagrams + graceful close — so neither is a throwing stub.
 *
 * ### Streams
 * A session opens and accepts streams as a QUIC connection does, with the same verbs of every carrier that has them:
 *  - **bidirectional** → [BidiStreams]: [open], [acceptEach], each a [WebTransportStream],
 *  - **unidirectional** → [UniStreams]: [openUni] (a [WebTransportSendStream]), [acceptUniEach] (a [WebTransportReceiveStream]).
 * A stream the peer opened lives as long as the block of the `acceptEach` that was handed it. Every stream of a session
 * answers a write or read after the session's end with that end. No byte of a WebTransport stream is ever a 0-RTT replay: a session
 * exists only after its CONNECT was answered, which a server does once the handshake is confirmed.
 *
 * Reads lend the bytes to a block ([com.ditchoom.io.ReceiveStream]'s `read`, `readEach`): valid only while it runs, `copy()` keeps
 * them. Datagrams are read the same way (`datagrams.receive { }`).
 */
@ExperimentalIoApi
@SubclassOptInRequired(InternalSocketApi::class)
@OptIn(InternalIoApi::class)
interface WebTransportSession :
    BidiStreams<WebTransportStream>,
    UniStreams<WebTransportSendStream, WebTransportReceiveStream> {
    /** The application protocol both ends agreed for the session. */
    val protocol: WebTransportProtocol

    /** The memory of the session's connection: what a protocol on its streams builds its bytes in. */
    val bufferFactory: BufferFactory

    /** The clock of the config the session was made with. */
    @InternalSocketApi
    @OptIn(ExperimentalSansIoApi::class)
    val clock: Clock

    /**
     * Suspends until the session ended, and answers how, the same to every caller: [End.PeerClosed] when the peer closed it, with its
     * code and reason, [End.WeClosed] when this side did, [End.PeerReset] when the peer reset it without a close, [End.Violated] when the peer
     * broke a rule of the protocol, [End.Lost] when the connection was lost, [End.WeReset] or [End.Threw] when this side cut it (its block
     * was cancelled, or threw). Only a close is ever told as a close.
     */
    suspend fun awaitEnd(): End

    /**
     * Suspends until the session is asked to wind down (`WT_DRAIN_SESSION`, or its connection's GOAWAY; draft section 4.7): finish what is under way,
     * start nothing new and [close]. The session stays usable meanwhile. The session's end, when it ended with nobody asking. A browser
     * that does not tell its page of a drain answers only at the end.
     */
    suspend fun awaitDrain(): Outcome<Unit, End>

    /**
     * The session's datagrams (draft section 4.4): the one datagram endpoint every transport shares: one peer (the server or client at
     * the other end), a send that never waits and answers [Datagrams.OnePeer.send]'s `DatagramSend`, and block-scoped receives
     * (`datagrams.receiveEach { }`). Unreliable, like the underlying QUIC DATAGRAM frame: [DatagramDelivery.Deduplicated], and the
     * oldest queued datagram is dropped under pressure. Closing it ends the datagram flow only; the session goes on.
     *
     * A session always carries datagrams, so this is the endpoint and not a `DatagramNegotiation` (a QUIC connection's is, because a
     * plain QUIC connection can lack them). WebTransport over HTTP/3 requires them (draft section 4.4, with RFC 9297 section 2.1.1):
     * a session is established only when the QUIC peer's `max_datagram_frame_size` transport parameter is above 0 (RFC 9221 section 3),
     * the HTTP/3 SETTINGS_H3_DATAGRAM = 1 came from the peer, and a WebTransport setting names a version this end speaks. A connection
     * whose peer lacks one refuses the CONNECT as [SessionNotOpened.CannotWebTransport.PeerDoesNotSupport], so no session exists without datagrams (0-RTT
     * included: there is no session before the CONNECT is answered). The browser backing answers its own datagram streams.
     *
     * Available on every platform with a WebTransport backing: JVM/Android, Linux, macOS and iOS (quiche carries datagrams and
     * HTTP/3's inbound streams together), and the browser, provided QUIC datagrams are enabled on the connection. tvOS/watchOS
     * have no QUIC engine, so a session never opens there.
     */
    val datagrams: Datagrams.OnePeer

    /**
     * Delivers what this side finished, then closes the session with [code], and answers what was left undelivered. No stream joins the
     * session from now on. What this side finished ([WebTransportSendStream.closeWrite], or the return of the block that had the stream) arrives
     * first; then the peer is told [code] (`WT_CLOSE_SESSION`, draft section 6), and the streams nobody finished end with the session.
     * The peer resets every stream of a session it is told is closed, so a close sent sooner would lose what is still on its way.
     *
     * W3C's own `close()` is that other call: it cuts every stream the page has, as [abort] does. This one waits, in a browser too, for the
     * finishes the page has not answered, before it calls the page's.
     *
     * Arrived means that the peer's machine acknowledged it, not that its app read it. A browser drops what its page has not read when it is told of
     * the close, so with a page at the other end, let the page close once it has everything, or have it answer that it does.
     *
     * All of it takes at most [within]. What the peer has not acknowledged by then is cut: the answer is [ShutdownReport.Incomplete] with a
     * [WebTransportSessionCut] then, and also when the session had ended before without a close; it is [ShutdownReport.Clean.HandedOver] otherwise (a browser never sees an acknowledgement; a native session leaves the bytes to its connection's own report), and no
     * implementation may say [ShutdownReport.Clean.Confirmed] without having seen it. The bytes
     * are in the report of the session's connection, which its observer is told. A caller that is cancelled goes at once, and the close goes on
     * without it, by the same limit.
     *
     * How the session ended is [awaitEnd]'s to say. The first of several closes gives the code, the text and the limit, and the others wait for
     * it; an [abort] cuts it short.
     *
     * The [code] is the meaning, in the app's own type ([CloseCode]); the peer reads it with `closedWith<ChatClose>()`. A code above 2^32 - 1 is
     * refused with [com.ditchoom.outcome.CodeOutOfRange] before anything is sent. To send words beside it, for a person's log, use the [close] that
     * takes a [WebTransportCloseText].
     *
     * ```kotlin given="session: WebTransportSession"
     * session.close(ChatClose.TooManyMessages)
     * ```
     */
    suspend fun close(
        code: CloseCode = WebTransportAppErrorCode.None,
        within: Duration = Shutdown.DEFAULT_WITHIN,
    ): ShutdownReport

    /**
     * [close] with [text] beside the code: the message of the session's close (draft section 6), at most 1024 bytes of UTF-8, checked already
     * ([WebTransportCloseText.of], refused typed above the limit). Read by the peer for a log and decided on by nobody.
     *
     * ```kotlin given="session: WebTransportSession"
     * val text = WebTransportCloseText.of("more than 100 a second").orReturn { return Outcome.failed(it) }
     * session.close(ChatClose.TooManyMessages, text)
     * ```
     */
    suspend fun close(
        code: CloseCode,
        text: WebTransportCloseText,
        within: Duration = Shutdown.DEFAULT_WITHIN,
    ): ShutdownReport

    /**
     * Closes the session at once with [code] and cuts every stream of it: what is still on its way is lost, and nothing is waited for
     * but the close itself. There is no default code: say why the work is thrown away. The code is checked as [close] checks it.
     */
    suspend fun abort(code: CloseCode)

    /** [abort] with [text] beside the code, as [close] sends one. */
    suspend fun abort(
        code: CloseCode,
        text: WebTransportCloseText,
    )
}

/** A session as the server that accepted it has it: it alone can ask for the session to be wound down, because a browser's page cannot. */
@ExperimentalIoApi
@SubclassOptInRequired(InternalSocketApi::class)
interface WebTransportServerSession : WebTransportSession {
    /**
     * Asks the client to wind the session down (`WT_DRAIN_SESSION`, sent once, whoever asks again); its [awaitDrain] answers. The session
     * stays usable until a side closes it. The session's end, when it ended before this side asked.
     */
    fun drain(): Outcome<Unit, End>
}
