@file:MustUseReturnValues
@file:OptIn(ProtocolAuthor::class)

package com.ditchoom.io.datagram

import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.outcome.UserAction
import com.ditchoom.outcome.Value

/**
 * An endpoint that sends and receives datagrams: unreliable, pre-framed messages, each one whole. The same type carries a
 * connected UDP socket, a bound UDP socket, and (later) QUIC and WebTransport datagrams, DTLS application data and lossy
 * channels. What differs between them is who a send goes to, and that is the two cases below: a sealed choice, so a caller
 * cannot send without naming a peer where one is needed, or name one where it is fixed.
 *
 * - [OnePeer]: one fixed [OnePeer.peer]; `send(payload)`.
 * - [AnyPeer]: many peers; `send(to, payload)`.
 *
 * ## What every endpoint shares
 *
 * **Receiving.** [receive] runs a block on one datagram and [receiveEach] on every datagram until the endpoint ends. The
 * datagram is a [ReceivedDatagram]: lent to the block, valid only while it runs, and it names its [ReceivedDatagram.peer].
 * [ReceivedDatagram.copy] or [ReceivedDatagram.retain] keeps the bytes past the block. One receiver at a time.
 *
 * **Delivery.** [delivery] states what the path may do to a datagram: see [DatagramDelivery].
 *
 * **Sending never waits.** A `send` returns a [DatagramSend] at once: [DatagramSend.Sent], or [DatagramSend.Dropped] with a
 * typed reason. It never suspends and never blocks, so it is as safe on a loop thread or the Android main thread as anywhere.
 * A drop is a fact the caller reads, not a failure: UDP loses datagrams anyway, and a caller that must know a datagram arrived
 * says so in its own protocol.
 *
 * **Write ownership.** The caller's buffer is borrowed for the duration of the call: the endpoint reads the window
 * `[position, limit)`, never frees the buffer and never keeps a reference to it past the return. The caller's position is where
 * it was before the call, so one buffer can be sent again, to the next peer or as a retransmit, without a `resetForRead()`.
 *
 * **Threads.** Sends are confined to one coroutine or thread at a time, receives to one, as for every endpoint in this library.
 */
@ExperimentalIoApi
sealed interface Datagrams : DatagramReceiver {
    /** Whether the endpoint is open. Once it is not, [receive] answers [DatagramReceipt.Closed] and a send answers [DatagramDrop.Closed]. */
    val isOpen: Boolean

    /** What the path may do to a datagram of this endpoint. */
    val delivery: DatagramDelivery

    /** The most payload one send can carry: the link's limit for UDP, the negotiated maximum for QUIC and WebTransport datagrams. */
    val maxPayload: ByteCount

    /**
     * Closes the endpoint. Idempotent. A receive under way answers [DatagramReceipt.Closed].
     *
     * It does not wait for that receive to end, so the port of a UDP socket can still be taken for a moment after this returned. UDP's
     * suspending `close(how)` returns once the port is free.
     */
    fun close()

    /**
     * An endpoint with one fixed peer: a `connect()`ed UDP socket. Every received datagram comes from [peer] and every send goes to it.
     */
    @ExperimentalIoApi
    @SubclassOptInRequired(InternalIoApi::class)
    interface OnePeer : Datagrams {
        /** The fixed remote peer. */
        val peer: SocketAddress

        /** Sends [payload] to [peer]: the caller's buffer is borrowed (see [Datagrams]). Never waits. */
        fun send(payload: ReadBuffer): DatagramSend
    }

    /**
     * An endpoint that talks to many peers: a bound UDP socket (a server, multicast, mDNS, ICE). Every received datagram names its
     * sender, and every send names its destination.
     */
    @ExperimentalIoApi
    @SubclassOptInRequired(InternalIoApi::class)
    interface AnyPeer : Datagrams {
        /**
         * Sends [payload] to [to]: the caller's buffer is borrowed (see [Datagrams]). Never waits. A [SocketAddress] owns its
         * platform form, so sending to many peers costs nothing per send.
         */
        fun send(
            to: SocketAddress,
            payload: ReadBuffer,
        ): DatagramSend
    }
}

/**
 * The receiving half of a datagram endpoint: what [receive] and [receiveEach] stand on. Every [Datagrams] is one. It is a type
 * of its own so a receive-only endpoint can stand on it; every datagram transport (QUIC, WebTransport, UDP) shares it.
 */
@ExperimentalIoApi
@SubclassOptInRequired(InternalIoApi::class)
interface DatagramReceiver {
    /**
     * The member behind the [receive] and [receiveEach] extensions: suspends until a datagram arrived, runs [handler] once on it
     * (lent for the call: see [ReceivedDatagram]) and answers [ReceiveStep.Delivered], or answers [DatagramReceipt.Closed] once the
     * endpoint ends. Allocates nothing per datagram. One receive at a time. A receive cancelled before the datagram is taken
     * takes nothing.
     */
    @InternalIoApi
    suspend fun receiveStep(handler: DatagramHandler): ReceiveStep

