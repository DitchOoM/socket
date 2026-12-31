@file:OptIn(InternalIoApi::class)

package com.ditchoom.webtransport

import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.UnnamedFailures
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NotOpened

// The one place where what the layers below answer a connect (a dial's NotOpened, an End of the connection, an engine's own SessionNotOpened) becomes the
// name an app reads. What no case of the type can name is told to [UnnamedFailures] and still answered, with the failure inside, so nothing is lost.

/**
 * [failure] as the reason no session was made. A connection that was not made is [SessionNotOpened.NoConnection] with the dial's reason whole,
 * a connection that ended is [SessionNotOpened.Ended]; what an engine already named stays as it is.
 */
@ExperimentalIoApi
@InternalSocketApi
fun sessionNotOpened(failure: Failure): SessionNotOpened =
    when (failure) {
        is SessionNotOpened -> failure
        is NotOpened -> SessionNotOpened.NoConnection(failure)
        is End -> SessionNotOpened.Ended(failure)
        else -> {
            UnnamedFailures.told("connectWebTransport", failure)
            SessionNotOpened.NotKnown.Unnamed(failure)
        }
    }
