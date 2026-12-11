package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.udp.ReceiveBuffer

/** Kotlin/Native has no JDK: no value of this type exists. */
internal actual class JdkViews private constructor(
    private val impossible: Nothing,
) {
    fun never(): Nothing = impossible
}

internal actual fun jdkViewsOf(
    stack: NetStack.Jdk,
    buffers: List<ReceiveBuffer>,
): JdkViewsMade = stack.runtime.never()
