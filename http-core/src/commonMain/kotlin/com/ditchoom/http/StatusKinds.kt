package com.ditchoom.http

import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.UserAction
import com.ditchoom.outcome.Wait

/** This hint as a [FailureKind.Busy] says it. */
@OptIn(ExperimentalHttpApi::class)
internal val RetryHint.wait: Wait
    get() =
        when (this) {
            RetryHint.Unstated -> Wait.Unstated
            is RetryHint.After -> Wait.AtLeast(delay)
        }

/**
 * What an answer with this status, which is no success, is to the caller: what to do about it, and what to say. [retryAfter] is what its
 * `Retry-After` said, as [ResponseHead.retryAfter] reads it. A failed call of the client has asked this already: it is the `kind` of [AnsweredNo] and
 * [AnsweredLater]. This is for an app that has a head in hand.
 *
 * ```kotlin given="head: ResponseHead"
 * val kind = head.status.failureKind(head.retryAfter())
 * ```
 *
 * The one place that says it:
 *
 * | status | kind | why |
 * |---|---|---|
 * | 401 | LoginNeeded | RFC 9110 section 15.5.2: it wants credentials, or newer ones |
 * | 407, 511 | NeedsUser(SignInToNetwork) | the proxy or the network wants a sign-in, not your service |
 * | 408, 504 | TooSlow | one of the two sides waited too long for the other |
 * | 413 with `Retry-After` | Busy | section 15.5.14: the condition is temporary |
 * | 423, 425, 429, 503 | Busy | a lock, a replay risk, a rate limit, a load: each passes |
 * | 502 | NoConnection | the way behind the gateway is broken |
 * | 507 | NeedsUser(FreeSpace) | the server has no room: make room there, then try again |
 * | 501, 505, 510 | Declined | it cannot, or will not, do this |
 * | any other 4xx, 404 among them | Declined | it was asked and said no |
 * | 500 and any other 5xx | PeerBroken | the server failed on its own |
 * | 3xx | Declined | the answer is somewhere else, and the client did not go there |
 * | 1xx, 2xx | PeerBroken | no final answer, or none that is a failure: no server says this |
 */
@ExperimentalHttpApi
public fun Status.failureKind(retryAfter: RetryHint): FailureKind =
    when (code) {
        401 -> FailureKind.loginNeeded
        407, 511 -> FailureKind.needsUser(UserAction.SignInToNetwork)
        408, 504 -> FailureKind.tooSlow
        413 ->
            when (retryAfter) {
                is RetryHint.After -> FailureKind.busy(retryAfter.wait)
                RetryHint.Unstated -> FailureKind.declined
            }
        423, 425, 429, 503 -> FailureKind.busy(retryAfter.wait)
        502 -> FailureKind.noConnection
        507 -> FailureKind.needsUser(UserAction.FreeSpace)
        501, 505, 510 -> FailureKind.declined
        in 300..499 -> FailureKind.declined
        else -> FailureKind.peerBroken
    }
