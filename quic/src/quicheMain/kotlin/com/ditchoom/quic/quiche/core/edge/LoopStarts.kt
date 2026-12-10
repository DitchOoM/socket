package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.core.loop.LoopStart

/** A thread the platform refused fails the call on the caller's thread. */
internal fun LoopStart.raiseIfRefused() =
    when (this) {
        is LoopStart.Started -> Unit
        is LoopStart.Refused -> loopThreadRefused(thrown.throwable)
    }
