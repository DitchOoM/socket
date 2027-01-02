@file:OptIn(InternalSocketApi::class)

package com.ditchoom.benchmark.android

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.orReturn
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpListener
import com.ditchoom.tcp.bindTcp
import com.ditchoom.tcp.connectTcp
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.Shutdown
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicLong

/** What this file's connections and servers belong to: nothing ends it, each leaves it when it ends. */
private val tcpOwner = ConnectionScope(CoroutineScope(SupervisorJob()))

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
    private val server: TcpListener
    val clients: List<TcpConnection>

    init {
        server =
            runBlocking { tcpOwner.bindTcp(BindTo.loopback(LocalPort.Ephemeral), ServerTls.Plaintext).orReturn { error("not bound: $it") } }
        serverScope.launch { server.serve { serve(this) } }
        val port = server.port.number
        this.clients =
            runBlocking {
                List(
                    clients,
                ) { tcpOwner.connectTcp(Dial("127.0.0.1", port), ClientTls.Plaintext).orReturn { error("no connection: $it") } }
            }
    }

    private suspend fun serve(peer: TcpConnection) {
        val scratch = BufferFactory.Default.allocate(SCRATCH_BYTES.bytes)
        try {
            while (true) {
                peer
                    .read(Deadline.UntilClosed) {
                        if (mode == Mode.Echo) {
                            while (remaining > 0) {
                                scratch.resetForWrite()
                                readInto(scratch)
                                scratch.resetForRead()
                                peer.write(scratch, Deadline.Within(IO_TIMEOUT)).orReturn { error("write failed: $it") }
                            }
                        } else {
                            received.addAndGet(remaining.toLong())
                            skip()
                        }
                    }.fold({ }, { break })
            }
        } catch (_: Exception) {
            // close() ended the connection.
        } finally {
            peer.close(Shutdown.DEFAULT_WITHIN)
        }
    }

    override fun close() {
        runBlocking {
            clients.forEach { it.close(Shutdown.DEFAULT_WITHIN) }
            server.stopAccepting()
        }
        serverScope.cancel()
    }
}

/** Writes [request] (from position 0) and reads until as many bytes came back. */
internal suspend fun TcpConnection.roundTrip(request: PlatformBuffer): Int {
    val size = request.limit()
    request.position(0)
    write(request, Deadline.Within(IO_TIMEOUT)).orReturn { error("write failed: $it") }
    var got = 0
    while (got < size) {
        got +=
            read(Deadline.Within(IO_TIMEOUT)) {
                val n = remaining
                skip()
                n
            }.orReturn { why -> error("the echo closed after $got of $size bytes: $why") }
    }
    return got
}

internal fun filledBuffer(size: Int): PlatformBuffer =
    BufferFactory.Default.allocate(size.bytes).also { b ->
        repeat(size) { b.writeByte('r'.code.toByte()) }
        b.resetForRead()
    }

private const val SCRATCH_BYTES = 64 * 1024
