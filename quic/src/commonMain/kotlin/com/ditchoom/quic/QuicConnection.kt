@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.quic

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.io.Arrival
import com.ditchoom.io.BidiStreams
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.IoDsl
import com.ditchoom.io.Lent
import com.ditchoom.io.StreamOpen
import com.ditchoom.io.UniStreams
import com.ditchoom.io.chunk.Leases
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Value
import com.ditchoom.quic.trust.CertificateHash
import com.ditchoom.sansio.CloseAsker
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.StreamOnThrow
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CoroutineDispatcher
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract

/**
 * A QUIC connection whose handshake completed, from [QuicConnection.Companion.connect]. Every call suspends, never blocks a thread, and is safe from a main
 * thread; a call resumes on its caller's dispatcher.
 *
 * A connection the peer has already closed is still handed out: its first read or write answers the end, and
 * [handshake] stays readable.
 */
@IoDsl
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

    /** Whether the connection is open, or how it ended. */
    fun life(): QuicConnectionLife

    /** Suspends until the connection has ended, and returns how. */
    suspend fun awaitEnd(): QuicConnectionEnd

    /**
     * Opens a bidirectional stream, waiting at the peer's stream limit as [wait] allows, and answers the stream or why none was
     * opened. The stream is reset with the connection if it is still open when the connection's block ends.
     */
    override suspend fun open(wait: Deadline): StreamOpen<QuicStream>

    /** Opens a stream this side only sends on. Waits and answers as [open] does. */
    override suspend fun openUni(wait: Deadline): StreamOpen<QuicSendStream>

    /**
     * Hands every bidirectional stream the peer opens to [each], as [BidiStreams.acceptEach] says, each as [Arrival.Confirmed] or,
     * when it arrived in 0-RTT data, [Arrival.Early]. Placed as [handleStreams]' handlers are. A second call for the same kind of
     * stream while one is running raises [QuicStreamsAlreadyHandledException].
     */
    override suspend fun acceptEach(each: suspend (Arrival<QuicStream>) -> Unit): End

    /** As [acceptEach], for the receive-only streams the peer opens. */
    override suspend fun acceptUniEach(each: suspend (Arrival<QuicReceiveStream>) -> Unit): End

    /**
     * Opens a bidirectional stream and runs [block] on it (the stream is its receiver, with every [com.ditchoom.io.ByteIn] and
     * [com.ditchoom.io.ByteOut] verb), placed by the library; answers [block]'s value, or why no
     * stream was opened, in which case [block] did not run. When [block] returns, a sending direction still open is
     * closed for writing and a receiving direction not read to its end is stopped; when it throws, both are reset with
     * [QuicAbortCodes.handlerFailed] and the exception reaches the caller. What a throw cuts is [onThrow]'s: the stream
     * only ([OnThrow.Cut], the default of a default owner), the stream finished as if [block] had returned
     * ([OnThrow.Finish]), or the whole connection ([StreamOnThrow.CutConnection]); [StreamOnThrow.Inherit] is the
     * connection's own. A block that is cancelled before it finished the stream resets it after what was written is
     * acknowledged, or at the write bound; a stream finished already keeps its FIN.
     *
     * [block] runs where [handleStreams]' handlers do, under the same rule for blocking work. The verb is the extension [openStream]
     * (`connection.openStream { }`), which tells the compiler [block] runs at most once, before it returns.
     */
    @InternalQuicApi
    suspend fun <R> openStreamBlock(
        wait: Deadline,
        onThrow: StreamOnThrow,
        block: @IoDsl suspend QuicStream.() -> R,
    ): StreamOpen<R>

    /** The member behind the [openSendStream] extension: runs [block] on a stream this side only sends on. */
    @InternalQuicApi
    suspend fun <R> openSendStreamBlock(
        wait: Deadline,
        onThrow: StreamOnThrow,
        block: @IoDsl suspend QuicSendStream.() -> R,
    ): StreamOpen<R>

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
     * The verb is the extension [handleStreams] (`connection.handleStreams { }`), which tells the compiler every run of
     * [handler] has returned before it does. It is not `AT_MOST_ONCE` or `EXACTLY_ONCE`: the handler runs once per stream,
     * on other coroutines, so it is [kotlin.contracts.InvocationKind.UNKNOWN] times, in place and never after the return.
     *
     * @throws QuicStreamsAlreadyHandledException when another call is handling this connection's streams.
     */
    @InternalQuicApi
    suspend fun handleStreamsBlock(
        onThrow: StreamOnThrow,
        handler: @IoDsl suspend QuicIncomingStream.() -> Unit,
    ): QuicConnectionEnd

    /**
     * Ends the connection [how] and answers what it left undelivered, once the connection has ended and quiche freed it:
     * its qlog and key log are written out whole by then, so a process may exit right after. A write, an open or a
     * datagram that comes after this call is refused at once, and the connection leaves its owner.
     *
     * [Shutdown.Graceful] delivers what was written, as far as the peer acknowledges it, then closes with no error, within
     * its limit; what is left at the limit is cut. [Shutdown.Immediate] closes at once with no error and drops what is
     * queued. A close of a connection that already ended, or is ending, is one close: the later call answers the same
     * report. [ShutdownReport.Clean] when nothing was left, else [ShutdownReport.Incomplete] with one [QuicUnfinished].
     */
    suspend fun close(how: Shutdown = Shutdown.Graceful()): ShutdownReport

    /** Ends the connection at once with [error] as its CONNECTION_CLOSE, dropping what is queued: [close]'s immediate end with a code of its own. */
    suspend fun abort(error: QuicError)

    /**
     * [close] for an owner or the library: [by] is who asked (what the observer's close fact says), and [why] is what an
     * [Unfinished] of a cut end says. The default is [close].
     */
    @InternalQuicApi
    suspend fun closeAs(
        how: Shutdown,
        by: CloseAsker,
        why: UnfinishedWhy,
    ): ShutdownReport = close(how)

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

    /** The connection's counters and its active path's estimates. Nothing is counted for it while nobody asks. */
    suspend fun stats(): QuicStatsRead

    /** The connection's RFC 9221 datagrams, both ways. */
    val datagrams: QuicDatagrams

    /**
     * Changes the connection's [StandbyLink] while it runs: never suspends or blocks, and is safe from a main thread.
     * The connection takes the change up on its own thread; of several, the last asked wins. [StandbyLink.OnDemand]
     * releases the standby link and gives up a move onto it that is not carrying yet; a connection the standby link
     * carries stays on it until its way back to the default link validates. Answers at once, as [StandbyLinkChange] says.
     */
    fun changeStandbyLink(link: StandbyLink): StandbyLinkChange =
        when (link) {
            is StandbyLink.OnDemand -> StandbyLinkChange.Asked
            is StandbyLink.KeepCellularReady -> StandbyLinkChange.Refused(QuicRefusal.Platform.StandbyLinkNotHeld)
        }

    companion object
}

