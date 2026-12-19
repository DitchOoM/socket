@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.WhenFull
import com.ditchoom.transport.Ended
import com.ditchoom.transport.PlatformTcpListener
import com.ditchoom.transport.Tcp
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.UnsentLimitMoved
import com.ditchoom.transport.UnsentLimitUnavailable
import com.ditchoom.transport.UnsentWait
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/** What an observer is told of the unsent limit on a real loopback connection whose peer stopped reading. */
class UnsentLimitObservedTest {
    private suspend fun stalledConnection(config: TransportConfig) {
        val server = PlatformTcpListener.allocate()
        val accepted = CompletableDeferred<TcpConnection>()
        val flow = server.bindLoopback()
        val scope = kotlinx.coroutines.CoroutineScope(Dispatchers.Default)
        val serving = scope.launch { flow.collect { accepted.complete(it) } }
        val client = TcpConnection.connect(Dial("localhost", server.port()), config).orReturn { fail("not connected: $it") }
        val peer = withTimeout(10.seconds) { accepted.await() }
        val writing =
            scope.launch {
                val data = "x".repeat(256 * 1024).toReadBuffer()
                try {
                    repeat(1000) {
                        client.writeAvailable(data, 30.seconds)
                        data.resetForRead()
                    }
                } catch (_: Throwable) {
                    // closed under it: the end of the test
                }
            }
        delay(1500)
        client.close()
        writing.cancel()
        peer.close()
        serving.cancel()
        server.close()
    }

    @Test
    fun aWriteWaitingOnTheLimitIsToldAtDebug_andTheEndCarriesThePeakUnsent() =
        runTestNoTimeSkipping {
            if (!networkCapabilities().transports.contains(TransportKind.TCP)) return@runTestNoTimeSkipping
            val recorder = Recorder(1.MiB, WhenFull.DropOldest)
            stalledConnection(TransportConfig.Default.observe(Tcp.Debug, recorder))
            val facts = recorder.recording().of(Tcp).map { it.fact }
            val waits = facts.filterIsInstance<UnsentWait>()
            val ended = facts.filterIsInstance<Ended>().firstOrNull()
            val unavailable = facts.filterIsInstance<UnsentLimitUnavailable>()
            if (unavailable.isNotEmpty()) {
                // A host with no limit (no natives for it) says so once, and is told nothing of waits.
                assertEquals(1, unavailable.size, "told once: $facts")
                assertTrue(waits.isEmpty(), "$facts")
                return@runTestNoTimeSkipping
            }
            assertTrue(waits.isNotEmpty(), "a stalled peer parks the write on the limit: $facts")
            assertTrue(waits.all { it.limit.inWholeBytes in 64 * 1024..4 * 1024 * 1024 }, "$waits")
            assertTrue(ended != null && ended.totals.peakUnsent.inWholeBytes > 0, "the peak unsent is in the end: $ended")
            assertTrue(facts.filterIsInstance<UnsentLimitMoved>().all { it.limit.inWholeBytes in 64 * 1024..4 * 1024 * 1024 }, "$facts")
        }

    @Test
    fun anInfoObserverIsToldNoWaitAndNoMove() =
        runTestNoTimeSkipping {
            if (!networkCapabilities().transports.contains(TransportKind.TCP)) return@runTestNoTimeSkipping
            val recorder = Recorder(1.MiB, WhenFull.DropOldest)
            stalledConnection(TransportConfig.Default.observe(Tcp.Info, recorder))
            val facts = recorder.recording().of(Tcp).map { it.fact }
            assertTrue(facts.none { it is UnsentWait || it is UnsentLimitMoved }, "$facts")
        }
}
