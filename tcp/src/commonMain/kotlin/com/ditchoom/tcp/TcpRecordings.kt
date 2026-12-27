@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.outcome.Handle
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.CallParts
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LayerEvent
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Recording
import com.ditchoom.sansio.Where

/**
 * How a recording names what a TCP connection did: the layer is `tcp`, a connection's protocol is [PROTOCOL] (the name a peer of
 * `:testkit` answers to), and each event is a [LayerEvent] whose kind is one of the words here. The words never change for the
 * event they name; a reader of the file ([TcpRecordings.stepsOf]) is the only code that knows their numbers.
 */
@ExperimentalSansIoApi
public object TcpWire {
    /** The layer's name: the first word of every kind. */
    public const val LAYER: String = "tcp"

    /** The protocol a recorded TCP connection speaks, as the connection list of a file names it. */
    public const val PROTOCOL: String = "tcp/1"

    /** The protocol of a connection a recorded server accepted: listed and recorded for reading, never played by a peer. */
    public const val ACCEPTED_PROTOCOL: String = "tcp/1-accepted"

    internal const val CONNECT: String = "connect"
    internal const val READ: String = "read"
    internal const val WRITE: String = "write"
    internal const val FIN: String = "fin"
    internal const val END: String = "end"
}

/** How a recorded dial was answered: the one fact of the dial a replay can play. */
@ExperimentalSansIoApi
public sealed interface ConnectAnswer {
    /** The socket connected. */
    public data object Connected : ConnectAnswer

    /** Nothing listened at the address: the peer answered with a refusal (RST). */
    public data object Refused : ConnectAnswer

    /** Nothing answered within the connect timeout. */
    public data object NoAnswer : ConnectAnswer

    /** The name had no address. */
    public data object UnknownHost : ConnectAnswer

    /**
     * Some other failure (no route, a handshake that failed, an exhausted platform): the recording says only that the dial failed.
     * A peer plays it as a refusal.
     */
    public data object OtherFailure : ConnectAnswer

    public companion object {
        internal fun of(code: Long): ConnectAnswer =
            when (code) {
                0L -> Connected
                1L -> Refused
                2L -> NoAnswer
                3L -> UnknownHost
                else -> OtherFailure
            }
    }
}

/** How a recorded connection ended, as its reads and writes saw it. */
@ExperimentalSansIoApi
public sealed interface ConnectionEnd {
    /** The peer finished its direction (a FIN) and we read to it. A peer plays it as a FIN. */
    public data object PeerFinished : ConnectionEnd

    /** The peer reset the connection (RST). A peer plays it as a reset. */
    public data object PeerReset : ConnectionEnd

    /** The link was lost for [why] (the network went, an idle timeout). A peer plays it as a lost link with the same reason. */
    @Value
    public class Lost(
        public val why: LossKind,
    ) : ConnectionEnd

    /**
     * The link was lost for [why], and the same dial fails again (the [End.Lost.kind] is `Declined.LoginNeeded`, or one that does not pass): the peer said that
     * it will refuse (a TLS alert about our certificate), or this side refused what it was asked. Which of the two is not kept. A peer
     * plays it as a lost link with the same reason; the app finds the kind itself.
     */
    @Value
    public class LostForGood(
        public val why: LossKind,
    ) : ConnectionEnd

    /** Our side closed the connection: nothing for a peer to play, the app closes again. */
    public data object WeClosed : ConnectionEnd

    /** Anything else (our own code threw, a limit was passed): nothing for a peer to play. */
    public data object Other : ConnectionEnd

    public companion object {
        internal fun of(
            code: Long,
            detail: Long,
        ): ConnectionEnd =
            when (code) {
                0L -> PeerFinished
                1L -> PeerReset
                2L -> Lost(LossKind(detail.toInt()))
                3L -> WeClosed
                5L -> LostForGood(LossKind(detail.toInt()))
                else -> Other
            }
    }
}

