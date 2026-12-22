package com.ditchoom.http.client

import com.ditchoom.http.Later
import com.ditchoom.http.NotProcessed
import com.ditchoom.http.Refused
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.Undecodable
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.api.HttpResultOr
import com.ditchoom.http.api.WithHead
import com.ditchoom.outcome.Evidence
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome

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
    declared: Map<Int, Any>,
): Any =
    outcome.fold(
        ok = { value -> HttpResult.of(head, Evidence.None) { if (withHead) WithHead(head, value) else value } },
        no = { failure ->
            when (failure) {
                is Later -> byStatus(head, failure.evidence.copy(), declared)
                is Refused -> byStatus(head, failure.evidence.copy(), declared)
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
 * The [outcome] of a call that was not answered by a response: an interceptor's answer or a failure. OPEN: a value an
 * interceptor made without the network has no status; it reads as `HttpResult.success(value)`, a 200, until the design says what
 * such an answer is.
 */
@PublishedApi
internal fun unansweredResultOf(
    outcome: Outcome<Any>,
    sent: Boolean,
): Any =
    outcome.fold(
        ok = { value -> HttpResult.success(value) },
        no = { failure -> notAnswered(failure, sent) },
    )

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
    declared: Map<Int, Any>,
): Any {
    val own = declared[head.status.code]
    return if (own == null) HttpResult.answered(head, content) else HttpResultOr.Refused(head, own)
}
