package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.core.loop.LoopSet
import kotlinx.coroutines.awaitAll

/**
 * Stops every loop of the set and returns once each has stopped: every connection on it, a lingering one too, was freed,
 * which wrote out its qlog and key log. For a process that exits next.
 */
internal suspend fun LoopSet.closeAndJoin() = stop().done.awaitAll()