/**
 * One thing a recorded TCP connection did, in the order the recording kept it. [at] is the recorder's clock when it happened (times
 * of a file read back count from its first fact).
 */
@ExperimentalSansIoApi
public sealed interface TcpStep {
    /** When it happened, on the recorder's clock. */
    public val at: Nanos

    /** The dial was answered as [answer]. */
    @Value
    public class ConnectAnswered internal constructor(
        override val at: Nanos,
        public val answer: ConnectAnswer,
    ) : TcpStep

    /** [size] bytes arrived and the app's socket was given them: the peer's side of the exchange. */
    @Handle
    public class BytesRead internal constructor(
        override val at: Nanos,
        public val size: Int,
        private val call: CallParts,
    ) : TcpStep {
        /** Writes the bytes to [out]. */
        public fun writeTo(out: WriteBuffer) {
            if (size > 0) call.writePartTo(0, out)
        }

        override fun toString(): String = "BytesRead(+${at.raw} ns, $size B)"
    }

    /** The app's send handed [size] bytes to the link. Their content is not kept: a replay waits for as many bytes. */
    @Value
    public class BytesWritten internal constructor(
        override val at: Nanos,
        public val size: Long,
    ) : TcpStep

    /** The app ended its direction (a FIN) and went on reading. */
    @Value
    public class OurDirectionEnded internal constructor(
        override val at: Nanos,
    ) : TcpStep

    /** The connection was over, as [end] says; told when the socket was closed. */
    @Value
    public class ConnectionEnded internal constructor(
        override val at: Nanos,
        public val end: ConnectionEnd,
    ) : TcpStep
}

/** The TCP connections a recording holds, read back as [TcpStep]s. */
@ExperimentalSansIoApi
public object TcpRecordings {
    /**
     * What the connection [session] of [recording] did, in order. The steps of a connection that holds an event this library does not
     * know are those it knows; other layers' events in the same recording are left out.
     */
    public fun stepsOf(
        recording: Recording<*>,
        session: Where.Session,
    ): List<TcpStep> {
        val steps = ArrayList<TcpStep>()
        for (kept in recording.all) {
            val fact = kept.fact
            if (fact !is LayerEvent || fact.at != session || fact.layerName != TcpWire.LAYER) continue
            val call = fact.call
            val at = kept.at
            when (fact.event) {
                TcpWire.CONNECT -> steps += TcpStep.ConnectAnswered(at, ConnectAnswer.of(call.number(0)))
                TcpWire.READ -> steps += TcpStep.BytesRead(at, call.number(0).toInt(), call)
                TcpWire.WRITE -> steps += TcpStep.BytesWritten(at, call.number(0))
                TcpWire.FIN -> steps += TcpStep.OurDirectionEnded(at)
                TcpWire.END -> steps += TcpStep.ConnectionEnded(at, ConnectionEnd.of(call.number(0), call.number(1)))
            }
        }
        return steps
    }
}

internal val ConnectAnswer.code: Long
    get() =
        when (this) {
            ConnectAnswer.Connected -> 0L
            ConnectAnswer.Refused -> 1L
            ConnectAnswer.NoAnswer -> 2L
            ConnectAnswer.UnknownHost -> 3L
            ConnectAnswer.OtherFailure -> 4L
        }

internal val ConnectionEnd.detail: Long
    get() =
        when (this) {
            is ConnectionEnd.Lost -> why.id.toLong()
            is ConnectionEnd.LostForGood -> why.id.toLong()
            else -> 0L
        }

internal val ConnectionEnd.code: Long
    get() =
        when (this) {
            ConnectionEnd.PeerFinished -> 0L
            ConnectionEnd.PeerReset -> 1L
            is ConnectionEnd.Lost -> 2L
            ConnectionEnd.WeClosed -> 3L
            ConnectionEnd.Other -> 4L
            is ConnectionEnd.LostForGood -> 5L
        }
