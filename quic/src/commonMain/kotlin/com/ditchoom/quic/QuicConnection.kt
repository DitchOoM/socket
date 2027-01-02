@file:OptIn(ExperimentalSansIoApi::class, ExperimentalIoApi::class)
@file:MustUseReturnValues

package com.ditchoom.quic

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.io.BidiStreams
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.IoDsl
import com.ditchoom.io.StreamNotOpened
import com.ditchoom.io.UniStreams
import com.ditchoom.io.datagram.DatagramNegotiation
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.outcome.CloseCode
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.CloseAsker
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.StreamOnThrow
import com.ditchoom.transport.handedOver
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateHash
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.StateFlow
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract
import kotlin.time.Duration

/**
 * A QUIC connection whose handshake completed, from [QuicConnection.Companion.connect]. Every call suspends, never blocks a thread, and is safe from a main
 * thread; a call resumes on its caller's dispatcher.
 *
 * A connection the peer has already closed is still handed out: its first read or write answers the end, and
 * [handshake] stays readable.
 */
@IoDsl
@SubclassOptInRequired(InternalSocketApi::class)
interface QuicConnection :
    BidiStreams<QuicStream>,
    UniStreams<QuicSendStream, QuicReceiveStream> {
    val identity: QuicConnectionIdentity

    /** What the completed handshake settled. Readable for as long as the connection is referenced, ended or not. */
    val handshake: QuicHandshakeFacts

    /** Makes the native memory a [QuicSendStream] writes from. */
    val bufferFactory: BufferFactory

    /**
     * The thread that serves this connection, as a dispatcher: in `withContext(connection.dispatcher)` a read that waited and a
     * stream's send take no thread hop, which shortens a round trip. Its steps run one at a time.
     *
     * Nothing run here may block: that thread serves other connections too, and a blocked one can neither send nor receive.
     * In particular `runBlocking` here, waiting on this connection, never returns. After the connection ended a step still
     * runs: on that thread, or, once the library stopped it, on `Dispatchers.Default`.
     */
    val dispatcher: CoroutineDispatcher

    /**
     * Whether the peer answers now. It changes once when the peer stops answering, within seconds, and once when it answers again; the connection asks nothing extra
     * for it. After the end it stays as it was: [life] says how the connection ended.
     */
    val answering: StateFlow<PeerAnswering>

    /** Whether the connection is open, or how it ended. */
    fun life(): QuicConnectionLife

    /**
     * Suspends until the connection has ended, and answers how, in the words every transport uses. What only QUIC knows of it (which of the
     * peer's transport errors, what the network was doing) is in [life] from then on: [QuicConnectionLife.Ended].
     */
    suspend fun awaitEnd(): End = awaitQuicEnd().asEnd()

    /** [awaitEnd] in QUIC's own detail, for the protocols over this one. */
    @InternalQuicApi
    suspend fun awaitQuicEnd(): QuicConnectionEnd

    /**
     * Opens a bidirectional stream, waiting at the peer's stream limit as [wait] allows, and answers the stream or why none was
     * opened. The stream is reset with the connection if it is still open when the connection's block ends.
     */
    override suspend fun open(wait: Deadline): Outcome<QuicStream, StreamNotOpened>

    /** Opens a stream this side only sends on. Waits and answers as [open] does. */
    override suspend fun openUni(wait: Deadline): Outcome<QuicSendStream, StreamNotOpened>

    /**
     * Hands every bidirectional stream the peer opens to [each], as [BidiStreams.acceptEach] says: one that arrived in 0-RTT data is handed
     * over once the handshake completed, and never when it did not. Placed as [acceptEachStream]' handlers are. A second call for the same kind
     * of stream while one is running raises [QuicStreamsAlreadyHandledException].
     */
    override suspend fun acceptEach(each: suspend (QuicStream) -> Unit): End

    /** As [acceptEach], for the receive-only streams the peer opens. */
    override suspend fun acceptUniEach(each: suspend (QuicReceiveStream) -> Unit): End

    /**
     * Opens a bidirectional stream and runs [block] on it (the stream is its receiver, with every [com.ditchoom.io.ByteIn] and
     * [com.ditchoom.io.ByteOut] verb), placed by the library; answers [block]'s value, or why no
     * stream was opened, in which case [block] did not run. When [block] returns, a sending direction still open is
     * closed for writing and a receiving direction not read to its end is stopped; when it throws, a direction still open is reset with
     * [QuicAbortCodes.handlerFailed] and the exception reaches the caller. What a throw cuts is [onThrow]'s: the stream
     * only ([OnThrow.Cut], the default of a default owner), the stream finished as if [block] had returned
     * ([OnThrow.Finish]), or the whole connection ([StreamOnThrow.CutConnection]); [StreamOnThrow.Inherit] is the
     * connection's own. A block that is cancelled before it finished the stream resets it after what was written is
     * acknowledged, or at the write bound; a stream finished already keeps its FIN.
     *
     * [block] runs where [acceptEachStream]' handlers do, under the same rule for blocking work. The verb is the extension [openStream]
     * (`connection.openStream { }`), which tells the compiler [block] runs at most once, before it returns.
     */
    @InternalQuicApi
    suspend fun <R> openStreamBlock(
        wait: Deadline,
        onThrow: StreamOnThrow,
        block: @IoDsl suspend QuicStream.() -> R,
    ): Outcome<R, StreamNotOpened>

    /** The member behind the [openSendStream] extension: runs [block] on a stream this side only sends on. */
    @InternalQuicApi
    suspend fun <R> openSendStreamBlock(
        wait: Deadline,
        onThrow: StreamOnThrow,
        block: @IoDsl suspend QuicSendStream.() -> R,
    ): Outcome<R, StreamNotOpened>

    /**
     * Runs [handler] once for every stream the peer opens, placed by the library, and returns how the connection ended
     * once it has and every handler has returned. One stream's handler, with the coroutines it launches, runs one step at a
     * time and in order. The handlers of different streams may run at the same time: each starts on the connection's
     * thread, and the library moves one whose steps run long, or crowd that thread, to its worker threads, and back once
     * it is calm. State a connection's handlers share must be synchronized.
     *
     * A handler that runs in a dispatcher of its own stays there: in `withContext(connection.dispatcher)` on the
     * connection's thread, never moved; in any other dispatcher off it.
     *
     * When [handler] returns, the stream is completed as [openStream]'s block form completes it; when it throws, the
     * stream is reset with [QuicAbortCodes.handlerFailed], and the other streams and the connection go on, unless [onThrow]
     * says otherwise as for [openStream]. Once the
     * connection ends no stream call waits, and each handler runs to its own return.
     *
     * A handler that blocks its thread holds up whatever else runs there until the library moves it: blocking work goes
     * in `withContext(Dispatchers.IO)`.
     *
     * The verb is the extension [acceptEachStream] (`connection.acceptEachStream { }`), which tells the compiler every run of
     * [handler] has returned before it does. It is not `AT_MOST_ONCE` or `EXACTLY_ONCE`: the handler runs once per stream,
     * on other coroutines, so it is [kotlin.contracts.InvocationKind.UNKNOWN] times, in place and never after the return.
     *
     * @throws QuicStreamsAlreadyHandledException when another call is handling this connection's streams.
     */
    @InternalQuicApi
    suspend fun acceptEachStreamBlock(
        onThrow: StreamOnThrow,
        handler: @IoDsl suspend QuicIncomingStream.() -> Unit,
    ): End

    /**
     * Delivers what was written, then ends the connection with the application's [code], and answers what was left undelivered, once
     * the connection has ended and the engine freed it: its qlog and key log are written out whole by then, so a process may exit right after. A
     * write, an open or a datagram that comes after this call is refused at once, and the connection leaves its owner.
     *
     * The [code] is the meaning, in the app's own type ([CloseCode]); the peer reads it with `closedWith<ChatClose>()`. A code outside 0 to 2^62 - 1
     * is refused with [com.ditchoom.outcome.CodeOutOfRange] before anything is sent. QUIC's own error codes are the engine's to send, never an
     * application's. To send words beside the code, for a person's log, use the [close] that takes a [QuicCloseText].
     *
     * ```kotlin given="connection: QuicConnection"
     * connection.close(ChatClose.TooManyMessages)
     * ```
     *
     * Delivered means acknowledged by the peer. The close waits for that [within] at most; what is left then is cut and is in the report:
     * [ShutdownReport.Clean.Confirmed] when nothing was left (every stream byte was seen acknowledged; an end whose accounts could not be read
     * out says [ShutdownReport.Clean.HandedOver]), else [ShutdownReport.Incomplete] with one [QuicUnfinished]. A close of a connection that
     * already ended, or is ending, is one close: the first one's code goes to the peer, and the later call answers the same report. An [abort]
     * during it cuts the wait short with its own code. To end at once from the start, [abort]. A connection whose handshake has not completed has
     * no protected packet to put a code or a text in: the peer is told that the application closed, and no more (RFC 9000 section 10.2.3).
     */
    suspend fun close(
        code: CloseCode = QuicAppErrorCode(0),
        within: Duration = Shutdown.DEFAULT_WITHIN,
    ): ShutdownReport

    /**
     * [close] with [text] beside the code: the reason phrase of CONNECTION_CLOSE (RFC 9000 section 19.19), read by the peer for its log, and never
     * decided on by anyone. The text is checked already ([QuicCloseText.of]: at most 512 bytes, refused typed above it); a text made from a buffer
     * has its bytes lent until this call has returned.
     *
     * ```kotlin given="connection: QuicConnection"
     * val text = QuicCloseText.of("more than 100 a second").orReturn { return Outcome.failed(it) }
     * connection.close(ChatClose.TooManyMessages, text)
     * ```
     */
    suspend fun close(
        code: CloseCode,
        text: QuicCloseText,
        within: Duration = Shutdown.DEFAULT_WITHIN,
    ): ShutdownReport

    /**
     * Ends the connection at once with the application's [code], and drops what was not delivered: nothing is waited for but the
     * end itself. There is no default code: say why the work is thrown away. The code is checked as [close] checks it.
     */
    suspend fun abort(code: CloseCode)

    /** [abort] with [text] beside the code, as [close] sends one. */
    suspend fun abort(
        code: CloseCode,
        text: QuicCloseText,
    )

    /**
     * The end an owner or the library asks for: [by] is who asked (what the observer's close fact says), and [why] is what an
     * [Unfinished][com.ditchoom.sansio.Unfinished] of a cut end says. No application chose a code, so an engine sends QUIC's own NO_ERROR, or the
     * failed handler's code after a throw. The default is for a connection with no engine under it: [close], or [abort].
     */
    @InternalQuicApi
    suspend fun closeAs(
        how: Shutdown,
        by: CloseAsker,
        why: UnfinishedWhy,
    ): ShutdownReport =
        when (how) {
            is Shutdown.Graceful -> close(within = how.within)
            is Shutdown.Immediate -> {
                abort(QuicAppErrorCode(0))
                // An abort drops what was not delivered and counts none of it: nothing is known to be missing, and nothing was seen arriving.
                handedOver()
            }
        }

    /**
     * The end of a connection's block that reports no error (it returned, it was cancelled, or it threw and the throw rule finishes): the
     * application chose no time, so the connection closes with NO_ERROR as [QuicOptions.closeLinger] says. [why] is what an
     * [Unfinished][com.ditchoom.sansio.Unfinished] of a cut end says. The default is for a connection with no engine under it: a graceful [closeAs].
     */
    @InternalQuicApi
    suspend fun closeAtBlockEnd(why: UnfinishedWhy): ShutdownReport = closeAs(Shutdown.Graceful(), CloseAsker.App, why)

    /**
     * Runs [action] once when the connection has ended, on the thread that ended it, or at once when it has. A connection
     * that cannot say it ended never runs it. What an owner uses to free the connection's place.
     */
    @InternalQuicApi
    fun onEnded(action: () -> Unit) = Unit

    /**
     * A protocol on top of this connection (HTTP/3) asks to be told before a graceful close, and to add what it left to the
     * connection's report. A connection takes one layer; a second replaces the first.
     */
    @InternalQuicApi
    fun layerAbove(layer: QuicLayerAbove) = Unit

    /** The connection is on an owner whose throw rule is [onThrow]: what a stream block's throw cuts when the block says [StreamOnThrow.Inherit]. */
    @InternalQuicApi
    fun ownedWith(onThrow: OnThrow) = Unit

    /** A connection's block ended: the streams opened in the plain form that are still open are reset with [QuicAbortCodes.writeCut] and stopped. */
    @InternalQuicApi
    fun blockEnded() = Unit

    /**
     * Tells [heard], once, which of [streams] the peer has not acknowledged whole, the end included: none as soon as all of them are, else those
     * still owed after [within]. Each of [streams] was finished, or its finish or reset is on its way; one that was reset, or that the peer stopped, owes
     * nothing. [heard] runs inside the connection, on its loop: it must return at once. It does not run when the connection ended first, whose
     * end tells what was left. A connection that cannot tell what was acknowledged answers none at once.
     */
    @InternalQuicApi
    fun whenAcknowledged(
        streams: List<QuicStreamId>,
        within: Duration,
        heard: (List<QuicStreamId>) -> Unit,
    ) = heard(emptyList())

    /**
     * Tells [heard], once, how many streams the peer had opened, of both kinds, when the connection looked: every stream of a datagram it had taken in
     * before this call is counted, whether or not [acceptEach] and [acceptUniEach] have handed it over yet. [heard] runs inside the connection, on its
     * loop, or at once when the connection has ended: it must return at once. A connection that cannot tell answers 0.
     */
    @InternalQuicApi
    fun peerStreamsSoFar(heard: (Long) -> Unit) = heard(0L)

    /** The connection's counters and its paths. Nothing is counted for it while nobody asks. */
    suspend fun stats(): QuicStatsRead

    /**
     * Whether the connection carries RFC 9221 datagrams, and when it does, them: [DatagramNegotiation.Negotiated] holds the one datagram
     * endpoint every transport shares (one peer, the connection's remote end; a send that never waits and answers
     * [com.ditchoom.io.datagram.DatagramSend]; block-scoped receives). A datagram is never retransmitted
     * ([com.ditchoom.io.datagram.DatagramDelivery.Deduplicated]). Closing the endpoint ends the datagram flow only; the connection goes on.
     *
     * **Negotiated** when this end enabled datagrams ([DatagramSupport.Enabled], which advertises `max_datagram_frame_size`) and the
     * peer's transport parameters carry a `max_datagram_frame_size` above 0 (RFC 9221 section 3: the parameter's absence, or its default
     * of 0, means the endpoint does not support DATAGRAM frames). Otherwise [DatagramNegotiation.NotNegotiated], and there is no
     * endpoint to send on or receive from.
     *
     * **When it is known.** The answer is fixed before a caller can hold the connection: the connection a client's connect hands the
     * block, and the one a server's accept hands its block, are handed once their handshake settled it, and the peer's transport
     * parameters are part of the handshake (RFC 9000 section 7.4). That includes 0-RTT: a client's early-data block
     * ([com.ditchoom.quic.session.QuicResumption.ResumeWithEarlyData], a [com.ditchoom.quic.session.QuicEarlyDataScope]) has no datagram
     * endpoint and runs before there is a connection to ask, and a server's connection at its accepted 0-RTT already has the client's
     * parameters, which came in the ClientHello. So there is no property that can be read before the answer exists.
     */
    val datagrams: DatagramNegotiation

    /** The same datagram queue as [datagrams], for a protocol on top that encodes its own framing straight into a send slot. */
    @InternalQuicApi
    val encodedDatagrams: EncodedDatagramNegotiation

    /**
     * Whether this connection can change the network it runs on: [QuicNetwork.Moves], which alone has `changeStandbyLink`, or
     * [QuicNetwork.Stays] and why. Settled by the time the connection is handed out, and it does not change.
     */
    val network: QuicNetwork

    companion object
}

