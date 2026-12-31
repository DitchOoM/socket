package com.ditchoom.http.json

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.Route
import com.ditchoom.http.client.http
import com.ditchoom.io.readEach
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpOptions
import com.ditchoom.tcp.transport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.IoTuning
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * [TransportConfig.heldBytes] over a real TCP socket: a streaming handler that stops holds the server back at the bound
 * (the connection stops reading once that much is held), not at the 64 MiB default; released, it reads the rest whole.
 */
class HeldBytesBoundTest {
    @Test
    fun aSlowStreamingHandlerStallsReadsAtTheConfiguredHeldBytes() =
        runBlocking {
            val bound = 256L * 1024
            val stalled = stalledAt(tuned.withHeldBytes(bound.bytes))
            // The kernel's buffers (16 KiB each way, as asked) and one read in flight are on top of the bound.
            assertTrue(stalled <= bound + SLACK, "the server got $stalled bytes out against a $bound byte bound")
        }

    @Test
    fun theDefaultBoundLetsTheSameHandlerFallFarBehind() =
        runBlocking {
            val stalled = stalledAt(tuned)
            assertTrue(stalled > 4 * SLACK, "with 64 MiB held the server is not held back at a small bound: $stalled")
        }

    private val tuned =
        TransportConfig.Default.withIo(IoTuning.Default.withReadBufferSize((16 * 1024).bytes))

    /** How far a server writing [SIZE] bytes got while the handler sat on its first piece; then the rest is read. */
    private suspend fun CoroutineScope.stalledAt(config: TransportConfig): Long {
        val written = AtomicLong()
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val writer =
            thread {
                server.accept().use { s ->
                    s.sendBufferSize = KERNEL_BUFFER
                    val input = s.getInputStream()
                    var tail = 0
                    s.soTimeout = 10_000
                    while (tail != 0x0d0a0d0a) {
                        val b = input.read()
                        check(b >= 0) { "the client ended the connection before its request head" }
                        tail = (tail shl 8) or b
                    }
                    val out = s.getOutputStream()
                    out.write("HTTP/1.1 200 OK\r\ncontent-length: $SIZE\r\n\r\n".encodeToByteArray())
                    val block = ByteArray(4 * 1024)
                    while (written.get() < SIZE) {
                        out.write(block)
                        written.addAndGet(block.size.toLong())
                    }
                    out.flush()
                }
            }
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()))
        val http =
            owner.http(
                TcpConnection.transport(
                    Dial("127.0.0.1", server.localPort),
                    ClientTls.Plaintext,
                    options = TcpOptions.Default.withReceiveBuffer(KERNEL_BUFFER.bytes),
                    config = config,
                ),
                Origin.Http("127.0.0.1"),
                BufferFactory.managed(),
            )
        try {
            val gate = CompletableDeferred<Unit>()
            var read = 0L
            val call =
                async(Dispatchers.Default) {
                    http.call(GET) { path("/") }.readLent {
                        body.readEach {
                            gate.await()
                            read += remaining
                            skip()
                        }
                    }
                }
            // Stalled once the server makes no progress for a while.
            var last = -1L
            while (true) {
                delay(400)
                val now = written.get()
                if (now == last || now >= SIZE) break
                last = now
            }
            val stalled = written.get()
            gate.complete(Unit)
            assertIs<HttpResult.Success<*>>(call.await())
            assertEquals(SIZE, read, "released, the handler reads the rest whole")
            writer.join()
            return stalled
        } finally {
            runBlocking { owner.shutdown(Shutdown.Immediate) }
            server.close()
        }
    }

    private companion object {
        val GET = Route(Method.Get, ReplaySafety.Safe)
        const val SIZE = 12L * 1024 * 1024
        const val KERNEL_BUFFER = 16 * 1024
        const val SLACK = 1024L * 1024
    }
}
