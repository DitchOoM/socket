@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class, ShowsSecrets::class)

package com.ditchoom.transport

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.IpAddress
import com.ditchoom.buffer.bytes
import com.ditchoom.io.LocalStall
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.PeerReason
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.Disclosure
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.ShowsSecrets
import com.ditchoom.sansio.Where
import com.ditchoom.transport.tls.Tls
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
        val address = IpAddress("203.0.113.7")
        val attempt = ConnectPhase.Attempt(address, 443, lost, start, 5.milliseconds)
        val timing = ConnectTiming(start, 9.milliseconds, listOf(attempt))
        val totals = LinkTotals(1.bytes, 2.bytes)
        return listOf(
            PhaseStarted(PhaseKind.Resolve("api.example.com"), start, at),
            PhaseEnded(attempt, at),
            ConnectFailed(threw, timing, at),
            ConnectFailed(closedWithText, timing, at),
            Ended(threw, totals, 1.seconds, at),
            Ended(closedWithText, totals, 1.seconds, at),
            HandshakeRefused(443, TransportException(TlsFault.HandshakeFailed(PlatformDetail.Text("handshake refused: $marker"))), at),
            HandshakesTurnedAway(3, at),
            Defect(IllegalStateException("token=$marker"), at),
            StillWaiting(WaitKind.Close, 2.seconds, at),
            StepHeld(StepSite.Unnamed, 3.seconds, 1.seconds, at),
            LoopLate(3.seconds, 1.seconds, at),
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
                listOf(ConnectPhase.Resolve("api.example.com", listOf(IpAddress("203.0.113.7")), start, 4.milliseconds)),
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
                .observe(AllLayers.Info, seen)
                .disclosure,
        )
        assertSame(
            Disclosure.Everything,
            TransportConfig.Default
                .observe(AllLayers.Info, seen)
                .withSecretsShown()
                .disclosure,
        )
        val on =
            TransportConfig.Default
                .observe(AllLayers.Info, seen)
                .withSecretsShown()
                .watch
        assertSame(Disclosure.Everything, (on as com.ditchoom.sansio.Watch.On).disclosure)
    }

    private val timing = ConnectTiming(start, 9.milliseconds, emptyList())

    @Test
    fun aRefusedHandshakeInProductionNamesItsTypedPartsAndTheSizeOfItsMessage() {
        val fact =
            HandshakeRefused(443, TransportException(TlsFault.HandshakeFailed(PlatformDetail.Text("handshake refused: $marker"))), at)
        assertEquals(
            "Warning tcp#1 HandshakeRefused(remotePort=443, failure=TransportException(failure=Tls/HandshakeFailed, message=<31 B>))",
            Disclosure.Default.print(fact),
        )
        assertEquals(
            "Warning tcp#1 HandshakeRefused(remotePort=443, failure=TransportException(failure=Tls/HandshakeFailed, message=handshake refused: $marker))",
            Disclosure.Everything.print(fact),
        )
    }

    @Test
    fun aFailedConnectIsDiagnosableFromItsLineInBothModes() {
        val refused = ConnectFailed(NotOpened(TransportFailure.Connect.Refused(DIALED), DIALED), timing, at)
        val unclassified =
            ConnectFailed(
                NotOpened(TransportFailure.Connect.Unclassified(DIALED, PlatformDetail.Text("errno 61 $marker")), DIALED),
                timing,
                at,
            )
        assertEquals(
            "Warning tcp#1 ConnectFailed(failure=NotOpened(why=Connect/Refused, dialed=api.example.com:443), timing=Timing(total=9ms))",
            Disclosure.Default.print(refused),
        )
        assertEquals(
            "Warning tcp#1 ConnectFailed(failure=NotOpened(why=Connect/Unclassified(raw=<21 B>), dialed=api.example.com:443), timing=Timing(total=9ms))",
            Disclosure.Default.print(unclassified),
        )
        assertEquals(
            "Warning tcp#1 ConnectFailed(failure=NotOpened(why=Connect/Unclassified(raw=errno 61 $marker), dialed=api.example.com:443), timing=Timing(total=9ms))",
            Disclosure.Everything.print(unclassified),
        )
    }

    @Test
    fun anOwnTimeoutNamesItsHostPortAndDeadlineButItsPlatformTextIsForeign() {
        val connect =
            TransportException(
                TransportFailure.Timeout.Connect(5.seconds, Dialed.Target(Dial("api.example.com", 443)), LocalStall.Unsupported),
            )
        val platform =
            TransportException(
                IoFault.Unmapped(SocketOperation.Read, PlatformCode.Errno(5), PlatformDetail.Text("ETIMEDOUT $marker")),
            )
        assertEquals(
            "Problem tcp#1 Defect(cause=TransportException(failure=Timeout/Connect, dialed=api.example.com:443, deadline=5s, message=<52 B>))",
            Disclosure.Default.print(Defect(connect, at)),
        )
        assertEquals(
            "Problem tcp#1 Defect(cause=TransportException(failure=Io/Unmapped, site=read, code=errno 5, platform=<22 B>, message=<71 B>))",
            Disclosure.Default.print(Defect(platform, at)),
        )
    }

    @Test
    fun aHandlerThatThrewEndsTheLinkWithItsTypeInProductionAndItsMessageInATest() {
        val fact = Ended(threw, LinkTotals(1.bytes, 2.bytes), 1.seconds, at)
        assertEquals(
            "Problem tcp#1 Ended(end=Threw(cause=IllegalStateException(<21 B>)), totals=Totals(in=1 B, out=2 B), lifetime=1s)",
            Disclosure.Default.print(fact),
        )
        assertEquals(
            "Problem tcp#1 Ended(end=Threw(cause=IllegalStateException(password=$marker)), totals=Totals(in=1 B, out=2 B), lifetime=1s)",
            Disclosure.Everything.print(fact),
        )
    }

    @Test
    fun aPeersCloseReasonIsItsSizeInProductionAndItsTextInATest() {
        val fact = Ended(closedWithText, LinkTotals(1.bytes, 2.bytes), 1.seconds, at)
        assertEquals(
            "Info tcp#1 Ended(end=PeerClosed(code=NONE, reason=<19 B>), totals=Totals(in=1 B, out=2 B), lifetime=1s)",
            Disclosure.Default.print(fact),
        )
        assertEquals(
            "Info tcp#1 Ended(end=PeerClosed(code=NONE, reason=reason $marker), totals=Totals(in=1 B, out=2 B), lifetime=1s)",
            Disclosure.Everything.print(fact),
        )
    }
}

private val DIALED = Dialed.Target(Dial("api.example.com", 443))
