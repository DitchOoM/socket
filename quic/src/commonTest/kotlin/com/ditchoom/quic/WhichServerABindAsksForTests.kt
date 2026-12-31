package com.ditchoom.quic

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.quic.trust.PeerCertificateSupport
import com.ditchoom.testkit.fixtures.emptyIdentity
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration

/** The form of a bind says whether 0-RTT is accepted: it picks the engine's call and the rule in the options, whatever the options said before. */
class WhichServerABindAsksForTests {
    private val asked = ArrayList<String>()

    private val engine =
        object : QuicEngine {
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
            ): QuicServe<QuicListener<QuicConnection>> = refusedAs("serve ${options.earlyData}")

            override suspend fun serveEarly(
                at: BindTo,
                tls: QuicTlsConfig,
                options: QuicServerOptions,
                transport: TransportConfig,
            ): QuicServe<QuicListener<EarlyQuicConnection>> = refusedAs("serveEarly ${options.earlyData}")

            private fun refusedAs(call: String): QuicServe.NotServing {
                asked += call
                return QuicServe.Refused(QuicRefusal.Platform.NoQuic)
            }
        }

    private val tls = QuicTlsConfig.of(emptyIdentity())
    private val alpn = Alpn("t")

    @Test
    fun aBindWithoutTheArgumentRefusesEarlyDataWhateverItsOptionsSaid() =
        recordedTest {
            val said = QuicServerOptions.Default.withEarlyDataRule(EarlyDataRule.Accepted)
            connectionScope { bindQuic(engine, BindTo.Ephemeral, alpn, tls, said).fold({ }, { }) }
            connectionScope { bindQuic(engine, BindTo.Ephemeral, alpn, tls, said) { }.fold({ }, { }) }
            bindQuic(engine, BindTo.Ephemeral, alpn, tls, said) { }.fold({ }, { })
            assertEquals(List(3) { "serve Refused" }, asked)
        }

    @Test
    fun aBindWithTheArgumentAcceptsIt() =
        recordedTest {
            connectionScope { bindQuic(engine, BindTo.Ephemeral, alpn, tls, EarlyData.Accepted).fold({ }, { }) }
            connectionScope { bindQuic(engine, BindTo.Ephemeral, alpn, tls, EarlyData.Accepted) { }.fold({ }, { }) }
            bindQuic(engine, BindTo.Ephemeral, alpn, tls, EarlyData.Accepted) { }.fold({ }, { })
            assertEquals(List(3) { "serveEarly Accepted" }, asked)
        }

    /** The one value there is: a second one would be a case every reader of this must answer. */
    @Test
    fun acceptedIsTheOnlyValue() {
        fun rule(early: EarlyData): EarlyDataRule =
            when (early) {
                EarlyData.Accepted -> EarlyData.Accepted.rule
            }
        assertEquals(EarlyDataRule.Accepted, rule(EarlyData.Accepted))
    }
}
