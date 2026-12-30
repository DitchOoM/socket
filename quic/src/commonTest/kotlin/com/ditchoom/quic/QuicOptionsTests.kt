package com.ditchoom.quic

import com.ditchoom.buffer.NegativeByteCountException
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.trust.LeafPins
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.quic.trust.ServerCertVerdict
import com.ditchoom.quic.trust.ServerCertVerifier
import com.ditchoom.quic.tuning.CongestionControl
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.quic.tuning.InitialCongestionWindow
import com.ditchoom.quic.tuning.Pacing
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateHash
import com.ditchoom.transport.tls.TlsIdentity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

class QuicOptionsTests {
    @Test
    fun onlyAClientKeepsItsIdentityThroughOptionChanges() {
        val key = TlsIdentity.pem("chain".toReadBuffer(), "key".toReadBuffer())
        val presenting =
            QuicClientOptions.Default
                .withClientIdentity(key)
                .withApplicationProtocols(listOf(ApplicationProtocol("test")))
                .withCertificateCheck(QuicCertificateCheck.Required.Default)
                .withMigration(MigrationPolicy.Manual)
        assertSame(key, assertIs<QuicClientIdentity.Presents>(presenting.clientIdentity).identity)
        assertIs<QuicClientIdentity.None>(presenting.withoutClientIdentity().clientIdentity)
        assertIs<QuicClientIdentity.None>(QuicClientOptions.Default.clientIdentity)
        assertEquals(presenting.applicationProtocols, presenting.forServer().applicationProtocols)
    }

    @Test
    fun serverChecksBelongToTheOptionsEvenWhenTheCallerReusesItsLists() {
        val pin = CertificateHash.sha256("01234567890123456789012345678901".toReadBuffer()).getOrElse { error("$it") }
        val verifier = ServerCertVerifier { ServerCertVerdict.Rejected("test policy") }
        val pins = mutableListOf(pin)
        val verifiers = mutableListOf(verifier)
        val leaves = assertIs<LeafPins.AnyOf.Made.Ok>(LeafPins.AnyOf.of(pins)).pins
        val check =
            QuicCertificateCheck.Required.Default
                .withPins(leaves)
                .withVerifiers(verifiers)
        pins.clear()
        verifiers.clear()
        assertEquals(listOf(pin), assertIs<LeafPins.AnyOf>(check.pins).hashes)
        assertEquals(listOf(verifier), check.verifiers)
    }

    @Test
    fun validOptions_constructsSuccessfully() {
        val options = QuicClientOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3")))
        kotlin.test.assertEquals(listOf(ApplicationProtocol("h3")), options.applicationProtocols)
        kotlin.test.assertEquals(10_485_760.bytes, options.flowControl.initialMaxData)
        kotlin.test.assertEquals(1452.bytes, options.maxUdpPayloadSize)
        kotlin.test.assertEquals(QuicCertificateCheck.Required.Default, options.certificateCheck)
    }

    @Test
    fun multipleAlpnProtocols() {
        val options = QuicClientOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3"), ApplicationProtocol("h3-29")))
        kotlin.test.assertEquals(2, options.applicationProtocols.size)
    }

    /** An empty ALPN list cannot be written: [Alpn] takes its first protocol as a required argument. */
    @Test
    fun anAlpnAlwaysHasAProtocol() {
        kotlin.test.assertEquals(listOf(ApplicationProtocol("h3")), Alpn("h3").protocols)
    }

    @Test
    fun negativeFlowControlData_throws() {
        assertFailsWith<NegativeByteCountException> {
            FlowControl.Default.withInitialMaxData((-1).bytes)
        }
    }

    @Test
    fun negativeFlowControlBidiLocal_throws() {
        assertFailsWith<NegativeByteCountException> {
            FlowControl.Default.withInitialMaxStreamDataBidiLocal((-1).bytes)
        }
    }

    @Test
    fun negativeFlowControlBidiRemote_throws() {
        assertFailsWith<NegativeByteCountException> {
            FlowControl.Default.withInitialMaxStreamDataBidiRemote((-1).bytes)
        }
    }

    @Test
    fun negativeFlowControlUni_throws() {
        assertFailsWith<NegativeByteCountException> {
            FlowControl.Default.withInitialMaxStreamDataUni((-1).bytes)
        }
    }

    @Test
    fun aNonPositiveIdleTimeoutIsRefusedWithItsDuration() {
        for (duration in listOf((-1).seconds, Duration.ZERO)) {
            val refused = assertIs<IdleTimeout.After.Made.NotPositive>(IdleTimeout.After.of(duration))
            assertEquals(duration, refused.given)
        }
    }

