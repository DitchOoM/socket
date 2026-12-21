package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.network.NetworkKind
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.KeepAlivePolicy
import com.ditchoom.quic.MigrationPolicy
import com.ditchoom.quic.PinnedRadioRefusal
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.StandbyLink
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.session.QuicResumption
import com.ditchoom.quic.session.QuicSessionTicket
import com.ditchoom.quic.trace.QlogDeclaration
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * What the core does with every value of each option it decides. Each option's values are listed by an exhaustive `when`,
 * so a value added to one fails to compile here until its test names the verdict.
 */
class OptionVerdictTests {
    private val base = QuicOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("test")))

    private fun refusalOf(verdict: OptionVerdict): QuicRefusal =
        when (verdict) {
            is OptionVerdict.Refused -> verdict.refusal
            is OptionVerdict.Honoured -> throw AssertionError("expected a refusal, was honoured")
        }

    private fun assertHonoured(verdict: OptionVerdict) = assertEquals(OptionVerdict.Honoured, verdict)

    @Test
    fun theDefaultOptionsAreHonoured() = assertHonoured(verdictOn(base, StandbySource.None))

    @Test
    fun aPayloadBelowWhatEveryPathCarriesIsRefusedAndTheSmallestIsHonoured() {
        assertHonoured(verdictOn(base.withMaxUdpPayloadSize(MIN_UDP_PAYLOAD.bytes), StandbySource.None))
        assertEquals<QuicRefusal>(
            QuicRefusal.Option.MaxUdpPayload.TooSmall((MIN_UDP_PAYLOAD - 1).bytes, MIN_UDP_PAYLOAD.bytes),
            refusalOf(verdictOn(base.withMaxUdpPayloadSize((MIN_UDP_PAYLOAD - 1).bytes), StandbySource.None)),
        )
    }

    @Test
    fun aPayloadAboveWhatTheCoreReceivesIsRefusedAndTheLargestIsHonoured() {
        assertHonoured(verdictOn(base.withMaxUdpPayloadSize(MAX_DATAGRAM.bytes), StandbySource.None))
        assertEquals<QuicRefusal>(
            QuicRefusal.Option.MaxUdpPayload.TooLarge((MAX_DATAGRAM + 1).bytes, MAX_DATAGRAM.bytes),
            refusalOf(verdictOn(base.withMaxUdpPayloadSize((MAX_DATAGRAM + 1).bytes), StandbySource.None)),
        )
    }

    @Test
    fun aKeepAliveNoShorterThanABoundedIdleTimeoutIsRefusedInEitherOrder() {
        for (interval in listOf(10.seconds, 11.seconds)) {
            val keepAliveFirst =
                base
                    .withKeepAlive(
                        (KeepAlivePolicy.Every.of(interval) as KeepAlivePolicy.Every.Made.Ok).policy,
                    ).withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)
            val idleFirst =
                base
                    .withIdleTimeout(
                        (IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout,
                    ).withKeepAlive((KeepAlivePolicy.Every.of(interval) as KeepAlivePolicy.Every.Made.Ok).policy)
            val expected = QuicRefusal.Option.KeepAlive.NotBelowIdleTimeout(interval, 10.seconds)
            assertEquals<QuicRefusal>(expected, refusalOf(verdictOn(keepAliveFirst, StandbySource.None)))
            assertEquals<QuicRefusal>(expected, refusalOf(verdictOn(idleFirst, StandbySource.None)))
        }
        val honoured =
            base
                .withKeepAlive(
                    (KeepAlivePolicy.Every.of(9.seconds) as KeepAlivePolicy.Every.Made.Ok).policy,
                ).withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)
        assertHonoured(verdictOn(honoured, StandbySource.None))
        assertHonoured(
            verdictOn(
                base
                    .withKeepAlive(
                        (KeepAlivePolicy.Every.of(1.hours) as KeepAlivePolicy.Every.Made.Ok).policy,
                    ).withIdleTimeout(IdleTimeout.Never),
                StandbySource.None,
            ),
        )
    }

    @Test
    fun everyMigrationPolicyIsDecided() {
        for (policy in listOf(
            MigrationPolicy.Forbidden,
            MigrationPolicy.Manual,
            MigrationPolicy.Automatic,
            MigrationPolicy.Pinned(NetworkKind.Cellular),
        )) {
            val unpinnable = verdictOn(base.withMigration(policy), StandbySource.None, RadioSource.None)
            val pinnable = verdictOn(base.withMigration(policy), StandbySource.None, PINS_EVERY_RADIO)
            when (policy) {
                MigrationPolicy.Forbidden, MigrationPolicy.Manual, MigrationPolicy.Automatic -> {
                    assertHonoured(unpinnable)
                    assertHonoured(pinnable)
                }
                is MigrationPolicy.Pinned -> {
                    assertEquals(
                        QuicRefusal.Platform.RadioNotPinnable(policy.radio, PinnedRadioRefusal.EngineCannotPin),
                        refusalOf(unpinnable),
                    )
                    assertHonoured(pinnable)
                }
            }
        }
    }

    @Test
    fun everyResumptionIsDecidedAndEarlyDataIsRefusedForASessionProtocolTheOptionsDoNotList() {
        val ticket =
            QuicSessionTicket.restore(
                BufferFactory.managed().allocate(1.bytes).also { it.resetForRead() },
                ApplicationProtocol("session"),
            )
        for (resumption in listOf(QuicResumption.None, QuicResumption.Resume(ticket), QuicResumption.ResumeWithEarlyData(ticket) { })) {
            val listed =
                verdictOn(
                    base
                        .withApplicationProtocols(listOf(ApplicationProtocol("other"), ApplicationProtocol("session")))
                        .withResumption(resumption),
                    StandbySource.None,
                )
            val unlisted =
                verdictOn(
                    base.withApplicationProtocols(listOf(ApplicationProtocol("other"))).withResumption(resumption),
                    StandbySource.None,
                )
            when (resumption) {
                is QuicResumption.None, is QuicResumption.Resume -> {
                    assertHonoured(listed)
                    assertHonoured(unlisted)
                }
                is QuicResumption.ResumeWithEarlyData -> {
                    assertHonoured(listed)
                    assertEquals(
                        QuicRefusal.Option.EarlyData.ProtocolNotOffered(
                            ApplicationProtocol("session"),
                            listOf(ApplicationProtocol("other")),
                        ),
                        refusalOf(unlisted),
                    )
                }
            }
        }
    }

    /**
     * Keeping a standby link is honoured only by a connection that moves on its own, where the runtime holds one and the
     * platform has not refused it; anywhere else it is refused typed, as a change asked later is.
     */
    @Test
    fun everyStandbyLinkIsDecidedWhateverTheMigrationPolicy() {
        val holdable = StandbySource.Holdable { throw AssertionError("a verdict takes no hold") }
        val refusedHere =
            StandbySource.Holdable(
                { Standing.Refused(QuicRefusal.Platform.StandbyLinkNotHeld) },
            ) { throw AssertionError("no hold") }
        for (migration in listOf(MigrationPolicy.Automatic, MigrationPolicy.Manual, MigrationPolicy.Forbidden)) {
            for (link in listOf(StandbyLink.OnDemand, StandbyLink.KeepCellularReady)) {
                val options = base.withStandbyLink(link).withMigration(migration)
                for (source in listOf(StandbySource.None, holdable, refusedHere)) {
                    val verdict = verdictOn(options, source)
                    val honoured = link == StandbyLink.OnDemand || (migration == MigrationPolicy.Automatic && source === holdable)
                    if (honoured) {
                        assertHonoured(verdict)
                    } else {
                        assertEquals(QuicRefusal.Platform.StandbyLinkNotHeld, refusalOf(verdict), "$link under $migration on $source")
                    }
                }
            }
        }
    }

    @Test
    fun everyQlogDeclarationIsDecidedWithoutAskingTheFactory() {
        for (declaration in listOf(QlogDeclaration.NotBudgeted, QlogDeclaration.Budgeted)) {
            val trace =
                QuicTraceCapture.minting({ throw AssertionError("a declaration is judged without the factory") }, declaration)
            assertHonoured(verdictOn(base.withTrace(Tracing.Captured(trace)), StandbySource.None))
        }
    }

    private companion object {
        /** A runtime that pins either radio; a verdict asks it for none. */
        val PINS_EVERY_RADIO =
            RadioSource.Pinnable(setOf(NetworkKind.Wifi, NetworkKind.Cellular)) { throw AssertionError("a verdict asks no radio") }
    }
}
