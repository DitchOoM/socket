package com.ditchoom.webtransport

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.Status
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.outcome.Value
import com.ditchoom.transport.PlatformDetail

/**
 * Why a server's answer to a [WebTransportOffer] was not taken: `accept` ran no session, or `refuse` told the client nothing. Five cases, all
 * closed; four of them sent nothing and leave the offer open, and the call is the one to change ([kind] is `wrongCall`). Only [ClientGone] is the
 * network's: the client was not there to answer.
 *
 * ```text
 * OfferNotTaken
 * +-- AlreadyAnswered      (accepted or refused before; nothing was sent)
 * +-- ProtocolNotOffered   name: String
 * +-- AnswerNotSendable    violation: PlatformDetail
 * +-- NotAnErrorStatus     status: Status
 * \-- ClientGone           end: End
 * ```
 *
 * ```kotlin skip="sample: the app's own"
 * when (val why = offer.refuse(Status.Ok).failureOrNull()) {
 *     is OfferNotTaken.NotAnErrorStatus -> "an offer is refused with a 4xx or 5xx, not ${why.status.code}"
 *     is OfferNotTaken.ClientGone -> "the client left: ${why.end}"
 *     else -> "$why"
 * }
 * ```
 */
@ExperimentalIoApi
@OptIn(ProtocolAuthor::class)
sealed interface OfferNotTaken : Failure {
    /** The offer was answered before: nothing was sent. */
    data object AlreadyAnswered : OfferNotTaken {
        override val kind: FailureKind get() = FailureKind.wrongCall

        override fun toString(): String = "Failure/WebTransport/OfferNotTaken/AlreadyAnswered"
    }

    /** The answer chose the protocol [name], which the client did not offer. Nothing was sent, and the offer is still open. */
    @Value
    class ProtocolNotOffered(
        val name: String,
    ) : OfferNotTaken {
        override val kind: FailureKind get() = FailureKind.wrongCall

        override fun equals(other: Any?): Boolean = other is ProtocolNotOffered && other.name == name

        override fun hashCode(): Int = name.hashCode()

        override fun toString(): String = "Failure/WebTransport/OfferNotTaken/ProtocolNotOffered(name=$name)"
    }

    /** The answer's fields break HTTP's rules, as [violation] says. Nothing was sent, and the offer is still open. */
    @Value
    class AnswerNotSendable(
        val violation: PlatformDetail,
    ) : OfferNotTaken {
        override val kind: FailureKind get() = FailureKind.wrongCall

        override fun equals(other: Any?): Boolean = other is AnswerNotSendable && other.violation == violation

        override fun hashCode(): Int = violation.hashCode()

        override fun toString(): String = "Failure/WebTransport/OfferNotTaken/AnswerNotSendable(violation=$violation)"
    }

    /** [status] refuses nothing: it is not a 4xx or 5xx. Nothing was sent, and the offer is still open. */
    @OptIn(ExperimentalHttpApi::class)
    @Value
    class NotAnErrorStatus(
        val status: Status,
    ) : OfferNotTaken {
        override val kind: FailureKind get() = FailureKind.wrongCall

        override fun equals(other: Any?): Boolean = other is NotAnErrorStatus && other.status == status

        override fun hashCode(): Int = status.hashCode()

        override fun toString(): String = "Failure/WebTransport/OfferNotTaken/NotAnErrorStatus(status=${status.code})"
    }

    /** The answer could not be written: the client reset the request, or its connection ended, as [end] says. [kind] is the end's. */
    @Value
    class ClientGone(
        val end: End,
    ) : OfferNotTaken {
        override val kind: FailureKind get() = end.kind

        override fun equals(other: Any?): Boolean = other is ClientGone && other.end == end

        override fun hashCode(): Int = end.hashCode()

        override fun toString(): String = "Failure/WebTransport/OfferNotTaken/ClientGone(end=$end)"
    }
}
