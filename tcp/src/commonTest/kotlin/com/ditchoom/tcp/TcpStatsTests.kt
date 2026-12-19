@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.bytes
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.testkit.flight.guardLoops
import com.ditchoom.transport.Ended
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LinkStats
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.TextCodec
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/** A connection's pulled counters ([TcpConnection.stats]) on every platform with sockets: while it lives, after it ended, and unobserved. */
class TcpStatsTests {
    private fun tcp() = networkCapabilities().transports.contains(TransportKind.TCP)

    private suspend fun echoOnce(socket: TcpConnection) {
        val text = socket.read(TextCodec) { text: String -> text }.orReturn { return }
        socket.write(text, TextCodec).orReturn { return }
        socket.read(TextCodec) { _: String -> }.fold({ }, { _: Failure -> })
    }

    private suspend fun roundTrip(config: TransportConfig): Pair<LinkStats, TcpConnection> {
        val server = TcpListener.bindLoopback(0).orReturn { fail("not bound: $it") }
        val port = server.port.number
        var during: LinkStats = LinkStats.NotCounted
        var connection: TcpConnection? = null
        try {
            coroutineScope {
                val serving = launch { server.serve { echoOnce(this) } }
                connectTcp(Dial(LOOPBACK, port), config) {
                    connection = this
                    write("hello", TextCodec).orReturn { fail("not sent: $it") }
                    assertEquals("hello", read(TextCodec) { text: String -> text }.orReturn { fail("not read: $it") })
                    during = stats()
                }.orReturn { fail("not connected: $it") }
                serving.cancelAndJoin()
            }
        } finally {
            server.stopAccepting()
        }
        return during to connection!!
    }

    @Test
    fun anObservedConnection_countsWhatItMoved_andKeepsTheFinalCountsAfterItsEnd() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            val ended = Channel<Ended>(Channel.UNLIMITED)
            val observer = Observer { e: Observed -> if (e is Ended) ended.trySend(e) }
            // Guarded: the TCP loop that serves this round trip must never be parked by blocking work (a failure names the loop and the stack).
            val (during, connection) = guardLoops { roundTrip(TransportConfig.Default.leaked().observe(AllLayers.Info, observer)) }
            val counted = assertIs<LinkStats.Counted>(during)
            assertEquals(7.bytes, counted.bytesIn, "five characters and the codec's two-byte length")
            assertEquals(7.bytes, counted.bytesOut)
            assertEquals(1L, counted.reads)
            assertEquals(1L, counted.writes)
            val totals = withTimeout(10.seconds) { ended.receive() }.totals
            val after = assertIs<LinkStats.Counted>(connection.stats())
            assertEquals(totals.bytesIn, after.bytesIn, "the final counts are the Ended totals")
            assertEquals(totals.bytesOut, after.bytesOut)
        }

    @Test
    fun anUnobservedConnection_answersNotCounted_notZero() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            // Not leaked(): the leak kit's tracked config carries an observer, and this test is about a config with none.
            val (during, connection) = roundTrip(TransportConfig.Default)
            assertSame(LinkStats.NotCounted, during)
            assertSame(LinkStats.NotCounted, connection.stats())
        }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
    }
}
