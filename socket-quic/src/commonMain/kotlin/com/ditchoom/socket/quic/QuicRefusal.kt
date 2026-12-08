package com.ditchoom.socket.quic

import com.ditchoom.socket.ApplicationProtocol
import com.ditchoom.socket.transport.NetworkKind
import kotlin.time.Duration

/**
 * Why a connect or a serve was refused before any socket opened: what it asked for cannot be done here, so it fails
 * with the reason instead of running without it. Named subject first: an [Option] out of range, what this [Platform]
 * lacks, or a resource already [InUse].
 */
sealed interface QuicRefusal {
    /** An option's value can never work. */
    sealed interface Option : QuicRefusal {
        /** [QuicOptions.maxUdpPayloadSize] out of range. */
        sealed interface MaxUdpPayload : Option {
            /**
             * [requested], below the [smallest] payload every QUIC path carries (RFC 9000): the peer would be told this
             * endpoint accepts packets too small to hold a handshake.
             */
            data class TooSmall(
                val requested: Int,
                val smallest: Int,
            ) : MaxUdpPayload

            /**
             * [requested], above the [largest] payload this stack receives: the peer would be told packets that big are
             * accepted, and they would arrive truncated.
             */
            data class TooLarge(
                val requested: Int,
                val largest: Int,
            ) : MaxUdpPayload
        }

        /** A [com.ditchoom.socket.quic.DatagramMaxAge.Within] out of range. */
        sealed interface DatagramMaxAge : Option {
            /** [age] is not positive: every datagram would be dropped. */
            data class NotPositive(
                val age: Duration,
            ) : DatagramMaxAge
        }

        /** A [DatagramOptions.sendQueueLen] out of range. */
        sealed interface DatagramSendQueue : Option {
            /**
             * [sendQueueLen], below the [minimum] a send queue holds: one datagram handed to the QUIC stack, one waiting
             * for it, and one in the queue a send copies into.
             */
            data class TooShort(
                val sendQueueLen: Int,
                val minimum: Int,
            ) : DatagramSendQueue
        }

        /** A [QuicResumption.ResumeWithEarlyData] connect the options cannot carry. */
        sealed interface EarlyData : Option {
            /**
             * The connect offers exactly [sessionProtocol], the protocol its ticket's session speaks, and [offered] — its
             * [QuicOptions.applicationProtocols] — does not list it: the connection would speak a protocol the caller did not
             * ask for.
             */
            data class ProtocolNotOffered(
                val sessionProtocol: ApplicationProtocol,
                val offered: List<ApplicationProtocol>,
            ) : EarlyData
        }
    }

    /** This platform cannot do what was asked. */
    sealed interface Platform : QuicRefusal {
        /** This target has no QUIC. */
        data object NoQuic : Platform

        /** A [MigrationPolicy.Pinned] connection cannot be pinned to [radio], for [reason]. */
        data class RadioNotPinnable(
            val radio: NetworkKind.Radio,
            val reason: PinnedRadioRefusal,
        ) : Platform

        /** [StandbyLink.KeepCellularReady]: no standby link can be held here; use [StandbyLink.OnDemand]. */
        data object StandbyLinkNotHeld : Platform
    }

    /** What the connect or serve needs is already taken. */
    sealed interface InUse : QuicRefusal {
        /**
         * The datagram channel lent to this connect or serve already carries a QUIC connection or listener: a channel
         * carries one QUIC role at a time, and is free again once that one has ended and let go of it.
         */
        data object Channel : InUse
    }
}

/** A connect or a serve refused for [refusal], raised before any socket opens. */
class QuicRefusedException(
    val refusal: QuicRefusal,
) : UnsupportedOperationException(refusal.toString())

/** The refusal of a connect that cannot be pinned to [radio], for [reason]; the same at every candidate endpoint. */
internal fun notPinnable(
    radio: NetworkKind.Radio,
    reason: PinnedRadioRefusal,
): QuicRefusedException = QuicRefusedException(QuicRefusal.Platform.RadioNotPinnable(radio, reason))
