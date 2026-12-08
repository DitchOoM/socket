@file:OptIn(InternalSocketLoopApi::class)

package com.ditchoom.socket.epoll

import com.ditchoom.socket.loop.ChannelLoop
import com.ditchoom.socket.loop.InternalSocketLoopApi
import com.ditchoom.socket.loop.LoopStopped
import com.ditchoom.socket.loop.LoopTask
import com.ditchoom.socket.nio.seat.TcpSeat
import kotlinx.coroutines.CompletableDeferred

/** Every shared loop has opened its own descriptors and let go of those of the sockets closed before this call. */
internal suspend fun settleLoops() {
    val turns = List(TcpSeat.loops.size) { Turn().also(TcpSeat.loops.next()::submit) }
    turns.forEach { it.taken.await() }
}

private class Turn : LoopTask() {
    val taken = CompletableDeferred<Unit>()

    override fun run(loop: ChannelLoop) {
        taken.complete(Unit)
    }

    override fun gone(end: LoopStopped) {
        taken.complete(Unit)
    }
}
