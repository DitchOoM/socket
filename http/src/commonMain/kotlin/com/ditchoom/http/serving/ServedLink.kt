package com.ditchoom.http.serving

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.Responded
import com.ditchoom.http.server.ServedConnection
import com.ditchoom.http.server.ServerExchange
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.HandlerRunner
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.OnThrow

/** One accepted connection, as the server that accepted it runs it: whatever its HTTP version, and also while that is not known yet. */
internal interface ServedLink {
    /** Puts it on [owner] and runs it until it is over; `ScopeEnded` when the owner began to end first, and then nothing of it ran. */
    suspend fun serveOn(owner: ConnectionScope): Outcome<ServedConnection, Failure>

    /** The goodbye alone: the requests in flight finish, however long they take, and the connection ends with the last of them. Any thread. */
    fun sayGoodbye()
}

/** What a server makes of a connection it accepted: the versions it speaks, and how it is told which one a connection is. */
@ExperimentalHttpApi
@OptIn(InternalSocketApi::class)
internal fun interface ServedLinks<out E : ServerExchange> {
    fun of(
        connection: TcpConnection,
        handler: suspend E.() -> Responded,
        onThrow: OnThrow,
        runner: HandlerRunner,
    ): ServedLink
}