/**
 * Opens a bidirectional stream and runs [block] on it: the stream is the receiver, with every [com.ditchoom.io.ByteIn] and
 * [com.ditchoom.io.ByteOut] verb. [block] runs at most once and has returned when this does, which the compiler knows, so a
 * `val` the block assigns can be read after. See [QuicConnection.openStreamBlock] for how the stream is completed.
 * It is placed by the library and runs where [QuicConnection.acceptEachStream]' handlers do, so it is not inline.
 */
@OptIn(ExperimentalContracts::class)
suspend fun <R> QuicConnection.openStream(
    wait: Deadline = Deadline.UntilClosed,
    onThrow: StreamOnThrow = StreamOnThrow.Inherit,
    block: @IoDsl suspend QuicStream.() -> R,
): Outcome<R, StreamNotOpened> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    return openStreamBlock(wait, onThrow, block)
}

/** Opens a stream this side only sends on and runs [block] on it, as [openStream] does for both directions. */
@OptIn(ExperimentalContracts::class)
suspend fun <R> QuicConnection.openSendStream(
    wait: Deadline = Deadline.UntilClosed,
    onThrow: StreamOnThrow = StreamOnThrow.Inherit,
    block: @IoDsl suspend QuicSendStream.() -> R,
): Outcome<R, StreamNotOpened> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    return openSendStreamBlock(wait, onThrow, block)
}

