package com.ditchoom.socket.loop.edge

import com.ditchoom.socket.loop.ChannelLoop
import com.ditchoom.socket.loop.InternalSocketLoopApi
import com.ditchoom.socket.loop.LoopStopped
import com.ditchoom.socket.loop.SocketRef
import java.nio.channels.SelectableChannel
import java.nio.channels.SelectionKey

/** A NIO [channel]'s [ReadinessSeat]: a listener's incoming side waits for an accept, any other's for a read. */
@InternalSocketLoopApi
fun ReadinessSeat(
    channel: SelectableChannel,
    loop: ChannelLoop,
    onLoopStopped: (LoopStopped) -> Unit,
): ReadinessSeat =
    ReadinessSeat(
        SocketRef(channel),
        channel.validOps() and (SelectionKey.OP_ACCEPT or SelectionKey.OP_READ),
        loop,
        onLoopStopped,
    )
