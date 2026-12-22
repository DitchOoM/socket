package com.ditchoom.tcp.internal.nio.util

import com.ditchoom.tcp.WhileDialing
import com.ditchoom.tcp.prepareFailureMapping
import com.ditchoom.tcp.wrapJvmException
import com.ditchoom.transport.SocketOperation
import java.net.SocketAddress
import java.nio.channels.SocketChannel
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

internal suspend fun openSocketChannel(remote: SocketAddress? = null) =
    suspendCoroutine<SocketChannel> {
        // Before the open: its refusal may be a full descriptor table, and mapping that must load nothing.
        prepareFailureMapping()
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
