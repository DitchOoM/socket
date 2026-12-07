package com.ditchoom.socket.benchmark.android

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.flow.writeFully
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.ClientToServerSocket
import com.ditchoom.socket.ServerSocket
import com.ditchoom.socket.allocate
import com.ditchoom.socket.connect
import com.ditchoom.socket.useAsyncChannels
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration

/**
 * The JVM TCP transport the harness measures: `nio2` (AsynchronousSocketChannel, the shipped default) or `loop`
 * (the owned selector loops, `socket.jvm.tcp=loop`). [select] must run before any socket is allocated: both
 * switches are read at each `allocate()`.
 */
enum class TcpBackend {
    Nio2,
    Loop,
    ;

    fun select() {
        useAsyncChannels = this == Nio2
        if (this == Loop) System.setProperty(PROPERTY, "loop") else System.clearProperty(PROPERTY)
    }

    companion object {
        private const val PROPERTY = "socket.jvm.tcp"

        /** Back to the shipped default, so a later class in the same process starts clean. */
        fun reset() = Nio2.select()
    }
}

/**
 * A loopback TCP server on [backend] plus [clients] connections to it. In [Mode.Echo] the server writes every read
 * back; in [Mode.Drain] it only counts the bytes into [received].
 */
class AndroidTcpLoopback(
    backend: TcpBackend,
    clients: Int = 1,
    private val mode: Mode = Mode.Echo,
) : AutoCloseable {
    enum class Mode { Echo, Drain }

    val received = AtomicLong()
    private val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val server: ServerSocket
    val clients: List<ClientToServerSocket>

    init {
        backend.select()
        server = ServerSocket.allocate()
        val port =
            runBlocking {
                val accepted = server.bind(0, "127.0.0.1")
                serverScope.launch { accepted.collect { peer -> launch { serve(peer) } } }
                server.port()
            }
        this.clients = runBlocking { List(clients) { ClientSocket.connect(port, "127.0.0.1") } }
    }

    private suspend fun serve(peer: ClientSocket) {
        try {
            while (true) {
                when (val r = peer.read(Duration.INFINITE)) {
                    is ReadResult.Data ->
                        try {
                            if (mode == Mode.Echo) {
                                peer.writeFully(r.buffer, IO_TIMEOUT)
                            } else {
                                received.addAndGet(r.buffer.remaining().toLong())
                            }
                        } finally {
                            r.buffer.freeIfNeeded()
                        }
                    ReadResult.End, ReadResult.Reset -> break
                }
            }
        } catch (_: Exception) {
            // close() ended the connection.
        } finally {
            peer.close()
        }
    }

    override fun close() {
        runBlocking {
            clients.forEach { it.close() }
            server.close()
        }
        serverScope.cancel()
        TcpBackend.reset()
    }
}

/** Writes [request] (from position 0) and reads until as many bytes came back. */
internal suspend fun ClientSocket.roundTrip(request: PlatformBuffer): Int {
    val size = request.limit()
    request.position(0)
    writeFully(request, IO_TIMEOUT)
    var got = 0
    while (got < size) {
        when (val r = read(IO_TIMEOUT)) {
            is ReadResult.Data ->
                try {
                    got += r.buffer.remaining()
                } finally {
                    r.buffer.freeIfNeeded()
                }
            ReadResult.End, ReadResult.Reset -> error("the echo closed after $got of $size bytes")
        }
    }
    return got
}

internal fun filledBuffer(size: Int): PlatformBuffer =
    BufferFactory.Default.allocate(size).also { b ->
        repeat(size) { b.writeByte('r'.code.toByte()) }
        b.resetForRead()
    }