    /**
     * The receives of this endpoint in a row: a datagram that is there already is lent without suspending, so [receive] and [receiveEach], and whoever
     * calls [receiveStep] in a loop, give the others of their thread a turn as it says. Abstract, so that no endpoint is without one. An
     * endpoint made of another shares that one's.
     */
    @InternalIoApi
    val inARow: InlineRun
}

/**
 * What the path may do to a datagram of an endpoint. A datagram is sent once and never retransmitted by the endpoint, so a
 * caller that needs a message to arrive builds that on top (a timer and an acknowledgement in its own protocol).
 */
@ExperimentalIoApi
sealed interface DatagramDelivery {
    /** A datagram may be lost, may arrive after one sent later, and may arrive twice: raw UDP and DTLS over it. */
    data object Raw : DatagramDelivery

    /** A datagram may be lost and may arrive out of order, but never arrives twice: QUIC and WebTransport datagrams. */
    data object Deduplicated : DatagramDelivery
}

/**
 * What one datagram `send` came to. The send never waits, so this is the whole answer: no later event says more.
 *
 * [Sent], or one of two failures: [Dropped] means that the datagram was not taken at this moment, and says why. [Failed] means that the endpoint
 * could not send it at all, and says what is wrong. No send throws for what the system answered.
 */
@ExperimentalIoApi
sealed interface DatagramSend {
    /**
     * The endpoint took the datagram. On UDP the system has it. On QUIC and WebTransport it is in our queue, and may still be thrown away there: it goes
     * out with a packet when the connection may send. It never means that the datagram arrived ([DatagramDelivery]).
     */
    data object Sent : DatagramSend

    /**
     * The endpoint did not take the datagram, for [reason]. Nothing was sent and the caller's buffer is untouched. The four
     * values are shared singletons ([Full], [TooBig], [Unreachable], [Closed]), so a drop costs nothing to answer.
     */
    @Value
    class Dropped private constructor(
        val reason: DatagramDrop,
    ) : DatagramSend,
        Failure {
        override val kind: FailureKind
            get() =
                when (reason) {
                    DatagramDrop.Full -> FailureKind.busy
                    DatagramDrop.TooBig -> FailureKind.wrongCall
                    DatagramDrop.Unreachable -> FailureKind.noConnection
                    DatagramDrop.Closed -> FailureKind.stopped
                }

        override fun toString(): String = "Failure/Io/DatagramSend/Dropped($reason)"

        @ExperimentalIoApi
        companion object {
            /** No room: the socket's buffer or the endpoint's send queue is full right now. Sending again later may succeed. */
            val Full: Dropped = Dropped(DatagramDrop.Full)

            /** The payload is larger than [Datagrams.maxPayload]. Sending it again never succeeds. */
            val TooBig: Dropped = Dropped(DatagramDrop.TooBig)

            /**
             * The network said the peer cannot be reached now: no route, or the peer's host answered "unreachable" (RFC 8085, section 5.2). That
             * can be over in a moment: the socket is still open, and the next send may be taken.
             */
            val Unreachable: Dropped = Dropped(DatagramDrop.Unreachable)

            /** The endpoint is closed. */
            val Closed: Dropped = Dropped(DatagramDrop.Closed)

            /** The shared [Dropped] for [reason]. */
            fun of(reason: DatagramDrop): Dropped =
                when (reason) {
                    is DatagramDrop.Full -> Full
                    is DatagramDrop.TooBig -> TooBig
                    is DatagramDrop.Unreachable -> Unreachable
                    is DatagramDrop.Closed -> Closed
                }
        }
    }

    /**
     * The system refused the send for a reason that is not the moment's: a source address the socket cannot leave from, a permission, an error of the
     * system or the platform. Nothing was sent, the caller's buffer is untouched, and the endpoint is as open as before. Only an endpoint over a socket
     * of the system answers it.
     */
    @Value
    class Failed(
        val error: DatagramSendError.Fault,
    ) : DatagramSend,
        Failure {
        override val kind: FailureKind
            get() =
                when (error) {
                    is DatagramSendError.BroadcastRefused -> FailureKind.wrongCall
                    is DatagramSendError.NotPermitted -> FailureKind.needsUser(UserAction.ChangeSystemPolicy)
                    is DatagramSendError.SourceAddressUnavailable -> FailureKind.wrongCall
                    is DatagramSendError.OsError,
                    is DatagramSendError.PlatformError,
                    is DatagramSendError.Transport,
                    -> FailureKind.unexpected
                }

        override fun toString(): String = "Failure/Io/DatagramSend/Failed(${error.describe()})"
    }
}

/** Why a datagram was not taken. Each is a fact of the endpoint right now, in the order a caller tends to act on them. */
@ExperimentalIoApi
sealed interface DatagramDrop {
    /** The buffers are full: try again later. */
    data object Full : DatagramDrop

    /** The payload exceeds [Datagrams.maxPayload]: never retry as is. */
    data object TooBig : DatagramDrop

    /**
     * The network said the peer cannot be reached now: a route that was usable is not, or the peer's host answered "unreachable" (RFC 8085,
     * section 5.2). That can be over in a moment: the socket is still open, and the next send may be taken.
     */
    data object Unreachable : DatagramDrop

    /** The endpoint is closed. */
    data object Closed : DatagramDrop
}
