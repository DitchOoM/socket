@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.leakkit.leaked
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Watch
import com.ditchoom.transport.AttemptResult
import com.ditchoom.transport.ConnectPacing
import com.ditchoom.transport.ConnectPhase
import com.ditchoom.transport.ConnectRecorder
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.NameResolution
import com.ditchoom.transport.PhaseEnded
import com.ditchoom.transport.Resolution
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.readBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/** A connection ended while its dial goes on: the dial fails, and no socket of it stays open. */
class ClosedWhileDialingTests {
    @Test
    fun aCloseWhileTheNameIsLookedUp() = endedWhileDialing { it.close() }

    @Test
    fun aResetWhileTheNameIsLookedUp() = endedWhileDialing { it.abort() }

    @Test
    fun aCloseEndsTheWaitOfADial() = dialWaitEndedBy { it.close() }

    @Test
    fun aResetEndsTheWaitOfADial() = dialWaitEndedBy { it.abort() }

    /** The name is never answered: only the end of the connection can end the dial's wait. */
    private fun dialWaitEndedBy(end: suspend (TcpConnection) -> Unit) =
        runTestNoTimeSkipping(timeout = 20.seconds) {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val asked = CompletableDeferred<Unit>()
            val never =
                NameResolution.Via {
                    asked.complete(Unit)
                    awaitCancellation()
                }
            val client =
                TcpConnection.allocate(
                    TransportConfig.Default
                        .leaked()
                        .withConnectTimeout(1.hours)
                        .withNameResolution(never),
                )
            val dial = async(Dispatchers.Default) { runCatching { client.open(Dial("ended.test", 1)) } }
            asked.await()
            end(client)
            assertIs<TransportException>(dial.await().exceptionOrNull())
            assertFalse(client.isOpen)
        }

    /**
     * The opener's caller is cancelled when the attempt has won and the dial has not returned: nobody gets the socket, so the open closes it. The
     * connect's own log says that the attempt won, in the coroutine that dials, and the cancel is made there: with no wait between that and the
     * dial's end, no clock and no second thread decides the order.
     */
    @Test
    fun aCallerCancelledAsItsDialIsWonLeavesNoSocketOpen() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val server = PlatformTcpListener.allocate()
            val flow = server.bindLoopback()
            val accepted = Channel<TcpConnection>(Channel.UNLIMITED)
            val collection = CoroutineScope(Dispatchers.Default).launch { flow.collect { accepted.send(it) } }
            // One attempt at a time, each in the dialing coroutine; a resolver of our own, so that Apple's dial races here too.
            val config =
                TransportConfig.Default
                    .leaked()
                    .withConnectPacing(ConnectPacing.Sequential)
                    .withNameResolution(NameResolution.Via { Resolution.Resolved(listOf(IpAddress("127.0.0.1"))) })
            val client = TcpConnection.allocate(config)
            var peer: TcpConnection? = null
            try {
                val caller = Job()
                var wins = 0
                val cancelsAtTheWin =
                    Observer { told ->
                        val phase = (told as? PhaseEnded)?.phase
                        if (phase is ConnectPhase.Attempt && phase.result is AttemptResult.Won) {
                            wins++
                            caller.cancel()
                        }
                    }
                val watch = Watch.of(cancelsAtTheWin, DrainStart { it.drain() }) as Watch.On
                val log = ConnectRecorder(watch, LinkNames.next("tcp"), server.port().number, tlsFollows = false)
                val ended = CompletableDeferred<Throwable?>()
                CoroutineScope(Dispatchers.Default + caller).launch {
                    ended.complete(runCatching { withContext(log) { client.open(Dial("won.test", server.port())) } }.exceptionOrNull())
                }
                assertIs<CancellationException>(ended.await())
                assertEquals(1, wins, "the attempt won, and the caller was cancelled then")
                peer = accepted.receive()
                assertDialClosedItsSocket(peer)
            } finally {
                collection.cancel()
                client.abort()
                peer?.abort()
                server.close()
            }
        }

    /** [peer], the other end of a dial that failed, is told an end or a reset. A read that only ran out of time would mean a socket nobody can close. */
    private suspend fun assertDialClosedItsSocket(peer: TcpConnection) {
        val told = assertFailsWith<TransportException> { peer.readBuffer(10.seconds) }
        assertIs<TransportFailure.Closed>(told.failure, "the dial's socket is open")
    }

    private fun endedWhileDialing(end: suspend (TcpConnection) -> Unit) =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val server = PlatformTcpListener.allocate()
            val opened = ArrayList<TcpConnection>()
            val flow = server.bindLoopback()
            val accepted = Channel<TcpConnection>(Channel.UNLIMITED)
            val collection = CoroutineScope(Dispatchers.Default).launch { flow.collect { accepted.send(it) } }
            try {
                val config = TransportConfig.Default.leaked().withConnectTimeout(10.seconds)
                lateinit var client: TcpClientConnection
                client =
                    TcpConnection.allocate(
                        config.withNameResolution(
                            NameResolution.Via {
                                end(client)
                                Resolution.Resolved(listOf(IpAddress("127.0.0.1")))
                            },
                        ),
                    )
                opened += client
                assertFailsWith<TransportException> { client.open(Dial("ended.test", server.port())) }
                assertFalse(client.isOpen)
                // The listener hands connections over in order: whatever the ended dial left comes before this one.
                val marker = TcpConnection.allocate(config)
                opened += marker
                marker.open(Dial("127.0.0.1", server.port()))
                while (true) {
                    val peer = accepted.receive()
                    opened += peer
                    if (peer.remotePort().number() == marker.localPort().number()) break
                    assertDialClosedItsSocket(peer)
                }
            } finally {
                // A test that failed leaves nothing open either: on Node an open socket keeps the process, and its gate, for good.
                collection.cancel()
                while (true) opened += accepted.tryReceive().getOrNull() ?: break
                for (connection in opened) connection.abort()
                server.close()
            }
        }
}