/** [acceptEachStream] where a throw out of [handler] is what the connection's owner says; the form that takes a function reference. */
suspend fun QuicConnection.acceptEachStream(handler: @IoDsl suspend QuicIncomingStream.() -> Unit): End =
    acceptEachStream(StreamOnThrow.Inherit, handler)

/**
 * The block form of [QuicConnection.acceptEach] and [QuicConnection.acceptUniEach] together: runs [handler] once for every stream the
 * peer opens, of either kind, with the stream as its receiver (reads of one that came in 0-RTT data wait for the handshake), and answers how the connection ended
 * once it has and every handler has returned: see [QuicConnection.acceptEachStreamBlock] for how the streams are placed and
 * completed. The contract is [InvocationKind.UNKNOWN] (a handler runs once per stream, on the stream's own coroutine, and
 * never after this returns): the compiler cannot count the runs, so a handler cannot assign a `val`, but it knows they are in
 * place, so a `var` it assigns can be read after.
 */
@OptIn(ExperimentalContracts::class)
suspend fun QuicConnection.acceptEachStream(
    onThrow: StreamOnThrow = StreamOnThrow.Inherit,
    handler: @IoDsl suspend QuicIncomingStream.() -> Unit,
): End {
    contract { callsInPlace(handler, InvocationKind.UNKNOWN) }
    return acceptEachStreamBlock(onThrow, handler)
}

