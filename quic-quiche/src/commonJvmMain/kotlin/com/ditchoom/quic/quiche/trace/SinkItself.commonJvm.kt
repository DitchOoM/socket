package com.ditchoom.quic.quiche.trace

internal actual fun identityOf(any: Any): Int = System.identityHashCode(any)
