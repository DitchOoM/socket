package com.ditchoom.socket.benchmark.android

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.writeFully
import com.ditchoom.outcome.orReturn
import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.ServerSocket
import com.ditchoom.socket.read
import com.ditchoom.socket.tcp.BoundServer
import com.ditchoom.socket.tcp.allocate
import com.ditchoom.socket.tcp.bind
import com.ditchoom.socket.tcp.connect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicLong

/**
 * A loopback TCP server plus [clients] connections to it. In [Mode.Echo] the server writes every read
 * back; in [Mode.Drain] it only counts the bytes into [received].
 */
class AndroidTcpLoopback(
    clients: Int = 1,
    private val mode: Mode = Mode.Echo,
) : AutoCloseable {
    enum class Mode { Echo, Drain }

    val received = AtomicLong()
    private val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val server: BoundServer
    val clients: List<ClientSocket>

    init {
        server = runBlocking { ServerSocket.bind(0, host = "127.0.0.1").orReturn { error("not bound: $it") } }
        serverScope.launch { server.serve { serve(this) } }
        val port = server.port
        this.clients = runBlocking { List(clients) { ClientSocket.connect("127.0.0.1", port).orReturn { error("no connection: $it") } } }
    }

    private suspend fun serve(peer: ClientSocket) {
        val scratch = BufferFactory.Default.allocate(SCRATCH_BYTES)
        try {
            while (true) {
                peer
                    .read(ReadPolicy.UntilClosed) { lent ->
                        if (mode == Mode.Echo) {
                            while (lent.remaining > 0) {
                                scratch.resetForWrite()
                                lent.readInto(scratch)
                                scratch.resetForRead()
                                peer.writeFully(scratch, IO_TIMEOUT)
                            }
                        } else {
                            received.addAndGet(lent.remaining.toLong())
                            lent.skip()
                        }
                    }.fold({ }, { break })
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
    }
}

/** Writes [request] (from position 0) and reads until as many bytes came back. */
internal suspend fun ClientSocket.roundTrip(request: PlatformBuffer): Int {
    val size = request.limit()
    request.position(0)
    writeFully(request, IO_TIMEOUT)
    var got = 0
    while (got < size) {
        got +=
            read(ReadPolicy.Bounded(IO_TIMEOUT)) {
                val n = it.remaining
                it.skip()
                n
            }.orReturn { why -> error("the echo closed after $got of $size bytes: $why") }
    }
    return got
}

internal fun filledBuffer(size: Int): PlatformBuffer =
    BufferFactory.Default.allocate(size).also { b ->
        repeat(size) { b.writeByte('r'.code.toByte()) }
        b.resetForRead()
    }

private const val SCRATCH_BYTES = 64 * 1024
