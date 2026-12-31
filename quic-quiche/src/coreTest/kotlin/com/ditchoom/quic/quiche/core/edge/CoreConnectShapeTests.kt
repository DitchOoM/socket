@file:OptIn(InternalSocketApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.bindQuic
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.readEach
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NoCommonProtocol
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.connectionScope
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * The block forms of [connectQuic] and [bindQuic]: host before port, the ALPN a
 * required argument, a block whose receiver is the connection and which closes it on return, throw and cancel, and
 * every failure an Outcome. The marker on the receivers keeps an outer connection out of reach:
 *
 * ```
 * connectQuic(Quiche, Dial("a", 443), alpn) {
 *     connectQuic(Quiche, Dial("b", 443), alpn) {
 *         openStream()          // b's
 *     }
 *     // in the inner block, `close()` of a would need `this@connect`: it does not compile unqualified
 * }
 * ```
 */
class CoreConnectShapeTests {
    @Test
    fun theBlockFormRunsOnTheConnectionAndClosesItOnReturn() =
        recordedBlocking {
            bound { port ->
                lateinit var inside: QuicConnection
                val answer =
                    connectQuic(Quiche, Dial(LOOPBACK, port), ALPN, options) {
                        inside = this
                        handshake.applicationProtocol
                    }.orReturn { fail("not connected: $it") }
                assertEquals(ApplicationProtocol("test"), answer)
                withTimeout(WAIT) { inside.awaitEnd() }
            }
        }

    @Test
    fun theBlockFormClosesTheConnectionOnThrowAndTheThrowGoesOn() =
        recordedBlocking {
            bound { port ->
                lateinit var inside: QuicConnection
                assertFailsWith<Boom> {
                    connectQuic(Quiche, Dial(LOOPBACK, port), ALPN, options) {
                        inside = this
                        throw Boom()
                    }
                }
                withTimeout(WAIT) { inside.awaitEnd() }
            }
        }

    @Test
    fun theBlockFormClosesTheConnectionOnCancel() =
        recordedBlocking {
            bound { port ->
                val entered = CompletableDeferred<QuicConnection>()
                val job =
                    launch {
                        connectQuic(Quiche, Dial(LOOPBACK, port), ALPN, options) {
                            entered.complete(this)
                            awaitCancellation()
                        }
                    }
                val inside = withTimeout(WAIT) { entered.await() }
                job.cancelAndJoin()
                withTimeout(WAIT) { inside.awaitEnd() }
            }
        }

    @Test
    fun aBlockAnsweringAFailureIsTheBlocksValueNotTheConnectsFailure() =
        recordedBlocking {
            bound { port ->
                val own =
                    NotOpened(TransportFailure.Connect.Refused(Dialed.Target(Dial(LOOPBACK, port))), Dialed.Target(Dial(LOOPBACK, port)))
                val answer: Outcome<NotOpened, Failure> = connectQuic(Quiche, Dial(LOOPBACK, port), ALPN, options) { own }
                assertEquals(own, answer.orReturn { fail("the block's value was flattened into a failure: $it") })
            }
        }

    @Test
    fun theLongLivedFormIsTheCallersToClose() =
        recordedBlocking {
            bound { port ->
                connectionScope {
                    val connection = connectQuic(Quiche, Dial(LOOPBACK, port), ALPN, options).orReturn { fail("not connected: $it") }
                    assertEquals(ApplicationProtocol("test"), connection.handshake.applicationProtocol)
                    connection.close()
                }
            }
        }

    @Test
    fun anAlpnTheServerDoesNotOfferIsNoCommonProtocol() =
        recordedBlocking {
            bound { port ->
                var ran = false
                val why =
                    connectQuic(
                        Quiche,
                        Dial(LOOPBACK, port),
                        Alpn("other"),
                        options,
                    ) { ran = true }
                        .fold({ fail("connected") }, { it })
                assertFalse(ran, "the block runs only on a connection")
                assertEquals(listOf(ApplicationProtocol("other")), assertIs<NoCommonProtocol>(why).offered)
            }
        }

    @Test
    fun aPortInUseIsNotBound() =
        recordedBlocking {
            bound { port ->
                var ran = false
                val why =
                    bindQuic(
                        Quiche,
                        BindTo.at(IpAddress(LOOPBACK), LocalPort.At(Port(port))),
                        ALPN,
                        platformTlsConfig(),
                        options.forServer(),
                    ) { ran = true }
                        .fold({ fail("bound twice") }, { it })
                assertFalse(ran)
                assertEquals(BindTo.at(IpAddress(LOOPBACK), LocalPort.At(Port(port))), assertIs<NotBound.PortTaken.AddressInUse>(why).at)
            }
        }

    @Test
    fun aHandlerThatThrowsEndsOnlyItsOwnConnection() =
        recordedBlocking {
            var first = true
            bindQuic(Quiche, BindTo.at(IpAddress(LOOPBACK), LocalPort.Ephemeral), ALPN, platformTlsConfig(), options.forServer()) {
                val serving =
                    launch {
                        serve {
                            if (first) {
                                first = false
                                throw Boom()
                            }
                            acceptEachStream(::echo)
                        }
                    }
                connectionScope {
                    val thrownOn = connectQuic(Quiche, Dial(LOOPBACK, port), ALPN, options).orReturn { fail("not connected: $it") }
                    withTimeout(WAIT) { thrownOn.awaitEnd() }
                }
                val echoed =
                    connectQuic(Quiche, Dial(LOOPBACK, port), ALPN, options) { handshake.applicationProtocol }
                        .orReturn { fail("the listener stopped after one handler threw: $it") }
                assertEquals(ApplicationProtocol("test"), echoed)
                assertTrue(serving.isActive, "serve goes on after a handler threw")
                serving.cancel()
            }.orReturn { fail("not bound: $it") }
        }

    private suspend fun bound(test: suspend (port: Int) -> Unit) {
        bindQuic(Quiche, BindTo.at(IpAddress(LOOPBACK), LocalPort.Ephemeral), ALPN, platformTlsConfig(), options.forServer()) {
            val listener = this
            coroutineScope {
                val serving = launch { listener.serve { acceptEachStream(::echo) } }
                try {
                    test(listener.port.number)
                } finally {
                    serving.cancel()
                }
            }
        }.orReturn { fail("not bound: $it") }
    }

    private suspend fun echo(incoming: QuicIncomingStream) {
        if (incoming is QuicStream) incoming.receive.seam.readEach { incoming.send.seam.write(it) }
    }

    private class Boom : RuntimeException("boom")

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        val ALPN = Alpn("test")
        val WAIT = 10.seconds
        val options =
            QuicClientOptions.Default
                .withCertificateCheck(
                    QuicCertificateCheck.Skipped,
                ).withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)
    }
}