/** What [QuicNetwork.Moves.changeStandbyLink] answered. */
sealed interface StandbyLinkChange {
    /** The connection takes the change up on its own thread. */
    data object Asked : StandbyLinkChange

    /** The link cannot be held for this connection, for [refusal]; nothing changed. */
    @Value
    class Refused(
        val refusal: QuicRefusal,
    ) : StandbyLinkChange

    /** The connection has ended: nothing changed. */
    data object Ended : StandbyLinkChange
}

/**
 * [QuicConnection.datagrams]'s answer for [EncodedDatagrams]: negotiated as the public answer is, so a protocol that frames its own
 * datagrams cannot encode into a queue the peer never agreed to.
 */
@InternalQuicApi
sealed interface EncodedDatagramNegotiation {
    /** The peer agreed: [encoded] is the connection's datagram send queue. */
    @Value
    class Negotiated(
        val encoded: EncodedDatagrams,
    ) : EncodedDatagramNegotiation

    /** The peer, or this end, did not agree to carry datagrams. */
    data object NotNegotiated : EncodedDatagramNegotiation
}

/**
 * A connection's datagram send queue, for a protocol that frames its own datagrams (WebTransport's Quarter Stream ID): the same
 * queue [QuicConnection.datagrams] sends to, with the datagram encoded in place. Like every datagram send it never waits.
 */
