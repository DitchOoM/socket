package com.ditchoom.http.client

import com.ditchoom.http.CallFailed
import com.ditchoom.http.RedirectHop
import com.ditchoom.http.RedirectReply
import com.ditchoom.http.RedirectRequest
import com.ditchoom.outcome.Outcome

/**
 * A stage every hop of a call goes through, between the redirects above it and the connections below: the call's own request, then each
 * redirect's, on whichever origin it goes to. Internal, and there is none yet: cookies, a cache, a proxy's fields and login retries are
 * stages, so adding one changes no public type.
 *
 * A stage sends what it is given, or its own version of it, through `next`: as often as it likes, closing every reply it does not answer.
 * It answers one of those replies; a stage that answers without sending (a cache) is the day the reply has to carry its content.
 */
internal fun interface HopStage {
    suspend fun send(
        request: RedirectRequest,
        next: RedirectHop,
    ): Outcome<RedirectReply, CallFailed>
}
