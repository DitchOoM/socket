package com.ditchoom.io

import com.ditchoom.outcome.Failure

/** What a link's send that threw came to: the [Failure] the throw means for that link, or the throw itself when it is a bug. */
@InternalIoApi
fun interface ThrownFailures {
    /** The [Failure] [thrown] means; throws [thrown] when it means none. */
    fun failure(thrown: Throwable): Failure

    /** What a send answers after our side closed the link: that, or why a transport had to close it. */
    fun afterOurClose(): Failure = LinkFailures.weClosed
}
