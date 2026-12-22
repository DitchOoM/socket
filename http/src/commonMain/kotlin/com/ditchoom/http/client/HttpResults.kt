package com.ditchoom.http.client

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.Later
import com.ditchoom.http.NotProcessed
import com.ditchoom.http.Refused
import com.ditchoom.http.RetryHint
import com.ditchoom.http.Status
import com.ditchoom.http.Undecodable
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.api.HttpResultOr
import com.ditchoom.outcome.Outcome

/**
 * What one call's [outcome] is as an [HttpResult] (or an [HttpResultOr] when [declared] names the statuses of the call's
 * own error type). [status] is the status the attempt was answered with, 0 when it was not; [sent] whether its request went out.
 * Called while the evidence of a failure is lent: the bytes of an [HttpResult.Unreadable] are copied here, owned.
 */
@PublishedApi
@Suppress("UNCHECKED_CAST")
internal fun httpResultOf(
    outcome: Outcome<Any>,
    status: Int,
    sent: Boolean,
    declared: ((Status) -> Any?)?,
): Any =
    outcome.fold(
        ok = { value -> HttpResult.of(if (status in 200..299) Status(status) else Status.Ok) { value } },
        no = { failure ->
            when (failure) {
                is Later -> byStatus(failure.status, failure.hint, declared)
                is Refused -> byStatus(failure.status, RetryHint.Unstated, declared)
                is Undecodable -> HttpResult.Unreadable(Status(if (status == 0) 200 else status), failure.cause, failure.evidence.copy())
                is NotProcessed -> HttpResult.NotSent(failure)
                else -> if (sent) HttpResult.NoResponse(failure) else HttpResult.NotSent(failure)
            }
        },
    )

private fun byStatus(
    status: Status,
    hint: RetryHint,
    declared: ((Status) -> Any?)?,
): Any {
    val own = declared?.invoke(status)
    return if (own != null) HttpResultOr.Refused(status, own) else HttpResult.of(status, retryAfter = hint) { error("an error status has no value") }
}
