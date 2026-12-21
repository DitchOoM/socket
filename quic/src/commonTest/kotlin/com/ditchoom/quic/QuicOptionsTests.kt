package com.ditchoom.quic

import com.ditchoom.buffer.NegativeByteCountException
import com.ditchoom.buffer.bytes
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.quic.tuning.CongestionControl
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.quic.tuning.InitialCongestionWindow
import com.ditchoom.quic.tuning.Pacing
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

class QuicOptionsTests {
    @Test
    fun validOptions_constructsSuccessfully() {
        val options = QuicOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3")))
        kotlin.test.assertEquals(listOf(ApplicationProtocol("h3")), options.applicationProtocols)
        kotlin.test.assertEquals(10_485_760.bytes, options.flowControl.initialMaxData)
        kotlin.test.assertEquals(1452.bytes, options.maxUdpPayloadSize)
        kotlin.test.assertEquals(PeerVerification.Required, options.peerVerification)
    }

    @Test
    fun multipleAlpnProtocols() {
        val options = QuicOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3"), ApplicationProtocol("h3-29")))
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
    fun theIdleTimeoutDefaultsToThirtySecondsAndNeverIsItsOwnCase() {
        assertEquals<IdleTimeout>(
            (IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout,
            QuicOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3"))).idleTimeout,
        )
        assertEquals<IdleTimeout>(
            IdleTimeout.Never,
            QuicOptions.Default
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
        val base = QuicOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3")))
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
            QuicOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("h3")))
                .withIdleTimeout(IdleTimeout.Never)
                .withKeepAlive((KeepAlivePolicy.Every.of(1.hours) as KeepAlivePolicy.Every.Made.Ok).policy)
        assertEquals<KeepAlivePolicy>((KeepAlivePolicy.Every.of(1.hours) as KeepAlivePolicy.Every.Made.Ok).policy, options.keepAlive)
        assertEquals<KeepAlivePolicy>(
            KeepAlivePolicy.Off,
            QuicOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3"))).keepAlive,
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
            QuicOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3"))).initialCongestionWindow,
        )
    }

    @Test
    fun datagramsAndTracingAreOffByDefault() {
        val options = QuicOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3")))
        assertEquals<DatagramSupport>(DatagramSupport.Disabled, options.datagrams)
        assertEquals<Tracing>(Tracing.Off, options.trace)
        assertEquals<DatagramSupport>(
            DatagramSupport.Enabled(DatagramOptions.Default),
            options.withDatagrams(DatagramSupport.Enabled()).datagrams,
        )
    }

    @Test
    fun maxUdpPayloadSizeAtMinimum_succeeds() {
        val options = QuicOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3"))).withMaxUdpPayloadSize(1200.bytes)
        kotlin.test.assertEquals(1200.bytes, options.maxUdpPayloadSize)
    }

    @Test
    fun incomingStreamsAreDecidedByRoleUnlessChosen() {
        kotlin.test.assertEquals<IncomingStreams>(
            IncomingStreams.ByRole,
            QuicOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3"))).incomingStreams,
        )
        val accept = IncomingStreams.Accept(QuicStreamLimit(0u), QuicStreamLimit(3u))
        kotlin.test.assertEquals(
            accept,
            QuicOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("h3")))
                .withIncomingStreams(accept)
                .incomingStreams,
        )
    }

    @Test
    fun abortCodesAreComparedByValue() {
        kotlin.test.assertEquals(QuicAbortCodes.Default, QuicAbortCodes.Default)
        kotlin.test.assertEquals(
            QuicOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3"))),
            QuicOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3"))),
        )
    }

    @Test
    fun dataCopy_preservesAllFields() {
        val original =
            QuicOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("h3")))
                .withFlowControl(FlowControl.Default.withInitialMaxData(5_000_000.bytes))
                .withMaxUdpPayloadSize(1400.bytes)
                .withMigration(MigrationPolicy.Forbidden)
                .withNetworkMonitor(NetworkMonitorSource.Supplied(NetworkMonitor.AlwaysAvailable))
                .withPeerVerification(PeerVerification.Skipped)
        val copy = original.withIdleTimeout((IdleTimeout.After.of(60.seconds) as IdleTimeout.After.Made.Ok).timeout)
        kotlin.test.assertEquals(5_000_000.bytes, copy.flowControl.initialMaxData)
        kotlin.test.assertEquals(1400.bytes, copy.maxUdpPayloadSize)
        kotlin.test.assertEquals(MigrationPolicy.Forbidden, copy.migration)
        kotlin.test.assertEquals(NetworkMonitorSource.Supplied(NetworkMonitor.AlwaysAvailable), copy.networkMonitor)
        kotlin.test.assertEquals(PeerVerification.Skipped, copy.peerVerification)
        kotlin.test.assertEquals<IdleTimeout>((IdleTimeout.After.of(60.seconds) as IdleTimeout.After.Made.Ok).timeout, copy.idleTimeout)
    }

    @Test
    fun migrationDefaultsToAutomaticAndProcessDefaultMonitor() {
        val options = QuicOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3")))
        kotlin.test.assertEquals(MigrationPolicy.Automatic, options.migration)
        kotlin.test.assertEquals(NetworkMonitorSource.ProcessDefault, options.networkMonitor)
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
                    is CongestionControl.Cubic -> "cubic(hystart=${cc.enableHystart})"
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
    fun pacingLimited_zeroBytesPerSec_throws() {
        assertFailsWith<IllegalArgumentException> {
            (Pacing.Limited.of(0) as Pacing.Limited.Made.Ok).pacing
        }
    }

    @Test
    fun pacingLimited_negativeBytesPerSec_throws() {
        assertFailsWith<IllegalArgumentException> {
            (Pacing.Limited.of(-1) as Pacing.Limited.Made.Ok).pacing
        }
    }

    @Test
    fun cubicHystart_defaultTrue() {
        val cubic = CongestionControl.Cubic()
        kotlin.test.assertTrue(cubic.enableHystart)
    }

    @Test
    fun cubicHystart_canDisable() {
        val cubic = CongestionControl.Cubic(enableHystart = false)
        kotlin.test.assertFalse(cubic.enableHystart)
    }

    @Test
    fun defaultCongestionControl_isBbr2() {
        val options = QuicOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3")))
        assertIs<CongestionControl.Bbr2>(options.congestionControl)
    }

    @Test
    fun defaultPacing_isUnlimited() {
        val options = QuicOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3")))
        assertIs<Pacing.Unlimited>(options.pacing)
    }
}
