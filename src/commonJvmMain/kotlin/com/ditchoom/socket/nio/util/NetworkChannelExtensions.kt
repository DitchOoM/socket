package com.ditchoom.socket.nio.util

import com.ditchoom.socket.WriteShutdown
import com.ditchoom.socket.wrapJvmException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.SocketAddress
import java.nio.channels.AsynchronousSocketChannel
import java.nio.channels.NetworkChannel
import java.nio.channels.SocketChannel
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

internal fun NetworkChannel.localAddressOrNull(): SocketAddress? =
    try {
        localAddress
    } catch (e: Exception) {
        null
    }

/** Closes on the IO pool, and closes even for a caller already cancelled (a close in its `finally`): a close must close. */
internal suspend fun NetworkChannel.aClose() =
    withContext(NonCancellable + Dispatchers.IO) {
        suspendCoroutine<Unit> { cont ->
            blockingClose()
            cont.resume(Unit)
        }
    }

/** Ends our direction with a FIN after what was written; reads go on. [WriteShutdown.Unsupported] for a channel with no TCP. */
internal fun NetworkChannel.shutdownOutputNow(): WriteShutdown {
    try {
        when (this) {
            is SocketChannel -> shutdownOutput()
            is AsynchronousSocketChannel -> shutdownOutput()
            else -> return WriteShutdown.Unsupported
        }
    } catch (e: IOException) {
        throw wrapJvmException(e)
    }
    return WriteShutdown.Sent
}

internal fun NetworkChannel.blockingClose() {
    try {
        if (this is SocketChannel) {
            shutdownInput()
        } else if (this is AsynchronousSocketChannel) {
            shutdownInput()
        }
    } catch (_: Throwable) {
    }
    try {
        if (this is SocketChannel) {
            shutdownOutput()
        } else if (this is AsynchronousSocketChannel) {
            shutdownOutput()
        }
    } catch (_: Throwable) {
    }
    try {
        close()
    } catch (_: Throwable) {
        // Specification says that it is Ok to call it any time, but reality is different,
        // so we have just to ignore exception
    }
}
