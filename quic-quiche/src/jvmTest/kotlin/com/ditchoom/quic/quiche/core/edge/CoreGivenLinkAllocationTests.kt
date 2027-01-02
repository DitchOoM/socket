@file:OptIn(ExperimentalDatagramApi::class, EngineApi::class, InternalSocketApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.Deadline
import com.ditchoom.io.testkit.datagram.MemoryDatagramLink
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.DatagramEchoes
import com.ditchoom.quic.quiche.core.testing.PerfGates
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.cleanWindow
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.testing.withDescriptorsAbove127
import com.ditchoom.quic.quiche.toPeerKey
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.sansio.EngineApi
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.Cost)

/**
 * What a core client on a link the caller gave allocates per 64-byte datagram echo against a core server on the other end of the link, on its
 * loop thread, as [CoreLentChannelAllocationTests] measures the same echo over a lent channel: held to the same gate as the owned socket's. There is
 * no pump here: the loop calls the link itself, so nothing is allocated, and no thread runs, beside the loop. The caller's link
 * (an in-memory queue) is the only thing in the path that the channel's socket was before.
 */
class CoreGivenLinkAllocationTests {
    private val clientAt = SocketAddress(IpAddress("192.0.2.1"), Port(4433))
    private val serverAt = SocketAddress(IpAddress("192.0.2.2"), Port(4433))

    @Test
    fun aDatagramEchoOverAGivenLinkAllocatesNoMoreOnTheLoopThanOnAnOwnedSocket() =
        recordedBlocking {
            withDescriptorsAbove127 {
                skipOnMissingNativeLib(CoreGivenLinkAllocationTests::class) {
                    val on = coreTestOptions.withDatagrams(DatagramSupport.Enabled()).withSessionStore(QuicSessionStore.NotKept)
                    val (clientEnd, serverEnd) =
                        MemoryDatagramLink.pair(
                            room = 256,
                            maxPayload = 1350,
                            hearsFromSecond = serverAt.toPeerKey(),
                            hearsFromFirst = clientAt.toPeerKey(),
                        )
                    val serverLink = (GivenLinks.Process.claim(serverEnd, serverAt.toPeerKey()) as GivenClaim.Taken).link
                    val clientLink = (GivenLinks.Process.claim(clientEnd, clientAt.toPeerKey()) as GivenClaim.Taken).link
                    val server =
                        coreServeGiven(
                            serverLink,
                            platformTlsConfig(),
                            on.forServer(),
                            BufferPool.io,
                            platformQuicheApi(),
                            Deadline.Within(10.seconds),
                            Deadline.Within(10.seconds),
                            ServerConfig(clocks = realClock.clocks),
                            realClock,
                            testNetStack,
                        )
                    val loops = LoopSet(1, clock = realClock, stack = testNetStack)
                    try {
                        coroutineScope {
                            val serving =
                                launch(Dispatchers.IO) {
                                    server.eachConnection { connection -> launch { echoDatagrams(connection.datagramChannel()) } }
                                }
                            val client =
                                coreConnect(
                                    mismatch = MismatchResponse.Fail,
                                    host = Host.Literal(serverAt.ip),
                                    port = serverAt.port.number,
                                    identity = Host("localhost"),
                                    options = on,
                                    factory = BufferPool.io,
                                    api = platformQuicheApi(),
                                    deadline = ConnectDeadline.after(10.seconds, realClock.clocks),
                                    readPolicy = Deadline.Within(10.seconds),
                                    writePolicy = Deadline.Within(10.seconds),
                                    loops = loops,
                                    ride = ClientRide.Given(clientLink),
                                )
                            gate(client)
                            client.connection.close(QuicError.NoError)
                            serving.cancel()
                        }
                    } finally {
                        loops.close()
                        server.close()
                    }
                }
            }
        }

    private fun gate(client: CoreClient) {
        val dispatcher = ArrayQueueDispatcher(CALLER_THREAD)
        val done = CompletableFuture<kotlin.Result<Double>>()
        suspend { measure(client, client.connection.datagramChannel()) }
            .startCoroutine(Continuation(dispatcher + Job()) { done.complete(it) })
        val loop = done.get(TIMEOUT_SECONDS, TimeUnit.SECONDS).getOrThrow()
        dispatcher.close()
        println("[core given-link allocation] loop %.1f B/echo, no thread beside the loop".format(loop))
        val loopGate =
            when (testNetStack) {
                is com.ditchoom.quic.quiche.core.ready.NetStack.Native -> LOOP_GATE
                is com.ditchoom.quic.quiche.core.ready.NetStack.Jdk -> JDK_LOOP_GATE
            }
        PerfGates.record(
            CoreGivenLinkAllocationTests::class.java,
            "given-link-datagram-echo",
            "loop-bytes",
            loop,
            loopGate.toDouble(),
            "B-per-echo",
        )
        assertTrue(loop <= loopGate, "loop thread over a given link: %.1f B/datagram echo (gate %d)".format(loop, loopGate))
    }

    private suspend fun measure(
        client: CoreClient,
        channel: CoreDatagramChannel,
    ): Double {
        DatagramEchoes(channel, PAYLOAD).use { echoes ->
            repeat(WARM_UP) { echoes.echo() }
            val loopId = threadId(client.loop.name)
            val measured =
                cleanWindow(listOf(echoes)) {
                    val rounds = AllocationWindows.roundsOn(longArrayOf(loopId), ROUNDS) { repeat(MEASURED / ROUNDS) { echoes.echo() } }
                    rounds.smallest(0).toDouble() / (MEASURED / ROUNDS)
                }
            println("[core given-link allocation] $echoes; ${measured.discarded} measured windows discarded")
            return measured.value
        }
    }

    private suspend fun echoDatagrams(channel: CoreDatagramChannel) {
        while (true) {
            when (val result = channel.receiveCopied()) {
                is CopiedReceive.Received -> {
                    val payload = result.datagram.payload
                    channel.send(payload)
                    payload.freeIfNeeded()
                }
                is CopiedReceive.Closed -> return
            }
        }
    }

    private fun threadId(name: String): Long =
        Thread
            .getAllStackTraces()
            .keys
            .first { it.name == name }
            .id

    private companion object {
        const val CALLER_THREAD = "core-given-alloc-caller"

        /** The owned-socket echo's gates ([CoreDatagramAllocationTests]): a given link adds nothing on the loop. */
        const val LOOP_GATE = 8
        const val JDK_LOOP_GATE = 130
        const val PAYLOAD = 64
        const val WARM_UP = 5_000
        const val MEASURED = 20_000
        const val ROUNDS = 4
        const val TIMEOUT_SECONDS = 120L
    }
}
