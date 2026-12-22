package com.ditchoom.tcp.internal.nio.util

import com.ditchoom.tcp.WhileDialing
import com.ditchoom.tcp.wrapJvmException
import com.ditchoom.transport.SocketOperation
import java.nio.channels.Selector
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

internal suspend fun Selector.aClose() =
    suspendCoroutine<Unit> {
        try {
            it.resume(close())
        } catch (e: Throwable) {
            it.resumeWithException(wrapJvmException(e, WhileDialing.Not(SocketOperation.Shutdown)))
        }
    }
