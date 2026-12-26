package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.link.NativeLinks
import com.ditchoom.quic.quiche.link.jdkLinks
import com.ditchoom.quic.quiche.link.nativeLinks

/** What a socket on a loop opens its links with: the links of the loop's stack. */
internal class LoopIo(
    /** The links a socket on this loop is opened as. */
    val links: () -> NativeLinks,
)

/** The links of [this] stack as the platform has them: qnet's, epoll's, Network.framework and POSIX sockets, or the JDK's channels. */
internal fun NetStack.platformLinks(): NativeLinks =
    when (this) {
        is NetStack.Native -> nativeLinks(this)
        is NetStack.Jdk -> jdkLinks(this)
    }

/** The io of a loop on [this] stack, whose sockets are the links [links] makes for the stack: the platform's unless a test wraps them. */
internal fun NetStack.loopIo(links: (NetStack) -> NativeLinks): LoopIo = LoopIo { links(this) }