    @Test
    fun theSmallestPositiveValuesAreMadeAndKeepWhatWasAsked() {
        assertEquals(1.nanoseconds, assertIs<IdleTimeout.After.Made.Ok>(IdleTimeout.After.of(1.nanoseconds)).timeout.duration)
        assertEquals(1.nanoseconds, assertIs<KeepAlivePolicy.Every.Made.Ok>(KeepAlivePolicy.Every.of(1.nanoseconds)).policy.interval)
        assertEquals(1L, assertIs<InitialCongestionWindow.Packets.Made.Ok>(InitialCongestionWindow.Packets.of(1)).window.packets)
        assertEquals(
            1.nanoseconds,
            assertIs<QuicCloseLinger.UntilPeerDone.Made.Ok>(QuicCloseLinger.UntilPeerDone.of(1.nanoseconds)).linger.bound,
        )
        assertEquals(1L, assertIs<Pacing.Limited.Made.Ok>(Pacing.Limited.of(1)).pacing.maxBytesPerSec)
        assertEquals(1, assertIs<DatagramQueueLength.Made.Ok>(DatagramQueueLength.of(1)).length.datagrams)
    }

    @Test
    fun aNonPositiveLingerBoundPacingRateOrQueueLengthIsRefusedWithWhatWasGiven() {
        for (bound in listOf((-1).seconds, Duration.ZERO)) {
            assertEquals(bound, assertIs<QuicCloseLinger.UntilPeerDone.Made.NotPositive>(QuicCloseLinger.UntilPeerDone.of(bound)).given)
        }
        for (rate in listOf(-1L, 0L)) {
            assertEquals(rate, assertIs<Pacing.Limited.Made.NotPositive>(Pacing.Limited.of(rate)).given)
        }
        for (length in listOf(-1, 0)) {
            assertEquals(length, assertIs<DatagramQueueLength.Made.NotPositive>(DatagramQueueLength.of(length)).given)
        }
    }

    @Test
    fun aDatagramQueueLengthSetsOnlyItsOwnQueue() {
        val options =
            DatagramOptions.Default
                .withRecvQueueLen(assertIs<DatagramQueueLength.Made.Ok>(DatagramQueueLength.of(7)).length)
                .withSendQueueLen(assertIs<DatagramQueueLength.Made.Ok>(DatagramQueueLength.of(9)).length)
        assertEquals(7, options.recvQueueLen)
        assertEquals(9, options.sendQueueLen)
        assertEquals(DatagramOptions.Default.overflow, options.overflow)
    }

