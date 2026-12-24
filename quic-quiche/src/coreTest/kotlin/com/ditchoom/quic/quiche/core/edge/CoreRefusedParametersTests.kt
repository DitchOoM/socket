package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConfig
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.awaitCancellation
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A server whose transport parameters the client's quiche refuses (RFC 9000 §7.4), over real loopback sockets: quiche
 * reads the handshake as complete and closes over it in one datagram, and the connect fails rather than hand over a
 * connection that is already closing.
 */
class CoreRefusedParametersTests {
    @Test
    fun aConnectWhoseServersParametersAreRefusedFailsWithThatError() =
        recordedBlocking {
            withCoreServer(realClock, api = TooManyStreams(platformQuicheApi()), onConnection = { awaitCancellation() }) { server ->
                val refused = assertFailsWith<QuicCloseException> { connectCore(realClock, server.port, loops = realClock.loops) }
                val end = assertIs<QuicConnectionEnd.ByASide.ByLocal>(refused.end, "the client's own refusal")
                assertIs<QuicError.TransportParameterError>(end.error)
            }
        }

    /** A libquiche whose configs advertise one stream more than RFC 9000 §18.2 allows. */
    private class TooManyStreams(
        private val inner: QuicheApi,
    ) : QuicheApi by inner {
        override fun configSetInitialMaxStreamsBidi(
            config: QuicheConfig,
            v: Long,
        ) = inner.configSetInitialMaxStreamsBidi(config, (1L shl 60) + 1)
    }
}
