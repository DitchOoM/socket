package com.ditchoom.socket.nio.util

import com.ditchoom.socket.LocalStall
import com.ditchoom.socket.SocketTimeoutException
import com.ditchoom.socket.wrapJvmException
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.net.SocketAddress
import java.nio.ByteBuffer
import java.nio.channels.NetworkChannel
import java.nio.channels.ReadableByteChannel
import java.nio.channels.SelectableChannel
import java.nio.channels.SocketChannel
import java.nio.channels.WritableByteChannel
import java.nio.channels.spi.AbstractSelectableChannel
import java.util.concurrent.TimeoutException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import kotlin.time.Duration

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

internal suspend fun SocketChannel.aConnect(
    remote: SocketAddress,
    timeout: Duration,
) = if (isBlocking) {
    val socket = socket()!!
    try {
        withContext(Dispatchers.IO) {
            socket.connect(remote, timeout.inWholeMilliseconds.toInt())
        }
    } catch (e: java.net.SocketTimeoutException) {
        throw SocketTimeoutException("Socket Connect timeout", LocalStall.Unsupported, cause = e)
    }
} else {
    suspendConnect(remote)
}

private suspend fun SocketChannel.suspendConnect(remote: SocketAddress) {
    suspendCancellableCoroutine<Boolean> {
        try {
            it.resume(connect(remote))
        } catch (e: Throwable) {
            it.resumeWithException(wrapJvmException(e))
        }
        closeOnCancel(it)
    }
}

/** Connects within [timeout]; a blocking channel connects on `Dispatchers.IO`. */
internal suspend fun SocketChannel.connect(
    remote: SocketAddress,
    timeout: Duration,
): Boolean {
    withTimeout(timeout) { aConnect(remote, timeout) }
    if (aFinishConnecting()) {
        return true
    }
    throw TimeoutException("Failed to connect to $remote within $timeout")
}

internal suspend fun SocketChannel.aFinishConnecting() =
    withContext(Dispatchers.Default) {
        suspendCancellableCoroutine {
            try {
                while (it.isActive && !finishConnect()) {
                }
                it.resume(true)
            } catch (e: Throwable) {
                it.resumeWithException(wrapJvmException(e))
            }
        }
    }

internal suspend fun SelectableChannel.aConfigureBlocking(block: Boolean) =
    suspendCoroutine<SelectableChannel> {
        try {
            it.resume(configureBlocking(block))
        } catch (e: Throwable) {
            it.resumeWithException(wrapJvmException(e))
        }
    }

internal suspend fun <T> T.readBlocking(buffer: ByteBuffer): Int where T : AbstractSelectableChannel, T : ReadableByteChannel =
    withContext(Dispatchers.IO) { suspendRead(buffer) }

internal suspend fun <T> T.writeBlocking(buffer: ByteBuffer): Int where T : AbstractSelectableChannel, T : WritableByteChannel =
    withContext(Dispatchers.IO) { suspendWrite(buffer) }

internal fun NetworkChannel.closeOnCancel(cont: CancellableContinuation<*>) {
    cont.invokeOnCancellation {
        blockingClose()
    }
}

private suspend fun ReadableByteChannel.suspendRead(buffer: ByteBuffer) =
    suspendCancellableCoroutine<Int> {
        try {
            val read = read(buffer)
            it.resume(read)
        } catch (ex: Throwable) {
            if (this is NetworkChannel) {
                closeOnCancel(it)
            }
            // Resume with the original exception if continuation is still active.
            // Don't wrap here — callers (BaseClientSocket.read) catch ClosedChannelException
            // and wrap to SocketClosedException themselves.
            if (it.isActive) {
                it.resumeWithException(ex)
            }
        }
    }

private suspend fun WritableByteChannel.suspendWrite(buffer: ByteBuffer) =
    suspendCancellableCoroutine<Int> {
        try {
            val wrote = write(buffer)
            it.resume(wrote)
        } catch (ex: Throwable) {
            if (this is NetworkChannel) {
                closeOnCancel(it)
            }
            if (it.isActive) {
                it.resumeWithException(ex)
            }
        }
    }
