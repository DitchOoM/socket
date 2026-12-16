@file:OptIn(com.ditchoom.transport.ExperimentalDatagramApi::class, com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.buffer.bytes
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.DatagramOptions
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicCloseChoice
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.connect
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.handleStreams
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.quiche.core.edge.coreTestOptions
import com.ditchoom.quic.quiche.core.edge.public
import com.ditchoom.quic.quiche.core.edge.withCoreServer
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

/** A client that closes at once in the middle of a bulk write ends the server's connection with it, not at the idle timeout. */
class CoreImmediateCloseMidWriteTests {
    private fun cutOff(
        datagrams: Boolean,
        clients: Int,
    ) = recordedBlocking {
        val options =
            coreTestOptions.copy(
                idleTimeout = IdleTimeout.After(30.seconds),
                datagrams = if (datagrams) DatagramSupport.Enabled(DatagramOptions()) else DatagramSupport.Disabled,
            )
        val ended = (0 until clients).map { CompletableDeferred<Unit>() }
        val arrived =
            java.util.concurrent.atomic
                .AtomicInteger()
        withCoreServer(
            options = options,
            onConnection = { core ->
                val mine = ended[arrived.getAndIncrement()]
                val q = core.public()
                launch {
                    q.awaitEnd()
                    // An ended connection still holds the datagrams and stream bytes nobody read until the caller's close.
                    q.close()
                    mine.complete(Unit)
                }
                q.handleStreams { if (this is QuicStream) readEach { write(this).let { } } }
            },
        ) { server ->
            (0 until clients)
                .map {
                    async {
                        val c =
                            QuicConnection
                                .connect(
                                    Quiche,
                                    "127.0.0.1",
                                    server.port,
                                    Alpn("test"),
                                    options,
                                ).orReturn { fail("not connected: $it") }
                        if (datagrams) {
                            repeat(5) {
                                c.datagrams
                                    .send(
                                        c.bufferFactory.allocate(64.bytes).apply {
                                            repeat(64) { writeByte(1) }
                                            resetForRead()
                                        },
                                    ).let { }
                            }
                        }
                        val s = c.openStream().getOrElse { fail("no stream: $it") }
                        val heard = CompletableDeferred<Unit>()
                        val reader = launch { while (true) s.read { remaining.also { skip() } }.orReturn { return@launch } }
                        val writer =
                            launch {
                                repeat(16) {
                                    s.write { repeat(16_384) { writeByte(1) } }.let { }
                                    if (it == 2) heard.complete(Unit)
                                }
                            }
                        heard.await()
                        c.close(QuicCloseChoice.Immediate())
                        writer.cancelAndJoin()
                        reader.cancelAndJoin()
                    }
                }.awaitAll()
            withTimeout(10.seconds) { ended.forEach { it.await() } }
        }
    }

    @Test fun oneClientNoDatagrams() = cutOff(false, 1)

    @Test fun oneClientDatagrams() = cutOff(true, 1)

    @Test fun eightClientsNoDatagrams() = cutOff(false, 8)

    @Test fun eightClientsDatagrams() = cutOff(true, 8)

    private fun fail(message: String): Nothing = throw AssertionError(message)
}
