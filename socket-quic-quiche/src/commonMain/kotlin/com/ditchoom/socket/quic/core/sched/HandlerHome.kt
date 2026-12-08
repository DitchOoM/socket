@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.sched

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Which threads run a server's stream handlers. */
internal enum class HandlerHome {
    /** The pool's own worker threads: the default. */
    Workers,

    /** The thread of the connection's own loop, after each of its passes. */
    ConnectionLoop,
}

/** PROTOTYPE: what a server started from now on uses; a measurement sets it before it serves. */
private val serverHome = AtomicReference(HandlerHome.Workers)

internal fun serverHandlerHome(): HandlerHome = serverHome.load()

internal fun serverHandlerHome(home: HandlerHome) = serverHome.store(home)

private val clientHome = AtomicReference(HandlerHome.Workers)

/** PROTOTYPE: what a client connection started from now on uses for its receivers and `openStream { }` blocks. */
internal fun clientHandlerHome(): HandlerHome = clientHome.load()

internal fun clientHandlerHome(home: HandlerHome) = clientHome.store(home)
