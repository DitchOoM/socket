package com.ditchoom.tcp.internal.nio.util

import com.ditchoom.tcp.WhileDialing
import com.ditchoom.tcp.wrapJvmException
import com.ditchoom.transport.SocketOperation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.SocketAddress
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

/**
 * Closes on the IO pool, and closes even for a caller already cancelled (a close in its `finally`): a close must close. It then
 * returns to that caller, which has more to do once the channel is closed (tell the loop to drop its key). That takes a
 * [NonCancellable] around the hop: one added to the hop's own context raises the caller's cancellation as the hop returns.
 */
internal suspend fun NetworkChannel.aClose() =
    withContext(NonCancellable) {
        withContext(Dispatchers.IO) {
            suspendCoroutine<Unit> { cont ->
                blockingClose()
                cont.resume(Unit)
            }
        }
    }

/** Ends our direction with a FIN after what was written; reads go on. A channel with no TCP has nothing to end. */
internal fun NetworkChannel.shutdownOutputNow() {
    try {
        if (this is SocketChannel) shutdownOutput()
    } catch (e: IOException) {
        throw wrapJvmException(e, WhileDialing.Not(SocketOperation.Shutdown))
    }
}

internal fun NetworkChannel.blockingClose() {
    try {
        if (this is SocketChannel) shutdownInput()
    } catch (_: Throwable) {
    }
    try {
        if (this is SocketChannel) shutdownOutput()
    } catch (_: Throwable) {
    }
    try {
        close()
    } catch (_: Throwable) {
        // Specification says that it is Ok to call it any time, but reality is different,
        // so we have just to ignore exception
    }
}
