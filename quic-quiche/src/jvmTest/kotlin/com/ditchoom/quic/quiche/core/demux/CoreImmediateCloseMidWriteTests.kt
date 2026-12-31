@file:OptIn(com.ditchoom.transport.ExperimentalDatagramApi::class, com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.address.Dial
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.testkit.contract.negotiated
import com.ditchoom.io.write
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.DatagramOptions
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.forServer
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.quiche.core.edge.coreTestOptions
import com.ditchoom.quic.quiche.core.edge.public
import com.ditchoom.quic.quiche.core.edge.withCoreServer
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/** A client that closes at once in the middle of a bulk write ends the server's connection with it, not at the idle timeout. */
class CoreImmediateCloseMidWriteTests {
    private fun cutOff(
        datagrams: Boolean,
        clients: Int,
    ) = recordedBlocking {
        val options =
            coreTestOptions
                .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
                .withDatagrams(if (datagrams) DatagramSupport.Enabled(DatagramOptions.Default) else DatagramSupport.Disabled)
        val ended = (0 until clients).map { CompletableDeferred<Unit>() }
        val arrived =
            java.util.concurrent.atomic
                .AtomicInteger()
        withCoreServer(
            realClock,
            options = options.forServer(),
            onConnection = { core ->
                val mine = ended[arrived.getAndIncrement()]
                val q = core.public()
                launch {
                    q.awaitEnd()
                    // An ended connection still holds the datagrams and stream bytes nobody read until the caller's close.
                    q.close()
                    mine.complete(Unit)
                }
                q.acceptEachStream { if (this is QuicStream) readEach { write(this).let { } } }
            },
        ) { server ->
            (0 until clients)
                .map {
                    async {
                        connectionScope {
                            val c =
                                connectQuic(
                                    Quiche,
                                    Dial("127.0.0.1", server.port),
                                    Alpn("test"),
                                    options,
                                ).orReturn { fail("not connected: $it") }
                            if (datagrams) {
                                repeat(5) {
                                    val payload = c.bufferFactory.allocate(64.bytes)
                                    repeat(64) { payload.writeByte(1) }
                                    payload.resetForRead()
                                    c.datagrams
                                        .negotiated()
                                        .send(payload)
                                        .let { }
                                    payload.freeIfNeeded()
                                }
                            }
                            val s = c.open().getOrElse { fail("no stream: $it") }
                            val heard = CompletableDeferred<Unit>()
                            // The server offers a connection to its handler only once it has seen the handshake complete ahead of
                            // anything that ends it: a client that closes in the flight that completes the handshake is never offered
                            // (ServerOfferAtEndVirtualTests). The first echo is the server's handler running, so the close comes after it.
                            val echoed = CompletableDeferred<Unit>()
                            val reader =
                                launch {
                                    while (true) {
                                        s.read { remaining.also { skip() } }.orReturn { return@launch }
                                        echoed.complete(Unit)
                                    }
                                }
                            val writer =
                                launch {
                                    repeat(16) {
                                        s.write { repeat(16_384) { writeByte(1) } }.let { }
                                        if (it == 2) heard.complete(Unit)
                                    }
                                }
                            heard.await()
                            echoed.await()
                            c.abort(QuicAppErrorCode(0))
                            writer.cancelAndJoin()
                            reader.cancelAndJoin()
                        }
                    }
                }.awaitAll()
            withTimeoutOrNull(10.seconds) { ended.forEach { it.await() } }
                ?: fail(
                    "${arrived.get()} of $clients connections were offered to the server's handler; " +
                        "${ended.count { it.isCompleted }} ended",
                )
        }
    }

    @Test fun oneClientNoDatagrams() = cutOff(false, 1)

    @Test fun oneClientDatagrams() = cutOff(true, 1)

    @Test fun eightClientsNoDatagrams() = cutOff(false, 8)

    @Test fun eightClientsDatagrams() = cutOff(true, 8)

    private fun fail(message: String): Nothing = throw AssertionError(message)
}