    @Test
    fun theIdleTimeoutDefaultsToTwoMinutesAndNeverIsItsOwnCase() {
        assertEquals<IdleTimeout>(
            (IdleTimeout.After.of(2.minutes) as IdleTimeout.After.Made.Ok).timeout,
            QuicClientOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3"))).idleTimeout,
        )
        assertEquals<IdleTimeout>(
            IdleTimeout.Never,
            QuicClientOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("h3")))
                .withIdleTimeout(IdleTimeout.Never)
                .idleTimeout,
        )
    }

    @Test
    fun aNonPositiveKeepAliveIsRefusedWithItsInterval() {
        for (interval in listOf((-1).seconds, Duration.ZERO)) {
            val refused = assertIs<KeepAlivePolicy.Every.Made.NotPositive>(KeepAlivePolicy.Every.of(interval))
            assertEquals(interval, refused.given)
        }
    }

    @Test
    fun keepAliveAndIdleTimeoutBuildInEitherOrderToEqualOptionsWhateverTheirValues() {
        val base = QuicClientOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3")))
        for (interval in listOf(9.seconds, 10.seconds, 11.seconds)) {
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
            assertEquals(keepAliveFirst, idleFirst)
            assertEquals<KeepAlivePolicy>(
                (KeepAlivePolicy.Every.of(interval) as KeepAlivePolicy.Every.Made.Ok).policy,
                keepAliveFirst.keepAlive,
            )
        }
    }

    @Test
    fun anyKeepAliveBeatsAnIdleTimeoutThatNeverFires() {
        val options =
            QuicClientOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("h3")))
                .withIdleTimeout(IdleTimeout.Never)
                .withKeepAlive((KeepAlivePolicy.Every.of(1.hours) as KeepAlivePolicy.Every.Made.Ok).policy)
        assertEquals<KeepAlivePolicy>((KeepAlivePolicy.Every.of(1.hours) as KeepAlivePolicy.Every.Made.Ok).policy, options.keepAlive)
        assertEquals<KeepAlivePolicy>(
            KeepAlivePolicy.Off,
            QuicClientOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3"))).keepAlive,
        )
    }

    @Test
    fun aNonPositiveInitialCongestionWindowIsRefusedWithItsPackets() {
        for (packets in listOf(-1L, 0L)) {
            val refused = assertIs<InitialCongestionWindow.Packets.Made.NotPositive>(InitialCongestionWindow.Packets.of(packets))
            assertEquals(packets, refused.given)
        }
        assertEquals<InitialCongestionWindow>(
            InitialCongestionWindow.EngineDefault,
            QuicClientOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3"))).initialCongestionWindow,
        )
    }

    @Test
    fun datagramsAndTracingAreOffByDefault() {
        val options = QuicClientOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3")))
        assertEquals<DatagramSupport>(DatagramSupport.Disabled, options.datagrams)
        assertEquals<Tracing>(Tracing.Off, options.trace)
        assertEquals<DatagramSupport>(
            DatagramSupport.Enabled(DatagramOptions.Default),
            options.withDatagrams(DatagramSupport.Enabled()).datagrams,
        )
    }

    @Test
    fun maxUdpPayloadSizeAtMinimum_succeeds() {
        val options =
            QuicClientOptions.Default
                .withApplicationProtocols(
                    listOf(ApplicationProtocol("h3")),
                ).withMaxUdpPayloadSize(1200.bytes)
        kotlin.test.assertEquals(1200.bytes, options.maxUdpPayloadSize)
    }

    @Test
    fun incomingStreamsAreDecidedByRoleUnlessChosen() {
        kotlin.test.assertEquals<IncomingStreams>(
            IncomingStreams.ByRole,
            QuicClientOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3"))).incomingStreams,
        )
        val accept = IncomingStreams.Accept(QuicStreamLimit(0u), QuicStreamLimit(3u))
        kotlin.test.assertEquals(
            accept,
            QuicClientOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("h3")))
                .withIncomingStreams(accept)
                .incomingStreams,
        )
    }

    @Test
    fun abortCodesAreComparedByValue() {
        kotlin.test.assertEquals(QuicAbortCodes.Default, QuicAbortCodes.Default)
        kotlin.test.assertEquals(
            QuicClientOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3"))),
            QuicClientOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3"))),
        )
    }

    @Test
    fun dataCopy_preservesAllFields() {
        val original =
            QuicClientOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("h3")))
                .withFlowControl(FlowControl.Default.withInitialMaxData(5_000_000.bytes))
                .withMaxUdpPayloadSize(1400.bytes)
                .withMigration(MigrationPolicy.Forbidden)
                .withCertificateCheck(QuicCertificateCheck.Skipped)
        val copy = original.withIdleTimeout((IdleTimeout.After.of(60.seconds) as IdleTimeout.After.Made.Ok).timeout)
        kotlin.test.assertEquals(5_000_000.bytes, copy.flowControl.initialMaxData)
        kotlin.test.assertEquals(1400.bytes, copy.maxUdpPayloadSize)
        kotlin.test.assertEquals(MigrationPolicy.Forbidden, copy.migration)
        kotlin.test.assertEquals(QuicCertificateCheck.Skipped, copy.certificateCheck)
        kotlin.test.assertEquals<IdleTimeout>((IdleTimeout.After.of(60.seconds) as IdleTimeout.After.Made.Ok).timeout, copy.idleTimeout)
    }

    @Test
    fun migrationDefaultsToAutomatic() {
        val options = QuicClientOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3")))
        kotlin.test.assertEquals(MigrationPolicy.Automatic, options.migration)
    }

    @Test
    fun congestionControl_exhaustiveWhen() {
        val algorithms: List<CongestionControl> =
            listOf(
                CongestionControl.Reno,
                CongestionControl.Cubic(),
                CongestionControl.Bbr2,
            )
        for (cc in algorithms) {
            // Compiler enforces exhaustiveness — every branch must be handled
            val name =
                when (cc) {
                    is CongestionControl.Reno -> "reno"
                    is CongestionControl.Cubic -> "cubic(slowStart=${cc.slowStart})"
                    is CongestionControl.Bbr2 -> "bbr2"
                }
            kotlin.test.assertTrue(name.isNotEmpty())
        }
    }

    @Test
    fun pacing_exhaustiveWhen() {
        val configs: List<Pacing> =
            listOf(
                Pacing.Disabled,
                Pacing.Unlimited,
                (Pacing.Limited.of(1_000_000) as Pacing.Limited.Made.Ok).pacing,
            )
        for (p in configs) {
            val desc =
                when (p) {
                    is Pacing.Disabled -> "off"
                    is Pacing.Unlimited -> "on"
                    is Pacing.Limited -> "limited(${p.maxBytesPerSec})"
                }
            kotlin.test.assertTrue(desc.isNotEmpty())
        }
    }

    @Test
    fun cubicHystart_defaultTrue() {
        val cubic = CongestionControl.Cubic()
        kotlin.test.assertEquals(com.ditchoom.quic.tuning.SlowStart.LeavesEarly, cubic.slowStart)
    }

    @Test
    fun cubicHystart_canDisable() {
        val cubic = CongestionControl.Cubic(com.ditchoom.quic.tuning.SlowStart.UntilLoss)
        kotlin.test.assertEquals(com.ditchoom.quic.tuning.SlowStart.UntilLoss, cubic.slowStart)
    }

    @Test
    fun defaultCongestionControl_isBbr2() {
        val options = QuicClientOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3")))
        assertIs<CongestionControl.Bbr2>(options.congestionControl)
    }

    @Test
    fun defaultPacing_isUnlimited() {
        val options = QuicClientOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3")))
        assertIs<Pacing.Unlimited>(options.pacing)
    }
}
