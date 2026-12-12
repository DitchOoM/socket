package com.ditchoom.io.loop

import com.ditchoom.io.InternalIoApi

/** A socket as the native poller watches it, read again whenever the poller adds it. */
@InternalIoApi
actual class SocketRef(
    private val current: () -> PollHandle,
) {
    fun handle(): PollHandle = current()
}

/**
 * The [SocketRef] that reads [current]. A module above calls this, not the constructor: on a Linux host, compiling a
 * shared native source set of it to metadata sees the expect class, which has none.
 */
@InternalIoApi
fun socketRefOf(current: () -> PollHandle): SocketRef = SocketRef(current)

@InternalIoApi
actual fun SocketRef.pollHandle(): PollHandle = handle()

private val notPolled = SocketRef { PollHandle.NotPolled }

@InternalIoApi
actual fun notPolledRef(): SocketRef = notPolled
