@file:OptIn(InternalQuicApi::class)

package com.ditchoom.quic

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.quic.trust.PeerCertificateSupport
import com.ditchoom.testkit.fixtures.emptyIdentity
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import kotlin.test.Test
import kotlin.test.assertSame
import kotlin.time.Duration

/** A bind hands its engine the config it was given, whose buffer factory is the listener's memory (ALL transport memory is injected). */
class BindUsesTheConfigsMemoryTests {
    private class RecordingEngine : QuicEngine {
        var served: TransportConfig? = null

        override val peerCertificates: PeerCertificateSupport get() = PeerCertificateSupport.Unavailable
        override val migration: MigrationSupport get() = MigrationSupport.Unavailable

        override suspend fun connect(
            to: Dial,
            options: QuicClientOptions,
            transport: TransportConfig,
            timeout: Duration,
        ): QuicConnect<QuicConnection> = error("not dialled")

        override suspend fun serve(
            at: BindTo,
            tls: QuicTlsConfig,
            options: QuicServerOptions,
            transport: TransportConfig,
        ): QuicServe<QuicListener<QuicConnection>> {
            served = transport
            return QuicServe.Refused(QuicRefusal.Platform.NoQuic)
        }

        override suspend fun serveEarly(
            at: BindTo,
            tls: QuicTlsConfig,
            options: QuicServerOptions,
            transport: TransportConfig,
        ): QuicServe<QuicListener<EarlyQuicConnection>> {
            served = transport
            return QuicServe.Refused(QuicRefusal.Platform.NoQuic)
        }
    }

    private val mine = TransportConfig.Default.withBufferFactory(BufferFactory.managed())

    @Test
    fun theBindOfAnOwnerGivesItsEngineTheOwnersConfig() =
        recordedTest {
            val engine = RecordingEngine()
            connectionScope(mine) { bindQuic(engine, BindTo.Ephemeral, Alpn("t"), QuicTlsConfig.of(emptyIdentity())) }
            assertSame(mine.bufferFactory, engine.served?.bufferFactory)
        }

    @Test
    fun theBindWithAConfigOfItsOwnGivesItsEngineThatConfig() =
        recordedTest {
            val engine = RecordingEngine()
            connectionScope { bindQuic(engine, BindTo.Ephemeral, Alpn("t"), QuicTlsConfig.of(emptyIdentity()), config = mine) }
            assertSame(mine.bufferFactory, engine.served?.bufferFactory)
        }

    @Test
    fun theBindThatAcceptsEarlyDataGivesItsEngineTheOwnersConfig() =
        recordedTest {
            val engine = RecordingEngine()
            connectionScope(mine) { bindQuic(engine, BindTo.Ephemeral, Alpn("t"), QuicTlsConfig.of(emptyIdentity()), EarlyData.Accepted) }
            assertSame(mine.bufferFactory, engine.served?.bufferFactory)
        }
}
