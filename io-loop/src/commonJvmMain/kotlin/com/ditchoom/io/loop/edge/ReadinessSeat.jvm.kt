package com.ditchoom.io.loop.edge

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.ChannelLoop
import com.ditchoom.io.loop.LoopStopped
import com.ditchoom.io.loop.Ops
import com.ditchoom.io.loop.SocketRef
import java.nio.channels.SelectableChannel

/** The seat of a NIO [channel], whose own operations say whether it is a listener. The JDK keeps its descriptor until the loop let go of it. */
@InternalIoApi
fun ReadinessSeat(
    channel: SelectableChannel,
    loop: ChannelLoop,
    onLoopStopped: (LoopStopped) -> Unit,
): ReadinessSeat = ReadinessSeat(SocketRef(channel), channel.validOps() and (Ops.ACCEPT or Ops.READ), loop, onLoopStopped = onLoopStopped)
