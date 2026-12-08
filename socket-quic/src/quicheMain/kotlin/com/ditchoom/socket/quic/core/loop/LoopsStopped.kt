package com.ditchoom.socket.quic.core.loop

import kotlinx.coroutines.CompletableDeferred

/** One completion per loop [LoopSet.stop] stopped; each completes once its loop freed every connection. */
internal class LoopsStopped(
    val done: List<CompletableDeferred<Unit>>,
)
