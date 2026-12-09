package com.ditchoom.socket.internal.nio.util

import com.ditchoom.socket.tcp.wrapJvmException
import java.net.SocketAddress
import java.nio.channels.SocketChannel
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

internal suspend fun openSocketChannel(remote: SocketAddress? = null) =
    suspendCoroutine<SocketChannel> {
        try {
            it.resume(
                if (remote == null) {
                    SocketChannel.open()
                } else {
                    SocketChannel.open(remote)
                },
            )
        } catch (e: Throwable) {
            it.resumeWithException(wrapJvmException(e))
        }
    }

internal fun SocketChannel.remoteAddressOrNull(): SocketAddress? =
    try {
        remoteAddress
    } catch (e: Exception) {
        null
    }
