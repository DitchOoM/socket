package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.quic.HandshakePolicy
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.LinkClass
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicCloseLinger
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.QuicheConfig
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.conn.HandshakeBound
import com.ditchoom.quic.quiche.core.conn.HandshakeRule
import com.ditchoom.quic.quiche.core.conn.PtoRule
import com.ditchoom.quic.quiche.core.life.CloseChoice
import com.ditchoom.quic.quiche.core.life.DrainUntil
import com.ditchoom.quic.tuning.HandshakePacing
import com.ditchoom.quic.tuning.RttPrior
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Options and the network monitor's link become the handshake rule a connection is built with. */
class RulesTests {
    private val ms = 1_000_000L
    private val defaults = QuicClientOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("test")))

    private fun adaptive(rule: HandshakeRule) = assertIs<PtoRule.Adaptive>(rule.pto)

    @Test
    fun eachLinkClassHasItsPriorAndQuichesFirstPtoIsTheFirstCeiling() {
        val expected =
            mapOf(
                LinkClass.Ethernet to 40L,
                LinkClass.Wifi to 80L,
                LinkClass.Cellular to 150L,
                LinkClass.Satellite to 700L,
                LinkClass.Unknown to 333L,
            )
        for ((link, priorMs) in expected) {
            val rule = clientHandshakeRule(defaults, link, Duration.INFINITE)
            assertEquals(priorMs * ms, adaptive(rule).priorNanos, "$link")
            assertEquals(3 * priorMs * ms, adaptive(rule).firstCeilingNanos, "$link")
            assertEquals(link, rule.link)
        }
    }

    @Test
    fun theMonitorsNetworkKindChoosesTheClass() {
        assertEquals(LinkClass.Ethernet, linkClassOf(NetworkId.Link(NetworkKind.Ethernet, 1)))
        assertEquals(LinkClass.Wifi, linkClassOf(NetworkId.KindOnly(NetworkKind.Wifi)))
        assertEquals(LinkClass.Cellular, linkClassOf(NetworkId.Link(NetworkKind.Cellular, 2)))
        assertEquals(LinkClass.Unknown, linkClassOf(NetworkId.Link(NetworkKind.Vpn(setOf(NetworkKind.Wifi)), 3)))
        assertEquals(LinkClass.Unknown, linkClassOf(NetworkId.KindOnly(NetworkKind.Other("x"))))
        assertEquals(LinkClass.Unknown, linkClassOf(NetworkId.Unidentified))
    }

    @Test
    fun theConsumersPriorOverridesTheLink() {
        val satellite = defaults.withHandshakePacing(HandshakePacing.Adaptive(prior = RttPrior.OfLink(LinkClass.Satellite)))
        val stated = clientHandshakeRule(satellite, LinkClass.Wifi, Duration.INFINITE)
        assertEquals(700 * ms, adaptive(stated).priorNanos)
        assertEquals(LinkClass.Satellite, stated.link)
        val known = defaults.withHandshakePacing(HandshakePacing.Adaptive(prior = RttPrior.Known(20.milliseconds)))
        val rule = clientHandshakeRule(known, LinkClass.Cellular, Duration.INFINITE)
        assertEquals(20 * ms, adaptive(rule).priorNanos)
        assertEquals(60 * ms, adaptive(rule).firstCeilingNanos)
        assertEquals(LinkClass.Cellular, rule.link)
    }

    @Test
    fun theFloorRaisesASmallPriorToAThirdOfItAndBoundsTheFirstCeiling() {
        val lan = defaults.withHandshakePacing(HandshakePacing.Adaptive(prior = RttPrior.Known(1.milliseconds)))
        val rule = adaptive(clientHandshakeRule(lan, LinkClass.Ethernet, Duration.INFINITE))
        assertEquals(25 * ms / 3, rule.priorNanos)
        assertEquals(25 * ms, rule.firstCeilingNanos)
    }

    @Test
    fun aServerUsesTheRfcPriorUnlessOneIsKnown() {
        assertEquals(333 * ms, adaptive(serverHandshakeRule(defaults.forServer())).priorNanos)
        assertEquals(LinkClass.Unknown, serverHandshakeRule(defaults.forServer()).link)
        val known = defaults.withHandshakePacing(HandshakePacing.Adaptive(prior = RttPrior.Known(50.milliseconds)))
        assertEquals(50 * ms, adaptive(serverHandshakeRule(known.forServer())).priorNanos)
    }

    @Test
    fun theDefaultBoundIsTenSecondsAndUntilClosedHasNone() {
        assertEquals(
            10_000 * ms,
            assertIs<HandshakeBound.Bounded>(clientHandshakeRule(defaults, LinkClass.Wifi, Duration.INFINITE).bound).nanos,
        )
        val open = defaults.withHandshakePolicy(HandshakePolicy.UntilClosed)
        assertIs<HandshakeBound.UntilClosed>(clientHandshakeRule(open, LinkClass.Wifi, Duration.INFINITE).bound)
        val short = defaults.withHandshakePolicy(HandshakePolicy.Bounded(3.seconds))
        assertEquals(3_000 * ms, assertIs<HandshakeBound.Bounded>(serverHandshakeRule(short.forServer()).bound).nanos)
    }

    @Test
    fun theRuleGivesQuicheItsInitialRttAndRfc9002KeepsQuichesOwn() {
        val api = StubQuicheApi()
        clientHandshakeRule(defaults, LinkClass.Wifi, Duration.INFINITE).applyTo(api, QuicheConfig(1L))
        val rfc = defaults.withHandshakePacing(HandshakePacing.Rfc9002)
        val rule = clientHandshakeRule(rfc, LinkClass.Wifi, Duration.INFINITE)
        rule.applyTo(api, QuicheConfig(1L))
        assertIs<PtoRule.Rfc9002>(rule.pto)
        assertEquals(333 * ms, rule.priorNanos())
        assertEquals(listOf(80 * ms), api.initialRtts)
    }

    @Test
    fun aGracefulCloseIsLimitedToTenSecondsWhateverTheIdleTimeout() {
        for (idle in listOf(5.seconds, 60.seconds)) {
            val graceful =
                assertIs<CloseChoice.Graceful>(
                    closeChoiceOf(defaults.withIdleTimeout((IdleTimeout.After.of(idle) as IdleTimeout.After.Made.Ok).timeout)),
                    "$idle",
                )
            assertEquals(10_000 * ms, graceful.limitNanos, "$idle")
            assertEquals(DrainUntil.Acknowledged, graceful.waits)
        }
        val peerDone =
            assertIs<CloseChoice.Graceful>(
                closeChoiceOf(
                    defaults.withCloseLinger((QuicCloseLinger.UntilPeerDone.of(3.seconds) as QuicCloseLinger.UntilPeerDone.Made.Ok).linger),
                ),
            )
        assertEquals(3_000 * ms, peerDone.limitNanos)
        assertEquals(DrainUntil.PeerDone, peerDone.waits)
        val now = assertIs<CloseChoice.Immediate>(closeChoiceOf(defaults.withCloseLinger(QuicCloseLinger.Immediate)))
        assertEquals(QuicError.NoError, now.says.error)
    }
}
