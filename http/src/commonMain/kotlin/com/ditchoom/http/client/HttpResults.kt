package com.ditchoom.http.client

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.Later
import com.ditchoom.http.NotProcessed
import com.ditchoom.http.RedirectChain
import com.ditchoom.http.Refused
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.Undecodable
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.api.HttpResultOr
import com.ditchoom.http.api.WithHead
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Evidence
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.call.CallInfo
import com.ditchoom.sansio.call.CallResult

/**
 * What the [outcome] of a call answered with [head] is as an [HttpResult] (or an [HttpResultOr] when [declared] maps the statuses of
 * the call's own error type to its cases). [withHead] wraps a success in [WithHead]. Called while the evidence of a failure is lent:
 * what a case keeps is copied here, owned.
 */
@PublishedApi
internal fun httpResultOf(
    outcome: Outcome<Any>,
    head: ResponseHead,
    withHead: Boolean,
    declared: Map<Int, DeclaredStatus<Any>>,
    read: Any,
    chain: RedirectChain,
): Any =
    outcome.fold(
        ok = { value -> HttpResult.of(head, Evidence.None) { if (withHead) WithHead(head, value) else value } },
        no = { failure ->
            when (failure) {
                is Later -> byStatus(head, failure.evidence.copy(), declared, read, chain)
                is Refused -> byStatus(head, failure.evidence.copy(), declared, read, chain)
                is Undecodable -> HttpResult.Unreadable(head, failure)
                else -> notAnswered(failure, true)
            }
        },
    )

/** The success [outcome] of a call answered with the 2xx [status], as the one [HttpResult.Success] it is. */
@PublishedApi
internal fun plainSuccessOf(
    outcome: Outcome<Any>,
    status: Int,
): Any =
    outcome.fold(
        ok = { value -> HttpResult.Success(value, Status(status)) },
        no = { failure -> notAnswered(failure, true) },
    )

/**
 * The [outcome] of a call that no response answered: an interceptor's answer or a failure. A value an interceptor made
 * without the network and without saying a status ([answered]) is not guessed to be a 200: it is a [HttpResult.NoResponse] that
 * names the interceptor's mistake.
 */
@PublishedApi
internal fun unansweredResultOf(
    outcome: Outcome<Any>,
    sent: Boolean,
): Any =
    outcome.fold(
        ok = { HttpResult.NoResponse(End.Threw(IllegalStateException(NO_STATUS))) },
        no = { failure -> notAnswered(failure, sent) },
    )

private const val NO_STATUS =
    "an interceptor answered without the network and named no status: answer with call.answered(value, status)"

/**
 * An interceptor's answer without the network: [value], standing for a response with the 2xx [status] (the cached copy of a
 * 200, a stored 201). A result of the call is then a success with that status; an interceptor that answers `CallResult.ok` with no
 * status gets no success, see [unansweredResultOf]. A call that is not an HTTP call is answered as `CallResult.ok(value)`.
 */
@ExperimentalHttpApi
public fun <R> CallInfo.answered(
    value: R,
    status: Status,
): CallResult<R> {
    if (this is Exchange) answeredStatus = status.code
    return CallResult.ok(value)
}

private fun notAnswered(
    failure: Failure,
    sent: Boolean,
): HttpResult<Nothing> =
    when {
        failure is NotProcessed -> HttpResult.NotSent(failure)
        sent -> HttpResult.NoResponse(failure)
        else -> HttpResult.NotSent(failure)
    }

private fun byStatus(
    head: ResponseHead,
    content: Evidence,
    declared: Map<Int, DeclaredStatus<Any>>,
    read: Any,
    chain: RedirectChain,
): Any =
    when (val own = declared[head.status.code]) {
        null -> HttpResult.answered(head, content, chain)
        is DeclaredStatus.Fixed -> HttpResultOr.Refused(head, own.case)
        is DeclaredStatus.Decoded -> HttpResultOr.Refused(head, read)
    }
