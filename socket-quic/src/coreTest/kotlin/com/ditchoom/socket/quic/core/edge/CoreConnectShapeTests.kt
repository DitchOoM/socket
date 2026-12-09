package com.ditchoom.socket.quic.core.edge

import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.orReturn
import com.ditchoom.socket.ApplicationProtocol
import com.ditchoom.socket.quic.Alpn
import com.ditchoom.socket.quic.IdleTimeout
import com.ditchoom.socket.quic.QuicConnection
import com.ditchoom.socket.quic.QuicConnectionEnd
import com.ditchoom.socket.quic.QuicError
import com.ditchoom.socket.quic.QuicIncomingStream
import com.ditchoom.socket.quic.QuicListener
import com.ditchoom.socket.quic.QuicNotBound
import com.ditchoom.socket.quic.QuicNotConnected
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicStream
import com.ditchoom.socket.quic.bind
import com.ditchoom.socket.quic.connect
import com.ditchoom.socket.quic.core.testing.platformTlsConfig
import com.ditchoom.socket.quic.readEach
import com.ditchoom.socket.testkit.flight.recordedBlocking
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
 * The two forms of [QuicConnection.Companion.connect] and [QuicListener.Companion.bind]: host before port, the ALPN a
 * required argument, a block whose receiver is the connection and which closes it on return, throw and cancel, and
 * every failure an Outcome. The marker on the receivers keeps an outer connection out of reach:
 *
 * ```
 * QuicConnection.connect("a", 443, alpn) {
 *     QuicConnection.connect("b", 443, alpn) {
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
                    QuicConnection
                        .connect(LOOPBACK, port, ALPN, options) {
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
                    QuicConnection.connect(LOOPBACK, port, ALPN, options) {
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
                        QuicConnection.connect(LOOPBACK, port, ALPN, options) {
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
                val own = QuicNotConnected(QuicConnectionEnd.Network.NoUsablePath)
                val answer: Outcome<QuicNotConnected> = QuicConnection.connect(LOOPBACK, port, ALPN, options) { own }
                assertEquals(own, answer.orReturn { fail("the block's value was flattened into a failure: $it") })
            }
        }

    @Test
    fun theLongLivedFormIsTheCallersToClose() =
        recordedBlocking {
            bound { port ->
                val connection = QuicConnection.connect(LOOPBACK, port, ALPN, options).orReturn { fail("not connected: $it") }
                assertEquals(ApplicationProtocol("test"), connection.handshake.applicationProtocol)
                connection.close()
            }
        }

    @Test
    fun anAlpnTheServerDoesNotOfferIsNotConnectedWithTheTlsAlert() =
        recordedBlocking {
            bound { port ->
                var ran = false
                val why = QuicConnection.connect(LOOPBACK, port, Alpn("other"), options) { ran = true }.fold({ fail("connected") }, { it })
                assertFalse(ran, "the block runs only on a connection")
                val end = assertIs<QuicConnectionEnd.ByASide.ByPeerTransport>(assertIs<QuicNotConnected>(why).end)
                assertEquals<QuicError>(QuicError.CryptoError(ALERT_NO_APPLICATION_PROTOCOL), end.error)
            }
        }

    @Test
    fun aPortInUseIsNotBound() =
        recordedBlocking {
            bound { port ->
                var ran = false
                val why =
                    QuicListener
                        .bind(
                            port,
                            ALPN,
                            platformTlsConfig(),
                            options,
                            LOOPBACK,
                        ) { ran = true }
                        .fold({ fail("bound twice") }, { it })
                assertFalse(ran)
                assertEquals(port, assertIs<QuicNotBound>(why).port)
            }
        }

    @Test
    fun aHandlerThatThrowsEndsOnlyItsOwnConnection() =
        recordedBlocking {
            var first = true
            QuicListener
                .bind(0, ALPN, platformTlsConfig(), options, LOOPBACK) {
                    val serving =
                        launch {
                            serve {
                                if (first) {
                                    first = false
                                    throw Boom()
                                }
                                handleStreams(::echo)
                            }
                        }
                    val thrownOn = QuicConnection.connect(LOOPBACK, port, ALPN, options).orReturn { fail("not connected: $it") }
                    withTimeout(WAIT) { thrownOn.awaitEnd() }
                    val echoed =
                        QuicConnection
                            .connect(LOOPBACK, port, ALPN, options) { handshake.applicationProtocol }
                            .orReturn { fail("the listener stopped after one handler threw: $it") }
                    assertEquals(ApplicationProtocol("test"), echoed)
                    assertTrue(serving.isActive, "serve goes on after a handler threw")
                    serving.cancel()
                }.orReturn { fail("not bound: $it") }
        }

    private suspend fun bound(test: suspend (port: Int) -> Unit) {
        QuicListener
            .bind(0, ALPN, platformTlsConfig(), options, LOOPBACK) {
                val listener = this
                coroutineScope {
                    val serving = launch { listener.serve { handleStreams(::echo) } }
                    try {
                        test(listener.port)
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
        const val ALERT_NO_APPLICATION_PROTOCOL = 120
        val ALPN = Alpn("test")
        val WAIT = 10.seconds
        val options = QuicOptions.Default.withVerifyPeer(false).withIdleTimeout(IdleTimeout.After(10.seconds))
    }
}
