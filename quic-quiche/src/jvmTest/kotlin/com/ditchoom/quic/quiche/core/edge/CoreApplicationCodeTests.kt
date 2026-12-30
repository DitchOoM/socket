package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.loop.LoopPort
import com.ditchoom.leakkit.leaked
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.forServer
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.candidatesDial
import com.ditchoom.quic.quiche.connectQuicOnCore
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.sched.LoopWork
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.serveQuicOnCore
import com.ditchoom.quic.readEach
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import com.ditchoom.trace.TraceSink
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * The core's loops never run the application's code.
 *
 * A loop is one thread serving many connections; code that blocks it stalls every one of them. So a server's connection
 * handler and stream handler, a client's stream block, every continuation after a read, a write or an open, and a trace
 * sink must run off the core's loop threads. Every point where application code runs records its thread; any that is a
 * loop thread fails the test. The control proves the probe can see a loop thread at all: work handed to a loop runs on it.
 */
class CoreApplicationCodeTests {
    private class Probe {
        val onLoop = ConcurrentLinkedQueue<String>()
        val checked = AtomicInteger()
        val traced = AtomicInteger()

        fun note(where: String) {
            checked.incrementAndGet()
            val thread = Thread.currentThread().name
            if (isLoopThread(thread)) onLoop.add("$where ran on $thread")
        }
    }

    private fun tracing(probe: Probe) =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("app-code")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withTrace(
                Tracing.Captured(
                    QuicTraceCapture.sharing(
                        TraceSink {
                            probe.traced.incrementAndGet()
                            probe.note("trace sink")
                        },
                    ),
                ),
            )

    @Test
    fun handlersBlocksAndContinuationsRunOffTheLoopThreads() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreApplicationCodeTests::class) {
                val probe = Probe()
                val options = tracing(probe)
                val served =
                    serveQuicOnCore(
                        BindTo.at(IpAddress(LOOPBACK), LocalPort.Ephemeral),
                        platformTlsConfig(),
                        options.forServer(),
                        memory = leakedMemory(),
                    ) { listener ->
                        val serving =
                            launch {
                                listener.serve {
                                    val connection = this
                                    probe.note("server connection handler")
                                    connection.acceptEachStream {
                                        probe.note("server stream handler")
                                        echo(probe, this)
                                        probe.note("server after the echo")
                                    }
                                }
                            }
                        val peer =
                            candidatesDial(
                                listOf(SocketAddress(IpAddress(LOOPBACK), Port(listener.port.number))),
                                "localhost",
                            )
                        val connected = connectQuicOnCore(peer, options, TransportConfig.Default.leaked(), WAIT)
                        probe.note("after the connect")
                        val client = assertIs<QuicConnect.Connected<QuicConnection>>(connected).value
                        val echoed = CompletableDeferred<Int>()
                        client
                            .openStream {
                                probe.note("client stream block")
                                assertIs<StreamWrite.Written>(
                                    send.seam.writeAndFree(bytes(ByteArray(PAYLOAD) { it.toByte() }), SendEnd.Finish),
                                )
                                probe.note("client after the write")
                                var got = 0
                                receive.seam.readEach {
                                    probe.note("client read scope")
                                    got += it.remaining()
                                }
                                probe.note("client after the read")
                                echoed.complete(got)
                            }.getOrElse { fail("no stream was opened: $it") }
                        probe.note("after the open")
                        assertTrue(withTimeout(WAIT) { echoed.await() } == PAYLOAD, "the echo came back whole")
                        client.close(Shutdown.Immediate)
                        serving.cancel()
                    }
                assertIs<QuicServe.Serving<Unit>>(served)

                assertTrue(
                    OnSetupLane.run { sharedSets() }.any { it.countsOfStarted().isNotEmpty() },
                    "no core loop was running, so nothing here was checked against one",
                )
                assertTrue(probe.checked.get() > MIN_POINTS, "the probe recorded only ${probe.checked.get()} points")
                assertTrue(probe.traced.get() > 0, "no trace event reached a sink, so the sinks were not checked")
                if (probe.onLoop.isNotEmpty()) {
                    fail("application code ran on a core loop thread:\n" + probe.onLoop.distinct().joinToString("\n"))
                }
            }
        }

    /** The probe's sensitivity: work handed to a loop runs on a thread the probe names a loop thread. */
    @Test
    fun theControlWorkHandedToALoopRunsOnAThreadTheProbeSees() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreApplicationCodeTests::class) {
                val probe = Probe()
                withCoreEchoServer(realClock) { server ->
                    val client = connectCore(realClock, server.port, loops = realClock.loops)
                    val ran = CompletableDeferred<Unit>()
                    client.loop.port.submit(
                        object : LoopWork() {
                            override fun run(port: LoopPort<LoopWork, ConnEnd>) {
                                probe.note("work on the client's loop")
                                ran.complete(Unit)
                            }

                            override fun gone(end: ConnEnd) {
                                ran.complete(Unit)
                            }
                        },
                    )
                    withTimeout(WAIT) { ran.await() }
                    client.connection.closeNow(com.ditchoom.quic.QuicError.NoError)
                }
                assertTrue(
                    probe.onLoop.isNotEmpty(),
                    "work run by a loop was never seen on a loop thread, so the probe cannot see one: the main test proves nothing",
                )
            }
        }

    private suspend fun echo(
        probe: Probe,
        incoming: QuicIncomingStream,
    ) {
        when (incoming) {
            is QuicStream ->
                incoming.receive.seam.readEach {
                    probe.note("server read scope")
                    incoming.send.seam.write(it)
                    probe.note("server after the write")
                }
            is QuicReceiveStream -> incoming.seam.readEach { probe.note("server read scope") }
        }
    }

    private fun bytes(content: ByteArray): ReadBuffer =
        BufferPool.io.allocate(content.size.bytes).apply {
            writeBytes(content)
            resetForRead()
        }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val PAYLOAD = 5_000
        const val MIN_POINTS = 8
        val WAIT = 10.seconds

        /** A core loop thread: the server's, or one of a client set; their handler threads carry the prefix too, and are not loops. */
        fun isLoopThread(name: String): Boolean = name == "quic-core-server" || Regex("${LoopSet.THREAD_PREFIX}-\\d+").matches(name)
    }
}
