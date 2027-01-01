@file:OptIn(InternalQuicApi::class, com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.http.h3.server

import com.ditchoom.address.BindTo
import com.ditchoom.buffer.KiB
import com.ditchoom.http.server.EarlyRequests
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.http.server.ServerLimits
import com.ditchoom.quic.EarlyQuicConnection
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicEngine
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.pathOf
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/** What every form of `bindHttp3` asks its engine for: the stream window is the unread body of the server's limits. */
class BindHttp3WindowsTest {
    private class Asked(
        val windows: MutableList<Long> = mutableListOf(),
    ) : QuicEngine by Quiche {
        private fun note(options: QuicServerOptions): QuicServe.Refused {
            windows += options.flowControl.initialMaxStreamDataBidiRemote.inWholeBytes
            return QuicServe.Refused(QuicRefusal.Option.NoApplicationProtocol)
        }

        override suspend fun serve(
            at: BindTo,
            tls: QuicTlsConfig,
            options: QuicServerOptions,
            transport: TransportConfig,
        ): QuicServe<QuicListener<QuicConnection>> = note(options)

        override suspend fun serveEarly(
            at: BindTo,
            tls: QuicTlsConfig,
            options: QuicServerOptions,
            transport: TransportConfig,
        ): QuicServe<QuicListener<EarlyQuicConnection>> = note(options)
    }

    private val tls = QuicTlsConfig.of(pemIdentity(certificate("cert.crt"), certificate("cert.key")))

    private fun certificate(name: String) =
        pathOf(
            File(
                this::class.java.classLoader
                    .getResource("certs/$name")!!
                    .toURI(),
            ).absolutePath,
        )

    @Test
    fun everyFormGivesAStreamTheUnreadBodyAsItsWindow() =
        recordedBlocking {
            val shared = HttpServerOptions.Default.withLimits(ServerLimits.Default.withUnreadBody(64.KiB))
            val composed = shared.withHttp3(H3ServerSettings.Default.withQpackCapacity(4.KiB))
            val at = BindTo.Ephemeral
            val engine = Asked()
            connectionScope {
                bindHttp3(engine, at, tls, shared).let { }
                bindHttp3(engine, at, tls, composed).let { }
                bindHttp3(engine, at, tls, shared) { }.let { }
                bindHttp3(engine, at, tls, composed) { }.let { }
                bindHttp3(engine, at, tls, EarlyRequests.SafeMethods, shared).let { }
                bindHttp3(engine, at, tls, EarlyRequests.SafeMethods, composed).let { }
                bindHttp3(engine, at, tls, EarlyRequests.SafeMethods, shared) { }.let { }
                bindHttp3(engine, at, tls, EarlyRequests.SafeMethods, composed) { }.let { }
            }.let { }
            bindHttp3(engine, at, tls, shared) { }.let { }
            bindHttp3(engine, at, tls, composed) { }.let { }
            bindHttp3(engine, at, tls, EarlyRequests.SafeMethods, shared) { }.let { }
            bindHttp3(engine, at, tls, EarlyRequests.SafeMethods, composed) { }.let { }
            assertEquals(List(12) { 64.KiB.inWholeBytes }, engine.windows)
        }
}
