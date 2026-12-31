@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Dial
import com.ditchoom.leakkit.leaked
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.quiche.core.conn.Ledgers
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Watch
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.AttemptResult
import com.ditchoom.transport.ConnectPhase
import com.ditchoom.transport.ConnectRecorder
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.PhaseEnded
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A connect whose caller is cancelled after its attempt won and before the connection reaches it: the caller never gets the
 * connection, so the connect closes it. The connect's own log says that the attempt won, on the thread that runs the connect,
 * and the cancel is made there: no clock and no second thread decides the order.
 */
class CancelledAsTheConnectReturnsTests {
    @Test
    fun theConnectionThatWonIsClosed() =
        recordedBlocking {
            withCoreEchoServer(realClock) { server ->
                val ledgers = Ledgers()
                lateinit var caller: Job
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
                val log = ConnectRecorder(watch, LinkNames.next("quic"), server.port, tlsFollows = false)
                launch {
                    caller = currentCoroutineContext().job
                    val answer =
                        withContext(log + ledgers) {
                            connectOnTheCore(
                                Dial("127.0.0.1", server.port),
                                coreTestOptions,
                                TransportConfig.Default.leaked(),
                                ConnectDeadline.after(30.seconds, realClock.clocks),
                                leakedMemory(),
                                loops = realClock.loops,
                            )
                        }
                    // A caller that was given the connection closes it, as every caller must.
                    if (answer is QuicConnect.Connected) answer.value.abort(QuicAppErrorCode(0))
                }.join()
                assertEquals(1, wins, "the attempt won, and the caller was cancelled then")
                // Closing is the loop's work: it is over when the count is back to none. One that nobody closes never is.
                val left = withTimeoutOrNull(HANG_GUARD) { ledgers.conns.unreleased.first { it == 0 } }
                assertEquals(0, left ?: ledgers.conns.unreleased.value, "connections that nobody closed")
            }
        }

    private companion object {
        val HANG_GUARD = 5.seconds
    }
}
