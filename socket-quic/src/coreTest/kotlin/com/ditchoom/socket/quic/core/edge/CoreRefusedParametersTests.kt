package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.QuicCloseException
import com.ditchoom.socket.quic.QuicConnectionEnd
import com.ditchoom.socket.quic.QuicError
import com.ditchoom.socket.quic.QuicheApi
import com.ditchoom.socket.quic.QuicheConfig
import com.ditchoom.socket.quic.core.testing.platformQuicheApi
import com.ditchoom.socket.testkit.flight.recordedBlocking
import kotlinx.coroutines.awaitCancellation
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/**
 * A server whose transport parameters the client's quiche refuses (RFC 9000 §7.4), over real loopback sockets: quiche
 * reads the handshake as complete and closes over it in one datagram, and the connect fails rather than hand over a
 * connection that is already closing.
 */
class CoreRefusedParametersTests {
    @Test
    fun aConnectWhoseServersParametersAreRefusedFailsWithThatError() =
        recordedBlocking {
            withCoreServer(api = TooManyStreams(platformQuicheApi()), onConnection = { awaitCancellation() }) { server ->
                val refused = assertFailsWith<QuicCloseException> { connectCore(server.port) }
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
