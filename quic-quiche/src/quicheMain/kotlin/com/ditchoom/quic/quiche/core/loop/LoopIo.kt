package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.link.NativeLinks
import com.ditchoom.quic.quiche.link.jdkLinks

/** What a socket on a loop opens its links with: the links of the loop's stack. */
internal class LoopIo(
    /** The links a socket on this loop is opened as: the platform's unless a caller says otherwise. */
    val links: () -> NativeLinks,
)

/** The io of a loop on [this] stack: its sockets are links of [native] on the native stack, and of the JDK's channels on the JDK stack. */
internal fun NetStack.loopIo(native: () -> NativeLinks): LoopIo =
    when (this) {
        is NetStack.Native -> LoopIo(native)
        is NetStack.Jdk -> LoopIo { jdkLinks(this) }
    }
