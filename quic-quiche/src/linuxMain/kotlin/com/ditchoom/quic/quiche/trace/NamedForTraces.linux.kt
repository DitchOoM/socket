package com.ditchoom.quic.quiche.trace

/** The threads of Kotlin/Native's pools keep their names. */
internal actual inline fun namedForTraces(work: () -> Unit) = work()
