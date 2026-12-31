@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.http.h3

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.writeText
import com.ditchoom.http.Status
import com.ditchoom.http.Url
import com.ditchoom.http.h3.client.H3
import com.ditchoom.http.h3.webtransport.Http3WebTransport
import com.ditchoom.http.h3.webtransport.Http3WebTransportOptions
import com.ditchoom.http.h3.webtransport.WebTransportUse
import com.ditchoom.io.Arrival
import com.ditchoom.io.BidiStream
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.streamTransport
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Want
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpListener
import com.ditchoom.tcp.bind
import com.ditchoom.tcp.transport
import com.ditchoom.testkit.scaled
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.webtransport.connectWebTransport
import com.ditchoom.webtransport.streamTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * One small protocol, written once, over TCP, over QUIC and over WebTransport. The client sends numbers, one a line, each after the answer to
 * the one before; the server answers each with the sum so far. Neither end names what carries it: the client is a [Machine] that runs on a
 * [Transport], the server a function of a [BidiStream], and every carrier is held to the same assertions.
 */
abstract class OneProtocolStackedSuite : Http3LoopbackHarness() {
    @Test
    fun overTcp() =
        speaks { protocol ->
            val server =
                TcpListener
                    .bind(
                        BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral),
                        ServerTls.Plaintext,
                        config = TransportConfig.Default,
                    ).orReturn {
                        fail("not bound: $it")
                    }
            val serving = launch { server.serve { sums(protocol.served) } }
            protocol.on(
                TcpConnection.transport(Dial("127.0.0.1", server.port.number), ClientTls.Plaintext, config = TransportConfig.Default),
            )
            server.stopAccepting()
            serving.cancelAndJoin()
        }

    @Test
    fun overAQuicStream() =
        speaks { protocol ->
            withLoopbackQuicServer(0, testTlsConfig(), serverQuicOptions) {
                val serving = launch { connections { acceptEach { it.stream().sums(protocol.served) } } }
                connectQuic(
                    Quiche,
                    Dial("localhost", port),
                    H3,
                    clientQuicOptions,
                    connectionOptions.withConnectTimeout(15.seconds.scaled),
                ) { protocol.on(streamTransport()) }.getOrElse { fail("not connected: $it") }
                serving.cancelAndJoin()
            }
        }

    @Test
    fun overAWebTransportStream() =
        speaks { protocol ->
            bindHttp3(
                port = 0,
                tlsConfig = testTlsConfig(),
                quicOptions = serverQuicOptions,
                connectionOptions = connectionOptions,
                webTransport = WebTransportUse.On(),
                onWebTransport = { offer -> offer.accept { acceptEach { it.stream().sums(protocol.served) } } },
                onRequest = { respond(h3Head(Status.NotFound)) },
            ) {
                connectWebTransport(
                    Http3WebTransport(Quiche, Http3WebTransportOptions.Default.withQuic(clientQuicOptions)),
                    Url.Https("https://localhost:${port.number}/sums"),
                    config = connectionOptions.withConnectTimeout(15.seconds.scaled),
                ) { protocol.on(streamTransport()) }.getOrElse { fail("no session: $it") }
            }
        }

    private fun speaks(carried: suspend CoroutineScope.(Protocol) -> Unit) =
        runHttp3LoopbackTest { wrapTestBody { coroutineScope { carried(Protocol()) } } }

    /** What every carrier must show. */
    private class Protocol {
        /** How each stream ended for the server. */
        val served = Channel<End>(Channel.UNLIMITED)

        /** Two sessions, one after the other: a dial each over TCP, a stream each of one connection elsewhere. */
        suspend fun on(transport: Transport) {
            for ((numbers, sums) in listOf(listOf(1, 2, 3) to listOf(1, 3, 6), listOf(40, 2) to listOf(40, 42))) {
                val client = Sums(numbers)
                val session = Session(client, Limits.Default, Reconnect.Never)
                assertIs<End.PeerFinished>(session.runOn(transport).last)
                assertEquals(sums, client.answers)
                assertIs<End.PeerFinished>(served.receive())
            }
        }
    }

    /** The client: [numbers], one at a time, then its finish. */
    private class Sums(
        private val numbers: List<Int>,
    ) : Machine,
        MachineFactory {
        val answers = ArrayList<Int>()
        private var sent = 0
        private var finished = false
        private val line = StringBuilder()

        override fun machine(
            session: Session,
            link: LinkAttempt,
        ): Machine = this

        override fun verdict(end: Failure): Failure = end

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            while (input.bytes.remaining() > 0) {
                val c =
                    input.bytes
                        .readByte()
                        .toInt()
                        .toChar()
                if (c == '\n') answers += line.toString().toInt().also { line.clear() } else line.append(c)
            }
            return Want.More
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            if (sent == answers.size && sent < numbers.size) out.buffer().writeText("${numbers[sent++]}\n")
            if (answers.size == numbers.size && !finished) {
                finished = true
                out.cut(Mark.Finished)
            }
            return Next.Idle
        }

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) = Unit
    }
}

/** The server: answers each number with the sum so far until the client finished, and tells [ended] how that was. */
private suspend fun BidiStream.sums(ended: Channel<End>) {
    var sum = 0
    var line = ""
    val end =
        readEach {
            line += readString()
            while ('\n' in line) {
                sum += line.substringBefore('\n').toInt()
                line = line.substringAfter('\n')
                write { writeText("$sum\n") }.fold({ }, { fail("the answer was not sent: $it") })
            }
        }
    closeWrite().fold({ }, { fail("the answers were not finished: $it") })
    ended.send(end)
}

private suspend fun <S> Arrival<S>.stream(): S =
    when (this) {
        is Arrival.Confirmed -> stream
        is Arrival.Early -> confirmed().getOrElse { fail("the handshake ended: $it") }
    }
