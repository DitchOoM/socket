package com.ditchoom.http.api

import com.ditchoom.http.Later
import com.ditchoom.http.NeitherConnected
import com.ditchoom.http.RetryHint
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureFacts
import com.ditchoom.outcome.FailureFacts.Retry
import com.ditchoom.outcome.Rejected
import com.ditchoom.outcome.Unavailable

/** What trying again promises after [why]: what the failure itself says (the transport's do), else what its branch means. */
internal fun retryOf(why: Failure): Retry =
    when (why) {
        is FailureFacts -> why.retry
        is Later -> afterHint(why.hint)
        is NeitherConnected -> better(retryOf(why.http3), retryOf(why.tcp))
        is Unavailable -> Retry.Transient
        is Rejected -> Retry.NotAsIs
        is End.ByPeer -> Retry.Transient
        is End.ByUs -> Retry.NotAsIs
        // What the loss says: a peer that refused for good (a TLS alert about our certificate) is not tried again as it is.
        is End.Lost -> why.retry
        is End.Truncated -> Retry.Transient
        // The peer breaks its protocol, sends more than a bound allows, or code on our side threw: the same again.
        is End.Violated, is End.Overrun, is End.Threw -> Retry.NotAsIs
    }

private fun afterHint(hint: RetryHint): Retry =
    when (hint) {
        RetryHint.Unstated -> Retry.Transient
        is RetryHint.After -> Retry.PeerSaid.After(hint.delay)
    }

/** One of two ways must work: TCP's word, unless only HTTP/3's gives hope. */
private fun better(
    http3: Retry,
    tcp: Retry,
): Retry = if (tcp === Retry.NotAsIs) http3 else tcp
