package com.ditchoom.socket.loop

/**
 * A socket as the native poller watches it, read again whenever the poller adds it. A seat's poller asks once per seat
 * and calls [letGo] once when the seat ends: [current] keeps the descriptor's number the socket's until then, so the
 * poller never names a number the process has given to another socket.
 */
@InternalSocketLoopApi
actual class SocketRef(
    internal val letGo: () -> Unit = {},
    private val current: () -> PollHandle,
) {
    fun handle(): PollHandle = current()
}

@InternalSocketLoopApi
actual fun SocketRef.pollHandle(): PollHandle = handle()

private val notPolled = SocketRef { PollHandle.NotPolled }

@InternalSocketLoopApi
actual fun notPolledRef(): SocketRef = notPolled
