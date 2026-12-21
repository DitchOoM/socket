package com.ditchoom.tcp.internal.nio.util

import com.ditchoom.tcp.WhileDialing
import com.ditchoom.tcp.wrapJvmException
import com.ditchoom.transport.SocketOperation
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
            it.resumeWithException(wrapJvmException(e, WhileDialing.Not(SocketOperation.Open)))
        }
    }

internal fun SocketChannel.remoteAddressOrNull(): SocketAddress? =
    try {
        remoteAddress
    } catch (e: Exception) {
        null
    }
