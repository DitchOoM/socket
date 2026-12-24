package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheSendInfo
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A server connection the core ends for a failure of its own tells its client, over a real loopback socket, on every
 * platform: the client's connect fails with the server's close, INTERNAL_ERROR, not with its own handshake bound.
 */
class CoreLocalFailureTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aServerWhoseFirstDatagramFailsThePacingClockJudgementTellsTheClient() =
        recordedBlocking {
            withCoreServer(realClock, api = OtherClock(platformQuicheApi()), onConnection = { awaitCancellation() }) { server ->
                // The server's handshake flight leaves before its close, so the connect may complete just before the end.
                val reason =
                    try {
                        val connection = connectCore(realClock, server.port, loops = loops).connection
                        val closed = withTimeout(STATE_WITHIN) { connection.state.first { it is ConnectionPhase.Closed } }
                        assertIs<ConnectionPhase.Closed>(closed).end
                    } catch (failed: QuicCloseException) {
                        failed.end
                    }
                // Had the close not reached it, the client would end at its own handshake bound, not by its peer.
                val byPeer =
                    assertIs<QuicConnectionEnd.ByASide.ByPeerTransport>(reason, "the client read the server's close, not its own bound")
                assertEquals(INTERNAL_ERROR, byPeer.error.code)
            }
        }

    /** A libquiche whose send times are on a clock an hour from the loop's: the first datagram fails the judgement. */
    private class OtherClock(
        private val inner: QuicheApi,
    ) : QuicheApi by inner {
        override fun sendInfoAtNanos(info: QuicheSendInfo): Long = inner.sendInfoAtNanos(info) + HOUR
    }

    private companion object {
        const val INTERNAL_ERROR = 0x1L
        const val HOUR = 3_600_000_000_000L

        /** Past the client's handshake bound and idle timeout: a missed close shows as its own end, not as this timeout. */
        val STATE_WITHIN = 30.seconds
    }
}
