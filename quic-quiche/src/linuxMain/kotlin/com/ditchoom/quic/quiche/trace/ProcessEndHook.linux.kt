package com.ditchoom.quic.quiche.trace

/** Linux stops no app in the background. */
internal actual fun beforeTheAppIsStopped(handOn: suspend () -> Unit) = Unit
