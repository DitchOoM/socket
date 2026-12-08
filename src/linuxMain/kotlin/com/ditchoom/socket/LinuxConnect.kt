package com.ditchoom.socket

import com.ditchoom.socket.linux.*
import kotlinx.cinterop.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException

/** A socket's connect, ended by the socket's [close] as well as by its own outcome. */
internal class ConnectUnlessClosed {
    private val closeRequested = CompletableDeferred<Unit>()

    /** Ends a connect in flight, and any after it. */
    fun close() {
        closeRequested.complete(Unit)
    }

    /**
     * [race]'s answer. A close cancels it, and each of its attempts with it, and this throws [SocketClosedException]; a
     * cancellation of the caller stays the caller's.
     */
    suspend fun <T> unlessClosed(race: suspend () -> T): T =
        try {
            coroutineScope {
                val running = async { race() }
                val watch =
                    launch {
                        closeRequested.await()
                        running.cancel()
                    }
                try {
                    running.await()
                } finally {
                    watch.cancel()
                }
            }
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            if (!closeRequested.isCompleted) throw e
            throw SocketClosedException.General("Socket closed while connecting")
        }
}

/** [block] with a new non-blocking socket, its options set, and [candidate]'s address; the socket is closed if it throws. */
@OptIn(ExperimentalForeignApi::class)
internal suspend inline fun <T> withSocketTo(
    candidate: ResolvedAddress,
    port: Int,
    options: IoTuning,
    block: (fd: Int, address: CPointer<sockaddr>, length: socklen_t) -> T,
): T =
    memScoped {
        val hints = alloc<addrinfo>()
        memset(hints.ptr, 0, sizeOf<addrinfo>().convert())
        hints.ai_family = AF_UNSPEC
        hints.ai_socktype = SOCK_STREAM
        hints.ai_protocol = IPPROTO_TCP
        hints.ai_flags = AI_NUMERICHOST
        val result = allocPointerTo<addrinfo>()
        val ret = getaddrinfo(candidate.ip, port.toString(), hints.ptr, result.ptr)
        if (ret != 0) {
            throw SocketUnknownHostException(candidate.ip, gai_strerror(ret)?.toKString() ?: "Unknown DNS error")
        }
        val entry = result.value?.pointed ?: throw SocketUnknownHostException(candidate.ip, "No address found")
        try {
            val fd = socket(entry.ai_family, SOCK_STREAM, 0)
            if (fd < 0) throw mapErrnoToException(errno, "socket")
            try {
                setNonBlocking(fd)
                applySocketOptions(fd, options)
                block(fd, entry.ai_addr!!, entry.ai_addrlen)
            } catch (e: Throwable) {
                closeSocket(fd)
                throw e
            }
        } finally {
            freeaddrinfo(result.value)
        }
    }