@InternalQuicApi
interface EncodedDatagrams {
    /**
     * Encodes [value] with [encoder] on the caller's thread straight into the send queue, as one datagram. [value] is read and never
     * moved. A value whose encoding is larger than [com.ditchoom.io.datagram.Datagrams.maxPayload] is `Dropped.TooBig` and nothing is queued. [encoder] must not
     * suspend or block. An exception [encoder] throws is rethrown unchanged, with nothing queued.
     */
    fun <T> send(
        value: T,
        encoder: Encoder<T>,
    ): DatagramSend
}

/** What a connection's completed handshake settled. */
class QuicHandshakeFacts
    @InternalQuicApi
    constructor(
        /** The one protocol both sides agreed on (RFC 7301). */
        val applicationProtocol: ApplicationProtocol,
        /** How the handshake used a session ticket. */
        val resumption: QuicResumptionOutcome,
        /** The certificate the peer presented, by the SHA-256 of its leaf. */
        val peerLeaf: QuicPeerLeaf,
        /** Whether the connection can move to another network, and why not when it cannot. */
        val migration: QuicMigration,
    )

/**
 * The leaf certificate a connection's peer presented in its handshake.
 *
 * A server using [com.ditchoom.transport.tls.ClientAuth.Required] admits only clients authenticated against its named
 * authorities. [com.ditchoom.transport.tls.ClientAuth.Optional] also serves a client that sends no certificate, reported
 * as [NotPresented]. Check [Presented] before granting access to a particular client.
 * [Presented] says that one of the named authorities vouches for the client, not which client it is: compare
 * [sha256][Presented.sha256] with the certificates you know for that. A server that names no authority asks for no certificate and always
 * reads [NotPresented].
 */
