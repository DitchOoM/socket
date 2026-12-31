@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.client

import com.ditchoom.http.AnsweredNo
import com.ditchoom.http.api.HttpFailed
import com.ditchoom.http.api.HttpResult
import com.ditchoom.io.Lent
import com.ditchoom.io.pipe.PieceInbox
import com.ditchoom.io.readEach
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome

/** The content of a 2xx to [each], piece by piece as it comes, and how the call went: `Ok` when it was whole. */
internal suspend fun Exchange.readPieces(each: suspend (Lent) -> Unit): Outcome<Unit, Failure> =
    when (val result = BuiltRequest(this).readLent { body.readEach { each(this) }.let { } }) {
        is HttpResult.Success -> Outcome.Ok
        is HttpResult.Incomplete -> Outcome.failed(result.why)
        is HttpResult.NoResponse -> Outcome.failed(result.why)
        is HttpResult.NotSent -> Outcome.failed(result.why)
        is HttpFailed -> Outcome.failed(AnsweredNo(result.status, result.content))
        else -> error("$result")
    }

/** For a test that plays the connection itself: each piece of the content to [each], and how it ended. Whatever [each] does, it is left. */
internal suspend fun LentContent.pieces(each: suspend (Lent) -> Unit): End {
    try {
        readEach { each(this) }.let { }
    } finally {
        leave()
    }
    return (seen as PieceInbox.Peer.Over).end
}
