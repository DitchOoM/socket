package com.ditchoom.testsuite.failures

import com.ditchoom.http.api.HttpResult
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Retry
import com.ditchoom.outcome.retry

/** What trying again promises after [failure]. */
internal fun retryOf(failure: Failure): String = wordOf(failure.kind.retry)

internal fun wordOf(retry: Retry): String =
    when (retry) {
        is Retry.After -> "After"
        Retry.Soon, Retry.WhenNetworkChanges, Retry.AfterUser, Retry.NotAsIs -> "$retry"
    }

internal fun httpRetry(result: HttpResult<Nothing>): String = wordOf((result as HttpResult.NotSent).kind.retry)