sealed interface QuicPeerLeaf {
    /** The peer presented a certificate; [sha256] is the SHA-256 of its leaf's DER encoding. */
    @Value
    class Presented(
        val sha256: CertificateHash,
    ) : QuicPeerLeaf {
        override fun toString(): String = "Presented($sha256)"
    }

    /** The peer presented none: a client that was asked for one and has none, or was not asked, or quiche could not hand it over. */
    data object NotPresented : QuicPeerLeaf
}

/** Whether a connection is open, or how it ended. */
sealed interface QuicConnectionLife {
    data object Open : QuicConnectionLife

    /** Ended as [end] says; [network] is what the network was doing then, read once as it ended. */
    @Value
    class Ended(
        val end: QuicConnectionEnd,
        val network: NetworkAtClose,
    ) : QuicConnectionLife
}

/** A second [QuicConnection.acceptEachStream] while a first is still handling the connection's streams. */
@InternalQuicApi
class QuicStreamsAlreadyHandledException : IllegalStateException("this connection's streams are already handled")

/**
 * What a protocol over a [QuicConnection] owes the connection's close: its own goodbye before a graceful one (HTTP/3's GOAWAY,
 * then waiting for the requests in flight), and its own account of what it left undelivered. The connection's owner ends the
 * connection only; the layer rides on that end, so the upper layer always ends first.
 */
@InternalQuicApi
interface QuicLayerAbove {
    /**
     * Says the layer's goodbye and returns once nothing it carries is in flight. A graceful close calls it before the
     * connection's own close, within the close's limit; it gives way to cancellation.
     */
    suspend fun finish()

    /** What the layer still owed when the connection ended, as its own [com.ditchoom.sansio.Unfinished] entries; empty when nothing. */
    fun owed(
        at: com.ditchoom.sansio.Where.Link,
        why: UnfinishedWhy,
        left: QuicLeft,
    ): List<com.ditchoom.sansio.Unfinished>
}

/**
 * What the connection itself left undelivered, shown to the layer above it when it gives its own account: the layer picks out
 * the streams and the datagrams that are its own. The connection's [QuicUnfinished] lists all of them as well.
 */
@InternalQuicApi
class QuicLeft(
    val streams: List<QuicStreamUnfinished>,
    val datagramsNotSent: Int,
)
