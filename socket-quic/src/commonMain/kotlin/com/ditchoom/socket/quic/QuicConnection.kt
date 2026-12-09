package com.ditchoom.socket.quic

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.socket.ApplicationProtocol
import com.ditchoom.socket.ConnectionDsl
import com.ditchoom.socket.quic.trust.CertificateHash
import kotlinx.coroutines.CoroutineDispatcher
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A QUIC connection whose handshake completed, from [QuicConnection.Companion.connect]. Every call suspends, never blocks a thread, and is safe from a main
 * thread; a call resumes on its caller's dispatcher.
 *
 * A connection the peer has already closed is still handed out: its first read or write answers the end, and
 * [handshake] stays readable.
 */
@ConnectionDsl
interface QuicConnection {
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
     * Opens a bidirectional stream, waiting at the peer's stream limit as the connection's [StreamOpenPolicy] says, and
     * answers the stream or why none was opened. The stream is reset with the connection if it is still open when the
     * connection's block ends.
     */
    suspend fun openStream(): StreamOpen<QuicStream>

    /**
     * Opens a bidirectional stream and runs [block] on it, placed by the library; answers [block]'s value, or why no
     * stream was opened, in which case [block] did not run. When [block] returns, a sending direction still open is
     * finished and a receiving direction not read to its end is stopped; when it throws, both are reset with
     * [QuicAbortCodes.handlerFailed] and the exception reaches the caller.
     *
     * [block] runs where [handleStreams]' handlers do, under the same rule for blocking work.
     */
    suspend fun <R> openStream(block: suspend (QuicStream) -> R): StreamOpen<R>

    /** Opens a stream this side only sends on. Waits and answers as [openStream] does. */
    suspend fun openSendStream(): StreamOpen<QuicSendStream>

    /** Opens a stream this side only sends on and runs [block] on it, as [openStream] does for both directions. */
    suspend fun <R> openSendStream(block: suspend (QuicSendStream) -> R): StreamOpen<R>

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
     * stream is reset with [QuicAbortCodes.handlerFailed], and the other streams and the connection go on. Once the
     * connection ends no stream call waits, and each handler runs to its own return.
     *
     * A handler that blocks its thread holds up whatever else runs there until the library moves it: blocking work goes
     * in `withContext(Dispatchers.IO)`.
     *
     * @throws QuicStreamsAlreadyHandledException when another call is handling this connection's streams.
     */
    suspend fun handleStreams(handler: suspend (QuicIncomingStream) -> Unit): QuicConnectionEnd

    /**
     * Closes the connection as [choice] says and returns how the close went, once the connection has ended and quiche
     * freed it: its qlog and key log are written out whole by then, so a process may exit right after. A write, an
     * open or a datagram that comes after this call is refused at once.
     */
    suspend fun close(choice: QuicCloseChoice = QuicCloseChoice.Graceful()): QuicCloseOutcome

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

/** What [QuicConnection.changeStandbyLink] answered. */
sealed interface StandbyLinkChange {
    /** The connection takes the change up on its own thread. */
    data object Asked : StandbyLinkChange

    /** The link cannot be held for this connection, for [refusal]; nothing changed. */
    data class Refused(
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
     * several threads at once.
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
 * A connection's RFC 9221 datagrams: [send] as [QuicDatagramSender] says, and [receive] in batches. A datagram is never
 * retransmitted, and one that arrives while the receive queue is full is dropped and counted.
 */
interface QuicDatagrams : QuicDatagramSender {
    /**
     * Suspends until a datagram arrived, then runs [block] once with every datagram the connection holds, read in place
     * in its receive queue, and answers what it made of them. One receive runs at a time: another while it runs answers
     * [DatagramReceive.NotReceived.ReceiverBusy]. The batch is valid only inside [block]. A receive cancelled before
     * the batch is taken takes nothing. The datagrams received before the connection ended are still received after
     * it, oldest first, then the end; those no receive took are freed when the connection is closed.
     */
    suspend fun <R> receive(block: (QuicDatagramBatch) -> R): DatagramReceive<R>

    /**
     * Receives batch after batch, [each] datagram in turn on the thread the receive resumed on, until no datagram will
     * arrive, and answers why; it holds the receiver throughout. The buffer [each] sees is valid only during that call.
     */
    suspend fun receiveEach(each: (ReadBuffer) -> Unit): DatagramReceive.NotReceived {
        val take: (QuicDatagramBatch) -> Unit = { batch -> batch.forEach(each) }
        while (true) {
            when (val received = receive(take)) {
                is DatagramReceive.Batch -> Unit
                is DatagramReceive.NotReceived -> return received
            }
        }
    }
}

/**
 * [QuicDatagrams.receiveEach], each datagram decoded with [decoder] in place and its value handed to [each]; a value that
 * is a view of the datagram is valid only during that call. What [decoder] or [each] throws ends the receive and is
 * rethrown.
 */
suspend inline fun <T> QuicDatagrams.receiveEach(
    decoder: Decoder<T>,
    crossinline each: (T) -> Unit,
): DatagramReceive.NotReceived = receiveEach { datagram -> each(decoder.decode(datagram, DecodeContext.Empty)) }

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
    data class Presented(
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
    data class Ended(
        val end: QuicConnectionEnd,
        val network: NetworkAtClose,
    ) : QuicConnectionLife
}

/** How [QuicConnection.close] closes. */
sealed interface QuicCloseChoice {
    /**
     * Delivers everything written before the close, then closes with no error: as soon as the peer has acknowledged it,
     * and [limit] after the close at the latest. A [limit] that is not positive is reached at once.
     */
    data class Graceful(
        val limit: Duration = DEFAULT_LIMIT,
    ) : QuicCloseChoice

    /** Closes at once with [error]; what was not delivered is abandoned. Cuts short a graceful close that is waiting. */
    data class Immediate(
        val error: QuicError = QuicError.NoError,
    ) : QuicCloseChoice

    companion object {
        /** The longest a graceful close waits unless the caller says otherwise. */
        val DEFAULT_LIMIT: Duration = 10.seconds
    }
}

/** How a [QuicConnection.close] went. */
sealed interface QuicCloseOutcome {
    /** Everything written before the close was acknowledged, and then the connection closed. */
    data object Drained : QuicCloseOutcome

    /** The graceful close's limit passed first: the connection closed then, and what was undelivered is abandoned. */
    data object LimitReached : QuicCloseOutcome

    /** The connection closed at once: an immediate close, or one that cut a graceful close short. */
    data object Immediate : QuicCloseOutcome

    /** The connection had ended, or was ending, another way: [end] says how. */
    data class EndedFirst(
        val end: QuicConnectionEnd,
    ) : QuicCloseOutcome
}

/** A second [QuicConnection.handleStreams] while a first is still handling the connection's streams. */
class QuicStreamsAlreadyHandledException : IllegalStateException("this connection's streams are already handled")
