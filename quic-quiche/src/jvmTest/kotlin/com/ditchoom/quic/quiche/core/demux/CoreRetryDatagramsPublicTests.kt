@file:OptIn(com.ditchoom.transport.ExperimentalDatagramApi::class, com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.address.Dial
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.DatagramOptions
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.HandshakePolicy
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicClientOptions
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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/** Retry and NEW_TOKEN address validation through the public API, with datagrams on or off at either end. */
class CoreRetryDatagramsPublicTests {
    private fun options(on: Boolean): QuicClientOptions =
        coreTestOptions
            .withDatagrams(if (on) DatagramSupport.Enabled(DatagramOptions.Default) else DatagramSupport.Disabled)
            .withHandshakePolicy(HandshakePolicy.Bounded(5.seconds))
            .withIdleTimeout(
                (IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout,
            )

    private fun retried(
        serverDatagrams: Boolean,
        clientDatagrams: Boolean,
        future: FutureTokens,
    ) = recordedBlocking { retriedOnce(serverDatagrams, clientDatagrams, future) }

    private fun fourAtATime(
        datagrams: Boolean,
        future: FutureTokens,
    ) = recordedBlocking {
        repeat(3) {
            kotlinx.coroutines.coroutineScope {
                (0 until 4).map { async { retriedOnce(datagrams, datagrams, future) } }.awaitAll()
            }
        }
    }

    @Test fun fourAtATimeRetryAndNewTokenDatagramsOn() = fourAtATime(true, FutureTokens.Issued())

    @Test fun fourAtATimeRetryAndNewTokenDatagramsOff() = fourAtATime(false, FutureTokens.Issued())

    private suspend fun retriedOnce(
        serverDatagrams: Boolean,
        clientDatagrams: Boolean,
        future: FutureTokens,
    ) {
        withCoreServer(
            realClock,
            config = ServerConfig(addressValidation = AddressValidation.Retry(), futureTokens = future, clocks = realClock.clocks),
            options = options(serverDatagrams).forServer(),
            onConnection = { core -> core.public().acceptEachStream { if (this is QuicStream) readEach { write(this).let { } } } },
        ) { server ->
            repeat(2) {
                connectionScope {
                    val c =
                        connectQuic(Quiche, Dial("127.0.0.1", server.port), Alpn("test"), options(clientDatagrams)).orReturn {
                            val k = server.counts
                            fail(
                                "not connected: $it; accepted=${k.accepted} unknown=${k.droppedUnknown} adm=${k.droppedAdmission} backlog=${k.droppedBacklog}/${k.backlogged} token=${k.droppedToken} proven=${k.tokensProven} retries=${k.retriesSent} routed=${k.routed}",
                            )
                        }
                    val s = c.open().getOrElse { fail("no stream: $it") }
                    s.write { repeat(1000) { writeByte(1) } }.orReturn { fail("write: $it") }
                    var got = 0
                    while (got < 1000) got += s.read { remaining.also { skip() } }.orReturn { fail("read: $it") }
                    c.close()
                }
            }
            assertEquals(2L, server.counts.accepted)
        }
    }

    @Test fun retryServerOffClientOff() = retried(false, false, FutureTokens.NotIssued)

    @Test fun retryServerOnClientOff() = retried(true, false, FutureTokens.NotIssued)

    @Test fun retryServerOnClientOn() = retried(true, true, FutureTokens.NotIssued)

    @Test fun retryAndNewTokenServerOnClientOn() = retried(true, true, FutureTokens.Issued())

    @Test fun retryAndNewTokenServerOffClientOn() = retried(false, true, FutureTokens.Issued())
}