/**
 * Opens a bidirectional stream and runs [block] on it: the stream is the receiver, with every [com.ditchoom.io.ByteIn] and
 * [com.ditchoom.io.ByteOut] verb. [block] runs at most once and has returned when this does, which the compiler knows, so a
 * `val` the block assigns can be read after. See [QuicConnection.openStreamBlock] for how the stream is completed.
 * It is placed by the library and runs where [QuicConnection.handleStreams]' handlers do, so it is not inline.
 */
@OptIn(ExperimentalContracts::class, InternalQuicApi::class)
suspend fun <R> QuicConnection.openStream(
    wait: Deadline = Deadline.UntilClosed,
    onThrow: StreamOnThrow = StreamOnThrow.Inherit,
    block: @IoDsl suspend QuicStream.() -> R,
): StreamOpen<R> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    return openStreamBlock(wait, onThrow, block)
}

/** Opens a stream this side only sends on and runs [block] on it, as [openStream] does for both directions. */
@OptIn(ExperimentalContracts::class, InternalQuicApi::class)
suspend fun <R> QuicConnection.openSendStream(
    wait: Deadline = Deadline.UntilClosed,
    onThrow: StreamOnThrow = StreamOnThrow.Inherit,
    block: @IoDsl suspend QuicSendStream.() -> R,
): StreamOpen<R> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    return openSendStreamBlock(wait, onThrow, block)
}

