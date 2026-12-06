package com.ditchoom.socket.loop

/** A socket as the native poller watches it, read again whenever the poller adds it. */
@InternalSocketLoopApi
actual class SocketRef(
    private val current: () -> PollHandle,
) {
    fun handle(): PollHandle = current()
}

@InternalSocketLoopApi
actual fun SocketRef.pollHandle(): PollHandle = handle()

private val notPolled = SocketRef { PollHandle.NotPolled }

@InternalSocketLoopApi
actual fun notPolledRef(): SocketRef = notPolled
