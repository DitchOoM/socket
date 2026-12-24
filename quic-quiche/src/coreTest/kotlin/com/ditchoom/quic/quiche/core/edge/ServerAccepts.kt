package com.ditchoom.quic.quiche.core.edge

import kotlinx.coroutines.channels.ClosedReceiveChannelException

/** The next connection of a server that a test did not stop: a stopped one fails the test. */
internal suspend fun CoreServer.accept(): CoreConnection =
    when (val next = next()) {
        is ServerNext.Offered -> next.connection
        is ServerNext.Stopped -> throw ClosedReceiveChannelException("the server stopped")
    }