/** [handleStreams] where a throw out of [handler] is what the connection's owner says; the form that takes a function reference. */
suspend fun QuicConnection.handleStreams(handler: @IoDsl suspend QuicIncomingStream.() -> Unit): QuicConnectionEnd =
    handleStreams(StreamOnThrow.Inherit, handler)

/**
 * Runs [handler] once for every stream the peer opens, with the stream as its receiver, and answers how the connection ended
 * once it has and every handler has returned: see [QuicConnection.handleStreamsBlock] for how the streams are placed and
 * completed. The contract is [InvocationKind.UNKNOWN] (a handler runs once per stream, on the stream's own coroutine, and
 * never after this returns): the compiler cannot count the runs, so a handler cannot assign a `val`, but it knows they are in
 * place, so a `var` it assigns can be read after.
 */
@OptIn(ExperimentalContracts::class, InternalQuicApi::class)
suspend fun QuicConnection.handleStreams(
    onThrow: StreamOnThrow = StreamOnThrow.Inherit,
    handler: @IoDsl suspend QuicIncomingStream.() -> Unit,
): QuicConnectionEnd {
    contract { callsInPlace(handler, InvocationKind.UNKNOWN) }
    return handleStreamsBlock(onThrow, handler)
}

/**
 * Suspends until a datagram arrived, then runs [block] once with every datagram the connection holds, each lent guarded:
 * `receive { forEach { handle(readInt()) } }`. The batch and each datagram's bytes are valid only inside [block]; a use after
 * throws [com.ditchoom.io.LentAfterScope]. One receive runs at a time: another while it runs answers
 * [DatagramReceive.NotReceived.ReceiverBusy]. A receive cancelled before the batch is taken takes nothing.
 */
@OptIn(ExperimentalContracts::class, InternalQuicApi::class)
suspend inline fun <R> QuicDatagrams.receive(crossinline block: LentBatch.() -> R): DatagramReceive<R> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    return receiveBatch { raw -> LentBatch(raw).block() }
}

/** What [QuicConnection.changeStandbyLink] answered. */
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
 * Sends a connection's RFC 9221 datagrams. A send never suspends and never throws a refusal: it puts the datagram in the
 * connection's send queue, or answers why not. A datagram is never retransmitted.
 */
interface QuicDatagramSender {
    /**
     * Queues [payload]'s remaining bytes as one datagram. [payload] is read and never moved, so one buffer may be sent by
     * several threads at once. The bytes are copied into the send queue: [payload] is borrowed for the call and never freed or kept,
     * so the caller frees it, whatever the answer ([DatagramSend.Queued] or any refusal).
     */
    fun send(payload: ReadBuffer): DatagramSend

    /**
     * Encodes [value] with [encoder] on the caller's thread straight into the send queue, as one datagram. [value] is
     * read and never moved, so one value may be sent by several threads at once. A value whose encoding is larger than one datagram carries is [NeverThis.TooLarge], and nothing is
     * queued; no refusal is an exception. [encoder] must not suspend or block. An exception [encoder] throws is rethrown
     * unchanged, with nothing queued.
     */
    fun <T> send(
        value: T,
        encoder: Encoder<T>,
    ): DatagramSend
}

/**
 * A connection's RFC 9221 datagrams: [send] as [QuicDatagramSender] says, and [receive] in batches of guarded [Lent] datagrams. A datagram is never
 * retransmitted, and one that arrives while the receive queue is full is dropped and counted.
 */
