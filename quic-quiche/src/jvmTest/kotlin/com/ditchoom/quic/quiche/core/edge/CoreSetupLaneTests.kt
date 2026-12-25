package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Host
import com.ditchoom.io.Deadline
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.RouteSource
import com.ditchoom.quic.quiche.UdpSocketChannelFactory
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.LinkedTransferQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * Where a connect's setup runs: off the caller's thread, and one connect at a time on a shared setup lane, so a herd of
 * connects occupies one dispatcher worker and not one each.
 */
class CoreSetupLaneTests {
    private val loops = LoopSet(2, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun concurrentConnectsRunTheirSetupOneAtATime() =
        recordedBlocking {
            withCoreEchoServer(realClock) { server ->
                val inSetup = AtomicInteger()
                val most = AtomicInteger()
                val clients =
                    List(CONNECTS) {
                        async(Dispatchers.Default) {
                            connectWith(server.port) { route ->
                                most.accumulateAndGet(inSetup.incrementAndGet(), ::maxOf)
                                // Long enough that setups which may overlap do.
                                Thread.sleep(SETUP_MILLIS)
                                inSetup.decrementAndGet()
                                route.routeSourceAddress()
                            }
                        }
                    }.awaitAll()
                clients.forEach { it.connection.close(QuicError.NoError) }
                assertEquals(1, most.get(), "connect setups that ran at once, of $CONNECTS concurrent connects")
            }
        }

    @Test
    fun aCallerOnAMainDispatcherIsNeverBlockedByTheSetupOfItsConnects() =
        recordedBlocking {
            withCoreEchoServer(realClock) { server ->
                val mainThreads = ConcurrentLinkedQueue<Thread>()
                // A queue without a lock: a loop that resumes a caller here never waits for the thread that takes from it.
                val main =
                    ThreadPoolExecutor(
                        1,
                        1,
                        0L,
                        TimeUnit.MILLISECONDS,
                        LinkedTransferQueue(),
                    ) { Thread(it, "core-main").also(mainThreads::add) }
                val onMain = ConcurrentLinkedQueue<String>()
                try {
                    val clients =
                        withContext(main.asCoroutineDispatcher()) {
                            List(MAIN_CONNECTS) {
                                async {
                                    connectWith(server.port) { route ->
                                        if (Thread.currentThread() in mainThreads) onMain.add("route probe")
                                        // The main thread must be free to run other work while a setup blocks.
                                        val ran = CompletableFuture<Unit>()
                                        main.execute { ran.complete(Unit) }
                                        ran.get(MAIN_FREE_SECONDS, TimeUnit.SECONDS)
                                        route.routeSourceAddress()
                                    }
                                }
                            }.awaitAll()
                        }
                    clients.forEach { it.connection.close(QuicError.NoError) }
                } finally {
                    main.shutdownNow()
                }
                assertEquals(emptyList(), onMain.toList(), "setup that ran on the main thread")
            }
        }

    private suspend fun connectWith(
        port: Int,
        routeSource: suspend (UdpSocketChannelFactory) -> RouteSource,
    ): CoreClient =
        coreConnect(
            mismatch = MismatchResponse.Fail,
            host = Host("127.0.0.1"),
            port = port,
            identity = Host("localhost"),
            options = coreTestOptions,
            factory = leakedMemory(),
            api = platformQuicheApi(),
            deadline = ConnectDeadline.after(10.seconds, realClock.clocks),
            readPolicy = Deadline.Within(10.seconds),
            writePolicy = Deadline.Within(10.seconds),
            loops = loops,
            flight = TEST_FLIGHT,
            routeSource = routeSource,
        )

    private companion object {
        const val CONNECTS = 16
        const val MAIN_CONNECTS = 4
        const val SETUP_MILLIS = 20L
        const val MAIN_FREE_SECONDS = 5L
    }
}
