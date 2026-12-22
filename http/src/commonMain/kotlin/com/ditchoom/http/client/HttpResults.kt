package com.ditchoom.http.client

import com.ditchoom.http.HttpVersion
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
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Fields

/**
 * What one call's [outcome] is as an [HttpResult] (or an [HttpResultOr] when [declared] maps the statuses of the call's own
 * error type to its cases). [head] is the head of the answer, null when the attempt was not answered; [sent] whether its request
 * went out. [withHead] wraps a success in [WithHead]. Called while the evidence of a failure is lent: what a case keeps is copied
 * here, owned.
 */
@PublishedApi
internal fun httpResultOf(
    outcome: Outcome<Any>,
    head: ResponseHead?,
    sent: Boolean,
    withHead: Boolean,
    declared: Map<Int, Any>,
): Any =
    outcome.fold(
        ok = { value ->
            // A decoded value came from an answered attempt. One an interceptor made without the network has no head: OPEN, it
            // reads as a 200 with no fields until the design says what such an answer is.
            val h = head ?: ResponseHead(Status.Ok, HttpVersion.Http11, Fields.Empty)
            HttpResult.of(h, Evidence.None) { if (withHead) WithHead(h, value) else value }
        },
        no = { failure ->
            when {
                failure is Later -> byStatus(head, failure.evidence.copy(), declared)
                failure is Refused -> byStatus(head, failure.evidence.copy(), declared)
                failure is Undecodable && head != null -> HttpResult.Unreadable(head, failure)
                failure is NotProcessed -> HttpResult.NotSent(failure)
                sent -> HttpResult.NoResponse(failure)
                else -> HttpResult.NotSent(failure)
            }
        },
    )

private fun byStatus(
    head: ResponseHead?,
    content: Evidence,
    declared: Map<Int, Any>,
): Any {
    // A status failure always has a head; the fallback only keeps the mapper total.
    val answered = head ?: return HttpResult.NoResponse(Refused(Status.InternalServerError, content))
    val own = declared[answered.status.code]
    return if (own == null) HttpResult.answered(answered, content) else HttpResultOr.Refused(answered, own)
}