interface QuicDatagrams : QuicDatagramSender {
    /**
     * The member behind the [receive] extension: suspends until a datagram arrived, then runs [block] once with every
     * datagram the connection holds, read in place in its receive queue, and answers what it made of them. One receive runs
     * at a time: another while it runs answers [DatagramReceive.NotReceived.ReceiverBusy]. The raw batch is valid only inside
     * [block] and nothing guards a use of it after; the public [receive] lends each datagram guarded. A receive cancelled
     * before the batch is taken takes nothing. The datagrams received before the connection ended are still received after
     * it, oldest first, then the end; those no receive took are freed when the connection is closed.
     */
    @InternalQuicApi
    suspend fun <R> receiveBatch(block: (QuicDatagramBatch) -> R): DatagramReceive<R>

    /**
     * Receives batch after batch, [each] datagram's buffer in turn on the thread the receive resumed on, until no datagram
     * will arrive, and answers why; it holds the receiver throughout. The buffer [each] sees is valid only during that call
     * and nothing guards a use of it after: the public verb is [receiveEach], which lends each datagram guarded.
     */
    @InternalQuicApi
    suspend fun receiveBuffers(each: (ReadBuffer) -> Unit): DatagramReceive.NotReceived {
        val take: (QuicDatagramBatch) -> Unit = { batch -> batch.forEach(each) }
        while (true) {
            when (val received = receiveBatch(take)) {
                is DatagramReceive.Batch -> Unit
                is DatagramReceive.NotReceived -> return received
            }
        }
    }
}

/**
 * Receives datagram after datagram until none will arrive, and answers why: [each] runs on each, in order, with the datagram's
 * bytes as its receiver (`receiveEach { handle(readInt()) }`), on the thread the receive resumed on. The bytes are lent, as a
 * stream read's are: valid only while [each] runs, and a use after it, a later datagram's included, throws
 * [com.ditchoom.io.LentAfterScope]. [com.ditchoom.io.Lent.copy] what must outlive it. One receive runs at a time, as for
 * [QuicDatagrams.receive].
 *
 * ```
 * connection.datagrams.receiveEach { connection.datagrams.send(unguarded()) }   // an echo
 * ```
 */
@OptIn(InternalIoApi::class, InternalQuicApi::class)
suspend inline fun QuicDatagrams.receiveEach(crossinline each: Lent.() -> Unit): DatagramReceive.NotReceived {
    val stripe = Leases.stripe()
    return receiveBuffers { datagram ->
        val lease = Leases.lend(datagram, stripe)
        try {
            Lent(lease).each()
        } finally {
            Leases.end(lease)
        }
    }
}

/** Queues the lent bytes of a datagram receive as one datagram, in place: an echo is `receiveEach { datagrams.send(this) }`. */
@OptIn(InternalIoApi::class)
fun QuicDatagramSender.send(lent: Lent): DatagramSend = send(lent.unguarded())

/**
 * [QuicDatagrams.receiveEach], each datagram decoded with [decoder] in place and its value handed to [each]; a value that
 * is a view of the datagram is valid only during that call. What [decoder] or [each] throws ends the receive and is
 * rethrown.
 */
suspend inline fun <T> QuicDatagrams.receiveEach(
    decoder: Decoder<T>,
    crossinline each: (T) -> Unit,
): DatagramReceive.NotReceived = receiveBuffers { datagram -> each(decoder.decode(datagram, DecodeContext.Empty)) }

/** What a connection's completed handshake settled. */
class QuicHandshakeFacts(
    /** The one protocol both sides agreed on (RFC 7301). */
    val applicationProtocol: ApplicationProtocol,
    /** How the handshake used a session ticket. */
    val resumption: QuicResumptionOutcome,
    /** The certificate the peer presented, by the SHA-256 of its leaf. */
    val peerLeaf: QuicPeerLeaf,
)

/** The leaf certificate a connection's peer presented in its handshake. */
sealed interface QuicPeerLeaf {
    /** The peer presented a certificate; [sha256] is the SHA-256 of its leaf's DER encoding. */
    @Value
    class Presented(
        val sha256: CertificateHash,
    ) : QuicPeerLeaf {
        override fun toString(): String = "Presented($sha256)"
    }

    /** The peer presented none: a client asked for no certificate, or quiche could not hand it over. */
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

/** A second [QuicConnection.handleStreams] while a first is still handling the connection's streams. */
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
