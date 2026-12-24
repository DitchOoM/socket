package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds

/** The changes of the client's path its flight recording holds now. */
internal suspend fun VirtualPair.marks(scope: CoroutineScope): List<String> {
    val marks = ArrayList<String>()
    var dumped = false
    scope.launch {
        client.connection.dumpFlight(TraceSink { if (it is TraceEvent.PathState) marks += it.phase })
        dumped = true
    }
    runUntil { dumped }
    return marks
}

/**
 * The client moves to a socket whose network carries nothing yet: its path fails validation and is to be tried again a second later, the
 * second socket open beside the carrying one. The network carries from then on.
 */
internal suspend fun VirtualPair.strandAMove(scope: CoroutineScope) {
    deadClientPorts += clientPort() + 1
    client.parts.migrate(ANY_V4, RttPrior.CONFIGURED, freshNetwork())
    while ("ProbeFailed" !in marks(scope)) runFor(10.milliseconds)
    deadClientPorts.clear()
    check(clientSockets == 2) { "the second socket was closed: $clientSockets" }
}
