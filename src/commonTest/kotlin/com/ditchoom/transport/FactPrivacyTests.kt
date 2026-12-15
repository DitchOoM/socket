@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class, ShowsSecrets::class)

package com.ditchoom.transport

import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.PeerReason
import com.ditchoom.sansio.Disclosure
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.ShowsSecrets
import com.ditchoom.sansio.Where
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** A credential planted in every field that can carry text a fact did not decide on: no production line shows it. */
class FactPrivacyTests {
    private val marker = "k3y9pqMARKED"
    private val at = Where.Link("tcp#1")
    private val threw = End.Threw(IllegalStateException("password=$marker"))
    private val closedWithText = End.PeerClosed(EndCode.None, PeerReason.of("reason $marker"))
    private val start = Instant.fromEpochSeconds(0)

    private fun everyFact(): List<Fact> {
        val lost = AttemptResult.Lost(threw)
        val address = ResolvedAddress("203.0.113.7", IpFamily.V4)
        val attempt = ConnectPhase.Attempt(address, 443, lost, start, 5.milliseconds)
        val timing = ConnectTiming(start, 9.milliseconds, listOf(attempt))
        val totals = LinkTotals(1, 2)
        return listOf(
            PhaseStarted(PhaseKind.Resolve("api.example.com"), start, at),
            PhaseEnded(attempt, at),
            ConnectFailed(threw, timing, at),
            ConnectFailed(closedWithText, timing, at),
            Ended(threw, totals, 1.seconds, at),
            Ended(closedWithText, totals, 1.seconds, at),
            HandshakeRefused(443, SSLHandshakeFailedException("handshake refused: $marker"), at),
            Defect(IllegalStateException("token=$marker"), at),
            StillWaiting(WaitKind.Close, 2.seconds, at),
            StepHeld(StepSite.Unnamed, 3.seconds, 1.seconds, at),
            Accepted(5000, at),
        )
    }

    @Test
    fun noFactOfThisLayerPrintsWhatAnExceptionOrAPeerSaid() {
        for (fact in everyFact()) assertFalse(fact.toString().contains(marker), "$fact")
    }

    @Test
    fun aHostAndAnAddressWeDialAreShown() {
        val lines = everyFact().map { it.toString() }
        assertTrue(lines.any { it.contains("api.example.com") }, "a host is shown by decision: $lines")
        assertTrue(lines.any { it.contains("203.0.113.7") }, "an address we dial is shown: $lines")
    }

    @Test
    fun aConnectsLineNamesItsPhasesAndPrintsNoSecret() {
        val timing =
            ConnectTiming(
                start,
                9.milliseconds,
                listOf(ConnectPhase.Resolve("api.example.com", listOf(ResolvedAddress("203.0.113.7", IpFamily.V4)), start, 4.milliseconds)),
            )
        val line = Connected(timing, Tls.None, at).toString()
        assertEquals("Info tcp#1 Connected(timing=Timing(total=9ms, Resolve(host=api.example.com, addresses=1, took=4ms)), tls=None)", line)
    }

    @Test
    fun aConfigShowsNothingSecretUntilItOptsIn() {
        assertSame(Disclosure.Default, TransportConfig.Default.disclosure)
        assertEquals(Disclosure.Default.showingQuery("page"), TransportConfig.Default.withShownQuery("page").disclosure)
        assertSame(Disclosure.Everything, TransportConfig.Default.withSecretsShown().disclosure)
        assertSame(
            Disclosure.Everything,
            TransportConfig.Default
                .withSecretsShown()
                .withShownQuery("page")
                .disclosure,
        )
    }

    @Test
    fun theOptInSurvivesWithObserverInEitherOrder() {
        val seen = com.ditchoom.sansio.Observer { }
        assertSame(
            Disclosure.Everything,
            TransportConfig.Default
                .withSecretsShown()
                .withObserver(seen)
                .disclosure,
        )
        assertSame(
            Disclosure.Everything,
            TransportConfig.Default
                .withObserver(seen)
                .withSecretsShown()
                .disclosure,
        )
        val on =
            TransportConfig.Default
                .withObserver(seen)
                .withSecretsShown()
                .watch
        assertSame(Disclosure.Everything, (on as com.ditchoom.sansio.Watch.On).disclosure)
    }
}
